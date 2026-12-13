#!/system/bin/sh
# deskguard.sh v2 —— 桌面切换守护（2026-12-13 重写）
#
# 职责（只做这些，别加）：
#   1. 执行 /sdcard/switch.req 里的切换请求（内容是 dang 或 orig）
#   2. 保证悬浮球 com.tlm.desk 常驻（原版桌面会 force-stop 它，必须每轮补）
#   3. 当贝模式下保证导航条 com.tlm.nav 常驻
#   4. 状态自愈：mode 文件非法 / 卡在无桌面死态 → 一律拉回当贝
#   5. 原版模式下如果前台连续 5 轮都不是原版（黑屏/崩了）→ 回当贝
#
# 铁律：本脚本绝不 pm disable 当贝（那是保命线，见 deskswitch.sh 注释）。
#
# 用法: sh deskguard.sh start|stop|status   （开机脚本里 start）

BB=/sbin/busybox
[ -x "$BB" ] || BB=busybox
D=/data/local/tmp
MODE=$D/deskmode
LOG=$D/deskguard.log
PIDF=$D/deskguard.pid
SW=$D/deskswitch.sh
REQ=/sdcard/switch.req
DANG=com.dangbei.tvlauncher
ORIG=com.turingcat.controller
NAV=com.tlm.nav/.Main
DESK=com.tlm.desk/.DeskService

log() { echo "[$($BB date +%H:%M:%S)] $*" >> $LOG; }

log "deskguard v2 启动 uid=$(id 2>/dev/null | $BB sed 's/uid=//;s/(.*//')"

# mode 初始化 / 自愈：tv 态已废（本机无 com.gathin.tvhome）
init_mode() {
  M=$($BB cat $MODE 2>/dev/null | $BB tr -d '\r\n ')
  case "$M" in
    dang|orig) echo "$M" > $MODE ;;
    *)
      # 看当贝是否被误禁：被禁就立刻放开（保命线）
      if pm list packages -d 2>/dev/null | $BB grep -q "package:$DANG"; then
        pm enable $DANG >/dev/null 2>&1
        log "!! 检测到当贝处于禁用态 -> 已强制启用"
      fi
      echo dang > $MODE
      log "mode 非法('$M') -> 重置为 dang"
      ;;
  esac
}
init_mode

top_act() { dumpsys activity activities 2>/dev/null | $BB grep mResumedActivity | $BB head -1; }
top_where() {
  case "$(top_act)" in
    *dangbei*)   echo dang ;;
    *turingcat*) echo orig ;;
    *)           echo other ;;
  esac
}

alive() { $BB ps | $BB grep -q "[c]om.${1}"; }

# 拉起后轮询等进程出现：这台机器冷启动 3~8 秒，只等 1 秒必然误判成"没起来"，
# 于是每秒重复 am start，既费电又闪窗。
wait_proc() { # $1=包名后缀  $2=最多等几秒
  k=0
  while [ $k -lt $2 ]; do
    P=$($BB ps | $BB grep "[c]om.$1" | $BB awk '{print $1}' | $BB head -1)
    [ -n "$P" ] && { echo "$P"; return 0; }
    $BB sleep 1
    k=$((k+1))
  done
  return 1
}

ball_up() {
  # 原版桌面会 force-stop 一切第三方后台（含本球），当贝模式下一旦掉了要立刻补。
  if ! alive "tlm.desk"; then
    am startservice -n $DESK >/dev/null 2>&1
    P=$(wait_proc "tlm.desk" 6)
    [ -n "$P" ] && { echo -1000 > /proc/$P/oom_score_adj 2>/dev/null; log "悬浮球不在 -> 已拉起 pid=$P"; }
  else
    P=$($BB ps | $BB grep "[c]om.tlm.desk" | $BB awk '{print $1}' | $BB head -1)
    [ -n "$P" ] && { A=$($BB cat /proc/$P/oom_score_adj 2>/dev/null); [ "$A" != "-1000" ] && echo -1000 > /proc/$P/oom_score_adj 2>/dev/null; }
  fi
}

nav_up() {
  if ! alive "tlm.nav"; then
    am start -n $NAV >/dev/null 2>&1
    P=$(wait_proc "tlm.nav" 6)
    [ -n "$P" ] && { echo -1000 > /proc/$P/oom_score_adj 2>/dev/null; log "导航条不在 -> 已拉起 pid=$P"; }
  else
    P=$($BB ps | $BB grep "[c]om.tlm.nav" | $BB awk '{print $1}' | $BB head -1)
    [ -n "$P" ] && { A=$($BB cat /proc/$P/oom_score_adj 2>/dev/null); [ "$A" != "-1000" ] && echo -1000 > /proc/$P/oom_score_adj 2>/dev/null; }
  fi
}

