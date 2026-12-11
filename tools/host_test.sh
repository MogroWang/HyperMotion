#!/usr/bin/env bash
#
# 不碰手机的测试：纯 Java 引擎在主机 JVM 上跑断言，外加一份独立的 Python 参考实现。
#
#   ./tools/host_test.sh            两边都跑
#   ./tools/host_test.sh --java     只跑 Java
#
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
OUT="$ROOT/out/host_test"

rm -rf "$OUT"
mkdir -p "$OUT/core" "$OUT/test"

echo "== 1. 编译 core（纯 Java，无 Android 依赖）=="
find "$ROOT/apk/src/java/io/github/mogrowang/hypermotion/core" -name '*.java' -print0 \
  | xargs -0 javac -nowarn --release 8 -d "$OUT/core"

# 运行时里有三件同样不碰 Android 的东西，放进主机测试：
#   rt/WritePoints  事务写入点的分类表 —— 漏掉一个重载就是「开了没效果」；
#   rt/Reentry      三参 setMatrix 转发出来的调用不能算第二次；
#   ui/RootShell    root 命令：超时必须是真的，结果按标记回传。
# 守卫：它们一旦引用了 Android，就不该再出现在这里。
EXTRA=(
  "rt/WritePoints.java"
  "rt/Reentry.java"
  "ui/RootShell.java"
)
for f in "${EXTRA[@]}"; do
  p="$ROOT/apk/src/java/io/github/mogrowang/hypermotion/$f"
  if grep -q '^import android' "$p"; then
    echo "错误：$f 引用了 Android，不该进主机测试" >&2
    exit 1
  fi
done
javac -nowarn --release 8 -d "$OUT/core" \
  "${EXTRA[@]/#/$ROOT/apk/src/java/io/github/mogrowang/hypermotion/}"

echo "== 2. 编译并运行断言 =="
# fakes 包里是假的事务类型（必须叫 SurfaceControl / Matrix / Rect，分类表按简单名匹配）。
javac -nowarn -cp "$OUT/core" -d "$OUT/test" "$HERE/HostTest.java" "$HERE"/fakes/*.java
java -cp "$OUT/core:$OUT/test" HostTest

if [ "${1:-}" != "--java" ]; then
  echo
  echo "== 3. Python 参考实现（独立重算文章里的数）=="
  python3 "$HERE/verify_motion.py"
fi
