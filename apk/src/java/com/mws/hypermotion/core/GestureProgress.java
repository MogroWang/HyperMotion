package com.mws.hypermotion.core;

/**
 * 手势 → 进度的纯几何，以及松手时回不回家。
 *
 * <p>为什么单独拎出来：演示页（{@code ui/DemoView}）里这两件事是用户真正摸到的那部分手感，
 * 而演示页依赖 Android、没法在主机上断言。放进 core 就能和弹簧一样被测试钉住。
 *
 * <p>进度的定义与文章一致：<b>0 是窗口全开，1 是缩到图标</b>。分母带符号 —— 图标在屏幕
 * 下半部分时，「往家拖」是往下拖，符号错了窗口就会朝反方向飞。
 *
 * <h3>拖动用增量，不用绝对位置</h3>
 * 手指按下的那一点记作 (p0, y0)，之后 {@code p = p0 + (y0 − y)/travel}。这样「在飞行途中
 * 按住窗口」可以从它当下的进度接着算，窗口不会先跳到手指算出来的位置 —— 第一版的触摸逻辑
 * 用的就是绝对位置，按下去的瞬间画面会闪一下，上滑时更明显。
 */
public final class GestureProgress {

    private GestureProgress() {
    }

    /**
     * 手指位置 → 窗口进度（绝对映射；用于脚本模拟的手，以及诊断）。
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
        return clamp01((fullCenterY - fingerY) / denom);
    }

    /**
     * 增量映射：从按下时的进度 {@code p0} 出发，手指移动了 {@code dy}（屏幕 y 的增加量）。
     *
     * <p>{@code travel} 是「走完全程」需要的手指位移。图标在屏幕上半部分时，往上拖（dy&lt;0）
     * 进度增大；图标在下半部分时反过来。符号由 {@code towardHome} 给出（−1 = 往上走是回家）。
     */
    public static float dragged(float p0, float dy, float travel, int towardHome) {
        if (travel <= 1f) {
            return clamp01(p0);
        }
        // towardHome = −1 表示「往上拖是回家」：此时 dy < 0 应当让 p 变大。
        return clamp01(p0 + towardHome * dy / travel);
    }

    /** 图标在全屏中心之上 → 回家是往上拖（−1）；反之 +1。 */
    public static int towardHome(float iconCy, float fullCenterY) {
        return iconCy < fullCenterY ? -1 : 1;
    }

    /**
     * 松手时回不回家：把进度和它的变化率投影到 {@code horizon} 秒之后，再看落点过不过半。
     *
     * <p>这比「进度过半就回家，否则看速度」少了那个硬切换：慢拖到 49% 松手会回去，
     * 快速一甩到 20% 就回家，两者之间连续过渡，也不会出现「刚好过半但反向甩」这种自相矛盾的判定。
     *
     * @param progress  松手瞬间的进度
     * @param vProgress 进度的时间导数（1/s，正 = 正在回家）
     * @param horizon   投影时长（秒），通常取 0.12 左右
     */
    public static boolean settlesHome(float progress, double vProgress, double horizon) {
        return clamp01(progress + vProgress * horizon) > 0.5;
    }

    /**
     * 松手时回不回家（速度形式，保留给旧调用与测试）。
     *
     * @param progress        松手瞬间的进度
     * @param vy              窗口在屏幕上的竖直速度（px/s，向下为正）
     * @param iconBelowCenter 图标是不是在屏幕中心以下
     */
    public static boolean goesHome(float progress, double vy, boolean iconBelowCenter) {
        if (progress > 0.5f) {
            return true;
        }
        return iconBelowCenter ? vy > 700 : vy < -700;
    }

    /** 一个矩形在「全屏 ⇄ 图标」之间的进度：按宽度反推，0 是全屏，1 是图标。 */
    public static float fromWidth(float width, float fullWidth, float iconWidth) {
        float denom = fullWidth - iconWidth;
        if (Math.abs(denom) < 0.5f) {
            return 0f;
        }
        return clamp01((fullWidth - width) / denom);
    }

    public static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    public static double clamp01(double v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }
}
