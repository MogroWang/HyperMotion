import com.mws.hypermotion.core.Genie;
import com.mws.hypermotion.core.GenieMesh;
import com.mws.hypermotion.core.MotionSpec;
import com.mws.hypermotion.core.Rect;
import com.mws.hypermotion.core.WindowMotion;

/**
 * 演示页（{@code ui/DemoView}）与手感预览（{@code ui/MotionPreview}）背后那套用法的主机断言。
 *
 * <p>那两个文件是 Android 的 View，主机上编译不了；但它们「怎么用 core」是有对错之分的 ——
 * 交给 {@link WindowMotion} 的 g 要不要取反、打开时哪些通道乘因子、关闭时远端行有没有被钳住、
 * 打断时每一行自己的位置与速度在不在 —— 这些都在 core 上，所以能在这里钉住。
 *
 * <p>1.3.x 的演示页把原始 g 直接当成最终因子给了 {@code Genie.factor}，于是打开时靠近图标的那一行
 * 反而领先（文章要的是滞后），可见的表现是打开时窗口「从远端炸开」。现在取反在
 * {@code WindowMotion.rowG} 里做：调用方给原始 g（{@link Genie#g}），谁也不用自己记方向。
 *
 * <p>接入：{@code tools/host_test.sh} 第 2 步之后加
 *
 * <pre>
 *   javac -nowarn --release 8 -cp "$OUT/core" -d "$OUT/test" "$HERE/DemoTest.java"
 *   java -cp "$OUT/core:$OUT/test" DemoTest
 * </pre>
 *
 * （它只依赖 core，与 HostTest 共用同一个编译产物目录。）
 */
public final class DemoTest {

    private static int pass = 0;
    private static int fail = 0;

    /** 与演示页同一个网格行数：24 行。 */
    private static final int ROWS = 24;
    private static final float SCREEN_W = 1080f;
    private static final float SCREEN_H = 2400f;
    /** 一段飞行看 100 ms 之后的样子：变形最明显、还没开始收尾。 */
    private static final long T = 100_000_000L;

    public static void main(String[] args) {
        MotionSpec spec = new MotionSpec();
        Rect full = new Rect(0f, 0f, SCREEN_W, SCREEN_H);
        // 底部的一个图标（中心 540,2200，边长 188）：g > 0，图标在窗口下端。
        Rect icon = new Rect(446f, 2106f, 634f, 2294f);

        openingLags(spec, full, icon);
        closingNarrows(spec, full, icon);
        interruptKeepsRows(spec, full, icon);
        releaseHandsVelocities(spec, full, icon);
        meshFollowsShape(spec, full, icon);

        System.out.println();
        if (fail == 0) {
            System.out.println("演示用法 " + pass + " 项全部通过");
        } else {
            System.out.println(fail + " 项失败 / " + (pass + fail) + " 项");
            System.exit(1);
        }
    }

