#!/system/bin/sh
# 测试用看门狗：90 秒后自动发 OFF，防止测试卡死
/system/bin/busybox sleep 90
/system/bin/am broadcast -a com.tlm.router.OFF
