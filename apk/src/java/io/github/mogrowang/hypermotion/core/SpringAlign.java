package io.github.mogrowang.hypermotion.core;

/**
 * 把设计稿的 easeOutExpo 换成一根会带上手指速度的临界阻尼弹簧，并把参数对齐。
 *
 * <p>设计规格写的是「500 ms，easeOutExpo」。注意 e^(−λt) 本身就是一根 ω = λ 的临界阻尼弹簧，
 * 只是初速度被固定成了 λ 乘剩余距离：
 *
 * <pre>
 *   r(t) = 2^(−10t/T) = e^(−λt),   λ = 10·ln2 / T
 *   T95  = ln20 / λ               （走完 95% 的时刻，T = 500 ms 时 ≈ 216 ms）
 * </pre>
 *
 * <p>于是把松手速率定义成 u = v0 / d（d 是剩余距离），一根以速率 u 朝目标松开的临界阻尼弹簧，
 * 其剩余距离比例为
 *
 * <pre>
 *   r_ω(t) = (1 + (ω − u)t) · e^(−ωt)
 * </pre>
 *
 * <p>ω ≥ u 时 r_ω 恒为正，不发生过冲。剩下的问题是按什么准则选 ω。三种候选里，
 * 「到达 95% 的时刻相等」是唯一在中段与末端都不走样的，也就是解
 *
 * <pre>
 *   F(ω) = ln(1 + (ω − u)·T95) − ω·T95 + ln20 = 0
 * </pre>
 *
 * <p>用牛顿法解，静止松手时 ω ≈ 1.58λ：到达 90% / 95% / 99% 的时刻为 177 / 216 / 302 ms，
 * 原曲线为 166 / 216 / 332 ms。u ≥ λ 时取 ω = u —— 手指的速度已经超过原曲线的初速度，
 * 任何更小的 ω 都会过冲。
 *
 * <p>（另两种准则：总滞后相等会把 ω 推到 2λ，运动比原曲线提前约 100 ms 结束，观感短促；
 * 终点收敛相等给出 ω ≈ 1.34λ，中段明显偏慢。）
 */
public final class SpringAlign {

    /** 设计稿时长。 */
    public static final double DESIGN_DURATION = 0.500;
    /** λ = 10·ln2 / T。 */
    public static final double LAMBDA = 10.0 * Math.log(2.0) / DESIGN_DURATION;
    /** T95 = ln20 / λ。 */
    public static final double T95 = Math.log(20.0) / LAMBDA;

    private SpringAlign() {
    }

    /** 给定松手速率 u = v0/d（1/s），返回应当使用的 ω（rad/s）。 */
    public static double omegaFor(double u) {
        return solve(u)[0];
    }

    /** 给定的 ω 是否被钳到了 u（说明手指速度已超过原曲线的初速度）。 */
    public static boolean isClamped(double u) {
        return solve(u)[1] != 0;
    }

    /** 给定松手速率 u，返回 {ω, 是否钳位}。 */
    public static double[] solve(double u) {
        if (u >= LAMBDA) {
            return new double[]{u, 1};
        }
        if (u < 0) {
            u = 0;
        }
        double omega = LAMBDA * 1.58;
        for (int i = 0; i < 48; i++) {
            double a = 1.0 + (omega - u) * T95;
            if (a <= 0) {
                // 越界：牛顿法跑到了奇点左侧，回到钳位下限。
                omega = u;
                break;
            }
            double f = Math.log(a) - omega * T95 + Math.log(20.0);
            double df = T95 / a - T95;
            if (Math.abs(df) < 1e-12) {
                break;
            }
            double step = f / df;
            omega -= step;
            if (omega < u) {
                omega = u;
            }
            if (Math.abs(step) < 1e-12) {
                break;
            }
        }
        return new double[]{omega, 0};
    }

    /**
     * 松手后的弹簧参数：response（秒）与阻尼比（临界阻尼，恒为 1）。
     * {@code velocity} 是松手速度，{@code distance} 是剩余距离（同号、非零）。
     */
    public static double responseFor(double velocity, double distance) {
        double d = Math.abs(distance);
        if (d < 1e-6) {
            return T95 / 1.58 / (2.0 * Math.PI); // 无剩余距离：取静止松手的默认值
        }
        double omega = omegaFor(velocity / distance);
        return 2.0 * Math.PI / omega;
    }

    /** 剩余距离的比例 r_ω(t)，供测试与对照使用。 */
    public static double remainingRatio(double omega, double u, double t) {
        return (1.0 + (omega - u) * t) * Math.exp(-omega * t);
    }

    /** 原曲线 easeOutExpo 在 t 时刻的剩余比例。 */
    public static double easeOutExpoRatio(double t) {
        return Math.pow(2.0, -10.0 * t / DESIGN_DURATION);
    }
}
