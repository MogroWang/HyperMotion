package io.github.mogrowang.hypermotion.core;

/**
 * 实操模式下的两个纯几何判断：手指位置 → 窗口进度，以及松手时回不回家。
 *
 * <p>为什么单独拎出来：演示页（{@code ui/DemoView}）里这两行是用户真正摸到的那部分手感，
 * 而演示页依赖 Android、没法在主机上断言。把它们放进 core，就能和弹簧一样被测试钉住。
 *
 * <p>进度的定义与文章一致：0 是窗口全开，1 是缩到图标。分母带符号 —— 图标在屏幕下半部分时，
 * 「往家拖」是往下拖，符号错了窗口就会朝反方向飞。
 */
public final class GestureProgress {

    private GestureProgress() {
    }

    /**
     * 手指位置 → 窗口进度。
     *
     * @param fingerY      手指的 y
     * @param fullCenterY  全屏窗口的中心 y
     * @param iconCy       图标中心 y
     */
    public static float progress(float fingerY, float fullCenterY, float iconCy) {
        float denom = fullCenterY - iconCy;
        if (Math.abs(denom) < 1f) {
            // 图标和全屏中心重合：没有「往哪边拖」可言，按不动处理。
            return 0f;
        }
        float p = (fullCenterY - fingerY) / denom;
        return p < 0f ? 0f : (p > 1f ? 1f : p);
    }

    /**
     * 松手时回不回家。
     *
     * @param progress        松手瞬间的进度（{@link #progress}）
     * @param vy              窗口在屏幕上的竖直速度（px/s，向下为正）
     * @param iconBelowCenter 图标是不是在屏幕中心以下
     */
    public static boolean goesHome(float progress, double vy, boolean iconBelowCenter) {
        if (progress > 0.5f) {
            return true;
        }
        return iconBelowCenter ? vy > 700 : vy < -700;
    }
}