run_loop() {
  echo $$ > $PIDF
  orig_miss=0
  n=0
  while true; do
    n=$((n+1))

    # ── 1) 切换请求 ────────────────────────────────────────────
    if [ -f "$REQ" ]; then
      T=$($BB cat $REQ 2>/dev/null | $BB tr -d '\r\n ' | $BB head -c 8)
      rm -f $REQ
      case "$T" in
        dang|orig) log "收到请求 -> $T" ;;
        *)         T="" ; log "收到请求(无参数) -> 自动取反" ;;
      esac
      if [ -n "$T" ]; then
        $BB sh $SW "$T" >> $LOG 2>&1
      else
        $BB sh $SW >> $LOG 2>&1
      fi
      orig_miss=0
      continue
    fi

    init_mode
    M=$($BB cat $MODE 2>/dev/null)
    W=$(top_where)

    if [ "$M" = "orig" ]; then
      # 实测结论（logcat 铁证）：原版 com.turingcat.controller 是 uid 1000 系统应用，
      # 它会【持续】force-stop 一切第三方 —— 当贝、VLC、球、市场，一个不放过：
      #   Force stopping com.tlm.desk ... from pid 3548
      # 所以球和导航条在原版里必然秒死，"点球回当贝"物理上不成立。
      # 这里不再每秒无效拉起（费电 + 窗口闪烁），每 15 轮试一次碰运气。
      [ $((n % 15)) -eq 1 ] && ball_up
      # 原版里唯一出口 = 遥控器 Home 键（当贝是唯一 preferred HOME，实测 3 秒直达）
      # 用户按过 Home -> 状态自动同步，避免下次点球方向算错
      if [ "$W" = "dang" ]; then
        echo dang > $MODE
        log "检测到已按 Home 回当贝 -> mode 同步为 dang"
        orig_miss=0
      elif [ "$W" = "orig" ]; then
        orig_miss=0
      else
        orig_miss=$((orig_miss+1))
        # 第 8 轮再补拉一次原版（可能刚切过去还在冷启动）
        [ $orig_miss -eq 8 ] && am start -n $ORIG/.HomeActivity >/dev/null 2>&1
        if [ $orig_miss -ge 18 ]; then
          log "!! 原版模式前台连续 $orig_miss 轮无桌面($W) -> 强制回当贝"
          echo dang > $MODE
          $BB sh $SW dang >> $LOG 2>&1
          orig_miss=0
        fi
      fi
    else
      # 当贝模式：球 + 导航条都要在
      ball_up
      nav_up
      # 当贝被误禁（绝不该发生）立刻放开
      if [ $((n % 10)) -eq 0 ]; then
        if pm list packages -d 2>/dev/null | $BB grep -q "package:$DANG"; then
          pm enable $DANG >/dev/null 2>&1
          log "!! 当贝被禁用 -> 已启用"
        fi
      fi
    fi

    $BB sleep 1
  done
}

case "$1" in
  start)
    if [ -f $PIDF ] && kill -0 "$($BB cat $PIDF 2>/dev/null)" 2>/dev/null; then
      echo "已在运行 pid=$($BB cat $PIDF)"; exit 0
    fi
    log "--- start ---"
    # 必须是 init 收养的进程，否则 adb shell 一退就跟着死。
    # 机器上有 dstart 用 dstart，没有就依次退化。
    if [ -x $D/dstart ]; then
      # 注意：dstart 直接执行 .sh 不行（不认 shebang），必须显式 /system/bin/sh
      $D/dstart /system/bin/sh "$0" loop >/dev/null 2>&1 </dev/null
    elif command -v nohup >/dev/null 2>&1; then
      nohup $BB sh "$0" loop >/dev/null 2>&1 </dev/null &
    else
      $BB sh "$0" loop >/dev/null 2>&1 </dev/null &
    fi
    sleep 2
    k=0
    while [ $k -lt 8 ] && [ ! -s $PIDF ]; do sleep 1; k=$((k+1)); done
    echo "started pid=$($BB cat $PIDF 2>/dev/null)"
    ;;
  stop)
    if [ -f $PIDF ]; then
      P=$($BB cat $PIDF 2>/dev/null)
      [ -n "$P" ] && kill "$P" 2>/dev/null
      rm -f $PIDF
      log "--- stop ---"
    fi
    echo stopped
    ;;
  status)
    M=$($BB cat $MODE 2>/dev/null)
    echo "mode=$M  前台=$(top_where)"
    echo "球: $(alive 'tlm.desk' && echo 在 || echo 不在)   导航条: $(alive 'tlm.nav' && echo 在 || echo 不在)"
    [ -f $PIDF ] && echo "守护 pid=$($BB cat $PIDF)" || echo "守护未运行"
    $BB tail -8 $LOG 2>/dev/null
    ;;
  loop) run_loop ;;
  *) echo "用法: sh $0 start|stop|status" ;;
esac
