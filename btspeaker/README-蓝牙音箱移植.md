# 图灵猫 TCMC10S 变身蓝牙音箱 —— 移植全记录

> 🔑 **换 AI 接手请说暗号 `TLM 接棒`，并先读 `~/Desktop/图灵猫/HANDOFF-TLM-接棒-20261211.md`**（唯一权威最新状态，别从头翻历史）。

> 把「蓝牙音箱复刻项目」从 BCM4330 + ttyS1 移植到 **RTL8723BU + USB 私有字符设备**
> 结果：安卓手机可正常连接、播放、出声；苹果待验证。
> 日期：2026-12-11

---

## 一、最终成果

```
安卓手机 → 搜索 "TLM Cat 001" → 配对（免确认）→ 播放 → 图灵猫喇叭出声 ✅
```

| 项目 | 值 |
|---|---|
| 蓝牙名 | `TLM Cat 001`（图灵猫拼音首字母 + 型号） |
| 设备类 | `0x240414`（音频/音箱） |
| 扫描使能 | `3`（可被搜索 + 可被连接） |
| 编码 | SBC 44.1kHz 2ch（Joint Stereo，bitpool 2~25） |
| 音频输出 | I2S → ALC5623 内置喇叭 |

---

## 二、这台设备的特殊之处（决定了一切）

| 项 | 实况 |
|---|---|
| 蓝牙芯片 | **RTL8723BU**（WiFi + BT 二合一，USB 接口） |
| 驱动 | `rtk_btusb.ko`（厂商私有，**不是** 标准 btusb） |
| 设备节点 | **`/dev/rtk_btusb`**（字符设备，major 245） |
| HCI 串口 | **不存在**（`/dev/ttyS*` 全无） |
| 内核蓝牙栈 | **没编译**（`/proc/net/bluetooth` 不存在，`/sys/class/bluetooth` 空） |
| 系统版本 | Android 4.4.2（无 A2DP Sink，无 setsid/nohup/grep/head/mknod） |

**结论：项目原本"独占打开 HCI 串口"的方案在这里完全不适用**，必须改传输层。

---

## 三、核心突破：那个隐形的 ioctl

### 症状
往 `/dev/rtk_btusb` 写 HCI 命令（哪怕格式完全正确），**永远 0 字节应答**。

### 分析过程
1. 拉下 `rtk_btusb.ko`，`strings` 发现：`btchr_write` / `btchr_read` / `btchr_ioctl` / `hci_send_to_stack` / `"HCI not running"`
2. 读内核日志：`btusb_close: hci running 0`
3. **推断：驱动有个 "hci running" 门闩，为 0 时 write 直接丢包**
4. 这是 `hci_uart` 系驱动的经典模型 —— 必须先设协议

### 解法（**这是整个移植的钥匙**）

```c
#define HCIUARTSETPROTO _IOW('U', 200, int)   /* 0x400455C8 */
#define HCIDEVUP        _IOW('H', 201, int)

fd = open("/dev/rtk_btusb", O_RDWR);
ioctl(fd, HCIUARTSETPROTO, 0);   /* 0 = HCI_UART_H4 ★关键 */
ioctl(fd, HCIDEVUP, 0);
/* 之后 write/read 就是真正的 HCI 包 */
```

**验证：**
```
发 01 01 10 00 (Read_Local_Version)
收 04 0e 0c 02 01 10 00 06 4c 1e 06 5d 00 ff c3
   └ HCI 4.0  └ LMP 4.0  └ 厂商 0x005d=Realtek  └ LMP 0xc3ff ✓
```

### ⚠️ 三个反直觉的点

1. **ioctl 状态是"按 fd"的，不是全局的** —— 必须在**同一个进程**里打开并 ioctl。
   实测：A 进程 ioctl 后关闭，B 进程重新打开直接写 → 收不到任何应答。
2. **每次 close 都会复位** —— 扫描使能、名字这些都会回到默认值，所以进程必须常驻不关 fd。
3. **`HCI_Reset` 返回 `status=0x03 硬件失败`** —— 这是正常的（固件已打补丁的热启动态），**不要因此以为芯片坏了**。

---

## 四、技术栈映射（项目 → 本机）

| 项目原设计 | 本机实现 | 改动量 |
|---|---|---|
| `btsink.jar`（Hci/L2cap/Sdp/Avdtp/A2dpSink/Media） | **原封不动直接用** | 0 |
| `NativeTty.nOpen`（开 tty + termios） | 改成开 `/dev/rtk_btusb` + **两个 ioctl** | 重写 |
| `SbcCodec`（OI codec JNI） | 换成 **BlueZ 4.101 的 `sbc.c`** | 重写 |
| `libsbcjni.so`（NDK 编） | **`-nostdlib` + 直接系统调用**，无 NEEDED 依赖 | 重写 |
| `bt_speaker.sh`（BTOFF/BTON 与网关交接） | 无需（本机无网关），直接独占 | 简化 |
| 蓝牙名（jar 内常量） | **传输层全文替换**（见下） | 新增 |

