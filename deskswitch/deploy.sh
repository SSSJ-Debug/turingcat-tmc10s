#!/bin/bash
# deploy.sh —— 桌面切换 v2 一键部署（2026-12-13）
# 用法: ./deploy.sh [设备IP]     默认 192.168.1.100
#
# 注意：本机 adb shell 是 uid=2000(shell)，pm enable/disable 必须走 su。
set -e
IP="${1:-192.168.1.100}"
A=~/bin/platform-tools/adb
P="$(cd "$(dirname "$0")" && pwd)"
D=/data/local/tmp
S="$A -s $IP:5555"

R() { $S shell "su -c \"$1\""; }

echo "==> [0/7] 连接 $IP"
$A connect $IP:5555 >/dev/null 2>&1 || true
$A -s $IP:5555 wait-for-device
$S shell "echo 连接OK uid=$(id -u)"

echo "==> [1/7] 停旧守护"
R "sh $D/deskguard.sh stop 2>/dev/null; rm -f $D/deskguard.pid" || true

echo "==> [2/7] 推脚本"
$S push "$P/deskswitch.sh" $D/deskswitch.sh >/dev/null
$S push "$P/deskguard.sh"  $D/deskguard.sh  >/dev/null
R "chmod 755 $D/deskswitch.sh $D/deskguard.sh"

echo "==> [3/7] 装 APK"
$A -s $IP:5555 install -r "$P/deskswitch.apk" | tail -1

echo "==> [4/7] 复位为稳定态（当贝唯一 HOME / 原版先收起来）"
R "echo dang > $D/deskmode; pm enable com.dangbei.tvlauncher; pm disable-user --user 0 com.turingcat.controller; echo done"

echo "==> [5/7] 起守护 + 拉球和导航条"
R "am startservice -n com.tlm.desk/.DeskService; am start -n com.tlm.nav/.Main; sh $D/deskguard.sh start"

echo "==> [6/7] 等 4 秒自检"
sleep 4
R "sh $D/deskguard.sh status"

echo "==> [7/7] 实测一次往返"
R "sh $D/deskswitch.sh orig" | tail -2
R "dumpsys activity activities | busybox grep mResumedActivity"
R "sh $D/deskswitch.sh dang" | tail -2
R "dumpsys activity activities | busybox grep mResumedActivity"
echo
echo "完成。测试：点球 -> 原版；原版点球/长按球/●键 -> 回当贝"