    /**
     * 打开：m = 0.231 作用于该行的<b>全部</b>弹簧，靠近图标的一行整体滞后。
     * 对照是一次 g = 0 的飞行（完全不形变）。
     */
    private static void openingLags(MotionSpec spec, Rect full, Rect icon) {
        System.out.println("D1. 打开：靠近图标的一行整体滞后（全部弹簧）");
        double g = Genie.g(icon.centerY(), full);
        check("图标在窗口下端时 g > 0", g > 0.5, String.format("g=%.4f", g));

        WindowMotion m = new WindowMotion(ROWS);
        m.start(icon, full, 0, 0, 0, 0L, params(spec), g, true, spec);
        m.evaluate(T, spec);
        float[] geo = geometry(m);

        WindowMotion flat = new WindowMotion(ROWS);
        flat.start(icon, full, 0, 0, 0, 0L, params(spec), 0.0, true, spec);
        flat.evaluate(T, spec);
        float[] flatGeo = geometry(flat);

        float nearW = geo[(ROWS - 1) * 3 + 1];
        float farW = geo[1];
        float flatW = flatGeo[1];
        check("靠近图标的一行更窄（滞后于窗口）", nearW < flatW - 5f,
                String.format("近端 %.1f / 窗口 %.1f", nearW, flatW));
        check("远端的一行更宽（领先于窗口）", farW > flatW + 5f,
                String.format("远端 %.1f / 窗口 %.1f", farW, flatW));

        // 纵向也乘了因子：各行的样本点不再落在一条直线上（对照 g = 0 的飞行是线性的）。
        double maxDy = 0;
        for (int i = 0; i < ROWS; i++) {
            maxDy = Math.max(maxDy, Math.abs(geo[i * 3 + 2] - flatGeo[i * 3 + 2]));
        }
        check("纵向的弹簧也参与（m=0.231 作用于全部弹簧）", maxDy > 20.0,
                String.format("max|Δy| = %.1f px", maxDy));

        // 图标在窗口上端时方向反过来：靠近图标的是第 0 行。
        Rect top = new Rect(446f, 106f, 634f, 294f);
        double gTop = Genie.g(top.centerY(), full);
        WindowMotion up = new WindowMotion(ROWS);
        up.start(top, full, 0, 0, 0, 0L, params(spec), gTop, true, spec);
        up.evaluate(T, spec);
        float[] geoUp = geometry(up);
        check("图标在上端时也是靠近它的那一行滞后", geoUp[1] < geoUp[(ROWS - 1) * 3 + 1] - 5f,
                String.format("近端行(0) %.1f / 远端行 %.1f", geoUp[1],
                        geoUp[(ROWS - 1) * 3 + 1]));
    }

    /**
     * 关闭：m = 0.45 只作用于水平的中心与宽度；靠近图标的行先收窄，上下边缘不受影响；
     * 远端行的因子限制在 1 以内，使它们与窗口同时落地。
     */
    private static void closingNarrows(MotionSpec spec, Rect full, Rect icon) {
        System.out.println("D2. 关闭：只有水平在变形，远端行封顶 1");
        double g = Genie.g(icon.centerY(), full);

        WindowMotion m = new WindowMotion(ROWS);
        m.start(full, icon, 0, 0, 0, 0L, params(spec), g, false, spec);
        m.evaluate(T, spec);
        float[] geo = geometry(m);

        WindowMotion flat = new WindowMotion(ROWS);
        flat.start(full, icon, 0, 0, 0, 0L, params(spec), 0.0, false, spec);
        flat.evaluate(T, spec);
        float[] flatGeo = geometry(flat);

        float nearW = geo[(ROWS - 1) * 3 + 1];
        float farW = geo[1];
        float flatW = flatGeo[1];
        check("靠近图标的一行先收窄", nearW < flatW - 20f,
                String.format("近端 %.1f / 窗口 %.1f", nearW, flatW));
        check("远端行与窗口同时（因子封顶在 1）", Math.abs(farW - flatW) < 0.5f,
                String.format("远端 %.3f / 窗口 %.3f", farW, flatW));
        near("远端行的宽度就是窗口自己的宽度", farW, (float) m.width(), 0.5);
        check("因子本身不超过 1",
                Genie.factor(g, 1.0, false) <= 1.0 + 1e-12,
                String.format("f(ν=1)=%.6f", Genie.factor(g, 1.0, false)));

        double maxDy = 0;
        for (int i = 0; i < ROWS; i++) {
            maxDy = Math.max(maxDy, Math.abs(geo[i * 3 + 2] - flatGeo[i * 3 + 2]));
        }
        check("上下边缘不受影响（纵向一行都没动）", maxDy < 0.01,
                String.format("max|Δy| = %.6f px", maxDy));
    }

