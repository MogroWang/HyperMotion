#!/usr/bin/env python3
"""版本号的解析、versionCode 计算与发布类型判定 —— 构建脚本与 CI 共用这一份。

规则（与 apk/version.properties 的注释一致）：

    x.y.z            正式版
    x.y.z-beta.N     预发布

versionCode 用最常见的紧凑写法：

    code = major * 10000 + minor * 100 + patch

1.0.0 → 10000，1.0.1 → 10001，1.2.10 → 10210，2.0.0 → 20000。

预发布与同号正式版**共用同一个 code**：Android 只拒绝「降级」，相同 code 的覆盖安装是允许的。
于是 1.0.0-beta.2 → 1.0.0 可以直接装，不需要卸载；代价是 beta 之间也用同一个 code，
对 sideload 分发的模块没有影响（应用商店才要求严格递增）。

用法：
    tools/version.py name              # 1.0.0-beta.1
    tools/version.py code [版本]        # 999951
    tools/version.py kind [版本]        # prerelease / release
    tools/version.py tag  [版本]        # v1.0.0-beta.1
    tools/version.py notes [版本]       # CHANGELOG 里该版本的小节（markdown）
    tools/version.py selftest
"""

import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
VERSION_FILE = os.path.join(ROOT, "apk", "version.properties")
CHANGELOG = os.path.join(ROOT, "CHANGELOG.md")

PATTERN = re.compile(r"^(\d+)\.(\d+)\.(\d+)(?:-beta\.(\d+))?$")


def parse(name):
    """→ (major, minor, patch, beta 或 None)；格式不对抛 ValueError。"""
    m = PATTERN.match((name or "").strip().lstrip("vV"))
    if not m:
        raise ValueError("版本号格式不对：%r（要 x.y.z 或 x.y.z-beta.N）" % name)
    major, minor, patch = int(m.group(1)), int(m.group(2)), int(m.group(3))
    beta = int(m.group(4)) if m.group(4) else None
    if beta is not None and not (1 <= beta <= 49):
        raise ValueError("beta 序号要在 1..49 之间：%r" % name)
    return major, minor, patch, beta


def code(name):
    major, minor, patch, _beta = parse(name)
    return major * 10000 + minor * 100 + patch


def kind(name):
    return "release" if parse(name)[3] is None else "prerelease"


def tag(name):
    return "v" + name.strip().lstrip("vV")


def read_version():
    """读 apk/version.properties 里的 version= 一行。"""
    with open(VERSION_FILE, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            if k.strip() == "version":
                return v.strip()
    raise SystemExit("apk/version.properties 里没有 version= 这一行")


def notes(name):
    """从 CHANGELOG.md 取「## <version>」到下一个二级标题之间的内容。"""
    if not os.path.exists(CHANGELOG):
        return ""
    with open(CHANGELOG, "r", encoding="utf-8") as f:
        lines = f.read().splitlines()
    want = name.strip().lstrip("vV")
    out = []
    inside = False
    for line in lines:
        if line.startswith("## "):
            title = line[3:].strip()
            # 允许「## 1.0.0-beta.1 · 2026-12-14」这种带日期的标题。
            # 只按空白与分隔符切，不按 '-' 切 —— 那会把 1.0.0-beta.1 砍成 1.0.0。
            head = re.split(r"[\s·|]+", title)[0].lstrip("vV")
            if inside:
                break
            if head == want:
                inside = True
                continue
        elif inside:
            out.append(line)
    text = "\n".join(out).strip()
    return text if text else "对应 CHANGELOG.md 中 %s 的条目。" % name


def selftest():
    cases = [
        ("1.0.0-beta.1", 10000, "prerelease"),
        ("1.0.0-beta.49", 10000, "prerelease"),
        ("1.0.0", 10000, "release"),
        ("1.0.1", 10001, "release"),
        ("1.2.10", 10210, "release"),
        ("2.0.0-beta.3", 20000, "prerelease"),
        ("2.0.0", 20000, "release"),
    ]
    before = -1
    for name, want, want_kind in cases:
        got = code(name)
        assert got == want, "%s: code %d != %d" % (name, got, want)
        assert kind(name) == want_kind, "%s: kind" % name
        assert got >= before, "%s: code 倒退了" % name
        before = got
    # 同一个版本：beta 与正式版同一个 code（允许覆盖安装）
    assert code("1.2.3-beta.9") == code("1.2.3")
    # 版本之间严格递增
    assert code("1.2.3") > code("1.2.2")
    assert code("1.3.0") > code("1.2.99")
    # 数字要小：1.0.0 就是一万，不是九十九万
    assert code("1.0.0") < 20000
    # 非法输入要被拒绝，而不是悄悄当成 0
    for bad in ["", "1.0", "1.0.0.0", "1.0.0-beta", "1.0.0-beta.0", "1.0.0-beta.50", "x"]:
        try:
            parse(bad)
        except ValueError:
            continue
        raise AssertionError("应当拒绝：%r" % bad)
    print("version.py 自检通过（%d 组）" % (len(cases) + 5))


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    cmd = argv[1]
    if cmd == "selftest":
        selftest()
        return 0
    name = argv[2] if len(argv) > 2 else read_version()
    if cmd == "name":
        print(name)
    elif cmd == "code":
        print(code(name))
    elif cmd == "kind":
        print(kind(name))
    elif cmd == "tag":
        print(tag(name))
    elif cmd == "notes":
        print(notes(name))
    elif cmd == "file":
        print(VERSION_FILE)
    else:
        print(__doc__)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
