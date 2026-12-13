#!/system/bin/sh
# TuringCat TCMC10S 开机固化脚本 v2
# 1) 网络 ADB  2) 建 /dev/ttyS1 -> /dev/rtk_btusb  3) 启动蓝牙音箱(A2DP Sink)

sleep 20

# --- 网络 ADB（面板固件会把端口改成 5566，这里改回 5555）---
setprop service.adb.tcp.port 5555
setprop ctl.restart adbd

# --- WiFi ---
svc wifi enable

sleep 8

# --- 蓝牙音箱：必须先有 /dev/ttyS1 这个节点 ---
/data/local/tmp/mkdev
chmod 666 /dev/rtk_btusb 2>/dev/null
chmod 666 /dev/ttyS1 2>/dev/null

# --- 起 A2DP Sink（btstart 内部 fork+setsid，脱离 init 也能活）---
/data/local/tmp/btstart
