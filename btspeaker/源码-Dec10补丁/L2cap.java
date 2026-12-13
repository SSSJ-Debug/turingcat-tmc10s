package com.lm.btsink;

import java.util.HashMap;
import java.util.Map;

/**
 * L2CAP 层：ACL 重组、信令通道、按 PSM 分发。
 * 只实现 A2DP Sink 需要的子集：动态通道、基本配置、断开。
 */
public class L2cap {

    public static final int CID_SIG = 0x0001;

    public interface Sink {
        void onChannelOpen(int cid, int psm);
        void onChannelData(int cid, int psm, byte[] data);
        void onChannelClose(int cid, int psm);
    }

    static class Chan {
        int cid;
        int psm;
        int remoteCid;
        boolean open;
        /** 我们发出的 Configure Request 已获对端确认 */
        boolean txCfg;
        /** 已回过对端的 Configure Request */
        boolean rxCfg;
    }

    private final Hci hci;
    private final Sink sink;
    private final Map<Integer, Chan> byCid = new HashMap<Integer, Chan>();
    private int nextCid = 0x0070;
    // ★ 2026-12-04 实验：SDP browse 响应 22 字节苹果收得到，attr 响应 70/96 字节收不到，
    //   怀疑控制器 ACL 缓冲远小于我们声明的 1024/672，大包被丢在 HCI 层。
    //   把 MTU 压到 64 强制分片（96 字节 → 60+36），验证这个假设。
    private int aclMtu = 64;

    // ACL 重组：每个 handle 上正在拼的上层消息
    static class Asm {
        int cid;
        int total;      // L2CAP 净荷总长（不含 4 字节头）
        byte[] buf;
        int n;
    }
    private final Map<Integer, Asm> asm = new HashMap<Integer, Asm>();
    private int sigId = 1;
    /** 诊断用：已抓取的 ACL 帧数（限量，防止长期写盘） */
    private int aclDbg = 0;
    /** 当前 ACL 句柄，由 A2dpSink 在连接建立时设置 */
    private int curHandle = 0;

    public void setHandle(int h) { curHandle = h; }

    /**
     * ★★★ 2026-12-04 稳定性硬化：链路重建时必须把所有通道状态清空。★★★
     *
     * 为什么要专门写这个方法：一段 ACL 断了，挂在它上面的所有通道**全部失效**，
     * 但 byCid 里的条目不会自己消失。反复断连重连之后会累积成两种情况：
     *   ① 旧通道的 cid 永远占着，nextCid 一路涨到很大（我们已经见过 cid 涨到 370+）；
     *   ② 更致命的是，上一轮**残留的 psm=0x19 通道**会让 avdtp.sigCid 判断失真，
     *      推手看到"已有信令通道"就不推了 —— 表现就是"重连之后怎么都连不上"。
     * 新链路一建立就把上一轮的残骸全扫掉，每次连接都是干净起点。
     */
    public void reset(String why) {
        int n = byCid.size();
        byCid.clear();
        nextCid = 0x0070;
        lastOutRefusePsm = -1;
        lastOutRefuseMs = 0;
        lastOutRefuseCode = 0;
        if (n > 0) log("L2CAP 状态已清空（" + why + "，丢弃 " + n + " 条残留通道）");
    }

    public L2cap(Hci h, Sink s, int mtu) {
        this.hci = h;
        this.sink = s;
        this.aclMtu = mtu;
    }

    /** 兼容旧签名（独立模式调用方拿不到 PB 标志时按"首片"处理） */
    public void aclIn(int handle, byte[] d) {
        aclIn(handle, 0x2, d);
    }

