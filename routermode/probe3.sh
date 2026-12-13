#!/system/bin/sh
BB=/system/bin/busybox
echo "==SOFTAPCONF=="
$BB od -c /data/misc/wifi/softap.conf 2>/dev/null | $BB head -6
echo "==NAT=="
/system/bin/iptables -t nat -L POSTROUTING -n 2>&1 | $BB head -8
echo "==FILTER=="
/system/bin/iptables -L -n 2>&1 | $BB head -14
echo "==APSTATE=="
dumpsys wifi 2>/dev/null | $BB grep -iE "mWifiAp|softap|ApEnabled" | $BB head -6
echo "==PROP=="
getprop | $BB grep -iE "wifi.interface|tether" | $BB head -10
echo "==DHCPCD_ARGS=="
/system/bin/busybox ps w 2>/dev/null | $BB grep dhcpcd | $BB grep -v grep
echo "==BBV=="
$BB | $BB head -2
