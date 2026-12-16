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
PKG="$ROOT/apk/src/java/com/mws/hypermotion"

rm -rf "$OUT"
mkdir -p "$OUT/core" "$OUT/test"

echo "== 1. 编译 core（纯 Java，无 Android 依赖）=="
find "$PKG/core" -name '*.java' -print0 | xargs -0 javac -nowarn --release 8 -d "$OUT/core"

# 运行时里有几件同样不碰 Android 的东西，放进主机测试：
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
  p="$PKG/$f"
  if grep -q '^import android' "$p"; then
    echo "错误：$f 引用了 Android，不该进主机测试" >&2
    exit 1
  fi
done
javac -nowarn --release 8 -d "$OUT/core" "${EXTRA[@]/#/$PKG/}"

echo "== 2. 编译并运行断言 =="
# fakes 包里是假的事务类型（必须叫 SurfaceControl / Matrix / Rect，分类表按简单名匹配）。
javac -nowarn -cp "$OUT/core" -d "$OUT/test" "$HERE/HostTest.java" "$HERE"/fakes/*.java
java -cp "$OUT/core:$OUT/test" HostTest
javac -nowarn --release 8 -cp "$OUT/core" -d "$OUT/test" "$HERE/DemoTest.java"
java -ea -cp "$OUT/core:$OUT/test" DemoTest

# Execute production runtime code against a small recording transaction, never packaged.
javac -nowarn --release 8 -cp "$OUT/core" -d "$OUT/test" "$HERE"/runtime_test/*.java \
  "$PKG"/rt/{Sf,Takeover,Additive,LayerWatch}.java
java -ea -cp "$OUT/core:$OUT/test" com.mws.hypermotion.rt.RuntimeTest

if [ "${1:-}" != "--java" ]; then
  echo
  echo "== 3. 版本号：三条路算出同一个 versionCode =="
  python3 "$HERE/version.py" selftest
  for v in 1.0.0-beta.1 1.0.0-beta.8 1.0.0 1.0.1 2.0.0-beta.3 2.0.0; do
    want="$(python3 "$HERE/version.py" code "$v")"
    got="$(HYPERMOTION_VERSION="$v" "$ROOT/apk/build.sh" --version | awk '{print $2}')"
    if [ "$want" != "$got" ]; then
      echo "错误：${v} 的 versionCode 不一致（build.sh=${got}, version.py=${want}）" >&2
      exit 1
    fi
  done
  echo "build.sh 与 version.py 一致（6 组）"

  echo
  echo "== 4. Python 参考实现（独立重算文章里的数）=="
  python3 "$HERE/verify_motion.py"

  echo
  echo "== 5. 作用域：只注入桌面与 system_server =="
  SCOPE_FILE="$ROOT/apk/src/resources/META-INF/xposed/scope.list"
  SCOPE_GOT=$(grep -v '^[[:space:]]*#' "$SCOPE_FILE" | sed '/^[[:space:]]*$/d' | tr -d '\r')
  SCOPE_WANT=$(printf 'com.miui.home\nsystem')
  if [ "$SCOPE_GOT" != "$SCOPE_WANT" ]; then
    echo "错误：scope.list 应为 com.miui.home + system（SystemUI 已移出，别再加回来）" >&2
    exit 1
  fi
  echo "scope.list 正确（com.miui.home / system；SystemUI 已移出）"

  echo
  echo "== 6. APK 一键安装资源与 ksu-hypermotion 源一致 =="
  cmp -s "$ROOT/ksu-hypermotion/sksl/sf_genie.sksl" \
         "$ROOT/apk/src/assets/sf_genie.sksl" || {
    echo "错误：apk/src/assets/sf_genie.sksl 与 ksu-hypermotion/sksl/sf_genie.sksl 不一致" >&2
    echo "      两边是同一份着色器：改一边必须同步另一边（APK 一键安装用 assets）" >&2
    exit 1
  }
  for f in customize.sh post-fs-data.sh service.sh uninstall.sh; do
    cmp -s "$ROOT/ksu-hypermotion/$f" "$ROOT/apk/src/assets/sf_module/$f" || {
      echo "错误：apk/src/assets/sf_module/$f 与 ksu-hypermotion/$f 不一致" >&2
      exit 1
    }
  done
  echo "着色器与 4 个模块脚本一致（APK 一键安装不会装到旧脚本）"
fi
