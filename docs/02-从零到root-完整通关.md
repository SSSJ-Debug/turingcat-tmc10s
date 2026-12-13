# 02 · 从零到 root 完整通关

> 这是整件事的**技术核心**：一台没有 USB 可用、没有 ADB 可用、全网零资料的机器，
> 怎么从主板上一颗 4 针焊盘，一路走到 `adb shell su -c id → uid=0(root)`。
>
> 本文按**真实顺序**写，包括所有走错的路。想复现的人，看完第 3 章就够动手了。

---

## 0. 起点：一台"砖"

拿到手时的状态：

- 能开机，屏幕亮，原厂中控 App 在跑（Kiosk 桌面，只能看它给看的界面）
- **对外 USB-A 口物理损坏**（插什么都没反应）
- **TF 卡槽拆机时银脚断裂**（物理失效）
- **无线 ADB 关闭**，5555 不开
- 原厂云端服务已停服，App 无法登录，等于砖
- 网上搜「图灵猫 TCMC10S」——**零资料**，连官网都只剩域名

唯一线索：设备上开着 2017 / 2016 / 5566 / 7500 四个私有端口。

---

## 1. 先把"明显的路"全部走死

做这类挖掘最浪费时间的就是"以为有捷径"。下面四条捷径我们用实测**全部判死**，
你可以直接跳过，省下至少两天。

### 1.1 ❌ USB A-A 线对插（Mac ↔ 面板 / Linux 主机 ↔ 面板）

**思路**：用 USB A-A 线把面板的 USB-A 口接到电脑的 USB-A 口，期望出现 `adb devices`。

**为什么物理上不可能**：
面板那个 USB-A 是**纯 Host 口**（只供电 + 挂外设），A-A 线两端都没有 ID 线，
**没有任何一端会切到从机（Device）模式**。两个 Host 对接，电气上也不会枚举。

实测：`lsusb` 在 Mac 与 Linux 主机上**全程为空**。
换 USB 2.0 口、USB 3.0 口、换线、换机器 —— 全部零枚举。

> **结论：这条路硬件上就不通，别再试第二次。**

### 1.2 ❌ 想靠 TF / SD 卡启动（换了 128G / 32G / 16G 三张卡）

**思路**：全志那套玩法——把 boot0 写到 SD 卡，BROM 优先读卡。

**为什么不成立**：

1. S5P4418 **没有"BROM 优先读 SD"这个机制**（那是全志的）
2. 实测：写好的卡插进去冷启动，卡上的 `tc.log` **0 字节** —— SoC 从未读过那张卡
3. 但 U-Boot 日志里确实有：

```
Card did not respond to voltage select!
mmc init failed
```

说明**这个平台支持 SD 启动，只是卡槽初始化失败**。
4. 而且拆机时这张卡槽的**银脚被拆断了一个，永久失效**。

> **结论：SD 启动这条路已彻底关闭，不必再试。**

### 1.3 ❌ 想用坏 checksum 的 boot0 强制进 FEL / 刷机模式

**思路**：A20 的经典玩法——故意写坏 boot0 的 checksum，BROM 会 fallback 到 FEL（USB 刷机模式）。

**为什么不成立**：S5P4418 **没有 FEL 这个东西**。

实测：双路监控（USB VID `1f3a` + 网络），冷启动全程 **FEL=False**，设备照常进 Android。

> **结论：这条路对 S5P4418 完全无意义。**

### 1.4 ❌ 抓"开机瞬间的 ADB 窗口"

**思路**：也许系统启动头几秒 adbd 是开着的，抢在那几秒连上。

**做法**：50 ms 采样一次 `nc -z <IP> 5555`，覆盖完整启动周期。

**结果：5555 出现 0 次。** 原厂 `init` 第一件事就是 `persist.sys.usb.config = none`，
adbd 从头到尾没启动过。

### 1.5 ❌ 全量扫 2017 私有协议

**做法**：扫 `type` 0~400 + 1024~1065，观察响应。

**结果**：只有 9 条只读命令有响应（`1/3/9/15/17/31/33/37/161`），
其中 `161` 是**写命令**（布防）。没有文件上传、没有命令执行、没有固件升级入口。

> 🚨 而且这次扫描踩出了本项目最大的自伤事故：
> 盲发 `{"type":161}` 把设备打进**布防状态**，屏幕每 30~40 秒弹警报要求输密码撤防。
> 证据：`key_defend_time` 的值与发包时间**精确到秒**吻合。

