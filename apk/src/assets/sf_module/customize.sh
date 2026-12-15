#!/system/bin/sh
# 安装时：核对这台机器的 SurfaceFlinger 是不是补丁所依据的那一份。
# 不匹配就整包失效 —— 一个错的 SurfaceFlinger 会让机器开不了机。
SKIPUNZIP=1

ui_print "- HyperMotion 变形着色器"

if [ ! -f "$MODPATH/patched.sha256" ] || [ ! -f "$MODPATH/stock.sha256" ]; then
  abort "! 包内缺少 sha256 记录，包不完整"
fi

STOCK_SHA=$(cat "$MODPATH/stock.sha256")
SF=/system/bin/surfaceflinger
if [ ! -f "$SF" ]; then
  abort "! 找不到 $SF"
fi
ACTUAL=$(sha256sum "$SF" | cut -d' ' -f1)

ui_print "- 本机 SurfaceFlinger $ACTUAL"
ui_print "- 补丁依据       $STOCK_SHA"

if [ "$ACTUAL" != "$STOCK_SHA" ]; then
  ui_print "! 与补丁所依据的固件不一致"
  ui_print "! 系统更新后必须用新的 surfaceflinger 重新构建（见 build.sh）"
  ui_print "! 本次安装将只放置模块、不启用挂载"
  mkdir -p /data/adb/hypermotion_sf
  touch /data/adb/hypermotion_sf/disable
fi

unzip -o "$ZIPFILE" -x 'META-INF/*' -d "$MODPATH" >/dev/null 2>&1
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- 完成。重启生效；日志在 /data/adb/hypermotion_sf/log"
