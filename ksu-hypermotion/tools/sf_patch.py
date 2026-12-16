#!/usr/bin/env python3
"""
sf_patch.py — 把一段 genie 着色器换进本机的 SurfaceFlinger 二进制。

做法是「按内容找、原地换」：AOSP 的 SurfaceFlinger 把过滚动拉伸的 SkSL 作为字符串字面量编进
可执行文件（新一些的版本可能在 librenderengine.so 里）。这段字符串的特征是它的 uniform 名，
所以这里不认地址、不认偏移，只认那些名字；找不到、找到不止一处、或者新着色器比原字符串还长，
都直接中止，一个字节都不写。

为什么必须这么小心：SurfaceFlinger 起不来等于开不了机。模块侧还有 SHA-256 与 pending 两道
保险（见 post-fs-data.sh），但这里先失败是最好的一道。

用法：
    python3 tools/sf_patch.py --stock surfaceflinger --out patched/  --print-stock
    python3 tools/sf_patch.py --stock surfaceflinger --out patched/
    python3 tools/sf_patch.py --selftest

产物：
    out/surfaceflinger      打过补丁的二进制
    out/stock.sha256 / out/patched.sha256

这是实验性的一步：包里的着色器按 AOSP 的字段语义做了 uniform 映射假设，需要按固件核对
（--print-stock 会把原厂着色器打印出来）。
"""

import argparse
import hashlib
import os
import re
import struct
import sys

# 原厂拉伸着色器一定同时含有这几个名字。少一个就不是我们要找的那段。
ANCHORS = ("uMaxStretchIntensity", "uOverscrollX", "uDistanceStretchedX")

# 着色器协议版本（写在模块目录的 proto 文件里）。运行时只在系统属性等于这个数时才发
# 变形参数；旧版补丁（协议 1）没有 proto 文件、旧运行时只认 1 —— 两边互相拒绝。
PROTOCOL = 2

# 协议 2 的行打包着色器一定会出现的两个记号（core/GeniePacket 的二进制小数打包与
# unpackRow）。没有它们就不是协议 2 的着色器，不能打上「proto 2」的标签。
PROTOCOL_SIG = ("unpackRow(", "4194304")

# 我们的着色器里必须用到的 uniform（换进去之后 SF 才会绑定）。
REQUIRED_UNIFORMS = (
    "uContentTexture", "uScrollX", "uScrollY", "uInterpolationStrength",
    "uMaxStretchIntensity", "uInverseDistanceStretchedY",
    "uDistanceStretchedX",      # genie 标记
    "uDistanceStretchedY",      # 混合函数符号
    "uOverscrollX",
    "uOverscrollY",
    "uDistDiffX",
    "uDistDiffY",
    "uStretchAffectedDistX",    # 圆角半径
    "uStretchAffectedDistY",    # k
    "uInverseDistanceStretchedX",
    "viewportWidth",
    "viewportHeight",
)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def find_strings(blob):
    """所有候选的 (start, end) —— 以 NUL 为界，且同时含有全部 anchor。"""
    out = []
    n = len(blob)
    i = 0
    while i < n:
        if blob[i] == 0:
            i += 1
            continue
        j = blob.find(b"\x00", i)
        if j < 0:
            j = n
        chunk = blob[i:j]
        # SkSL 只有几百字节到几 KB；太长的段落不必看（省时间）。
        if 200 <= len(chunk) <= 65536 and all(a.encode() in chunk for a in ANCHORS):
            out.append((i, j))
        i = j + 1
    return out


def minify(sksl):
    """去掉 // 注释、折叠空白。SkSL 不认块注释，所以只处理行注释。"""
    lines = []
    for line in sksl.splitlines():
        # 小心不要把 "//" 当成注释时误伤字符串：这份着色器里没有字符串字面量。
        cut = line.find("//")
        if cut >= 0:
            line = line[:cut]
        line = line.strip()
        if line:
            lines.append(line)
    return "\n".join(lines) + "\n"


def check_uniforms(sksl):
    missing = [u for u in REQUIRED_UNIFORMS
               if "uniform " + ("shader " if u == "uContentTexture" else "float ") + u + ";" not in sksl]
    return missing


