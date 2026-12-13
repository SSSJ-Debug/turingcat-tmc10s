#!/bin/bash
# findbox.sh —— 扫局域网找图灵猫盒子并连上（IP 变了也不用猜）
# 用法: ./findbox.sh           扫描 192.168.1.1-254 的 5555
#       ./findbox.sh 10.0.0    指定网段前缀
PREFIX="${1:-192.168.1}"
A=~/bin/platform-tools/adb

echo "→ 扫 ${PREFIX}.1-254 的 5555 ..."
FOUND=""
for i in $(seq 1 254); do
  ( nc -z -G 1 ${PREFIX}.$i 5555 2>/dev/null && echo "${PREFIX}.$i" > /tmp/.boxip.$i ) &
done
wait
for i in $(seq 1 254); do
  [ -f /tmp/.boxip.$i ] && FOUND="$FOUND $(cat /tmp/.boxip.$i)" && rm -f /tmp/.boxip.$i
done

if [ -z "$FOUND" ]; then
  echo "❌ 没找到开 5555 的设备。盒子可能：关机 / adbd 没起 / 不在同一网段"
  echo "   兜底：用桌面上的 adbfix.apk 点一下，或断电重插（开机脚本会自动恢复）"
  exit 1
fi

for ip in $FOUND; do
  $A connect $ip:5555 >/dev/null 2>&1
  sleep 1
  ST=$($A devices | grep "$ip:5555" | awk '{print $2}')
  if [ "$ST" = "device" ]; then
    M=$($A -s $ip:5555 shell "getprop ro.product.model" 2>/dev/null | tr -d '\r')
    echo "✅ $ip:5555  $M"
  else
    echo "⚠️  $ip:5555  状态=$ST"
  fi
done
echo
echo "用: adb -s <上面某个IP>:5555 shell"
