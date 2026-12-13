package com.lm.btsink;

/**
 * AVDTP 信令（Sink 角色）：Discover / GetCapabilities / SetConfiguration / Open / Start。
 * 媒体传输通道由手机侧发起 L2CAP 连接，我们无条件接受。
 */
public class Avdtp {

    static final int SEID_SNK = 2;

    final L2cap l2;
    int sigCid = -1;
    int transCid = -1;
    boolean streaming;
    Media media;

    // 协商出的 SBC 参数
    int sbcFreq = 44100;
    int sbcBlocks = 16;
    int sbcSubbands = 8;
    int sbcMode = 0;      // 0=MONO 1=DUAL 2=STEREO 3=JOINT
    int sbcAlloc = 0;
    int sbcBitpool = 53;
    int sbcChannels = 2;

    public Avdtp(L2cap l) { l2 = l; }

    /**
     * 信令通道认领。
     * AVDTP 信令和媒体传输在 L2CAP 上**都是 PSM 0x0019**，所以这里只认第一个
     * （信令先建，Discover/SetConfig 都走它）；媒体通道等数据真到了由 onTransport 认领，
     * 这样即使手机反序建通道也不会把信令通道顶掉。
     */
    void onOpen(int cid) {
        if (sigCid < 0) {
            sigCid = cid;
            log("AVDTP 信令通道 cid=" + cid);
            // ★ 2026-12-04：这条通道是我们自己开的 → 由我们打第一枪（Discover）。
            if (cid == weInitCid) {
                weInitCid = -1;
                sendDiscoverCmd(tlNext++);
            }
        } else if (cid == weInitCid) {
            // 我们主动开的那条，晚于手机自己开的信令通道才建成 → 我们这条是多余的。
            // 留着会被当成"媒体通道"把 RTP 塞进 SBC 解码器，声音直接坏掉。
            weInitCid = -1;
            log("AVDTP 我方主动通道 cid=" + cid + " 晚于信令通道 " + sigCid + " → 关闭重复通道");
            l2.close(cid);
        } else if (cid != sigCid) {
            log("AVDTP 媒体通道 cid=" + cid + "（数据到达时自动认领）");
        }
    }

    /** 由本机主动开的信令通道 cid（-1 表示这条通道是手机开的） */
    int weInitCid = -1;
    int tlNext = 1;

    /**
     * 本机作为发起方送 Discover 命令。
     * 帧头：(TL&lt;&lt;4) | (pkt=0)&lt;&lt;2 | mtype=0(Command) —— 所以就是 TL 左移 4 位。
     * AVDTP 信令通道是双向的，Sink 先 Discover 完全合法；iPhone 一直不来开
     * 通道（REA 已证实它读完 SDP 就直接断开），只能我们推它一把。
     */
    void sendDiscoverCmd(int tl) {
        byte[] out = new byte[]{ (byte) ((tl << 4) & 0xf0), 0x01 };
        log("★★ AVDTP 主动发 Discover 命令 tl=" + tl + " cid=" + sigCid
                + " bytes=" + L2cap.hx(out));
        l2.send(sigCid, out);
    }

    void onClose(int cid) {
        if (cid == sigCid) sigCid = -1;
        if (cid == transCid) { transCid = -1; streaming = false; }
    }

    void onTransportClose(int cid) {
        if (cid == transCid) { transCid = -1; streaming = false; log("媒体通道断开"); }
    }

    // ---------------- 信令 ----------------
    void onSignal(int cid, byte[] d) {
        if (d.length < 2) return;
        int b0 = d[0] & 0xff;
        int tl = (b0 >> 4) & 0x0f;
        int pkt = (b0 >> 2) & 0x03;
        int mtype = b0 & 0x03;
        int sig = d[1] & 0x3f;              // 信号 ID 占低 6 位，高 2 位 RFA
        byte[] p = new byte[Math.max(0, d.length - 2)];
        System.arraycopy(d, 2, p, 0, p.length);
        log("AVDTP sig=0x" + Integer.toHexString(sig) + " mtype=" + mtype + " len=" + p.length);
        if (mtype != 0) return;             // 只处理命令
        switch (sig) {
            case 0x01: accept(tl, sig, discover()); break;
            case 0x02: accept(tl, sig, caps(p)); break;
            case 0x03: accept(tl, sig, setConfig(p)); break;
            case 0x04: accept(tl, sig, getConfig(p)); break;
            case 0x06: accept(tl, sig, p); break;         // Open
            case 0x07: streaming = true; accept(tl, sig, p); break; // Start
            case 0x08: streaming = false; accept(tl, sig, p); break;// Close
            case 0x09: streaming = false; accept(tl, sig, p); break;// Suspend
            case 0x0A: accept(tl, sig, p); break;         // Abort
            case 0x0C: accept(tl, sig, caps(p)); break;   // GetAllCapabilities（12）
            case 0x0D: accept(tl, sig, p); break;         // Delay Report（13）
            default:
                log("AVDTP 未支持信号 0x" + Integer.toHexString(sig) + " → Reject");
                reject(tl, sig, 0x19);                     // 不支持该命令
        }
    }

