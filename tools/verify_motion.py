#!/usr/bin/env python3
"""
verify_motion.py — 独立于 Android 的参考实现，用来核对
《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》
中给出的每一条定量结论，并为 Java 实现提供对照数值。

它不是产品代码：产品代码在 apk/src/java/.../core 下，用纯 Java 写成，
由 tools/host_test.sh 在主机 JVM 上跑同一组断言。这个脚本是第二意见。

用法：
    python3 tools/verify_motion.py          # 全部检查
    python3 tools/verify_motion.py --trace  # 另打印弹簧轨迹
"""

import argparse
import math

# ---------------------------------------------------------------- 常量
# 设计稿：easeOutExpo，500 ms。
EASE_T = 0.500                      # s
EASE_LAMBDA = 10.0 * math.log(2.0) / EASE_T   # r(t) = 2^(-10t/T) = e^(-λt)
T95 = math.log(20.0) / EASE_LAMBDA            # 走完 95% 的时刻

M_OPEN = 0.231
M_CLOSE = 0.45
ROWS = 9
CLOCK_HORIZON = 2.5                 # 运动时钟每帧最多前进 2.5 个帧间隔


def approx(a, b, tol):
    return abs(a - b) <= tol


class Checker:
    def __init__(self):
        self.fails = 0
        self.n = 0

    def check(self, name, cond, detail=""):
        self.n += 1
        if not cond:
            self.fails += 1
        print(f"  [{'ok ' if cond else 'FAIL'}] {name}" + (f"  ({detail})" if detail else ""))

    def near(self, name, got, want, tol):
        ok = approx(got, want, tol) if isinstance(want, float) else got == want
        self.check(name, ok, f"got {got!r}, want {want!r} ±{tol}")

    def report(self):
        print()
        if self.fails:
            print(f"{self.fails}/{self.n} 项检查未通过")
            return 1
        print(f"全部 {self.n} 项检查通过")
        return 0


# ---------------------------------------------------------------- 弹簧
def spring_eval(x0, v0, omega, t, zeta=1.0):
    """临界阻尼（ζ=1）闭式解；ζ≠1 时走一般解，用于对照。

    x(t) = (x0 + (v0 + ω·x0)·t)·e^(-ωt)
    v(t) = (v0 - ω·(v0 + ω·x0)·t)·e^(-ωt)
    """
    if abs(zeta - 1.0) < 1e-9:
        c = v0 + omega * x0
        e = math.exp(-omega * t)
        return e * (x0 + c * t), e * (v0 - omega * c * t)
    if zeta < 1.0:
        a = zeta * omega
        wd = omega * math.sqrt(1.0 - zeta * zeta)
        b = (v0 + a * x0) / wd
        e = math.exp(-a * t)
        return (e * (x0 * math.cos(wd * t) + b * math.sin(wd * t)),
                e * ((b * wd - a * x0) * math.cos(wd * t) - (x0 * wd + a * b) * math.sin(wd * t)))
    a = zeta * omega
    s = omega * math.sqrt(zeta * zeta - 1.0)
    r1, r2 = -a + s, -a - s
    c2 = (v0 - r1 * x0) / (r2 - r1)
    c1 = x0 - c2
    return (c1 * math.exp(r1 * t) + c2 * math.exp(r2 * t),
            c1 * r1 * math.exp(r1 * t) + c2 * r2 * math.exp(r2 * t))


def remaining_ratio(omega, u, t):
    """松手速率为 u=v0/d 时，剩余距离的比例 r_ω(t)=(1+(ω-u)t)e^(-ωt)。"""
    return (1.0 + (omega - u) * t) * math.exp(-omega * t)


def solve_omega(u, t95=T95, iterations=60):
    """解 F(ω)=ln(1+(ω-u)T95) - ω T95 + ln20 = 0，牛顿法。

    F'(ω) = T95/(1+(ω-u)T95) - T95
    u ≥ λ 时取 ω = u：手指速度已超过原曲线初速度，任何更小的 ω 都会过冲。
    返回值另带是否被钳到 u。
    """
    if u >= EASE_LAMBDA:
        return u, True
    omega = max(1.0, EASE_LAMBDA * 1.5)
    for _ in range(iterations):
        f = math.log(1.0 + (omega - u) * t95) - omega * t95 + math.log(20.0)
        df = t95 / (1.0 + (omega - u) * t95) - t95
        if abs(df) < 1e-12:
            break
        step = f / df
        omega -= step
        if abs(step) < 1e-12:
            break
    return max(omega, u), False


