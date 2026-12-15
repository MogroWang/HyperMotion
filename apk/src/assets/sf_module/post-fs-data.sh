#!/system/bin/sh
# 每次开机把打过补丁的 SurfaceFlinger 挂上去。三道保险，任何一道不过就保持原厂：
#   1) 用户关掉了（disable 文件存在）
#   2) 上一次打过补丁的开机没能走完（pending 还在）
#   3) SHA-256 与构建时依据的不一致（系统更新过）
MODDIR=${0%/*}
DATA=/data/adb/hypermotion_sf
LOG=$DATA/log
mkdir -p "$DATA"
echo "--- $(date) post-fs-data ---" >> "$LOG"

# HyperMotion.apk 靠这个属性判断「合成器确实打过补丁」。先置 0，只有真的挂载成功才置 1 ——
# 在原厂合成器上写 setStretchEffect 只会被当成过滚动拉伸，形状会走样，不如不写。
setprop persist.hypermotion.sf 0

[ -f "$DATA/disable" ] && { echo "disabled" >> "$LOG"; exit 0; }

if [ -f "$DATA/pending" ]; then
  echo "上一次打过补丁的开机没有走完，本次保持原厂" >> "$LOG"
  touch "$DATA/disable"
  exit 0
fi

STOCK_SHA=$(cat "$MODDIR/stock.sha256" 2>/dev/null)
[ -z "$STOCK_SHA" ] && { echo "缺 stock.sha256" >> "$LOG"; exit 0; }

SF=/system/bin/surfaceflinger
ACTUAL=$(sha256sum "$SF" | cut -d' ' -f1)
if [ "$ACTUAL" != "$STOCK_SHA" ]; then
  echo "SHA 不匹配：$ACTUAL != $STOCK_SHA（系统更新过？）" >> "$LOG"
  touch "$DATA/disable"
  exit 0
fi

# /data 是 nosuid，init 从那里 exec surfaceflinger 会被 SELinux 拒（execute_no_trans），
# SF 根本起不来。所以挂载点要 remount 成 suid；要用 toybox 的 mount，busybox 的 remount 在
# post-fs-data 阶段会失败。
mount -o remount,suid /data 2>>"$LOG"

# 只覆盖文件本身，保留原厂的 SELinux 上下文（mount --bind 不改 label）。
mount --bind "$MODDIR/surfaceflinger" "$SF" 2>>"$LOG"
if [ $? -ne 0 ]; then
  echo "bind mount 失败，保持原厂" >> "$LOG"
  exit 0
fi

# 挂载后立刻回读：/system/bin/surfaceflinger 的字节必须就是 patched.sha256。
# 防止另一份模块的 bind-mount 盖在后面、或挂载点没生效时误把 persist.hypermotion.sf 置 1。
PATCHED_SHA=$(cat "$MODDIR/patched.sha256" 2>/dev/null)
MOUNTED_SHA=$(sha256sum "$SF" | cut -d' ' -f1)
if [ -z "$PATCHED_SHA" ] || [ "$MOUNTED_SHA" != "$PATCHED_SHA" ]; then
  echo "挂载后校验不一致：$MOUNTED_SHA != $PATCHED_SHA，撤销挂载并保持原厂" >> "$LOG"
  umount "$SF" 2>>"$LOG"
  touch "$DATA/disable"
  exit 0
fi

chcon u:object_r:surfaceflinger_exec:s0 "$SF" 2>/dev/null

touch "$DATA/pending"
setprop persist.hypermotion.sf 1
echo "已挂载补丁版 SurfaceFlinger（SHA $MOUNTED_SHA 核对通过）" >> "$LOG"