### 为什么 .so 要 `-nostdlib`

安卓 linker 不认 glibc 的版本化符号（`open@GLIBC_2.4`），dlopen 会报
`cannot locate symbol "write"`。所以：

- `open/read/write/close/ioctl/fcntl` → 全部改成 **ARM `svc #0` 直接系统调用**
- `malloc/free/memcpy/memset` → 自己实现（静态池 + 逐字节）
- 用 `-nostdlib` 链接 → **DT_NEEDED 为空**，安卓可直接加载
- 必须 `-Wl,--hash-style=both`（4.4 的 linker 要 **DT_HASH**，只有 GNU_HASH 会报 `empty/missing DT_HASH`）
- 必须 `-fno-builtin`（见坑 1）

### 蓝牙名怎么改的（重要）

jar 里的名字是 dex 字符串常量，**不能直接改** —— dex 规范要求 string_ids 按 UTF-16 排序，
把 `T70L 音箱` 改成 `TLM Cat 001` 会破坏排序，Dalvik 直接 `Aborted`（exit 134）。

**解法：在 `nWrite` 里做全文替换**（旧名与新名都是 11 字节，等长替换，不动任何长度字段）：

```c
static const jbyte OLDN[11] = {'T','7','0','L',' ',0xE9,0x9F,0xB3,0xE7,0xAE,0xB1};
static const jbyte NEWN[11] = {'T','L','M',' ','C','a','t',' ','0','0','1'};
/* 扫描整个写缓冲区，命中就替换 */
```

这样 `Write_Local_Name`(0x0C13)、`Write_Extended_Inquiry_Response`(0x0C52) 里的名字
**全部被换掉** —— 手机扫描看到的是新名，芯片里存的也是新名。

---

## 五、踩坑清单（我们实际踩的）

### 坑 1（最贵）：`memset` 无限自递归 → 栈溢出 → 线程崩溃

**现象**：A2DP 连上了、媒体包也收到了，但**永远没声音**；日志停在 `播放线程已起`，
**没有下一行 `AudioTrack ... 解码器=true`**。

**定位**：logcat 里有
```
F/libc: Fatal signal 11 (SIGSEGV) at 0x5ca3dff8, thread sbc-player
#00 pc 00000b3c libttyfix.so (memset+4)
#01 pc 00000b4c libttyfix.so (memset+20)
fault addr 5ca3dff8 / sp 5ca3e000   ← 正好踩在栈底保护页
```

**根因**：我手写的 `memset` 是逐字节循环，**GCC 在 `-O2` 下把这个循环识别成 `memset`，
替换成对 `memset` 的调用** → 调用自己 → 无限递归 → 栈溢出。

**解法**：编译加 **`-fno-builtin -fno-tree-loop-distribute-patterns`**。

> 这个坑极其隐蔽：编译无警告、`nm` 看不到问题，只有 objdump 反汇编才看得出自调用。
> **凡是自己实现 memcpy/memset 的 `-nostdlib` 库，必须加 `-fno-builtin`。**

### 坑 2：跨进程改名字 → 打乱 btsink 的 HCI 帧流

**现象**：用另一个进程发 `Write_Local_Name` 后，btsink 开始大面积 `命令 0xc1a 无 Command Complete（超时）`。

**根因**：两个进程同时写同一个字符设备，字节流交错，btsink 的帧解析器失步。

**解法**：不要跨进程写。改成传输层全文替换（见上）。

### 坑 3：`ln` / `mknod` 在 4.4 上不可用

**现象**：`ln -sf` 报 `link failed No such file or directory`；`mknod: not found`。

**解法**：自己写静态 ARM 程序调 `symlink()`（`mkdev.c`），交叉编译后推上去跑。
**顺带验证了"静态链接的 ARM 程序能在安卓上直接运行"这条路，后面全用它。**

### 坑 4：驱动 `O_NONBLOCK` 依然阻塞读

**现象**：`nOpen` 里做"排空残留字节"，用 `O_NONBLOCK` 打开，`read` 依然卡死。

**解法**：去掉排空逻辑，靠上层 HCI 帧的 `0x04` 同步字自行纠偏。

### 坑 5：进程随 adb shell 退出被杀