    /**
     * 打断：换一个终点（以及在飞的行数、方向），每一行都从<b>自己</b>当下的位置与速度出发。
     * 只看窗口整体的 {@code velocityY()} 不够 —— 掉一行速在画面上就是某一行「顿一下」。
     */
    private static void interruptKeepsRows(MotionSpec spec, Rect full, Rect icon) {
        System.out.println("D3. 打断：逐行的位置与速度都保留");
        double g = Genie.g(icon.centerY(), full);
        WindowMotion m = new WindowMotion(ROWS);
        m.start(icon, full, 0, -600, 0, 0L, params(spec), g, true, spec);
        long t = 60_000_000L;
        m.evaluate(t, spec);
        float[] geoBefore = geometry(m);
        float[] velBefore = velocity(m);

        // 与演示页的「飞回途中再点一下」相同：换 params、换方向（打开改成关闭）、换终点。
        WindowMotion.Params faster = params(spec, 0.22, 0.22, 0.28);
        m.interrupt(new Rect(icon), t, faster, g, false);
        m.evaluate(t, spec);
        float[] geoAfter = geometry(m);
        float[] velAfter = velocity(m);

        double dPos = 0;
        double dVel = 0;
        for (int i = 0; i < ROWS * 3; i++) {
            dPos = Math.max(dPos, Math.abs(geoAfter[i] - geoBefore[i]));
            dVel = Math.max(dVel, Math.abs(velAfter[i] - velBefore[i]));
        }
        check("打断后逐行位置连续", dPos < 0.5, String.format("max|Δpx| = %.4f", dPos));
        check("打断后逐行速度连续", dVel < 1.0, String.format("max|Δv| = %.4f px/s", dVel));

        // 新的轨迹确实生效了：继续往前走，它应当回到新终点（图标）上，而不是继续朝全屏。
        m.evaluate(t + 2_000_000_000L, spec);
        check("打断后落到新终点（图标）上", m.isSettled(spec)
                        && Math.abs(m.rect.width() - icon.width()) < 2f,
                String.format("settled=%s w=%.1f", m.isSettled(spec), m.rect.width()));

        // 方向不变（打开→打开）的打断同样连续。
        WindowMotion m2 = new WindowMotion(ROWS);
        m2.start(icon, full, 0, 0, 0, 0L, params(spec), g, true, spec);
        m2.evaluate(t, spec);
        float[] p0 = geometry(m2);
        float[] v0 = velocity(m2);
        m2.interrupt(new Rect(full), t, faster, g, true);
        m2.evaluate(t, spec);
        float[] p1 = geometry(m2);
        float[] v1 = velocity(m2);
        double dp = 0;
        double dv = 0;
        for (int i = 0; i < ROWS * 3; i++) {
            dp = Math.max(dp, Math.abs(p1[i] - p0[i]));
            dv = Math.max(dv, Math.abs(v1[i] - v0[i]));
        }
        check("同方向的打断也不跳", dp < 0.5 && dv < 1.0,
                String.format("max|Δpx|=%.4f max|Δv|=%.4f", dp, dv));
    }

    /**
     * 松手：手指的速度按链式法则换成窗口三条通道的速度，交给弹簧 —— 一个都不能是 0。
     * （1.3.x 的演示页在这里把 x 方向写死成 0：图标不在屏幕正中时窗口的横移在松手那一帧掉速。）
     */
    private static void releaseHandsVelocities(MotionSpec spec, Rect full, Rect icon) {
        System.out.println("D4. 松手：三条通道的速度都交进弹簧");
        double g = Genie.g(icon.centerY(), full);
        double vx = -900.0;
        double vy = -5200.0;
        double vw = -3100.0;
        WindowMotion m = new WindowMotion(ROWS);
        m.start(full, icon, vx, vy, vw, 0L, params(spec), g, false, spec);
        m.evaluate(0L, spec);
        near("窗口 x 的速度就是传到的那一个", m.velocityX(), vx, 1e-6);
        near("窗口 y 的速度就是传到的那一个", m.velocityY(), vy, 1e-6);
        float[] vel = velocity(m);
        check("每一行都拿到了 x 速度", Math.abs(vel[0] - vx) < 1.0,
                String.format("row0 vx=%.1f", vel[0]));
        check("每一行都拿到了宽度速度", Math.abs(vel[1] - vw) < 1.0,
                String.format("row0 vw=%.1f", vel[1]));
        check("每一行都拿到了 y 速度", Math.abs(vel[2] - vy) < 1.0,
                String.format("row0 vy=%.1f", vel[2]));

        // 往后的帧是闭式求值：第一帧的速度只能连续地变，不能在松手那一帧突然变成 0。
        m.evaluate(8_000_000L, spec);
        double v1 = m.velocityY();
        check("松手后第一帧速度连续（没有突变）", v1 != vy && Math.abs(v1 - vy) < 4500.0,
                String.format("v0=%.1f → v1=%.1f", vy, v1));
    }