def protocol_problem(sksl):
    """着色器是不是协议 2 的那一份；不是就返回原因（空串 = 没问题）。"""
    lack = [t for t in PROTOCOL_SIG if t not in sksl]
    if lack:
        return ("着色器不是协议 %d 的版本（缺少标记：%s）。旧协议着色器不能配新版运行时 —— "
                "新版会把行打包参数发给它。" % (PROTOCOL, ", ".join(lack)))
    return ""


def patch(stock_path, out_dir, sksl_path, dry_run=False, print_stock=False):
    blob = bytearray(open(stock_path, "rb").read())
    try:
        stock_text = open(sksl_path, encoding="utf-8").read()
    except OSError as e:
        return fail(f"读不到着色器 {sksl_path}: {e}")

    new_text = minify(stock_text)
    missing = check_uniforms(new_text)
    if missing:
        return fail("着色器缺少必需的 uniform：" + ", ".join(missing))
    bad_proto = protocol_problem(new_text)
    if bad_proto:
        return fail(bad_proto)

    hits = find_strings(bytes(blob))
    if not hits:
        return fail("在原厂二进制里找不到拉伸着色器（anchor："
                    + ", ".join(ANCHORS) + "）。\n"
                    "  · 它可能在 librenderengine.so 里 —— 把那个文件也拿来试\n"
                    "  · 也可能这份固件的着色器改名了 —— 用 --print-stock 先看看")
    if len(hits) > 1:
        return fail(f"找到 {len(hits)} 处候选，不知道该换哪一个（拒绝猜）")

    start, end = hits[0]
    old = bytes(blob[start:end])
    capacity = len(old)
    replacement = new_text.encode("utf-8")

    print(f"找到拉伸着色器：偏移 0x{start:x}，长度 {capacity} 字节")
    if print_stock:
        print("---- 原厂着色器 ----")
        print(old.decode("utf-8", "replace"))
        print("---- 结束 ----")

    print(f"新着色器（已去除注释）：{len(replacement)} 字节")
    if len(replacement) > capacity:
        return fail(f"新着色器比原字符串长 {len(replacement) - capacity} 字节，放不下。\n"
                    "  字符串是编进只读段的，不能就地加长；请精简着色器，或改用"
                    "「把文本搬到 LOAD 段尾部零填充区并修正 adrp/add」的做法（见 README）。")

    original = old.decode("utf-8", "replace")
    if (end == len(blob) or check_uniforms(minify(original)) or "main(" not in original
            or "unpackRow(" in original or "12345.0" in original):
        return fail("不是支持的原厂拉伸着色器，可能已有补丁。请先恢复原厂并重启。")

    if dry_run:
        print("dry-run：未写入。")
        return 0

    blob[start:start + len(replacement)] = replacement
    # 剩下的用 NUL 填满：SF 读到第一个 NUL 就停，所以尾部保洁即可。
    for k in range(start + len(replacement), end):
        blob[k] = 0

    os.makedirs(out_dir, exist_ok=True)
    out_path = os.path.join(out_dir, "surfaceflinger")
    with open(out_path, "wb") as f:
        f.write(blob)

    with open(os.path.join(out_dir, "stock.sha256"), "w") as f:
        f.write(sha256(stock_path) + "\n")
    with open(os.path.join(out_dir, "patched.sha256"), "w") as f:
        f.write(sha256(out_path) + "\n")
    with open(os.path.join(out_dir, "proto"), "w") as f:
        f.write("%d\n" % PROTOCOL)
    with open(os.path.join(out_dir, "shader.sha256"), "w") as f:
        f.write(hashlib.sha256(new_text.encode("utf-8")).hexdigest() + "\n")

    print(f"写入 {out_path}")
    print(f"原厂 SHA-256 {sha256(stock_path)}")
    print(f"补丁 SHA-256 {sha256(out_path)}")
    print("\n下一步：把这四个文件放进 zip 的 module/ 里（见 build.sh），"
          "然后 ksud module install。")
    return 0


def fail(msg):
    print("中止：" + msg, file=sys.stderr)
    return 1


