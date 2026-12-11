package io.github.mogrowang.hypermotion.core;

/**
 * 把「两行着色器模型」摊成一块可以直接画出来的网格。
 *
 * <p>合成器里那段 SkSL 是逐像素的，桌面应用没有这个能力，只有仿射变换和位图。所以演示页把
 * 同一套映射换个写法：内容只画一次成位图，之后每帧只算顶点 —— 也就是
 * {@code Canvas.drawBitmapMesh} 要的那块网格。公式与着色器逐项对应：
 *
 * <pre>
 *   u    = (y − top) / height                 // 0 顶 … 1 底
 *   f    = φ(u)                               // √u 或 1 − √(1 − u)
 *   w(u) = mix(wTop, wBottom, f)               // 行宽，以外接矩形宽为单位
 *   c(u) = mix(cTop, cBottom, f)               // 行中心偏移，同上
 *   x    = left + width·(0.5 + c(u) + w(u)·(t − 0.5))    // t 行内归一化横坐标
 * </pre>
 *
 * <p>为什么不在绘制时直接用 24 行：行与行之间会露出台阶（每行都是一个矩形，行高 30 px 以上），
 * 正是「画面错位」的来源。着色器只拿两行、中间由 φ 混合，这里照做，再把顶点加密到 48 行 ——
 * 形状连续，参数仍然只有四个。
 *
 * <p>这个类不引用 Android：主机测试对它逐点断言（见 {@code tools/HostTest.java} 的网格用例）。
 */
public final class GenieMesh {

    /** 行宽的下限，以外接矩形宽为单位。着色器里写的是 max(·, .001)，同一处防线。 */
    public static final double MIN_WIDTH = 0.001;

    private GenieMesh() {
    }

    /** 行宽（外接矩形宽的倍数）。 */
    public static double width(double wTop, double wBottom, int sign, double u) {
        double w = wTop + (wBottom - wTop) * Genie.blendAt(sign, u);
        return w < MIN_WIDTH ? MIN_WIDTH : w;
    }

    /** 行中心相对矩形中心的偏移（同样以矩形宽为单位）。 */
    public static double center(double cTop, double cBottom, int sign, double u) {
        return cTop + (cBottom - cTop) * Genie.blendAt(sign, u);
    }

    /** 某一行的左右边缘（屏幕 px）：行内归一化横坐标 0 与 1。 */
    public static float rowLeft(float left, float width, double w, double c) {
        return (float) (left + width * (0.5 + c - 0.5 * w));
    }

    public static float rowRight(float left, float width, double w, double c) {
        return (float) (left + width * (0.5 + c + 0.5 * w));
    }

    /**
     * 内容坐标 → 屏幕 x。{@code t} 是行内归一化横坐标（0 与 1 是这一行的左右边缘）。
     *
     * <p>与着色器的 {@code xs = (xn − 0.5 − c)/w + 0.5} 互为逆运算：那边是「屏幕像素找内容」，
     * 这里是「内容找屏幕像素」。位图网格需要后者。
     */
    public static float mapX(float left, float width, double w, double c, double t) {
        return (float) (left + width * (0.5 + c + w * (t - 0.5)));
    }

    /** 逆运算：屏幕 x → 行内归一化横坐标，夹到 [0,1]（形状外的像素不取色）。 */
    public static double unmapX(float left, float width, double w, double c, float x) {
        if (width <= 0f || w < MIN_WIDTH) {
            return 0.5;
        }
        double xs = ((x - left) / width - 0.5 - c) / w + 0.5;
        return xs < 0 ? 0 : (xs > 1 ? 1 : xs);
    }

    /**
     * 填 {@code drawBitmapMesh} 的顶点数组。
     *
     * <p>布局是行优先：{@code (rows+1) × (cols+1)} 个点，每点两个 float（x、y）。位图被均分成
     * {@code cols × rows} 个格子，格子 (i, j) 的内容对应形状上同样位置的那一块 —— 所以行宽在
     * 格子内部是线性的，加密的是这里，不是物理模型的 9/24 行。
     *
     * @param out 长度至少 {@code (rows+1)*(cols+1)*2}
     * @return 实际写入的 float 数，长度不够时返回 0（调用方不该硬画）
     */
    public static int verts(float[] out, float left, float top, float width, float height,
                            double wTop, double wBottom, double cTop, double cBottom, int sign,
                            int cols, int rows) {
        if (out == null || cols < 1 || rows < 1) {
            return 0;
        }
        int need = (rows + 1) * (cols + 1) * 2;
        if (out.length < need) {
            return 0;
        }
        if (width <= 0f || height <= 0f) {
            // 极薄的一帧（刚起步或刚落地）：退化成一个点，叫调用方跳过这一帧。
            return 0;
        }
        int k = 0;
        for (int j = 0; j <= rows; j++) {
            double u = j / (double) rows;
            double w = width(wTop, wBottom, sign, u);
            double c = center(cTop, cBottom, sign, u);
            float y = (float) (top + height * u);
            for (int i = 0; i <= cols; i++) {
                double t = i / (double) cols;
                out[k++] = mapX(left, width, w, c, t);
                out[k++] = y;
            }
        }
        return k;
    }

    /**
     * 轮廓：沿形状的左、右边缘各取 {@code rows+1} 个点，交替放进 {@code out}（左、右成对）。
     * 用来画「显示每一条」的边界；也用来核对顶点数组与形状是否一致。
     */
    public static int outline(float[] out, float left, float top, float width, float height,
                              double wTop, double wBottom, double cTop, double cBottom, int sign,
                              int rows) {
        if (out == null || rows < 1) {
            return 0;
        }
        int need = (rows + 1) * 4;
        if (out.length < need || width <= 0f || height <= 0f) {
            return 0;
        }
        int k = 0;
        for (int j = 0; j <= rows; j++) {
            double u = j / (double) rows;
            double w = width(wTop, wBottom, sign, u);
            double c = center(cTop, cBottom, sign, u);
            out[k++] = rowLeft(left, width, w, c);
            out[k++] = (float) (top + height * u);
            out[k++] = rowRight(left, width, w, c);
            out[k++] = (float) (top + height * u);
        }
        return k;
    }
}
