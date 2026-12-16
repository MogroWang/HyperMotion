#!/system/bin/sh
# 开机后确认 SurfaceFlinger 真的起来了、而且它映射（加载）的确实是挂上去的补丁版，
# 才把「变形着色器已激活」写进属性 persist.hypermotion.sf = PROTO（协议版本号）。
#
# 为什么不能像旧版那样只看「目标路径的 SHA」：挂载点在，SHA 当然等于补丁版 —— 那只证明
# 挂载还在，不证明 SurfaceFlinger 用的是它（它可能起在挂载之前、或用的是另一个被别的模块
# 盖住的文件、或根本没映射这个库）。旧版还只用 grep 看一眼路径就当作通过，那是假的验证。
# 现在要同时成立才激活：
#   0) 这一次开机确实挂载并通过了 CLI 校验（$DATA/staged == PROTO），mount.list 至少一项；
#   1) 目标的字节仍是补丁版 SHA（挂载没被别的模块盖掉）；
#   2) /proc/<pid>/maps 里有一行：设备号 + inode 等于「目标路径挂载后的 inode」，
#      路径是目标路径或模块里的源文件路径（bind 挂载下 maps 可能报源路径）。
# 任何一项不过就不激活（属性 0，退回原厂并写 disable）。
#
# 属性值就是协议版本号：PROTO=2 是当前的行打包协议。旧版补丁只会写 1，新版 APK 见到 1
# 会拒绝发变形参数（安全降级），旧版 APK 见到 2 也不会发（它只认 1）。
MODDIR=${0%/*}
DATA=/data/adb/hypermotion_sf
LOG=$DATA/log
PROTO=2

log() { echo "$*" >> "$LOG"; }
revoke() {
  # 退回原厂：本次开机已经挂着的补丁在重启前还在，但属性置 0 让 APK 立刻停止发变形参数；
  # disable 保证下次开机不再挂载。
  log "$*"
  touch "$DATA/disable"
  rm -f "$DATA/staged"
  setprop persist.hypermotion.sf 0
  exit 0
}

log "--- $(date) service ---"

if [ -f "$DATA/disable" ]; then
  setprop persist.hypermotion.sf 0
  exit 0
fi

LIST="$MODDIR/mount.list"
if [ ! -s "$LIST" ]; then
  revoke "service：缺 mount.list，不激活（保持/退回原厂）"
fi

# 模块里的协议必须还是 PROTO（安装器写入；旧协议补丁 = 没有 proto 或值不同）。
MODPROTO=$(cat "$MODDIR/proto" 2>/dev/null | tr -d ' \r\n')
if [ "$MODPROTO" != "$PROTO" ]; then
  revoke "service：模块协议不是 ${PROTO}（读到 '${MODPROTO}'），不激活"
fi

# 这一次开机的挂载必须先通过 post-fs-data 的全部校验（它写的 staged）。
STAGED=$(cat "$DATA/staged" 2>/dev/null | tr -d ' \r\n')
if [ "$STAGED" != "$PROTO" ]; then
  log "service：staged 不是 ${PROTO}（读到 '${STAGED}'）—— 这次开机没有成功挂载，保持原厂、不激活"
  setprop persist.hypermotion.sf 0
  exit 0
fi

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

# 等 SurfaceFlinger 起来（最多 60 s）。
PID=""
WAIT=0
while [ "$WAIT" -lt 30 ]; do
  PID=$(pidof surfaceflinger 2>/dev/null | awk '{print $1}')
  [ -n "$PID" ] && break
  sleep 2
  WAIT=$((WAIT + 1))
done
if [ -z "$PID" ]; then
  revoke "boot_completed 后 60 s 仍没有 surfaceflinger，退回原厂"
fi

# 给系统一点时间把动画 / 别的开机任务跑完，再读一次 pid（期间 SF 可能被重启过）。
sleep 60
PID=$(pidof surfaceflinger 2>/dev/null | awk '{print $1}')
if [ -z "$PID" ]; then
  revoke "60 s 后 surfaceflinger 不在了（可能起不来），退回原厂"
fi
# 休眠 60 s 期间用户可能卸载了（disable 被写）或模块被换掉：激活前再看一眼。
if [ -f "$DATA/disable" ]; then
  setprop persist.hypermotion.sf 0
  exit 0
fi
if [ "$(cat "$DATA/staged" 2>/dev/null | tr -d ' \r\n')" != "$PROTO" ]; then
  setprop persist.hypermotion.sf 0
  exit 0
fi
MAPS="/proc/$PID/maps"
if [ ! -r "$MAPS" ]; then
  revoke "读不到 $MAPS，无法确认补丁真的被映射，不激活"
fi

Verified=0
while IFS='|' read -r MFile Target StockSha PatchedSha; do
  [ -z "$MFile" ] && continue
  case "$MFile" in \#*) continue;; esac
  Src="$MODDIR/$MFile"
  # 1) 目标字节仍是补丁版（挂载没被别的模块盖掉）
  Actual=$(sha256sum "$Target" 2>/dev/null | cut -d' ' -f1)
  if [ "$Actual" != "$PatchedSha" ]; then
    revoke "运行中的 $Target 与补丁不一致（$Actual != $PatchedSha），退回原厂（下次开机生效）"
  fi
  # 2) SurfaceFlinger 映射的必须是这一份 inode（不是原厂的、也不是被别的挂载盖掉的）。
  Inode=$(stat -c %i "$Target" 2>/dev/null)
  if [ -z "$Inode" ]; then
    revoke "stat $Target 拿不到 inode，无法确认映射，不激活"
  fi
  # 设备号：/proc/self/mountinfo 里源文件所在挂载的 major:minor（十进制），转成 maps 的十六进制写法。
  Dev=$(awk -v p="$Src" 'BEGIN { best = -1 } { m = $5 } index(p, m) == 1 && (length(p) == length(m) || substr(p, length(m) + 1, 1) == "/") && length(m) > best { best = length(m); last = $3 } END { if (last != "") { split(last, a, ":"); printf "%02x:%02x", a[1] + 0, a[2] + 0 } }' /proc/self/mountinfo 2>/dev/null)
  if [ -z "$Dev" ]; then
    revoke "读不到 $Src 的设备号（/proc/self/mountinfo），无法确认映射，不激活"
  fi
  # bind 挂载下 maps 报的路径可能是目标路径，也可能是模块里的源路径：两个都认，但设备号与 inode
  # 必须是挂载后的那一份。路径只作白名单，不作证据。
  if ! awk -v t="$Target" -v s="$Src" -v ino="$Inode" -v dev="$Dev" \
      '$4 == dev && $5 == ino && ($6 == t || $6 == s) { found = 1 } END { exit found ? 0 : 1 }' "$MAPS"; then
    revoke "surfaceflinger(pid=$PID) 没有映射补丁版 $Target（$Dev inode $Inode），退回原厂（下次开机生效）"
  fi
  Verified=$((Verified + 1))
done < "$LIST"

if [ "$Verified" -lt 1 ]; then
  revoke "mount.list 里没有任何一条通过映射校验，不激活"
fi

# 最后一次确认没被卸载 / 禁用，然后激活。属性值 = 协议版本号。
if [ -f "$DATA/disable" ]; then
  setprop persist.hypermotion.sf 0
  exit 0
fi
[ "$(pidof surfaceflinger | awk '{print $1}')" = "$PID" ] || revoke "校验期间合成器已重启"
setprop sys.hypermotion.sf "$PROTO" && setprop persist.hypermotion.sf "$PROTO" || revoke "激活属性写入失败"
[ "$(getprop sys.hypermotion.sf)" = "$PROTO" ] && [ "$(getprop persist.hypermotion.sf)" = "$PROTO" ] || revoke "激活属性回读失败"
rm -f "$DATA/staged"
log "确认：surfaceflinger pid=$PID映射校验通过（$Verified 项，设备号+inode 一致），已激活协议 ${PROTO}"
rm -f "$DATA/pending"
log "确认成功，清除 pending"
