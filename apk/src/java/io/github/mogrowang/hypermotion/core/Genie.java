package io.github.mogrowang.hypermotion.core;

/**
 * 关闭应用时窗口「流入」图标的形状（genie）的几何部分。
 *
 * <p>iOS 26 起这一形状由一张网格描述：每个顶点有自己的弹簧，阻尼比与窗口的布局弹簧相同，
 * response 则乘以一个随顶点位置变化的因子
 *
 * <pre>
 *   f(ν) = 1 + m·g − 2·m·g·e(ν)
 * </pre>
 *
 * <p>即两端 {@code 1 + m·g} 与 {@code 1 − m·g} 之间按 e(ν) 插值，ν ∈ [0,1] 是顶点在窗口中的
 * 归一化位置。（文章用 m = 0.5 举例，于是图标在底端时顶行是窗口的 1.5 倍、底行是 0.5 倍。
 * 这里发货的 m 是逐帧录屏测出来的 {@link #M_OPEN} 与 {@link #M_CLOSE}。）
 *
 * <p>g 表示图标沿窗口的哪个方向、有多远，手机上只取纵向：
 *
 * <pre>
 *   τ = (y_icon − y_top) / h,   g = clamp(2τ − 1, −1, 1)
 * </pre>
 *
 * <p>负值再乘 0.75。g ≥ 0 时 e(ν) = √ν，否则 e(ν) = 1 − √(1 − ν)。
 *
 * <p>合成器里那个逐图层的着色器只放得下两行（顶行与底行的宽度、中心偏移），中间的行由混合
 * 函数给出。所以每一帧要把 9 行最小二乘拟合到两行上，并对两种混合函数各解一次、取残差较小的
 * 那个 —— 这是一个 2×2 的线性方程组，有闭式解。
 */
public final class Genie {

    /** 网格行数：着色器只画两行，拟合到这些。 */
    public static final int ROWS = 9;

    /** 打开：作用于该行的全部弹簧。靠近图标的行整体滞后，图标一侧的边缘先随中心移动再展开。 */
    public static final double M_OPEN = 0.231;
    /**
     * 关闭：只作用于水平方向的中心与宽度。靠近图标的行先收窄，上下边缘不受影响。
     * 远端行的因子限制在 1 以内，使它们与窗口同时落地。
     */
    public static final double M_CLOSE = 0.45;

    private Genie() {
    }

    /** 图标在窗口中的位置：2·(y_icon − top)/h − 1，钳到 ±1，负值乘 0.75。 */
    public static double g(float iconCenterY, Rect window) {
        if (window.height() <= 0f) {
            return 0.0;
        }
        double raw = 2.0 * (iconCenterY - window.top) / window.height() - 1.0;
        if (raw > 1.0) {
            raw = 1.0;
        } else if (raw < -1.0) {
            raw = -1.0;
        }
        return raw < 0 ? raw * 0.75 : raw;
    }

    /** 形状函数 e(ν)。 */
    public static double shape(double nu, double g) {
        if (nu <= 0) {
            return 0.0;
        }
        if (nu >= 1) {
            return 1.0;
        }
        return g >= 0 ? Math.sqrt(nu) : 1.0 - Math.sqrt(1.0 - nu);
    }

    /**
     * 行 ν 的 response 因子。
     *
     * @param g       慢行在哪一侧
     * @param nu      0 顶 … 1 底
     * @param opening 打开时每一行都取因子；关闭时只给水平方向，且远端行不超过 1
     */
    public static double factor(double g, double nu, boolean opening) {
        double m = opening ? M_OPEN : M_CLOSE;
        double f = 1.0 + m * g - 2.0 * m * g * shape(nu, g);
        // 关闭时 f 可能大于 1（远端行更慢）。实测 iOS 没有这个拖尾，而且更慢时它们在窗口
        // 落地后还要再走约 300 ms，图标在此期间是歪的。拟合残差两者相同，所以钳住。
        return opening ? f : Math.min(f, 1.0);
    }

    /** 两行拟合的结果。宽度与中心在同一个混合函数下各解一次，按两者的残差之和择优。 */
    public static final class Fit {
        /** 顶行宽度 */ public double topWidth;
        /** 底行宽度 */ public double bottomWidth;
        /** 顶行中心偏移 */ public double topCenter;
        /** 底行中心偏移 */ public double bottomCenter;
        /** 1 = √u，−1 = 1 − √(1 − u)；0 表示矩阵退化、没用上 */
        public int blend;
        /** 选中的混合函数的残差（宽度与中心之和） */
        public double error;

        public void reset() {
            topWidth = 0;
            bottomWidth = 0;
            topCenter = 0;
            bottomCenter = 0;
            blend = 0;
            error = Double.MAX_VALUE;
        }
    }

    private static double blend(int sign, double u) {
        return sign > 0 ? Math.sqrt(u) : 1.0 - Math.sqrt(1.0 - u);
    }

    /**
     * 把两串按行的值（{@code widths}、{@code centers}）拟合到两行：
     * {@code value ≈ a(1−φ) + b·φ}。两种混合函数都解，取残差之和较小的一种。
     *
     * <p>只解 2×2 的正规方程，闭式；相对直接用 9 行，在与录屏的比较中没有可见的损失。
     *
     * @param out 复用的结果对象，避免每帧分配
     */
    public static Fit fit(double[] widths, double[] centers, Fit out) {
        out.reset();
        int n = widths.length;
        double bestOther = Double.MAX_VALUE;
        for (int s = 0; s < 2; s++) {
            int sign = s == 0 ? 1 : -1;
            double s00 = 0;
            double s01 = 0;
            double s11 = 0;
            double w0 = 0;
            double w1 = 0;
            double c0 = 0;
            double c1 = 0;
            for (int i = 0; i < n; i++) {
                double f = blend(sign, i / (n - 1.0));
                double g = 1.0 - f;
                s00 += g * g;
                s01 += g * f;
                s11 += f * f;
                w0 += g * widths[i];
                w1 += f * widths[i];
                c0 += g * centers[i];
                c1 += f * centers[i];
            }
            double det = s00 * s11 - s01 * s01;
            if (Math.abs(det) < 1e-12) {
                continue;
            }
            double wa = (w0 * s11 - w1 * s01) / det;
            double wb = (w1 * s00 - w0 * s01) / det;
            double ca = (c0 * s11 - c1 * s01) / det;
            double cb = (c1 * s00 - c0 * s01) / det;
            double err = 0;
            for (int i = 0; i < n; i++) {
                double f = blend(sign, i / (n - 1.0));
                double dw = wa + (wb - wa) * f - widths[i];
                double dc = ca + (cb - ca) * f - centers[i];
                err += dw * dw + dc * dc;
            }
            if (err < out.error) {
                bestOther = out.error;
                out.error = err;
                out.topWidth = wa;
                out.bottomWidth = wb;
                out.topCenter = ca;
                out.bottomCenter = cb;
                out.blend = sign;
            } else if (err < bestOther) {
                bestOther = err;
            }
        }
        return out;
    }
}
