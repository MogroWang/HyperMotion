#!/system/bin/sh
# 卸载时：关闭激活属性、清掉状态文件，下一次开机会自动回到原厂 SurfaceFlinger。
# 原厂备份（/data/adb/hypermotion_sf/stock*）故意保留，方便重新安装。
D=/data/adb/hypermotion_sf
echo "$(date) 卸载" >> "$D/log"
# HyperMotion.apk 靠这个属性判断合成器是不是新版补丁（值 = 协议版本号）且在位。
# 卸了模块必须立刻让它回到 0，否则 APK 仍会往合成器写变形参数。
setprop persist.hypermotion.sf 0
rm -f "$D/pending" "$D/staged"
touch "$D/disable"