---

## 2. 转折点：发现它出厂就是 root

在走投无路时，从 2017 协议拿到一个信息：设备有个 `Superuser` App。

顺着查：

```
ls -l /system/xbin/su
-rwsr-sr-x  root  root  373524        ← setuid root
getprop ro.debuggable
1
```

**这台设备出厂就是 root 的，只是没人给它开一扇门。**

现在的问题变成：**怎么在没有 USB、没有 ADB 的前提下，执行一条命令？**

答案只剩一个：**串口**。

---

## 3. 四针定生死（核心章节）

### 3.1 找焊盘

拆开外壳（背面一圈螺丝，边框卡扣），主板上有丝印 `TCMC10_MAIN_E 2016-12-21`。
在主板边缘找到 **`J60`** —— 4 个通孔焊盘，丝印从左到右是 **`V G R T`**，
**最右侧那个是方形焊盘（pin1 标志在对面侧，注意分辨方向）**。

```
   J60
  ┌───────────┐
  │ V  G  R  T │
  └─┬──┬──┬──┬─┘
    │  │  │  │
   VCC GND RX TX     ← 板子自己的视角
```

### 3.2 接线（**交叉**，这是最容易错的地方）

| 焊盘 | 含义 | 接到 CH340 |
|---|---|---|
| **V** | VCC 3.3V | **⚠️ 绝对不要接！** 板子自己有电，接了对顶，轻则起不来重则烧 |
| **G** | GND | **GND**（必须接） |
| **R** | 板子的 **RX**（输入） | CH340 的 **TXD**（输出）→ 交叉 |
| **T** | 板子的 **TX**（输出） | CH340 的 **RXD**（输入）→ 交叉 |

**三大铁律**：

1. **`V` 永远不接。** 只接 G / R / T 三根。
2. **`R` 接 `TXD`，`T` 接 `RXD`**（交叉）。接反了串口没输出，但不会烧。
3. **必须接 12V DC 电源。** CH340 **不供电**，只接串口板子不开机 —— 曾经因为这个白折腾一轮，
   以为串口不通，其实是板子没上电。

### 3.3 电平与波特率

```
115200 bps，8 数据位，无校验，1 停止位（8N1）
TTL 3.3V 电平
```

### 3.4 杜邦线的致命细节

`J60` 是**通孔**，用公头杜邦线插进去，**针尖会从板子背面戳出来**，
而屏幕背面就是**金属屏蔽层（GND）**。

针尖一顶到金属 → **`V`（3.3V）直接对地短路** → 板子起不来、屏幕不亮、串口 0 字节。

**正确做法（任选其一）**：

- 把公头针尖**剪短到 4~5 mm**
- 或**焊线 + 热缩管**（最稳）
- 或在屏幕背面贴一层**绝缘胶带**

### 3.5 CH340 插哪里

| 主机 | 情况 |
|---|---|
| **Linux（我们用的是 H3C 小主机）** | ✅ 内核自带 `ch341` 驱动，插上自动出现 `/dev/ttyUSB0`，零配置 |
| **macOS** | ❌ 默认没有 CH340 驱动（要装 `CH34xVCPDriver`），**别插 Mac**，会卡在这一步 |

---

## 4. 读串口

### 4.1 最原始的方式（Linux）

```bash
DEV=$(ls /dev/ttyUSB* | head -1)
sudo stty -F $DEV 115200 cs8 -cstopb -parenb raw -echo clocal -crtscts
sudo cat $DEV
```

### 4.2 发命令并回收输出（脚本方式，推荐）

仓库里的 `scripts/serial_cmd.py` 就是干这个的：不依赖 pyserial，
纯 `os.open` + `select`，把命令逐行写入串口，再把回来的一坨字节打出来。

```bash
sudo python3 scripts/serial_cmd.py /dev/ttyUSB0 "su -c id" 3
#                                              ↑设备      ↑命令  ↑等几秒
```

**为什么需要"逐行写 + 每行间隔 120 ms"**：
串口没有硬件流控，一次灌太多会被板子的 reader 丢弃，表现为"命令只执行了一半"。

**为什么命令要写成文件喂进去**：

