#!/usr/bin/env bash
#
# 打一个只对「你手上这台机器的那份 SurfaceFlinger」有效的模块 zip。
#
#   ./build.sh <原厂 surfaceflinger> [...额外的 librenderengine.so]
#   ./build.sh                       # 用 adb 拉当前机器的（注意：必须不是已挂载的补丁版）
#
# 产物：../out/hypermotion_sf.zip
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
OUT="$ROOT/out"
WORK="$OUT/ksu"
MOD="$WORK/module"

echo "== HyperMotion 变形着色器 · 打包 =="
rm -rf "$WORK"
mkdir -p "$MOD"

if [ $# -ge 1 ]; then
  STOCK="$1"
  shift
else
  STOCK="$WORK/stock_surfaceflinger"
  echo "-- 从设备拉取 surfaceflinger（若已挂载补丁版，先 touch disable 再重启）"
  adb pull /system/bin/surfaceflinger "$STOCK" >/dev/null
fi

echo "-- 打补丁"
python3 "$HERE/tools/sf_patch.py" --stock "$STOCK" --out "$MOD" --print-stock

echo "-- 放入模块文件"
cp "$HERE/module.prop" "$HERE/customize.sh" "$HERE/post-fs-data.sh" \
   "$HERE/service.sh" "$HERE/uninstall.sh" "$MOD/"

# 附带 librenderengine.so 的情形：有些固件的拉伸着色器在那个库里
for extra in "$@"; do
  name=$(basename "$extra")
  echo "-- 附加 $name"
  python3 "$HERE/tools/sf_patch.py" --stock "$extra" --out "$MOD/lib"
  mv "$MOD/lib/$name" "$MOD/$name" 2>/dev/null || true
done

echo "-- 打包"
ZIP="$OUT/hypermotion_sf.zip"
rm -f "$ZIP"
(cd "$MOD" && zip -qr -0 "$ZIP" .)

echo
echo "完成：$ZIP"
echo "安装：adb push \"$ZIP\" /data/local/tmp/ && adb shell su -c 'ksud module install /data/local/tmp/hypermotion_sf.zip'"
echo "重启生效；日志 /data/adb/hypermotion_sf/log"
echo
echo "注意：系统更新（OTA）后这份补丁必然失配，post-fs-data.sh 会自动退回原厂并写日志，"
echo "      必须用新的 surfaceflinger 重新 build 一次。"
