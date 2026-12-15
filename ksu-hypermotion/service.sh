#!/system/bin/sh
# boot_completed 之后确认 SurfaceFlinger 真的起来了、并且就是我们挂上去的那一份，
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
# 自证：运行中的 surfaceflinger（/proc/<pid>/exe）必须就是 patched.sha256 对应的那份。
# 只看属性不够 —— 另一个模块的 bind-mount 可能在 post-fs-data 之后把它盖掉。
PATCHED_SHA=$(cat "$MODDIR/patched.sha256" 2>/dev/null)
if [ -z "$PATCHED_SHA" ]; then
  echo "缺 patched.sha256，退回原厂（下次开机生效）" >> "$LOG"
  touch "$DATA/disable"
  setprop persist.hypermotion.sf 0
  exit 0
fi
ACTUAL_SHA=$(sha256sum "/proc/$PID/exe" 2>/dev/null | cut -d' ' -f1)
if [ -z "$ACTUAL_SHA" ]; then
  # 个别内核/域下 /proc/<pid>/exe 读不到：退到挂载点本身，至少核对现在挂的是不是补丁版。
  ACTUAL_SHA=$(sha256sum /system/bin/surfaceflinger 2>/dev/null | cut -d' ' -f1)
  echo "读不到 /proc/$PID/exe，改用 /system/bin/surfaceflinger 校验（$ACTUAL_SHA）" >> "$LOG"
fi
if [ -n "$ACTUAL_SHA" ] && [ "$ACTUAL_SHA" != "$PATCHED_SHA" ]; then
  echo "运行中的 surfaceflinger 与补丁不一致（$ACTUAL_SHA != $PATCHED_SHA），退回原厂（下次开机生效）" >> "$LOG"
  touch "$DATA/disable"
  setprop persist.hypermotion.sf 0
  exit 0
fi
if [ -z "$ACTUAL_SHA" ]; then
  echo "无法读取 surfaceflinger 哈希，跳过本次校验（保持已挂载）" >> "$LOG"
else
  echo "surfaceflinger 哈希 $ACTUAL_SHA 核对通过" >> "$LOG"
fi
UPTIME=$(awk '{print int($1)}' /proc/$PID/stat 2>/dev/null)
echo "surfaceflinger pid=$PID 启动于 $UPTIME s" >> "$LOG"
rm -f "$DATA/pending"
echo "确认成功，清除 pending" >> "$LOG"
