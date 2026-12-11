#!/usr/bin/env bash
#
# 构建 HyperMotion.apk，只用 Android SDK 自带的工具链（aapt2 / d8 / zipalign / apksigner），
# 不依赖 Gradle：模块的依赖只有 android.jar 和几个编译期 Xposed 桩，用不着构建系统。
#
#   ./apk/build.sh               调试签名（仓库里固定的密钥，签名可复现）
#   ./apk/build.sh --release     用 signing/ 下的发布密钥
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
VERSION_NAME="${HYPERMOTION_VERSION:-1.5.1}"
# versionCode 由版本名算出来，算法与 .github/workflows/build.yml 里那段完全一样（1.2.3 → 10203）。
# 以前这里写死 121、CI 算 10201，两边打出来的包 versionCode 差两个数量级 —— 装了 Release 的包
# 再装本地包会被当成降级。签名固定之后这就是唯一还会挡住覆盖安装的东西。
if [ -n "${HYPERMOTION_VERSION_CODE:-}" ]; then
  VERSION_CODE="$HYPERMOTION_VERSION_CODE"
else
  VERSION_CODE=$(printf '%s' "$VERSION_NAME" | awk -F. '{printf "%d%02d%02d", $1, $2, $3}')
fi

# 调试签名的证书指纹（apk/keys/debug-cert.pem）。钉住它，是「签名固定」这件事的守门人：
# 换成别的密钥会直接构建失败，而不是产出一个装不上去（INSTALL_FAILED_UPDATE_INCOMPATIBLE）的包。
DEBUG_CERT_SHA256="1e3a6df5faa3ab3e6addf78176a5679b750d8c4ff00a983a8a713401abdfa671"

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
# 固定时间戳：自己塞进去的那几样（dex 与 META-INF）不带上「今天几点」，同样的源码打出的包逐字节相同。
find "$WORK/dex" -type f -exec touch -t 200001010000 {} + 2>/dev/null || true
(cd "$WORK/dex" && zip -q -X "$UNSIGNED" classes*.dex)
# API 102 的元数据必须落在 APK 根的 META-INF/xposed/ 下：java_init.list 是入口，
# scope.list 是作用域，module.prop 是版本与兼容性。aapt2 不认识它们，只能手动放。
if [ -d "$RES/META-INF" ]; then
  find "$RES/META-INF" -exec touch -t 200001010000 {} + 2>/dev/null || true
  (cd "$RES" && zip -q -X -r "$UNSIGNED" META-INF)
else
  echo "错误：缺 $RES/META-INF/xposed/，模块不会被框架识别" >&2
  exit 1
fi

ALIGNED="$WORK/aligned.apk"
"$ZIPALIGN" -f -p 4 "$UNSIGNED" "$ALIGNED"

SIGNED="$OUT/HyperMotion.apk"
if [ "${1:-}" = "--release" ]; then
  KS="${RELEASE_KEYSTORE:-$ROOT/signing/release.jks}"
  [ -f "$KS" ] || { echo "缺 $KS（见 signing/README.md）" >&2; exit 1; }
  PASS="${KEYSTORE_PASSWORD:-$(cat "$ROOT/signing/password" 2>/dev/null || echo changeme)}"
  ALIAS="${KEY_ALIAS:-hypermotion}"
  "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
    --ks-key-alias "$ALIAS" \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$SIGNED" "$ALIGNED"
  echo "  发布签名（$KS）"
else
  # 调试签名用仓库里那把固定的密钥：换机器、换时间、换 CI 跑出来的包签名都一样，
  # 可以直接覆盖安装。旧版本每次缺 keystore 就现生成一把，于是每次升级都要先卸载。
  #
  # 私钥必须是 DER 编码的 PKCS#8（.pk8）：apksigner 只认这种，喂 PEM 会报
  # 「Not an RSA, EC, or DSA private key」——它按 DER 解析头几个字节，PEM 的
  # -----BEGIN 包装直接让它读不出算法 OID。debug-key.pem 只留着给人看和重新导出。
  KEY="$HERE/keys/debug-key.pk8"
  CERT="$HERE/keys/debug-cert.pem"
  [ -f "$KEY" ] && [ -f "$CERT" ] || {
    echo "缺 $KEY / $CERT —— 调试密钥必须跟着仓库走，否则签名不固定" >&2
    echo "  （重新导出：openssl pkcs8 -topk8 -nocrypt -in debug-key.pem -outform DER -out debug-key.pk8）" >&2
    exit 1
  }
  # 顺手确认 .pk8 就是 .pem 那把钥匙，别哪天有人改了一个忘了改另一个。
  if [ -f "$HERE/keys/debug-key.pem" ]; then
    A=$(openssl pkey -in "$HERE/keys/debug-key.pem" -pubout 2>/dev/null | openssl dgst -sha256 || true)
    B=$(openssl pkey -in "$KEY" -inform DER -pubout 2>/dev/null | openssl dgst -sha256 || true)
    if [ -n "$A" ] && [ -n "$B" ] && [ "$A" != "$B" ]; then
      echo "错误：apk/keys/debug-key.pem 与 debug-key.pk8 不是同一把钥匙" >&2
      exit 1
    fi
  fi
  "$APKSIGNER" sign --key "$KEY" --cert "$CERT" \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$SIGNED" "$ALIGNED"
  echo "  调试签名（apk/keys/debug-cert.pem）"
fi

"$APKSIGNER" verify --print-certs "$SIGNED" | head -4

if [ "${1:-}" != "--release" ]; then
  GOT=$("$APKSIGNER" verify --print-certs "$SIGNED" \
        | awk '/certificate SHA-256 digest/ {print tolower($NF); exit}')
  if [ "$GOT" != "$DEBUG_CERT_SHA256" ]; then
    echo "错误：调试签名指纹与钉住的不一致" >&2
    echo "  期望 $DEBUG_CERT_SHA256" >&2
    echo "  实际 $GOT" >&2
    echo "  换了密钥就要同时更新 apk/build.sh 里的 DEBUG_CERT_SHA256 —— 否则装不上旧版本。" >&2
    exit 1
  fi
  echo "  指纹已核对：$GOT"
fi

SIZE=$(du -h "$SIGNED" | cut -f1)
echo
echo "完成：${SIGNED}（${SIZE}）"
echo "装：adb install -r \"$SIGNED\""
echo "校验：$AAPT2 dump badging \"$SIGNED\" | head -3"