    /**
     * ACL 数据入口。
     *
     * ★ 2026-12-03 重写：必须按 PB（包边界）标志区分首片和续片。
     *
     *   L2CAP 头（长度 + CID）**只出现在一条上层消息的第一个 ACL 片**里。
     *   续片的 4 个字节是纯粹的媒体净荷。旧实现不区分，把每个片都当"带头的首片"，
     *   续片里那几个字节（典型 SBC 帧头 0x9C）被读成长度/CID：
     *     · 长度读成天文数字 → 这一包永远"没拼完"，后续全丢；
     *     · CID 读成 0x9C9C → 找不到通道，静默丢弃。
     *   现场表现就是：手机显示已连接、AVDTP 也 Start 了，但一点声音都没有。
     *
     * @param pb ACL Packet_Boundary_Flag（H4 头 bit12-13）
     *           0b10 / 0b00 = 上层消息首片；0b01 = 续片
     */
    public void aclIn(int handle, int pb, byte[] d) {
        if (d.length == 0) return;
        boolean first = (pb != 0x1);        // 除 0b01 续片外都按首片处理
        Asm a = asm.get(handle);
        try {
            if (first) {
                if (d.length < 4) return;
                int l2len = (d[0] & 0xff) | ((d[1] & 0xff) << 8);
                int cid = (d[2] & 0xff) | ((d[3] & 0xff) << 8);
                // 【诊断】限量抓 ACL 原始字节。手机「已保存但不连」时，
                // 这是唯一能判定"到底发没发 SDP 查询"的证据：
                //   有 cid=112/113 且首字节 0x06 → 发了，是我们没回好；
                //   完全没这一行 → 手机压根没发，问题在它的 profile 触发条件。
                // ★ 2026-12-03：媒体包的原始字节**绝不能**打进日志。
                //   A2DP 每秒 60~70 个 608 字节的包，hx() 是逐字节 String 拼接，
                //   在 A83T 单核 A7 上光这一步就吃掉十几毫秒 CPU，而且 BtSink.log
                //   是 synchronized + 每次都 flush —— 直接和"读串口"抢时间，
                //   表现为听感断续。默认只保留 ≤100 字节的低频包（SDP/信令）。
                Chan dbgCh = byCid.get(Integer.valueOf(cid));
                boolean dbgMedia = (dbgCh != null && dbgCh.psm == 0x0019 && dbgCh.open
                        && l2len > 100);
                if (aclDbg < 120 && !dbgMedia) {
                    aclDbg++;
                    try { BtSink.log("[ACL] h=" + handle + " pb=" + pb + " cid=" + cid
                            + " len=" + l2len + " | " + hx(d)); } catch (Throwable ignored) {}
                }
                if (l2len <= 0 || l2len > 65535) return;
                a = new Asm();
                a.cid = cid;
                a.total = l2len;
                a.buf = new byte[l2len];
                int n = Math.min(l2len, d.length - 4);
                System.arraycopy(d, 4, a.buf, 0, n);
                a.n = n;
                asm.put(handle, a);
            } else {
                if (a == null) return;      // 续片但首片已丢，无从补救
                int n = Math.min(a.total - a.n, d.length);
                if (n <= 0) return;
                System.arraycopy(d, 0, a.buf, a.n, n);
                a.n += n;
            }

            if (a.n < a.total) return;      // 还没拼完，等下一片

            asm.remove(handle);
            byte[] payload = new byte[a.total];
            System.arraycopy(a.buf, 0, payload, 0, a.total);
            if (a.cid == CID_SIG) signaling(payload);
            else {
                Chan c = byCid.get(Integer.valueOf(a.cid));
                if (c != null && c.open) sink.onChannelData(a.cid, c.psm, payload);
            }
        } catch (Throwable t) {
            asm.remove(handle);             // 任何异常都不能让拼装状态卡死
        }
    }

    /** 兼容旧签名（内部已不再使用 4 字节头偏移） */
    private void deliver(int cid, byte[] pdu, int off) {
        byte[] payload = new byte[pdu.length - off];
        System.arraycopy(pdu, off, payload, 0, payload.length);
        if (cid == CID_SIG) {
            signaling(payload);
        } else {
            Chan c = byCid.get(cid);
            if (c != null && c.open) sink.onChannelData(cid, c.psm, payload);
        }
    }

    public void sendPdu(int cid, byte[] payload) {
        send(cid, payload);
    }

