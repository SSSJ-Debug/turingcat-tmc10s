#!/system/bin/sh
# 图灵猫 TLM —— 路由模式控制脚本 v1
# 用法: routermode.sh on|off|status|trial|keep
BB=/system/bin/busybox
IPT=/system/bin/iptables
DIR=/data/local/tmp/router
LOG=$DIR/router.log
UP=eth0
mkdir -p $DIR

log() { echo "$($BB date '+%m-%d %H:%M:%S') $*" >> $LOG; }

eth_ip() {
  /system/bin/ip -4 addr show $UP 2>/dev/null | $BB grep 'inet ' | $BB sed 's/.*inet \([0-9.]*\).*/\1/'
}
gw_ip() {
  $BB ip route 2>/dev/null | $BB grep "^default" | $BB grep "dev $UP" | $BB head -1 | $BB sed 's/default via \([0-9.]*\).*/\1/'
}

ensure_wan() {
  if [ -z "$(eth_ip)" ]; then
    log "eth0 无 IP，启动 dhcpcd"
    $BB dhcpcd $UP >/dev/null 2>&1
    i=0
    while [ $i -lt 12 ]; do
      [ -n "$(eth_ip)" ] && break
      $BB sleep 1; i=$((i+1))
    done
  fi
  eth_ip
}

nat_on() {
  echo 1 > /proc/sys/net/ipv4/ip_forward
  $IPT -t nat -C POSTROUTING -o $UP -j MASQUERADE 2>/dev/null \
    || $IPT -t nat -A POSTROUTING -o $UP -j MASQUERADE
  $IPT -C natctrl_FORWARD -j ACCEPT 2>/dev/null \
    || $IPT -I natctrl_FORWARD 1 -j ACCEPT
  $IPT -C fw_FORWARD -j ACCEPT 2>/dev/null \
    || $IPT -I fw_FORWARD 1 -j ACCEPT
  log "NAT 已开启 -> $UP"
}

nat_off() {
  while $IPT -t nat -D POSTROUTING -o $UP -j MASQUERADE 2>/dev/null; do :; done
  while $IPT -D natctrl_FORWARD -j ACCEPT 2>/dev/null; do :; done
  while $IPT -D fw_FORWARD -j ACCEPT 2>/dev/null; do :; done
  echo 0 > /proc/sys/net/ipv4/ip_forward
  log "NAT 已关闭"
}

ap_ip() {
  for i in wlan0 p2p0; do
    a=$(/system/bin/ip -4 addr show $i 2>/dev/null | $BB grep 'inet ' | $BB sed 's/.*inet \([0-9.]*\).*/\1/')
    case "$a" in 192.168.43.*) echo "$i $a"; return;; esac
  done
}

clients() {
  n=$(/system/bin/busybox grep -c . /data/misc/dhcp/dnsmasq.leases 2>/dev/null)
  echo "${n:-0}"
}

case "$1" in
  on|trial)
    ip=$(ensure_wan)
    if [ -z "$ip" ]; then
      echo "ERR: eth0 没拿到 IP（网线没插好或上级没开 DHCP）"
      log "on 失败：eth0 无 IP"
      exit 2
    fi
    nat_on
    echo "WAN=$ip GW=$(gw_ip)"
    log "路由模式就绪 WAN=$ip"
    if [ "$1" = "trial" ]; then
      rm -f $DIR/keep
      $BB nohup $BB sh -c "$BB sleep 150; [ -f $DIR/keep ] || sh $DIR/routermode.sh off" \
        >/dev/null 2>&1 &
      echo "TRIAL: 150 秒后自动关闭（写 keep 文件可保留）"
      log "trial 模式启动，150s 自动回滚"
    fi
    ;;
  keep)
    $BB touch $DIR/keep
    echo "TRIAL 已确认保留"
    ;;
  off)
    nat_off
    rm -f $DIR/keep
    $BB pkill -f "sleep 150" 2>/dev/null
    echo "已退出路由模式"
    ;;
  status)
    echo "LINK=$(cat /sys/class/net/$UP/carrier 2>/dev/null)"
    echo "WAN_IP=$(eth_ip)"
    echo "GW=$(gw_ip)"
    echo "AP=$(ap_ip)"
    if [ -n "$(ap_ip)" ]; then echo "APSTATE=up"; else echo "APSTATE=off"; fi
    echo "CLIENTS=$(clients)"
    echo "FWD=$(cat /proc/sys/net/ipv4/ip_forward)"
    $IPT -t nat -C POSTROUTING -o $UP -j MASQUERADE 2>/dev/null && echo "NAT=on" || echo "NAT=off"
    echo "HOSTAPD=$($BB ps 2>/dev/null | $BB grep -c '[h]ostapd')"
    echo "DNSMASQ=$($BB ps 2>/dev/null | $BB grep -c '[d]nsmasq')"
    ;;
  *)
    echo "用法: $0 on|off|status|trial|keep"
    ;;
esac