    void accept(int tl, int sig, byte[] payload) {
        byte[] out = new byte[2 + payload.length];
        out[0] = (byte) ((tl << 4) | 0x02);
        out[1] = (byte) sig;
        System.arraycopy(payload, 0, out, 2, payload.length);
        // 发出去的内容必须留痕：AVDTP 的响应格式错一个 bit，手机是静默断开、
        // 不报任何错误码的，没有这行日志就只能靠猜。
        log("AVDTP 回 Accept sig=0x" + Integer.toHexString(sig)
                + " cid=" + sigCid + " bytes=" + L2cap.hx(out));
        l2.send(sigCid, out);
    }

    void reject(int tl, int sig, int err) {
        byte[] out = new byte[]{ (byte) ((tl << 4) | 0x03), (byte) sig, (byte) err };
        l2.send(sigCid, out);
    }

    /**
     * Discover Response：只报一个 SINK 端点。
     *
     * ★★ 2026-12-03 决定性修复 #4（这才是"配不上/已保存"的真凶）★★
     *
     *   现场：手机 SDP 查到 110B → 建 AVDTP 信令通道 → 发 Discover →
     *         我们 1ms 内回 Accept → 手机 31ms 后主动断开该通道 → 从 SDP 重来，
     *         连试 3~4 轮后整条 ACL 断开（reason=0x13 对端主动），
     *         手机界面停在"配对/已保存"，永远不出声。
     *         ★ 注意：手机连 GetCapabilities 都不发，说明它在 Discover 结果上就否了。
     *
     *   原因：SEP 条目第一字节的 bit1 是 **In Use** 标志（1 = 已被占用）。
     *         旧值 0x0A = SEID(2)<<2 | 0x02 → 我们告诉手机"这个音频接收端正在被用着"。
     *         手机只有这一个 SEP，判定"没有可用端点"→ 干净利落地拆通道重试，
     *         不报任何错误码（这也是为什么一直看不到失败原因）。
     *
     *   位定义（BlueKitchen avdtp_acceptor.c send_seps_response +
     *          avdtp_util.c read_signaling_header，双源一致）：
     *      Byte1: [SEID(bit7..2)][InUse(bit1)][RFA(bit0)]   ← 空闲时必须为 0
     *      Byte2: [MediaType(bit7..4)][TSEP(bit3)][RFA]
     *              media_type: 0=Audio 1=Video 2=Multimedia
     *              type:       0=Source 1=Sink（avdtp_sep_type_t 枚举，Sink=1）
     *
     *   正确值：Byte1=0x08（SEID=2、空闲）、Byte2=0x08（Audio + Sink）。
     *   对照 BTstack 源码：command[pos++] = (seid << 2) | (in_use << 1);
     *                     command[pos++] = (media_type << 4) | (type << 3);
     */
    byte[] discover() {
        return new byte[]{ (byte) (SEID_SNK << 2), 0x08 };
    }

