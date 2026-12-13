#!/bin/bash
# 图灵猫 TCMC10S —— 一键连接（WiFi ADB + root）
#
# 用法：
#   ./connect.sh            连接并进入 root shell 提示
#   ./connect.sh info       只看设备信息
#   ./connect.sh shell      进 root shell
#   ./connect.sh push  <本地文件> <设备路径>
#   ./connect.sh pull  <设备路径> <本地路径>
#   ./connect.sh root       确认 root

IP="${TC_IP:-192.168.1.100}"
PORT="${TC_PORT:-5555}"
ADDR="$IP:$PORT"

die() { echo "❌ $*" >&2; exit 1; }

command -v adb >/dev/null 2>&1 || die "找不到 adb。macOS: brew install android-platform-tools"

echo "→ 探测 $ADDR ..."
if ! nc -z -G 3 "$IP" "$PORT" 2>/dev/null && ! nc -z -w 3 "$IP" "$PORT" 2>/dev/null; then
    die "端口 $PORT 不通。检查：①面板通电了吗 ②WiFi 是 YOUR_WIFI_SSID 吗 ③IP 变了吗（$IP）"
fi

adb connect "$ADDR" >/dev/null 2>&1
sleep 1

if ! adb devices | grep -q "$ADDR[[:space:]]*device"; then
    die "adb 连接失败。可能 adbd 没起来，需要接 UART 执行：stop adbd; start adbd"
fi

CMD="${1:-default}"
shift || true

case "$CMD" in
  info)
    adb -s "$ADDR" shell 'getprop ro.product.model; getprop ro.build.version.release; ifconfig wlan0 | head -2'
    ;;
  root)
    adb -s "$ADDR" shell su -c id
    ;;
  shell)
    adb -s "$ADDR" shell su
    ;;
  push)
    [ -n "$1" ] && [ -n "$2" ] || die "用法: ./connect.sh push <本地文件> <设备路径>"
    adb -s "$ADDR" push "$1" "$2"
    ;;
  pull)
    [ -n "$1" ] && [ -n "$2" ] || die "用法: ./connect.sh pull <设备路径> <本地路径>"
    adb -s "$ADDR" pull "$1" "$2"
    ;;
  default|*)
    echo "✅ 已连接：$ADDR"
    adb -s "$ADDR" shell 'echo -n "  root: "; su -c id | head -1'
    echo
    echo "进 root shell 用：  $0 shell"
    echo "直接敲命令：       adb -s $ADDR shell su -c '命令'"
    ;;
esac
