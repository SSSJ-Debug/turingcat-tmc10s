# 图灵猫 TCMC10S 改造全记录

> 一台 2018 年出厂、早已停服、全网零资料的**二手智能家居中控屏**，
> 被完整拆解、提权、改造成「电视盒子 + 蓝牙音箱 + 迷你路由器 + 可跑 Home Assistant 的 Linux 小主机」。
>
> 本文档记录**全部过程、全部参数、全部坑**，包括最容易卡死人的那一步：
> **怎么在没有 USB、没有 ADB、没有资料的情况下，从一颗 4 针串口焊盘拿到 root。**

<p align="left">
  <img alt="Android" src="https://img.shields.io/badge/Android-4.4.2%20(KOT49H)-3DDC84?style=flat-square">
  <img alt="SoC" src="https://img.shields.io/badge/SoC-Nexell%20S5P4418-blue?style=flat-square">
  <img alt="Kernel" src="https://img.shields.io/badge/Kernel-3.4.39--TRC-orange?style=flat-square">
  <img alt="Root" src="https://img.shields.io/badge/Root-出厂%20setuid%20su-red?style=flat-square">
</p>

---

## 目录

| 章节 | 内容 |
|---|---|
| [一、这台机器是什么](#一这台机器是什么) | 硬件配置全表（芯片级） |
| [二、最后做成了什么](#二最后做成了什么) | 六项改造成果 |
| [三、核心突破口](#三核心突破口) | 一句话讲清 root 从哪来 |
| [四、文档索引](#四文档索引) | 11 篇详细文档 |
| [五、目录结构](#五目录结构) | 代码在哪 |
| [六、快速开始](#六快速开始) | 想复现先看这里 |
| [七、免责与边界](#七免责与边界) | 必读 |

---

## 一、这台机器是什么

![硬件配置表](docs/assets/hardware-spec.png)


**图灵猫 TCMC10S** —— 2016 年设计、2018 年出厂的智能家居中控屏（壁挂式），
原厂云端服务早已停止，App 无法登录，等于一块砖。

全部参数为**设备上实测**（`/proc`、`/sys`、`dmesg`、`getprop`），非网络抄录：

| 类别 | 项目 | 实测值 |
|---|---|---|
| **核心** | SoC | **Nexell S5P4418**（板型 `x4418`） |
| | CPU | 4× ARM Cortex-A9，ARMv7-A (v7l)，**1.4 GHz**（DVFS 400 MHz ~ 1.4 GHz） |
| | 指令集 | `swp half thumb fastmult vfp edsp neon vfpv3 tls`（含 NEON） |
| | GPU | **VR-400 MP**（Mali-400 MP 核心，Nexell 命名），OpenGL ES 2.0，EGL 1.4 |
| | 视频引擎 | **nx_vpu** 硬件编解码模块（H.264 / MPEG-4 等） |
| | 内存 | **1 GiB DDR3**（内核可见 828 MB，无 swap、无 zram） |
| | 存储 | **三星 eMMC 8 GB**（`8WPD3R`，CID manfid `0x15`），`/dev/mmcblk0` |
| **显示** | 屏幕 | **1280 × 800**（16:10），密度 200 dpi |
| | 触摸 | **Goodix 电容触摸**（`goodix-ts` → `event4`） |
| **交互** | 遥控 | **红外接收** `nxp_ir_recv`（`event1`）+ MCE IR 键盘映射（`event2`） |
| | 按键 | `Nexell Keypad`（`event0`） |
| **连接** | WiFi + 蓝牙 | **RTL8723BU**（USB 接口，**仅 2.4 GHz** 802.11n + BT 4.0） |
| | 有线网 | Synopsys `stmmac`/`dwmac` + PHY `001cc915` |
| | 串口 | **J60** 4 针 UART，`V G R T` 丝印，115200 8N1 / 3.3V |
| | USB | Host ×2（总线 1 / 2），**对外 USB-A 口已物理损坏** |
| | TF 卡 | 有卡槽，但**拆机时已物理拆坏**（银脚断裂） |
| **多媒体** | 音频 | **Realtek ALC5623**（I2S，内置喇叭 + 耳机插入检测） |
| | 摄像头 | **Samsung S5K4ECGX 500 万像素** |
| | HDMI | `nxp_hdmiphy` + HDMI CEC |
| | NFC | **NXP PN544** |
| **系统** | 系统版本 | **Android 4.4.2**（`KOT49H`，`user/release-keys`） |
| | 内核 | **3.4.39-TRC**（Nexell 基线，`gcc 4.7`，SMP PREEMPT） |
| | 固件 | `TCMC10S.V09.4`，构建于 **2018-07-09** |
| | 主机名 | `drone2`（`ro.product.device`） |
| | 权限 | **`/system/xbin/su` 出厂 setuid root，无密码、无弹框**；`ro.debuggable=1` |
| **电源** | 输入 | 12V DC（外置电源适配器） |

### eMMC 分区表（`/proc/partitions`）

| 分区 | 大小 | 挂载点 | 说明 |
|---|---|---|---|
| `mmcblk0p1` | 64 MB | — | boot / 内核 |
| `mmcblk0p2` | 754 MB | `/system` | 系统（只读，需 remount 才能改） |
| `mmcblk0p3` | 754 MB | `/cache` | 缓存 |
| `mmcblk0p5` | 8 MB | — | 小分区 |
| `mmcblk0p6` | 22 MB | — | 小分区 |
| `mmcblk0p7` | 5.7 GB | `/data` | 用户数据 |
| `mmcblk0boot0/1` | 4 MB ×2 | — | eMMC Boot 区 |

---

## 二、最后做成了什么

| # | 改造 | 结果 |
|---|---|---|
| 1 | **拿到 root** | 串口 → 出厂 setuid `su` → `uid=0(root)`，无需刷机、无需解锁 |
| 2 | **ADB 永久固化** | 开机自动开 5555 + 看门狗自愈 + 兜底 APK，实测 `stop adbd` 后 2 秒自恢复、整机重启 75 秒自动回线 |
| 3 | **桌面接管** | 禁用原厂 Kiosk 桌面（它会持续 force-stop 一切第三方），当贝桌面接管 HOME；自研「桌」字悬浮球一键双向切换 + 守护脚本 |
| 4 | **变身蓝牙音箱** | 找出 `rtk_btusb` 私有驱动的 `HCIUARTSETPROTO` 门闩，纯 Java 实现 A2DP Sink，安卓 + iPhone 双平台 0 丢包 0 坏帧 |
| 5 | **变身路由器** | 20 KB App 一键把网线变 WAN、WiFi 变热点，带 NAT / dnsmasq / 15 秒失败自动回滚 |
| 6 | **跑起 Home Assistant** | 官方 armv7 镜像解包 + chroot，Python 3.12 在内核 3.4.39 上跑通 HA 2024.3.3（后因内存只有 828 MB 主动移除） |

附带还做了：看电视直播 App（74 个频道）、央视 1-12 花屏与无声的完整根因定位、网线优先路由脚本、IP 变化自动找设备工具。

---

## 三、核心突破口

> **这台设备最大的秘密是：它出厂就是 root 的，只是没人给它开一扇门。**
> 门就在主板那颗 4 针焊盘 `J60` 上 —— 一根 GND、两根交叉的 TX/RX，115200 波特率。
> 串口一响，`Second Boot by Nexell Co.` 直接告诉你芯片真身；敲个回车，`shell@drone2:/ $` 就是 root shell。

整个通关路线的关键是**先怀疑自己的判断**：
最初因为内核 `3.4.39` + `TRC` 误判成全志 A20，按 A20 的思路（BROM / FEL / SD 卡启动）折腾了整整一轮全部失败。
真相只有串口第一行能告诉你。

详见 → [`docs/02-从零到root-完整通关.md`](docs/02-从零到root-完整通关.md)

---

## 四、文档索引

| # | 文档 | 讲什么 |
|---|---|---|
| 01 | [硬件与系统真相](docs/01-硬件与系统真相.md) | 芯片级参数、分区、外设、权限模型、原厂固件行为 |
| 02 | [从零到 root 完整通关](docs/02-从零到root-完整通关.md) | **最详细**：串口接线、读串口、进 shell、ADB 打开、WiFi 排障、全部失败路径复盘 |
| 03 | [ADB 固化与自愈](docs/03-ADB固化与自愈.md) | 开机钩子、看门狗、三处坑、重启验证数据 |
| 04 | [桌面接管与一键切换](docs/04-桌面接管与一键切换.md) | 原厂 Kiosk 行为、当贝接管、悬浮球设计与两态切换、守护脚本 |
| 05 | [蓝牙音箱改造](docs/05-蓝牙音箱改造.md) | RTL8723BU 私有驱动的传输层改造、HCI 门闩、A2DP Sink 纯 Java 实现、iOS 兼容 |
| 06 | [一键路由模式](docs/06-一键路由模式.md) | WiFi AP + NAT + dnsmasq + 自动回滚 |
| 07 | [电视直播与央视难题](docs/07-电视直播与央视难题.md) | 74 台频道表、HLS 代理、1080i 花屏根因、MP2 无声根因 |
| 08 | [Home Assistant 移植](docs/08-HomeAssistant移植.md) | 官方镜像 chroot 方案、chroot 三坑、828 MB 内存红线 |
| 09 | [踩坑总表](docs/09-踩坑总表.md) | 30 条血泪，按"会静默失败"程度排序 |
| 10 | [完整时间线](docs/10-完整时间线.md) | 从一个念头到六项成果的逐日记录 |

---

## 五、目录结构

```
TCMC10S/
├── docs/                     # 11 篇详细文档
├── scripts/                  # 通用小工具
│   ├── connect.sh            # 一键连接（WiFi ADB + root）
│   ├── serial_cmd.py         # 串口发命令并回收输出（Python3，无需 pyserial）
│   ├── install-recovery.orig.sh  # 开机钩子原始版
│   └── ha_run.sh             # Home Assistant chroot 启动脚本
├── apk/
│   └── adbfix.apk            # ADB 兜底自救 APK（无 ADB 时用文件快传装上点一下）
├── deskswitch/               # 「桌」字悬浮球切换器（Java + shell 守护）
│   ├── src/com/tlm/desk/DeskService.java
│   ├── deskswitch.sh         # 两态互切
│   ├── deskguard.sh          # 1 秒轮询守护
│   ├── adbwatch.sh           # ADB 看门狗
│   ├── deploy.sh             # 一键部署
│   └── findbox.sh            # IP 变了自动扫网段
├── btspeaker/                # 蓝牙音箱（A2DP Sink）
│   ├── 源码/                 # C 层：传输层 + HCI 打洞 + 原生小工具
│   ├── 源码-Dec10补丁/       # Java 层：A2DP / SDP / L2CAP / SBC / 推送
│   ├── 脚本/                 # 启停脚本
│   └── 产物/                 # btsink_v5.jar 等成品
├── routermode/               # 一键路由模式 App
│   ├── app/src/com/tlm/router/
│   ├── app/assets/routermode.sh
│   └── probe*.sh             # 现场能力探测留档
├── cctvrelay/relay.py        # 央视转码中转（ffmpeg → HLS）
└── netpref/netpref.sh        # 网线优先 / WiFi 兜底 自动切换
```

---

## 六、快速开始

### 你手上也有一台同型号机器

1. **先读** [`docs/02-从零到root-完整通关.md`](docs/02-从零到root-完整通关.md)，按里面的**串口三根线**接上。
2. 串口里敲回车，看到 `shell@drone2:/ $` 就成功了 —— 这一步过了，后面全是软件活。
3. 依次刷入：
   - `scripts/install-recovery.orig.sh` → `/system/etc/install-recovery.sh`（开机自开 ADB）
   - `deskswitch/` 下的脚本 + APK（桌面切换与守护）
4. 需要蓝牙音箱 → `btspeaker/`；需要路由器 → `routermode/`。

### 你只是想看"怎么在没有 ADB 的情况下拿到 ADB"

直接跳到 [`docs/02`](docs/02-从零到root-完整通关.md) 的 **第 3 章：四针定生死** 和 **第 6 章：从串口到 ADB**。
那两章是整件事的技术核心，其它都是附带产物。

### 通用工具

```bash
# 连接（改成你自己的 IP）
TC_IP=192.168.1.100 ./scripts/connect.sh        # 连接 + 确认 root
./scripts/connect.sh shell                      # 进 root shell
./scripts/connect.sh info                       # 只看设备信息

# 串口发命令（在 Linux 机器上，CH340 是 /dev/ttyUSB0）
sudo python3 scripts/serial_cmd.py /dev/ttyUSB0 "su -c id" 3
```

---

## 七、免责与边界

- 本项目为**个人设备改造与学习记录**。所有操作均在自己合法持有的设备上进行。
- **不含任何厂商固件、原厂 APK、闭源二进制**。仓库内代码全部为本项目自行编写，
  或是对**公开协议**（HCI / A2DP / SDP / MPEG-TS / HLS / Android 公开 API）的实现。
- 文中保留的厂商**包名、Activity 名、驱动模块名**属于互操作性所需的标识信息，不含厂商代码。
- 原机主残留的账号、手机号、Token 等信息**已在开源前全部删除**，文档中不再出现。
- 所有 IP、MAC、WiFi SSID / 密码、SSH 密钥路径、路由器管理密码均已替换为占位符
  （`192.168.1.x` / `AA:BB:CC:DD:EE:xx` / `YOUR_WIFI_SSID` / `YOUR_WIFI_PASSWORD`）。
- **风险自负**：改 `install-recovery.sh`、`pm disable`、改分区都可能让设备起不来。
  只要 `J60` 焊盘还在，就永远有救 —— **拆机时千万别碰坏那 4 个焊盘**。
- 请勿将本项目用于任何商业侵权、绕过付费服务或侵犯他人设备的行为。

## License

代码部分采用 [MIT](LICENSE)。文档部分 CC BY 4.0。
