#!/system/bin/sh
for p in /proc/[0-9]*; do
  if cat $p/cmdline 2>/dev/null | busybox grep -qE "btsink|hcikey2" 2>/dev/null; then kill -9 ${p#/proc/} 2>/dev/null; fi
done
sleep 2
rm -f /data/local/tmp/rx.log
/data/local/tmp/btstart
sleep 8
cat /data/local/tmp/btsink_out.log 2>/dev/null
