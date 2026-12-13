#!/system/bin/sh
# 图灵猫上以 chroot 启动 Home Assistant Core（自包含日志重定向）
R=/data/local/ha/haos
LOG=/data/local/ha/ha.log
PY=/usr/local/bin/python3.12

busybox mount -t proc proc $R/proc 2>/dev/null
busybox mount -t sysfs sys $R/sys 2>/dev/null
busybox mount --bind /dev $R/dev 2>/dev/null
busybox mount --bind /dev/pts $R/dev/pts 2>/dev/null

echo "nameserver 192.168.1.1" > $R/etc/resolv.conf
echo "nameserver 223.5.5.5" >> $R/etc/resolv.conf
printf "127.0.0.1 localhost\n::1 localhost\n" > $R/etc/hosts
busybox mkdir -p $R/config

# 精简配置：只启用界面与必要组件，省内存
if [ ! -f $R/config/.keep ]; then
  cat > $R/config/configuration.yaml <<'YML'
homeassistant:
  name: 图灵猫
  latitude: 39.9042
  longitude: 116.4074
  elevation: 50
  unit_system: metric
  time_zone: Asia/Shanghai
  country: CN
  currency: CNY
  language: zh-Hans

http:
frontend:
config:
onboarding:
person:

logger:
  default: warning
  logs:
    homeassistant.core: info
YML
  touch $R/config/.keep
fi

echo "===== START $(date) =====" >> $LOG
cd $R
exec busybox chroot $R /usr/bin/env -i \
  PATH=/usr/local/bin:/usr/local/sbin:/usr/bin:/usr/sbin:/bin:/sbin \
  HOME=/root LANG=C.UTF-8 LC_ALL=C.UTF-8 TZ=Asia/Shanghai \
  PYTHONUNBUFFERED=1 \
  $PY -m homeassistant --config /config >> $LOG 2>&1
