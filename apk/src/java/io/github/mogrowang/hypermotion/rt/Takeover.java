package io.github.mogrowang.hypermotion.rt;

import io.github.mogrowang.hypermotion.core.MotionSpec;
import io.github.mogrowang.hypermotion.core.Spring;
import io.github.mogrowang.hypermotion.core.SpringAlign;

/**
 * 接管：把某个图层的矩阵换成我们自己的弹簧，朝「全屏」走。
 *
 * <p>这是真正「替换掉系统动画」的那条路，但只在一种情形下成立 —— <b>终点已知</b>。
 * 打开应用永远以全屏结束，所以终点就是单位矩阵（缩放 1、平移 0）；关闭应用以某个图标结束，
 * 而图标在哪我们不知道，所以关闭不接管，走加法偏移。
 *
 * <p>用矩阵而不是矩形，是因为从 {@code setMatrix} 这条缝里只能拿到缩放与平移，拿不到图层的
 * 尺寸。三个分量各一根弹簧：缩放、x 平移、y 平移。松手时把观察到的速度交给它们，于是位置与
 * 速度都连续，而不是「先停住再加速」。
 *
 * <p>默认关闭（{@code Prefs.K_TAKEOVER}）：认错图层时窗口会飞错地方，这个代价得由使用者
 * 自己选。
 */
public final class Takeover {

    private final Spring scale = new Spring();
    private final Spring tx = new Spring();
    private final Spring ty = new Spring();

    private long layerId;
    private boolean active;
    private long startTau;
    private long lastTau;
    private float response;

    /**
     * 开始接管。
     *
     * @param s  当前缩放
     * @param x  当前 x 平移
     * @param y  当前 y 平移
     * @param vs 缩放变化率（1/s）
     * @param vx x 平移速度（px/s）
     * @param vy y 平移速度（px/s）
     */
    public void begin(long layerId, float s, float x, float y,
                      double vs, double vx, double vy, long tau, MotionSpec spec) {
        this.layerId = layerId;
        this.active = true;
        this.startTau = tau;
        this.lastTau = tau;
        // response：按 T95 相等准则从「速率」推。缩放的剩余距离是 (1 − s)，位移的剩余距离是
        // 到 0 的距离；两个都退化时用设置里的默认值。
        double ds = Math.abs(1.0 - s);
        double dx = Math.abs(x);
        double dy = Math.abs(y);
        double u = 0;
        if (ds > 0.01) {
            u = Math.abs(vs) / ds;
        } else if (dx > 1 || dy > 1) {
            u = Math.hypot(vx, vy) / Math.hypot(dx, dy);
        }
        if (u > 0.05) {
            response = (float) (2.0 * Math.PI / SpringAlign.omegaFor(u));
        } else {
            response = (float) spec.positionResponse;
        }
        if (response < 0.12f) {
            response = 0.12f;
        }
        if (response > 0.8f) {
            response = 0.8f;
        }
        // 目标恒为单位矩阵：全屏。
        scale.start(s, vs, 1.0, tau, response, 1.0);
        tx.start(x, vx, 0.0, tau, response, 1.0);
        ty.start(y, vy, 0.0, tau, response, 1.0);
        HLog.v(String.format("接管 layer=%d：s=%.3f→1, (%.0f, %.0f)→0, response=%.0f ms",
                layerId, s, x, y, response * 1000));
    }

    public boolean active() {
        return active;
    }

    public boolean isFor(long id) {
        return active && id == layerId;
    }

    public long layerId() {
        return layerId;
    }

    public void evaluate(long tau) {
        if (!active) {
            return;
        }
        lastTau = tau;
        scale.evaluate(tau);
        tx.evaluate(tau);
        ty.evaluate(tau);
    }

    public boolean settled() {
        return active && scale.isSettled(0.004) && tx.isSettled(1.0) && ty.isSettled(1.0);
    }

    public void end(String why) {
        if (active) {
            HLog.v("接管结束（" + why + "）：" + elapsedMs() + " ms");
        }
        active = false;
    }

    public float scaleValue() {
        return (float) scale.value();
    }

    public float txValue() {
        return (float) tx.value();
    }

    public float tyValue() {
        return (float) ty.value();
    }

    public long elapsedMs() {
        return (lastTau - startTau) / 1_000_000L;
    }
}
