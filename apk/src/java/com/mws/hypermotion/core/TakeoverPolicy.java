package com.mws.hypermotion.core;

/**
 * 「接管打开动画」的放行条件（纯 Java，可在主机断言）。
 *
 * <p>接管会把目标图层的矩阵整段替换成自己的弹簧，终点恒为单位矩阵（全屏）。它只在
 * <b>终点确实是全屏、且系统动画时间轴正常</b> 时成立；下面两条护栏把最常见的不成立情形挡在门外：
 *
 * <ul>
 *   <li><b>系统动画倍率不是 1×</b>（开发者选项调快/调慢、无障碍「移除动画」把倍率置 0）：
 *       系统 transition 的结束时刻不再与接管弹簧一致 —— 接管先结束会被系统曲线拉回去，
 *       系统先结束会把接管截断。此时只保留加法偏移。</li>
 *   <li><b>带裁剪通道的图层，裁剪明显小于视口</b>：小窗 / 分屏 / PiP 的图层只在窗口自己的
 *       小矩形里，不可能覆盖视口；拿不准的一律不接管（加法偏移仍照常工作）。</li>
 * </ul>
 *
 * <p>没有裁剪写入的图层无法从裁剪判断终点，这条护栏对它们保持原行为，由其它判据
 * （缩放 &lt; 0.75、连续放大、平移非零、速度为正）负责。
 */
public final class TakeoverPolicy {

    /** 系统动画倍率与 1× 的容差。 */
    public static final float SCALE_TOLERANCE = 0.01f;

    /** 图层裁剪至少覆盖视口的比例。小窗 / 分屏通常远小于这个值。 */
    public static final float MIN_CROP_FRACTION = 0.85f;

    private TakeoverPolicy() {
    }

    /**
     * 系统窗口 / 过渡 / 动画程序三个时长倍率是否都是正常的 1×。
     *
     * <p>任一为 0（关闭动画 / 移除动画）或偏离 1×（开发者选项调过）都返回 false。
     */
    public static boolean animationsNormal(float animator, float window, float transition) {
        return nearOne(animator) && nearOne(window) && nearOne(transition);
    }

    private static boolean nearOne(float v) {
        return v > 0f && Math.abs(v - 1f) <= SCALE_TOLERANCE;
    }

    /**
     * 有裁剪写入的图层是否允许接管。
     *
     * <p>裁剪的宽高要同时覆盖视口的 {@link #MIN_CROP_FRACTION}；比较时取长边对长边、短边对短边，
     * 横竖屏都成立。没有裁剪通道的图层返回 true（保持原逻辑）。
     */
    public static boolean cropAllowsTakeover(boolean hasCrop, float cropW, float cropH,
                                             float viewportW, float viewportH) {
        if (!hasCrop) {
            return true;
        }
        if (cropW <= 0f || cropH <= 0f || viewportW <= 0f || viewportH <= 0f) {
            return false;
        }
        float cropMin = Math.min(cropW, cropH);
        float cropMax = Math.max(cropW, cropH);
        float viewMin = Math.min(viewportW, viewportH);
        float viewMax = Math.max(viewportW, viewportH);
        return cropMin >= viewMin * MIN_CROP_FRACTION
                && cropMax >= viewMax * MIN_CROP_FRACTION;
    }
}
