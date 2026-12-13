#!/system/bin/sh
BB=/system/bin/busybox
echo "==ID=="
id
echo "==SU=="
ls -l /system/bin/su /system/xbin/su 2>&1
ls /system/app | $BB grep -iE "super|root|esfile"
echo "==ETHSVC=="
service list 2>/dev/null | $BB grep -idE "ethernet|connectivity|wifi|netd"
echo "==ETHCONN=="
dumpsys connectivity 2>/dev/null | $BB grep -iE "ethernet|NetworkAgentInfo|Active default" | $BB head -12
echo "==ETHPROP=="
getprop | $BB grep -i ethernet
echo "==SVC=="
ls /system/bin | $BB grep -iE "^dhcp|^dnsmasq|^hostapd|^ip$|^tc$|^ndc"
echo "==TETHERCFG=="
$BB grep -h -iE "tether|softap" /system/etc/init.d/* 2>/dev/null | $BB head -5
$BB cat /data/misc/wifi/softap.conf 2>/dev/null | $BB od -c | $BB head -3
echo "==SETTINGS=="
settings get global tether_dun_required 2>&1
echo "==REACH=="
ping -c 2 -W 2 192.168.1.1 | $BB tail -2
