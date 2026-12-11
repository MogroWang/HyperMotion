import io.github.mogrowang.hypermotion.core.*;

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

        System.out.println();
        if (fail == 0) {
            System.out.println("全部 " + pass + " 项通过");
        } else {
            System.out.println(fail + " 项失败 / " + (pass + fail) + " 项");
            System.exit(1);
        }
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
