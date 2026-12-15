#!/system/bin/sh
# 安装时：核对这台机器上 mount.list 列出的每个目标，是不是生成补丁所依据的原厂文件。
# 不匹配就整包失效（写 disable）—— 一个错的图形库 / SurfaceFlinger 会让机器起不来。
SKIPUNZIP=1

ui_print "- HyperMotion 变形着色器"

TMPLIST="$MODPATH/.mount.list.check"
if [ -f "$MODPATH/mount.list" ]; then
  cp "$MODPATH/mount.list" "$TMPLIST"
else
  unzip -p "$ZIPFILE" mount.list > "$TMPLIST" 2>/dev/null || abort "! 包内缺少 mount.list，包不完整"
fi
if [ ! -s "$TMPLIST" ]; then
  abort "! 包内 mount.list 为空，包不完整"
fi

BAD=""
while IFS='|' read -r MFile Target StockSha PatchedSha; do
  [ -z "$MFile" ] && continue
  case "$MFile" in \#*) continue;; esac
  if [ ! -f "$Target" ]; then
    BAD="找不到 $Target"
    break
  fi
  ACTUAL=$(sha256sum "$Target" | cut -d' ' -f1)
  if [ "$ACTUAL" != "$StockSha" ]; then
    BAD="$Target 与补丁依据不一致（本机 $ACTUAL，依据 $StockSha）"
    break
  fi
done < "$TMPLIST"
rm -f "$TMPLIST"

if [ -n "$BAD" ]; then
  ui_print "! $BAD"
  ui_print "! 系统更新后必须用新的原厂文件重新构建（设置页一键安装或 build.sh）"
  ui_print "! 本次安装将只放置模块、不启用挂载"
  mkdir -p /data/adb/hypermotion_sf
  touch /data/adb/hypermotion_sf/disable
fi

unzip -o "$ZIPFILE" -x 'META-INF/*' -d "$MODPATH" >/dev/null 2>&1
set_perm_recursive "$MODPATH" 0 0 0755 0644
ui_print "- 完成。重启生效；日志在 /data/adb/hypermotion_sf/log"
