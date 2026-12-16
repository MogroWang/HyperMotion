#!/usr/bin/env bash
#
# 打一个只对「你手上这台机器的那几份原厂二进制」有效的模块 zip。
# 拉伸着色器可能在 /system/bin/surfaceflinger，也可能在 librenderengine.so / libsurfaceflinger.so：
# 设置页一键安装会自动从 SurfaceFlinger 的进程映射里找出来；手动打包时按下面的路径传进来。
#
#   ./build.sh <原厂二进制> [更多原厂二进制...]
#   ./build.sh                       # 用 adb 拉当前机器的 /system/bin/surfaceflinger
#
# 目标路径：basename 为 surfaceflinger → /system/bin/surfaceflinger；
#           其它 .so → /system/lib64/<basename>（APEX 里的库请用设置页一键安装，它会自动识别真实路径）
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
  INPUTS=("$@")
else
  STOCK="$WORK/surfaceflinger"
  echo "-- 从设备拉取 surfaceflinger（若已挂载补丁版，先 touch disable 再重启）"
  adb pull /system/bin/surfaceflinger "$STOCK" >/dev/null
  INPUTS=("$STOCK")
fi

echo "-- 放入模块脚本"
cp "$HERE/module.prop" "$HERE/customize.sh" "$HERE/post-fs-data.sh" \
   "$HERE/service.sh" "$HERE/uninstall.sh" "$MOD/"

VERSION=$(python3 "$ROOT/tools/version.py" name)
CODE=$(python3 "$ROOT/tools/version.py" code)
sed -e "s/^version=.*/version=$VERSION/" -e "s/^versionCode=.*/versionCode=$CODE/" \
    "$HERE/module.prop" > "$MOD/module.prop"

# 着色器协议版本与着色器指纹：post-fs-data / service 只认协议号相同的模块，不匹配就保持原厂；
# APK 的设置页用 shader.sha256 判断装进去的是不是旧版着色器。
printf '%s\n' "$(python3 "$HERE/tools/sf_patch.py" --protocol)" > "$MOD/proto"
python3 "$HERE/tools/sf_patch.py" --shader-sha > "$MOD/shader.sha256"

: > "$MOD/mount.list"
i=0
for stock in "${INPUTS[@]}"; do
  name=$(basename "$stock")
  if [ "$name" = "surfaceflinger" ]; then
    target=/system/bin/surfaceflinger
  else
    target=/system/lib64/$name
  fi
  echo "-- 打补丁：$stock → $target"
  PATCHED_DIR="$WORK/patched_$i"
  python3 "$HERE/tools/sf_patch.py" --stock "$stock" --out "$PATCHED_DIR" --print-stock
  mfile="${i}_${name}"
  cp "$PATCHED_DIR/surfaceflinger" "$MOD/$mfile"
  if [ "$name" = "surfaceflinger" ]; then
    chmod 755 "$MOD/$mfile"
  else
    chmod 644 "$MOD/$mfile"
  fi
  printf '%s|%s|%s|%s\n' "$mfile" "$target" \
    "$(cat "$PATCHED_DIR/stock.sha256")" "$(cat "$PATCHED_DIR/patched.sha256")" >> "$MOD/mount.list"
  i=$((i + 1))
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
echo "      必须用新的原厂文件重新构建一次；推荐直接用设置页的「一键安装 / 更新补丁」。"
