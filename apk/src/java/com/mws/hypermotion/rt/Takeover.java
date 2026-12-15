package com.mws.hypermotion.rt;

import android.view.SurfaceControl;

import com.mws.hypermotion.core.Genie;
import com.mws.hypermotion.core.MotionSpec;
import com.mws.hypermotion.core.Rect;
import com.mws.hypermotion.core.Spring;
import com.mws.hypermotion.core.SpringAlign;
import com.mws.hypermotion.core.WindowMotion;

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
 * <p>1.3.0 起这里还带着<b>变形</b>（文章第八节）：矩阵只能做仿射变换，逐行不同的宽度不在其中，
 * 所以形状由合成器的逐图层着色器画 —— 参数由 {@code Transaction#setStretchEffect} 设置，
 * 与矩阵、裁剪在同一个事务里生效，正是「应当同时出现的变化放进同一个事务」要的性质。
 * 几何来自同一个 {@link WindowMotion}（9 行，每行一个完整窗口），每帧拟合到着色器放得下的两行。
 *
 * <p>写入他人图层的属性必须显式清除（文章第六节）：系统不会替我们复位 stretch 效果，
 * 留着它，这个应用此后每次打开与关闭都会被残留的形状裁掉一部分。所以结束时会留下一个
 * 「待清除」的图层号，由下一次写这个图层的事务顺手清掉。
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
    private MotionSpec spec;

    // ---- 变形
    private WindowMotion genie;
    private final Genie.Fit fit = new Genie.Fit();
    private final float[] rowGeo = new float[Genie.ROWS * 3];
    private final double[] normW = new double[Genie.ROWS];
    private final double[] normC = new double[Genie.ROWS];
    private float viewportW;
    private float viewportH;
    private float cornerPx;
    private boolean genieWrote;
    private boolean needsClear;
    private long clearLayerId;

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
        begin(layerId, s, x, y, vs, vx, vy, tau, spec, false, 0f, 0f, 0f, 1f);
    }

    /**
     * 开始接管，可带变形。
     *
     * @param genieOn   是否驱动变形（还要求合成器确实打过补丁，见 {@link MotionRuntime}）
     * @param viewportW 图层视口宽（px）。打开动画的终点是全屏，所以取显示尺寸
     * @param viewportH 图层视口高（px）
     * @param cornerPx  形状的圆角半径上限（px），随窗口长满而收到 0
     * @param speed     整体速度倍率（> 1 更快）
     */
    public void begin(long layerId, float s, float x, float y,
                      double vs, double vx, double vy, long tau, MotionSpec spec,
                      boolean genieOn, float viewportW, float viewportH, float cornerPx,
                      float speed) {
        this.layerId = layerId;
        this.active = true;
        this.startTau = tau;
        this.lastTau = tau;
        this.spec = spec;
        this.needsClear = false;
        this.genieWrote = false;
        this.viewportW = viewportW;
        this.viewportH = viewportH;
        this.cornerPx = cornerPx;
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
        if (speed > 0f) {
            response /= speed;
        }
        if (response < 0.08f) {
            response = 0.08f;
        }
        if (response > 0.8f) {
            response = 0.8f;
        }
        // 目标恒为单位矩阵：全屏。
        scale.start(s, vs, 1.0, tau, response, 1.0);
        tx.start(x, vx, 0.0, tau, response, 1.0);
        ty.start(y, vy, 0.0, tau, response, 1.0);
        HLog.v(String.format("接管 layer=%d：s=%.3f→1, (%.0f, %.0f)→0, response=%.0f ms%s",
                layerId, s, x, y, response * 1000, genieOn ? "，带变形" : ""));

        genie = null;
        if (genieOn && viewportW > 1f && viewportH > 1f && s > 0.02f) {
            // 窗口在屏幕上的矩形：矩阵把图层坐标 p 映到 s·p + (x, y)，图层原点即视口左上角。
            Rect from = new Rect(x, y, x + s * viewportW, y + s * viewportH);
            Rect to = new Rect(0f, 0f, viewportW, viewportH);
            // 慢行在哪一侧：图标位置我们不知道，用「窗口此刻的中心」近似 —— 打开动画里窗口
            // 正是从图标长出来的，中心离图标还不远。
            double g = Genie.g(from.centerY(), to);
            genie = new WindowMotion(Genie.ROWS);
            genie.start(from, to, vx, vy, vs * viewportW, tau, spec.windowParams(), g, true, spec);
            genie.evaluate(tau, spec);
        }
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

    /** 变形是否就绪（这一段接管带着 9 行模型）。 */
    public boolean genieReady() {
        return active && genie != null;
    }

    /** 结束之后是否还欠一次显式清除。 */
    public boolean needsClear() {
        return needsClear;
    }

    public long clearLayerId() {
        return clearLayerId;
    }

    public void cleared() {
        needsClear = false;
    }

    public void evaluate(long tau) {
        if (!active) {
            return;
        }
        lastTau = tau;
        scale.evaluate(tau);
        tx.evaluate(tau);
        ty.evaluate(tau);
        if (genie != null) {
            genie.evaluate(tau, spec);
        }
    }

    /**
     * 把这一帧的形状写进调用方那个事务 —— 与矩阵、裁剪同帧生效。
     *
     * <p>形状以<b>图层自己的视口</b>为单位（着色器里的 rect 就是视口），所以先把屏幕空间的逐行
     * 几何按当前矩阵反变换回图层坐标，再拟合到两行。
     *
     * @return 这一帧是否真的写了
     */
    public boolean writeGenie(SurfaceControl.Transaction transaction, SurfaceControl sc) {
        if (!active || genie == null || transaction == null || sc == null) {
            return false;
        }
        double s = scale.value();
        if (s < 0.02 || viewportW < 1f) {
            return false;
        }
        double tX = tx.value();
        genie.rowGeometry(rowGeo);
        Genie.Fit f = Genie.fitLayerSpace(rowGeo, Genie.ROWS, s, tX, viewportW, normW, normC, fit);
        if (f.blend == 0) {
            // 退化（这一帧没有变形）：不写，保持上一帧的形状，别在窗口上凭空造一个形状。
            return false;
        }
        float wTop = clamp((float) f.topWidth, 0.02f, 1f);
        float wBottom = clamp((float) f.bottomWidth, 0.02f, 1f);
        // 着色器只保留「漏斗」两参数编码（方向 + 最窄宽度）；中心偏移在接管路径里本来就
        // 接近 0，且这条路径在本固件（缩放写入 0）不会触发。与 LayerWatch.applyShape 共用
        // Sf.setGenie 的 Android 16 实际映射（width/height 非 0、-12345 标记、maxAmount 占位）。
        float narrow = f.blend >= 0 ? wBottom : wTop;
        // 圆角随窗口长满而收到 0：全屏的窗口不该有圆角。
        float radius = cornerPx * clamp(1f - (float) s, 0f, 1f);
        float outW = viewportW > 1f ? viewportW : 1080f;
        float outH = viewportH > 1f ? viewportH : 2400f;
        boolean ok = Sf.setGenie(transaction, sc, outW, outH,
                narrow, f.blend >= 0 ? 1f : -1f, radius / Math.min(outW, outH));
        if (ok) {
            genieWrote = true;
        }
        return ok;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public boolean settled() {
        return active && scale.isSettled(0.004) && tx.isSettled(1.0) && ty.isSettled(1.0);
    }

    public void end(String why) {
        if (active) {
            HLog.v("接管结束（" + why + "）：" + elapsedMs() + " ms");
            if (genieWrote) {
                // 写进别人图层的属性必须由写入方清除，否则这个应用此后的每次开关都被残留形状裁掉。
                needsClear = true;
                clearLayerId = layerId;
            }
        }
        active = false;
        genie = null;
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
