#!/system/bin/sh
# 安装时：核对这台机器上 mount.list 列出的每个目标，是不是生成补丁所依据的原厂文件；
# 并且核对包里的协议版本（proto）与脚本一致。不匹配就整包失效（写 disable）——
# 一个错的图形库 / SurfaceFlinger 会让机器起不来。
SKIPUNZIP=1

ui_print "- HyperMotion 变形着色器"

PROTO=2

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
# 协议必须一致：包里没有 proto 或值不同就是旧协议，不许装成「新版」。
PKPROTO=$(unzip -p "$ZIPFILE" proto 2>/dev/null | tr -d ' \r\n')
if [ "$PKPROTO" != "$PROTO" ]; then
  BAD="包内着色器协议不是 ${PROTO}（读到 '${PKPROTO}'）—— 旧协议的包，请用当前 APK 的一键安装"
fi
if [ -z "$BAD" ] && ! unzip -p "$ZIPFILE" shader.sha256 >/dev/null 2>&1; then
  BAD="包里缺 shader.sha256，包不完整"
fi

if [ -z "$BAD" ]; then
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
fi
rm -f "$TMPLIST"

if [ -n "$BAD" ]; then
  ui_print "! $BAD"
  ui_print "! 系统更新后必须用新的原厂文件重新构建（设置页一键安装或 build.sh）"
  ui_print "! 本次安装将只放置模块、不启用挂载"
  mkdir -p /data/adb/hypermotion_sf
  touch /data/adb/hypermotion_sf/disable
fi
# 装新包就清掉上一次留下的状态（禁用标记、挂载中标记、等校验标记），并让属性回 0：
# 避免 APK 继续对着上一份补丁发变形参数；新包下一次开机由 post-fs-data / service 重新校验激活。
mkdir -p /data/adb/hypermotion_sf
rm -f /data/adb/hypermotion_sf/pending /data/adb/hypermotion_sf/staged
[ -n "$BAD" ] || rm -f /data/adb/hypermotion_sf/disable
setprop persist.hypermotion.sf 0

unzip -o "$ZIPFILE" -x 'META-INF/*' -d "$MODPATH" >/dev/null 2>&1
set_perm_recursive "$MODPATH" 0 0 0755 0644
for script in post-fs-data.sh service.sh uninstall.sh; do
  set_perm "$MODPATH/$script" 0 0 0755
done
while IFS='|' read -r MFile Target StockSha PatchedSha; do
  [ "$Target" = /system/bin/surfaceflinger ] && set_perm "$MODPATH/$MFile" 0 0 0755
done < "$MODPATH/mount.list"
ui_print "- 完成。重启生效；日志在 /data/adb/hypermotion_sf/log"