# ---------------------------------------------------------------- 自检
def selftest():
    """用一段人造的「原厂着色器」验证找串、边界、长度检查、失败即停。

    注意：这段人造文本<b>不是</b>任何真实固件的样本，只用来验证工具本身的机械部分
    （搜索、NUL 边界、长度上限、唯一性、拒绝写入）。真实固件上能不能成，只能拿真包试。
    """
    fake_stock = """
uniform shader uContentTexture;
uniform float uMaxStretchIntensity;
uniform float uStretchAffectedDistX;
uniform float uStretchAffectedDistY;
uniform float uDistanceStretchedX;
uniform float uDistanceStretchedY;
uniform float uInverseDistanceStretchedX;
uniform float uInverseDistanceStretchedY;
uniform float uDistDiffX;
uniform float uDistDiffY;
uniform float uScrollX;
uniform float uScrollY;
uniform float uOverscrollX;
uniform float uOverscrollY;
uniform float viewportWidth;
uniform float viewportHeight;
uniform float uInterpolationStrength;
half4 main(float2 p) {
  float q = p.x;
  if (uOverscrollX > 0.) { q = uDistanceStretchedX - (1. - p.x); }
  return uContentTexture.eval(float2(q, p.y));
}
""".strip()
    blob = bytearray(b"\x7fELF" + b"\x00" * 64 + fake_stock.encode() + b"\x00" + b"\x00" * 400)
    hits = find_strings(bytes(blob))
    ok = len(hits) == 1

    # 边界：起点应当是那段文本的第一个字节
    if ok:
        start, end = hits[0]
        ok = bytes(blob[start:end]) == fake_stock.encode()

    # 长度上限：换一段明显更长的，必须被拒
    long_sksl = "uniform float uMaxStretchIntensity;\n" + "\n".join(
        [f"// padding {i}" for i in range(400)]) + "\n" + fake_stock
    too_long = len(minify(long_sksl)) > len(fake_stock)

    # 重复候选：两段一样的文本应当被拒
    dup = bytearray(bytes(blob) + fake_stock.encode() + b"\x00")
    dup_hits = len(find_strings(bytes(dup))) > 1

    checks = [
        ("缺少参数声明时拒绝", bool(check_uniforms("half4 main(){}"))),
        ("完整参数通过", not check_uniforms(fake_stock)),
        ("找到唯一一处候选", ok),
        ("边界恰好是整段文本", ok),
        ("超长会被拒", too_long),
        ("重复候选会被拒", dup_hits),
        ("注释被去掉", "//" not in minify("a\n//c\nb")),
        ("折叠后非空", len(minify(fake_stock)) > 100),
        ("旧协议着色器被拒", bool(protocol_problem(fake_stock))),
        ("新协议着色器通过", not protocol_problem("unpackRow( 4194304")),
        ("只带一半签名也过不了", bool(protocol_problem("unpackRow( 1."))),
    ]
    bad = 0
    for name, passed in checks:
        print(f"  [{'ok ' if passed else 'FAIL'}] {name}")
        if not passed:
            bad += 1
    print()
    print("自检全部通过" if bad == 0 else f"{bad} 项失败")
    return 0 if bad == 0 else 1


def main():
    ap = argparse.ArgumentParser(description="把 genie 着色器换进本机 SurfaceFlinger")
    ap.add_argument("--stock", help="原厂 binary（adb pull /system/bin/surfaceflinger）")
    ap.add_argument("--out", default="out", help="输出目录，默认 out/")
    ap.add_argument("--sksl", default=os.path.join(os.path.dirname(__file__),
                                                   "..", "sksl", "sf_genie.sksl"),
                    help="要换进去的着色器")
    ap.add_argument("--dry-run", action="store_true", help="只检查，不写")
    ap.add_argument("--print-stock", action="store_true", help="打印原厂着色器以便核对 uniform 映射")
    ap.add_argument("--selftest", action="store_true", help="验证工具自身的机械部分")
    ap.add_argument("--shader-sha", action="store_true",
                    help="只打印 --sksl（去注释后）的 SHA-256，安装器用它核对是否旧版着色器")
    ap.add_argument("--protocol", action="store_true", help="只打印着色器协议版本号")
    a = ap.parse_args()

    if a.selftest:
        return selftest()
    if a.shader_sha:
        text = open(a.sksl, encoding="utf-8").read()
        bad_proto = protocol_problem(minify(text))
        if bad_proto:
            return fail(bad_proto)
        print(hashlib.sha256(minify(text).encode("utf-8")).hexdigest())
        return 0
    if a.protocol:
        print(PROTOCOL)
        return 0
    if not a.stock:
        ap.error("需要 --stock（或用 --selftest）")
    return patch(a.stock, a.out, a.sksl, a.dry_run, a.print_stock)


if __name__ == "__main__":
    raise SystemExit(main())
