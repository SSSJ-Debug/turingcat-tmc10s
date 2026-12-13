#!/system/bin/sh
# adbwatch.sh v2 —— ADB / 桌面守护的看门狗（2026-12-13 重写）
#
# 目标：这台盒子的 adb 掉一次就得跑去点软件，太难受。这里做到：
#   1. 5555 端口没了 -> 立刻 setprop + 重启 adbd，最多连试 3 轮
#   2. service.adb.tcp.port 被改回 0/空 -> 改回来
#   3. 定期写 persist.adb.tcp.port=5555 -> 以后即使脚本没跑，冷启动也是 TCP 模式
#   4. WiFi 掉了（网关 ping 不通）-> svc wifi 关开一次
#   5. deskguard 死了 -> 立刻补（v2 必须带 loop 参数，否则打用法就退出）
#   6. 日志自截断，避免 /data 被写满
#
# 用法: sh adbwatch.sh          （正常循环）
#       sh adbwatch.sh once     （只跑一遍，调试用）

BB=/sbin/busybox
[ -x "$BB" ] || BB=busybox
LOG=/data/local/tmp/adbwatch.log
PIDF=/data/local/tmp/adbwatch.pid
DG=/data/local/tmp/deskguard.sh
DSTART=/data/local/tmp/dstart
GW=192.168.1.1

log() { echo "[$($BB date +%m-%d\ %H:%M:%S)] $*" >> $LOG; }

port_up() {
  $BB grep -q ":15B3 " /proc/net/tcp 2>/dev/null && return 0
  $BB grep -q ":15B3 " /proc/net/tcp6 2>/dev/null && return 0
  return 1
}

fix_adbd() {
  log "5555 不在 -> 重启 adbd"
  setprop service.adb.tcp.port 5555
  setprop ctl.restart adbd 2>/dev/null
  $BB sleep 2
  port_up && { log "恢复成功(ctl.restart)"; return 0; }
  stop adbd 2>/dev/null
  $BB sleep 1
  start adbd 2>/dev/null
  $BB sleep 3
  port_up && { log "恢复成功(stop/start)"; return 0; }
  log "仍失败，等下一轮"
  return 1
}

guard_up() {
  if ! $BB ps | $BB grep -q "[d]eskguard.sh"; then
    log "deskguard 不在 -> 拉起"
    if [ -x $DSTART ]; then
      $DSTART /system/bin/sh $DG loop >/dev/null 2>&1 </dev/null
    else
      $BB sh $DG loop >/dev/null 2>&1 </dev/null &
    fi
  fi
}

wifi_alive() { $BB ping -c1 -W2 $GW >/dev/null 2>&1; }

rotate() {
  SZ=$($BB stat -c %s $LOG 2>/dev/null)
  [ -n "$SZ" ] && [ "$SZ" -gt 131072 ] && { $BB mv $LOG $LOG.1; log "日志已轮转"; }
}

one_round() {
  # 属性必须一直是 5555
  [ "$(getprop service.adb.tcp.port)" != "5555" ] && {
    setprop service.adb.tcp.port 5555
    log "service.adb.tcp.port 被改回 -> 已重设"
  }
  port_up || fix_adbd
  guard_up
}

log "===== adbwatch v2 启动 ====="
echo $$ > $PIDF
# 冷启动兜底：persist 属性重启后依然生效，adbd 直接以 TCP 模式起
setprop persist.adb.tcp.port 5555 2>/dev/null

if [ "$1" = "once" ]; then
  one_round
  exit 0
fi

i=0
while true; do
  i=$((i+1))
  one_round
  # 每 60 秒写一次 persist 属性（防止被清）
  [ $((i % 6)) -eq 0 ] && setprop persist.adb.tcp.port 5555 2>/dev/null
  # 每 90 秒看一眼 WiFi（网关 ping 不通才动手，避免误判）
  if [ $((i % 9)) -eq 0 ]; then
    if ! wifi_alive; then
      $BB sleep 2
      if ! wifi_alive; then
        log "WiFi 连不上网关 -> 关开一次"
        svc wifi disable
        $BB sleep 2
        svc wifi enable
      fi
    fi
  fi
  [ $((i % 30)) -eq 0 ] && rotate
  $BB sleep 10
done
