package com.lm.btsink;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** 最小 SDP 服务器：只提供 A2DP Sink 记录 */
public class Sdp {

    public static class Attr {
        int id;
        byte[] val;
        Attr(int i, byte[] v) { id = i; val = v; }
    }

    public static class Record {
        int handle;
        List<Attr> attrs = new ArrayList<Attr>();
        int[] classes;   // ServiceClassIDList 的 UUID16，用于匹配
        int[] protos;    // ProtocolDescriptorList 里的协议 UUID16（含 L2CAP 0x0100）
        Record(int h, int[] cls, int[] pr) { handle = h; classes = cls; protos = pr; }
        void add(int id, byte[] v) { attrs.add(new Attr(id, v)); }
    }

    private final List<Record> records = new ArrayList<Record>();

    /**
     * ★ 2026-12-10：是否对当前对端隐藏 RFCOMM 类服务（HFP 0x111E / SPP 0x1101）。
     *
     * 为什么必须按平台区分（实测血证，10:07:00 安卓那轮）：
     *   SDP 公告了 HFP，安卓就会去建 L2CAP psm=0x3（RFCOMM）：
     *     10:07:00.801 L2CAP conn psm=0x3 本机cid=122
     *     10:07:00.838 通道打开 cid=122 psm=0x3
     *     10:07:20.882 通道关闭（安卓自己干等 20 秒才放弃）
     *   本机没有 RFCOMM 服务端，它永远等不到，UI 就卡在"正在连接"；
     *   更糟的是这个通道的第一包数据被 avdtp.onTransport 认领成媒体通道，
     *   真媒体通道（psm=0x19）反而被顶掉 → "有连接没声音"。
     *
     *   iOS 不同：它只读 A2DP/AVRCP，看到 HFP 也不去建 RFCOMM，公告无害；
     *   而且 iOS 对 SDP 记录的完整性更挑剔，保持原样最稳。
     *
     * 默认 false = 维持黄金行为（公告 7 条）；只有安卓这一侧被置 true。
     */
    public volatile boolean hideRfcomm = false;

    /** 当前对端可见的记录集（安卓侧过滤掉 RFCOMM 类服务） */
    List<Record> vis() {
        if (!hideRfcomm) return records;
        List<Record> out = new ArrayList<Record>();
        for (Record r : records) {
            boolean rf = false;
            if (r.classes != null) {
                for (int u : r.classes) if (u == 0x111E || u == 0x1101) { rf = true; break; }
            }
            if (!rf) out.add(r);
        }
        return out;
    }

    // ---- Device ID (DID) 取值 ----
    //   VendorID 按 Apple 要求应填蓝牙 SIG 分配的 Company Identifier。自研设备没有
    //   分配号，这里用 0xFFFF（未分配占位），iOS 会走默认处理，不影响 A2DP。
    //   将来若量产，替换成真实 Company ID 即可（**绝不能填 Apple 的 0x004C**）。
    static final int VENDOR_ID = 0xFFFF;
    static final int PRODUCT_ID = 0x7001;
    static final int VERSION_ID = 0x0100;
    /** ServiceDatabaseState：记录集变动时递增。我们记录是写死的，常量即可 */
    static final int DB_STATE = 0x0001;

    /** SDP BOOLEAN，DE 类型 0x28（size=1），true = 0x01 */
    static byte[] boolTrue() { return new byte[]{0x28, 0x01, 0x01}; }