def crossing_time(omega, u, frac):
    """r_ω(t) 降至 frac 的时刻（数值二分）。"""
    lo, hi = 0.0, 4.0
    for _ in range(200):
        mid = (lo + hi) / 2
        if remaining_ratio(omega, u, mid) > frac:
            lo = mid
        else:
            hi = mid
    return (lo + hi) / 2


# ---------------------------------------------------------------- 变形几何
def genie_g(icon_y, window_top, window_height):
    """g = clamp(2τ-1, -1, 1)，τ=(y_icon - y_top)/h，负值再乘 0.75。"""
    if window_height <= 0:
        return 0.0
    g = 2.0 * (icon_y - window_top) / window_height - 1.0
    g = max(-1.0, min(1.0, g))
    return g * 0.75 if g < 0 else g


def shape_e(nu, g):
    """e(ν)：g≥0 时 √ν，否则 1-√(1-ν)。"""
    return math.sqrt(nu) if g >= 0 else 1.0 - math.sqrt(1.0 - nu)


def row_factor(g, nu, opening):
    """f(ν) = 1 + mg - 2mg·e(ν)；关闭时远端行限制在 1 以内。"""
    m = M_OPEN if opening else M_CLOSE
    f = 1.0 + m * g - 2.0 * m * g * shape_e(nu, g)
    return f if opening else min(f, 1.0)


def fit_two_rows(values):
    """把 9 行值最小二乘拟合到两行（顶行 a、底行 b），两种混合函数各解一次。

    纯二次型：min_{a,b} Σ (a(1-f_i) + b·f_i - v_i)²  → 2×2 正规方程，有闭式解。
    返回 (选中残差, a, b, 选中的 sign, 另一混合函数的残差)。
    """
    solved = []
    for sign in (+1, -1):
        s00 = s01 = s11 = 0.0
        r0 = r1 = 0.0
        for i, val in enumerate(values):
            nu = i / (ROWS - 1.0)
            f = math.sqrt(nu) if sign > 0 else 1.0 - math.sqrt(1.0 - nu)
            g = 1.0 - f
            s00 += g * g
            s01 += g * f
            s11 += f * f
            r0 += g * val
            r1 += f * val
        det = s00 * s11 - s01 * s01
        if abs(det) < 1e-9:
            continue
        a = (r0 * s11 - r1 * s01) / det
        b = (r1 * s00 - r0 * s01) / det
        err = 0.0
        for i, val in enumerate(values):
            nu = i / (ROWS - 1.0)
            f = math.sqrt(nu) if sign > 0 else 1.0 - math.sqrt(1.0 - nu)
            err += (a + (b - a) * f - val) ** 2
        solved.append((err, a, b, sign))
    if not solved:
        return math.inf, values[0], values[0], +1, math.inf
    solved.sort(key=lambda s: s[0])
    best = solved[0]
    other = solved[1][0] if len(solved) > 1 else math.inf
    return best[0], best[1], best[2], best[3], other


# ---------------------------------------------------------------- 时钟
def bounded_clock(real_steps, frame_dt, c=CLOCK_HORIZON):
    """τ_k = τ_{k-1} + min(Δt_k, c·Δt_f)。返回 (τ 序列, 真实时间序列)。"""
    tau, real = 0.0, 0.0
    taus, reals = [0.0], [0.0]
    for dt in real_steps:
        tau += min(dt, c * frame_dt)
        real += dt
        taus.append(tau)
        reals.append(real)
    return taus, reals


