package com.lm.btsink;

import java.io.IOException;

/**
 * A2DP Sink 胶水层 —— 共存模式的核心（2026-11-24）
 *
 * 【v2 修复 2026-11-24 14:30】配对事件码全错，导致"正在配对"卡 30 秒后认证失败。
 *   实证：0x1B(Max Slots Change) 被当成 LinkKey 请求去读 d[7] → 数组越界异常；
 *         0x31(IO Capability Request) / 0x33(User Confirmation) 压根没有对应 case，
 *         控制器等不到主机回复，30 秒后 Simple Pairing Complete status=5(Auth Failure)。
 *   本版按 HCI 规范逐个对正：0x17 LinkKey / 0x31 IO Cap / 0x33 用户确认 / 0x34 Passkey，
 *   并且每个 case 独立 try-catch + 长度校验，任何一个畸形包都不会再打断后面的事件。
 *
 * 背景：宿主的 BLE 业务和蓝牙音箱过去只能二选一，因为 /dev/ttyS1 是单读者资源，
 *      两个进程都 open 就会按字节争夺 HCI 流。但蓝牙规范本来就允许一颗控制器
 *      同时做 LE 扫描（宿主 BLE）和 BR/EDR 音频（音箱）—— 前提是「同一个读者」。
 *
 * 本类就是把音箱栈（L2cap/Avdtp/Sdp/SbcCodec/Media）挂到宿主已有的那条 HCI 上：
 *   · 宿主 dispatch() 把事件/ACL 整包交进来 → feed()
 *   · 本类只负责按需发命令（Write Scan Enable / Local Name / COD / EIR）
 *   · 绝不发 HCI Reset —— 那会把宿主 BLE 的扫描状态一起清掉，宿主 BLE 当场失明
 *
 * 配对策略（用户要求：本机 这边不问、不确认，谁连谁上）：
 *   · IO Capability = NoInputNoOutput，AuthReq = 仅 Bonding（不要求 MITM）
 *     → 对端走 Just Works，手机侧无需输入，本机侧更没有任何框
 *   · 收到 User Confirmation / Passkey 一律自动同意（防御性，正常不会走到）
 *   · 链路密钥落盘 /data/local/tmp/a2dp_keys.txt，第二次起连上即通，连"正在配对"都不出现
 */
public class A2dpSink implements Hci.Listener, L2cap.Sink {

    /** 已出现过的事件码，避免同一种事件刷屏 */
    final java.util.Set<Integer> seenEvents = new java.util.HashSet<Integer>();
    /** 收到的 ACL 包计数，用来判断手机到底有没有发数据 */
    volatile int aclCount = 0;

    static final String NAME = Cfg.get("bt.name", "蓝牙音箱");   // 移植补丁：走配置
    static final String KEY_FILE = Cfg.get("a2dp.keys", "/data/local/tmp/a2dp_keys.txt");
    /** 原始事件流水（排障用）：每个 HCI 事件一行十六进制，超过 256KB 自动轮转 */
    static final String EVT_FILE = Cfg.get("a2dp.evt", "/data/local/tmp/a2dp_evt.log");

    /** 已配对手机的链路密钥：MAC -> 16 字节 key */
    static final java.util.Map<String, byte[]> keys = new java.util.HashMap<String, byte[]>();
    static { loadKeys(); }

