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
 *   p = 1 − clamp(scale · √(cropW/viewportW · cropH/viewportH), 0, 1)
 * </pre>
 *
 * <p>形状用着色器放得下的两行描述（顶行、底行宽度；中心不偏）。p 用钟形 4p(1−p)：全屏与收完
 * 都不弯，中途最明显；速度越快（手指 / 图层边缘）弯曲略深一点，这是「跟手」那一部分的加速度项。
 * 颜色 / 数学与 {@code rt/Takeover#writeGenie} 同一条 Shader 约定：blend &gt; 0 时 φ=√u，
 * 负值时 φ=1−√(1−u)。图标在下方时顶行保持 1、底行收窄；图标在上方时反过来。
 *
 * <p>纯 Java、零 Android 依赖，主机断言（tools/HostTest.java）直接跑。
 */
public final class ShapeCurve {

    /** p 低于此值视为「还是全屏」，不画形状（也避免刚起步时抖出小折角）。 */
    public static final float MIN_P = 0.06f;
    /** p 高于此值视为「已经收完 / 只剩图标」，清掉形状。 */
    public static final float MAX_P = 0.92f;
    /** 中途最多收窄到原宽度的 50%（再乘速度增益，最低钳到 0.28）。 */
    public static final float MAX_SQUEEZE = 0.50f;
    private static final float MIN_WIDTH = 0.28f;

    private ShapeCurve() {
    }

    /** 写入 {@code Sf.setGenie} 的六个参数；复用同一个实例，不每帧分配。 */
    public static final class Shape {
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

    /**
     * 进度 + 方向 + 速度 → 两行形状参数。
     *
     * @param p          收进进度（0..1）
     * @param iconBelow  图标 / 终点在窗口中心下方（漏斗下窄；上窄时传 false）
     * @param speedPx    手指 / 图层几何速度（px/s），用来加一点速度增益
     * @param cornerPx   圆角半径上限（px）
     * @param out        复用的输出对象
     * @return 这一帧是否应该写变形
     */
    public static boolean compute(float p, boolean iconBelow, float speedPx, float cornerPx,
                                  Shape out) {
        out.reset();
        if (!(p > MIN_P) || p >= MAX_P) {
            return false;
        }
        double bell = 4.0 * p * (1.0 - p);
        double boost = 0.0;
        if (speedPx > 0f) {
            boost = Math.min(0.35, speedPx / 3000.0);
        }
        double squeeze = MAX_SQUEEZE * bell * (1.0 + boost);
        if (squeeze > 1.0 - MIN_WIDTH) {
            squeeze = 1.0 - MIN_WIDTH;
        }
        float narrow = (float) (1.0 - squeeze);
        if (iconBelow) {
            out.wTop = 1f;
            out.wBottom = narrow;
            out.blend = 1f;
        } else {
            out.wTop = narrow;
            out.wBottom = 1f;
            out.blend = -1f;
        }
        out.cTop = 0f;
        out.cBottom = 0f;
        out.radius = cornerPx > 0f ? cornerPx * (0.45f + 0.35f * p) : 0f;
        out.active = true;
        return true;
    }
}