# ---------------------------------------------------------------- 主程序
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--trace", action="store_true")
    args = ap.parse_args()
    ck = Checker()

    print("1. easeOutExpo 的等价临界阻尼弹簧")
    ck.near("λ = 10·ln2/T", EASE_LAMBDA, 13.8629436, 1e-6)
    ck.near("T95 = ln20/λ", T95, 0.2160964, 1e-7)
    # r(t)=2^(-10t/T) 与 ω=λ 的临界阻尼弹簧在 v0=λd 时同解
    d = 1000.0
    t = T95
    ck.near("easeOutExpo 在 T95 处剩余 5%", 2 ** (-10 * t / EASE_T), 0.05, 1e-9)
    ck.near("弹簧 ω=λ,u=λ 同解", remaining_ratio(EASE_LAMBDA, EASE_LAMBDA, t), 0.05, 1e-9)

    print("\n2. 松手速率到 ω 的映射（T95 相等准则）")
    w0, clamped = solve_omega(0.0)
    ck.near("静止松手 ω ≈ 1.58λ", w0 / EASE_LAMBDA, 1.58, 0.01)
    ck.check("静止松手不触发钳位", not clamped)
    ck.near("静止松手 ωT95 归一化", math.log(1.0 + w0 * T95) - w0 * T95, -math.log(20.0), 1e-9)
    for u_mult in (0.0, 0.25, 0.5, 1.0):
        u = EASE_LAMBDA * u_mult
        w, cl = solve_omega(u)
        if not cl:
            ck.near(f"u={u_mult:g}λ 仍 216 ms 到 95%", crossing_time(w, u, 0.05), T95, 2e-3)
    w_fast, cl_fast = solve_omega(EASE_LAMBDA)
    ck.check("u≥λ 时 ω=u 且被钳位", cl_fast and approx(w_fast, EASE_LAMBDA, 1e-12))

    print("\n3. 静止松手时弹簧与原曲线的到达时刻")
    for frac, want in ((0.10, 0.177), (0.05, 0.216), (0.01, 0.302)):
        got = crossing_time(w0, 0.0, frac)
        ck.near(f"到达 {100*(1-frac):.0f}% 的时刻", got, want, 4e-3)
    for frac, want in ((0.10, 0.166), (0.01, 0.332)):
        got = crossing_time(EASE_LAMBDA, EASE_LAMBDA, frac)
        ck.near(f"原曲线到达 {100*(1-frac):.0f}%（参照）", got, want, 4e-3)

    print("\n4. 幅值单调：A=√(x²+(v/ω)²)，d/dt A² = -4v²/ω ≤ 0")
    worst = 0.0
    for v0_frac in (-3.0, -1.0, 0.0, 1.0, 3.0):
        for u in (0.0, 0.3, 1.0):
            w, _ = solve_omega(EASE_LAMBDA * u)
            x0 = d
            v0 = u * d
            prev = x0 * x0 + (v0 / w) ** 2
            for i in range(1, 400):
                tt = i * 0.002
                x, v = spring_eval(x0, v0, w, tt)
                a2 = x * x + (v / w) ** 2
                worst = max(worst, a2 - prev)
                prev = a2
    ck.check("A² 从不增长（不会在过零点误判到位）", worst <= 1e-6, f"max ΔA² = {worst:.3e}")

    print("\n5. 重定目标的连续性（线性方程 ⇒ 位置与速度精确连续）")
    w = w0
    x, v = spring_eval(d, 0.0, w, 0.120)
    x2, v2 = spring_eval(x, v, w, 0.0)          # 以 t1 为新原点、新目标为原点
    ck.near("重定目标后位置连续", x2, x, 1e-12)
    ck.near("重定目标后速度连续", v2, v, 1e-12)
    # 连续重定目标不累积误差：每 8.3 ms 重定一次，与一次解对比
    tt, xe, ve = 0.0, float(d), 0.0
    while tt < 0.3:
        h = 1 / 120
        xe, ve = spring_eval(xe, ve, w, h)
        tt += h
    once, _ = spring_eval(d, 0.0, w, tt)
    ck.near("每帧重定目标不累积误差", once, xe, 1e-9)

    print("\n6. 变形几何：g、e(ν)、f(ν)")
    ck.near("图标在窗口底端 g=1", genie_g(900, 100, 800), 1.0, 1e-12)
    ck.near("图标在窗口顶端 g=-0.75", genie_g(100, 100, 800), -0.75, 1e-12)
    ck.near("图标在窗口中心 g=0", genie_g(500, 100, 800), 0.0, 1e-12)
    # 文章用 m=0.5 的标称值举例：g=1 时顶行 1.5×、底行 0.5×。
    # 实际发货的 m 是逐帧录屏测出来的 0.231（打开）/0.45（关闭），见下。
    ck.near("m=0.5, g=1 顶行 = 1.5×", 1.0 + 0.5 * 1.0 - 2 * 0.5 * 1.0 * shape_e(0.0, 1.0), 1.5, 1e-12)
    ck.near("m=0.5, g=1 底行 = 0.5×", 1.0 + 0.5 * 1.0 - 2 * 0.5 * 1.0 * shape_e(1.0, 1.0), 0.5, 1e-12)
    ck.near("发货值 m=0.231 顶行", row_factor(1.0, 0.0, True), 1.231, 1e-12)
    ck.check("关闭时远端行 f ≤ 1",
             all(row_factor(-1.0, i / 8.0, False) <= 1.0 + 1e-12 for i in range(ROWS)))
    ck.check("关闭时近图标行领先（f < 1）", row_factor(1.0, 1.0, False) < 1.0)
    ck.near("g=0 时无变形", row_factor(0.0, 0.37, True), 1.0, 1e-12)
    ck.check("e(ν) 单调且在两端取 0/1",
             all(shape_e(i / 8.0, 1.0) <= shape_e((i + 1) / 8.0, 1.0) for i in range(ROWS - 1))
             and shape_e(0.0, 1.0) == 0.0 and approx(shape_e(1.0, 1.0), 1.0, 1e-12))

    print("\n7. 9 行 → 2 行的最小二乘拟合")
    # 真值：由模型本身生成 9 行。每行是一个完整窗口，response × f(ν)，
    # 从同一个起点飞向同一个终点，在时刻 t 采样宽度。
    def synth_widths(g, opening, response, t, w_from=1200.0, w_to=360.0):
        out = []
        for i in range(ROWS):
            nu = i / (ROWS - 1.0)
            w = 2.0 * math.pi / (response * row_factor(g, nu, opening))
            x, _ = spring_eval(w_from - w_to, 0.0, w, t)
            out.append(w_to + x)
        return out

    worst_rms = 0.0
    for g, opening, response, t in (
        (1.0, False, 0.35, 0.08), (-0.6, False, 0.35, 0.08), (1.0, True, 0.35, 0.08),
        (-0.75, True, 0.35, 0.10), (0.4, True, 0.42, 0.12),
    ):
        values = synth_widths(g, opening, response, t)
        err, a, b, sign, other = fit_two_rows(values)
        rms = math.sqrt(err / ROWS)
        worst_rms = max(worst_rms, rms / 1200.0)
        ck.check(
            f"g={g:+.2f} {'打开' if opening else '关闭'} t={t*1000:.0f}ms 拟合",
            rms / 1200.0 < 0.02,
            f"rms={rms:.2f}px = {100*rms/1200:.2f}% 宽, blend={'√u' if sign > 0 else '1-√(1-u)'}",
        )
        # 参考实现不强制混合函数与 g 的符号一致：它按残差择优。
        ck.check(f"g={g:+.2f} 取残差较小的混合函数", err <= other + 1e-9,
                 f"{err:.1f} ≤ {other:.1f}")
    # 文章：轮廓与录屏的均方根误差约为屏幕宽度的 2%
    ck.check("拟合相对屏幕宽度的误差 < 2%", worst_rms < 0.02, f"max = {100*worst_rms:.2f}%")
    flat = fit_two_rows([1.0] * ROWS)
    ck.near("无变形时两行都等于 1", flat[1], 1.0, 1e-12)

    print("\n8. 有界运动时钟（c = 2.5）")
    frame = 1 / 120
    steps = [frame] * 30 + [0.060] + [frame] * 30      # 中途主线程停顿 60 ms
    taus, reals = bounded_clock(steps, frame)
    i0 = 30
    ck.near("停顿帧时钟只前进 2.5 帧", taus[i0 + 1] - taus[i0], 2.5 * frame, 1e-12)
    ck.check("真实时间走了 60 ms", approx(reals[i0 + 1] - reals[i0], 0.060, 1e-12))
    ck.check("时钟滞后被扣下而非补齐", approx(reals[-1] - taus[-1], 0.060 - 2.5 * frame, 1e-9),
             f"滞后 {1000*(reals[-1]-taus[-1]):.1f} ms（= 60 − 2.5 帧）")

    print("\n9. 位置跳跃对比（1000 px 飞行，120 Hz，停顿 60 ms）")
    wfly, _ = solve_omega(0.0)
    # 用 step 响应近似：真实时间求值 vs 有界时钟求值
    def pos(tau):
        x, _ = spring_eval(1000.0, 0.0, wfly, tau)
        return 1000.0 - x
    real_jump = pos(taus[i0] + 0.060) - pos(taus[i0])
    capped_jump = pos(taus[i0 + 1]) - pos(taus[i0])
    print(f"       真实时间：停顿后一帧位移 {real_jump:.1f} px；有界时钟：{capped_jump:.1f} px")
    ck.check("有界时钟把跳跃压到一帧的量级", capped_jump < real_jump / 2,
             f"{capped_jump:.1f} < {real_jump:.1f}")

    if args.trace:
        print("\n弹簧轨迹（1000 px、静止松手）")
        print("        t(ms)   x(px)   v(px/s)")
        for ms in (0, 16, 33, 50, 100, 150, 216, 300, 400, 500):
            x, v = spring_eval(1000.0, 0.0, w0, ms / 1000)
            print(f"        {ms:5d}  {1000-x:7.1f}  {v:8.1f}")

    return ck.report()


if __name__ == "__main__":
    raise SystemExit(main())
