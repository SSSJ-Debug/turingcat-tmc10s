#!/system/bin/sh
# deskswitch.sh v2 —— 桌面两态互切（2026-12-13 重写）
#
# 用法：
#   sh deskswitch.sh           按当前状态取反
#   sh deskswitch.sh dang      强制回当贝
#   sh deskswitch.sh orig      强制去原版
#
# ── 为什么重写（v1 三态版的致命 bug）────────────────────────────
#   v1 是 当贝 -> 原版 -> tvhome -> 当贝 三态循环。但 com.gathin.tvhome
#   在本机根本没装，第二轮就从原版走到 tv 分支：
#       pm disable-user --user 0 当贝
#       pm disable-user --user 0 原版
#   两个桌面同时被禁 → 一个 HOME 都不剩 → 黑屏，球点了也没反应，
#   这就是用户说的「切不回原桌面」。
#
# ── v2 铁律（别再改坏）──────────────────────────────────────────
#   1. 当贝永不禁用。它是唯一声明的 HOME，是保命线；
#      只要当贝还在，按 Home 键永远能回当贝。
#   2. 原版 com.turingcat.controller 不声明 HOME，可以随意 enable/disable，
#      它抢不走 Home 键。
#   3. 目标显式化：要切到哪由调用方直接说，不再靠猜。
#   4. 任何一步失败，一律回落当贝（安全方向），绝不停在"无桌面"状态。

BB=/sbin/busybox
[ -x "$BB" ] || BB=busybox
DANG=com.dangbei.tvlauncher
DANG_ACT=$DANG/com.dangbei.launcher.ui.main.MainActivity
ORIG=com.turingcat.controller
MODE=/data/local/tmp/deskmode
LOG=/data/local/tmp/deskswitch.log

log() { echo "[$($BB date +%H:%M:%S)] $*" >> $LOG; }

# 当前前台 Activity（4.4 的 dumpsys 用 mResumedActivity）
top_act() {
  dumpsys activity activities 2>/dev/null | $BB grep mResumedActivity | $BB head -1
}

# 前台归属：dang | orig | other
top_where() {
  case "$(top_act)" in
    *dangbei*)   echo dang ;;
    *turingcat*) echo orig ;;
    *)           echo other ;;
  esac
}

start_dang() {
  am start -n $DANG_ACT >/dev/null 2>&1
  sleep 2
  if [ "$(top_where)" != "dang" ]; then
    monkey -p $DANG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
    sleep 2
  fi
}

start_orig() {
  # 实测：原版 com.turingcat.controller 是 uid 1000 系统应用，冷启动要十几秒
  # （1G 内存），4 秒判定必误报失败。这里改成轮询最多 24 秒。
  # 另外 am start 直点 .HomeActivity 本机可行，monkey 作为兜底。
  am start -n $ORIG/.HomeActivity >/dev/null 2>&1
  t=0
  while [ $t -lt 24 ]; do
    [ "$(top_where)" = "orig" ] && return 0
    [ $t -eq 6 ] && monkey -p $ORIG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
    sleep 2
    t=$((t+2))
  done
  return 1
}

# ── 决定目标 ────────────────────────────────────────────────────
TARGET="$1"
if [ "$TARGET" != "dang" ] && [ "$TARGET" != "orig" ]; then
  # 不带参数：mode 文件优先，缺失才看前台
  M=$($BB cat $MODE 2>/dev/null)
  case "$M" in
    dang) TARGET=orig ;;
    orig) TARGET=dang ;;
    *)    case "$(top_where)" in
            orig) TARGET=dang ;;
            *)    TARGET=orig ;;
          esac ;;
  esac
fi

log "=== 开始切换 -> $TARGET (前台=$(top_where) mode=$($BB cat $MODE 2>/dev/null))"

case "$TARGET" in
  orig)
    echo orig > $MODE
    # 当贝保持 enabled，只是不再是前台（Home 键仍可随时回来）
    pm enable $DANG >/dev/null 2>&1
    pm enable $ORIG >/dev/null 2>&1
    sleep 1
    if start_orig; then
      log "-> 原版 成功"
      echo orig > $MODE
      echo OK-ORIG
    else
      log "!! 原版起不来，回落当贝"
      echo dang > $MODE
      start_dang
      echo FAIL-ORIG-FALLBACK-DANG
    fi
    ;;
  dang)
    echo dang > $MODE
    pm enable $DANG >/dev/null 2>&1
    start_dang
    if [ "$(top_where)" = "dang" ]; then
      log "-> 当贝 成功"
      echo dang > $MODE
      # 确认当贝已在前台，再把原版收掉（省 1G 内存的机器上很关键）
      sleep 2
      [ "$(top_where)" = "dang" ] && pm disable-user --user 0 $ORIG >/dev/null 2>&1
      echo OK-DANG
    else
      log "!! 当贝没起来（前台=$(top_where)），再强拉一次"
      monkey -p $DANG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
      sleep 3
      if [ "$(top_where)" = "dang" ]; then
        log "-> 当贝 成功（二次）"
        echo OK-DANG
      else
        log "!! 当贝仍失败，保持 enabled 等 Home 键救场"
        echo FAIL-DANG
      fi
    fi
    ;;
esac
log "=== 结束，当前 mode=$($BB cat $MODE 2>/dev/null) 前台=$(top_where)"
exit 0
