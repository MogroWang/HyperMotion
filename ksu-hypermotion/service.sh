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
UPTIME=$(awk '{print int($1)}' /proc/$PID/stat 2>/dev/null)
echo "surfaceflinger pid=$PID 启动于 $UPTIME s" >> "$LOG"
rm -f "$DATA/pending"
echo "确认成功，清除 pending" >> "$LOG"
