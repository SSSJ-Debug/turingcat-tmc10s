# 03 · ADB 固化与自愈

> 目标：**不管发生什么，ADB 都必须在**。断电重启要在、被原厂改端口要在、被自己作死弄掉也要自己回来。
>
> 实测结果：`stop adbd` 后 **2 秒**自恢复；整机重启后 **75 秒**自动回线。

---

## 1. 为什么"设个属性"不够

原厂 `init` 在开机时会做两件坏事（见 `docs/01` 第 5.1 节）：

| 原厂行为 | 后果 |
|---|---|
| `persist.sys.usb.config = none` | **adbd 压根不启动** |
| `service.adb.tcp.port = 5566` | 端口被改成 5566（那是面板私有服务，不监听 ADB） |

所以：

- 只设 `persist.adb.tcp.port=5555` → **重启后依然连不上**（adbd 根本没起）
- 只设 `service.adb.tcp.port=5555` → **本次运行有效，重启即失效**
- 手动 `start adbd` → **能用，但断电就没了**

**必须三层一起上：开机钩子 + 看门狗 + 兜底 APK。**

---

## 2. 三层防护

```
        ┌──────────────────────────────────────────────┐
第 1 层 │ /system/etc/install-recovery.sh   （开机钩子）│  ← init 以 root 执行
        │  sleep 15 → 写两个属性 → stop/start adbd     │
        └──────────────────────┬───────────────────────┘
                               ↓
        ┌──────────────────────────────────────────────┐
第 2 层 │ adbwatch.sh v2                  （看门狗）    │  ← 10 秒轮询
        │  5555 不在 → ctl.restart adbd → 2 秒自愈     │
        │  属性被改 → 改回来                           │
        │  WiFi 挂了 → 关开一次                        │
        └──────────────────────┬───────────────────────┘
                               ↓
        ┌──────────────────────────────────────────────┐
第 3 层 │ adbfix.apk                      （兜底）      │  ← 人肉，最后手段
        │  没有 ADB 时，用「当贝文件快传」装上去，点一下 │
        └──────────────────────────────────────────────┘
```

---

## 3. 第 1 层：开机钩子

### 3.1 为什么是 `install-recovery.sh`

Android 的 `init` 会在开机时**以 root 身份**执行 `/system/etc/install-recovery.sh`（如果存在）。
这是原厂固件里唯一一个"官方留给你塞脚本"的位置，不用改 `init.rc`。

### 3.2 完整脚本

见仓库 [`deskswitch/install-recovery.sh`](../deskswitch/install-recovery.sh)。核心部分：

```sh
sleep 15
setprop persist.adb.tcp.port 5555
setprop service.adb.tcp.port 5555
setprop ctl.restart adbd
sleep 1
stop adbd
sleep 1
start adbd
svc wifi enable
/data/local/tmp/dstart /system/bin/sh /data/local/tmp/adbwatch.sh
```

几点说明：

| 写法 | 为什么 |
|---|---|
| `sleep 15` | 系统启动 ~20 秒，太早 `setprop ctl.restart adbd` 会被丢 |
| **两个 port 属性都写** | `service.*` 管本次，`persist.*` 管下次 |
| `ctl.restart adbd` **再** `stop/start` | 双保险：某些固件 `ctl.restart` 不生效，停一下再起才可靠 |
| `svc wifi enable` | 断电重启后否则可能没网，ADB 也就没意义 |
| 末尾 `while true; do sleep 60; done` | init 会盯着这个脚本，退出可能被重新拉起来反复执行 |

### 3.3 安装（必须用 root，且要 remount）

```bash
adb push install-recovery.sh /data/local/tmp/ir.sh

adb shell "su -c 'mount -o rw,remount /system'"
adb shell "su -c 'cp /data/local/tmp/ir.sh /system/etc/install-recovery.sh'"
adb shell "su -c 'chown 0:0 /system/etc/install-recovery.sh'"
adb shell "su -c 'chmod 755 /system/etc/install-recovery.sh'"
adb shell "su -c 'mount -o ro,remount /system'"

# 有 SELinux context 的固件还要：
adb shell "su -c 'chcon u:object_r:system_file:s0 /system/etc/install-recovery.sh'"
```

