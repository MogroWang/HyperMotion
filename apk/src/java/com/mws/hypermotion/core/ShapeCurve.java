package com.mws.hypermotion.core;

/**
 * 变形覆盖层（shape overlay）的纯几何：系统自己在动窗口（裁剪 / 矩阵），我们只在同一个事务里
 * 追加 {@code setStretchEffect} 让窗口形状按进度弯成漏斗，不抢系统的位置与速度。
 *
 * <p>为什么另起一条而不是复用 {@code Takeover} 的 genie：这台固件的过渡只写裁剪与矩阵平移，
 * 缩放不是「从图标长到全屏」的矩阵通道，接管永远不触发（日志里 `接管 0`、`缩放 0`）。
 * 覆盖层不要求终点已知，只要求「窗口正在变小 / 变大」——进度 p∈(0,1) 由当前可见面积估计：
 *
 * <pre>
 *   p = 1 − min(scale, √(cropW/viewportW · cropH/viewportH))
 * </pre>
 * 终点未知时，反解系统进度对应的临界阻尼相位，以同行程的九行弹簧拟合当前轮廓；
 * 不改系统窗口位置。方向和横向偏移来自窗口中心，不声称拿到了真实桌面图标。
 *
 * <p>纯 Java、零 Android 依赖，主机断言（tools/HostTest.java）直接跑。
 */
public final class ShapeCurve {

    /** p 低于此值视为「还是全屏」，不画形状（也避免刚起步时抖出小折角）。 */
    public static final float MIN_P = 0.06f;
    /** p 高于此值视为「已经收完 / 只剩图标」，清掉形状。 */
    public static final float MAX_P = 0.92f;
    private static final float MIN_WIDTH = 0.28f;

    private ShapeCurve() {
    }

    /** 写入 {@code Sf.setGenie} 的六个参数；复用同一个实例，不每帧分配。 */
    public static final class Shape {
        private final double[] widths = new double[Genie.ROWS];
        private final double[] centers = new double[Genie.ROWS];
        private final Genie.Fit fit = new Genie.Fit();
        public boolean active;
        public float wTop = 1f;
        public float cTop;
        public float wBottom = 1f;
        public float cBottom;
        public float blend = 1f;
        public float radius;

        public void reset() {
            active = false;
            wTop = 1f;
            cTop = 0f;
            wBottom = 1f;
            cBottom = 0f;
            blend = 1f;
            radius = 0f;
        }
    }

    /**
     * 由当前可见比例估计「收进图标」的进度：全屏 0，收没 1。
     *
     * @param scale     当前矩阵缩放（1 表示没缩）；≤0.02 的隐藏层按 1 处理
     * @param hasCrop   是否收到过 setCrop
     * @param cropW/H   当前裁剪宽高（图层坐标系）
     * @param viewportW/H 图层视口宽高（px）
     */
    public static float shrinkProgress(float scale, boolean hasCrop, float cropW, float cropH,
                                       float viewportW, float viewportH) {
        if (viewportW <= 1f || viewportH <= 1f) {
            return 0f;
        }
        double span = 1.0;
        if (scale > 0.02f && scale < 1.0f) {
            span = scale;
        }
        if (hasCrop && cropW > 0f && cropH > 0f) {
            double cw = cropW / (double) viewportW;
            double ch = cropH / (double) viewportH;
            cw = cw < 0 ? 0 : (cw > 1 ? 1 : cw);
            ch = ch < 0 ? 0 : (ch > 1 ? 1 : ch);
            double area = Math.sqrt(cw * ch);
            if (area < span) {
                span = area;
            }
        }
        double p = 1.0 - span;
        return (float) (p < 0 ? 0 : (p > 1 ? 1 : p));
    }

    private static double remaining(double z) {
        return (1 + z) * Math.exp(-z);
    }

    public static boolean compute(float p, boolean opening, double g, double horizontal,
                                  float cornerPx, Shape out) {
        out.reset();
        if (!(p > MIN_P && p < MAX_P) || !Double.isFinite(g) || !Double.isFinite(horizontal))
            return false;
        // Map both cutoffs to a flat rectangle. Invert (1+z)exp(-z) only once per shape.
        double q = (p - MIN_P) / (MAX_P - MIN_P);
        double base = opening ? q : 1 - q;
        double lo = 0, hi = 24;
        for (int i = 0; i < 20; i++) {
            double z = (lo + hi) * .5;
            if (remaining(z) > base) lo = z; else hi = z;
        }
        double z = (lo + hi) * .5;
        // Opening: the side near the icon trails. Closing: it leads.
        double slow = Math.max(-1, Math.min(1, opening ? -g : g));
        double span = .10 + .90 * (1 - q);
        double max = span;
        for (int i = 0; i < Genie.ROWS; i++) {
            double f = Genie.factor(slow, i / (Genie.ROWS - 1.), opening);
            double r = remaining(z / f);
            double width = .10 + .90 * (opening ? 1 - r : r);
            out.widths[i] = width;
            max = Math.max(max, width);
        }
        double lean = Math.max(-.5, Math.min(.5, horizontal));
        for (int i = 0; i < Genie.ROWS; i++) {
            out.widths[i] /= max;
            out.centers[i] = lean * (1 - out.widths[i]);
        }
        Genie.Fit f = Genie.fit(out.widths, out.centers, out.fit);
        if (f.blend == 0) return false;
        out.wTop = (float) Math.max(MIN_WIDTH, Math.min(1, f.topWidth));
        out.wBottom = (float) Math.max(MIN_WIDTH, Math.min(1, f.bottomWidth));
        out.cTop = (float) (lean * (1 - out.wTop));
        out.cBottom = (float) (lean * (1 - out.wBottom));
        out.blend = f.blend;
        out.radius = (float) (Math.max(0, cornerPx) * 4 * q * (1 - q));
        out.active = true;
        return true;
    }
}
