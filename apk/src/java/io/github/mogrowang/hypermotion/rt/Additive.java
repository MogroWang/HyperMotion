package io.github.mogrowang.hypermotion.rt;

import io.github.mogrowang.hypermotion.core.Spring;
import io.github.mogrowang.hypermotion.core.SpringAlign;

/**
 * 加法偏移：把松手时刻的速度补回系统的曲线上，而不替换那条曲线。
 *
 * <p>这是 UIKit 从 iOS 8 起让动画可叠加的做法：屏幕上的值等于<b>模型值加上若干逐渐衰减的偏移</b>，
 * 因而反转时位置与速度都连续。用在这里有个额外的好处 —— 它不需要知道系统那条曲线是
 * easeOutExpo 还是别的什么，也不需要知道终点在哪，只要读到它这一帧写了什么。
 *
 * <p>记号：m(t) 是系统自己写下的值，o(t) 是我们的偏移，屏幕上是 m + o。松手前后：
 *
 * <pre>
 *   o(t0) = 0,  o'(t0) = v_前 − v_后(0)
 * </pre>
 *
 * <p>于是 t0 之后第一帧输出为 m(t0) + o'(t0)·dt = m(t0) + v_前·dt：位置连续，速度等于手指
 * 松开时窗口在屏幕上的速度，而不是系统新曲线的初速度（λ 乘剩余距离，与手指无关）。
 *
 * <p>v_后(0) 没法在松手那一瞬间直接观测到，所以延迟一帧：等系统写下新曲线的第一个值，用差分
 * 求出它的初速度，再起跳。误差因此只落在一帧上，而不是整段飞行。
 */
public final class Additive {

    private final Spring posX = new Spring();
    private final Spring posY = new Spring();
    private final Spring scaleX = new Spring();
    private final Spring scaleY = new Spring();
    private final Spring alpha = new Spring();

    private boolean active;
    private long startNanos;
    private long lastNanos;
    private long layerId;
    private String tag = "";

    /** 起跳：偏移从 0 出发，带着 Δv（px/s，或 1/s 的缩放变化率）。 */
    public void begin(long timeNanos, double dvx, double dvy, double dScaleX, double dScaleY,
                      double dAlpha, float response) {
        begin(timeNanos, 0L, dvx, dvy, dScaleX, dScaleY, dAlpha, response);
    }

    /**
     * 起跳，并记下这段偏移属于哪个图层。
     *
     * <p>图层号是必须的：1.3.0 之前改写不看图层，同一帧里<b>所有</b>写 setMatrix / setPosition /
     * setAlpha 的图层都被叠上了同一个偏移。真正的窗口只占其中一层，其余的（桌面自己的图层、
     * 通知、壁纸）被一起推走 —— 画面上看不出「跟手」，只看到别的东西在抖。
     */
    public void begin(long timeNanos, long layerId, double dvx, double dvy, double dScaleX,
                      double dScaleY, double dAlpha, float response) {
        active = true;
        startNanos = timeNanos;
        lastNanos = timeNanos;
        this.layerId = layerId;
        // 目标恒为 0：偏移只是一个误差项，衰减掉就完。
        posX.start(0.0, dvx, 0.0, timeNanos, response, 1.0);
        posY.start(0.0, dvy, 0.0, timeNanos, response, 1.0);
        scaleX.start(0.0, dScaleX, 0.0, timeNanos, response, 1.0);
        scaleY.start(0.0, dScaleY, 0.0, timeNanos, response, 1.0);
        alpha.start(0.0, dAlpha, 0.0, timeNanos, response, 1.0);
    }

    /** 这段偏移属于哪个图层；0 表示未指定（不限制）。 */
    public long layerId() {
        return layerId;
    }

    public boolean isFor(long id) {
        return active && (layerId == 0L || id == layerId);
    }

    public boolean active() {
        return active;
    }

    public String tag() {
        return tag;
    }

    public void tag(String t) {
        this.tag = t;
    }

    public void evaluate(long timeNanos) {
        if (!active) {
            return;
        }
        lastNanos = timeNanos;
        posX.evaluate(timeNanos);
        posY.evaluate(timeNanos);
        scaleX.evaluate(timeNanos);
        scaleY.evaluate(timeNanos);
        alpha.evaluate(timeNanos);
    }

    public float dx() {
        return (float) posX.value();
    }

    public float dy() {
        return (float) posY.value();
    }

    public float scaleX() {
        return 1f + (float) scaleX.value();
    }

    public float scaleY() {
        return 1f + (float) scaleY.value();
    }

    public float alphaMul() {
        return 1f + (float) alpha.value();
    }

    /** 是否已经衰减到看不见（0.5 px / 0.2% 缩放 / 0.5% 透明度）。 */
    public boolean isSettled() {
        if (!active) {
            return true;
        }
        return Math.abs(posX.value()) < 0.5 && Math.abs(posY.value()) < 0.5
                && Math.abs(scaleX.value()) < 0.002 && Math.abs(scaleY.value()) < 0.002
                && Math.abs(alpha.value()) < 0.005
                && Math.abs(posX.velocity()) < 20 && Math.abs(posY.velocity()) < 20;
    }

    /** 快速收掉（用户又按住了屏幕：此时系统重新接管，偏移必须尽快让出）。 */
    public void foldAway(long timeNanos) {
        if (!active) {
            return;
        }
        posX.retarget(0.0, timeNanos, 0.08, 1.0);
        posY.retarget(0.0, timeNanos, 0.08, 1.0);
        scaleX.retarget(0.0, timeNanos, 0.08, 1.0);
        scaleY.retarget(0.0, timeNanos, 0.08, 1.0);
        alpha.retarget(0.0, timeNanos, 0.08, 1.0);
    }

    public void end() {
        active = false;
    }

    public long startNanos() {
        return startNanos;
    }

    public long elapsedNanos() {
        return lastNanos - startNanos;
    }

    /** 由速度偏差算 response：u = Δv / 剩余距离，走 T95 相等准则。剩余距离未知时用默认值。 */
    public static float responseFor(double deltaV, double remaining, float fallback) {
        if (Math.abs(remaining) < 1e-3 || Math.abs(deltaV) < 1.0) {
            return fallback;
        }
        double omega = SpringAlign.omegaFor(deltaV / remaining);
        return (float) (2.0 * Math.PI / omega);
    }

    @Override
    public String toString() {
        return "Additive(" + tag + (active ? ", " + (elapsedNanos() / 1_000_000L) + "ms" : ", idle") + ")";
    }
}