**现象**：`adb shell su -c "... &"` 起的进程，shell 一退就没。
**根因**：安卓 4.4 没有 `setsid` / `nohup`。
**解法**：写 `btstart`、`dstart` 两个静态程序，自己做 `fork()` + `setsid()` + `exec()`。

### 坑 6：dex 字符串不能随便改

见上文"蓝牙名怎么改的"。改完还要重算 **adler32 checksum** 和 **SHA-1 signature**，
即使重算了，排序不变式仍会让 Dalvik `Aborted`。

### 坑 7：扫描使能写成功但读回 0

**根因**：**每次 close 设备驱动就复位**。
**解法**：进程必须常驻持有 fd（`hcikey2 adv <name>` 就是干这个的）。

### 坑 8：设备上没有 grep/head/cut/pidof

**解法**：所有筛选放到 H3C 侧做；脚本里用 `busybox grep`（btsink 项目踩坑清单坑 15 也提到了这个）。

---

## 六、部署清单

### 设备上需要这些文件（全部在 `/data/local/tmp/`）

| 文件 | 作用 |
|---|---|
| `btsink.jar` | 项目原版 A2DP 协议栈（classes.dex） |
| `libsbcjni.so` | **定制**：HCI 传输 + BlueZ SBC 解码 + 名字过滤 |
| `libttyfix.so` | **同一个文件复制一份**（jar 会分别 load 两个名字） |
| `mkdev` | 建 `/dev/ttyS1 -> /dev/rtk_btusb` 软链 |
| `btstart` | 脱离启动器（fork+setsid+exec app_process） |
| `hcikey2` | HCI 诊断工具（scan/adv/name/inq 模式） |

### 启动顺序

```bash
chmod 666 /dev/rtk_btusb
/data/local/tmp/mkdev                      # 建 /dev/ttyS1
/data/local/tmp/btstart                    # 起 A2DP Sink（后台常驻）
```

### 开机自启

已写入 `/system/etc/install-recovery.sh`：

```sh
sleep 20
setprop service.adb.tcp.port 5555
setprop ctl.restart adbd
svc wifi enable
sleep 8
/data/local/tmp/mkdev
chmod 666 /dev/rtk_btusb
/data/local/tmp/btstart
```

### 前置条件

- **`com.android.bluetooth` 必须禁用**（`pm disable com.android.bluetooth`），否则系统栈会抢 `/dev/rtk_btusb`
- 系统蓝牙设置界面因此失效，这是**预期行为**（本项目独占控制器）

---

## 七、验证方法

### 1. 通道是否通

```bash
/data/local/tmp/hcikey2 /dev/rtk_btusb 01011000     # 读本地版本
# 期望: 04 0e 0c 02 01 10 00 06 4c 1e 06 5d 00 ff c3
```

### 2. 是否在广播

```bash
/data/local/tmp/hcikey2 /dev/rtk_btusb scan
# 期望 Read_Scan_Enable 返回 03
```

### 3. 是否在解码

```bash
cat /data/local/tmp/dec.log
# 期望: DEC in=345 head=9cbd19d8 used=... wr=...
```

### 4. 是否崩溃

```bash
adb logcat -d | grep "Fatal signal"
```

---

## 八、进阶：升级到 Dec-10 完整版（支持 iPhone）

### 为什么必须升级

Dec-03 老版（25KB）只够安卓用。iPhone 连不上，因为缺**坑 1** 那个修复：
iOS 的 AVDTP 注册窗口只有 **25~57ms**，必须在 SDP 发出后 20~25ms 内主动推。

### 三个致命的隐藏坑

#### 坑 A（最隐蔽）：`BtSink.main()` 跑的根本不是完整实现

Dec-10 源码里有两个实现：

| 类 | 性质 | 具备的能力 |
|---|---|---|
| `BtSink` | **精简版**（自带一套最小 HCI/L2cap/Sdp/Avdtp） | ❌ 没有 0x04 Accept、❌ 没有 iOS 抢注、❌ IAC 参数错误 |
| `A2dpSink` | **完整版**（1398 行，iOS 抢注/AVRCP/统计全都有） | ✅ 全部 |

而 Dec-10 的 `BtSink.main()` 写的是 `new BtSink().run()` —— **跑的是精简版**。
Dec-03 老版是 `new A2dpSink()`，所以老版能连。

**表现**：手机点连接 → 8 秒后 `ACL 连接失败 status=16`（`status 0x10 = Connection Accept Timeout`）。
日志里只有 `事件 0x4 len=12`（走到 `default` 分支只打印），**没有 `Accept(0x0409)`**。

**解法**（两处补丁）：

