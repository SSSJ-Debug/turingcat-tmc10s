package com.lm.btsink;

import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * 蓝牙音箱（A2DP Sink）自研栈
 * 直接在 HCI 串口上说协议，不依赖设备自带的蓝牙栈。
 *
 * 换设备只改配置（btsink.conf / -Dbtsink.hci.dev=...），不用改代码。
 */
public class BtSink implements Hci.Listener, L2cap.Sink {

    static final String DEV = Cfg.get("hci.dev", "/dev/ttyS1");
    static final String LOGF = Cfg.get("log.file", "/data/local/tmp/btsink.log");
    static final String NAME = Cfg.get("bt.name", "蓝牙音箱");

    static FileWriter lw;
    static final SimpleDateFormat TF = new SimpleDateFormat("HH:mm:ss.SSS");

    public static synchronized void log(String s) {
        String line = TF.format(new Date()) + " " + s;
        System.out.println(line);
        try {
            if (lw == null) lw = new FileWriter(LOGF, true);
            lw.write(line + "\n");
            lw.flush();
        } catch (Exception e) {}
    }

    Hci hci;
    L2cap l2;
    Sdp sdp;
    Avdtp avdtp;
    int aclMtu = 672;

    public static void main(String[] a) {
        log("=== btsink start (full A2dpSink) ===");
        try {
            // ★ 移植补丁：原版这里跑的是精简版 BtSink（缺 0x04 Accept、缺 iOS 抢注、
            //   IAC 参数只有 3 字节导致搜不到）。改为运行完整实现 A2dpSink。
            A2dpSink sink = new A2dpSink(null);
            sink.startFull();          // Reset + 完整控制器初始化
            log("已就绪：可被搜索 / 可配对 / SDP 已开（完整版）");
            while (true) Thread.sleep(60000);
        } catch (Throwable t) {
            log("FATAL " + t);
            t.printStackTrace();
        }
    }

    void run() throws Exception {
        hci = new Hci(DEV, this);
        log("串口就绪 " + DEV);
        sdp = new Sdp();
        sdp.build();
        l2 = new L2cap(hci, this, 672);
        avdtp = new Avdtp(l2);
        initController();
        SbcCodec probe = new SbcCodec(2);
        log("SBC 解码器可用=" + SbcCodec.available() + " 句柄=" + (probe != null));
        log("已就绪：可被搜索 / 可配对 / SDP 已开");
        while (true) Thread.sleep(60000);
    }

    void c(int op, byte[] p) throws Exception {
        hci.cmd(op, p);
        try { Thread.sleep(40); } catch (InterruptedException ie) {}
    }

