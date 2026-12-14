#!/usr/bin/env python3
"""版本号的解析、versionCode 计算与发布类型判定 —— 构建脚本与 CI 共用这一份。

规则（与 apk/version.properties 的注释一致）：

    x.y.z            正式版
    x.y.z-beta.N     预发布

versionCode 的写法（每一位都有含义，读出来就是版本）：

    base = major * 10000 + minor * 100 + patch * 10
    code = base + N        （beta.N，N = 1..8）
    code = base + 9        （正式版，最后一位固定 9）

1.0.0-beta.5 → 10005，1.0.0 → 10009，1.0.1 → 10019，2.0.0 → 20009。

这样三件事同时成立：

1. beta 号直接写在末位，版本号一眼能对上（10005 就是 beta.5）；
2. beta 永远小于同号正式版 —— 同一个版本里最后一位留 9 给正式版，能直接覆盖安装；
3. 正式版之间严格递增，1.0.0 < 1.0.1 < 2.0.0。

代价：minor 与 patch 各自只能到 9（patch*10 只占两位）。这对本模块够用；
`selftest` 会拒绝越界的写法，而不是算出一个会跟别的版本撞车的数字。

用法：
    tools/version.py name              # 1.0.0-beta.5
    tools/version.py code [版本]        # 10005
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
    if beta is not None and not (1 <= beta <= 8):
        # 末位只留 1..8：9 留给同号正式版，否则 beta 会顶到正式版的 code 上。
        raise ValueError("beta 序号要在 1..8 之间：%r（末位 9 留给正式版）" % name)
    if minor > 99 or patch > 9:
        raise ValueError("minor 要 ≤ 99、patch 要 ≤ 9：%r（版本号只有五位）" % name)
    return major, minor, patch, beta


def code(name):
    major, minor, patch, beta = parse(name)
    base = major * 10000 + minor * 100 + patch * 10
    return base + (beta if beta is not None else 9)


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
        ("1.0.0-beta.1", 10001, "prerelease"),
        ("1.0.0-beta.5", 10005, "prerelease"),
        ("1.0.0-beta.8", 10008, "prerelease"),
        ("1.0.0", 10009, "release"),
        ("1.0.1", 10019, "release"),
        ("1.2.3", 10239, "release"),
        ("2.0.0-beta.3", 20003, "prerelease"),
        ("2.0.0", 20009, "release"),
    ]
    before = -1
    for name, want, want_kind in cases:
        got = code(name)
        assert got == want, "%s: code %d != %d" % (name, got, want)
        assert kind(name) == want_kind, "%s: kind" % name
        assert got >= before, "%s: code 倒退了" % name
        before = got
    # 同一个版本：beta 严格小于正式版（能直接覆盖安装）
    assert code("1.2.3-beta.8") < code("1.2.3")
    # 版本之间严格递增
    assert code("1.2.3") > code("1.2.2")
    assert code("1.3.0") > code("1.2.9")
    # 版本号一眼能对上：末位就是 beta 号
    assert code("1.0.0-beta.5") == 10005
    # 数字要小：1.0.0 是一万出头，不是九十九万
    assert code("1.0.0") < 20000
    # 非法输入要被拒绝，而不是悄悄当成 0
    for bad in ["", "1.0", "1.0.0.0", "1.0.0-beta", "1.0.0-beta.0", "1.0.0-beta.9",
                "1.0.10", "1.100.0", "x"]:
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
