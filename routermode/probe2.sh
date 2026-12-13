#!/system/bin/sh
echo "==BIN=="
for b in hostapd dnsmasq iptables ip6tables dhcpcd iw netcfg ndc busybox toybox svc settings am ifconfig netstat route ping wget curl; do
  if [ -x /system/bin/$b ]; then echo "$b=/system/bin/$b"
  elif [ -x /system/xbin/$b ]; then echo "$b=/system/xbin/$b"
  elif [ -x /sbin/$b ]; then echo "$b=/sbin/$b"
  else echo "$b=MISSING"; fi
done
echo "==LSTMP=="
ls /data/local/tmp
echo "==SOFTAPCONF=="
od -c /data/misc/wifi/softap.conf 2>/dev/null | head -6
echo "==NAT=="
iptables -t nat -L POSTROUTING -n 2>&1 | head -8
echo "==FILTER=="
iptables -L -n 2>&1 | head -12
echo "==FWD=="
cat /proc/sys/net/ipv4/ip_forward
echo "==IPV6=="
ip -6 addr show eth0 2>&1 | grep inet6
ip -6 addr show wlan0 2>&1 | grep inet6
cat /proc/sys/net/ipv6/conf/eth0/disable_ipv6 2>/dev/null
echo "==APSTATE=="
dumpsys wifi 2>/dev/null | grep -iE "mWifiAp|softap|ApEnabled" | head -6
echo "==HOMEIF=="
getprop | grep -iE "wifi.interface|tether" | head -10