```bash
cat > /tmp/cmds.txt <<'EOF'
su -c 'ls -l /data/local/tmp'
su -c 'getprop persist.sys.usb.config'
EOF
sudo python3 scripts/serial_cmd.py /dev/ttyUSB0 @/tmp/cmds.txt 3
```

因为**引号会被层层 shell 吃掉**。把整段脚本原样喂给串口，是最可靠的方式。

### 4.3 进 shell

串口开好之后，**只要敲一个回车**，就会看到：

```
shell@drone2:/ $
```

到这里，**root 已经在手上了**（这个 shell 本身是 shell 用户，但 `su` 可用）。

```bash
su -c id
# uid=0(root) gid=0(root) context=u:r:shell:s0
```

> **注意 `context=u:r:shell:s0`**：这是 SELinux 的 shell 域，不是 `su` 域。
> 有些操作（比如直接写 `/system`）在这个域下也够用，因为内核没开强制 SELinux。

---

## 5. 串口第一行告诉你的真相

开机时串口吐的第一屏是这样的（**这是本项目最重要的一屏输出**）：

```
Second Boot by Nexell Co.
...
BOARD= [x4418]
DRAM:  1 GiB
...
Nexell ... S5P4418
```

- `Second Boot by Nexell Co.` → 芯片厂商是 **Nexell**
- `BOARD= [x4418]` → 板型 **x4418**
- `DRAM: 1 GiB` → 内存 1 GB

**在看到这一屏之前，我们一直以为它是全志 A20**（因为内核是 `3.4.39-TRC`）。
这一屏直接推翻了前面所有的假设，也解释了为什么 BROM / FEL / SD 卡全部失败。

**教训：不要靠内核版本猜芯片。串口第一行才是唯一真相。**

---

## 6. 从串口到 ADB（这一步是所有人最想知道的）

有了串口 root，接下来的目标：**让 5555 端口开机就在，以后不用再接线**。

### 6.1 先确认三件事

```bash
# 在串口里敲：
su -c id                                          # → uid=0(root)
su -c getprop persist.sys.usb.config              # → none    ← 这就是 adbd 不启动的原因
su -c getprop service.adb.tcp.port                # → 5566    ← 端口被原厂改掉了
```

### 6.2 当场把 ADB 打开（临时，立即生效）

```bash
su -c 'setprop persist.sys.usb.config adb'
su -c 'setprop service.adb.tcp.port 5555'
su -c 'setprop persist.adb.tcp.port 5555'
su -c 'stop adbd'
su -c 'start adbd'
```

**四条设置的分别作用**：

| 属性 | 作用 | 不设会怎样 |
|---|---|---|
| `persist.sys.usb.config = adb` | 允许 adbd 以 adb 模式启动 | **adbd 压根不启动**（原厂设成 `none`） |
| `service.adb.tcp.port = 5555` | 当前运行期的 TCP 端口 | 用默认 5566（原厂值，且不监听 ADB） |
| `persist.adb.tcp.port = 5555` | **持久化**，重启后仍是 5555 | 重启后回到 5566 |
| `stop adbd` / `start adbd` | 让新端口生效 | 改了属性但不重启服务 = 没改 |

> 两个 `adb.tcp.port` 要都写：`service.*` 是本次运行，`persist.*` 是下次开机。
> 少写一个就会出现"这次通了，重启又没了"。

### 6.3 从电脑连上

先把设备接上网络（见下一章 WiFi），然后在**同一网段**的电脑上：

```bash
adb connect 192.168.1.100:5555
adb devices -l
# 192.168.1.100:5555   device

adb -s 192.168.1.100:5555 shell su -c id
# uid=0(root)      ← 目标达成
```

> ⚠️ **`adbd` 同一时间只认一个连接**。
> 从串口切到网络、或从主机 A 切到主机 B 之前，先 `adb disconnect`，
> 否则新地址会显示 `offline`，你会以为设备挂了。

### 6.4 串口这条通道别拆

**建议保留接线能力**（可以不常插，但要能随时接回去）。
后面改动 `install-recovery.sh`、`pm disable` 桌面、调网络，随时可能把 ADB 弄没，
那时候串口是唯一救命通道。

---

## 7. WiFi：为什么一开始连不上（重要排障）

设备网口不通（`eth0 carrier=0`，网口灯不亮，怀疑 RJ45 座排线没接好），只能走 WiFi。
但 WiFi 死活连不上，表现为：