    /**
     * GetCapabilities / GetAllCapabilities 响应：媒体传输 + SBC 编解码能力。
     *
     * ★★ 2026-12-03 决定性修复 #5：SBC 能力表**长度和布局全错**。★★
     *
     *   现场：修好 SEP in_use 之后，手机顺利发出 GetCapabilities，
     *         我们 1ms 回包，手机 ~130ms 后照样拆链路 —— 还是"看了就否"。
     *
     *   真相（BlueZ `profiles/audio/a2dp-codecs.h`，小端分支，权威且与
     *         Broadcom/WICED 的 A2D_SBC_* 宏完全一致 —— 我们这颗 BCM4330 就是那套 SDK）：
     *
     *     typedef struct {
     *         uint8_t channel_mode:4;  uint8_t frequency:4;        // 第 1 字节
     *         uint8_t allocation_method:2; uint8_t subbands:2;
     *         uint8_t block_length:4;                              // 第 2 字节
     *         uint8_t min_bitpool;                                 // 第 3 字节
     *         uint8_t max_bitpool;                                 // 第 4 字节
     *     } a2dp_sbc_t;                                            // 共 4 字节
     *
     *   MediaCodec 条目总长 = MediaType(1) + CodecType(1) + 4 = **6**，即 `07 06`。
     *   我上一版按"7 个独立 octet、长度 9"发（`07 09`），手机按 6 字节去解析：
     *   第 3 个字节被当成 min_bitpool、第 4 个当成 max_bitpool，剩下的全是垃圾，
     *   校验直接不过 → 判非法 → 关 AVDTP 连接。日志里就是"回完就断"。
     *
     *   位布局（小端按位域排列）：
     *     字节1 高 4 位 = 采样率: 0x08=16k 0x04=32k 0x02=44.1k 0x01=48k
     *          低 4 位 = 声道  : 0x08=MONO 0x04=DUAL 0x02=STEREO 0x01=JOINT
     *     字节2 高 4 位 = Block : 0x08=4 0x04=8 0x02=12 0x01=16
     *           bit3-2 = 子带  : 0x02=4 0x01=8
     *           bit1-0 = 分配  : 0x02=SNR 0x01=Loudness
     *
     *   故"全支持" = 字节1 0x3F（44.1/48k + 全声道）、字节2 0xFF、min 2、max 53。
     */
    byte[] caps(byte[] p) {
        int seid = (p.length > 0) ? ((p[0] & 0xff) >> 2) : SEID_SNK;
        log("GetCapabilities seid=" + seid);
        /*
         * ★★ 2026-12-03 修复 #7：Max Bitpool 从 53 压到 25。★★
         *
         *   实测：这台机器上蓝牙 ACL 的有效吞吐只有约 23 KB/s（15.2KB/s 净荷
         *   + HCI 开销），而 A2DP 每个包固定 5 帧 = 14.5ms 音频 —— 要覆盖
         *   1 秒就必须 69 包/秒，和包大小无关。
         *     包尺寸 = 5×每帧字节 + 13
         *   于是 bitpool 越大、包越大、每秒能塞的包越少，覆盖时长越短：
         *     bitpool 53 → 608B/包 → 25 包/秒 → 只覆盖 36%（听感"一字一卡"）
         *     bitpool 35 → 423B/包 → 54 包/秒 → 78%
         *     bitpool 25 → 323B/包 → 71 包/秒 → 100% ✓
         *   SBC bitpool 25 立体声约 197kbps，对一只蓝牙音箱完全够听。
         */
        return new byte[]{
                0x01, 0x00,                                   // Media Transport（无参数）
                0x07, 0x06,                                   // Media Codec，长度 **6**（位域打包）
                0x00, 0x00,                                   // Media Type=Audio, Codec=SBC
                0x3F,                                         // 采样率 44.1k+48k | 声道 全支持
                (byte) 0xFF,                                  // Block 4/8/12/16 | 子带 4+8 | 分配 SNR+Loudness
                0x02, 0x19                                    // Min Bitpool 2 / Max Bitpool 25
        };
    }

    /** SetConfiguration：解析 SBC 参数并接受 */
    byte[] setConfig(byte[] p) {
        if (p.length < 2) return new byte[]{0x00, 0x00};
        int acp = (p[0] & 0xff) >> 2;
        int init = (p[1] & 0xff) >> 2;
        // 解析能力
        int i = 2;
        while (i + 1 < p.length) {
            int cat = p[i] & 0xff, len = p[i + 1] & 0xff;
            int v = i + 2;
            if (cat == 0x07 && len >= 6 && v + 5 < p.length) {
                int mediaType = p[v] & 0xff;
                int codec = p[v + 1] & 0xff;
                log("SBC 配置 media=" + mediaType + " codec=" + codec
                        + " 参数=" + L2cap.hx(new byte[]{p[v + 2], p[v + 3],
                        p[v + 4], p[v + 5]}));
                parseSbc(p[v + 2] & 0xff, p[v + 3] & 0xff,
                        p[v + 4] & 0xff, p[v + 5] & 0xff);
            }
            i += 2 + len;
        }
        log("SetConfiguration acp=" + acp + " init=" + init
                + " → " + sbcFreq + "Hz " + sbcChannels + "ch bitpool=" + sbcBitpool);
        if (media != null) media.reconfigure(sbcFreq, sbcChannels);
        // ★ Accept 响应**不能带参数**（规范要求长度为 0）。
        //   原来把 ACP/INT 的 SEID 原样回吐，手机按"带参数的接受"去解析整个响应，
        //   判为畸形 → SetConfiguration 失败 → 后面的 Open/Start 全不下来。
        return new byte[0];
    }