    public void send(int cid, byte[] payload) {
        // ★ 2026-12-03 新增：链路没建立时绝不硬发。
        //   ACL handle 0x0000 是保留值，控制器会直接丢弃；旧代码发出去后毫无痕迹，
        //   现场就是"日志里明明回了 Connection Response，手机却每 6 秒重试一次"。
        if (curHandle <= 0) {
            BtSink.log("[A2DP] ★ L2CAP 无法发送：ACL 链路未建立（curHandle=" + curHandle
                    + "），cid=" + cid + " 长度=" + payload.length
                    + " —— 多半是 Connection Complete 事件丢了");
            return;
        }
        // ★ 2026-11-24 修复：L2CAP 长度字段 = 净荷长度，不包含 4 字节头本身。
        //   旧代码写 payload.length + 4，对端会以为后面还有 4 字节，把下一个包的开头
        //   当成续包拼进去 → 整条通道失步。手机侧表现就是"连接请求发出去就没了"。
        // ★★ 2026-12-03 关键修复（决定性）：L2CAP 头里的 CID 必须是**对端**的通道号。★★
        //
        //   L2CAP 规范：Channel ID = "the destination channel endpoint for the packet"，
        //   也就是「收包方」的 cid。我们的 byCid 里存的是**本机** cid，只用于内部索引，
        //   直接写进包里，手机就会拿它自己的编号去查 —— 查不到，静默丢弃。
        //
        //   现象完全对得上：
        //     · 信令通道 CID 恒为 0x0001，双方一致 → ECHO 通、Connection Response 通；
        //     · 动态通道（SDP cid=112 / AVDTP）全是本机编号 → 手机收不到任何响应，
        //       于是反复重建通道、30 秒超时、最后停在"已保存"。
        int outCid = cid;
        if (cid != CID_SIG) {
            Chan tc = byCid.get(Integer.valueOf(cid));
            if (tc != null && tc.remoteCid > 0) outCid = tc.remoteCid;
        }
        int hdr = payload.length;
        int max = Math.max(32, aclMtu - 4);
        int pos = 0;
        boolean first = true;
        while (pos < payload.length || first) {
            int n = Math.min(max, payload.length - pos);
            byte[] out = new byte[4 + n];
            out[0] = (byte) (hdr & 0xff);
            out[1] = (byte) ((hdr >> 8) & 0xff);
            out[2] = (byte) (outCid & 0xff);
            out[3] = (byte) ((outCid >> 8) & 0xff);
            System.arraycopy(payload, pos, out, 4, n);
            try {
                hci.acl(curHandle, first ? 0x2 : 0x1, out);
            } catch (Exception e) {
                // ★ 不能静默：写失败必须留痕，否则现场表现就是"回了但手机没收到"，无从下手
                BtSink.log("[A2DP] L2CAP 发送失败 handle=0x" + Integer.toHexString(curHandle) + " " + e);
                return;
            }
            pos += n;
            first = false;
        }
    }

    // ---------------- 信令 ----------------

    /** 主动发的信令（Request）：用自增标识 */
    private void sig(int code, byte[] params) {
        sigWithId(sigId++, code, params);
    }

    /**
     * ★ 2026-11-24 修复：**响应必须回填对端的标识符**。
     *   规范要求 Response 的 Identifier 与对应 Request 完全一致，对不上就是"未知响应"，
     *   对端只能丢包然后等 RTX 超时重发——手机侧表现就是转圈 → 超时 → "无法通信"。
     *   旧实现所有 Response 都用自己那个自增计数器，纯属碰巧对上。
     */
    private void sigResp(int reqId, int code, byte[] params) {
        sigWithId(reqId, code, params);
    }

    private void sigWithId(int id, int code, byte[] params) {
        byte[] p = new byte[4 + params.length];
        p[0] = (byte) code;
        p[1] = (byte) (id & 0xff);
        p[2] = (byte) (params.length & 0xff);
        p[3] = (byte) ((params.length >> 8) & 0xff);
        System.arraycopy(params, 0, p, 4, params.length);
        send(CID_SIG, p);
    }

    private void signaling(byte[] b) {
        int i = 0;
        while (i + 4 <= b.length) {
            int id = b[i + 1] & 0xff;
            int code = b[i] & 0xff;
            int len = (b[i + 2] & 0xff) | ((b[i + 3] & 0xff) << 8);
            if (i + 4 + len > b.length) break;
            byte[] p = new byte[len];
            System.arraycopy(b, i + 4, p, 0, len);
            handleSignal(id, code, p);
            i += 4 + len;
        }
    }

