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

echo "== 2. 编译并运行断言 =="
find "$HERE" -maxdepth 1 -name 'HostTest.java' -print0 \
  | xargs -0 javac -nowarn -cp "$OUT/core" -d "$OUT/test"
java -cp "$OUT/core:$OUT/test" HostTest

if [ "${1:-}" != "--java" ]; then
  echo
  echo "== 3. Python 参考实现（独立重算文章里的数）=="
  python3 "$HERE/verify_motion.py"
fi
