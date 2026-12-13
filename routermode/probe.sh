#!/system/bin/sh
echo "==BIN=="
for b in hostapd dnsmasq iptables ip6tables dhcpcd iw netcfg ndc busybox svc settings am; do
  p=`ls /system/bin/$b /system/xbin/$b /sbin/$b 2>/dev/null | tr '\n' ' '`
  echo "$b => ${p:-MISSING}"
done
echo "==IFACE=="
cat /proc/net/dev | sed -n '3,12p'
echo "==IP=="
ip -4 addr show 2>/dev/null | grep -E "^[0-9]+:|inet " 
echo "==SOFTAP=="
ls -l /data/misc/wifi/softap.conf 2>/dev/null
cat /data/misc/wifi/softap.conf 2>/dev/null
getprop | grep -Ei "tether|softap|wifi.interface|wifi.ap" | sed 's/^/PROP /'
echo "==NAT=="
iptables -t nat -L POSTROUTING -n 2>/dev/null | sed -n '1,8p'
echo "==FWD=="
cat /proc/sys/net/ipv4/ip_forward
echo "==WPA=="
ps | grep -E "wpa_supplicant|dhcpcd|dnsmasq|hostapd" | grep -v grep
echo "==SW=="
getprop ro.build.version.release
echo "==APK=="
pm list packages | grep -Ei "tlm|tvhome|dangbei|lm.tv" | head -20