    private void handleSignal(int id, int code, byte[] p) {
        BtSink.log("[A2DP] 信令 in code=0x" + Integer.toHexString(code)
                + " id=" + (id & 0xff) + " len=" + p.length + " " + hx(p));
        switch (code) {
            case 0x02: { // Connection Request
                int psm = (p[0] & 0xff) | ((p[1] & 0xff) << 8);
                int scid = (p[2] & 0xff) | ((p[3] & 0xff) << 8);
                // ★★★ 2026-12-04 安卓保护：手机自己来开 AVDTP 通道 → 撤回我方"主动推"。★★★
                //   安卓是自己会开 0x19 的（不像 iPhone），如果我们 300ms 的推手
                //   和它撞在同一瞬，会同时存在两条信令通道：先建成的那条占住
                //   sigCid，后建成的那条会被当成**媒体通道**喂进解码器，
                //   结果是"连上了但没声音/杂音"。所以对端一伸手，我们立刻让路。
                if (psm == 0x0019) {
                    java.util.Iterator<Chan> itc = byCid.values().iterator();
                    while (itc.hasNext()) {
                        Chan pc = itc.next();
                        if (pc.psm == 0x0019 && pc.remoteCid == 0 && !pc.open) {
                            itc.remove();
                            log("手机自己来开 AVDTP 了 → 撤回我方未完成的主动通道 cid=" + pc.cid);
                        }
                    }
                }
                // 同一 SCID 重发（对端没收到我们的响应、RTX 超时重试）→ 复用原通道，
                // 只补发响应。旧实现每重发一次就新建一个通道，越重试越乱。
                Chan dup = null;
                for (Chan x : byCid.values()) if (x.remoteCid == scid && x.psm == psm) { dup = x; break; }
                if (dup != null) {
                    byte[] r0 = new byte[8];
                    r0[0] = (byte) (dup.cid & 0xff); r0[1] = (byte) (dup.cid >> 8);
                    r0[2] = (byte) (scid & 0xff); r0[3] = (byte) (scid >> 8);
                    sigResp(id, 0x03, r0);
                    log("L2CAP conn 重发，复用 cid=" + dup.cid);
                    break;
                }
                Chan c = new Chan();
                c.cid = nextCid++;
                c.psm = psm;
                c.remoteCid = scid;
                byCid.put(c.cid, c);
                // ★★ 2026-12-03 决定性修复：Connection Response 的 DCID / SCID 原来写反了。★★
                //
                //   Connection Response 参数：DCID(2) + SCID(2) + Result(2) + Status(2)
                //     · DCID = "本机（响应方）的本地 cid"  → 对端发数据时用的 cid
                //     · SCID = "对端（请求方）的 cid"      → 我们发数据时用的 cid
                //   旧代码把两者交换了：DCID 填了手机的 scid，SCID 填了我们自己的 cid。
                //
                //   后果是致命的，而且现象极隐蔽：Android 的 L2CAP 收到响应后按 **SCID**
                //   查找自己那个等待中的 CCB（l2cu_find_ccb_by_cid）。我们回的 SCID 是
                //   自己的 112，它当然找不到 → 判定"未知响应" → 直接丢弃。
                //   于是 SDP 通道停在半开状态：手机不再发 Configure Request、不再发 SDP 查询，
                //   静默十几秒后放弃、主动断开（reason=19）。
                //   现场日志就长这样：
                //     20:14:35.291  L2CAP conn psm=0x1 cid=112
                //     20:14:48.494  已断开 reason=19        ← 中间什么都没有
                byte[] r = new byte[8];
                r[0] = (byte) (c.cid & 0xff); r[1] = (byte) (c.cid >> 8);   // DCID = 本机 cid
                r[2] = (byte) (scid & 0xff);  r[3] = (byte) (scid >> 8);    // SCID = 对端 cid
                r[4] = 0; r[5] = 0;                                          // Result = 成功
                r[6] = 0; r[7] = 0;                                          // Status = 无附加信息
                sigResp(id, 0x03, r);
                log("L2CAP conn psm=0x" + Integer.toHexString(psm) + " 本机cid=" + c.cid
                        + " 对端cid=" + scid);
                // 主动发自己的配置请求（MTU 672）
                // 选项编码必须三段：type(0x01) + len(0x02) + value(2 字节)。
                // 旧实现漏了 len 字节，手机收到畸形选项会回 Reject，通道直接建不起来。
                byte[] cfg2 = new byte[8];
                cfg2[0] = (byte) (scid & 0xff); cfg2[1] = (byte) (scid >> 8);
                cfg2[2] = 0; cfg2[3] = 0;
                cfg2[4] = 0x01;                                   // 选项类型：MTU
                cfg2[5] = 0x02;                                   // 选项长度：2
                cfg2[6] = (byte) (aclMtu & 0xff);
                cfg2[7] = (byte) ((aclMtu >> 8) & 0xff);
                sig(0x04, cfg2);
                break;
            }
            case 0x03: { // Connection Response（我方主动发起时）
                // ★ 2026-12-04 补全：原来这里是空的，等于"本机永远不会主动开通道"。
                //   参数：DCID(2) + SCID(2) + Result(2) + Status(2)
                //     · DCID = 对端的本地 cid（之后发数据给它用这个号）
                //     · SCID = 我们请求里填的 cid → 用它找回自己那条 Chan
                //   Result：0x0000=Pending（还要再回一次）0x0001=Success 其它=失败
                if (p.length < 8) { log("L2CAP conn-rsp 长度不足 " + p.length); break; }
                int rdcid = (p[0] & 0xff) | ((p[1] & 0xff) << 8);
                int rscid = (p[2] & 0xff) | ((p[3] & 0xff) << 8);
                int rres = (p[4] & 0xff) | ((p[5] & 0xff) << 8);
                Chan cc = byCid.get(rscid);
                if (cc == null) {
                    log("L2CAP conn-rsp 未知 scid=" + rscid + "（已分配 " + byCid.keySet() + "）");
                    break;
                }
                if (rres == 0x0000) { log("L2CAP conn-rsp pending cid=" + rscid); break; }
                if (rres != 0x0001) {
                    log("L2CAP 主动连接被拒 cid=" + rscid + " result=0x" + Integer.toHexString(rres));
                    byCid.remove(rscid);
                    // ★ 2026-12-04：把"被拒"这个事实暴露出去，A2dpSink 的推手
                    //   看见它必须立刻收手 —— 否则每 300ms 重推一次会把 iPhone
                    //   的 L2CAP 资源耗到 "No Resources(0x4)"，越推越连不上。
                    lastOutRefusePsm = cc.psm;
                    lastOutRefuseMs = System.currentTimeMillis();
                    lastOutRefuseCode = rres;
                    break;
                }
                cc.remoteCid = rdcid;
                log("L2CAP 主动连接成功 本机cid=" + cc.cid + " 对端cid=" + rdcid
                        + " psm=0x" + Integer.toHexString(cc.psm));
                // 发起方必须先送 Configure Request，否则通道停在 CLOSED 态
                byte[] ocfg = new byte[8];
                ocfg[0] = (byte) (rdcid & 0xff); ocfg[1] = (byte) (rdcid >> 8);
                ocfg[2] = 0; ocfg[3] = 0;
                ocfg[4] = 0x01; ocfg[5] = 0x02;
                ocfg[6] = (byte) (aclMtu & 0xff);
                ocfg[7] = (byte) ((aclMtu >> 8) & 0xff);
                sig(0x04, ocfg);
                break;
            }
            case 0x04: { // Configure Request
                int dcid = (p[0] & 0xff) | ((p[1] & 0xff) << 8);
                Chan c = byCid.get(dcid);
                if (c == null) {
                    // 走到这里说明对端用的 cid 不是我们分配的 —— 一定是前面
                    // Connection Response 的 DCID 填错了。必须留痕，不能静默。
                    log("L2CAP config 未知 dcid=" + dcid + "（已分配 " + byCid.keySet() + "）");
                    return;
                }
                // ★★ 2026-12-03 决定性修复 #2：Configure Response 里的通道号必须填【对端】的。★★
                //
                //   Configure Response 参数：CID(2) + Flags(2) + Result(2)
                //   规范里这个字段代表"响应接收方的通道端点"，也就是**对端的 cid**。
                //   实证在对手包里：手机回我们的 Configure Response 填的是 0x71=113，
                //   而 113 正是我们本机的 cid —— 手机填的是"收包方"的号。
                //
                //   我们原来填自己的 c.cid（113），Android 收到后走
                //     l2c_process_sig_cmd → L2CAP_CONF_RSP → STREAM_TO_UINT16(cid)
                //     → l2cu_find_ccb_by_cid(NULL, cid)  ← 按 **local_cid**(94) 查
                //   ！查不到 → 打一行 "no CCB for CID" 就丢包，不报错。
                //
                //   后果：两边的 Configure 谁都完成不了，通道永远停在 CONFIG 态，
                //   手机不会发 SDP 查询、也不会发 AVDTP Discover，静默 30 秒后关通道、
                //   断链路（reason=19）。现场日志就是：
                //     20:37:52.364  L2CAP open cid=113 psm=0x1     ← 我们以为开了
                //     （之后 30 秒零数据）
                //     20:38:52.528  通道关闭 cid=115
                //     20:38:56.535  已断开 reason=19
                byte[] r = new byte[6];
                r[0] = (byte) (c.remoteCid & 0xff); r[1] = (byte) (c.remoteCid >> 8);
                r[2] = 0; r[3] = 0; r[4] = 0; r[5] = 0;
                sigResp(id, 0x05, r);
                c.rxCfg = true;
                log("L2CAP 配置确认已回 对端cid=" + c.remoteCid + "（本机cid=" + c.cid + "）");
                if (!c.open && c.rxCfg && c.txCfg) {
                    c.open = true;
                    log("L2CAP open cid=" + c.cid + " psm=0x" + Integer.toHexString(c.psm));
                    sink.onChannelOpen(c.cid, c.psm);
                }
                break;
            }
            case 0x05: { // Configure Response（对端确认了我们发的 Configure Request）
                // 参数：CID(2) + Flags(2) + Result(2)。这个 CID 是**收包方**的，
                // 也就是我们自己的 cid —— 手机回包时填的正是 113/114/115。
                if (p.length < 6) break;
                int lcid = (p[0] & 0xff) | ((p[1] & 0xff) << 8);
                int result = (p[4] & 0xff) | ((p[5] & 0xff) << 8);
                Chan c = byCid.get(lcid);
                if (c == null) {
                    log("L2CAP config-rsp 未知 cid=" + lcid + "（已分配 " + byCid.keySet() + "）");
                    break;
                }
                if (result != 0) {
                    log("L2CAP 对端拒绝配置 cid=" + lcid + " result=0x" + Integer.toHexString(result));
                    break;
                }
                c.txCfg = true;
                // 只有两个方向都协商完，通道才算真正 OPEN，才能收发数据。
                if (!c.open && c.rxCfg && c.txCfg) {
                    c.open = true;
                    log("L2CAP open cid=" + c.cid + " psm=0x" + Integer.toHexString(c.psm));
                    sink.onChannelOpen(c.cid, c.psm);
                }
                break;
            }
            case 0x06: { // Disconnection Request
                int dcid = (p[0] & 0xff) | ((p[1] & 0xff) << 8);
                Chan c = byCid.remove(dcid);
                // Disconnection Response：DCID(2) + SCID(2)
                // 规范原文：Destination CID = **发送**这个响应的设备的通道端点（本机）；
                //           Source CID      = **接收**这个响应的设备的通道端点（对端）。
                // 旧实现把两者交换了 —— 不致命，但会让对端的通道状态机收到不匹配的号。
                byte[] r = new byte[4];
                if (c != null) {
                    r[0] = (byte) (c.cid & 0xff);       r[1] = (byte) (c.cid >> 8);
                    r[2] = (byte) (c.remoteCid & 0xff); r[3] = (byte) (c.remoteCid >> 8);
                } else {
                    r[0] = (byte) (dcid & 0xff); r[1] = (byte) (dcid >> 8);
                    r[2] = 0; r[3] = 0;
                }
                sigResp(id, 0x07, r);
                if (c != null) {
                    c.open = false;
                    sink.onChannelClose(c.cid, c.psm);
                }
                break;
            }
            case 0x08: { // Echo Request
                sigResp(id, 0x09, p);
                break;
            }
            case 0x09: { // Echo Response —— 能收到就说明链路双向通、对端 L2CAP 活着
                BtSink.log("[A2DP] ★ ECHO 回包：链路双向正常");
                break;
            }
            case 0x0A: { // Information Request
                if (p.length >= 2) {
                    int type = (p[0] & 0xff) | ((p[1] & 0xff) << 8);
                    byte[] r;
                    if (type == 0x0002) {           // Extended features：结果 + 4 字节特性位图
                        r = new byte[8];
                        r[0] = 0x02; r[1] = 0x00; r[2] = 0; r[3] = 0;
                        r[4] = 0; r[5] = 0; r[6] = 0; r[7] = 0;
                    } else if (type == 0x0003) {     // Fixed channels：结果 + 8 字节通道位图
                        r = new byte[12];
                        r[0] = 0x03; r[1] = 0x00; r[2] = 0; r[3] = 0;
                        r[4] = 0x02;                 // 只支持信令通道(CID 0x0001 → bit1)
                        r[5] = 0; r[6] = 0; r[7] = 0;
                        r[8] = 0; r[9] = 0; r[10] = 0; r[11] = 0;
                    } else {                         // 其他类型：Result=0x0001 不支持
                        r = new byte[6];
                        r[0] = (byte) (type & 0xff); r[1] = (byte) (type >> 8);
                        r[2] = 0x01; r[3] = 0;
                        r[4] = 0; r[5] = 0;
                    }
                    sigResp(id, 0x0B, r);
                }
                break;
            }
            default:
                break;
        }
    }

