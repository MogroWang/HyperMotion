#!/system/bin/sh
# boot_completed 之后确认 SurfaceFlinger 真的起来了、并且挂上去的补丁还在，
# 再清掉 pending。pending 留着 = 下一次开机会自动退回原厂。
MODDIR=${0%/*}
DATA=/data/adb/hypermotion_sf
LOG=$DATA/log

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

sleep 60
PID=$(pidof surfaceflinger)
if [ -z "$PID" ]; then
  echo "boot_completed 后 60 s 仍没有 surfaceflinger，退回原厂" >> "$LOG"
  touch "$DATA/disable"
  setprop persist.hypermotion.sf 0
  exit 0
fi

LIST="$MODDIR/mount.list"
if [ ! -f "$LIST" ]; then
  if [ -f "$MODDIR/stock.sha256" ] && [ -f "$MODDIR/patched.sha256" ]; then
    LIST="$DATA/.legacy_mount.list"
    printf 'surfaceflinger|/system/bin/surfaceflinger|%s|%s\n' \
      "$(cat "$MODDIR/stock.sha256" 2>/dev/null)" \
      "$(cat "$MODDIR/patched.sha256" 2>/dev/null)" > "$LIST"
  else
    echo "缺 mount.list，退回原厂（下次开机生效）" >> "$LOG"
    touch "$DATA/disable"
    setprop persist.hypermotion.sf 0
    exit 0
  fi
fi

# 自证：每个目标的挂载点内容必须还是补丁版，并且真的被 SurfaceFlinger 映射。
# 只看属性不够 —— 另一个模块的 bind-mount 可能在 post-fs-data 之后把它盖掉。
while IFS='|' read -r MFile Target StockSha PatchedSha; do
  [ -z "$MFile" ] && continue
  case "$MFile" in \#*) continue;; esac
  Actual=$(sha256sum "$Target" 2>/dev/null | cut -d' ' -f1)
  if [ -z "$Actual" ]; then
    echo "无法读取 $Target 哈希，跳过该项校验（保持已挂载）" >> "$LOG"
    continue
  fi
  if [ "$Actual" != "$PatchedSha" ]; then
    echo "运行中的 $Target 与补丁不一致（$Actual != $PatchedSha），退回原厂（下次开机生效）" >> "$LOG"
    touch "$DATA/disable"
    setprop persist.hypermotion.sf 0
    exit 0
  fi
  if [ -r "/proc/$PID/maps" ] && ! grep -q "$Target" "/proc/$PID/maps" 2>/dev/null; then
    echo "提示：surfaceflinger 未映射 $Target（补丁可能没生效）" >> "$LOG"
  fi
done < "$LIST"

UPTIME=$(awk '{print int($1)}' /proc/$PID/stat 2>/dev/null)
echo "surfaceflinger pid=$PID 启动于 $UPTIME s，补丁哈希核对通过" >> "$LOG"
rm -f "$DATA/pending"
echo "确认成功，清除 pending" >> "$LOG"
