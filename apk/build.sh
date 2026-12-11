#!/usr/bin/env bash
#
# 构建 HyperMotion.apk，只用 Android SDK 自带的工具链（aapt2 / d8 / zipalign / apksigner），
# 不依赖 Gradle：模块的依赖只有 android.jar 和几个编译期 Xposed 桩，用不着构建系统。
#
#   ./apk/build.sh               调试签名（自动生成 keystore）
#   ./apk/build.sh --release     用 signing/ 下的密钥
#   ANDROID_HOME=/path ./apk/build.sh
#
# 产物：out/HyperMotion.apk
#
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SRC="$HERE/src"
LIBS="$HERE/libs"
LIBX="$LIBS/libxposed-api-102.jar"
RES="$HERE/src/resources"
OUT="$ROOT/out"
WORK="$OUT/build"
MIN_SDK=34
TARGET_SDK=36
# 版本号可被环境变量覆盖，CI 里按 tag 注入（v1.2.3 → 1.2.3）
VERSION_NAME="${HYPERMOTION_VERSION:-1.2.1}"
VERSION_CODE="${HYPERMOTION_VERSION_CODE:-121}"

# ---------------------------------------------------------------- 环境
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [ ! -d "$SDK" ]; then
  echo "找不到 Android SDK，设 ANDROID_HOME 或装到默认位置" >&2
  exit 1
fi
PLATFORM="$SDK/platforms/android-$TARGET_SDK"
[ -d "$PLATFORM" ] || PLATFORM="$(ls -d "$SDK"/platforms/android-* | sort -V | tail -1)"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
AJAR="$PLATFORM/android.jar"
[ -f "$AJAR" ] || { echo "缺 android.jar：$AJAR" >&2; exit 1; }

AAPT2="$BT/aapt2"
D8="$BT/d8"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"

echo "SDK   $SDK"
echo "平台  $PLATFORM"
echo "工具  $BT"

# ---------------------------------------------------------------- 清理
rm -rf "$WORK"
mkdir -p "$WORK/res" "$WORK/gen" "$WORK/classes" "$WORK/dex"

# ---------------------------------------------------------------- 1. 资源
# ---------------------------------------------------------------- 2. 资源
echo "[1/5] aapt2 编译资源"
"$AAPT2" compile --dir "$SRC/res" -o "$WORK/res.zip"

echo "[2/5] aapt2 链接"
"$AAPT2" link \
  -o "$WORK/base.apk" \
  -I "$AJAR" \
  --manifest "$SRC/AndroidManifest.xml" \
  -R "$WORK/res.zip" \
  -A "$SRC/assets" \
  --java "$WORK/gen" \
  --min-sdk-version "$MIN_SDK" \
  --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay

# ---------------------------------------------------------------- 3. Java
echo "[3/5] 编译 Java"
find "$SRC/java" -name '*.java' -print0 > "$WORK/java.list"
# libxposed 的 API 只在编译期需要：运行时由框架提供。
xargs -0 javac -nowarn --release 8 \
  -cp "$AJAR:$LIBX" \
  -d "$WORK/classes" < "$WORK/java.list"

# 防御：框架 API 与框架类绝不能被打进 APK。
if find "$WORK/classes" -path '*io/github/libxposed*' -name '*.class' 2>/dev/null | grep -q .; then
  echo "错误：libxposed API 被编进了 APK（应当是 compileOnly）" >&2
  exit 1
fi

# ---------------------------------------------------------------- 4. dex
echo "[4/5] d8"
find "$WORK/classes" -name '*.class' -print0 > "$WORK/class.list"
xargs -0 "$D8" --release --min-api "$MIN_SDK" \
  --lib "$AJAR" --lib "$LIBX" \
  --output "$WORK/dex" < "$WORK/class.list"

# ---------------------------------------------------------------- 5. 打包
echo "[5/5] 打包与签名"
UNSIGNED="$WORK/unsigned.apk"
cp "$WORK/base.apk" "$UNSIGNED"
(cd "$WORK/dex" && zip -q -X "$UNSIGNED" classes*.dex)
# API 102 的元数据必须落在 APK 根的 META-INF/xposed/ 下：java_init.list 是入口，
# scope.list 是作用域，module.prop 是版本与兼容性。aapt2 不认识它们，只能手动放。
if [ -d "$RES/META-INF" ]; then
  (cd "$RES" && zip -q -X -r "$UNSIGNED" META-INF)
else
  echo "错误：缺 $RES/META-INF/xposed/，模块不会被框架识别" >&2
  exit 1
fi
# API 102 的元数据必须落在 APK 根的 META-INF/xposed/ 下：java_init.list 是入口，
# scope.list 是作用域，module.prop 是版本与兼容性。aapt2 不认识它们，只能手动放。
if [ -d "$RES/META-INF" ]; then
  (cd "$RES" && zip -q -X -r "$UNSIGNED" META-INF)
else
  echo "错误：缺 $RES/META-INF/xposed/，模块不会被框架识别" >&2
  exit 1
fi

ALIGNED="$WORK/aligned.apk"
"$ZIPALIGN" -f -p 4 "$UNSIGNED" "$ALIGNED"

mkdir -p "$ROOT/signing"
if [ "${1:-}" = "--release" ]; then
  KS="${RELEASE_KEYSTORE:-$ROOT/signing/release.jks}"
  [ -f "$KS" ] || { echo "缺 $KS（见 signing/README.md）" >&2; exit 1; }
  PASS="${KEYSTORE_PASSWORD:-$(cat "$ROOT/signing/password" 2>/dev/null || echo changeme)}"
  ALIAS="${KEY_ALIAS:-hypermotion}"
else
  KS="$ROOT/signing/debug.jks"
  PASS="android"
  ALIAS="hypermotion"
  if [ ! -f "$KS" ]; then
    echo "  生成调试密钥 $KS"
    keytool -genkeypair -v -keystore "$KS" -storepass "$PASS" -keypass "$PASS" \
      -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=HyperMotion Debug, OU=dev, O=hypermotion, L=NA, ST=NA, C=CN" \
      >/dev/null 2>&1
  fi
fi

SIGNED="$OUT/HyperMotion.apk"
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
  --ks-key-alias "$ALIAS" --out "$SIGNED" "$ALIGNED"

"$APKSIGNER" verify --print-certs "$SIGNED" | head -4

SIZE=$(du -h "$SIGNED" | cut -f1)
echo
echo "完成：${SIGNED}（${SIZE}）"
echo "装：adb install -r \"$SIGNED\""
echo "校验：$AAPT2 dump badging \"$SIGNED\" | head -3"