    public Chan chanOf(int cid) { return byCid.get(cid); }

    static String hx(byte[] b) {
        if (b == null) return "";
        StringBuilder s = new StringBuilder(b.length * 3);
        for (int i = 0; i < b.length && i < 48; i++) {
            int v = b[i] & 0xff;
            if (v < 16) s.append('0');
            s.append(Integer.toHexString(v)).append(' ');
        }
        return s.toString().trim();
    }

    /** 诊断用：主动发一个 L2CAP Echo Request，看对端认不认这条链路 */
    public void probeEcho(int seq) {
        byte[] e = new byte[8];
        e[0] = 0x08;
        e[1] = (byte) (0x90 + (seq & 0x3f));
        e[2] = 0x04;
        e[3] = 0x00;
        e[4] = 'P'; e[5] = 'I'; e[6] = 'N'; e[7] = 'G';
        BtSink.log("[A2DP] ECHO 探针 #" + seq + " 发出（cid=1, handle=0x"
                + Integer.toHexString(curHandle) + "）");
        send(CID_SIG, e);
    }

    /** 最近一次"我方主动发起被拒"的 PSM / 时间 / 结果码（供 A2dpSink 判断要不要收手） */
    public volatile int lastOutRefusePsm = -1;
    public volatile long lastOutRefuseMs = 0;
    public volatile int lastOutRefuseCode = 0;

    /** 主动向对端发起 L2CAP 连接（用于媒体传输通道） */
    public int connect(int psm) {
        Chan c = new Chan();
        c.cid = nextCid++;
        c.psm = psm;
        c.remoteCid = 0;
        byCid.put(c.cid, c);
        byte[] r = new byte[4];
        r[0] = (byte) (psm & 0xff); r[1] = (byte) (psm >> 8);
        r[2] = (byte) (c.cid & 0xff); r[3] = (byte) (c.cid >> 8);
        sig(0x02, r);
        return c.cid;
    }

    public void close(int cid) {
        Chan c = byCid.get(cid);
        if (c == null) return;
        byte[] r = new byte[4];
        r[0] = (byte) (c.remoteCid & 0xff); r[1] = (byte) (c.remoteCid >> 8);
        r[2] = (byte) (c.cid & 0xff); r[3] = (byte) (c.cid >> 8);
        sig(0x06, r);
        byCid.remove(cid);
    }

    static void log(String s) { BtSink.log(s); }
}
