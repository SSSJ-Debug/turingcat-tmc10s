package com.lm.btsink;

import java.io.IOException;

/**
 * 极简 HCI 层：只做 UART(H4) 上的命令发送与事件收取。
 *
 * 【共存版改造 2026-11-24】
 *   原来它自己 open /dev/ttyS1 并起一条读线程。合并进宿主后这是致命的：
 *   宿主已经持有同一个串口，再开一条就是"按字节争夺"，双方都读不全。
 *   所以新增一种"外部通道"模式：
 *     · 写：走注入的 Link（实际落到宿主的 hci.write）
 *     · 读：不自己起线程，由宿主的 dispatch 主动 feedEvent / feedAcl 喂进来
 *   这样 L2cap/Avdtp/Sdp/Media/SbcCodec 全都不用改，只是不再是串口的主人。
 */
public class Hci {

    public static final int TYPE_CMD   = 0x01;
    public static final int TYPE_ACL   = 0x02;
    public static final int TYPE_SCO   = 0x03;
    public static final int TYPE_EVENT = 0x04;

    public interface Listener {
        /** HCI Event（type=0x04），data 为去掉 type 字节后的整包：[code, len, payload...] */
        void onEvent(byte[] data);
        /** ACL 数据（type=0x02），handle 为 12bit 连接句柄，data 为 L2CAP PDU */
        void onAcl(int handle, byte[] data);
    }

    /** 外部通道：把 H4 整包（含 type 字节）写出去 */
    public interface Link {
        int write(byte[] b, int off, int len) throws IOException;
    }

    private final NativeTty tty;
    private final Link link;
    private final Listener listener;
    private volatile boolean running = true;
    private Thread reader;

    /** 独占串口模式（音箱单独跑时用） */
    public Hci(String dev, Listener l) throws IOException {
        tty = new NativeTty();
        if (!tty.open(dev)) throw new IOException("打开串口失败: " + dev);
        this.link = null;
        this.listener = l;
        this.reader = new Thread(new Runnable() {
            public void run() { readLoop(); }
        }, "hci-reader");
        this.reader.setDaemon(true);
        this.reader.start();
    }

    /** 外部通道模式（合并进宿主时用）：不碰串口，只借道写，读由外部喂 */
    public Hci(Link l, Listener listener) {
        this.tty = null;
        this.link = l;
        this.listener = listener;
    }

    public synchronized void send(int type, byte[] pkt) throws IOException {
        byte[] b = new byte[pkt.length + 1];
        b[0] = (byte) type;
        System.arraycopy(pkt, 0, b, 1, pkt.length);
        if (link != null) {
            if (link.write(b, 0, b.length) < 0) throw new IOException("通道写失败");
            return;
        }
        if (tty.write(b, 0, b.length) < 0) throw new IOException("串口写失败");
    }

    /** 发 HCI 命令 */
    public void cmd(int opcode, byte[] params) throws IOException {
        int n = params == null ? 0 : params.length;
        byte[] p = new byte[3 + n];
        p[0] = (byte) (opcode & 0xff);
        p[1] = (byte) ((opcode >> 8) & 0xff);
        p[2] = (byte) n;
        if (n > 0) System.arraycopy(params, 0, p, 3, n);
        send(TYPE_CMD, p);
    }

    /** 发 ACL 数据（L2CAP PDU） */
    public void acl(int handle, int pbFlag, byte[] payload) throws IOException {
        int h = (handle & 0x0fff) | ((pbFlag & 0x3) << 12);
        int n = payload.length;
        byte[] p = new byte[4 + n];
        p[0] = (byte) (h & 0xff);
        p[1] = (byte) ((h >> 8) & 0xff);
        p[2] = (byte) (n & 0xff);
        p[3] = (byte) ((n >> 8) & 0xff);
        System.arraycopy(payload, 0, p, 4, n);
        send(TYPE_ACL, p);
    }

    /**
     * ★ 2026-11-24 新增：Host Number Of Completed Packets (0x0C35)。
     *
     * 规范要求：主机每处理完一个 ACL 包就必须回这个命令，把控制器接收缓冲区还给它。
     * bluedroid 一直在做，我们这个手写主机从来没做过——控制器 RX 缓冲池（BCM 通常只有几个）
     * 用光之后就不再往上送了。现场特征：手机发两条（SDP 信息请求 + L2CAP 连接请求）就再无下文。
     */
    public void hostCompleted(int handle, int count) throws IOException {
        byte[] p = new byte[5];
        p[0] = 0x01;                                   // Num_Handles
        p[1] = (byte) (handle & 0xff);
        p[2] = (byte) ((handle >> 8) & 0xff);
        p[3] = (byte) (count & 0xff);
        p[4] = (byte) ((count >> 8) & 0xff);
        cmd(0x0C35, p);
    }

    // ---------------- 外部喂数据（共存模式） ----------------

    /** 宿主收到 HCI 事件后调用：d = [code, len, payload...] */
    public void feedEvent(byte[] d) {
        try { if (listener != null) listener.onEvent(d); }
        catch (Throwable ex) { log("事件异常 " + ex); ex.printStackTrace(); }
    }

    /** 宿主收到 ACL 后调用：data = L2CAP PDU（已去掉 4 字节 ACL 头） */
    public void feedAcl(int handle, byte[] data) {
        try { if (listener != null) listener.onAcl(handle & 0x0fff, data); }
        catch (Throwable ex) { log("ACL异常 " + ex); ex.printStackTrace(); }
    }

    private int rd(byte[] b, int off) throws IOException {
        int n = tty.read(b, off, b.length - off);
        if (n <= 0) throw new IOException("read " + n);
        return n;
    }

    private int rb() throws IOException {
        int c = tty.readByte();
        if (c < 0) throw new IOException("eof " + c);
        return c;
    }

    private void readLoop() {
        try {
            while (running) {
                int t = tty.readByte();
                if (t < 0) { if (running) Thread.sleep(20); continue; }
                if (t == TYPE_EVENT) {
                    int hdr = rb();
                    int len = rb();
                    byte[] d = new byte[2 + len];
                    d[0] = (byte) hdr;
                    d[1] = (byte) len;
                    int got = 0;
                    while (got < len) got += rd(d, 2 + got);
                    try { if (listener != null) listener.onEvent(d); } catch (Throwable ex) { log("事件异常 " + ex); ex.printStackTrace(); }
                } else if (t == TYPE_ACL) {
                    byte[] h4 = new byte[4];
                    int got = 0;
                    while (got < 4) got += rd(h4, got);
                    int h = (h4[0] & 0xff) | ((h4[1] & 0xff) << 8);
                    int len = (h4[2] & 0xff) | ((h4[3] & 0xff) << 8);
                    if (len > 2048) continue;
                    byte[] d = new byte[len];
                    got = 0;
                    while (got < len) got += rd(d, got);
                    try { if (listener != null) listener.onAcl(h & 0x0fff, d); } catch (Throwable ex) { log("ACL异常 " + ex); ex.printStackTrace(); }
                } else {
                    log("未知包类型 0x" + Integer.toHexString(t));
                }
            }
        } catch (Exception e) {
            if (running) log("读线程退出 " + e);
        }
    }

    static void log(String s) { BtSink.log(s); }

    public void close() {
        running = false;
        try { if (tty != null) tty.close(); } catch (Exception e) {}
    }
}
