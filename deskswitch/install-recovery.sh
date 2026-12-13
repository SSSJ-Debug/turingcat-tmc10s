#!/system/bin/sh
# ============================================================
# 图灵猫 TCMC10S 开机钩子  /system/etc/install-recovery.sh
# Android init 会以 root 身份执行本文件
#
# 作用：抢回被原厂 init 改掉的 ADB，并拉起全部守护进程
#
# 三个必须写对的地方（写错就静默失效）：
#   1. dstart 不能直接执行 .sh（不认 shebang），必须显式给 /system/bin/sh
#   2. deskguard.sh / adbwatch.sh 必须带对参数（loop / 无参）
#   3. persist.adb.tcp.port 一定要写，否则冷启动回到原厂 5566
# ============================================================

LOG=/data/local/tmp/boot.log
D=/data/local/tmp

echo "=== $(date) boot start ===" >> $LOG

# 等系统起完（20 秒左右），太早 adbd 还没就绪
sleep 15

# ---- 1. 抢回 ADB ----
setprop persist.adb.tcp.port 5555
setprop service.adb.tcp.port 5555
setprop ctl.restart adbd
sleep 1
stop adbd
sleep 1
start adbd
echo "adbd restarted ($(getprop service.adb.tcp.port))" >> $LOG

# ---- 2. WiFi 必须开 ----
svc wifi enable

# ---- 3. ADB 看门狗（无参数 = 循环模式） ----
$D/dstart /system/bin/sh $D/adbwatch.sh
echo "watchdog started" >> $LOG

# ---- 4. 蓝牙设备节点（只有做蓝牙音箱才需要，不需要可整段删掉） ----
sleep 5
$D/mkdev 2>/dev/null
chmod 666 /dev/rtk_btusb 2>/dev/null
chmod 666 /dev/ttyS1 2>/dev/null
$D/btstart 2>/dev/null
echo "btsink started" >> $LOG

# ---- 5. 导航条 ----
sleep 8
am start -n com.tlm.nav/.Main
echo "nav started" >> $LOG

# ---- 6. 桌面守护（必须带 loop，否则脚本只打用法就退出） ----
sleep 2
$D/dstart /system/bin/sh $D/deskguard.sh loop
echo "deskguard started" >> $LOG

# 本脚本由 init 执行，不能退出（退出会被反复重启），挂住即可
while true; do sleep 60; done