    void initController() throws Exception {
        c(0x0C03, null);                                        // Reset
        byte[] name = new byte[248];
        byte[] nb = NAME.getBytes("UTF-8");
        System.arraycopy(nb, 0, name, 0, Math.min(nb.length, 247));
        c(0x0C13, name);                                        // Write Local Name
        byte[] cod = {0x14, 0x04, 0x24};                         // Audio/Video, Loudspeaker, Audio+Rendering
        c(0x0C24, cod);
        byte[] sp = {0x01};
        c(0x0C56, sp);                                          // SSP enable
        c(0x0C05, null);                                        // Clear event filter
        byte[] em = {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                     (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x3F};
        c(0x0C01, em);                                          // Set Event Mask
        byte[] iac = {0x33, (byte) 0x8B, (byte) 0x9E};          // GIAC
        c(0x0C3F, iac);
        c(0x0C52, eir());                                       // EIR
        byte[] scan = {0x03};
        c(0x0C1A, scan);                                        // 可被发现 + 可被连接
        byte[] auth = {0x00};
        c(0x0C20, auth);
        log("控制器初始化完成 name=" + NAME);
    }

    /** 扩展查询响应：发现标志 + A2DP Sink/A2DP Source UUID + 名称 */
    byte[] eir() {
        byte[] n = NAME.getBytes();
        int total = 4 + 6 + (2 + n.length);
        byte[] d = new byte[240];
        int p = 0;
        d[p++] = 0x02; d[p++] = 0x01; d[p++] = 0x06;
        d[p++] = 0x05; d[p++] = 0x03;                           // 16bit UUID 列表
        d[p++] = 0x0B; d[p++] = 0x11;                           // A2DP Sink
        d[p++] = 0x0C; d[p++] = 0x11;                           // AVRCP Target
        d[p++] = (byte) (n.length + 1); d[p++] = 0x09;
        System.arraycopy(n, 0, d, p, n.length);
        byte[] out = new byte[241];
        out[0] = 0x00;
        System.arraycopy(d, 0, out, 1, 240);
        return out;
    }

    // ---------------- HCI 事件 ----------------

    public void onEvent(byte[] d) {
        int code = d[0] & 0xff;
        try {
            switch (code) {
                case 0x03: { // Connection Complete
                    int status = d[2] & 0xff;
                    int h = (d[3] & 0xff) | ((d[4] & 0xff) << 8);
                    String bd = mac(d, 5);
                    if (status == 0) {
                        l2.setHandle(h);
                        log("ACL 已连接 handle=0x" + Integer.toHexString(h) + " " + bd);
                    } else log("ACL 连接失败 status=" + status + " " + bd);
                    break;
                }
                case 0x05: { // Disconnection Complete
                    log("ACL 断开 reason=" + (d[4] & 0xff));
                    break;
                }
                case 0x0E: {                          // Command Complete
                    if (d.length >= 6) {
                        int op = (d[3] & 0xff) | ((d[4] & 0xff) << 8);
                        int st = d[5] & 0xff;
                        if (st != 0) log("命令 0x" + Integer.toHexString(op) + " 失败 status=0x" + Integer.toHexString(st));
                    }
                    return;
                }
                case 0x0F: return;                    // Command Status
                case 0x13: return;                    // Number Of Completed Packets
                case 0x1B: { // Link Key Request
                    String bd = mac(d, 2);
                    log("LinkKey 请求 " + bd + " → 否定（触发配对）");
                    hci.cmd(0x040C, new byte[]{d[2], d[3], d[4], d[5], d[6], d[7]});
                    break;
                }
                case 0x2B: { // IO Capability Request
                    log("IO Capability 请求 → NoInputNoOutput/JustWorks");
                    byte[] p = new byte[9];
                    System.arraycopy(d, 2, p, 0, 6);
                    p[6] = 0x03;   // 无输入无输出
                    p[7] = 0x00;   // 无 OOB
                    p[8] = 0x00;   // 不需要 MITM
                    hci.cmd(0x042B, p);
                    break;
                }
                case 0x2C: { // User Confirmation Request
                    log("用户确认请求 → 自动接受");
                    hci.cmd(0x042D, new byte[]{d[2], d[3], d[4], d[5], d[6], d[7]});
                    break;
                }
                case 0x2E: { // User Passkey Request
                    log("Passkey 请求 → 否定");
                    hci.cmd(0x042E + 1, new byte[]{d[2], d[3], d[4], d[5], d[6], d[7]});
                    break;
                }
                case 0x36:  // Simple Pairing Complete
                    log("SSP 完成 status=" + (d[2] & 0xff) + " " + mac(d, 3));
                    break;
                case 0x18: { // Link Key Notification
                    log("已收到链路密钥 " + mac(d, 2) + " type=" + (d[8] & 0xff));
                    break;
                }
                case 0x01:  // Inquiry Complete
                    break;
                case 0x02:  // Inquiry Result
                    break;
                case 0x38:  // Link Supervision Timeout Changed
                    break;
                default:
                    log("事件 0x" + Integer.toHexString(code) + " len=" + d.length);
            }
        } catch (Exception e) {
            log("事件处理异常 " + e);
        }
    }

    static String mac(byte[] d, int off) {
        StringBuilder s = new StringBuilder();
        for (int i = 5; i >= 0; i--) {
            s.append(String.format("%02X", d[off + i] & 0xff));
            if (i > 0) s.append(":");
        }
        return s.toString();
    }

    public void onAcl(int handle, byte[] d) {
        l2.aclIn(handle, d);
    }

    // ---------------- L2CAP 上层分发 ----------------

    public void onChannelOpen(int cid, int psm) {
        log("通道打开 cid=" + cid + " psm=0x" + Integer.toHexString(psm));
        if (psm == 0x0019) avdtp.onOpen(cid);
    }

    public void onChannelClose(int cid, int psm) {
        log("通道关闭 cid=" + cid + " psm=0x" + Integer.toHexString(psm));
        if (psm == 0x0019) avdtp.onClose(cid);
        else if (psm != 0x0001) avdtp.onTransportClose(cid);
    }

    public void onChannelData(int cid, int psm, byte[] data) {
        if (psm == 0x0001) {
            byte[] r = sdp.handle(data);
            if (r != null) l2.send(cid, r);
        } else if (psm == 0x0019) {
            avdtp.onSignal(cid, data);
        } else {
            avdtp.onTransport(cid, data);
        }
    }
}