    /** 画出来的形状：两行模型摊成顶点，必须落在 rect 里、逐行向下，而且确实在变形。 */
    private static void meshFollowsShape(MotionSpec spec, Rect full, Rect icon) {
        System.out.println("D5. 两行模型 → 绘制顶点，与 24 行几何一致");
        double g = Genie.g(icon.centerY(), full);
        WindowMotion m = new WindowMotion(ROWS);
        m.start(icon, full, 0, 0, 0, 0L, params(spec), g, true, spec);
        m.evaluate(T, spec);
        Rect r = m.rect;
        float[] shape = m.genieShape();
        int cols = 6;
        int rows = 48;
        float[] mesh = new float[(rows + 1) * (cols + 1) * 2];
        int n = GenieMesh.verts(mesh, r.left, r.top, r.width(), r.height(),
                shape[0], shape[2], shape[1], shape[3], m.genieSign, cols, rows);
        check("顶点数与数组长度一致", n == mesh.length, n + " / " + mesh.length);

        boolean finite = true;
        boolean inside = true;
        boolean down = true;
        for (int j = 0; j <= rows; j++) {
            for (int i = 0; i <= cols; i++) {
                int k = (j * (cols + 1) + i) * 2;
                float x = mesh[k];
                float y = mesh[k + 1];
                if (Float.isNaN(x) || Float.isNaN(y) || Float.isInfinite(x)
                        || Float.isInfinite(y)) {
                    finite = false;
                }
                if (x < r.left - 0.51f || x > r.right + 0.51f
                        || y < r.top - 0.51f || y > r.bottom + 0.51f) {
                    inside = false;
                }
                if (j > 0 && y < mesh[(j - 1) * (cols + 1) * 2 + i * 2 + 1] - 1e-3f) {
                    down = false;
                }
            }
        }
        check("顶点全部有限", finite);
        check("顶点都在 rect 之内", inside);
        check("顶点逐行向下（行序不颠倒）", down);

        check("确实在变形（两端宽度不同）", Math.abs(shape[0] - shape[2]) > 0.02,
                String.format("wTop=%.4f wBottom=%.4f", shape[0], shape[2]));

        // 顶行左边缘：顶点数组与 GenieMesh.rowLeft 必须是同一个数。
        double wTop = GenieMesh.width(shape[0], shape[2], m.genieSign, 0.0);
        double cTop = GenieMesh.center(shape[1], shape[3], m.genieSign, 0.0);
        float wantLeft = GenieMesh.rowLeft(r.left, r.width(), wTop, cTop);
        near("顶行的左边缘与形状一致", mesh[0], wantLeft, 0.01);
        float wantRight = GenieMesh.rowRight(r.left, r.width(), wTop, cTop);
        near("顶行的右边缘与形状一致", mesh[cols * 2], wantRight, 0.01);
        near("底行的 y 就是 rect 的下沿", mesh[(rows) * (cols + 1) * 2 + 1], r.bottom, 0.01);
    }

    // ---------------------------------------------------------------- 小工具

    private static WindowMotion.Params params(MotionSpec spec) {
        return params(spec, spec.positionResponse, spec.scaleResponse, spec.layoutResponse);
    }

    private static WindowMotion.Params params(MotionSpec spec, double pos, double scale,
                                              double layout) {
        return new WindowMotion.Params(
                new WindowMotion.SpringParams(spec.damping, pos),
                new WindowMotion.SpringParams(spec.damping, scale),
                new WindowMotion.SpringParams(spec.damping, layout));
    }

    private static float[] geometry(WindowMotion m) {
        float[] out = new float[ROWS * 3];
        m.rowGeometry(out);
        return out;
    }

    private static float[] velocity(WindowMotion m) {
        float[] out = new float[ROWS * 3];
        m.rowVelocity(out);
        return out;
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  [ok ] " + name + (detail.isEmpty() ? "" : "  (" + detail + ")"));
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail.isEmpty() ? "" : "  (" + detail + ")"));
        }
    }

    private static void check(String name, boolean ok) {
        check(name, ok, "");
    }

    private static void near(String name, double got, double want, double tol) {
        check(name, Math.abs(got - want) <= tol,
                String.format("got %.4f, want %.4f ±%g", got, want, tol));
    }
}