> ⚠️ **注意引号**：`adb shell su -c "cmd"` 会把参数拼成字符串，引号会丢，
> `su` 会把参数当用户名（报 `Unknown id: xxx`）。
> 上面的写法（整条命令作为一个参数传给 adb）是能用的；
> 如果命令里还有单引号，改用 stdin 喂命令的方式：
>
> ```bash
> cat > /tmp/cmds.txt <<'EOF'
> su -c 'cp /data/local/tmp/ir.sh /system/etc/install-recovery.sh'
> EOF
> adb shell < /tmp/cmds.txt
> ```

### 3.4 开机后要等多久

**25 ~ 40 秒**（系统启动 ~20 秒 + 脚本 `sleep 15`）。**别急着连**，急着连会以为失败了。

---

## 4. 第 2 层：看门狗 `adbwatch.sh`

### 4.1 它管什么

| 检查项 | 动作 |
|---|---|
| 5555 不在（读 `/proc/net/tcp` 找 `:15B3`） | `ctl.restart adbd` → 不行再 `stop/start`，最多 3 轮 |
| `service.adb.tcp.port` 被改成别的值 | 改回 5555 |
| `persist.adb.tcp.port`（每 60 秒） | 重写 5555，防被清 |
| WiFi 连不上网关（每 90 秒，ping 两次） | `svc wifi disable → enable` |
| `deskguard.sh` 死了 | 用 `dstart` 拉起来（**必须带 `loop`**） |
| 日志 > 128 KB | 轮转到 `.log.1`，防写满 `/data` |

### 4.2 为什么用 `/proc/net/tcp` 而不用 `netstat`

设备上没有 `netstat`，`busybox netstat` 也不一定编进去。
`/proc/net/tcp` 里 5555（hex）= `0x15B3`，`grep ":15B3 "` 最可靠、零依赖。

### 4.3 一个反直觉的写法

```sh
if ! $BB ps | $BB grep -q "[d]eskguard.sh"; then
```

`grep "[d]eskguard.sh"` 那个方括号**不是笔误** —— 是为了避免 `grep` 匹配到它自己的命令行。
如果不这么写，`ps | grep deskguard.sh` 永远至少返回 1 行（自己），
**守护会以为进程一直在，永远不会拉起**。这是个经典的静默失败。

### 4.4 启动方式

```bash
# 前台调试
su -c 'sh /data/local/tmp/adbwatch.sh once'

# 后台常驻（必须用 dstart，普通 & 会被系统杀掉）
su -c '/data/local/tmp/dstart /system/bin/sh /data/local/tmp/adbwatch.sh'
```

---

## 5. 第 3 层：兜底 APK `adbfix.apk`

如果 ADB 掉了、串口又不在手边，还有一招：

1. 设备桌面上打开**当贝文件快传**（`http://<设备IP>:5566/`）
2. 从电脑上传 `apk/adbfix.apk` 并安装
3. 点开它，点一下按钮 → 它内部执行 `setprop` + 重启 adbd

这条路的代价是"必须能操作屏幕"，所以只能在**设备还能点、只是 ADB 掉了**时用。

---

## 6. 三个会静默失败的坑（务必记住）

### 6.1 `dstart` 不能直接执行 `.sh`

```
❌ /data/local/tmp/dstart /data/local/tmp/deskguard.sh
   → 什么都不发生（不认 shebang，execve 直接失败）

✅ /data/local/tmp/dstart /system/bin/sh /data/local/tmp/deskguard.sh loop
```

`dstart` 是个静态 ARM 小工具（`double-fork` + `setsid` + 重定向 stdin/stdout，
让进程脱离 init 的进程组、被 init 收养，从而不会被 `am force-stop` 杀掉）。
它只 `execve` 你给的第一个参数，**不解析 #!**，所以必须显式给解释器。

