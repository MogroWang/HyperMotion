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

    public static float lerp(float a, float b, float f) {
        return a + (b - a) * f;
    }
}