```
wpa_supplicant: send eapol packet ×4
wpa_supplicant: OnDeAuth reason=15
```

看起来像密码错，**实际是加密方式不兼容**。

### 7.1 根因：老 Android 不支持 WPA3 的 PMF

路由器上实测三个 2.4G 网络的配置（`uci show wireless`）：

| SSID | 加密 | 密码 | 结论 |
|---|---|---|---|
| `XSBZY` | `sae-mixed`（WPA3/WPA2 混合） | 末尾**多一个逗号** | ❌ 4.4 的 wpa_supplicant（2014 年的）不支持 PMF，握手超时 |
| `XSBZY2` | `psk2`（纯 WPA2-PSK/AES） | 正常 | ✅ **用这个** |
| `BleachWrt` | `psk2` | — | `disabled=1`（关着） |

**结论：Android 4.4 只能连 `psk2`（WPA2-PSK / AES）。
遇到 `sae-mixed` / `wpa3` / `sae` 一律连不上，且报错会骗你说是密码错。**

### 7.2 直接写配置文件（最稳）

不用连点屏幕，直接改 `wpa_supplicant.conf`：

```bash
su -c 'cp /data/misc/wifi/wpa_supplicant.conf /data/local/tmp/wpa.conf.bak'

cat > /tmp/wpa_add.txt <<'EOF'
network={
        ssid="YOUR_WIFI_SSID"
        psk="YOUR_WIFI_PASSWORD"
        key_mgmt=WPA-PSK
        priority=9
}
EOF
# 把这段追加到 conf 里（注意：原 conf 里不能有重复 ssid 的 network 块）
```

改完 `svc wifi disable; svc wifi enable`，等 15 秒，`ifconfig wlan0` 就有 IP 了。

### 7.3 `svc wifi disable/enable` 的副作用

```
svc wifi disable  →  RTL8723BU 驱动被卸载，wlan0 消失（No such device）
svc wifi enable   →  重新加载驱动，要等 10 秒才出 wlan0
```

所以脚本里别连续快速开关，中间要留时间；也不要以为"wlan0 不见了"就是模块坏了。

---

## 8. 完整命令清单（可直接抄）

从串口 shell 一路打到有 root 的 ADB，按顺序：

```bash
# ---- 串口内 ----
su -c id
su -c 'setprop persist.sys.usb.config adb'
su -c 'setprop service.adb.tcp.port 5555'
su -c 'setprop persist.adb.tcp.port 5555'
su -c 'stop adbd'
su -c 'start adbd'
su -c 'svc wifi enable'
su -c 'getprop service.adb.tcp.port'    # 应回 5555
su -c 'ifconfig wlan0'                  # 记下 IP

# ---- 电脑侧 ----
adb connect <上一步的IP>:5555
adb devices -l
adb -s <IP>:5555 shell su -c id         # uid=0(root)  ← 成了
```

**然后立刻做开机固化**（否则重启就没了）→ 见 [`03-ADB固化与自愈.md`](03-ADB固化与自愈.md)

---

## 9. 一张表总结所有失败路径

| 路径 | 假设 | 实测结果 | 为什么不行 |
|---|---|---|---|
| USB A-A 对插 | 面板 USB 可当从机 | `lsusb` 全程为空 | 纯 Host 口，无 ID 线，物理不通 |
| SD/TF 卡启动 | BROM 优先读卡 | 卡上 `tc.log` 0 字节 | S5P4418 无此机制；且卡槽已拆坏 |
| 坏 checksum 进 FEL | 有 FEL 刷机模式 | 双路监控 FEL=False | 芯片没这功能 |
| 抢开机 ADB 窗口 | adbd 启动瞬间开着 | 5555 出现 0 次 | 原厂 `init` 直接置 `usb.config=none` |
| 扫 2017 协议 | 有写/执行入口 | 9 条只读命令 | 纯只读控制协议 |
| **串口 J60** | 板子有调试口 | **`shell@drone2:/ $`** | ✅ **唯一活路** |

---

## 10. 最后一句话

> **这台设备的秘密是：出厂就是 root，只是门没开。**
> 门就是主板那颗 4 针焊盘上的 UART —— **一根 GND、两根交叉的 TX/RX，115200**。
> 一通，全线皆通。

**所以拆机时千万、千万不要把那 4 个焊盘碰坏。** 只要 `J60` 还在，这台机器永远救得回来。
