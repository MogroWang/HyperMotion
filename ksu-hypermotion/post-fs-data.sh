#!/system/bin/sh
# 每次开机把打过补丁的合成器 / 图形库挂上去。mount.list 每行：
#   模块内文件|目标路径|原厂 SHA-256|补丁 SHA-256
#
# 协议版本（着色器协议的版本号，写在模块目录的 proto 文件里，也写在下面的 PROTO 里）：
#   PROTO=2  ← 现在这一版（核心 GeniePacket 的行打包协议，见 core/GeniePacket 与 sksl/sf_genie.sksl）
#   旧版（没有 proto 文件）= 协议 1，本脚本拒绝挂载。
#
# 三道保险，任何一道不过就保持原厂：
#   1) 用户关掉了（disable 文件存在）
#   2) 上一次打过补丁的开机没能走完（pending 还在）
#   3) 目标文件的 SHA-256 与生成补丁时记录的原厂不一致（系统更新过）
#
# 本脚本绝不打开「补丁已激活」属性（persist.hypermotion.sf）：挂载成功只是第一步，要等
# service.sh 确认运行中的 SurfaceFlinger 真的映射了这份补丁版、而且协议版本对得上，才由它
# 把属性置成 PROTO。所以中途任何一步没发生，属性都是 0，APK 就不发变形参数（安全降级）。
MODDIR=${0%/*}
DATA=/data/adb/hypermotion_sf
LOG=$DATA/log
PROTO=2

mkdir -p "$DATA"
echo "--- $(date) post-fs-data ---" >> "$LOG"

# 每次开机先撤销激活：属性只有「被 service.sh 实测确认」之后才会被置成 PROTO。
setprop sys.hypermotion.sf 0
setprop persist.hypermotion.sf 0
rm -f "$DATA/staged"

[ -f "$DATA/disable" ] && { echo "disabled" >> "$LOG"; exit 0; }

if [ -f "$DATA/pending" ]; then
  echo "上一次打过补丁的开机没有走完，本次保持原厂" >> "$LOG"
  touch "$DATA/disable"
  exit 0
fi

LIST="$MODDIR/mount.list"
if [ ! -f "$LIST" ] || [ ! -s "$LIST" ]; then
  echo "缺 mount.list（或为空），保持原厂" >> "$LOG"
  exit 0
fi

# 协议必须对得上：proto 文件由安装器写入。没有 proto、或值不是 PROTO —— 说明这是旧协议
# （协议 1）的补丁，装进来的着色器只认旧的编码，新运行时会把行打包参数发给它，必须拒绝。
MODPROTO=$(cat "$MODDIR/proto" 2>/dev/null | tr -d ' \r\n')
if [ "$MODPROTO" != "$PROTO" ]; then
  echo "模块着色器协议不是 ${PROTO}（proto 读到 '${MODPROTO}'）：旧协议补丁，保持原厂" >> "$LOG"
  touch "$DATA/disable"
  exit 0
fi
if [ ! -s "$MODDIR/shader.sha256" ]; then
  echo "模块缺 shader.sha256（安装不完整），保持原厂" >> "$LOG"
  touch "$DATA/disable"
  exit 0
fi

# 第一遍：先全部校验，任何一项不匹配都不挂任何东西。
# 顺带查 mount.list 里有没有重复的目标路径（重复时后一条会盖掉前一条的账）。
CHK="$DATA/.mount_check.tmp"
: > "$CHK"
BAD=""
MissingTarget=0
while IFS='|' read -r MFile Target StockSha PatchedSha; do
  [ -z "$MFile" ] && continue
  case "$MFile" in \#*) continue;; esac
  Src="$MODDIR/$MFile"
  if [ ! -f "$Src" ]; then
    BAD="缺模块文件 $Src"
    break
  fi
  case "$Target" in
    /*) ;;
    *) BAD="mount.list 的目标路径不是绝对路径：$Target"; break;;
  esac
  echo "$Target" >> "$CHK"
  if [ ! -f "$Target" ]; then
    BAD="目标不存在：$Target（挂载点还没就绪或路径不对）"
    MissingTarget=1
    break
  fi
  Actual=$(sha256sum "$Target" | cut -d' ' -f1)
  if [ "$Actual" != "$StockSha" ]; then
    BAD="$Target 的 SHA 不匹配：$Actual != $StockSha（系统更新过？）"
    break
  fi
  SrcSha=$(sha256sum "$Src" | cut -d' ' -f1)
  if [ "$SrcSha" != "$PatchedSha" ]; then
    BAD="模块内 $MFile 的 SHA 不匹配：$SrcSha != $PatchedSha"
    break
  fi
done < "$LIST"

DUP=""
if [ -z "$BAD" ]; then
  DUP=$(sort "$CHK" | uniq -d | head -1)
  [ -n "$DUP" ] && BAD="mount.list 里同一个目标出现了多次：$DUP"
fi
rm -f "$CHK"

if [ -n "$BAD" ]; then
  echo "$BAD；保持原厂" >> "$LOG"
  # 目标暂时不存在可能只是这个阶段还没挂载到，不写 disable，下次开机再试；
  # 哈希不匹配（系统更新过）才禁用，避免一直用旧补丁。
  [ "$MissingTarget" = "1" ] || touch "$DATA/disable"
  exit 0
fi

# 第二遍：逐个 bind mount。目标原本的 SELinux 上下文先记下来，挂载前写到模块文件上，
# 否则新 inode 属于 /data（ksu_file），dlopen / exec 会被拒。
#
# /data 是 nosuid：从那里 exec surfaceflinger 会被内核拒（noexec/suid + capabilities）。
# 不能整盘 remount /data（那会把全系统 /data 的 nosuid 去掉，太宽）—— 只对这一个 bind 挂载
# 单独去掉 nosuid，并在 /proc/self/mounts 里确认生效；做不到就撤销挂载、保持原厂。
# 共享库（.so）走 dlopen，不受 nosuid 影响，不需要这一步。
Mounted=""
Count=0
while IFS='|' read -r MFile Target StockSha PatchedSha; do
  [ -z "$MFile" ] && continue
  case "$MFile" in \#*) continue;; esac
  Src="$MODDIR/$MFile"
  Ctx=$(ls -Z "$Target" 2>/dev/null | tr ' ' '\n' | grep '^u:object_r:' | head -1)
  case "$Ctx" in
    u:object_r:*) chcon "$Ctx" "$Src" 2>/dev/null ;;
    *)
      case "$Target" in
        */surfaceflinger) chcon u:object_r:surfaceflinger_exec:s0 "$Src" 2>/dev/null ;;
        *) chcon u:object_r:system_lib_file:s0 "$Src" 2>/dev/null ;;
      esac ;;
  esac
  if ! mount --bind "$Src" "$Target" 2>>"$LOG"; then
    echo "bind mount 失败：$Target，保持原厂" >> "$LOG"
    for T in $Mounted; do umount "$T" 2>/dev/null; done
    exit 0
  fi
  Mounted="$Target $Mounted"
  # 挂载后立刻回读：目标字节必须就是 patched SHA，防止挂载没生效或别的模块盖在后面。
  Actual=$(sha256sum "$Target" | cut -d' ' -f1)
  if [ "$Actual" != "$PatchedSha" ]; then
    echo "挂载后校验不一致：$Target $Actual != $PatchedSha，撤销挂载并保持原厂" >> "$LOG"
    for T in $Mounted; do umount "$T" 2>/dev/null; done
    touch "$DATA/disable"
    exit 0
  fi
  # 可执行文件：只把这一条 bind 挂载的 nosuid 去掉（只允许 bind 重挂）。
  case "$Target" in
    */surfaceflinger)
      if mount -o remount,bind,suid "$Target" 2>>"$LOG" && awk -v t="$Target" '$2 == t && $4 !~ /(^|,)nosuid(,|$)/ { ok = 1 } END { exit ok ? 0 : 1 }' /proc/self/mounts; then
        :
      else
        echo "无法只给 $Target 去掉 nosuid（不做整盘 remount），撤销挂载并保持原厂" >> "$LOG"
        for T in $Mounted; do umount "$T" 2>/dev/null; done
        exit 0
      fi
      ;;
  esac
  Count=$((Count + 1))
done < "$LIST"

if [ "$Count" -eq 0 ]; then
  echo "mount.list 没有任何目标，保持原厂" >> "$LOG"
  exit 0
fi

# 挂载通过，但还不激活：写 pending（标记「本次开机挂了补丁」）和 staged（等 service.sh
# 实测确认）。属性保持 0，直到 service.sh 确认 SurfaceFlinger 真的映射了补丁版。
touch "$DATA/pending"
printf '%s\n' "$PROTO" > "$DATA/staged"
echo "已挂载补丁版目标（$Count 个，协议 ${PROTO}），等待 service.sh 映射校验后激活" >> "$LOG"
