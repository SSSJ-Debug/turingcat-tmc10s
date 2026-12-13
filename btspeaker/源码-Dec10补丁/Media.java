package com.lm.btsink;

import android.media.AudioManager;
import android.media.AudioTrack;

/**
 * 媒体通道：RTP → SBC → AudioTrack
 *
 * ★★ 2026-12-03 决定性修复 #6：解码播放必须搬离 HCI 读线程。★★
 *
 *   原来的调用链是在 hci-reader 那**一个**线程里同步跑完的：
 *     读 ACL → 拼 L2CAP → 剥 RTP 头 → SBC 解码 → AudioTrack.write()
 *   AudioTrack.write 是阻塞调用，一旦等缓冲就绪，这个线程就不再读串口；
 *   BCM4330 的 ACL 接收 FIFO 只有几十毫秒余量，一满就拉 RTS 背压，
 *   手机端 A2DP source 写不进来只能丢包 —— 听感就是"有声音，但断断续续、
 *   听不清"。
 *
 *   实测证据（21:10:57 起播，30.9 秒后统计）：
 *     包=800 帧=4000 样本=1024000
 *     44100Hz 下 30.9 秒应有 1365000 帧，实际只有 512000 帧 = 37%
 *
 *   现在：读线程只做 enqueue（O(1)，永不阻塞），解码与写音频在 "sbc-player"
 *   独立线程。队列积压时丢最老的包 —— 宁可跳一下，也不让延迟累积成雪崩。
 */
public class Media {

    /** 约 1 秒的包量。超了丢最老，保证延迟不漂移 */
    static final int QMAX = 48;

    SbcCodec dec;
    AudioTrack track;
    int rate = 44100, chans = 2;
    short[] pcm = new short[8192];
    long pkts, frames, bad, samples, dropped;
    /** RTP 序列号连续性诊断：区分"链路丢包"和"对端压根没发" */
    int lastSeq = -1;
    long lost;
    int seqLog;

    /** 读线程只碰这个队列；其余字段全部由 sbc-player 线程独占 */
    final java.util.ArrayDeque<byte[]> q = new java.util.ArrayDeque<byte[]>();
    Thread worker;
    volatile boolean run;

    void start(int freq, int ch) {
        synchronized (q) {
            if (worker == null) {
                run = true;
                rate = freq;
                chans = ch;
                worker = new Thread(new Runnable() {
                    public void run() { loop(); }
                }, "sbc-player");
                worker.setDaemon(true);
                worker.start();
                log("播放线程已起（读线程不再碰解码） " + freq + "Hz " + ch + "ch");
            } else {
                // 二次连接：重协商的参数可能变了，此时媒体流还没开始，
                // 由读线程直接重建 AudioTrack 不会和播放线程打架。
                if (freq != rate || ch != chans) reconfigure(freq, ch);
                q.notifyAll();
            }
        }
    }

    /**
     * 读线程调用：只入队，绝不阻塞、绝不做重活。
     * rtp 是 L2CAP 层每次新建的数组，不会被复用，可以直接持有。
     */
    void feed(byte[] rtp) {
        synchronized (q) {
            if (!run) return;
            if (q.size() >= QMAX) { q.pollFirst(); dropped++; }
            q.addLast(rtp);
            q.notifyAll();
        }
    }

    void loop() {
        if (dec == null) dec = new SbcCodec(2);
        openTrack();
        while (run) {
            byte[] pkt;
            synchronized (q) {
                while (run && q.isEmpty()) {
                    try { q.wait(200); } catch (InterruptedException e) { return; }
                }
                pkt = q.pollFirst();
            }
            if (pkt == null) continue;
            try { play(pkt); } catch (Throwable t) { bad++; }
        }
    }

    void play(byte[] rtp) {
        pkts++;
        int hl = rtpHeaderLen(rtp);
        if (hl < 0 || hl >= rtp.length) { bad++; return; }
        // ★ 序列号诊断（只在跳变时留痕，最多 8 条）：
        //   seq 必须逐个 +1。连续 → 对端发得少（链路带宽/编码节流）；
        //   跳跃 → 链路丢包（我们这侧读不及或空中重传失败）。
        //   这一条决定了下一步是调码率还是调串口。
        if (rtp.length >= 4) {
            int seq = ((rtp[2] & 0xff) << 8) | (rtp[3] & 0xff);
            if (lastSeq >= 0) {
                int d = (seq - lastSeq) & 0xffff;
                if (d != 1) {
                    int miss = (d - 1) & 0xffff;
                    lost += miss;
                    if (seqLog < 8) {
                        seqLog++;
                        log("RTP 跳变 " + lastSeq + "→" + seq + " 缺 " + miss + " 包");
                    }
                }
            }
            lastSeq = seq;
        }
        int p = hl + 1;                       // 跳过媒体负载头
        if (p >= rtp.length) { bad++; return; }
        while (p < rtp.length) {
            if ((rtp[p] & 0xff) != 0x9C) { bad++; return; }
            int r = dec.decode(rtp, p, rtp.length - p, pcm);
            if (r <= 0) { bad++; return; }
            int used = (r >>> 16) & 0xffff;
            int n = r & 0xffff;
            if (used <= 0) return;
            frames++;
            samples += n;
            // 解码器可自动适配码率/采样率
            int dr = dec.sampleRate();
            if (dr > 0 && dr != rate) reconfigure(dr, dec.channels());
            if (track != null) {
                try { track.write(pcm, 0, n); } catch (Throwable t) { }
            }
            p += used;
        }
        if (pkts % 200 == 0) {
            log("媒体统计 包=" + pkts + " 帧=" + frames + " 坏=" + bad
                    + " 丢=" + dropped + " RTP缺=" + lost + " 样本=" + samples);
        }
    }

    void reconfigure(int freq, int ch) {
        if (freq == rate && ch == chans) return;
        rate = freq;
        chans = ch;
        openTrack();
    }

    void openTrack() {
        try {
            if (track != null) { track.pause(); track.flush(); track.release(); track = null; }
            int chCfg = (chans == 1) ? android.media.AudioFormat.CHANNEL_OUT_MONO
                    : android.media.AudioFormat.CHANNEL_OUT_STEREO;
            int min = AudioTrack.getMinBufferSize(rate, chCfg,
                    android.media.AudioFormat.ENCODING_PCM_16BIT);
            // 缓冲取 2 倍最小量：足够吸收调度抖动，又不至于延迟太大。
            // 原来取 3 倍（42336 字节 ≈ 240ms），延迟偏高。
            int buf = Math.max(min * 2, 12288);
            track = new AudioTrack(AudioManager.STREAM_MUSIC, rate, chCfg,
                    android.media.AudioFormat.ENCODING_PCM_16BIT, buf, AudioTrack.MODE_STREAM);
            track.play();
            log("AudioTrack " + rate + "Hz " + chans + "ch buf=" + buf
                    + " 解码器=" + SbcCodec.available());
        } catch (Throwable t) {
            log("AudioTrack 创建失败: " + t);
        }
    }

    static int rtpHeaderLen(byte[] b) {
        if (b.length < 12) return -1;
        if (((b[0] & 0xff) >> 6) != 2) return -1;
        int cc = b[0] & 0x0f;
        int p = 12 + cc * 4;
        if ((b[0] & 0x10) != 0) {                       // 扩展头
            if (p + 4 > b.length) return -1;
            int el = ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
            p += 4 + el * 4;
        }
        return p;
    }

    static void log(String s) { BtSink.log(s); }
}
