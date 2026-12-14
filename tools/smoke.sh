#!/usr/bin/env bash
#
# 在连着 adb 的设备/模拟器上做一次「打开设置页」的冒烟：
#
#   ./tools/smoke.sh
#
# 它会：
#   1. 造一个包名 org.lsposed.manager 的空壳并装上去 —— 验证 <queries> 的包可见性；
#   2. 装 out/HyperMotion.apk，启动设置页；
#   3. 打一份界面文字（uiautomator）、前台 Activity、进程号、崩溃缓冲；
#   4. 截图到 out/smoke.png。
#
# 为什么要这个：本机没有设备时，onCreate 里的异常只能靠真机 logcat 才知道。
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)"
AJAR="$(ls -d "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
ADB="$SDK/platform-tools/adb"
PKG=com.mws.hypermotion

if [ -z "${BT:-}" ] || [ -z "${AJAR:-}" ]; then
  echo "找不到 build-tools / android.jar（SDK=$SDK）" >&2
  exit 1
fi
if ! "$ADB" get-state >/dev/null 2>&1; then
  echo "没有可用的设备（adb devices 是空的）" >&2
  exit 1
fi

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "== 1. 造一个假的管理器包（org.lsposed.manager）=="
# 清单一行写完：aapt2 不关心换行。
printf '%s\n' '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.lsposed.manager"><application android:label="LSPosed (fake)" /></manifest>' \
  > "$TMP/AndroidManifest.xml"
"$BT/aapt2" link -o "$TMP/fake.unsigned.apk" -I "$AJAR" \
  --manifest "$TMP/AndroidManifest.xml" --min-sdk-version 30 --target-sdk-version 35
# 没有 classes.dex 的包会被系统拒装（INSTALL_FAILED_INVALID_APK: code is missing），
# 所以补一个最小的空类进去。
mkdir -p "$TMP/src/org/lsposed/manager" "$TMP/classes" "$TMP/dex"
printf '%s\n' 'package org.lsposed.manager;' 'public class Stub {}' > "$TMP/src/org/lsposed/manager/Stub.java"
javac --release 8 -d "$TMP/classes" "$TMP/src/org/lsposed/manager/Stub.java"
"$BT/d8" --min-api 30 --output "$TMP/dex" "$TMP/classes/org/lsposed/manager/Stub.class"
( cd "$TMP/dex" && zip -q "$TMP/fake.unsigned.apk" classes.dex )
"$BT/zipalign" -f 4 "$TMP/fake.unsigned.apk" "$TMP/fake.aligned.apk"
"$BT/apksigner" sign --key "$ROOT/apk/keys/debug-key.pk8" \
  --cert "$ROOT/apk/keys/debug-cert.pem" --out "$TMP/fake.apk" "$TMP/fake.aligned.apk"
"$ADB" install -r "$TMP/fake.apk" || echo "（假管理器没装上，包可见性这条验不了）"

echo "== 2. 装 HyperMotion 并启动设置页 =="
"$ADB" install -r "$ROOT/out/HyperMotion.apk" || exit 1
"$ADB" logcat -c || true
"$ADB" shell am start -W -n "$PKG/.ui.SettingsActivity" || true
sleep 10

echo "== 3. 界面文字 =="
"$ADB" shell uiautomator dump /sdcard/ui.xml
"$ADB" shell ls -l /sdcard/ui.xml || true
"$ADB" shell cat /sdcard/ui.xml 2>/dev/null | tr '>' '\n' \
  | grep -oE 'text="[^"]*(LSPosed|注入|没找到|运行环境)[^"]*"' | head -8
echo "--- 版本 chip（应当等于 apk/version.properties）---"
"$ADB" shell cat /sdcard/ui.xml 2>/dev/null | tr '>' '\n' | grep -oE 'text="v[0-9][^"]*"' | head -3

