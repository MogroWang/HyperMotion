#!/system/bin/sh
# 卸载时只留日志，下一次开机会自动回到原厂 SurfaceFlinger。
echo "$(date) 卸载" >> /data/adb/hypermotion_sf/log
# HyperMotion.apk 靠这个属性判断合成器是否打过补丁；卸了模块就必须让它回到 0，
# 否则 apk 会在原厂合成器上写变形参数（被当成过滚动拉伸，形状走样）。
setprop persist.hypermotion.sf 0