```java
// A2dpSink 构造：link == null 表示独立运行，由 Hci 自己开串口并起读线程
public A2dpSink(Hci.Link link) throws java.io.IOException {
    hci = (link == null) ? new Hci(Cfg.get("hci.dev", "/dev/ttyS1"), this)
                         : new Hci(link, this);

// BtSink.main：改成跑完整版
A2dpSink sink = new A2dpSink(null);
sink.startFull();      // Reset + 完整控制器初始化
```

#### 坑 B：`Write_Current_IAC_LAP` 参数是 **4 字节**，不是 3 字节

精简版写的是 `c(0x0C3F, {0x33,0x8B,0x9E})` —— 少了一个 `num=1` 的字节。
控制器会把 `0x33` 当成"IAC 个数 = 51"，参数长度对不上 → **GIAC 根本没设进去**。

**后果**：设备不响应手机的 general inquiry → **手机完全搜不到**，
而 `Read Scan Enable` 照样读回 3、`Write Scan Enable` 照样 status=0，日志一片祥和。

正确：`{0x01, 0x33, 0x8B, 0x9E}`。这也是最早那条 `自检 IAC 查询失败` 的真正含义。

#### 坑 C：推手白名单是**必须的**，不是可选项

`/data/local/tmp/a2dp_push_macs.txt`：

- **文件不存在 / 为空** → 对所有设备都主动推 AVDTP → **安卓全挂**（坑 5：794ms 秒连被拖成"正在连接"）
- **有内容** → 只对名单内推

而且这个名单**同时决定 SDP 记录数**（名单内 7 条 / 名单外 5 条，见坑 2）。

**正确配法**：

```
# 只写 iPhone 的地址，安卓绝对不能加
CC:66:0A:XX:XX:XX
```

> iOS 的 MAC 是随机化的 —— 第一次连接时它会在日志里留下地址
> （`收到连接请求 <MAC> → Accept`），把它抄进白名单即可。
> 配对成功后链路密钥会保存，后续地址稳定。

### 构建工具链（这台 Mac 上没有 Android SDK 也能编）

| 依赖 | 来源 |
|---|---|
| `android.jar`（API 19） | `中移T70L/开发资产备份-.../widget_build-时钟源码/android-4.4.2/android.jar` |
| `dx.jar` | 下载 `build-tools_r25.0.2-linux.zip`（Google 源可下） |
| JDK 8 | Adoptium，用来编 **Java 7 字节码**（dx 只认 v51） |

> ⚠️ 不要用 d8（build-tools 34 内置的 8.2.2）：对 `A2dpSink$3.class` 会抛
> `NullPointerException: String.length() because parameter1 is null`，编译失败。
> 也不要让 JDK 21 编 `--release 8`（v52），dx 不认。

完整构建命令：

```bash
./jdk8/bin/javac -source 7 -target 7 -encoding UTF-8 -cp android.jar -d classes7 src/*.java
./jdk8/bin/java -cp dx.jar com.android.dx.command.Main --dex --output=dex/classes.dex classes7
./jdk8/bin/jar cf btsink_v5.jar -C dex classes.dex
```

### 实际成果（实测日志）

安卓：
```
AudioTrack 44100Hz 2ch buf=30104 解码器=true
媒体统计 包=1000 帧=7090 坏=0 丢=0 RTP缺=0 样本=1815040
```

苹果：
```
AVDTP sig=0x1/0x2/0x3/0x6 全部 Accept
媒体统计 包=400 帧=4000 坏=0 丢=0 样本=1024000
```

**双平台 0 丢包 0 坏帧。**

---

## 九、已知问题 / 待办

1. **苹果兼容性 —— 已解决** ✅
   - 用 Dec-10 完整版 + 白名单（写入 iPhone 的 MAC）后，iPhone 可正常连接出声
   - 若换新 iPhone，需要重新抓它的 MAC 填进白名单

2. **`Audio_hw_primary: unable to find path 'media-speaker'`**
   - 音频 HAL 报找不到该路径，但实测能正常出声（走了回退路径），不处理

3. **名字变更位置（两处，必须保持一致）**
   - **首选**：`/data/local/tmp/btsink.conf` 里的 `bt.name=TLM Cat 001`（Dec-10 版支持）
   - 兜底：`jni_btsink.c` 里的 `NEWN[11]`（等长替换旧名，用于老版 jar）

4. **`0x0C05` / `0x2001` 在 Realtek 上失败**
   - `Set_Event_Filter` 返回 status 0x12（参数不兼容），`LE_Event_Mask` 超时
   - 实测不影响 BR/EDR 与 A2DP，保留不动

---

## 九、一句话总结

> **这颗芯片的蓝牙不是"打不开"，是"没人告诉它该怎么开"。**
> 那个 `ioctl(HCIUARTSETPROTO)` 就是钥匙 —— 找到了，整条路就通了。
