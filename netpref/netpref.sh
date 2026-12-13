#!/system/bin/sh
# 网线优先：有网线走网线(100M)，拔掉自动回 WiFi。每 8 秒自检一次。
BB=/system/bin/busybox
BR=192.168.1.1
LOG=/data/local/tmp/netpref.log

log() { echo "$($BB date '+%m-%d %H:%M:%S') $*" >> $LOG; }
carrier() { cat /sys/class/net/eth0/carrier 2>/dev/null; }
eth_has_ip() { /system/bin/ip -4 addr show eth0 2>/dev/null | $BB grep -q "inet "; }
wlan_has_ip() { /system/bin/ip -4 addr show wlan0 2>/dev/null | $BB grep -q "inet "; }
has_def() { /system/bin/ip route 2>/dev/null | $BB grep -q "^default via $BR dev $1"; }

if [ "$(carrier)" = "1" ] && eth_has_ip; then
  if has_def wlan0; then
    /system/bin/ip route del default via $BR dev wlan0 2>/dev/null && log "切到网线 eth0"
  fi
  has_def eth0 || { /system/bin/ip route add default via $BR dev eth0 2>/dev/null && log "补 eth0 默认路由"; }
else
  if has_def eth0 && wlan_has_ip; then
    /system/bin/ip route del default via $BR dev eth0 2>/dev/null && log "网线没信号，撤 eth0 默认"
  fi
  if ! has_def wlan0 && wlan_has_ip; then
    /system/bin/ip route add default via $BR dev wlan0 2>/dev/null && log "恢复 WiFi 默认路由"
  fi
fi