echo "== 3a. 设置页截图（看排版，包括手感页顶部的预览）=="
mkdir -p "$ROOT/out"
"$ADB" exec-out screencap -p > "$ROOT/out/smoke-settings.png" 2>/dev/null || true
# 滚到「手感」再看一眼：预览在运行环境下面，首屏通常看不到。
"$ADB" shell input swipe 160 520 160 200 240 || true
sleep 1
"$ADB" exec-out screencap -p > "$ROOT/out/smoke-preview.png" 2>/dev/null || true
"$ADB" shell uiautomator dump /sdcard/ui3.xml >/dev/null 2>&1
"$ADB" shell cat /sdcard/ui3.xml 2>/dev/null | tr '>' '\n' \
  | grep -oE 'text="[^"]*(预览|暂停|循环)[^"]*"' | head -4

echo "== 3b. 切到诊断页 =="
# 从界面树里找「诊断」这一项的真实坐标再点，别赌分辨率（不同 AVD 的导航栏高度不一样）。
XY="$("$ADB" shell cat /sdcard/ui.xml 2>/dev/null | python3 -c "
import re, sys
xml = sys.stdin.read()
m = re.search(r'text=\"诊断\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"', xml)
if m:
    x1, y1, x2, y2 = map(int, m.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
")"
if [ -n "${XY:-}" ]; then
  echo "点「诊断」于 $XY"
  "$ADB" shell input tap $XY || true
  sleep 3
fi
"$ADB" shell uiautomator dump /sdcard/ui2.xml >/dev/null 2>&1
"$ADB" shell cat /sdcard/ui2.xml 2>/dev/null | tr '>' '\n' \
  | grep -oE 'text="[^"]{1,70}"' | head -24
echo "--- 速度读数 ---"
"$ADB" shell cat /sdcard/ui2.xml 2>/dev/null | tr '>' '\n' | grep -oE 'text="[0-9.]+×"' | head -3
# 诊断页的结论文字很长，短行过滤会漏掉，这里单独抓一次。
# 模拟器没有 root，「读日志失败」是预期结果 —— 要确认的是它说「无法判断」，而不是「没有装入」。
echo "--- 诊断结论 ---"
"$ADB" shell cat /sdcard/ui2.xml 2>/dev/null | tr '>' '\n' \
  | grep -oE 'text="[^"]{0,200}(装入|读不到模块日志|读日志失败|写入点|无法判断)[^"]{0,200}"' | head -6
echo "== 3c. 自定义弹窗外观（只开第一层，不确认重启）=="
# 「重启手机」在诊断页；点开后截一张，再按返回关掉 —— 千万别点到确认。
XY2="$("$ADB" shell cat /sdcard/ui2.xml 2>/dev/null | python3 -c "
import re, sys
xml = sys.stdin.read()
m = re.search(r'text=\\"重启手机\\"[^>]*bounds=\\"\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]\\"', xml)
if m:
    x1, y1, x2, y2 = map(int, m.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
")"
if [ -n "${XY2:-}" ]; then
  echo "点「重启手机」于 $XY2"
  "$ADB" shell input tap $XY2 || true
  sleep 1
  "$ADB" exec-out screencap -p > "$ROOT/out/smoke-sheet.png" 2>/dev/null || true
  "$ADB" shell uiautomator dump /sdcard/ui4.xml >/dev/null 2>&1
  "$ADB" shell cat /sdcard/ui4.xml 2>/dev/null | tr '>' '\n' \
    | grep -oE 'text="[^"]*(重启|继续|取消)[^"]*"' | head -5
  "$ADB" shell input keyevent 4 || true
  sleep 1
fi

echo "== 4. 前台 =="
"$ADB" shell dumpsys activity activities 2>/dev/null \
  | grep -iE 'topResumedActivity|mResumedActivity' | head -3

echo "== 5. 进程 =="
"$ADB" shell pidof "$PKG" || echo "NO_PROCESS"

echo "== 6. 崩溃缓冲 =="
"$ADB" logcat -d -b crash -v threadtime

echo "== 7. AndroidRuntime / HyperMotion =="
"$ADB" logcat -d -v threadtime -s AndroidRuntime:E HyperMotion:V ActivityManager:E | tail -40

echo "== 8. 截图 =="
mkdir -p "$ROOT/out"
"$ADB" exec-out screencap -p > "$ROOT/out/smoke.png" 2>/dev/null || true
ls -l "$ROOT/out/smoke.png" 2>/dev/null || echo "（截图没拿到）"
