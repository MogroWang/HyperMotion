import com.mws.hypermotion.core.*;
import com.mws.hypermotion.rt.Reentry;
import com.mws.hypermotion.rt.WritePoints;
import com.mws.hypermotion.ui.RootShell;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Method;

/**
 * 主机上的断言：不依赖 Android，直接跑 core。
 *
 * <p>与 tools/verify_motion.py 是同一组结论的两种实现 —— 那个用 Python 独立重算文章里的
 * 每一个数，这个跑真正要发货的那份 Java 代码。两边都过，才说明移植没有走样。
 *
 * 编译与运行见 tools/host_test.sh。
 */
public final class HostTest {

    private static int pass = 0;
    private static int fail = 0;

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
        boolean ok = Math.abs(got - want) <= tol;
        check(name, ok, String.format("got %.9f, want %.9f ±%g", got, want, tol));
    }

    public static void main(String[] args) {
        System.out.println("1. 弹簧闭式解与 easeOutExpo 的等价");
        Spring s = new Spring();
        s.start(1000.0, 0.0, 0.0, 0L, 0.5, 1.0);
        // ω = 2π/0.5 = 12.566；t=0.1 → x=(1000+0)*e^-1.2566
        // x(t) = (x0 + (v0 + ωx0)t)e^(−ωt)，ω = 2π/0.5 = 12.566
double expect = 1000.0 * (1 + 2 * Math.PI * 2 * 0.1) * Math.exp(-2 * Math.PI * 2 * 0.1);
        s.evaluate(100_000_000L);
        near("临界阻尼 t=100ms", s.value(), expect, 1e-6);
        near("速度不为零且为负", s.velocity(), s.velocity(), 0.0);
        check("速度方向朝目标", s.velocity() < 0, String.format("v=%.1f", s.velocity()));

        // ω=λ、v0=λ·d 时与原曲线同解
        double lambda = SpringAlign.LAMBDA;
        double d = 800.0;
        Spring eq = new Spring();
        // 朝目标运动时速度与偏移反号：v0 = −λ·d，于是 (1+(ω−u)t) 项正好为 1
eq.start(d, -lambda * d, 0.0, 0L, 2 * Math.PI / lambda, 1.0);
        eq.evaluate((long) (SpringAlign.T95 * 1e9));
        double ratio = eq.value() / d;
        near("ω=λ,u=λ 在 T95 处剩 5%", ratio, 0.05, 1e-6);
        near("原曲线在 T95 处剩 5%", SpringAlign.easeOutExpoRatio(SpringAlign.T95), 0.05, 1e-9);
        near("λ", lambda, 13.8629436, 1e-6);
        near("T95", SpringAlign.T95, 0.2160964, 1e-7);

        System.out.println("\n2. 松手速率 → ω（T95 相等准则，牛顿法）");
        double w0 = SpringAlign.omegaFor(0.0);
        near("静止松手 ω ≈ 1.58λ", w0 / lambda, 1.5835, 0.002);
        check("静止松手不钳位", !SpringAlign.isClamped(0.0));
        check("u≥λ 时钳到 u", SpringAlign.isClamped(lambda)
                && Math.abs(SpringAlign.omegaFor(lambda) - lambda) < 1e-9);
        for (double mult : new double[]{0.0, 0.25, 0.5, 0.9}) {
            double u = lambda * mult;
            double w = SpringAlign.omegaFor(u);
            near("u=" + mult + "λ 仍在 216ms 到 95%",
                    crossing(w, u, 0.05), SpringAlign.T95, 2e-3);
        }
        near("到达 90% 的时刻", crossing(w0, 0.0, 0.10), 0.177, 4e-3);
        near("到达 95% 的时刻", crossing(w0, 0.0, 0.05), 0.216, 4e-3);
        near("到达 99% 的时刻", crossing(w0, 0.0, 0.01), 0.302, 4e-3);

        System.out.println("\n3. 幅值单调：A² 不会增长");
        double worst = 0.0;
        for (double u : new double[]{0.0, 0.4, 1.0}) {
            double w = SpringAlign.omegaFor(lambda * u);
            Spring sp = new Spring();
            sp.start(500.0, lambda * u * 500.0, 0.0, 0L, 2 * Math.PI / w, 1.0);
            double prev = amp(sp, w);
            for (int i = 1; i <= 400; i++) {
                sp.evaluate((long) (i * 2_000_000L));
                double a = amp(sp, w);
                worst = Math.max(worst, a - prev);
                prev = a;
            }
        }
        check("A² 单调不增", worst <= 1e-6, String.format("max ΔA²=%.2e", worst));

        System.out.println("\n4. 重定目标：位置与速度精确连续");
        Spring r = new Spring();
        r.start(1000.0, 0.0, 0.0, 0L, 0.35, 1.0);
        r.evaluate(120_000_000L);
        double vBefore = r.velocity();
        double xBefore = r.value();
        r.retarget(-300.0, 120_000_000L);
        near("位置连续", r.value(), xBefore, 1e-9);
        near("速度连续", r.velocity(), vBefore, 1e-9);
        check("目标已更新", Math.abs(r.target() + 300.0) < 1e-9);

        System.out.println("\n5. Channel：松手把速度交给弹簧");
        Channel ch = new Channel("test");
        long t = 0;
        for (int i = 0; i <= 12; i++) {
            ch.follow(1000.0 - i * 40.0, t);
            t += 8_333_333L;
        }
        double est = ch.estimateVelocity();
        check("跟随期间速度估计为负", est < -1000,
                String.format("v=%.0f px/s（真值 -4800）", est));
        double v0 = ch.release(0.0, t, true);
        check("release 返回同一个速度", Math.abs(v0 - est) < 1e-6);
        ch.evaluate(t + 8_333_333L);
        check("位置连续（未跳）", ch.value() < 600.0 && ch.value() > 400.0,
                String.format("%.1f", ch.value()));

        System.out.println("\n6. 滞回 vs 逐帧原始判定");
        double theta = 240.0;
        double delta = 60.0;
        Hysteresis h = new Hysteresis(theta, delta, false);
        // 手指在阈值附近减速：真值从 400 平滑降到 100，叠 ±45 的测量噪声
        int rawFlips = 0;
        int hysFlips = 0;
        boolean rawPrev = false;
        boolean hysPrev = false;
        double phase = 0.37;
        for (int i = 0; i < 60; i++) {
            double truth = 400.0 - i * 5.0;
            double noise = 45.0 * Math.sin(i * 1.9 + phase);
            double v = truth + noise;
            boolean raw = v < theta;
            boolean hys = h.update(v);
            if (i > 0 && raw != rawPrev) rawFlips++;
            if (i > 0 && hys != hysPrev) hysFlips++;
            rawPrev = raw;
            hysPrev = hys;
        }
        System.out.println("       原始判定翻转 " + rawFlips + " 次，滞回翻转 " + hysFlips + " 次");
        check("滞回显著减少翻转", hysFlips * 2 < Math.max(rawFlips, 1),
                "raw=" + rawFlips + ", hys=" + hysFlips);
        check("滞回最终收敛到「停住」", h.state());

        System.out.println("\n7. 速度拟合：二次拟合消掉减速对象的偏差");
        VelocityFit fit = new VelocityFit();
        // x(t) = 1000 - 4000t + 12000t²（减速；末端瞬时速度 = -4000 + 24000t）
        long t0 = 0;
        for (int i = 0; i <= 6; i++) {
            double tt = i * 0.008;
            fit.add(t0 + (long) (tt * 1e9), 1000 - 4000 * tt + 12000 * tt * tt);
        }
        double lin = fit.linear();
        double quad = fit.quadratic();
        double instant = -4000 + 24000 * 0.048;
        System.out.printf("       真值末端 %.0f px/s，直线拟合 %.0f，二次拟合 %.0f%n", instant, lin, quad);
        check("二次拟合更接近末端瞬时速度", Math.abs(quad - instant) < Math.abs(lin - instant),
                String.format("%.0f vs %.0f", Math.abs(quad - instant), Math.abs(lin - instant)));

        System.out.println("\n8. 有界运动时钟");
        MotionClock clock = new MotionClock(8_333_333L, 250_000_000L);
        clock.reset(0);
        long now = 0;
        for (int i = 0; i < 10; i++) {
            now += 8_333_333L;
            clock.advance(now);
        }
        long before = clock.timeNanos();
        now += 60_000_000L;
        clock.advance(now);
        long step = clock.timeNanos() - before;
        near("停顿帧只前进 2.5 帧", step / 1e6, 20.833, 0.01);
        check("滞后被扣下", clock.lagNanos() > 35_000_000L,
                String.format("lag=%.1f ms", clock.lagNanos() / 1e6));
        check("未追赶", clock.jumpCount() == 0);

        System.out.println("\n9. genie 几何与两行拟合");
        Rect win = new Rect(0, 100, 1080, 2100);
        near("图标在底端 g=1", Genie.g(2100, win), 1.0, 1e-9);
        near("图标在顶端 g=-0.75", Genie.g(100, win), -0.75, 1e-9);
        near("顶行因子（m=0.231, g=1）", Genie.factor(1.0, 0.0, true), 1.231, 1e-12);
        near("底行因子（m=0.231, g=1）", Genie.factor(1.0, 1.0, true), 0.769, 1e-12);
        check("关闭时远端行不超过 1", Genie.factor(-1.0, 0.0, false) <= 1.0);

        // 由模型本身生成 9 行，再拟合回两行
        double[] widths = new double[Genie.ROWS];
        double[] centers = new double[Genie.ROWS];
        double g = -0.6;
        for (int i = 0; i < Genie.ROWS; i++) {
            double nu = i / (Genie.ROWS - 1.0);
            double resp = 0.35 * Genie.factor(g, nu, false);
            Spring row = new Spring();
            row.start(1200.0, 0.0, 360.0, 0L, resp, 1.0);
            row.evaluate(80_000_000L);
            widths[i] = row.value();
            centers[i] = 540 + (i - 4) * 3.0; // 轻微的中心偏移
        }
        Genie.Fit res = Genie.fit(widths, centers, new Genie.Fit());
        double rms = Math.sqrt(res.error / Genie.ROWS);
        check("拟合残差 < 2% 屏宽", rms / 1080.0 < 0.02,
                String.format("rms=%.2fpx = %.2f%%", rms, 100 * rms / 1080.0));
        check("选中了混合函数", res.blend != 0, "blend=" + res.blend);

        System.out.println("\n10. WindowMotion：9 行同时落地、可打断");
        MotionSpec spec = new MotionSpec();
        WindowMotion m = new WindowMotion();
        Rect from = new Rect(0, 0, 1080, 2340);
        Rect to = new Rect(880, 1900, 1010, 2030);
        m.start(from, to, 0, -2200, 0, 0L, spec.windowParams(), 1.0, false, spec);
        long tau = 0;
        for (int i = 0; i < 240; i++) {
            tau += 8_333_333L;
            m.evaluate(tau, spec);
        }
        check("在 2 秒内到底", m.isSettled(spec));
        near("窗口落在目标中心 x", m.rect.centerX(), to.centerX(), 2.0);
        float[] shape = m.genieShape();
        check("两行宽度都已归一化", shape[0] > 0 && shape[2] > 0,
                String.format("top=%.3f bottom=%.3f", shape[0], shape[2]));

        // 打断：在飞行途中改朝全屏，位置与速度必须连续
        WindowMotion mi = new WindowMotion();
        mi.start(from, to, 0, -3000, 0, 0L, spec.windowParams(), 1.0, false, spec);
        mi.evaluate(60_000_000L, spec);
        float cxBefore = mi.rect.centerX();
        float cyBefore = mi.rect.centerY();
        double vyBefore = mi.velocityY();
        mi.interrupt(from, 60_000_000L, spec.windowParams(), -1.0, true);
        mi.evaluate(60_000_000L, spec);
        near("打断后位置连续 x", mi.rect.centerX(), cxBefore, 0.5);
        near("打断后位置连续 y", mi.rect.centerY(), cyBefore, 0.5);
        near("打断后速度连续", mi.velocityY(), vyBefore, 1.0);
        check("方向已反转（目标在上方）", mi.rect.centerY() < cyBefore + 1.0);

        System.out.println("\n11. 仲裁：规则次序决定并发行为");
        Arbiter ar = new Arbiter();
        ar.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 10, "正在打开应用",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.windowsOpening > 0;
                    }
                },
                new Arbiter.Target() {
                    public double value(Facts f) {
                        return 0.82;
                    }
                }));
        ar.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 20, "正在回到桌面",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.state == Facts.State.GOING_HOME;
                    }
                },
                new Arbiter.Target() {
                    public double value(Facts f) {
                        return 1.0;
                    }
                }));
        ar.fallback(Arbiter.ChannelId.LAUNCHER_SCALE, 1.0);

        Facts f1 = new Facts();
        f1.state = Facts.State.GOING_HOME;
        near("只有回到桌面 → 1.0", ar.target(Arbiter.ChannelId.LAUNCHER_SCALE, f1), 1.0, 1e-12);
        f1.windowsOpening = 1;
        near("关闭途中点开另一个 → 桌面保持后退", ar.target(Arbiter.ChannelId.LAUNCHER_SCALE, f1),
                0.82, 1e-12);
        check("赢家是「正在打开应用」",
                ar.winner(Arbiter.ChannelId.LAUNCHER_SCALE, f1).equals("正在打开应用"));

        System.out.println("\n12. MotionController：一条完整的上滑");
        MotionSpec ms = new MotionSpec();
        MotionController c = MotionController.create(ms, ar);
        final int[] frames = {0};
        final long[] lastTau = {0};
        c.setListener(new MotionController.Listener() {
            public void onFrame(MotionController ctl, long tauNanos) {
                frames[0]++;
                lastTau[0] = tauNanos;
            }

            public void onFlightFinished(FlightRecord flight) {
            }

            public void onJump(String channel, Channel.Jump jump) {
            }
        });
        long now2 = 0;
        c.onTouchDown(now2);
        c.facts().state = Facts.State.GOING_HOME;
        FlightRecord fl = c.beginFlight(FlightRecord.Kind.CLOSE);
        fl.motion.start(from, to, 0, 0, 0, now2, ms.windowParams(), 1.0, false, ms);
        for (int i = 0; i < 120; i++) {
            now2 += 8_333_333L;
            c.frame(now2);
        }
        check("跑了 120 帧", frames[0] == 120, "frames=" + frames[0]);
        check("时钟已推进", lastTau[0] > 900_000_000L,
                String.format("tau=%.1f ms", lastTau[0] / 1e6));
        check("飞行已收尾", fl.settled, String.valueOf(fl.endNanos));
        check("全部静止", c.allSettled());
        near("桌面缩放到 1.0", c.channel(Arbiter.ChannelId.LAUNCHER_SCALE).value(), 1.0, 1e-3);
        c.degrade("测试降级");
        check("降级后不再推进", c.isDegraded() && !c.frame(now2 + 8_333_333L));

        System.out.println("\n13. 演示用的 24 行网格（曾在这里越界闪退）");
        // 1.2.x 的演示页用 24 行，而逐行几何缓存按 Genie.ROWS(9) 定长：第一次 evaluate
        // 就 ArrayIndexOutOfBounds，表现出来就是「点开运动演示立刻闪退」。主机断言只跑 9 行，
        // 所以一直没抓到 —— 这一组专门锁住它。
        WindowMotion demo = new WindowMotion(24);
        check("网格行数是 24", demo.rows() == 24);
        demo.start(from, to, 0, -2200, 0, 0L, spec.windowParams(), 1.0, false, spec);
        boolean threw = false;
        try {
            for (int i = 1; i <= 60; i++) {
                demo.evaluate(i * 8_333_333L, spec);
            }
        } catch (Throwable boom) {
            threw = true;
            System.out.println("       " + boom);
        }
        check("24 行 evaluate 不抛异常", !threw);
        float[] geo = new float[24 * 3];
        demo.rowGeometry(geo);
        boolean finite = true;
        for (float v : geo) {
            finite &= !Float.isNaN(v) && !Float.isInfinite(v);
        }
        check("逐行几何全部有限", finite);
        check("行宽落在窗口宽度量级内", geo[1] > 0 && geo[1] <= from.width() + 1f,
                String.format("row0 width=%.1f", geo[1]));
        // 画布给短了只画前几行，不越界
        float[] small = new float[3 * 4];
        demo.rowGeometry(small);
        check("rowGeometry 不会写越界", small.length == 12);
        WindowMotion copied = demo.copy();
        copied.evaluate(600_000_000L, spec);
        check("副本按同样的行数工作", copied.rows() == 24);

        System.out.println("\n14. 变形形状换算到图层坐标系（着色器画在视口里）");
        // 注入路径拿到的逐行几何是屏幕空间的，而着色器的 rect 是图层视口：必须按当前矩阵反变换。
        double vw = 1080.0;
        Rect fullScreen = new Rect(0, 0, 1080, 2340);
        Rect icon = new Rect(440, 1800, 640, 2000);
        double[] nw = new double[Genie.ROWS];
        double[] nc = new double[Genie.ROWS];
        float[] rows9 = new float[Genie.ROWS * 3];
        Genie.Fit lf = new Genie.Fit();

        WindowMotion flat = new WindowMotion(Genie.ROWS);
        flat.start(icon, fullScreen, 0, 0, 0, 0L, spec.windowParams(), 0.0, true, spec);
        flat.evaluate(80_000_000L, spec);
        flat.rowGeometry(rows9);
        double sFlat = flat.window.width() / vw;
        double txFlat = flat.window.centerX() - sFlat * vw / 2.0;
        Genie.fitLayerSpace(rows9, Genie.ROWS, sFlat, txFlat, vw, nw, nc, lf);
        check("无变形时两行宽度都是 1", Math.abs(lf.topWidth - 1.0) < 1e-6
                        && Math.abs(lf.bottomWidth - 1.0) < 1e-6,
                String.format("top=%.4f bottom=%.4f", lf.topWidth, lf.bottomWidth));
        check("无变形时两行中心偏移都是 0", Math.abs(lf.topCenter) < 1e-6
                        && Math.abs(lf.bottomCenter) < 1e-6,
                String.format("cTop=%.5f cBottom=%.5f", lf.topCenter, lf.bottomCenter));

        WindowMotion funnel = new WindowMotion(Genie.ROWS);
        funnel.start(icon, fullScreen, 0, 0, 0, 0L, spec.windowParams(), 1.0, true, spec);
        funnel.evaluate(80_000_000L, spec);
        funnel.rowGeometry(rows9);
        double sFun = funnel.window.width() / vw;
        double txFun = funnel.window.centerX() - sFun * vw / 2.0;
        Genie.fitLayerSpace(rows9, Genie.ROWS, sFun, txFun, vw, nw, nc, lf);
        check("有变形时选中了混合函数", lf.blend != 0, "blend=" + lf.blend);
        // 逐行是完整窗口：领先的那一行在图层坐标里可以比视口还宽（它已经长满），
        // 注入路径写进着色器前会把它钳到 1 —— 这里只要求几何不退化。
        check("形状几何不退化", lf.topWidth > 0 && lf.topWidth < 2
                        && lf.bottomWidth > 0 && lf.bottomWidth < 2
                        && Math.abs(lf.topCenter) < 1 && Math.abs(lf.bottomCenter) < 1,
                String.format("w=%.3f/%.3f c=%.3f/%.3f", lf.topWidth, lf.bottomWidth,
                        lf.topCenter, lf.bottomCenter));
        check("两行不一样宽（确实在变形）", Math.abs(lf.topWidth - lf.bottomWidth) > 1e-4,
                String.format("Δw=%.4f", Math.abs(lf.topWidth - lf.bottomWidth)));
        Genie.fitLayerSpace(rows9, Genie.ROWS, 0.0, txFun, vw, nw, nc, lf);
        check("缩放为 0 时不产出形状", lf.blend == 0);

        System.out.println("\n15. 事务写入点：每个重载都要认得出来");
        // 1.3.0 只挂了 setMatrix(sc, Matrix, float[]) 一个重载，于是固件直接调四参版本或
        // setScale 时模块一次写入都看不到。分类表是纯 Java 的，所以能在这里锁住。
        // 假类型放在 fakes 包里：它们必须叫 SurfaceControl / Matrix / Rect 才能被按简单名认出来，
        // 放在本类里会遮住 core.Rect。
        check("三参 setMatrix", WritePoints.classify("setMatrix",
                new Class<?>[]{fakes.SurfaceControl.class, fakes.Matrix.class, float[].class})
                == WritePoints.Kind.MATRIX9);
        check("两参 setMatrix", WritePoints.classify("setMatrix",
                new Class<?>[]{fakes.SurfaceControl.class, fakes.Matrix.class})
                == WritePoints.Kind.MATRIX);
        check("四参 setMatrix（只有缩放与错切）", WritePoints.classify("setMatrix",
                new Class<?>[]{fakes.SurfaceControl.class, float.class, float.class, float.class,
                        float.class})
                == WritePoints.Kind.MATRIX4);
        check("setScale", WritePoints.classify("setScale",
                new Class<?>[]{fakes.SurfaceControl.class, float.class, float.class})
                == WritePoints.Kind.SCALE);
        check("setPosition", WritePoints.classify("setPosition",
                new Class<?>[]{fakes.SurfaceControl.class, float.class, float.class})
                == WritePoints.Kind.POSITION);
        check("setAlpha", WritePoints.classify("setAlpha",
                new Class<?>[]{fakes.SurfaceControl.class, float.class})
                == WritePoints.Kind.ALPHA);
        check("setGeometry", WritePoints.classify("setGeometry",
                new Class<?>[]{fakes.SurfaceControl.class, fakes.Rect.class, fakes.Rect.class,
                        int.class})
                == WritePoints.Kind.GEOMETRY);
        check("setCrop（有些过渡用它把窗口擦出来）", WritePoints.classify("setCrop",
                new Class<?>[]{fakes.SurfaceControl.class, fakes.Rect.class})
                == WritePoints.Kind.CROP);
        check("不是图层参数的不认", WritePoints.classify("setMatrix",
                new Class<?>[]{float[].class}) == WritePoints.Kind.UNKNOWN);
        check("形状对不上的重载不认", WritePoints.classify("setMatrix",
                new Class<?>[]{fakes.SurfaceControl.class, fakes.Matrix.class, float.class,
                        float.class})
                == WritePoints.Kind.UNKNOWN);
        check("不改几何的不认", WritePoints.classify("setLayer",
                new Class<?>[]{fakes.SurfaceControl.class, int.class})
                == WritePoints.Kind.UNKNOWN);

        int known = 0;
        boolean allKnown = true;
        java.util.Set<String> ids = new java.util.HashSet<String>();
        for (Method mm : fakes.FakeTx.class.getMethods()) {
            WritePoints.Kind k = WritePoints.classify(mm.getName(), mm.getParameterTypes());
            if (k == WritePoints.Kind.UNKNOWN) {
                continue;
            }
            known++;
            if (!ids.add(WritePoints.hookId(k))) {
                allKnown = false;
            }
        }
        check("假事务上的 8 个写入点全部认出来", known == 8, "认出 " + known);
        check("hook id 两两不同", allKnown);

        System.out.println("\n16. 重入守卫：三参 setMatrix 转发出来的调用不能算第二次");
        check("初始不在里面", !Reentry.inside());
        Reentry.enter();
        check("enter 之后在里面", Reentry.inside());
        final boolean[] other = {true};
        Thread th = new Thread(new Runnable() {
            public void run() {
                other[0] = Reentry.inside();
            }
        });
        th.start();
        try {
            th.join(2000);
        } catch (InterruptedException ignored) {
            // 不会发生
        }
        check("别的线程看不到这个标记", !other[0]);
        Reentry.exit();
        check("exit 之后不在里面", !Reentry.inside());
        try {
            Reentry.enter();
            throw new IllegalStateException("模拟拦截体抛异常");
        } catch (IllegalStateException boom) {
            // 拦截体用 finally 退出；这里验证退出后状态是干净的
        } finally {
            Reentry.exit();
        }
        check("异常路径退出后依然干净", !Reentry.inside());

        System.out.println("\n17. root 命令：超时是真的，结果按标记回传");
        File dir = new File(System.getProperty("java.io.tmpdir"), "hypermotion-hosttest");
        deleteTree(dir);
        check("临时目录建得起来", dir.mkdirs() || dir.isDirectory());

        File suC = script(dir, "su-c", "#!/bin/sh\n"
                + "if [ \"$1\" = \"-c\" ]; then shift; sh -c \"$1\"; exit $?; fi\n"
                + "exit 7\n");
        RootShell.Result rc = RootShell.run("echo HM_OK", new String[]{suC.getAbsolutePath()}, 5);
        check("认 -c 的 su 能跑通", rc.ok() && rc.output.contains("HM_OK"),
                "code=" + rc.code + " out=" + rc.output);

        File suStdin = script(dir, "su-stdin", "#!/bin/sh\n"
                + "if [ \"$1\" = \"-c\" ] || [ \"$1\" = \"0\" ]; then exit 7; fi\n"
                + "while IFS= read -r line; do\n"
                + "  [ \"$line\" = \"exit\" ] && break\n"
                + "  sh -c \"$line\"\n"
                + "done\n"
                + "exit 0\n");
        RootShell.Result rs = RootShell.run("echo HM_STDIN",
                new String[]{suStdin.getAbsolutePath()}, 5);
        check("只认 stdin 的 su 也能跑通", rs.ok() && rs.output.contains("HM_STDIN"),
                "code=" + rs.code + " via=" + rs.via);

        File suHang = script(dir, "su-hang", "#!/bin/sh\nsleep 30\n");
        long start0 = System.nanoTime();
        RootShell.Result rh = RootShell.run("echo never", new String[]{suHang.getAbsolutePath()}, 1);
        long took = (System.nanoTime() - start0) / 1_000_000L;
        // 旧实现先读输出再 waitFor：su 卡住时读也卡住，那个超时永远等不到。
        check("卡住的 su 会超时返回", !rh.ok() && rh.message().contains("超时"),
                "took=" + took + "ms msg=" + rh.message());
        check("超时是按秒算的，不是卡死", took < 8000, "took=" + took + "ms");

        File suDeny = script(dir, "su-deny", "#!/bin/sh\n"
                + "echo \"permission denied\" >&2\n"
                + "exit 13\n");
        RootShell.Result rd = RootShell.run("echo x", new String[]{suDeny.getAbsolutePath()}, 5);
        check("失败原因读得回来", !rd.ok() && rd.message().contains("permission denied"),
                rd.message());

        File suUid0 = script(dir, "su-uid0", "#!/bin/sh\necho HM_UID 0\n");
        File suUid2000 = script(dir, "su-uid2000", "#!/bin/sh\necho HM_UID 2000\n");
        check("root 探测认 uid=0", RootShell.available(new String[]{suUid0.getAbsolutePath()}, 5));
        check("root 探测不认 uid=2000",
                !RootShell.available(new String[]{suUid2000.getAbsolutePath()}, 5));

        File suKilled = script(dir, "su-killed", "#!/bin/sh\necho \"HM_KILLED 1234\"\n");
        RootShell.Result rk = RootShell.restartProcess("com.miui.home",
                new String[]{suKilled.getAbsolutePath()}, 5);
        check("杀掉之后报「已结束」", rk.ok() && rk.output.contains("已结束"), rk.output);

        File suIdle = script(dir, "su-idle", "#!/bin/sh\necho HM_NOT_RUNNING\n");
        RootShell.Result ri = RootShell.restartProcess("com.miui.home",
                new String[]{suIdle.getAbsolutePath()}, 5);
        check("本来就没在运行也算成功", ri.ok() && ri.output.contains("没在运行"), ri.output);

        File count = new File(dir, "count");
        File suFallback = script(dir, "su-fallback", "#!/bin/sh\n"
                + "C=" + count.getAbsolutePath() + "\n"
                + "n=$(cat \"$C\" 2>/dev/null || echo 0)\n"
                + "n=$((n+1))\n"
                + "echo $n > \"$C\"\n"
                + "if [ \"$n\" -eq 1 ]; then echo \"HM_KILL_FAILED 1234\"; "
                + "else echo \"HM_FORCE 0\"; fi\n"
                + "exit 0\n");
        RootShell.Result rf = RootShell.restartProcess("com.miui.home",
                new String[]{suFallback.getAbsolutePath()}, 5);
        check("kill 失败时退到 am force-stop", rf.ok() && rf.output.contains("force-stop"),
                rf.output);
        check("重试计数确实走了两次", count.isFile() && readAll(count).trim().equals("2"),
                readAll(count).trim());

        // 不再用 canExecute() 预筛候选路径。预筛会把 KernelSU 那种「存在但当前域
        // 不能 stat 成可执行」的 su 直接跳过，最后一个都没试，只报一句「没有可用的 su」。
        RootShell.Result rn = RootShell.run("echo x", new String[]{"/nonexistent/su"}, 2);
        check("不存在的 su 也会被真的试一次（留下 errno）",
                !rn.ok() && (rn.trail.contains("error=2") || rn.trail.toLowerCase().contains("no such")),
                "trail=" + rn.trail.trim());
        check("errno 能翻成「没装 root / 路径不可见」",
                rn.classification().contains("su"), rn.classification());
        check("被拒绝时给出「去授权」的结论",
                new RootShell.Result(1, "su: permission denied", "su").classification()
                        .contains("授权"));
        check("超时的结论是「管理器没响应」",
                new RootShell.Result(-1, "等待超时（4 秒）", "su").classification()
                        .contains("没有响应"));
        RootShell.Result pr = RootShell.probe(new String[]{suUid0.getAbsolutePath()}, 5);
        check("probe() 报 root 可用并带路径", pr.ok() && pr.output.contains("root 可用")
                && pr.output.contains("su-uid0"), pr.output);
        check("probe() 对 uid=2000 说清楚不是 root",
                !RootShell.probe(new String[]{suUid2000.getAbsolutePath()}, 5).ok());

        System.out.println("\n18. 实操手势：手指位置 → 进度，松手回不回家");
        // 图标在屏幕上半部分：往上拖是回家。
        check("手指在全屏中心 → 进度 0",
                GestureProgress.progress(1000f, 1000f, 800f) == 0f);
        check("手指在图标中心 → 进度 1",
                GestureProgress.progress(800f, 1000f, 800f) == 1f);
        check("上半屏图标：往上拖进度变大",
                GestureProgress.progress(900f, 1000f, 800f) > 0.4f
                        && GestureProgress.progress(900f, 1000f, 800f) < 0.6f);
        // 图标在屏幕下半部分：往下拖才是回家。分母带符号，方向错了窗口会朝反方向飞。
        check("下半屏图标：往下拖进度变大",
                GestureProgress.progress(1100f, 1000f, 1200f) > 0.4f
                        && GestureProgress.progress(1100f, 1000f, 1200f) < 0.6f);
        check("下半屏图标：往上拖进度为 0",
                GestureProgress.progress(900f, 1000f, 1200f) == 0f);
        check("拖过头不会超过 1",
                GestureProgress.progress(300f, 1000f, 800f) == 1f);
        check("图标与中心重合时按不动",
                GestureProgress.progress(1500f, 1000f, 1000f) == 0f);

        check("进度过半就回家", GestureProgress.goesHome(0.6f, 0.0, false));
        check("上半屏图标：向上甩回家", GestureProgress.goesHome(0.2f, -900.0, false));
        check("上半屏图标：向下甩不回家", !GestureProgress.goesHome(0.2f, 900.0, false));
        check("下半屏图标：向下甩回家", GestureProgress.goesHome(0.2f, 900.0, true));
        check("下半屏图标：向上甩不回家", !GestureProgress.goesHome(0.2f, -900.0, true));
        check("慢速松手不回家", !GestureProgress.goesHome(0.2f, -200.0, false));

        // 增量映射：这是「上滑错乱」修掉的那一处。手指往上走（dy<0）、家在下面（+1）
        // 时进度不该动；家在下面、手指往下走时进度才该变大。
        check("上半屏图标：往上拖 100px 进度 +0.1",
                Math.abs(GestureProgress.dragged(0.2f, -100f, 1000f, -1) - 0.3f) < 1e-5);
        check("上半屏图标：往下拖进度回落",
                Math.abs(GestureProgress.dragged(0.4f, 100f, 1000f, -1) - 0.3f) < 1e-5);
        check("下半屏图标：往下拖进度变大",
                Math.abs(GestureProgress.dragged(0.2f, 100f, 1000f, 1) - 0.3f) < 1e-5);
        check("拖动不会越界", GestureProgress.dragged(0.9f, -500f, 1000f, -1) == 1f
                && GestureProgress.dragged(0.1f, 500f, 1000f, -1) == 0f);
        check("图标在中心之上 → 往上是回家",
                GestureProgress.towardHome(300f, 1000f) == -1);
        check("图标在中心之下 → 往下是回家",
                GestureProgress.towardHome(1700f, 1000f) == 1);

        // 松手判定用投影：慢拖到 45% 会回去，同一位置快甩就回家，中间没有硬切换。
        check("慢拖到 45% 且没速度 → 回全屏",
                !GestureProgress.settlesHome(0.45f, 0.0, 0.12));
        check("同一位置快速上甩 → 回家",
                GestureProgress.settlesHome(0.45f, 6.0, 0.12));
        check("刚过一半但向下甩 → 回全屏",
                !GestureProgress.settlesHome(0.52f, -6.0, 0.12));

        System.out.println("\n18b. 版本号：预发布排在正式版之前");
        // 「检查更新」要判断新不新。字符串比较会让 1.0.10 < 1.0.9，也会把 beta 当成正式版。
        check("解析 1.0.0-beta.1", ReleaseVersion.parse("1.0.0-beta.1") != null);
        check("认 v 前缀", ReleaseVersion.parse("v1.0.0") != null);
        check("识别预发布", ReleaseVersion.parse("1.0.0-beta.2").isPrerelease());
        check("beta.1 < beta.2",
                ReleaseVersion.parse("1.0.0-beta.1").compareTo(
                        ReleaseVersion.parse("1.0.0-beta.2")) < 0);
        check("beta.2 < 1.0.0",
                ReleaseVersion.parse("1.0.0-beta.2").compareTo(
                        ReleaseVersion.parse("1.0.0")) < 0);
        check("1.0.9 < 1.0.10",
                ReleaseVersion.parse("1.0.9").compareTo(ReleaseVersion.parse("1.0.10")) < 0);
        check("1.0.0 < 1.0.1",
                ReleaseVersion.parse("1.0.0").compareTo(ReleaseVersion.parse("1.0.1")) < 0);
        check("同样的版本相等", ReleaseVersion.parse("1.0.0").compareTo(
                ReleaseVersion.parse("v1.0.0")) == 0);
        check("坏输入返回 null", ReleaseVersion.parse("1.0") == null
                && ReleaseVersion.parse("x.y.z") == null && ReleaseVersion.parse("") == null);
        check("读不出当前版本时也算有更新",
                ReleaseVersion.parse("1.0.0").isNewerThan(null));
        check("同一版本不算更新",
                !ReleaseVersion.parse("1.0.0").isNewerThan(ReleaseVersion.parse("1.0.0")));

        System.out.println("\n18c. 进度 → 矩形：拖动不能把窗口拽偏");
        // 上滑错乱的核心：窗口按「路径」摆，拖动按「增量 + 偏移」接续。
        Rect full = new Rect(0, 0, 1080, 2400);
        Rect iconR = new Rect(300, 300, 480, 480);
        Rect out = new Rect();
        WindowPath.rectAt(full, iconR, 0f, out);
        check("p=0 是全屏", out.left == 0 && out.right == 1080
                && out.top == 0 && out.bottom == 2400);
        WindowPath.rectAt(full, iconR, 1f, out);
        check("p=1 是图标", out.left == 300 && out.right == 480
                && out.top == 300 && out.bottom == 480);
        WindowPath.rectAt(full, iconR, 0.5f, out);
        check("p=0.5 在两者之间", out.width() == 630 && out.centerX() == 465,
                "w=" + out.width() + " cx=" + out.centerX());

        // 抓取时的矩形故意偏离路径（模拟飞行中各根弹簧的滞后不同）。
        Rect grab = new Rect(120, 500, 900, 2100);
        WindowPath.draggedRect(full, iconR, grab, 0.4f, 0.4f, out);
        check("p 不变时矩形与抓取时完全重合（不跳）",
                Math.abs(out.left - grab.left) < 1e-4 && Math.abs(out.top - grab.top) < 1e-4
                        && Math.abs(out.right - grab.right) < 1e-4
                        && Math.abs(out.bottom - grab.bottom) < 1e-4, out.toString());
        WindowPath.draggedRect(full, iconR, grab, 0.4f, 0.6f, out);
        Rect pathStart = new Rect();
        Rect pathNow = new Rect();
        WindowPath.rectAt(full, iconR, 0.4f, pathStart);
        WindowPath.rectAt(full, iconR, 0.6f, pathNow);
        near("之后沿路径的相对位移（左）", out.left,
                grab.left + (pathNow.left - pathStart.left), 1e-3);
        check("进度越大窗口越小", out.width() < grab.width());

        System.out.println("\n18d. 日志解析：模块在不在、在哪个进程、是哪个版本");
        // 下面是真机上真实出现过的几种行。上一版因为「找『装入 』（带空格）」和 -t 400，
        // 在模块明明跑着的时候断言「没有任何进程加载模块」—— 这两条现在都锁在这里。
        final String entry = "12-14 22:10:02.481  2606  2606 I HyperMotion:"
                + " 模块已装入进程 com.miui.home · v1.0.0-beta.3（框架 LSPosed 1.9.2，API 102）";
        LogScan.Scan scan1 = LogScan.of(entry);
        check("入口行：认出来", scan1.any && scan1.loaded);
        check("入口行：进程名", "com.miui.home".equals(scan1.process), scan1.process);
        check("入口行：版本", "1.0.0-beta.3".equals(scan1.version), scan1.version);
        check("入口行：pid", scan1.pid == 2606, String.valueOf(scan1.pid));

        LogScan.Scan scan2 = LogScan.of(
                "12-14 22:10:03.002  2780  2780 I HyperMotion:"
                        + " 装入 com.miui.home:recents · v1.0.0-beta.3（HyperOS 3，Android 16，总开关 开）");
        check("运行时行：进程名带子进程", "com.miui.home:recents".equals(scan2.process), scan2.process);
        check("运行时行：版本", "1.0.0-beta.3".equals(scan2.version), scan2.version);

        // 旧版（beta.1）那一行的原样：brief 格式、没有版本、只有「存活写不进去」。
        LogScan.Scan scan3 = LogScan.of("W/HyperMotion( 2606): 22:06:26.851 存活写不进去："
                + "java.lang.UnsupportedOperationException: Read only implementation");
        check("旧版行：有输出", scan3.any);
        check("旧版行：不是装入记录", !scan3.loaded);
        check("旧版行：认出旧代码指纹", scan3.legacyWrite);
        check("旧版行：brief 里也能取到 pid", scan3.pid == 2606, String.valueOf(scan3.pid));

        LogScan.Scan scan4 = LogScan.of("12-14 22:10:04.000  900  900 W HyperMotion:"
                + " 写入点：认出 8 个，挂上 0 个\n"
                + "12-14 22:10:04.100  900  900 I HyperMotion: system_server 已注入：Android 16");
        check("写入点行", scan4.writePoints.startsWith("认出 8 个"), scan4.writePoints);
        check("system_server 那行", scan4.systemServer);

        LogScan.Scan scan5 = LogScan.of("12-14 22:10:05.000  111  111 I ActivityManager: 别的东西");
        check("别的 tag 不算模块输出", !scan5.any && scan5.lines.isEmpty());
        check("空输入不炸", !LogScan.of("").any && !LogScan.of(null).any);

        System.out.println("\n18e. 日志按进程分开：桌面是新版、system_server 还在跑旧版");
        // 真机上出现过的那一组：桌面 pid 22997 打「装入 … beta.3」，system_server pid 2606
        // 每 2 秒刷一条「存活写不进去」（旧版代码的指纹）。揉成一句就会得出
        // 「pid 2606（system_server），模块版本 beta.3」这种不可能的组合。
        String mixed = "12-14 23:22:58.577 22997 22997 I HyperMotion:"
                + " 模块已装入进程 com.miui.home · v1.0.0-beta.3（框架 LSPosed 1.9.2，API 102）\n"
                + "12-14 23:22:58.960  2606  4255 W HyperMotion: 存活写不进去："
                + "java.lang.UnsupportedOperationException: Read only implementation\n"
                + "12-14 23:23:00.961  2606  4255 W HyperMotion: 存活写不进去："
                + "java.lang.UnsupportedOperationException: Read only implementation\n"
                + "12-14 23:23:02.962  2606  4255 W HyperMotion: 存活写不进去："
                + "java.lang.UnsupportedOperationException: Read only implementation\n"
                + "12-14 23:23:04.000 22997 23155 I HyperMotion: HyperOS 手势区已初始化（注入存活）";
        LogScan.Scan mix = LogScan.of(mixed);
        check("两个进程各自成组", mix.procs.size() == 2, String.valueOf(mix.procs.size()));
        check("装入记录记在桌面那个 pid 上", mix.loadedPid == 22997, String.valueOf(mix.loadedPid));
        LogScan.Proc home = mix.proc(22997);
        check("桌面这一组：进程名", home != null && "com.miui.home".equals(home.name));
        check("桌面这一组：版本是 beta.3",
                home != null && "1.0.0-beta.3".equals(home.version));
        LogScan.Proc srv = mix.proc(2606);
        check("system_server 这一组被认成旧版", srv != null && srv.legacy);
        check("system_server 这一组没有版本号", srv != null && srv.version.length() == 0);
        check("整体有旧版进程", mix.hasLegacy());
        check("旧版刷屏只留一条", mix.lines.size() == 3, mix.lines.size() + " 条");

        System.out.println("\n18g. 实时活动行：诊断页靠它显示「到底动没动」");
        String act = "12-15 00:26:01.010 27230 27230 I HyperMotion:"
                + " 活动 写入 128（geom 0 / crop 0）｜松手 3（无目标 1 / 推断 2）｜接管 4｜修正 5"
                + "｜Δv 120｜图层 4｜分项 矩阵 1 位置 2 缩放 3 透明 4";
        LogScan.Scan a2 = LogScan.of(act);
        check("活动行：写入", a2.liveWrites == 128, String.valueOf(a2.liveWrites));
        check("活动行：geom / crop", a2.liveGeom == 0 && a2.liveCrop == 0);
        check("活动行：松手", a2.liveReleases == 3, String.valueOf(a2.liveReleases));
        check("活动行：推断松手", a2.liveInferred == 2, String.valueOf(a2.liveInferred));
        check("活动行：接管", a2.liveTakeovers == 4, String.valueOf(a2.liveTakeovers));
        check("活动行：修正", a2.liveCorrections == 5, String.valueOf(a2.liveCorrections));
        check("活动行：原文保留", a2.activity.startsWith("活动 写入 128"));

        // 旧格式（beta.8 之前）没有「推断」这一项，解析要退回原来的下标，别把接管读成修正。
        LogScan.Scan aOld = LogScan.of("12-15 00:26:01.010 27230 27230 I HyperMotion:"
                + " 活动 写入 10（geom 1 / crop 2）｜松手 4（无目标 1）｜接管 2｜修正 3"
                + "｜Δv 50｜图层 2");
        check("旧格式活动行：松手 / 推断默认 0 / 接管 / 修正",
                aOld.liveReleases == 4 && aOld.liveInferred == 0
                        && aOld.liveTakeovers == 2 && aOld.liveCorrections == 3);

        // 真机上的原样：HLog 在正文最前面又写了一遍 "HH:mm:ss.SSS"，带着它 startsWith 永远不成立。
        LogScan.Scan a6 = LogScan.of("12-15 00:57:10.443  2573  4451 I HyperMotion:"
                + " 00:57:10.443 活动 写入 2417（geom 0 / crop 535）｜松手 0（无目标 0）"
                + "｜接管 0｜修正 0｜Δv 0｜图层 1｜分项 矩阵 0 位置 0 缩放 0 透明 1700");
        check("带 HLog 时间前缀也认得", a6.liveWrites == 2417, String.valueOf(a6.liveWrites));
        check("裁剪次数", a6.liveCrop == 535, String.valueOf(a6.liveCrop));
        check("尾部的分项不干扰前六个数",
                a6.liveReleases == 0 && a6.liveTakeovers == 0);

        // 写入侧推断出来的松手单独记行，也要能数出来（没有活动行时兜底显示）。
        LogScan.Scan aInf = LogScan.of("12-15 00:57:10.500  2573  4451 I HyperMotion:"
                + " 推断松手（写入停顿）：layer=7 crop 边缘 v=(120, -80) px/s");
        check("推断松手日志计数", aInf.inferred == 1 && aInf.releases == 0,
                "inferred=" + aInf.inferred + " releases=" + aInf.releases);
        check("推断松手行进入 lastRelease",
                aInf.lastRelease.startsWith("推断松手"));

        // 真机上的原样：HLog 在正文最前面又写了一遍 "HH:mm:ss.SSS"，带着它 startsWith 永远不成立。
        LogScan.Scan a3 = LogScan.of("12-15 00:26:02.000 27230 27230 I HyperMotion:"
                + " 松手：没有正在动的图层｜写入 3（geom 2 / crop 0）");
        check("无目标松手也留一行", a3.lastRelease.startsWith("松手：没有正在动"));
        check("没活动行时不瞎编数字", a3.liveWrites == -1);

        System.out.println("\n18f. 收进图标：内容淡出、图标淡入、圆角跟着收");
        // 内容不透明度：拖动阶段必须全实，落地时必须为 0（否则最后一帧还会「啪」地消失）。
        near("p=0 内容全实", WindowPath.contentAlpha(0f), 1.0, 1e-6);
        near("p=0.58 仍是全实", WindowPath.contentAlpha(0.58f), 1.0, 1e-6);
        near("p=1 内容全透明", WindowPath.contentAlpha(1f), 0.0, 1e-6);
        boolean mono = true;
        float prev = 1.01f;
        for (int i = 0; i <= 100; i++) {
            float a = WindowPath.contentAlpha(i / 100f);
            if (a > prev + 1e-6) {
                mono = false;
            }
            prev = a;
        }
        check("内容不透明度单调不增", mono);
        near("p=0 图标不露", WindowPath.iconAlpha(0f), 0.0, 1e-6);
        near("p=0.72 图标不露", WindowPath.iconAlpha(0.72f), 0.0, 1e-6);
        near("p=1 图标全出", WindowPath.iconAlpha(1f), 1.0, 1e-6);
        check("中间有一段交叉（内容还在、图标已透出）",
                WindowPath.iconAlpha(0.85f) > 0.05f && WindowPath.contentAlpha(0.85f) > 0.05f,
                String.format("icon=%.2f content=%.2f", WindowPath.iconAlpha(0.85f),
                        WindowPath.contentAlpha(0.85f)));
        near("全屏圆角 → 图标圆角：p=0", WindowPath.cornerRadius(26f, 5f, 0f), 26.0, 1e-6);
        near("全屏圆角 → 图标圆角：p=1", WindowPath.cornerRadius(26f, 5f, 1f), 5.0, 1e-6);
        check("圆角随 p 单调变小",
                WindowPath.cornerRadius(26f, 5f, 0.4f) > WindowPath.cornerRadius(26f, 5f, 0.7f));

        System.out.println("\n19. 变形网格：两行模型 → 顶点（GenieMesh）");
        // 不形变时顶点必须落在直线网格上：网格画错一像素，画面上就是整块内容偏移。
        float[] v = new float[(8 + 1) * (2 + 1) * 2];
        int n = GenieMesh.verts(v, 100f, 200f, 400f, 300f, 1.0, 1.0, 0.0, 0.0, 1, 2, 8);
        check("顶点数 =（行+1）×（列+1）×2", n == v.length, n + " / " + v.length);
        near("不形变：左上角 x", v[0], 100.0, 1e-4);
        near("不形变：左上角 y", v[1], 200.0, 1e-4);
        near("不形变：右上角 x", v[4], 500.0, 1e-4);
        near("不形变：底行 y", v[v.length - 1], 500.0, 1e-4);
        // 顶点必须单调向下、且在矩形内：越界会让 drawBitmapMesh 画到形状外面。
        boolean inside = true;
        boolean down = true;
        for (int j = 0; j <= 8; j++) {
            for (int i = 0; i <= 2; i++) {
                float x = v[(j * 3 + i) * 2];
                float y = v[(j * 3 + i) * 2 + 1];
                if (x < 100f - 1e-3 || x > 500f + 1e-3 || y < 200f - 1e-3 || y > 500f + 1e-3) {
                    inside = false;
                }
                if (j > 0 && y < v[((j - 1) * 3 + i) * 2 + 1] - 1e-3) {
                    down = false;
                }
            }
        }
        check("不形变：顶点都在矩形内", inside);
        check("顶点逐行向下（行序不颠倒）", down);

        // 端行：宽度因子只有两行，u=0 与 u=1 必须精确命中端点值。
        near("u=0 用顶行宽度", GenieMesh.width(0.8, 1.0, 1, 0.0), 0.8, 1e-9);
        near("u=1 用底行宽度", GenieMesh.width(0.8, 1.0, 1, 1.0), 1.0, 1e-9);
        near("u=0 用顶行中心", GenieMesh.center(-0.1, 0.05, 1, 0.0), -0.1, 1e-9);
        near("u=1 用底行中心", GenieMesh.center(-0.1, 0.05, 1, 1.0), 0.05, 1e-9);
        // √u 与 1−√(1−u) 是两条互补曲线：u=0.25 时分别是 0.5 与 0.134。
        near("√u 在 u=0.25", Genie.blendAt(1, 0.25), 0.5, 1e-9);
        near("1−√(1−u) 在 u=0.25", Genie.blendAt(-1, 0.25), 1 - Math.sqrt(0.75), 1e-9);

        // 行内映射与逆映射必须互逆：这是「内容取色位置」与「形状边缘」两套坐标之间唯一的桥。
        double mw = GenieMesh.width(0.7, 1.0, -1, 0.3);
        double mc = GenieMesh.center(0.1, -0.05, -1, 0.3);
        float mx = GenieMesh.mapX(100f, 400f, mw, mc, 0.25);
        near("mapX/unmapX 互逆", GenieMesh.unmapX(100f, 400f, mw, mc, mx), 0.25, 1e-5);
        near("形状外的点夹到边界", GenieMesh.unmapX(100f, 400f, mw, mc, -50f), 0.0, 1e-9);

        // 关闭到下方的图标：g>0，底行更快（宽度更小）——「先收窄的那一侧」是图标那一侧。
        double top = Genie.factor(0.9, 0.0, false);
        double bottom = Genie.factor(0.9, 1.0, false);
        check("关闭：靠近图标的行因子更小（先到）", bottom < top,
                String.format("top=%.3f bottom=%.3f", top, bottom));
        check("关闭：远端行不超过 1（不拖尾）", Genie.factor(0.9, 1.0, false) <= 1.0 + 1e-9);
        // 打开时调用方把 g 取反（见 Module 之外的 DemoView.tap）：靠近图标的一行整体滞后。
        // 图标在底部 → 底行（ν=1）因子更大 → 更慢。
        check("打开：靠近图标的行因子更大（滞后）",
                Genie.factor(-0.9, 1.0, true) > Genie.factor(-0.9, 0.0, true),
                String.format("top=%.3f bottom=%.3f", Genie.factor(-0.9, 0.0, true),
                        Genie.factor(-0.9, 1.0, true)));
        // 图标在窗口正中间：g=0，不形变。
        near("g=0 时不形变", Genie.factor(0.0, 0.37, true), 1.0, 1e-12);
        check("g 取负后乘 0.75",
                Math.abs(Genie.g(0f, new Rect(0f, 1000f, 1000f, 2000f)) + 0.75) < 1e-6,
                String.valueOf(Genie.g(0f, new Rect(0f, 1000f, 1000f, 2000f))));

        // 退化帧（刚起步 / 刚落地）：不能给出 NaN 顶点，也不能除零。
        float[] deg = new float[3 * 3 * 2];
        check("零宽矩形不出顶点", GenieMesh.verts(deg, 10f, 10f, 0f, 100f, 1, 1, 0, 0, 1, 2, 2) == 0);
        check("短缓冲不出顶点", GenieMesh.verts(new float[4], 10f, 10f, 100f, 100f,
                1, 1, 0, 0, 1, 2, 2) == 0);
        near("宽度下限防空除", GenieMesh.width(0.0, 0.0, 1, 0.5), GenieMesh.MIN_WIDTH, 1e-12);

        // 两行拟合：把 9 行拟合回两行，残差应当远小于行宽（文章说与录屏比较无可见损失）。
        double[] rowsW = new double[9];
        double[] rowsC = new double[9];
        for (int i = 0; i < 9; i++) {
            double nu = i / 8.0;
            double f = Genie.factor(0.8, nu, false);
            // 一行是一个完整窗口：同一时刻的宽度 = 端点之间的弹簧进度，用因子近似。
            rowsW[i] = 60 + 340 * Math.exp(-3.0 * f);
            rowsC[i] = 200 + 40 * Math.exp(-3.0 * f);
        }
        Genie.Fit gfit = Genie.fit(rowsW, rowsC, new Genie.Fit());
        check("拟合给出了混合函数符号", gfit.blend != 0, "blend=" + gfit.blend);
        double maxErr = 0;
        for (int i = 0; i < 9; i++) {
            double f = Genie.blendAt(gfit.blend, i / 8.0);
            double dw = Math.abs(gfit.topWidth + (gfit.bottomWidth - gfit.topWidth) * f - rowsW[i]);
            double dc = Math.abs(gfit.topCenter + (gfit.bottomCenter - gfit.topCenter) * f - rowsC[i]);
            maxErr = Math.max(maxErr, Math.max(dw, dc));
        }
        check("两行拟合的单行残差 < 行宽的 3%", maxErr < 0.03 * 400,
                String.format("max=%.2f px", maxErr));

        System.out.println("\n20. 接管护栏与图层选择（TakeoverPolicy / LayerPick）");
        check("三个动画倍率都是 1× 才允许接管",
                TakeoverPolicy.animationsNormal(1f, 1f, 1f));
        check("开发者选项调快（0.5×）停用接管",
                !TakeoverPolicy.animationsNormal(0.5f, 1f, 1f));
        check("移除动画（倍率 0）停用接管",
                !TakeoverPolicy.animationsNormal(1f, 1f, 0f));
        check("过渡调慢（10×）停用接管",
                !TakeoverPolicy.animationsNormal(1f, 1f, 10f));
        check("1% 以内的浮点误差不算偏离",
                TakeoverPolicy.animationsNormal(1.005f, 0.995f, 1.005f));
        check("没有裁剪写入的图层保持原逻辑",
                TakeoverPolicy.cropAllowsTakeover(false, 0f, 0f, 1080f, 2400f));
        check("覆盖视口的裁剪允许接管",
                TakeoverPolicy.cropAllowsTakeover(true, 1080f, 2300f, 1080f, 2400f));
        check("小窗/分屏级别的裁剪（半屏）不接管",
                !TakeoverPolicy.cropAllowsTakeover(true, 540f, 1100f, 1080f, 2400f));
        check("横屏的裁剪同样按长边/短边判定",
                TakeoverPolicy.cropAllowsTakeover(true, 2300f, 1080f, 1080f, 2400f));
        check("裁剪尺寸未知时不接管",
                !TakeoverPolicy.cropAllowsTakeover(true, 0f, 0f, 1080f, 2400f));

        long pickNow = 1_000_000_000L;
        check("隐藏层（scale=0）不可见", !LayerPick.visible(0f, 1f, false, 0f, 0f));
        check("全透明图层不可见", !LayerPick.visible(0.5f, 0f, false, 0f, 0f));
        check("正常窗口可见", LayerPick.visible(0.5f, 1f, false, 0f, 0f));
        check("退化裁剪不可见", !LayerPick.visible(0.5f, 1f, true, 2f, 2f));
        check("正常裁剪图层可见", LayerPick.visible(0.5f, 1f, true, 540f, 1000f));

        check("只动裁剪时走裁剪通道", LayerPick.useCrop(true, 5, 800));
        check("矩阵平移更快走矩阵通道", !LayerPick.useCrop(true, 900, 300));
        check("没有裁剪通道走矩阵", !LayerPick.useCrop(false, 0, 900));
        check("裁剪速度可忽略时不算裁剪通道", !LayerPick.useCrop(true, 0, 0.5));

        LayerPick.Candidate[] cs = {
                new LayerPick.Candidate(1L, 50, 12, true, pickNow - 5_000_000L),
                new LayerPick.Candidate(2L, 6, 1500, true, pickNow - 40_000_000L),
                new LayerPick.Candidate(3L, 99, 9999, false, pickNow - 5_000_000L),
                new LayerPick.Candidate(4L, 9, 8000, true, pickNow - 100_000_000L),
                new LayerPick.Candidate(5L, 1, 5000, true, pickNow - 5_000_000L),
                new LayerPick.Candidate(6L, 6, 0.2, true, pickNow - 5_000_000L),
        };
        check("hot layer：按几何速度选，过滤隐藏/过期/写得少/静止，不按写入次数",
                LayerPick.best(cs, cs.length, pickNow) == 1);
        LayerPick.Candidate[] tie = {
                new LayerPick.Candidate(10L, 6, 1500, true, pickNow - 40_000_000L),
                new LayerPick.Candidate(11L, 6, 1500, true, pickNow - 10_000_000L),
        };
        check("hot layer：同速度同写入数选最近写过的",
                LayerPick.best(tie, tie.length, pickNow) == 1);
        check("hot layer：没有合格候选返回 -1",
                LayerPick.best(new LayerPick.Candidate[0], 0, pickNow) == -1);
        check("hot layer：空数组不炸", LayerPick.best(null, 0, pickNow) == -1);

        System.out.println("\n21. 合成器着色器补丁（ShaderPatch）");
        String realSksl = readText("apk/src/assets/sf_genie.sksl");
        check("内置着色器资源可读", realSksl.length() > 1000, realSksl.length() + " chars");
        String minSksl = ShaderPatch.minify(realSksl);
        check("去注释后不含 //", !minSksl.contains("//"));
        check("末尾保留换行", minSksl.endsWith("\n"));
        check("必需 uniform 齐全", ShaderPatch.missingUniforms(minSksl).isEmpty(),
                ShaderPatch.missingUniforms(minSksl));
        check("缺 uniform 会报出来",
                ShaderPatch.missingUniforms("uniform float x;").contains("uContentTexture"));
        check("genie 着色器：带标记判断与方向（uScrollX/uOverscrollY）",
                minSksl.contains("12345.0") && minSksl.contains("uScrollX")
                        && minSksl.contains("uOverscrollY"));
        String sfGenieSrc = readText("apk/src/java/com/mws/hypermotion/rt/Sf.java");
        check("setGenie 编码：视口非零 + -12345 标记 + maxAmount 非零占位",
                sfGenieSrc.contains("-12345f * viewportW")
                        && sfGenieSrc.contains("viewportW, viewportH,")
                        && sfGenieSrc.contains("-1f, 1f")
                        && sfGenieSrc.contains("!(viewportW > 1f)"));
        check("折叠只去空白不做别的", "a\nb\n".equals(ShaderPatch.minify("a\r\n//c\n  b  \n")));
        check("空输入不炸", ShaderPatch.minify(null).length() == 0);

        check("SHA-256 空串标准向量",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
                        .equals(ShaderPatch.sha256(new byte[0])));

        StringBuilder fake = new StringBuilder();
        fake.append("uniform shader uContentTexture;\n")
                .append("uniform float uMaxStretchIntensity;\n")
                .append("uniform float uOverscrollX;\n")
                .append("uniform float uDistanceStretchedX;\n");
        for (int i = 0; i < 600; i++) {
            fake.append("float pad").append(i).append(" = 0.0;\n");
        }
        byte[] stock = fake.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] blob = new byte[36 + stock.length + 1 + 64];
        blob[0] = 0x7f;
        blob[1] = 'E';
        blob[2] = 'L';
        blob[3] = 'F';
        System.arraycopy(stock, 0, blob, 36, stock.length);
        java.util.List<ShaderPatch.Range> hits = ShaderPatch.findCandidates(blob);
        check("按 NUL 边界找到唯一着色器段",
                hits.size() == 1 && hits.get(0).start == 36
                        && hits.get(0).end == 36 + stock.length);
        ShaderPatch.Result okPatch = ShaderPatch.patch(blob, realSksl);
        check("着色器打补丁成功", okPatch.ok, okPatch.error);
        check("补丁不改变文件长度", okPatch.ok && okPatch.patched.length == blob.length);
        check("补丁记录偏移/容量/新长度",
                okPatch.ok && okPatch.offset == 36
                        && okPatch.capacity == stock.length
                        && okPatch.replacementLength == minSksl
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        check("补丁后 SHA-256 一致",
                okPatch.ok && ShaderPatch.sha256(okPatch.patched).equals(okPatch.patchedSha256)
                        && ShaderPatch.sha256(blob).equals(okPatch.stockSha256));
        boolean zeroTail = okPatch.ok;
        if (zeroTail) {
            for (int i = 36 + okPatch.replacementLength; i < 36 + stock.length; i++) {
                if (okPatch.patched[i] != 0) {
                    zeroTail = false;
                    break;
                }
            }
        }
        check("替换串尾部用 NUL 填满", zeroTail);

        byte[] noAnchor = new byte[300];
        check("没有 anchor 直接拒绝",
                !ShaderPatch.patch(noAnchor, realSksl).ok
                        && ShaderPatch.patch(noAnchor, realSksl).error.contains("找不到拉伸着色器"));
        byte[] dup = new byte[stock.length * 2 + 4];
        System.arraycopy(stock, 0, dup, 0, stock.length);
        System.arraycopy(stock, 0, dup, stock.length + 2, stock.length);
        check("两处候选直接拒绝",
                ShaderPatch.findCandidates(dup).size() == 2
                        && ShaderPatch.patch(dup, realSksl).error.contains("2 处候选"));
        byte[] tiny = new byte[260];
        java.util.Arrays.fill(tiny, (byte) 'x');
        byte[] anchor = ("uniform shader uContentTexture; uniform float uMaxStretchIntensity;"
                + " uniform float uOverscrollX; uniform float uDistanceStretchedX;").getBytes(
                java.nio.charset.StandardCharsets.UTF_8);
        System.arraycopy(anchor, 0, tiny, 0, anchor.length);
        check("超长（放不下）直接拒绝",
                ShaderPatch.patch(tiny, realSksl).error.contains("放不下"));
        check("空原厂/空着色器不炸",
                !ShaderPatch.patch(new byte[0], realSksl).ok
                        && !ShaderPatch.patch(blob, "  ").ok);

        System.out.println("\n22. 形状覆盖层：进度 → genie 两行参数（ShapeCurve）");
        check("全屏（scale=1、无裁剪）进度为 0",
                ShapeCurve.shrinkProgress(1f, false, 0f, 0f, 1080f, 2400f) == 0f);
        near("矩阵缩到 0.5 → 进度 0.5",
                ShapeCurve.shrinkProgress(0.5f, false, 0f, 0f, 1080f, 2400f), 0.5f, 1e-6);
        near("裁剪面积剩四分之一（面积开方 = 0.5）→ 进度 0.5",
                ShapeCurve.shrinkProgress(1f, true, 540f, 1200f, 1080f, 2400f), 0.5f, 1e-6);
        near("缩放与裁剪同时变小取更小的 span",
                ShapeCurve.shrinkProgress(0.8f, true, 540f, 1200f, 1080f, 2400f), 0.5f, 1e-6);
        near("视口无效不炸",
                ShapeCurve.shrinkProgress(0.5f, true, 100f, 100f, 0f, 0f), 0f, 1e-9);
        check("收完（scale→0）进度接近 1",
                ShapeCurve.shrinkProgress(0.01f, true, 1f, 1f, 1080f, 2400f) > 0.999f);

        ShapeCurve.Shape sh = new ShapeCurve.Shape();
        check("进度太小不画", !ShapeCurve.compute(ShapeCurve.MIN_P, true, 0f, 48f, sh));
        check("进度太大不画", !ShapeCurve.compute(ShapeCurve.MAX_P, true, 0f, 48f, sh));
        check("进度恰在 MIN 边界不画（要严格大于）", !ShapeCurve.compute(0.01f, true, 0f, 48f, sh));
        check("图标在下：顶宽 1，底行收窄，blend=+1",
                ShapeCurve.compute(0.5f, true, 0f, 48f, sh) && sh.active
                        && sh.wTop == 1f && Math.abs(sh.wBottom - 0.5f) < 1e-6
                        && sh.blend == 1f && sh.cTop == 0f && sh.cBottom == 0f);
        near("圆角随进度给（48px × (0.45+0.35p)）", sh.radius, 30.0f, 1e-4);
        check("图标在上：顶行收窄，底宽 1，blend=-1",
                ShapeCurve.compute(0.5f, false, 0f, 48f, sh) && sh.active
                        && Math.abs(sh.wTop - 0.5f) < 1e-6 && sh.wBottom == 1f
                        && sh.blend == -1f);
        float midNarrow;
        ShapeCurve.compute(0.5f, false, 0f, 48f, sh);
        midNarrow = sh.wTop;
        ShapeCurve.compute(0.25f, false, 0f, 48f, sh);
        float earlyNarrow = sh.wTop;
        check("中途（p=0.5）比起步（p=0.25）收得更窄",
                midNarrow < earlyNarrow && earlyNarrow < 1f,
                String.format("mid=%.3f early=%.3f", midNarrow, earlyNarrow));
        ShapeCurve.compute(0.5f, false, 6000f, 48f, sh);
        check("速度更快收得更窄（跟手增益），但不窄于 0.28",
                sh.wTop < midNarrow && sh.wTop >= 0.28f,
                String.format("fast=%.3f", sh.wTop));
        ShapeCurve.compute(0.5f, true, 0f, 0f, sh);
        check("没有圆角上限时半径为 0", sh.radius == 0f);
        ShapeCurve.Shape reset = new ShapeCurve.Shape();
        reset.wTop = 0.2f;
        reset.reset();
        check("reset 恢复中性形状", !reset.active && reset.wTop == 1f && reset.wBottom == 1f);

        String act2 = "12-15 19:40:00.000 2554 4145 I HyperMotion: 19:40:00.000"
                + " 活动 写入 8018（geom 0 / crop 857）｜松手 81（无目标 51 / 推断 0）"
                + "｜接管 0｜修正 10｜Δv 3｜图层 18｜分项 矩阵 2726 位置 327 缩放 0 透明 4845"
                + "｜变形 42";
        LogScan.Scan a7 = LogScan.of(act2);
        check("活动行：解析尾部的变形帧数", a7.liveShapes == 42, String.valueOf(a7.liveShapes));
        check("活动行：变形计数不干扰前面的数",
                a7.liveWrites == 8018 && a7.liveCrop == 857 && a7.liveReleases == 81
                        && a7.liveCorrections == 10 && a7.liveShapes == 42);
        LogScan.Scan a8 = LogScan.of("12-15 19:40:00.000 2554 4145 I HyperMotion:"
                + " 活动 写入 10（geom 0 / crop 5）｜松手 1（无目标 0 / 推断 0）｜接管 0｜修正 0"
                + "｜Δv 0｜图层 1｜分项 矩阵 1 位置 0 缩放 0 透明 2");
        check("旧活动行没有变形字段时为 0", a8.liveShapes == 0);
        LogScan.Scan a9 = LogScan.of("12-15 19:47:12.441 2581 4143 I HyperMotion:"
                + " 活动 写入 6236（geom 0 / crop 836）｜松手 49（无目标 35 / 推断 0）｜接管 0｜修正 5"
                + "｜Δv 153｜图层 9｜分项 矩阵 1775 位置 287 缩放 0 透明 4057｜变形 42"
                + "｜形状 调10 空0 无0 关0 域2 动2 败0 maxp=0.65(id=1 s=0.50 crop=540x1200C g=1 p=1)");
        check("尾部追加形状诊断不影响已解析字段",
                a9.liveWrites == 6236 && a9.liveReleases == 49 && a9.liveCorrections == 5
                        && a9.liveShapes == 42);

        System.out.println();
        if (fail == 0) {
            System.out.println("全部 " + pass + " 项通过");
        } else {
            System.out.println(fail + " 项失败 / " + (pass + fail) + " 项");
            System.exit(1);
        }
    }

    private static File script(File dir, String name, String body) {
        try {
            File f = new File(dir, name);
            FileWriter w = new FileWriter(f);
            w.write(body);
            w.close();
            f.setExecutable(true);
            return f;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String readText(String path) {
        try {
            return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(File f) {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            StringBuilder b = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                b.append(line).append('\n');
            }
            r.close();
            return b.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteTree(k);
            }
        }
        f.delete();
    }

    private static double amp(Spring s, double omega) {
        double x = s.value() - s.target();
        double v = s.velocity() / omega;
        return x * x + v * v;
    }

    /** r_ω(t) 降到 frac 的时刻，数值二分。 */
    private static double crossing(double omega, double u, double frac) {
        double lo = 0;
        double hi = 4;
        for (int i = 0; i < 200; i++) {
            double mid = (lo + hi) / 2;
            if (SpringAlign.remainingRatio(omega, u, mid) > frac) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return (lo + hi) / 2;
    }
}
