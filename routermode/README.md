# 图灵猫 · 一键路由模式（TLM Router）

一句话：**插上网线 → 点一下 App → 图灵猫变无线路由器；再点一下 → 立刻回到原来的智能音箱状态。**

- App 名：**路由器模式**（包名 `com.tlm.router`，桌面「全部应用」里能找到）
- Wi-Fi 名称：`TLM-ROUTER`　密码：`tlm12345678`
- 设备：TLM / S5P4418 / Android 4.4.2 / 192.168.1.100（Wi-Fi）、192.168.1.101（网线）

## 一、界面怎么用

电视上打开「路由器模式」，遥控器按 **确定键** 即可切换。

| 状态 | 大标题 | 按钮 | 说明 |
|---|---|---|---|
| 普通模式 | 当前：普通模式（智能音箱） | 开启路由器模式 | WiFi 上网正常，热点/转发全关 |
| 路由模式 | 路由模式：已开启 | 关闭路由，恢复原状态 | 网线做 WAN，Wi-Fi 变热点发地址 |
| 网线没插 | 当前：普通模式 | 开启路由器模式（网线未插） | 点了会提示"先把网线插上"，不会乱动 |

## 二、开的时候做了什么（4 步，全自动）

1. 检查 `eth0` 有没有 IP（没有就跑 `dhcpcd eth0`，最多等 12 秒）
2. `ip_forward=1`；加 `iptables -t nat POSTROUTING -o eth0 MASQUERADE`；`natctrl_FORWARD`/`fw_FORWARD` 头部放行
3. 关掉 WiFi STA（这一步是关键，不关热点起不来），调框架 `WifiManager.setWifiApEnabled` 开热点
4. 轮询最多 15 秒确认 `192.168.43.1` 出现；不出现就**自动回滚**（关热点 + 撤规则 + 恢复 WiFi）

## 三、关的时候做了什么（保证回到原样）

1. `setWifiApEnabled(false)` → 等 hostapd 退出
2. 逐条删掉所有 MASQUERADE / FORWARD 规则，`ip_forward=0`
3. 确认 WiFi 重新打开 → 自动连回 `YOUR_WIFI_SSID`，IP 回到 `192.168.1.100`

实测：关掉后 10 秒左右 WiFi 自动回来，`APSTATE=off / NAT=off / HOSTAPD=0 / FWD=0` 全部归零。

## 四、文件

```
~/Desktop/图灵猫/routermode/
├── app/                     源码
│   ├── src/com/tlm/router/{MainActivity,RouterCore,RouterOps,CmdReceiver}.java
│   ├── assets/routermode.sh 设备端脚本（App 首次运行自动释放到私有目录）
│   ├── AndroidManifest.xml
│   ├── build_router.sh      一键编译（JDK21 + build-tools 34 + android-19.jar）
│   └── router.apk           成品（20KB）
├── probe*.sh                现场探测脚本（留档）
├── watchdog.sh              测试用看门狗（90 秒自动关）
└── README.md                本文件
```

设备端：
- 运行脚本：`/data/data/com.tlm.router/files/routermode.sh`（App 私有，root 可读）
- 调试副本：`/data/local/tmp/router/routermode.sh`
- 日志：`/data/local/tmp/router/router.log`

## 五、不用 App 也能开关（adb 兜底）

```bash
# 开
adb -s <IP>:5555 shell su 0 am broadcast -a com.tlm.router.ON
# 关
adb -s <IP>:5555 shell su 0 am broadcast -a com.tlm.router.OFF
# 查
adb -s <IP>:5555 shell su 0 am broadcast -a com.tlm.router.STATUS
```

## 六、坑（都是实测踩出来的）

1. **必须先把 WiFi STA 关掉**再开热点。STA 连着时 `setWifiApEnabled` 会返回 true 但状态一直是 11（DISABLED），什么都不发生。
2. **热点开起来后 WiFi IP（.177）消失，ADB 只能走网线 `.204`**。而 adb server 有时会卡成 `offline`，`pkill -9 adb` 后重启 server 即可（跳板机上）。
3. 设备端 `sh` 缺 `head/sed/tr`，一律用 `/system/bin/busybox` 的 applet。
4. 设备 `ifconfig` 输出是私有格式（`eth0: ip x.x.x.x mask ...`），取 IP 要用 `ip -4 addr show`。
5. `pkill -f "xxx off"` 会把自己也杀掉（命令行里含同样的串）——别这么写。
6. 关闭时如果不恢复 WiFi，用户会以为"网断了"。所以 turnOff 里强制 `setWifiEnabled(true)` 兜底。
7. 开机不会自动进路由模式（安全默认），断电重启一定回到普通模式。

## 七、还没验证的一步

**真机客户端联网**：手机连 `TLM-ROUTER` 后能不能上网，需要插着网线、拿手机实测一次。
本机侧已确认：`192.168.43.1` 起来了、dnsmasq 在发 `192.168.43.2-254`、对 `192.168.43.1` 查 `www.baidu.com` 能解析、MASQUERADE 计数器在涨。