    static void loadKeys() {
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader(KEY_FILE));
            String l;
            while ((l = r.readLine()) != null) {
                l = l.trim();
                int eq = l.indexOf('=');
                if (eq <= 0 || eq + 33 > l.length()) continue;
                byte[] k = new byte[16];
                for (int i = 0; i < 16; i++) {
                    k[i] = (byte) Integer.parseInt(l.substring(eq + 1 + i * 2, eq + 3 + i * 2), 16);
                }
                keys.put(l.substring(0, eq).toUpperCase(), k);
            }
        } catch (Throwable t) {
            // 文件不存在属正常（首次运行）
        } finally {
            try { if (r != null) r.close(); } catch (Exception e) {}
        }
    }

    static synchronized void saveKeys() {
        java.io.FileWriter w = null;
        try {
            w = new java.io.FileWriter(KEY_FILE, false);
            for (java.util.Map.Entry<String, byte[]> e : keys.entrySet()) {
                StringBuilder s = new StringBuilder(e.getKey()).append('=');
                for (byte b : e.getValue()) s.append(String.format("%02X", b & 0xff));
                w.write(s.append('\n').toString());
            }
            w.flush();
        } catch (Throwable t) {
            log("保存密钥失败 " + t);
        } finally {
            try { if (w != null) w.close(); } catch (Exception e) {}
        }
    }

    final Hci hci;
    final L2cap l2;
    final Sdp sdp;
    final Avdtp avdtp;

    /** 已建立的经典蓝牙 ACL 句柄（-1 = 未连接）；LE 句柄归宿主管，这里不碰 */
    volatile int brHandle = -1;
    volatile boolean started = false;
    /** 当前连着的手机 MAC（配对回复要用） */
    volatile String peer = null;

    // ─────────────── 给「蓝牙音箱」App 用的状态与控制（2026-12-04） ───────────────
    //
    //  背景：用户要在 本机 屏幕上看到"是哪台设备连着我"，并且能从 本机 主动断开。
    //  这里只加三个只读状态 + 一个断开动作，**不动任何音频路径**：
    //    · 断开走 HCI_Disconnect(0x0406)，reason 0x16 = Local Host Terminated
    //    · 断开后进入 60 秒拒绝窗，手机再 page 进来直接 Reject，避免刚断开又被连上
    //      （手机会自动重连，不拒绝的话用户点了断开，两秒后又连回来）
    /**
     * 用户点了「断开」之后，在这个时刻之前拒绝手机 page 进来。
     *
     * ★★ 2026-12-04 修正：这里原来是一个**永不自动失效的 boolean refuse**。★★
     *
     *   用户点了断开 → refuse=true → 之后每一次 Connection Request 都被
     *   HCI_Reject_Connection_Request(0x040A, reason 0x04) 拒掉，
     *   而 reason 0x04 在手机侧显示的就是"远端设备拒绝/无响应"：
     *   手机一直转圈、连不上、最后自己放弃；本机 这边日志一片安静
     *   （因为 ACL 根本没建起来，A2dpSink 里不会有任何一行"已连接"）。
     *
     *   这就是用户报的"点了断开，再连就一直卡住没反应"的根因。
     *   唯一解除方式是再点一次「允许重连」—— 而用户根本不知道要这么做。
     *
     *   现在改成**时间窗**：只挡 REFUSE_MS（60 秒，足够手机放弃自动回连），
     *   到点自动恢复可连。这样"随时能断开、随时能连上"两头都满足。
     */
    public volatile long refuseUntil = 0L;
    static final long REFUSE_MS = 60000L;

    /** 本次 ACL 建立时刻（ms），未连接为 0 */
    public volatile long connSince = 0;

    /** 最近一次 Write Scan Enable(0x0C1A) 的 status，-1 = 还没发过 */
    public volatile int lastScanEnable = -1;
    /** Read Scan Enable(0x0C19) 读回来的值，-1 = 没读过；bit0=可被搜索 bit1=可被连接 */
    public volatile int scanEnableVal = -1;
    /** Read Current IAC LAP(0x0C38) 读回来的 LAP，-1 = 没读过。必须是 0x9e8b33 才能被搜到 */
    public volatile int iacLap = -1;
    /** 当前 IAC 个数，-1 = 没读过 */
    public volatile int iacNum = -1;

    /** 当前是否处于「拒绝回连」窗口内 */
    public boolean blocking() {
        return System.currentTimeMillis() < refuseUntil;
    }

    /** 音箱总开关：true=可被搜索/可连接；false=彻底不可见（已连的手机不受影响） */
    public volatile boolean speakerOn = true;

    // ================= SDP 侦察（2026-12-04）=================
    // 用途：让本机主动连一台"iPhone 能连"的音箱，把它回的 SDP 响应原始字节整份 dump
    //       出来，和本机自己生成的记录逐字节对比。这是唯一能拿到"苹果认可的字节"的路。
    public volatile boolean spyOn = false;
    /**
     * 配对"二次点火"配额。每次连接建立时置 1。
     * 旧 LinkKey 与手机侧对不上时，第一次 HCI_Authentication_Requested 必然失败(0x06)；
     * 剔除旧 key 后必须再点一次火，控制器才会回 IO Capability Request(0x31) 进入 SSP。
     * 不点第二次，链路永远停在"未认证"，iPhone 就干等到超时报"配对时间太长"。
     */
    public volatile int authRetry = 0;
    /** ★ 2026-12-04：SSP 握手进行中。此期间绝不能再发 Authentication_Requested，
     *  否则会把正在进行的配对打断（实测 iPhone 表现为 26 秒后 status=0x5 配对失败）。 */
    public volatile boolean sspActive = false;
    private volatile String spyAddr = null;
    private volatile int spyHandle = -1;
    private volatile int spyCid = -1;

    /** ★ 2026-12-04：最后一条 SDP 请求的时间戳；0 表示这轮连接还没被查过 SDP */
    public volatile long lastSdpMs = 0;
    /** 这轮连接里我们主动推 AVDTP 的次数（每次新 SDP 轮次清零，上限 3） */
    public volatile int pushN = 0;
    public volatile long lastPushMs = 0;
    /** 当前打开着的 SDP 通道数（0 才算"手机真的读完了"） */
    public volatile int sdpChans = 0;
    /** 本轮连接是否已经"收手"（推成功 / 被拒 / 手机自己开了都会置位） */
    public volatile boolean pushDone = false;

    /* ===== ★ 2026-12-10 苹果连不上的实测修正：三个锚点 + 一道闸 ===== */
    /** 第一次把 A2DP 服务记录（102B）发出去的时刻 —— iOS 从这一刻开始
     *  才把 AVDTP 端点注册到 L2CAP，是推手唯一可靠的起跑线 */
    public volatile long a2dpSeenMs = 0;
    /** SDP 通道全部关闭的时刻（兜底窗口用） */
    public volatile long sdpClosedMs = 0;
    /** 认证是否已成功。没认证完绝不推：实测推在认证前会把对端认证拖到 30 秒超时
     *  （安卓 status=0x13） */
    public volatile boolean authOk = false;
    /** 本轮已被拒绝的次数（上限 2，防止把 iPhone 逼爆） */
    public volatile int refuseN = 0;
    private volatile boolean pushThreadOn = false;
    private final StringBuilder spyBuf = new StringBuilder();

    static byte[] mac2bytes(String s) {
        String[] q = s.split(":");
        byte[] o = new byte[6];
        for (int i = 0; i < 6; i++) o[i] = (byte) Integer.parseInt(q[i].trim(), 16);
        return o;
    }

    public String sdpSpy(String macStr) {
        spyOn = true;
        spyAddr = macStr;
        spyHandle = -1;
        spyCid = -1;
        spyBuf.setLength(0);
        byte[] a = mac2bytes(macStr);
        byte[] p = new byte[13];
        for (int i = 0; i < 6; i++) p[i] = a[5 - i];   // BD_ADDR 低字节在前
        p[6] = (byte) 0x18; p[7] = (byte) 0xCC;        // Packet_Type DM1|DH1|DM3|DH5
        p[8] = 0x02;                                   // Page_Scan_Repetition_Mode = R2
        p[9] = 0x00;
        p[10] = 0x00; p[11] = 0x00;                    // Clock_Offset
        p[12] = 0x01;                                  // Allow_Role_Switch
        try {
            hci.cmd(0x0405, p);
        } catch (Throwable t) {
            return "ERR " + t;
        }
        return "SPY START " + macStr + "（约 15 秒后读 A2DPSPYLOG）";
    }

    public String spyText() {
        if (spyBuf.length() == 0) return "(还没收到数据 handle=" + spyHandle + " cid=" + spyCid + ")";
        return spyBuf.toString();
    }


    /** 调试开关：每次连接后自动发 6 条 L2CAP ECHO 探针（生产环境保持 false） */
    static final boolean DEBUG_PROBE = false;

    /** 拒绝窗口还剩几秒（0 = 不拒绝） */
    public int refuseRemain() {
        long left = refuseUntil - System.currentTimeMillis();
        return left <= 0 ? 0 : (int) ((left + 999) / 1000);
    }

    public A2dpSink(Hci.Link link) throws java.io.IOException {
        // ★ 移植补丁：link == null 表示"独立运行"，由 Hci 自己打开串口并起读线程。
        //   原版只支持嵌入式（外部喂数据），导致 BtSink.main 跑的是精简版。
        hci = (link == null) ? new Hci(Cfg.get("hci.dev", "/dev/ttyS1"), this)
                             : new Hci(link, this);
        sdp = new Sdp();
        sdp.build();
        l2 = new L2cap(hci, this, 672);
        avdtp = new Avdtp(l2);
    }

    /**
     * 共存模式的**完整**芯片初始化（2026-12-04）。
     *
     * 为什么必须有这一层：
     *   共存版原来的起点是 `start()`，它只做「增量配置」——直接写名字/COD/扫描参数。
     *   这条路径继承了 bluedroid 被冻结前留下的隐藏状态（它把 Connectable /
     *   Discoverable / 扫描单元全设成"关"），**单靠后面几条 Write Scan Enable 扳不回来**：
     *   `Read Scan Enable` 读回来是 3（命令确实被接受），但控制器内部扫描单元没开，
     *   手机那边就是**彻底搜不到**。技术档案「根因 4」记录过同一个坑：
     *   "删掉 Reset → 两台手机完全搜不到"，当时就是把 Reset 加回去才恢复可见性。
     *
     * 独立版 `startStandalone()` 一直有 Reset，所以独立版一直是好的；
     * 共存版为了不打掉宿主的 LE 扫描才刻意避开 Reset —— 结果把这个前提一起丢了。
     *
     * 正确做法（本方法）：Reset 照发，但 Reset 之后立刻把主机侧初始化补齐，
     * 再由调用方 restoreScan() 重新布防 LE 扫描。两者互不覆盖：
     *   0x0C03 Reset        → 控制器回到干净上电态，参数才真正生效
     *   0x0C33 Host Buf Size→ 不声明，控制器按最小缓冲节流，A2DP 收多少丢多少
     *   0x0C05 / 0x0C01     → 事件过滤 + 事件掩码全开（否则收不到 Inquiry/Conn 事件）
     *   0x0C20              → 关 legacy 认证，走 SSP Just Works
     *   0x2001 LE Event Mask→ **Reset 把 LE 事件掩码清成 0**，不补这条宿主收不到
     *                          LE Advertising Report，宿主的 BLE 业务当场失明。这条是共存版
     *                          独有的一步，独立版不需要。
     */
    public void startFull() {
        if (started) return;
        c(0x0C03, null);                                          // HCI Reset（不可省）
        c(0x0C33, new byte[]{0x00, 0x04, (byte) 0xFF, 0x08, 0x00, 0x00, 0x00});
        c(0x0C05, new byte[]{0x00, 0x00, 0x00});                    // Set Event Filter = Clear All（Realtek 要求 3 字节）
        c(0x0C01, new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                             (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x3F});
        c(0x0C20, new byte[]{0x00});                              // Authentication Enable = off
        c(0x2001, new byte[]{0x1F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00}); // LE Event Mask
        start();
    }

    /** 启动 BR/EDR 侧。只做增量配置，避开 Reset（见类注释） */
    public void start() {
        if (started) return;
        try {
            byte[] name = new byte[248];
            byte[] nb = NAME.getBytes("UTF-8");
            System.arraycopy(nb, 0, name, 0, Math.min(nb.length, 247));
            c(0x0C13, name);                                  // Write Local Name
            c(0x0C24, new byte[]{0x14, 0x04, 0x24});          // COD: Audio/Video, Loudspeaker
            c(0x0C56, new byte[]{0x01});                      // Write Simple Pairing Mode = enabled
            // ★★ 2026-12-04 决定性修复：这条命令的参数是 4 字节，不是 3 字节 ★★
            //
            //   Write_Current_IAC_LAP 的参数是 Num_Current_IAC(1) + IAC_LAP(3) = 4 字节。
            //   共存版原来只给了 3 字节 LAP {0x33,0x8B,0x9E}，控制器把第一个字节 0x33
            //   当成"当前有 0x33=51 个 IAC"，参数长度对不上 → **GIAC 根本没设进去**。
            //   IAC 不对 = 设备不响应手机的 general inquiry = **手机完全搜不到这台设备**，
            //   而且 Read Scan Enable 照样读回 3、Write Scan Enable 照样 status=0，
            //   日志里一片祥和 —— 这就是这个 bug 拖了这么久的原因。
            //   独立版（黄金版）早就修成了 4 字节，共存版这份拷贝漏了。
            c(0x0C3A, new byte[]{0x01, 0x33, (byte) 0x8B, (byte) 0x9E}); // Num=1, GIAC=0x9E8B33
            c(0x0C52, eir());                                 // Write Extended Inquiry Response

            // ★★ 2026-12-03 共存关键修复 #2：射频时隙不能超配 ★★
            //
            //   原来给的是 Page 320ms/160ms(50%) + Inquiry 640ms/160ms(25%)，
            //   加上宿主 LE 扫描 160ms/80ms(50%)：
            //        50% + 25% + 50% = 125%
            //   这颗 BCM4330 是单射频双模，物理上排不开。控制器的调度策略是
            //   **优先保证经典蓝牙的 page scan，直接牺牲 LE 扫描** ——
            //   于是宿主 BLE 当场失明（广播计数冻结、扫描间隔一路涨）。
            //   这就是"音箱一开 BLE 就不灵"的真正机制。
            //
            //   现在压到：
            //        Page    320ms/ 80ms = 25%   ← 保持，连接够用
            //        Inquiry 640ms/160ms = 25%   ← 2026-12-04 从 12.5% 抬回来
            //        LE      160ms/ 80ms = 50%   ← 不动，BLE 优先
            //        合计                      100%
            //   Inquiry 12.5% 时手机要扫很久才撞上，实测"完全搜不到"有一部分是它；
            //   抬到 25% 与黄金版一致（黄金版正是 25% 起就已经能稳定被搜到）。
            c(0x0C1C, new byte[]{0x00, 0x02, (byte) 0x80, 0x00});    // Page Scan: 320ms / 80ms（25%）
            c(0x0C1E, new byte[]{0x00, 0x04, 0x00, 0x01});           // Inquiry Scan: 640ms / 160ms（25%）

            // 连接接受超时 0x2000×0.625ms = 5.12s（默认 8s，够，这里显式写死避免芯片差异）
            c(0x0C16, new byte[]{0x00, 0x20});
            // 链路监督超时(0x0C28) 不能在未连接时发：实测返回 0x12(Invalid Params)。
            // 已移到 Connection Complete 之后再发（那里才有合法 handle）。

            // Write Scan Enable(0x0C1A)：bit0=Inquiry bit1=Page bit2=LE(已废弃)
            //
            //   实测这颗 BCM4330 **只接受低两位**：
            //     写 0x07 → status=0x12 (Invalid HCI Command Parameters)，整条被拒
            //     写 0x03 → status=0，正常生效
            //   LE 扫描从 Core Spec 4.0 起就由独立的 0x200B/0x200C 控制，
            //   与这里无关（这一点已由"射频时隙"那处修复验证：
            //   0x0C1A 没变但广播照样停，说明停摆原因是时隙超配而非本位）。
            c(0x0C1A, new byte[]{0x03});                      // Inquiry + Page
            started = true;
            log("BR/EDR 已开启：可被搜索 / 可被连接 / 免确认配对 name=" + NAME);
            startScanWatchdog();
        } catch (Throwable t) {
            log("BR/EDR 启动失败 " + t);
        }
    }

    /** 已完成命令：opcode -> status（Command Complete 回填） */
    final java.util.Map<Integer, Integer> cmdDone = new java.util.HashMap<Integer, Integer>();
    final Object cmdLock = new Object();

    /**
     * 可发现性看门狗（2026-12-04 新增）。
     *
     * 为什么需要：这颗 BCM4330 的命令队列只有 1~4 条深，Write Scan Enable(0x0C1A)
     * 一旦被静默丢掉，表现就是"名字搜得到、永远 page 不进来"或者干脆整台设备
     * 从别人的蓝牙列表里消失 —— 而且日志里一点异常都没有（见类顶部 v2 注释里
     * 那次"扫描已恢复 st=0 但就是连不上"的事故）。
     *
     * 这里每 60 秒在没有连接的情况下重申一次（值相同，控制器侧是幂等 no-op，
     * 不占空口、不影响 LE 扫描），把"被丢掉"这件事自愈掉。
     * 有连接时不动，避免干扰音频时隙。
     */
    void startScanWatchdog() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                int n = 0;
                while (true) {
                    try { Thread.sleep(60000L); } catch (Throwable ignored) { return; }
                    if (!started) continue;
                    if (!speakerOn) continue;        // 用户关掉音箱了，别偷偷打开
                    if (brHandle >= 0) continue;          // 连着手机时不碰
                    try {
                        c(0x0C1A, new byte[]{0x03});
                        if (++n % 30 == 0) log("可搜索性看门狗：已重申 " + n + " 次，scan="
                                + scanEnableVal + " write=" + lastScanEnable);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "A2dpScanKeep");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 发一条 HCI 命令并**等它的 Command Complete**。
     *
     * ★ 2026-12-03：原来只 sleep 40ms 就发下一条。
     *   BCM4330 的命令队列只有 1~4 条深，LE 扫描期间处理更慢，连发 7 条会被静默丢弃。
     *   最要命的是 Write Scan Enable 一旦被丢，就是"名字搜得到、永远 page 不进来"，
     *   而且日志里一片祥和 —— 这正是这个 bug 拖了这么久的原因。
     *   现在每条命令都等到确认，status 非 0 直接落日志。
     */
    void c(int op, byte[] p) {
        try {
            synchronized (cmdLock) { cmdDone.remove(Integer.valueOf(op)); }
            hci.cmd(op, p);
            long end = System.currentTimeMillis() + 800;
            synchronized (cmdLock) {
                while (!cmdDone.containsKey(Integer.valueOf(op))) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) {
                        log("命令 0x" + Integer.toHexString(op) + " 无 Command Complete（超时）");
                        return;
                    }
                    try { cmdLock.wait(left); } catch (InterruptedException ie) {}
                }
                int st = cmdDone.remove(Integer.valueOf(op)).intValue();
                if (st != 0) {
                    log("命令 0x" + Integer.toHexString(op) + " 失败 status=0x" + Integer.toHexString(st));
                }
            }
        } catch (Throwable t) {
            log("命令 0x" + Integer.toHexString(op) + " 异常 " + t);
        }
    }

    /** 扩展查询响应：发现标志 + A2DP Sink/AVRCP Target UUID + 名称 */
    /**
     * 主动请求认证（HCI_Authentication_Requested 0x0411）。
     *
     * 为什么必须由我们发起：iOS 连上后只做 SDP，然后**死等设备侧发起配对**。
     * 安卓会自己发起（所以红米一直能用），这就是"安卓通、苹果不通"的分水岭之一。
     * 真音箱（含几十块钱那种）连上就自己请求认证，iPhone 才会走 SSP。
     *
     * 有密钥 → 控制器回 Link Key Request(0x17) → 我们回 key → 链路加密；
     * 无密钥 → 控制器回 IO Capability Request(0x31) → 回 NoInputNoOutput → Just Works。
     */
    void requestAuth(int h) {
        try {
            log("主动请求认证 handle=0x" + Integer.toHexString(h) + "（配对点火）");
            hci.cmd(0x0411, new byte[]{(byte) (h & 0xff), (byte) ((h >> 8) & 0xff)});
        } catch (Throwable t) {
            log("请求认证发送失败 " + t);
        }
    }

    byte[] eir() {
        byte[] n = NAME.getBytes();
        byte[] d = new byte[240];
        int p = 0;
        // Flags: LE General Discoverable(bit1) + Simultaneous LE&BR/EDR Controller(bit3) + Host(bit4)
        // 绝不能用 0x06 —— 那会置位 bit2 "BR/EDR Not Supported"，手机会把本机当纯 LE 设备，
        // 经典配对流程直接走错分支，表现就是"正在配对"卡死后消失。
        d[p++] = 0x02; d[p++] = 0x01; d[p++] = 0x1A;
        // ★ 2026-12-04 补齐：Apple 配件指南 §10.5 Extended Inquiry Response
        //   "Every accessory ... must provide ... The Local Name ... **and The TX Power Level**."
        //   我们之前只放了名字，缺 0x0A(TX Power Level)。这一条也是 must。
        d[p++] = 0x02; d[p++] = 0x0A; d[p++] = 0x00;   // TX Power Level = 0 dBm
        d[p++] = 0x05; d[p++] = 0x03;
        d[p++] = 0x0B; d[p++] = 0x11;   // A2DP Sink
        d[p++] = 0x0C; d[p++] = 0x11;   // AVRCP Target
        d[p++] = (byte) (n.length + 1); d[p++] = 0x09;
        System.arraycopy(n, 0, d, p, n.length);
        byte[] out = new byte[241];
        out[0] = 0x00;
        System.arraycopy(d, 0, out, 1, 240);
        return out;
    }

    // ---------------- 宿主喂数据的入口 ----------------

    /** p 是完整 H4 包（p[0] 为包类型），n 为有效长度 */
    public void feed(byte[] p, int n) {
        if (n < 1) return;
        int t = p[0] & 0xFF;
        if (t == 0x04) {
            if (n < 3) return;
            byte[] d = new byte[n - 1];
            System.arraycopy(p, 1, d, 0, n - 1);
            hci.feedEvent(d);
        } else if (t == 0x02) {
            if (n < 5) return;
            int h = (p[1] & 0xFF) | ((p[2] & 0xFF) << 8);
            // ★ 2026-12-03：PB 标志必须一起传下去。
            //   bit12-13：0b10/0b00 = 一个上层消息的首片；0b01 = 续片。
            //   续片的 payload 里**没有** L2CAP 头，硬当首片解析会把媒体数据读成
            //   "长度 8000 / CID 0x9C9C"，整条通道瞬间失步（表现：连上了但一点声都没有）。
            int pb = (h >> 12) & 0x3;
            int len = (p[3] & 0xFF) | ((p[4] & 0xFF) << 8);
            if (len <= 0 || n < 5 + len) return;
            byte[] d = new byte[len];
            System.arraycopy(p, 5, d, 0, len);
            int c = ++aclCount;
            log("ACL#" + c + " handle=0x" + Integer.toHexString(h & 0x0FFF)
                    + " pb=" + pb + " len=" + len);
            rxHex(d, len);
            l2.aclIn(h & 0x0FFF, pb, d);
            // 归还控制器接收缓冲（不回的话控制器很快就再也不往上送了）
            try { hci.hostCompleted(h & 0x0FFF, 1); } catch (Throwable ignore) { }
        }
    }

    public boolean isStarted() { return started; }

    /**
     * 回声探针：连上之后每 2 秒往信令通道 (CID=1) 发一个 L2CAP Echo Request。
     *
     * 这是为了把"到底哪一头哑了"这件事一次性钉死：
     *   · 收到 ECHO 回包  → 链路双向通、手机 L2CAP 活着 → 问题在我们回的内容上；
     *   · 一直没回包      → 我们的 ACL 根本没落到手机上 → 问题在芯片/共存/空中。
     * 之前只能看见"手机发两条就没声了"，两种可能都解释得通，只能靠这个分辨。
     */
    void probeStart() {
        new Thread(new Runnable() {
            public void run() {
                try {
                    for (int i = 1; i <= 6; i++) {
                        Thread.sleep(1500);
                        if (brHandle < 0) break;
                        l2.probeEcho(i);
                    }
                } catch (Throwable t) {
                    // 探针失败不影响业务
                }
            }
        }, "A2dpProbe").start();
    }

    // ---------------- Hci.Listener ----------------

    public void onEvent(byte[] d) {
        int code = d[0] & 0xff;
        evtDump(d);
        try {
            handleEvent(code, d);
        } catch (Throwable e) {
            // 关键：单个畸形事件绝不能把后面的配对事件一起带走
            log("事件 0x" + Integer.toHexString(code) + " 处理异常 " + e);
        }
    }

    private void handleEvent(int code, byte[] d) throws Exception {
        switch (code) {
            case 0x03: { // Connection Complete（经典 ACL 连接建立）
                if (d.length < 13) return;
                int status = d[2] & 0xff;
                int h = (d[3] & 0xff) | ((d[4] & 0xff) << 8);
                String bd = mac(d, 5);
                // ★ 必须校验地址！原来只看 spyOn，导致侦察开启后**任何**设备来连都会
                //   被当成侦察链路拦截并 return，配对/SDP 全跳过 —— 现场表现就是
                //   "Mac 一直转圈连不上、iPhone 也连不上"。侦察只对指定目标生效。
                String spyKey = spyAddr == null ? "" : spyAddr.replace(":", "").toUpperCase();
                String bdKey = bd == null ? "" : bd.replace(":", "").toUpperCase();
                if (spyOn && spyHandle < 0 && status == 0 && spyKey.length() > 0 && spyKey.equals(bdKey)) {
                    spyHandle = h;
                    spyCid = l2.connect(0x0001);
                    log("SPY 连接建立 handle=" + h + " " + bd + " → 发 SDP 通道 cid=" + spyCid);
                    return;   // 侦察链路，不当作手机连接处理
                }
                // d[11] = Link_Type：0x00=SCO 0x01=ACL 0x02=eSCO。
                // 只认 ACL —— 万一来个 SCO 事件，把它的 handle 当成 brHandle
                // 会让后面所有 L2CAP 数据发到错误的链路上去（宿主 BLE 也会被带歪）。
                int linkType = d[11] & 0xff;
                if (linkType != 0x01) {
                    log("Connection Complete link_type=" + linkType + "（非 ACL），忽略 " + bd);
                    return;
                }
                if (status == 0) {
                    brHandle = h & 0x0FFF;
                    peer = bd;
                    connSince = System.currentTimeMillis();
                    lastSdpMs = 0;
                    pushN = 0;
                    lastPushMs = 0;
                    pushDone = false;
                    sdpChans = 0;
                    a2dpSeenMs = 0;
                    sdpClosedMs = 0;
                    authOk = false;
                    refuseN = 0;
                    l2.lastOutRefuseMs = 0;
                    startPushWatch();
                    l2.setHandle(brHandle);
                    // ★ 新链路 = 全新起点：把上一条 ACL 留下的通道残骸全扫掉，
                    //   否则反复断连重连之后 nextCid 会一路涨、残留的 psm=0x19
                    //   还会让推手误判"已有信令通道"从而不再推 → 重连必失败。
                    l2.reset("新链路建立");
                    log("手机已连接 handle=0x" + Integer.toHexString(brHandle) + " " + bd);

                    // ★★★ 2026-12-04 决定性修复（iPhone 配对不成功）★★★
                    //
                    //   现场证据（11:27:28 那次，全量 HCI 抓包）：
                    //     +0.0s  Connection Complete
                    //     +3.2s  SDP ServiceSearch → 我们回 2 条记录（字节合规）
                    //     +3.3s  SDP ServiceAttribute → 我们回 100 字节（字节合规）
                    //     +3.5s  iPhone 主动关掉 SDP 通道（说明它确实收到了）
                    //     +4.6s  Disconnection Complete reason=0x13
                    //   这 4.6 秒里，控制器送上来**唯一**的事件是 Max Slots / Link Supervision /
                    //   Num Completed —— 一条 Link_Key_Request(0x17)、一条 IO_Capability_Request(0x31)
                    //   都没有。也就是说：**iPhone 从头到尾没有发起配对，我们也没有**。
                    //
                    //   安卓是自己发起认证的（所以红米一直能连），iOS 不会——它在等
                    //   「音频设备」主动请求认证。真音箱（哪怕几十块钱那种）连上就自己发
                    //   HCI_Authentication_Requested，iPhone 才会往下走 SSP。
                    //   我们这颗手写栈从来没发过这条命令，于是两边互相等，iPhone 等到超时
                    //   就报「配对不成功 / 配对时间太长」并把 ACL 断掉。
                    //
                    //   · 有密钥 → 控制器回 Link Key Request(0x17) → 我们回密钥 → 链路加密
                    //   · 无密钥 → 控制器回 IO Capability Request(0x31) → 回 NoInputNoOutput
                    //             → SSP Just Works → 保存密钥
                    //   两条路都已实现，只差这一步"点火"。
                    authRetry = 1;
                    sspActive = false;
                    requestAuth(brHandle);

                    // ★★ 2026-12-03 卡顿根治：Broadcom 专有命令 Set ACL Priority ★★
                    //
                    //   现象（独立版实测）：链路能通、RSSI 0dBm 极佳、串口零异常、
                    //   CPU 只占 5%，但 RTP 丢包 51%，听感"一个字一卡"。
                    //   根因：BCM4330 把 A2DP 的 ACL 链路按默认（低）优先级排队，
                    //   和 Wi-Fi/LE 扫描争时隙时直接丢媒体包，不报错也不重传。
                    //
                    //   0xFC57 = OGF 0x3F(Broadcom 专有) / OCF 0x57，参数 0x01 = 高优先级。
                    //   两种参数形式都发一遍（不同固件版本认的不一样）：
                    //     · {0x01}                     —— 全局默认优先级
                    //     · {handle_lo, handle_hi, 1}  —— 针对这条 ACL
                    //   独立版实测两条都 status=0，发出后丢包 1042 → 0。
                    //
                    //   共存场景下这条命令更关键：LE 扫描每 160ms 占 80ms 射频，
                    //   不把 ACL 提到高优先级，媒体包会被扫描窗口挤掉。
                    hci.cmd(0xFC57, new byte[]{0x01});
                    hci.cmd(0xFC57, new byte[]{(byte) (brHandle & 0xff),
                            (byte) ((brHandle >> 8) & 0xff), 0x01});

                    // Write Link Supervision Timeout(0x0C28)：handle(2) + timeout(2)
                    //   0x8000 × 0.625ms = 20.48s（A2DP 断流容忍度的通用值）
                    hci.cmd(0x0C28, new byte[]{(byte) (brHandle & 0xff),
                            (byte) ((brHandle >> 8) & 0xff), 0x00, (byte) 0x80});

                    // ★ 2026-12-04：ECHO 探针原来是**每次连上都无条件发 6 条**（调试遗留）。
                    //   这是我们主动往刚连上的手机发 L2CAP Echo Request，属于多余刺激，
                    //   iPhone 这种挑剔的对端在 SDP 阶段本来就脆，别再添乱。
                    //   要排查"链路哪一头哑了"时才把 DEBUG_PROBE 打开。
                    if (DEBUG_PROBE) probeStart();
                    // Write Link Policy Settings(0x0C2A)：handle(2) + policy(2)
                    //   0x0005 = Enable Role Switch + Enable Park，**故意不含 Sniff(bit2)**。
                    //   一旦链路进 Sniff，控制器会把音频时隙降到几百 ms 一次，
                    //   表现就是规律性的"每隔一会儿卡一下"。
                    // ★ 2026-12-04 按 Apple 配件指南 §10.3 改正：
                    //   "Must accept requests for sniff mode and support all valid parameters."
                    //   链路策略位：0x01=允许角色切换  0x02=Hold  0x04=Sniff  0x08=Park。
                    //   之前写成 0x01（把 Sniff 关掉了），等于拒绝 iOS 的 sniff 请求，
                    //   这与苹果的 must 冲突。恢复 0x05 = 角色切换 + Sniff。
                    //   注：流媒体期间由主端（手机）决定不进 sniff，不会影响音质。
                    hci.cmd(0x0C2A, new byte[]{(byte) (brHandle & 0xff),
                            (byte) ((brHandle >> 8) & 0xff), 0x05, 0x00});
                } else {
                    log("连接失败 status=" + status + " " + bd);
                }
                return;
            }
            case 0x04: { // Connection Request —— 从设备收到 page，必须显式 Accept
                {
                    StringBuilder sb = new StringBuilder("0x04 进入 len=" + d.length + " 原始=");
                    for (int i = 0; i < d.length && i < 20; i++) sb.append(String.format("%02x ", d[i] & 0xff));
                    log(sb.toString());
                }
                if (d.length < 8) return;
                String bd = mac(d, 2);
                // ★ 用户在 本机 上点了「断开」：在窗口内拒绝重连，否则手机会立刻自动连回来
                if (blocking()) {
                    log("收到连接请求 " + bd + " → Reject（断开保护中，剩 "
                            + refuseRemain() + " 秒）");
                    byte[] rj = new byte[7];
                    System.arraycopy(d, 2, rj, 0, 6);
                    rj[6] = 0x04;            // 0x04 = Connection Rejected due to limited resources
                    hci.cmd(0x040A, rj);     // Reject Connection Request
                    return;
                }
                log("收到连接请求 " + bd + " → Accept(remain slave)");
                byte[] p = new byte[7];
                System.arraycopy(d, 2, p, 0, 6);
                p[6] = 0x01;                 // role=1：保持从设备（音频链路的标准角色）
                hci.cmd(0x0409, p);          // Accept Connection Request
                return;
            }
            case 0x05: { // Disconnection Complete
                // 结构：[code][len][status][handle_lo][handle_hi][reason]
                int reason = d.length > 5 ? (d[5] & 0xff) : -1;
                log("已断开 status=" + (d.length > 2 ? (d[2] & 0xff) : -1)
                        + " reason=" + reason
                        + "（0x13=对端主动 0x16=本机主动 0x08=超时 0x05=认证失败 0x06=密钥丢失）");
                // ★ 2026-12-04：认证失败 / 密钥丢失 = 两边密钥对不上（多半是手机端
                //   "忽略此设备"后我们这边还留着旧 key）。此时必须把旧 key 丢掉，
                //   否则下一次连接还会拿旧 key 去应答，手机端永远报"密钥不正确"。
                if (reason == 0x05 || reason == 0x06) {
                    dropKey(peer, "断开原因 0x" + Integer.toHexString(reason));
                    refuseUntil = 0;      // 顺手解掉断开保护，让手机能立刻重试
                }
                brHandle = -1;
                connSince = 0;
                // ★ 2026-12-04：必须把 AVDTP 的"还剩哪条通道"清干净。
                //   上一轮如果是被手机硬断（reason=0x13），sigCid 会残留，
                //   下一次连接时推手看到 sigCid>0 就直接跳过 —— 表现就是
                //   "第二次连不上了"。链路都没了，这些号一个都不该留。
                avdtp.sigCid = -1;
                avdtp.transCid = -1;
                avdtp.streaming = false;
                avdtp.weInitCid = -1;
                sdpChans = 0;
                l2.reset("链路断开");
                pushDone = false;
                pushN = 0;
                lastPushMs = 0;
                a2dpSeenMs = 0;
                sdpClosedMs = 0;
                authOk = false;
                refuseN = 0;
                l2.lastOutRefuseMs = 0;
                return;
            }
            case 0x06: { // Authentication Complete
                // ★★ 2026-12-04 修复：这颗 BCM4330 的 Authentication Complete 是
                //   **蓝牙 4.0 之后的新格式**：status(1) + handle(2)，一共 3 字节，
                //   根本没有 BD_ADDR。旧代码写的是 `d.length < 11 → return` 并按
                //   「status + bdaddr(6)」解析，于是这段处理在真机上**从来没执行过**
                //   （现场日志里一条「认证完成」都没有，就是证据）。
                //   现在两种格式都兼容，并且认证成功后主动发起链路加密 —— 见下。
                if (d.length < 4) return;
                int st = d[2] & 0xff;
                int plen = d[1] & 0xff;
                int h = -1;
                String bd = null;
                if (plen >= 6) {                    // 老格式：status + bdaddr(6)
                    h = brHandle;
                    bd = mac(d, 3);
                } else {                            // 新格式：status + handle(2)
                    h = (d[3] & 0xff) | ((d[4] & 0xff) << 8);
                    bd = peer;
                }
                log("认证完成 status=0x" + Integer.toHexString(st)
                        + " handle=0x" + Integer.toHexString(h) + " " + bd);
                authOk = (st == 0);
                // ★★ 真音箱配对完之后链路一定是**加密**的，我们这条链路从来没加密过 ★★
                //   现场证据：所有会话里一条 EVT 08(Encryption Change) 都没有。
                //   iOS 在 SDP 之后会等约 1.1 秒然后断开、且期间一个包都不发 ——
                //   正是「profile 要起但链路条件不满足」的样子。
                //   认证成功就用现有 link key 主动开启加密（幂等，已加密时会返回错误码，无副作用）。
                if (st == 0 && h >= 0) {
                    try {
                        c(0x0413, new byte[]{(byte) (h & 0xff), (byte) ((h >> 8) & 0xff), 0x01});
                        log("主动发起链路加密 handle=0x" + Integer.toHexString(h));
                    } catch (Throwable t) {
                        log("发起加密失败 " + t);
                    }
                }
                // ★ 2026-12-04：认证失败说明两边密钥已经对不上（典型场景：用户在手机
                //   「已配对的设备」里忽略了 本机，而 /data/local/tmp/a2dp_keys.txt 还留着旧 key）。
                //   不把旧 key 删掉，手机每次连都会报"密钥/PIN 不正确"，永远连不上。
                if (st != 0) {
                    dropKey(bd, "认证失败 status=0x" + Integer.toHexString(st));
                    refuseUntil = 0;
                    // ★ 2026-12-04 二次点火（iPhone「配对时间太长」的根因）★
                    //   现场：iPhone 15:40:30 连上 → 我们有旧 key 直接回 → 认证 status=0x6
                    //   （PIN or Key Missing）→ 旧代码只 dropKey 就 return，从此不再发起认证。
                    //   控制器因此永远不会送 IO Capability Request(0x31)，SSP 一次都没跑过，
                    //   iPhone 那边一直等配对完成 → 超时 → 报「配对时间太长」并主动断开。
                    //   正确做法：剔除旧 key 后延迟 300ms 再点一次火，
                    //   这次 Link Key 未命中 → 回 Negative Reply(0x040C) → 控制器进 SSP。
                    if (authRetry > 0 && h >= 0 && !sspActive) {
                        authRetry--;
                        final int hh = h;
                        log("二次点火 handle=0x" + Integer.toHexString(hh) + "（立即重新配对）");
                        new Thread(new Runnable() {
                            public void run() {
                                try { Thread.sleep(20); } catch (Throwable t) { }
                                requestAuth(hh);
                            }
                        }).start();
                    } else {
                        log("配对重试已用尽，等手机侧主动发起");
                    }
                }
                return;
            }
            case 0x08: { // Encryption Change
                if (d.length < 6) return;
                log("加密状态变更为 " + (d[5] & 0xff));
                return;
            }
            // ---- 配对主链路（v2 修正：码值全部按 HCI 规范） ----
            case 0x17: { // Link Key Request
                if (d.length < 8) return;
                String bd = mac(d, 2);
                byte[] p6 = new byte[6];
                System.arraycopy(d, 2, p6, 0, 6);
                byte[] key = keys.get(bd);
                if (key != null) {
                    log("LinkKey 命中 " + bd + " → 直接回密钥（免重配）");
                    byte[] p = new byte[22];
                    System.arraycopy(p6, 0, p, 0, 6);
                    System.arraycopy(key, 0, p, 6, 16);
                    hci.cmd(0x040B, p);      // Link Key Request Reply
                } else {
                    log("LinkKey 未命中 " + bd + " → 否定，进入配对");
                    hci.cmd(0x040C, p6);     // Link Key Request Negative Reply
                }
                return;
            }
            case 0x18: { // Link Key Notification：整帧 25 字节 = code+len+BD(6)+KEY(16)+TYPE(1)
                // 上一版这里写成 < 26，正好比真实长度多 1 → 静默 return，
                // 密钥永远存不下来，连一次丢一次，手机那边却已经"已保存"。
                if (d.length < 25) {
                    log("LinkKey 通知长度不足 len=" + d.length + "，忽略");
                    return;
                }
                String bd = mac(d, 2);
                int type = d[24] & 0xff;
                byte[] key = new byte[16];
                System.arraycopy(d, 8, key, 0, 16);
                keys.put(bd, key);
                saveKeys();
                log("链路密钥已保存 " + bd + " type=" + type + "（下次连接免配对）");
                return;
            }
            case 0x16: { // PIN Code Request（legacy 分支才会来）
                if (d.length < 8) return;
                log("PIN Code 请求 → 回 0000");
                byte[] p = new byte[11];
                System.arraycopy(d, 2, p, 0, 6);
                p[6] = 0x04;
                p[7] = '0'; p[8] = '0'; p[9] = '0'; p[10] = '0';
                hci.cmd(0x040D, p);          // PIN Code Request Reply
                return;
            }
            case 0x31: { // IO Capability Request  ← 上次完全没处理，卡死就卡在这
                if (d.length < 8) return;
                sspActive = true;
                log("IO Capability 请求 " + mac(d, 2) + " → NoInputNoOutput / 自动同意 / 只做绑定");
                byte[] p = new byte[9];
                System.arraycopy(d, 2, p, 0, 6);
                p[6] = 0x03;   // IO Capability = NoInputNoOutput：本机无屏无键，不参与任何输入
                p[7] = 0x00;   // OOB data not present
                p[8] = 0x01;   // AuthReq: 仅 Bonding（不要 MITM）→ 对端走 Just Works，弹出即连
                hci.cmd(0x042B, p);          // IO Capability Request Reply
                return;
            }
            case 0x32: { // IO Capability Response
                if (d.length < 11) return;
                log("对端 IO 能力=" + (d[8] & 0xff) + " authReq=" + (d[10] & 0xff) + " " + mac(d, 2));
                return;
            }
            case 0x33: { // User Confirmation Request → 无人可问，直接同意
                if (d.length < 12) return;
                log("用户确认请求 " + mac(d, 2) + " → 自动同意（本机 无屏幕）");
                byte[] p = new byte[6];
                System.arraycopy(d, 2, p, 0, 6);
                hci.cmd(0x042C, p);          // User Confirmation Request Reply
                return;
            }
            case 0x34: { // User Passkey Request
                if (d.length < 8) return;
                log("Passkey 请求 " + mac(d, 2) + " → 回 000000");
                byte[] p = new byte[10];
                System.arraycopy(d, 2, p, 0, 6);
                p[6] = 0; p[7] = 0; p[8] = 0; p[9] = 0;
                hci.cmd(0x042E, p);          // User Passkey Request Reply
                return;
            }
            case 0x36: { // Simple Pairing Complete
                if (d.length < 9) return;
                int st = d[2] & 0xff;
                String bd = mac(d, 3);
                log("SSP 完成 status=0x" + Integer.toHexString(st) + " " + bd);
                // status 0x05=认证失败 0x06=密钥丢失 0x08=超时 0x17=对端拒绝
                // 只要不是 0，就说明这次配对没成，留着旧 key 只会害下一次
                if (st != 0) {
                    dropKey(bd, "SSP 失败 status=0x" + Integer.toHexString(st));
                    refuseUntil = 0;
                }
                return;
            }
            case 0x0E: {  // Command Complete
                // ★★ 2026-12-03 决定性修复：门槛与偏移全部错位 ★★
                //
                //   Command Complete 事件去掉 type 字节后**恒为 6 字节**：
                //     d[0]=0x0E  d[1]=len  d[2]=num_cmd  d[3]=op_lo  d[4]=op_hi  d[5]=status
                //
                //   旧代码写的是 `d.length >= 7` + `d[4]/d[5]/d[6]`：
                //     · 长度恒 6，`>= 7` 永远不成立 → **一次都不会回填**
                //     · 于是 c() 里每条命令都等满 800ms 然后报"无 Command Complete"
                //   现场日志（共存版首跑）：
                //     22:20:56 [A2DP] 命令 0xc13 无 Command Complete（超时）
                //     ... 连续 10 条全部超时 ...
                //   命令其实**芯片都收到了**，只是主机没解析回包。
                //   这也直接导致 0x0C1A 的写入结果无从判断。
                if (d.length >= 6) {
                    int op = (d[3] & 0xff) | ((d[4] & 0xff) << 8);
                    int st = d[5] & 0xff;
                    // 记下"可被搜索/可被连接"的写入结果与读回值，供 App 自检
                    if (op == 0x0C1A) lastScanEnable = st;
                    if (op == 0x0C19 && d.length >= 7) scanEnableVal = d[6] & 0xff;
                    // Read Current IAC LAP 回包：d[5]=status d[6]=Num d[7..9]=LAP(小端)
                    if (op == 0x0C38 && d.length >= 10) {
                        iacNum = d[6] & 0xff;
                        iacLap = (d[7] & 0xff) | ((d[8] & 0xff) << 8) | ((d[9] & 0xff) << 16);
                    }
                    // 0x2xxx 是宿主的 LE 命令：连上 BR/EDR 期间返回 0x0C(Command Disallowed)
                    // 属正常，不打日志——否则每 150ms 一行把配对信息全淹了。
                    // 0x0xxx 是我们自己的命令：回填给 c() 的等待者，成功失败都由那边记录。
                    if (op < 0x1000) {
                        synchronized (cmdLock) {
                            cmdDone.put(Integer.valueOf(op), Integer.valueOf(st));
                            cmdLock.notifyAll();
                        }
                    }
                }
                return;
            }
            case 0x0F:
            case 0x13:
            case 0x1B:   // Max Slots Change（无害，上次就是它把流程打断的）
                return;
            default: {
                if (code != 0x3E) {
                    Integer c = Integer.valueOf(code);
                    if (seenEvents.add(c)) {
                        log("事件 0x" + Integer.toHexString(code) + " len=" + d.length + " (首次出现)");
                    }
                }
                return;
            }
        }
    }

    public void onAcl(int handle, byte[] d) {
        l2.aclIn(handle, d);
    }

    // ---------------- L2cap.Sink ----------------

    /**
     * ★★★ 2026-12-04 换路：不等 iPhone 来开 AVDTP，我们自己开。★★★
     *
     * 已经过 REA 证实的事实：iPhone 把 SDP 全读完、把 profile 能力位算成 4、
     * 写盘（bluetoothd 里那句 "Writing capabilities map to disk for device"），
     * 然后就静默 1.1 秒、直接发 Disconnect（reason=0x13），
     * **从头到尾没有发过一个 L2CAP Connect Request 到 PSM 0x19**。
     *
     * 也就是说：苹果判定"这事儿结束了"。再继续去它 12MB 的 bluetoothd 里找
     * "为什么"，等于跟一个已经走完 if/else 的代码讲道理。
     *
     * 换路：AVDTP 信令通道按规范是**双向**的，Sink 侧先开通道、先发 Discover
     * 完全合法。真音箱不动手是因为它躺平等着手机；我们动手，把球踢回去。
     * 时序上必须卡在 iPhone 那 1.1 秒断开之前 —— SDP 静默 300ms 就出手。
     */
    /**
     * ★ 2026-12-10：推手白名单 —— 只对这些地址主动开 AVDTP。
     *
     * 为什么必须这么做（实测血证）：安卓自己**会**主动开 AVDTP，我们插一脚
     * 反而撞车：08:55:51 安卓 LinkKey 命中本该免重配，08:56:58 我们推的那次
     * 被它回 0x2（端点还没注册），认证甚至被拖到 30 秒 status=0x13 超时。
     * 不推的时候它是 794ms 秒连。
     *
     * 文件 /data/local/tmp/a2dp_push_macs.txt（一行一个 MAC，支持 # 注释）
     *   · 不存在 / 为空 → 对所有人推（兼容新机器）
     *   · 存在且有内容 → 只对名单内推，其它设备一次都不碰
     */
    private volatile long pushMacsMs = 0;
    private volatile String[] pushMacs = null;

    boolean pushAllowed() {
        long now = System.currentTimeMillis();
        if (now - pushMacsMs > 5000) {
            pushMacsMs = now;
            try {
                java.io.File f = new java.io.File(Cfg.get("a2dp.whitelist", "/data/local/tmp/a2dp_push_macs.txt"));
                if (!f.exists()) {
                    pushMacs = null;
                } else {
                    java.util.ArrayList<String> a = new java.util.ArrayList<String>();
                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(new java.io.FileInputStream(f)));
                    String ln;
                    while ((ln = br.readLine()) != null) {
                        ln = ln.trim().toUpperCase();
                        if (ln.length() >= 11 && ln.indexOf(':') > 0 && !ln.startsWith("#")) a.add(ln);
                    }
                    br.close();
                    pushMacs = a.isEmpty() ? null : a.toArray(new String[0]);
                }
            } catch (Throwable t) {
                pushMacs = null;
            }
        }
        if (pushMacs == null) return true;
        String p = (peer == null) ? "" : peer.toUpperCase();
        for (String m : pushMacs) if (p.equals(m)) return true;
        return false;
    }

    void startPushWatch() {
        if (pushThreadOn) return;
        pushThreadOn = true;
        new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try { Thread.sleep(20); } catch (Throwable t) { return; }
                    try {
                        if (!speakerOn || brHandle < 0) continue;
                        // ★ 闸一：认证没成功绝不推（会把对端认证拖到 30 秒超时）
                        if (!authOk) continue;
                        // ★ 闸二：只对白名单内的设备伸手。安卓自己会开 AVDTP，
                        //   我们插手它就要重试（实测 794ms 秒连被拖成"正在连接"）。
                        if (!pushAllowed()) continue;
                        if (lastSdpMs == 0) continue;               // 还没被 SDP 查过
                        if (pushDone) continue;                     // 本轮已收手，绝不再推
                        long now = System.currentTimeMillis();
                        // ★★★ 2026-12-04 19:12 拨乱反正：**必须在 SDP 还没结束时推** ★★★
                        //
                        //   逐毫秒对齐两次实测：
                        //     18:52 成功：11.284 推 → SDP 通道 11.811 才关闭（推的时候它还开着）
                        //     19:07 失败：53.788 通道已关闭 → 54.257 才推 → 0x4
                        //     19:09 失败：33.461 通道已关闭 → 33.917 才推 → 0x4
                        //
                        //   iOS 只在"正在做 profile 发现"的那个窗口里把 AVDTP 端点
                        //   注册到 L2CAP；SDP 一结束它转 idle，端点撤掉，此后无论何时推
                        //   都是 0x4 No Resources（= PSM 没有监听者）。
                        //
                        //   所以：SDP 静默满 300ms 就出手，**不等通道关闭**。
                        //   上一版加的 "sdpChans==0 && ≥450ms" 恰好让我错过了窗口，
                        //   这就是"18:52 能连、之后一直连不上"的真正原因。
                        // ★★★ 2026-12-10 判据修正（同一台 一台 iPhone 三次实测）★★★
                        //   SDP 最后包 → 关通道 的间隔：12-04 527ms / 12-10 08:21 仅 30ms
                        //   / 12-10 08:38 仅 57ms。旧判据"静默 300ms 再推"永远落在
                        //   通道关闭之后，而 iOS 一关 SDP 通道就撤掉 PSM 0x19 的监听者，
                        //   于是必然回 0x4 No Resources。
                        //   正确判据：读到 A2DP 记录（a2dpSeenMs）后 25ms，且 SDP 通道
                        //   还开着；通道关了的 15~200ms 内给一次兜底机会。
                        long sinceA2dp = (a2dpSeenMs == 0) ? -1 : (now - a2dpSeenMs);
                        boolean inWin = (sdpChans > 0) && (sinceA2dp >= 25);
                        boolean afterWin = (sdpChans == 0) && (sdpClosedMs > 0)
                                && (now - sdpClosedMs >= 15) && (now - sdpClosedMs <= 200);
                        if (!inWin && !afterWin) continue;
                        if (avdtp.sigCid > 0) { pushDone = true; continue; }   // 手机自己开了
                        // ★ 被拒就彻底收手，并且**把旧密钥作废**。
                        //   实测规律：走"重新配对"那条路（status=0x6→0x0→SSP）的
                        //   连接，我们一推 iPhone 就接；而直接命中旧密钥的连接，
                        //   iPhone 不会为这个"老熟人"重建音频 profile，AVDTP 回 0x4。
                        //   所以作废密钥 = 把下一次连接掰回"能连上"的那条路径。
                        if (lastPushMs > 0 && l2.lastOutRefusePsm == 0x0019
                                && l2.lastOutRefuseMs >= lastPushMs) {
                            // 被拒不删密钥（19:08 实测：删了 iOS 用旧 key 认证、我们回 0x5，
                            // 它直接放弃，反而更糟）。给下一个窗口一次机会，最多 2 次。
                            if (refuseN < 2) {
                                refuseN++;
                                lastPushMs = 0;
                                log("★★ AVDTP 被拒 result=0x"
                                        + Integer.toHexString(l2.lastOutRefuseCode)
                                        + "（第 " + refuseN + " 次）→ 等下一个窗口再试");
                            } else {
                                pushDone = true;
                                log("★★ AVDTP 连拒 2 次 → 本轮收手");
                            }
                            continue;
                        }
                        if (pushN >= 2) continue;
                        if (now - lastPushMs < 250) continue;
                        lastPushMs = now;
                        pushN++;
                        // 清掉历史"被拒"记录，否则推手会把上一次的拒绝当成本次的
                        l2.lastOutRefusePsm = -1;
                        l2.lastOutRefuseMs = 0;
                        int cid = l2.connect(0x0019);
                        avdtp.weInitCid = cid;
                        log("★★ 主动发起 AVDTP 信令 本机cid=" + cid + "（第 " + pushN
                                + " 次，SDP 已静默 " + (now - lastSdpMs) + "ms）");
                    } catch (Throwable t) {
                        log("推 AVDTP 异常 " + t);
                    }
                }
            }
        }, "AvdtpPush").start();
    }

    public void onChannelOpen(int cid, int psm) {
        log("通道打开 cid=" + cid + " psm=0x" + Integer.toHexString(psm));
        if (psm == 0x0001) sdpChans++;
        if (psm == 0x0001 && spyOn && cid == spyCid) {
            // ServiceSearchAttributeRequest：搜 0x0100(L2CAP)，属性 0x0000-0xFFFF，一次拿全部
            byte[] req = new byte[]{
                    0x06, 0x01, 0x00, 0x00, 0x0f,
                    0x35, 0x03, 0x19, 0x01, 0x00,
                    0x02, 0x00,
                    0x35, 0x05, 0x0a, 0x00, 0x00, (byte) 0xff, (byte) 0xff,
                    0x00};
            l2.send(cid, req);
            log("SPY 已发 SDP 查询，等响应");
            return;
        }
        if (psm == 0x0019) avdtp.onOpen(cid);
        else if (psm == 0x0017) log("AVRCP 通道 cid=" + cid + "（只保持通路，暂不实现控制命令）");
    }

    public void onChannelClose(int cid, int psm) {
        log("通道关闭 cid=" + cid + " psm=0x" + Integer.toHexString(psm));
        // ★ SDP 通道关了 = iPhone 这一拨查询结束。推手要等这个信号才不会插队。
        if (psm == 0x0001 && sdpChans > 0) {
            sdpChans--;
            if (sdpChans == 0) sdpClosedMs = System.currentTimeMillis();
        }
        if (psm == 0x0019) avdtp.onClose(cid);
        else if (psm != 0x0001 && psm != 0x0017) avdtp.onTransportClose(cid);
    }

    public void onChannelData(int cid, int psm, byte[] data) {
        if (psm == 0x0001 && spyOn && cid == spyCid) {
            StringBuilder b = new StringBuilder();
            b.append("RX ").append(data.length).append("B: ");
            for (int i = 0; i < data.length && i < 600; i++) {
                b.append(String.format("%02x ", data[i] & 0xff));
            }
            b.append('\n');
            spyBuf.append(b);
            log("SPY 收到 " + data.length + " 字节");
            return;
        }
        if (psm == 0x0001) {
            int pdu = data.length > 0 ? (data[0] & 0xff) : -1;
            // ★★★ 2026-12-10 安卓"正在连接"的根治：RFCOMM 类服务只对 iOS 公告 ★★★
            //   推手白名单里的设备（iPhone）维持 7 条完整记录；名单外的（安卓）
            //   隐藏 HFP/SPP 两条，安卓就不会去建 psm=0x3 干等 20 秒。
            //   实测：公告 7 条 → 安卓建 psm=0x3、卡"正在连接"、媒体通道被顶掉；
            //         公告 5 条 → 794ms 秒连（★备份-安卓秒连-20261210 已验证）。
            sdp.hideRfcomm = !pushAllowed();
            byte[] r = sdp.handle(data);
            log("SDP 请求 pdu=0x" + Integer.toHexString(pdu) + " in=" + data.length
                    + " out=" + (r == null ? 0 : r.length));
            if (r != null) l2.send(cid, r);
            // ★ 2026-12-10：pdu=0x4 且响应 ≥90 字节 = 这一发就是 A2DP 服务记录本身
            //   （实测恒 102 字节）。iOS 正是从这一发开始注册 PSM 0x19 的监听者，
            //   所以推手的窗口以这一刻为锚点，而不是"静默满 300ms"。
            if (pdu == 0x4 && a2dpSeenMs == 0 && r != null && r.length >= 90) {
                a2dpSeenMs = System.currentTimeMillis();
                log("★★ 已发出 A2DP 服务记录（" + r.length + "B），推手窗口开启");
            }
            // ★ 记下"最后一次被 SDP 查询"的时刻，推 AVDTP 的看门狗就靠它判断
            //   iPhone 是不是已经把该读的都读完了。
            //   注意：这里**不能**清 pushN/pushDone。曾经在这里清零，结果 iPhone
            //   每发起一轮 SDP 就会重置一次计数，被拒之后我们又推 —— 无限风暴。
            lastSdpMs = System.currentTimeMillis();
        } else if (psm == 0x0017) {
            // AVRCP：不回任何东西。手机发几条收不到回应会自己停下，
            // 但若把它丢给 avdtp.onTransport，就会被当成 RTP 塞进 SBC 解码器，
            // 媒体通道状态直接污染（这是"有连接没声音"的元凶之一）。
            return;
        } else if (psm == 0x0019) {
            // ★ 关键：AVDTP 信令通道和媒体传输通道的 PSM **都是 0x0019**，
            //   只能靠 cid 区分。原来一律当信令，手机的 RTP 媒体包被按 AVDTP
            //   信令解析（第二字节当 signal id），媒体流永远进不到解码器。
            if (cid == avdtp.sigCid) avdtp.onSignal(cid, data);
            else avdtp.onTransport(cid, data);
        } else {
            // ★ 2026-12-10：非 AVDTP 通道（典型是 psm=0x3 RFCOMM）的数据一律丢弃。
            //   原来这里直接交给 avdtp.onTransport，而 onTransport 的规则是
            //   "第一个非信令通道就是媒体通道" —— 于是 RFCOMM 的第一包被认领成
            //   媒体通道（实测 10:07:00.869 "媒体传输通道已建立 cid=122" 就是它），
            //   真媒体通道 118 反被顶掉，20 秒后一关闭就"媒体通道断开"。
            //   psm=0x0019 的两条通道上面已经分别处理，走不到这里。
            if (strayDrop++ < 5) {
                log("非 AVDTP 通道 cid=" + cid + " psm=0x" + Integer.toHexString(psm)
                        + " 数据 " + data.length + "B → 丢弃（不认领媒体通道）");
            }
        }
    }

    /** 非 AVDTP 通道数据丢弃计数（只用于限流打日志） */
    private int strayDrop = 0;

    static String mac(byte[] d, int off) {
        StringBuilder s = new StringBuilder();
        for (int i = 5; i >= 0; i--) {
            s.append(String.format("%02X", d[off + i] & 0xff));
            if (i > 0) s.append(':');
        }
        return s.toString();
    }

    /** 原始事件流水，排障用；超过 256KB 轮转，绝不撑爆 /data */
    static int leEvtN = 0, donePktsN = 0, txN = 0, rxN = 0;

    /** 记录收到的 ACL（L2CAP PDU 原始字节），前 40 条 */
    static void rxHex(byte[] b, int len) {
        int n = ++rxN;
        if (n > 40) return;
        StringBuilder s = new StringBuilder(24 + len * 3);
        s.append(ts()).append(" RX#").append(n).append(' ');
        int m = Math.min(len, 96);
        for (int i = 0; i < m; i++) {
            int v = b[i] & 0xff;
            if (v < 16) s.append('0');
            s.append(Integer.toHexString(v)).append(' ');
        }
        if (len > m) s.append("... total=").append(len);
        appendEvt(s.toString());
    }

    static void evtDump(byte[] d) {
        if (d.length < 2) return;
        int code = d[0] & 0xff;
        // 0x3E LE Meta（广播报告）每秒几十条，会把 256KB 的排障日志瞬间冲刷掉，
        // 真正要看的 0x03/0x05/0x13/0x18 全被挤没了。只留 1/200。
        if (code == 0x3E && (++leEvtN % 200) != 0) return;
        if (code == 0x0F) return;                       // Command Status：量太大，无信息量
        if (code == 0x13 && ++donePktsN > 40) return;    // 完成包：只留前 40 条（判断控制器有没有真把 ACL 发出去）
        StringBuilder s = new StringBuilder(24 + d.length * 3);
        s.append(ts()).append(" EVT ");
        for (int i = 0; i < d.length; i++) {
            int v = d[i] & 0xff;
            if (v < 16) s.append('0');
            s.append(Integer.toHexString(v)).append(' ');
        }
        appendEvt(s.toString());
    }

    /** 记录本机发出去的 H4 包（TX），用于确认"我们到底有没有把响应写进串口" */
    public static void txHex(byte[] b, int len) {
        int n = ++txN;
        if (n > 150) return;
        StringBuilder s = new StringBuilder(24 + len * 3);
        s.append(ts()).append(" TX#").append(n).append(' ');
        int m = Math.min(len, 80);
        for (int i = 0; i < m; i++) {
            int v = b[i] & 0xff;
            if (v < 16) s.append('0');
            s.append(Integer.toHexString(v)).append(' ');
        }
        if (len > m) s.append("... total=").append(len);
        appendEvt(s.toString());
    }

    // ───────────────────── 给「蓝牙音箱」App 的控制接口 ─────────────────────
    //
    //  statusLine() 一行回给 App（空格分隔，全部是纯数字/ASCII，好解析）：
    //     <CONN|IDLE> <MAC|-> <连接秒数> <是否拒绝重连 0|1> <ACL包数> <媒体包> <坏包> <丢包>
    //  这些值全部只读，不改变任何音频行为；App 每秒取一次，成本可以忽略。

    public String statusLine() {
        long secs = (brHandle >= 0 && connSince > 0)
                ? (System.currentTimeMillis() - connSince) / 1000L : 0L;
        long pk = 0, bad = 0, dropped = 0;
        try {
            Media m = avdtp == null ? null : avdtp.media;
            if (m != null) { pk = m.pkts; bad = m.bad; dropped = m.dropped; }
        } catch (Throwable ignored) {
            // 媒体统计拿不到不影响状态显示
        }
        return (brHandle >= 0 ? "CONN" : "IDLE")
                + " " + (peer == null ? "-" : peer)
                + " " + secs
                + " " + (blocking() ? 1 : 0)
                + " " + aclCount
                + " " + pk + " " + bad + " " + dropped
                // 第 9 字段（2026-12-04 新增）：断开保护剩余秒数。老 App 只读前 8 个，
                // 多一个字段不影响；新 App 用它显示倒计时。
                + " " + refuseRemain()
                // 第 10 字段（2026-12-04 新增）：音箱总开关。1=可被搜索/可连，0=彻底不可见
                + " " + (speakerOn ? 1 : 0);
    }

    /**
     * 音箱总开关（2026-12-04）。
     *
     * 只改 Write Scan Enable(0x0C1A) 一个字节，别的什么都不动：
     *   ON  → 0x03：Inquiry Scan + Page Scan，手机搜得到、连得上
     *   OFF → 0x00：两个扫描都关，手机搜不到也连不进；**已经连着的手机不受影响**
     *
     * 为什么不做「主机侧断开」：这颗 BCM4330 收到 HCI_Disconnect(0x0406) 只回
     * Command Status、不回 Command Complete，而且实测 ACL 根本不落（连发 10 次
     * handle 一直是 0x0D，日志全是"无 Command Complete 超时"）。要做得可靠就得
     * 自己拆 L2CAP/ACL 并抑制手机回连，投入大、收益低 —— 而手机上点「断开」是
     * 100% 可靠的（日志里 reason=0x13 干净利落）。所以断开交给手机，这边只留开关。
     */
    public String setSpeakerOn(boolean on) {
        speakerOn = on;
        if (on) refuseUntil = 0L;          // 开的时候顺手放开拒绝窗
        c(0x0C1A, new byte[]{on ? (byte) 0x03 : (byte) 0x00});
        log("音箱总开关 -> " + (on ? "ON（可被搜索/可连）" : "OFF（不可见，已连的手机不受影响）"));
        return "OK " + (on ? "ON" : "OFF");
    }

    /**
     * 主动断开手机。
     *
     * 只发一条 HCI_Disconnect，不碰音频队列、不停播放线程 —— 断开后链路自然消失，
     * 播放线程会因为收不到 RTP 自己退出，宿主的 LE 扫描一点都不受影响。
     *
     * reason 用 0x16(Local Host Terminated)：手机侧会显示"已断开"，
     * 不会像 0x13 那样被当成对端异常而去狂重试。
     */
    public String disconnect() {
        // 开一个 60 秒的拒绝窗，挡住手机 2 秒后的自动回连；到点自动失效
        refuseUntil = System.currentTimeMillis() + REFUSE_MS;
        int h = brHandle;
        if (h < 0) return "NOCONN";
        try {
            c(0x0406, new byte[]{(byte) (h & 0xFF), (byte) ((h >> 8) & 0xFF), 0x16});
            log("用户主动断开 handle=0x" + Integer.toHexString(h)
                    + "（" + (REFUSE_MS / 1000) + " 秒内拒绝自动重连，之后自动放开）");
            return "OK";
        } catch (Throwable t) {
            log("主动断开失败 " + t);
            return "ERR " + t;
        }
    }

    /** 立即允许手机重新连接（清掉拒绝窗） */
    public String allowReconnect() {
        refuseUntil = 0L;
        reassertScan();
        log("已允许手机重新连接（并重申可搜索/可连接）");
        return "OK";
    }

    /** 重申一次 Inquiry+Page Scan，幂等；用于自愈"被控制器丢掉的 Write Scan Enable" */
    public void reassertScan() {
        if (!started) return;
        if (!speakerOn) return;            // 用户关了音箱就别再把它打开
        try {
            c(0x0C1A, new byte[]{0x03});   // bit0=可被搜索 bit1=可被连接
        } catch (Throwable t) {
            log("重申可搜索失败 " + t);
        }
    }

    /**
     * 清掉链路密钥。
     *
     * 用户把手机端的配对删了、本机 这边还留着旧 key，就会出现
     * "PIN / 密钥不正确"并且再也连不上 —— 因为这些 key 是手机第一次配对时
     * 我们存下来的，手机那侧已经没有了。
     *
     * @param who "ALL" = 全清；否则是 6 段 MAC（大小写不敏感）
     */
    public String forget(String who) {
        try {
            if (who == null || who.length() == 0 || "ALL".equalsIgnoreCase(who)) {
                int n = keys.size();
                keys.clear();
                saveKeys();
                refuseUntil = 0L;
                log("已清除全部链路密钥（" + n + " 条），手机下次连接会重新配对");
                return "OK " + n;
            }
            String k = who.trim().toUpperCase();
            boolean had = keys.remove(k) != null;
            saveKeys();
            if (had) refuseUntil = 0L;
            log("清除密钥 " + k + (had ? " 已删除" : " 本来就没有"));
            return had ? "OK 1" : "NOKEY";
        } catch (Throwable t) {
            log("清除密钥失败 " + t);
            return "ERR " + t;
        }
    }

    /** 内部：认证失败时把它那条旧密钥删掉 */
    void dropKey(String bd, String why) {
        if (bd == null) return;
        try {
            byte[] old = keys.remove(bd.toUpperCase());
            if (old != null) {
                saveKeys();
                log("旧密钥已丢弃 " + bd + "（" + why + "）→ 下次连接将重新配对");
            } else {
                log("认证异常 " + bd + "（" + why + "），但本地没有它的密钥（本来就要重新配对）");
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 自检一行，给 App / 命令行排障用。
     * 关键看 scan：0x03 才是「既能被搜到、又能被连上」；-1 表示还没读到。
     */
    public String diag() {
        c(0x0C19, new byte[0]);           // Read Scan Enable
        try { Thread.sleep(120); } catch (Throwable ignored) {}
        c(0x0C38, new byte[0]);           // Read Current IAC LAP —— 必须是 0x9e8b33
        try { Thread.sleep(120); } catch (Throwable ignored) {}
        String iac = (iacLap < 0) ? "?" : ("0x" + Integer.toHexString(iacLap));
        return "started=" + (started ? 1 : 0)
                + " handle=" + brHandle
                + " refuse=" + refuseRemain()
                + " keys=" + keys.size()
                + " scan=" + scanEnableVal
                + " write=" + lastScanEnable
                + " iac=" + iac + "/" + iacNum
                + " name=" + NAME.replace(' ', '_');
    }

    static String ts() {
        return new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date());
    }

    static void appendEvt(String line) {
        try {
            java.io.File f = new java.io.File(EVT_FILE);
            if (f.length() > 262144L) {
                java.io.File old = new java.io.File(EVT_FILE + ".1");
                old.delete();
                f.renameTo(old);
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            try { w.write(line); w.write('\n'); } finally { w.close(); }
        } catch (Throwable t) {
            // 排障日志失败不能影响业务
        }
    }

    static void log(String s) { BtSink.log("[A2DP] " + s); }
}