    /**
     * 解析 SBC Codec Info（4 字节位域，BlueZ a2dp_sbc_t）。
     * ★ 2026-12-03 重写：旧代码把 4 个字节当 7 个字段读，协商结果必然全错。
     */
    void parseSbc(int b0, int b1, int minBp, int maxBp) {
        int f = (b0 >> 4) & 0x0f;
        if ((f & 0x08) != 0) sbcFreq = 16000;
        else if ((f & 0x04) != 0) sbcFreq = 32000;
        else if ((f & 0x02) != 0) sbcFreq = 44100;
        else if ((f & 0x01) != 0) sbcFreq = 48000;
        else sbcFreq = 44100;

        int m = b0 & 0x0f;
        if ((m & 0x08) != 0) { sbcMode = 0; sbcChannels = 1; }        // MONO
        else if ((m & 0x04) != 0) { sbcMode = 1; sbcChannels = 2; }   // DUAL
        else if ((m & 0x02) != 0) { sbcMode = 2; sbcChannels = 2; }   // STEREO
        else { sbcMode = 3; sbcChannels = 2; }                        // JOINT

        int b = (b1 >> 4) & 0x0f;
        if ((b & 0x08) != 0) sbcBlocks = 4;
        else if ((b & 0x04) != 0) sbcBlocks = 8;
        else if ((b & 0x02) != 0) sbcBlocks = 12;
        else sbcBlocks = 16;

        int sb = (b1 >> 2) & 0x03;
        sbcSubbands = ((sb & 0x02) != 0) ? 4 : 8;                     // 0x02=4 / 0x01=8
        int al = b1 & 0x03;
        sbcAlloc = ((al & 0x02) != 0) ? 0 : 1;                        // 0=SNR 1=Loudness
        sbcBitpool = maxBp;
        if (sbcBitpool <= 0) sbcBitpool = 53;
    }

    /**
     * GetConfiguration 响应：把**当前协商值**按 4 字节位域完整回出去（总长 6）。
     */
    byte[] getConfig(byte[] p) {
        int freqBits = (sbcFreq == 48000) ? 0x01 : (sbcFreq == 44100) ? 0x02
                     : (sbcFreq == 32000) ? 0x04 : 0x08;
        int modeBits = (sbcChannels == 1) ? 0x08
                     : (sbcMode == 3) ? 0x01 : (sbcMode == 1) ? 0x04 : 0x02;
        int blkBits = (sbcBlocks == 16) ? 0x01 : (sbcBlocks == 12) ? 0x02
                    : (sbcBlocks == 8) ? 0x04 : 0x08;
        int sbBits = (sbcSubbands == 8) ? 0x01 : 0x02;
        int allocBits = (sbcAlloc == 0) ? 0x02 : 0x01;      // 0=SNR, 1=Loudness
        return new byte[]{
                0x01, 0x00,
                0x07, 0x06, 0x00, 0x00,
                (byte) ((freqBits << 4) | modeBits),
                (byte) ((blkBits << 4) | (sbBits << 2) | allocBits),
                0x02,                                              // Min Bitpool
                (byte) (sbcBitpool & 0xff)                         // Max Bitpool
        };
    }

    // ---------------- 媒体 ----------------
    /**
     * 媒体通道数据。
     * ★ 2026-12-03：第一个非信令的 AVDTP 通道就是媒体通道，由这里认领。
     *   原来只有 onChannelOpen(psm=0x0019) 会设 transCid，而媒体通道和信令通道 PSM 相同，
     *   认领逻辑会把 sigCid 顶掉 → 信令不发、媒体不进解码器。
     */
    void onTransport(int cid, byte[] d) {
        if (transCid != cid) {
            if (transCid != -1) { log("收到第二个媒体通道 cid=" + cid + "，忽略"); return; }
            transCid = cid;
            log("媒体传输通道已建立 cid=" + cid + "（" + sbcFreq + "Hz " + sbcChannels + "ch）");
            if (media == null) media = new Media();
            media.start(sbcFreq, sbcChannels);
        }
        if (media != null) media.feed(d);
    }

    static void log(String s) { BtSink.log(s); }
}