    // ---------- 数据元素构造 ----------
    static byte[] seq(byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte[] p : parts) b.write(p, 0, p.length);
        byte[] body = b.toByteArray();
        return de(0x35, body);
    }

    static byte[] de(int type, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (body.length < 256) {
            o.write(type);
            o.write(body.length);
        } else {
            // ★ size 描述符 5 → 6 才是 16 位长度。旧代码写 type|0x10，
            //   那会改掉类型位（0x35→0x45），对端直接判为非法数据元素。
            o.write(type + 1);
            o.write((body.length >> 8) & 0xff);
            o.write(body.length & 0xff);
        }
        o.write(body, 0, body.length);
        return o.toByteArray();
    }

    static byte[] u16(int v) { return new byte[]{0x09, (byte) (v >> 8), (byte) v}; }
    static byte[] u32(long v) {
        return new byte[]{0x0A, (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }
    static byte[] uuid16(int v) { return new byte[]{0x19, (byte) (v >> 8), (byte) v}; }
    /** UUID-32：type 0x1A + 4 字节。杰理方案（小爱）就这么编，苹果解析器吃这个 */
    static byte[] uuid32(int v) {
        return new byte[]{0x1A, (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }
    static byte[] str(String s) {
        byte[] b = s.getBytes();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x25);
        o.write(b.length);
        o.write(b, 0, b.length);
        return o.toByteArray();
    }

    // ---------- 记录 ----------
    public void build() {
        Record r = new Record(0x00010001, new int[]{0x110B}, new int[]{0x0100, 0x0019});
        r.add(0x0000, u32(0x00010001));
        r.add(0x0001, seq(uuid32(0x110B)));                       // AudioSink（★ 逐字节对齐 JL_A2DP：UUID-32 编码）
        // ★★ 2026-12-04 根治（真机对照）：版本号必须报 1.0 ★★
        //   用 Mac 的苹果蓝牙栈读了一台 iPhone 秒连的小爱音箱（杰理 JL 方案，
        //   MDZ-28-DE / MI BT18）的完整 SDP，它的 A2DP 记录只有 6 个属性：
        //       0x0000 handle / 0x0001 {0x110B}
        //       0x0004 {{L2CAP,PSM25},{AVDTP, 0x0100}}   ← 1.0
        //       0x0009 {{0x110D, 0x0100}}                ← 1.0
        //       0x0100 "JL_A2DP" / 0x0311 0x0001
        //   我们之前一路报 1.2 / 1.3 / 1.4，iOS 就按那个版本去协商它期待的特性
        //   （Delay Reporting、Codec 扩展等），而我们这条手写栈只有 1.0 的流程，
        //   协商不上 → iOS 读完记录就放弃。这正是"版本越改越不灵"的原因。
        //   改成 1.0，与我们真正实现的能力一致。
        // ★★ 2026-12-04 16:36 逐字节克隆 JL_A2DP（小爱，iPhone 秒连）★★
        //   实测原始形态（苹果栈 dump）：
        //     0x0004 = {{uuid32(00000100), uint32(25)}, {uuid32(00000019), uint32(256)}}
        //     0x0009 = {{uuid32(0000110d), uint32(256)}}
        //   注意 PSM 和版本号这里都是 **UINT-32（0x0a）** 而不是 UINT-16，
        //   上次我粗暴把全文件 u16→u32，把 0x0006 LanguageBase 的 uint16 字段
        //   也变成了 4 字节，苹果 CheckAttributePairs 直接拒收整包 → services=0，
        //   那次实验无效。这次只动 A2DP 这一条，不动 LanguageBase。
        r.add(0x0004, seq(                                       // 协议栈
                seq(uuid32(0x0100), u32(0x0019)),                 // L2CAP / AVDTP PSM(0x19)
                seq(uuid32(0x0019), u32(0x0100))));               // AVDTP 1.0（与 JL 一致）
        // ★ 2026-12-04 A/B：小爱（iPhone/Mac 都能解析）的 A2DP 记录只有 6 个属性，
        //   **没有** 0x0005 BrowseGroupList、**没有** 0x0006 LanguageBaseAttributeIDList。
        //   Mac 用苹果栈连我们时：配对成功、加密成功、SDP status=0，但解析出 **0 个服务**。
        //   字节级我把 92 字节验过两遍结构无误，那就只剩"苹果解析器不接受其中某项"。
        //   先把这两项砍掉，完全对齐小爱的形状，验证是不是它们。
        // ★ 2026-12-03 修复（对照 BTstack a2dp_create_sdp_record）：
        //   BluetoothProfileDescriptorList 里必须是 **A2DP profile UUID 0x110D**，
        //   版本 **0x0104**。原来填的是 0x110B（那是 AudioSink 服务类 UUID，
        //   只该出现在 ServiceClassIDList 里）和版本 0x0103。
        //   手机据此索引 profile，UUID 错 = 认不出这是 A2DP 设备。
        r.add(0x0009, seq(seq(uuid32(0x110D), u32(0x0100))));     // A2DP 1.0（JL_A2DP 原值 256）
        r.add(0x0100, str("Audio Sink"));
        // ★★ 2026-12-04 修复（iPhone）：0x0311 不是"编解码能力"，别搞错语义 ★★
        //
        //   A2DP 规范 Table「Supported Features」在 **Sink 侧** 的定义是：
        //       bit0 = Headphone
        //       bit1 = Speaker
        //       bit2 = Recorder
        //       bit3 = Amplifier
        //   编解码能力（SBC/AAC/aptX…）**根本不在这里**，而是在 AVDTP
        //   Get_Capabilities 的 Media Codec Capability 里协商。
        //
        //   旧值 0x0006 = Speaker + **Recorder** —— 一台"能录音的音箱"，
        //   角色自相矛盾。安卓的解析器不管这个字段，所以一直没暴露；
        //   iOS 会按 bit 判断设备形态。
        //   一台蓝牙音箱只需要声明 Speaker：0x0002。
        r.add(0x0311, u32(0x0001));                               // Headphone（JL 原值是 uint32）
        records.add(r);

        Record a = new Record(0x00010002, new int[]{0x110C}, new int[]{0x0100, 0x0017});
        a.add(0x0000, u32(0x00010002));
        a.add(0x0001, seq(uuid16(0x110C)));                       // AVRCP Target
        a.add(0x0004, seq(
                seq(uuid16(0x0100), u16(0x0017)),                 // L2CAP / AVCTP PSM 23
                seq(uuid16(0x0017), u16(0x0104))));               // AVCTP 1.4（对齐杰理方案）
        // ★★ 2026-12-04 根治：BPDL 里必须是 **profile UUID 0x110E**，不是服务类 UUID ★★
        //   旧代码写的是 {0x110C, ...} —— 0x110C 是「AVRCP Target 这个服务类」的 UUID，
        //   不是 profile 的 UUID。规范里 BluetoothProfileDescriptorList 只放 profile UUID
        //   （A2DP=0x110D、AVRCP=0x110E），角色由 ServiceClassIDList 表达。
        //   实测小爱（苹果可正常解析）：0x0009 = {{0x110E, 0x0105}}。
        //   苹果按「整机 profile 集」判断，这一条非法就整台设备解析不出服务
        //   —— 现场就是 Mac/iPhone 都报 SDP 成功但 services=0。
        a.add(0x0009, seq(seq(uuid16(0x110E), u16(0x0104))));     // AVRCP 1.4（小爱实测就是 0x0104；1.5 会要求浏览通道）
        a.add(0x0311, u16(0x0002));   // AVRCP Target 特性位（小爱实测 = 2）
        records.add(a);

        // ---- AVRCP 记录补全：小爱（iPhone 秒连）实发 3 条 AVRCP ----
        //   handle 0x10005 {0x110F} AVRCP Controller
        //   handle 0x10006 {0x110E} 通用 AVRCP
        //   handle 0x10002 {0x110C} AVRCP Target（上面已有）
        //   之前我只发了 Target 一条。iOS 在 AVRCP 角色判定上会同时找
        //   Controller/Target 两侧，缺一侧时可能整个 AVRCP 视为不完整。
        Record avct = new Record(0x00010006, new int[]{0x110F}, new int[]{0x0100, 0x0017});
        avct.add(0x0000, u32(0x00010006));
        avct.add(0x0001, seq(uuid16(0x110F)));                    // AVRCP Controller
        avct.add(0x0004, seq(seq(uuid16(0x0100), u16(0x0017)), seq(uuid16(0x0017), u16(0x0104))));
        avct.add(0x0005, seq(uuid16(0x1002)));
        avct.add(0x0009, seq(seq(uuid16(0x110E), u16(0x0105))));  // AVRCP 1.5（照抄小爱）
        avct.add(0x0311, u16(0x0001));
        records.add(avct);

        Record avrc = new Record(0x00010007, new int[]{0x110E}, new int[]{0x0100, 0x0017});
        avrc.add(0x0000, u32(0x00010007));
        avrc.add(0x0001, seq(uuid16(0x110E)));                    // AVRCP
        avrc.add(0x0004, seq(seq(uuid16(0x0100), u16(0x0017)), seq(uuid16(0x0017), u16(0x0104))));
        avrc.add(0x0005, seq(uuid16(0x1002)));
        avrc.add(0x0009, seq(seq(uuid16(0x110E), u16(0x0105))));
        avrc.add(0x0311, u16(0x0001));
        records.add(avrc);

        // ★★ 2026-12-04 16:05 关键改动：只发 2 条 profile 记录（对齐 BTstack a2dp_sink_demo）★★
        //   BTstack issue #702 记录的症状与本机完全一致：iPhone 连上后，
        //   "the connection is lazily closed by the remote device after doing a single SDP query"，
        //   即远端读完 SDP 就自己走人。而 BTstack 那个 iPhone 能用的 a2dp_sink_demo
        //   只注册 **2 条**记录（A2DP/AVDTP + AVRCP/AVCTP），量产音箱同样只有这 2 条。
        //
        //   我们之前额外发布了：
        //     handle 0x00010005 {0x110F}  ← AVRCP Controller（音箱不该声明"我能控制你"）
        //     handle 0x00010006 {0x110E}  ← 通用 AVRCP，与 Target 重复且没有名字
        //   这两条会让 iOS 在 AVRCP 角色判定上拿到互相矛盾的信息，
        //   典型表现就是"读完 SDP 直接放弃、一个 L2CAP 通道都不开"。
        //   已删除，保留：A2DP Sink + AVRCP Target + SDP Server + PnP。
        // ================= 2026-12-04：补齐 Apple 配件指南里的硬性要求 =================
        //
        // 依据《Accessory Design Guidelines for Apple Devices》第 10 章 Bluetooth：
        //
        //   §10.11.2 Service Discovery Protocol (SDP)
        //     "To facilitate caching of SDP service records, every accessory that is
        //      compatible with a device must:
        //        - Support the ServiceDiscoveryServer Service Class.
        //        - Support the ServiceDatabaseState attribute."
        //     → 必须有一条句柄 0x00000000 的 SDP Server 记录，含
        //       0x0001 = {0x1000}、0x0200 VersionNumberList、0x0201 ServiceDatabaseState。
        //       **iOS 就是靠 ServiceDatabaseState 来建立/校验它那份「每设备 SDP 缓存」的。**
        //       我们之前库里只有 A2DP 和 AVRCP 两条，SDP Server 记录根本不存在 ——
        //       现场表现正是"读得走记录、却建不出 profile 集"，1.1 秒后自己断开。
        //
        //   §10.11.1 Device ID Profile (DID)
        //     "Every accessory that is compatible with a device must: Support the
        //      Bluetooth Device ID Profile, version 1.3 or higher."
        //     → 必须有 PnPInformation(0x1200) 记录，含 VendorIDSource / VendorID /
        //       ProductID / Version / PrimaryRecord。iOS 用它识别配件实现。
        //
        // 这两条都是 must，缺一条苹果就可以"有条件地"不给功能。

        // ---- SDP Server 记录（句柄固定 0x00000000，SDP 规范约定）----
        // ★★ 2026-12-04 16:10 规范硬伤修复：SDP Server 记录必须带 0x0004 ★★
        //   SDP 规范（Core Spec Vol 3 Part B §5.1.1）规定 ServiceDiscoveryServer
        //   Service Record 必须包含 ProtocolDescriptorList = {{L2CAP, PSM 0x0001}}。
        //   我们之前完全没写这一项 —— 于是任何"搜 L2CAP(0x0100)"的客户端
        //   （iOS 就是这么干的）都**搜不到 SDP Server 记录**，
        //   拿不到 0x0201 ServiceDatabaseState，就无法建立/校验自己的 SDP 缓存。
        //   现场表现完全吻合：iOS 搜 0x0100 只命中 2 条，1 秒后放弃。
        Record svr = new Record(0x00000000, new int[]{0x1000}, new int[]{0x0100});
        svr.add(0x0000, u32(0x00000000));
        svr.add(0x0001, seq(uuid16(0x1000)));                    // ServiceDiscoveryServer
        svr.add(0x0004, seq(seq(uuid16(0x0100), u16(0x0001))));  // L2CAP / SDP PSM 1（规范必填）
        svr.add(0x0005, seq(uuid16(0x1002)));                     // PublicBrowseRoot
        svr.add(0x0009, seq(seq(uuid16(0x1000), u16(0x0100))));   // SDP 1.0
        svr.add(0x0006, seq(u16(0x656e), u16(0x006a), u16(0x0100)));
        svr.add(0x0100, str("Speaker"));
        svr.add(0x0200, seq(u16(0x0100)));                        // VersionNumberList = SDP 1.0
        svr.add(0x0201, u16(DB_STATE));                           // ServiceDatabaseState
        // ★★ 2026-12-04 17:32 单变量实验：不再发布 SDP Server 记录 ★★
        //   理由：逐条对齐小爱（MI BT18，iPhone/安卓都秒连）的 8 条记录后发现，
        //   它的记录集里 **没有 handle 0x00000000 这条**，而这是"我们有、它没有"
        //   的唯一差异。小爱连 SDP 服务器本身照常响应（PSM 1），只是不把这条
        //   记录登记进数据库。
        //   保留代码供回滚，仅注释掉登记动作。
        // SDP Server 记录内容本身是合规的（0x0000/0x0001/0x0004/0x0005/0x0009 齐全），
        // 若本次实验无效，取消下一行注释即可恢复。
        // records.add(svr);
        if (false) records.add(svr);

        // ---- Device ID (PnPInformation) 记录 ----
        //   注意：0x0200~0x0205 在 DID 记录里是 PnP 自己的语义，和上面 SDP Server 的
        //   0x0200/0x0201 只是编号撞车（不同记录，互不影响）。
        Record did = new Record(0x00010003, new int[]{0x1200}, new int[]{});
        did.add(0x0000, u32(0x00010003));
        did.add(0x0001, seq(uuid16(0x1200)));                     // PnPInformation
        did.add(0x0005, seq(uuid16(0x1002)));
        did.add(0x0009, seq(seq(uuid16(0x1200), u16(0x0103))));   // Device ID 1.3
        did.add(0x0006, seq(u16(0x656e), u16(0x006a), u16(0x0100)));
        did.add(0x0100, str("Audio Sink"));
        did.add(0x0200, u16(0x0103));                             // DeviceID 规范版本 1.3
        did.add(0x0201, u16(0x0001));                             // VendorIDSource = Bluetooth SIG
        did.add(0x0202, u16(VENDOR_ID));
        did.add(0x0203, u16(PRODUCT_ID));
        did.add(0x0204, u16(VERSION_ID));
        did.add(0x0205, boolTrue());                              // PrimaryRecord = true
        records.add(did);

        // ============ 2026-12-04 16:10：补齐小爱那台「iPhone 秒连」音箱的完整记录集 ============
        //   小爱（杰理 JL 方案，MI BT18）实发 8 条记录，我们用 Mac 完整 dump 过：
        //     A2DP Sink(0x110B) / AVRCP Target(0x110C) / AVRCP(0x110E) / AVRCP Controller(0x110F)
        //     + HFP(0x111E) + SPP(0x1101) + PnP(0x1200) + SDP Server(0x1000)
        //   ★ 我们缺的是 HFP 和 SPP。
        //   现实里**没有任何一款商用蓝牙音箱是"纯 A2DP Sink 无 HFP"** ——
        //   因为 iPhone 把蓝牙音频设备当"通话+媒体"双用途，只声明 A2DP
        //   会让 iOS 判定这不是一台完整音频设备，于是读完 SDP 就静默放弃
        //   （与我们日志里"零字节 1.09s 后 reason=19"完全一致）。
        //
        //   RFCOMM 服务端尚未实现，此处只公告 SDP 记录。iOS 不会主动去连 SPP；
        //   HFP 只会在来电时尝试，不影响媒体播放路径（A2DP/AVDTP 独立于 RFCOMM）。

        // ---- HFP（Hands-Free Profile 侧，0x111E，RFCOMM channel 4）----
        Record hfp = new Record(0x00010004, new int[]{0x111E}, new int[]{0x0100, 0x0003});
        hfp.add(0x0000, u32(0x00010004));
        hfp.add(0x0001, seq(uuid16(0x111E)));                                    // HandsfreeAudioGateway
        hfp.add(0x0004, seq(seq(uuid16(0x0100)), seq(uuid16(0x0003), u16(0x0004)))); // L2CAP + RFCOMM ch4
        hfp.add(0x0005, seq(uuid16(0x1002)));
        hfp.add(0x0009, seq(seq(uuid16(0x111E), u16(0x0105))));                  // HFP 1.5
        hfp.add(0x0100, str("Hands-Free"));
        hfp.add(0x0311, u16(0x003F));                                            // 与小爱一致的特性位
        records.add(hfp);

        // ---- SPP（Serial Port，0x1101，RFCOMM channel 2）----
        Record spp = new Record(0x00010005, new int[]{0x1101}, new int[]{0x0100, 0x0003});
        spp.add(0x0000, u32(0x00010005));
        spp.add(0x0001, seq(uuid16(0x1101)));                                    // SerialPort
        spp.add(0x0004, seq(seq(uuid16(0x0100)), seq(uuid16(0x0003), u16(0x0002)))); // L2CAP + RFCOMM ch2
        spp.add(0x0005, seq(uuid16(0x1002)));
        spp.add(0x0009, seq(seq(uuid16(0x1101), u16(0x0100))));                  // SPP 1.0
        spp.add(0x0100, str("Serial Port"));
        records.add(spp);

        // ★★ 2026-12-04 修复（iPhone）：属性必须按 Attribute ID 升序输出 ★★
        //   规范要求 AttributeList 按属性 ID 递增排列。安卓的解析器是按 ID 查表的，
        //   顺序无所谓；iOS 是**流式顺序解析**，遇到比当前小的 ID 会认为列表结束或
        //   直接判非法 —— 现场表现就是"读完 A2DP 记录，一条 L2CAP 连接都不发就断"。
        //   原来 0x0006（LanguageBase）写在 0x0009 后面，两条记录都是乱序的。
        for (Record rec : records) sortAttrs(rec);
        log("SDP 记录 " + records.size() + " 条");
    }

    /** 属性按 Attribute ID 升序排列（iOS 流式解析硬要求） */
    static void sortAttrs(Record r) {
        java.util.Collections.sort(r.attrs, new java.util.Comparator<Attr>() {
            public int compare(Attr x, Attr y) { return x.id - y.id; }
        });
    }

    // ---------- PDU 处理 ----------
    /** 返回响应 PDU（含 SDP 头），不需要响应时返回 null */
    public byte[] handle(byte[] pdu) {
        if (pdu.length < 5) return null;
        int id = pdu[0] & 0xff;
        int tid = ((pdu[1] & 0xff) << 8) | (pdu[2] & 0xff);
        int plen = ((pdu[3] & 0xff) << 8) | (pdu[4] & 0xff);
        if (5 + plen > pdu.length) return null;
        int off = 5;
        // SDP PDU ID 规范表（Core Vol3 PartB §4.2）：
        //   0x01 ErrorResponse            S→C
        //   0x02 ServiceSearchRequest     C→S
        //   0x03 ServiceSearchResponse    S→C
        //   0x04 ServiceAttributeRequest  C→S
        //   0x05 ServiceAttributeResponse S→C
        //   0x06 ServiceSearchAttributeRequest  C→S
        //   0x07 ServiceSearchAttributeResponse S→C
        // 请求号 0x02/0x04/0x06 进来，必须回 0x03/0x05/0x07。
        // （中途有一版误改成回 0x02/0x04/0x06，那是把"请求号"当"响应号"发回去，
        //   协议上更错；真实故障是下面的 match() 不认 0x0100，已一并修掉。）
        try {
            switch (id) {
                case 0x02: return searchResp(tid, pdu, off);
                case 0x04: return attrResp(tid, pdu, off);
                case 0x06: return searchAttrResp(tid, pdu, off);
                default:
                    log("SDP 非法 PDU ID 0x" + Integer.toHexString(id));
                    return errResp(tid, 0x0003);   // Invalid Request Syntax
            }
        } catch (Throwable t) {
            log("SDP 解析异常 id=0x" + Integer.toHexString(id) + " " + t);
            return errResp(tid, 0x0003);
        }
    }

    /** SDP ErrorResponse(0x01)：ErrorCode(2) + ContinuationState(1) */
    static byte[] errResp(int tid, int code) {
        return pdu(0x01, tid, new byte[]{(byte) (code >> 8), (byte) code, 0x00});
    }

    /**
     * 数据元素长度。
     *
     * ★ 2026-11-24 重写：旧实现按"size 描述符 = 长度字节数 1..5"来算，完全错了。
     * 蓝牙规范（Core Vol3 PartB §3.3）里 size 描述符的含义是：
     *   0 → 值 1 字节 / 1 → 2 字节 / 2 → 4 字节 / 3 → 8 字节 / 4 → 16 字节
     *   5 → 后面 1 个字节是长度 / 6 → 后面 2 字节 / 7 → 后面 4 字节
     * 所以 `35 03 19 0B 11`（长度 3 的序列）在旧代码里被算成 0x03190B1102，
     * 越界几十亿，SDP 服务器每次都抛异常。手机自然永远读不到 A2DP 服务记录。
     */
    static int deLen(byte[] b, int off) {
        int t = b[off] & 0xff;
        switch (t & 0x07) {
            case 0: return 1;
            case 1: return 2;
            case 2: return 4;
            case 3: return 8;
            case 4: return 16;
            case 5: return b[off + 1] & 0xff;
            case 6: return ((b[off + 1] & 0xff) << 8) | (b[off + 2] & 0xff);
            case 7: return (int) (((long) (b[off + 1] & 0xff) << 24) | ((b[off + 2] & 0xff) << 16)
                    | ((b[off + 3] & 0xff) << 8) | (b[off + 4] & 0xff));
            default: return -1;
        }
    }

    static int deHeaderLen(byte[] b, int off) {
        int si = (b[off] & 0xff) & 0x07;
        if (si <= 4) return 1;
        if (si == 5) return 2;
        if (si == 6) return 3;
        return 5;
    }

    static List<Integer> uuidsIn(byte[] b, int off, int end) {
        List<Integer> out = new ArrayList<Integer>();
        int p = off;
        while (p < end) {
            int t = b[p] & 0xff;
            int hl = deHeaderLen(b, p);
            int len = deLen(b, p);
            if (len < 0 || p + hl + len > end) break;
            if (t == 0x19 && len == 2) {
                out.add(((b[p + hl] & 0xff) << 8) | (b[p + hl + 1] & 0xff));
            }
            p += hl + len;
        }
        return out;
    }

    /**
     * 搜索模式匹配。
     *
     * ★★ 2026-12-04 决定性修复：iPhone 一直连不上的真正原因在这里 ★★
     *
     * iOS / macOS 枚举服务只用一种方式（Apple 官方 performSDPQuery 文档原话）：
     *   发一条 **UUID = 0x0100 (L2CAP)**、属性范围 0x0000-0xFFFF 的请求，
     *   期待服务端把「所有 L2CAP 派生服务的全部属性」都吐出来。
     * 现场抓到的字节（一台 iPhone:22:33:44:55:66）：
     *   02 00 01 | 00 08 | 35 03 19 01 00 | 00 30 | 00
     *   PDU=ServiceSearch  TID=1  Len=8
     *   模式 = 序列(UUID16=0x0100)   MaxRecords=48   Cont=0
     * 旧 match() 只认 ServiceClassIDList（0x110B/0x110C）和浏览组 0x1002，
     * 于是回「0 条记录」→ iOS 判定该设备无任何服务 → 立刻断开（reason=0x13），
     * 界面上就是"配对不成功，请确保 蓝牙音箱已打开且在通信范围内"。
     * 安卓是直接按 0x110B 查的，所以从来没碰到这个分支——这就是"安卓通、苹果不通"的全部原因。
     */
    boolean match(Record r, List<Integer> pat) {
        if (pat.isEmpty()) return true;
        // 1) 服务类 UUID（0x110B A2DP Sink / 0x110C AVRCP Target）
        for (int c : r.classes) if (pat.contains(c)) return true;
        // 2) 协议 UUID：0x0100 L2CAP 是 iOS 的"全部服务"通配，必须命中
        for (int p : r.protos) if (pat.contains(p)) return true;
        // 3) 浏览组查询（PublicBrowseRoot 0x1002）
        if (pat.contains(0x1002)) return true;
        return false;
    }

    byte[] searchResp(int tid, byte[] pdu, int off) {
        int p = off;
        int hl = deHeaderLen(pdu, p);
        int len = deLen(pdu, p);
        int patStart = p + hl, patEnd = p + hl + len;
        List<Integer> pat = uuidsIn(pdu, patStart, patEnd);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        List<Record> hit = new ArrayList<Record>();
        for (Record r : vis()) if (match(r, pat)) hit.add(r);
        // ★ 2026-12-03：原来这里有一句 `if (total > 1) total = 1;` —— 搜索结果被硬砍成 1 条。
        //   手机做 ServiceBrowseGroup 查询时只会拿到 A2DP Sink，AVRCP Target 记录永远不可见，
        //   于是"设备是音频设备"这个判断在最关键的一步失败：连接建立后找不到控制通道。
        //   我们总共就两条记录（几十字节），远小于 L2CAP MTU，不需要 continuation。
        int total = hit.size();
        body.write((total >> 8) & 0xff); body.write(total & 0xff);
        body.write((total >> 8) & 0xff); body.write(total & 0xff);
        for (int i = 0; i < total; i++) {
            int h = hit.get(i).handle;
            body.write((h >> 24) & 0xff); body.write((h >> 16) & 0xff);
            body.write((h >> 8) & 0xff); body.write(h & 0xff);
        }
        body.write(0);
        log("SDP 搜索模式=" + pat + " 命中 " + total + " 条");
        return pdu(0x03, tid, body.toByteArray());   // ServiceSearchResponse
    }

    byte[] attrResp(int tid, byte[] pdu, int off) {
        long h = ((long) (pdu[off] & 0xff) << 24) | ((pdu[off + 1] & 0xff) << 16)
                | ((pdu[off + 2] & 0xff) << 8) | (pdu[off + 3] & 0xff);
        int p = off + 6;
        int hl = deHeaderLen(pdu, p);
        int len = deLen(pdu, p);
        List<int[]> ids = attrIds(pdu, p + hl, p + hl + len);
        Record r = null;
        for (Record x : vis()) if (x.handle == h) r = x;
        byte[] al = de(0x35, r == null ? new byte[0] : attrList(r, ids));
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((al.length >> 8) & 0xff); body.write(al.length & 0xff);
        body.write(al, 0, al.length);
        body.write(0);
        return pdu(0x05, tid, body.toByteArray());   // ServiceAttributeResponse
    }

    byte[] searchAttrResp(int tid, byte[] pdu, int off) {
        int p = off;
        int hl = deHeaderLen(pdu, p);
        int len = deLen(pdu, p);
        List<Integer> pat = uuidsIn(pdu, p + hl, p + hl + len);
        p += hl + len + 2;
        int ahl = deHeaderLen(pdu, p);
        int alen = deLen(pdu, p);
        List<int[]> ids = attrIds(pdu, p + ahl, p + ahl + alen);

        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        int n = 0;
        for (Record r : vis()) {
            if (!match(r, pat)) continue;
            byte[] one = de(0x35, attrList(r, ids));
            inner.write(one, 0, one.length);
            n++;
        }
        byte[] lists = de(0x35, inner.toByteArray());
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((lists.length >> 8) & 0xff); body.write(lists.length & 0xff);
        body.write(lists, 0, lists.length);
        body.write(0);
        log("SDP SearchAttr 命中 " + n + " 条, 回 " + lists.length + " 字节");
        return pdu(0x07, tid, body.toByteArray());   // ServiceSearchAttributeResponse
    }

    /** 解析 AttributeIDList；单元素 0x0000-0xFFFF 表示全部 */
    static List<int[]> attrIds(byte[] b, int off, int end) {
        List<int[]> out = new ArrayList<int[]>();
        int p = off;
        while (p < end) {
            int t = b[p] & 0xff;
            int hl = deHeaderLen(b, p);
            int len = deLen(b, p);
            if (len < 0 || p + hl + len > end) break;
            if (t == 0x09 && len == 2) {
                int v = ((b[p + hl] & 0xff) << 8) | (b[p + hl + 1] & 0xff);
                out.add(new int[]{v, v});
            } else if (t == 0x0A && len == 4) {
                long v = 0;
                for (int i = 0; i < 4; i++) v = (v << 8) | (b[p + hl + i] & 0xff);
                out.add(new int[]{(int) (v >> 16), (int) (v & 0xffff)});
            }
            p += hl + len;
        }
        if (out.isEmpty()) out.add(new int[]{0, 0xffff});
        return out;
    }

    byte[] attrList(Record r, List<int[]> ids) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (Attr a : r.attrs) {
            boolean want = false;
            for (int[] rg : ids) if (a.id >= rg[0] && a.id <= rg[1]) { want = true; break; }
            if (!want) continue;
            // SDP 规范：属性 ID 必须是 unsigned-16 数据元素，必须带 0x09 类型标签。
            // 原来只写裸 2 字节，苹果 OI 解析器直接判 "expected attribute id" 丢掉整条记录，
            // 表现就是 SDP status=0 但 services=0。Android 解析器不校验标签，所以只有苹果挂。
            byte[] idb = u16(a.id);
            o.write(idb, 0, idb.length);
            o.write(a.val, 0, a.val.length);
        }
        return o.toByteArray();
    }

    static byte[] pdu(int id, int tid, byte[] body) {
        byte[] out = new byte[5 + body.length];
        out[0] = (byte) id;
        out[1] = (byte) (tid >> 8); out[2] = (byte) tid;
        out[3] = (byte) (body.length >> 8); out[4] = (byte) body.length;
        System.arraycopy(body, 0, out, 5, body.length);
        return out;
    }

    static void log(String s) { BtSink.log(s); }
}