### 6.2 `busybox` 没有 `am` / `pm`

```
❌ $BB am start -n com.tlm.nav/.Main
   → "am: applet not found"（stderr 被 >/dev/null 2>&1 吞掉 = 静默失败）

✅ am start -n com.tlm.nav/.Main        （用系统自带的）
```

这个坑害了很久：脚本"跑完了、没报错、就是没效果"。
当初判断"球拉不起来"判断错了好几轮，最后才 `busybox am 2>&1 | head -1` 看到 `applet not found`。

**记住：busybox 有很多 applet，但 `am` / `pm` 不在里面。**

### 6.3 4.4 的 `ps` 会截断进程名

`ps` 输出里进程名被截到 16 字符，`com.tlm.desk` 可能显示不全，`grep` 匹配不到。

```bash
# 判断存活（可靠）
busybox ps | busybox grep -q "[c]om.tlm.desk"

# 查守护进程自己（ps 里可能看不全）
for d in /proc/[0-9]*; do
  c=$(busybox cat $d/cmdline 2>/dev/null | busybox tr -d '\000')
  case "$c" in *deskguard*) echo "${d#/proc/}";; esac
done
```

---

## 7. 实测数据（这是本文档有价值的部分）

### 7.1 `stop adbd` 自愈

```
[12-13 19:04:22] ===== adbwatch v2 启动 =====
[12-13 19:05:31] 5555 不在 -> 重启 adbd
[12-13 19:05:33] 恢复成功(ctl.restart)
```

**从掉线到恢复：2 秒。**

### 7.2 整机重启

```
reboot → 等待 75 秒 → adb connect 成功
  service.adb.tcp.port = 5555        ✅
  deskmode = dang                    ✅
  悬浮球进程在                        ✅
  导航条进程在                        ✅
  adbwatch.pid 已写                  ✅
```

### 7.3 开机脚本自检

```bash
su -c 'sh -n /system/etc/install-recovery.sh'   # 语法 OK
su -c 'busybox grep dstart /system/etc/install-recovery.sh'
# /data/local/tmp/dstart /system/bin/sh /data/local/tmp/adbwatch.sh
# /data/local/tmp/dstart /system/bin/sh /data/local/tmp/deskguard.sh loop
```

---

## 8. 掉线后的恢复顺序（背下来）

| 顺序 | 手段 | 前提 |
|---|---|---|
| 1 | `adb connect <IP>:5555`，等 25~40 秒 | WiFi 通 |
| 2 | 看 `/data/local/tmp/adbwatch.log` | 判断是自愈失败还是根本没跑 |
| 3 | 当贝文件快传装 `adbfix.apk`，点一下 | 屏幕能操作 |
| 4 | **串口 J60**：敲回车进 shell，手动 `setprop service.adb.tcp.port 5555; stop adbd; start adbd` | 有线在手边 |
| 5 | 恢复后立刻核对 `install-recovery.sh` 还是不是自己那版（别被原厂覆盖） | — |

> 恢复后**先别急着改东西**，先确认 `install-recovery.sh` 内容对不对。
> 曾经出现"折腾半天发现开机脚本被原厂刷回默认"的情况。

---

## 9. 别忘了固定 IP

ADB 地址一变，所有脚本全废。建议在路由器上给设备 MAC 做**静态 DHCP 绑定**：

```
路由器 → DHCP → 静态租约 → 设备 WiFi MAC → 固定 IP
```

设备 WiFi MAC 在设备上查：

```bash
su -c 'cat /sys/class/net/wlan0/address'
```

仓库里的 `deskswitch/findbox.sh` 可以在 IP 变了之后自动扫网段找回来：

```bash
./findbox.sh            # 扫 192.168.1.1-254 的 5555
./findbox.sh 10.0.0     # 换网段
```
