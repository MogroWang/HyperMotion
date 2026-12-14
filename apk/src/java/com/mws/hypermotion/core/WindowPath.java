package com.mws.hypermotion.core;

/**
 * 进度 → 窗口矩形。演示页的窗口位置只由这一个映射决定。
 *
 * <p>文章里关闭的窗口不是均匀缩小，而是「倒进图标」：每一行是一个完整窗口，各走各的弹簧。
 * 但<b>拖动</b>阶段不需要那么复杂 —— 手指直接决定进度，窗口落在全屏与图标之间的线性插值上。
 * 把这件事单独拎出来，是为了让「上滑时窗口被拽偏」这类问题能在主机上被断言：
 *
 * <ul>
 *   <li>{@link #rectAt}：{@code p=0} 是全屏，{@code p=1} 是图标；</li>
 *   <li>{@link #draggedRect}：拖动用<b>增量 + 偏移</b>，{@code p = pGrab} 时结果与抓住那一刻的
 *       矩形完全重合。早期版本按手指的绝对位置摆窗口，第一帧就会把窗口拽到别处，
 *       飞行途中按住时更明显 —— 这个函数就是那条路径的反面。</li>
 * </ul>
 */
public final class WindowPath {

    private WindowPath() {
    }

    /** 线性插值：中心、宽、高同时到位，所以 {@code p} 的变化率可以直接换算成窗口速度。 */
    public static void rectAt(Rect full, Rect icon, float p, Rect out) {
        out.set(lerp(full.left, icon.left, p), lerp(full.top, icon.top, p),
                lerp(full.right, icon.right, p), lerp(full.bottom, icon.bottom, p));
    }

    /**
     * 拖动中的矩形：{@code grab + path(p) − path(pGrab)}。
     *
     * <p>为什么不是直接 {@code path(p)}：抓住的那一刻，窗口可能还在飞，形状与路径上的
     * {@code path(pGrab)} 差一点点（各根弹簧的滞后不同）。直接换成路径会在第一帧跳一下；
     * 用偏移形式，{@code p = pGrab} 时精确等于抓取时的矩形，之后的相对位移仍然沿路径走。
     * 松手时终点取精确的图标矩形，这点误差在弹簧里被吸收掉。
     */
    public static void draggedRect(Rect full, Rect icon, Rect grab, float pGrab, float p, Rect out) {
        out.set(grab.left + delta(full.left, icon.left, pGrab, p),
                grab.top + delta(full.top, icon.top, pGrab, p),
                grab.right + delta(full.right, icon.right, pGrab, p),
                grab.bottom + delta(full.bottom, icon.bottom, pGrab, p));
    }

    private static float delta(float from, float to, float pGrab, float p) {
        return lerp(from, to, p) - lerp(from, to, pGrab);
    }

    /** 内容开始淡出的进度。之前完全不透明：拖动阶段窗口必须是实的，看着才像被手指拿着。 */
    public static final float FADE_IN = 0.58f;

    /** 图标从「一点不露」到「完全接管」的区间。它比内容的淡出更晚开始、更晚结束。 */
    public static final float ICON_IN = 0.72f;
    public static final float ICON_FULL = 0.97f;

    /**
     * 窗口内容的不透明度。
     *
     * <p>为什么要有这条曲线：文章里窗口收进图标时，内容不是「到点消失」，而是被图标逐帧盖住 ——
     * 形状先到、内容后没。演示页没有图层合成，只能用自己的 alpha 把这件事补出来：{@code p}
     * 越过 {@link #FADE_IN} 之后平滑降到 0，于是落地那一刻已经没有东西可「消失」。
     */
    public static float contentAlpha(float p) {
        float t = (clamp01(p) - FADE_IN) / (1f - FADE_IN);
        return 1f - smooth(t);
    }

    /**
     * 图标的不透明度：与内容交叉淡入。
     *
     * <p>起始点比内容淡出更晚（{@link #ICON_IN}），所以中间有一段「内容还看得见一半、图标已经
     * 透出来」的重叠 —— 少了这一段，两件事会像硬切。
     */
    public static float iconAlpha(float p) {
        float t = (clamp01(p) - ICON_IN) / (ICON_FULL - ICON_IN);
        return smooth(t);
    }

    /**
     * 圆角：全屏的圆角 → 图标的圆角。
     *
     * <p>窗口缩小时圆角必须跟着收，否则缩小到最后仍是「大圆角的小方块」，与图标接不上。
     * 用 smoothstep 而不是线性：{@code p} 很小时窗口几乎没变形，圆角不该先动。
     */
    public static float cornerRadius(float fullCorner, float iconCorner, float p) {
        return lerp(fullCorner, iconCorner, smooth(clamp01(p)));
    }

    private static float smooth(float t) {
        float f = clamp01(t);
        return f * f * (3f - 2f * f);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    public static float lerp(float a, float b, float f) {
        return a + (b - a) * f;
    }
}
