#!/system/bin/sh
echo "=== 全部停掉 ==="
for p in /proc/[0-9]*; do
  if cat $p/cmdline 2>/dev/null | busybox grep -qE "btsink|hcikey2" 2>/dev/null; then kill -9 ${p#/proc/} 2>/dev/null; fi
done
sleep 2
echo "=== 清掉旧配对密钥（手机端也要忘设备）==="
rm -f /data/local/tmp/a2dp_keys.txt
echo "=== 启动 A2DP ==="
cp /data/local/tmp/btsink.jar /data/local/tmp/btsink.jar
/data/local/tmp/btstart
sleep 10
echo "=== 日志 ==="
cat /data/local/tmp/btsink_out.log 2>/dev/null
