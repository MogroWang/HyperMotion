#!/system/bin/sh
# 每次开机把打过补丁的合成器 / 图形库挂上去。mount.list 每行：
#   模块内文件|目标路径|原厂 SHA-256|补丁 SHA-256
# 三道保险，任何一道不过就保持原厂：
#   1) 用户关掉了（disable 文件存在）
#   2) 上一次打过补丁的开机没能走完（pending 还在）
#   3) 目标文件的 SHA-256 与生成补丁时记录的原厂不一致（系统更新过）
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

LIST="$MODDIR/mount.list"
if [ ! -f "$LIST" ]; then
  # 兼容旧模块布局：只有 surfaceflinger 与两份 sha 文件
  if [ -f "$MODDIR/stock.sha256" ] && [ -f "$MODDIR/patched.sha256" ]; then
    LIST="$DATA/.legacy_mount.list"
    printf 'surfaceflinger|/system/bin/surfaceflinger|%s|%s\n' \
      "$(cat "$MODDIR/stock.sha256" 2>/dev/null)" \
      "$(cat "$MODDIR/patched.sha256" 2>/dev/null)" > "$LIST"
  else
    echo "缺 mount.list，保持原厂" >> "$LOG"
    exit 0
  fi
fi

# 第一遍：先全部校验，任何一项不匹配都不挂任何东西。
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

if [ -n "$BAD" ]; then
  echo "$BAD；保持原厂" >> "$LOG"
  # 目标暂时不存在可能只是这个阶段还没挂载到，不写 disable，下次开机再试；
  # 哈希不匹配（系统更新过）才禁用，避免一直用旧补丁。
  [ "$MissingTarget" = "1" ] || touch "$DATA/disable"
  exit 0
fi

# /data 是 nosuid，init 从那里 exec surfaceflinger 会被 SELinux 拒（execute_no_trans），
# SF 根本起不来。所以挂载点要 remount 成 suid；要用 toybox 的 mount，busybox 的 remount
# 在 post-fs-data 阶段会失败。
mount -o remount,suid /data 2>>"$LOG"

# 第二遍：逐个 bind mount。目标原本的 SELinux 上下文先记下来，挂载前写到模块文件上，
# 否则新 inode 属于 /data（ksu_file），dlopen / exec 会被拒。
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
  Count=$((Count + 1))
done < "$LIST"

if [ "$Count" -eq 0 ]; then
  echo "mount.list 没有任何目标，保持原厂" >> "$LOG"
  exit 0
fi

touch "$DATA/pending"
setprop persist.hypermotion.sf 1
echo "已挂载补丁版合成器（$Count 个目标）" >> "$LOG"
