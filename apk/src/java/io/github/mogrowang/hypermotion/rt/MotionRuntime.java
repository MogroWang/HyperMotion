package io.github.mogrowang.hypermotion.rt;

import android.content.SharedPreferences;
import android.os.Build;

import java.lang.reflect.Method;

import io.github.mogrowang.hypermotion.core.MotionClock;
import io.github.mogrowang.hypermotion.core.MotionSpec;

/**
 * 注入进程里的单例：把观察者、时钟与驱动接在一起。
 *
 * <p>它不是「全局阶段机」—— 状态被分成观测层（{@link LayerWatch}、{@link TouchTrace}）、
 * 时钟（{@link MotionClock}）与执行层（可选的结构化 {@code MotionController}）。
 * 任一层出错都能单独摘掉。
 */
public final class MotionRuntime {

    public enum Kind {
        LAUNCHER("com.miui.home"),
        SYSTEM_UI("com.android.systemui");

        public final String pkg;

        Kind(String pkg) {
            this.pkg = pkg;
        }

        public static Kind of(String packageName) {
            for (Kind k : values()) {
                if (k.pkg.equals(packageName)) {
                    return k;
                }
            }
            return null;
        }
    }

    private static MotionRuntime instance;

    private final Kind kind;
    private final Prefs prefs;
    private final LayerWatch layerWatch = new LayerWatch();
    private final TouchTrace touch = new TouchTrace();
    private final FrameDriver driver;
    private final MotionClock clock;
    private final MotionSpec spec = new MotionSpec();

    private int errors;
    private long lastDiag;
    private boolean degraded;
    private String degradedReason;
    private String hyperOs = "unknown";

    private MotionRuntime(Kind kind, SharedPreferences remote) {
        this.kind = kind;
        this.prefs = Prefs.remote(remote);
        this.hyperOs = readProp("ro.mi.os.version.name", readProp("ro.miui.ui.version.name", ""));
        this.clock = new MotionClock(8_333_333L, 250_000_000L);
        this.layerWatch.setPrefs(prefs);
        this.layerWatch.setSpec(spec);
        this.layerWatch.setAdditive(prefs.additive());
        this.layerWatch.setTakeover(prefs.takeover());
        HLog.setVerbose(prefs.verbose());
        this.driver = new FrameDriver(new Runnable() {
            public void run() {
                onFrame();
            }
        });
        this.touch.setListener(new TouchTrace.Listener() {
            public void onDown(long nanos, float x, float y) {
                clock.reset(nanos);
                layerWatch.onTouchDown(clock.timeNanos());
                driver.poke();
            }

            public void onUp(long nanos, float x, float y, double vx, double vy, long dur) {
                layerWatch.onRelease(nanos, clock.timeNanos());
                driver.poke();
            }

            public void onMove(long nanos, float x, float y, double vy) {
                driver.poke();
            }
        });
    }

    public static synchronized MotionRuntime setup(Kind kind, SharedPreferences remote) {
        if (instance == null) {
            instance = new MotionRuntime(kind, remote);
            HLog.i("装入 " + kind.pkg + "（HyperOS " + instance.hyperOs + "，Android "
                    + Build.VERSION.SDK_INT + "，加法偏移 "
                    + (instance.prefs.additive() ? "开" : "关") + "，接管 "
                    + (instance.prefs.takeover() ? "开" : "关") + "）");
            if (!instance.isHyperOs()) {
                HLog.w("这台设备不像 HyperOS（ro.mi.os.version.name 读不到），功能可能无效");
            }
        }
        return instance;
    }

    public static MotionRuntime get() {
        return instance;
    }

    public Kind kind() {
        return kind;
    }

    public Prefs prefs() {
        return prefs;
    }

    public LayerWatch layerWatch() {
        return layerWatch;
    }

    public TouchTrace touch() {
        return touch;
    }

    public FrameDriver driver() {
        return driver;
    }

    public MotionSpec spec() {
        return spec;
    }

    /** 当前运动时钟 τ，纳秒。所有弹簧都用它求值。 */
    public long tau() {
        return clock.timeNanos();
    }

    public boolean isHyperOs() {
        return hyperOs != null && hyperOs.length() > 0 && !"unknown".equals(hyperOs);
    }

    public String hyperOsVersion() {
        return hyperOs;
    }

    /** 一帧：时钟、观测、偏移在这里一起推进一次。 */
    private void onFrame() {
        if (degraded) {
            return;
        }
        try {
            long now = System.nanoTime();
            clock.advance(now);
            spec.positionResponse = prefs.posResponse();
            spec.scaleResponse = prefs.scaleResponse();
            spec.layoutResponse = prefs.layoutResponse();
            layerWatch.frame(clock.timeNanos(), now);
            diagTick(now);
        } catch (Throwable t) {
            fail("帧处理异常", t);
        }
    }

    /**
     * 每秒把一组计数写进远程设置。
     *
     * <p>这是「开了没效果」唯一能被证伪的办法：注入进程在桌子那头，用户在手机这头。
     * 把「看到了多少次图层写入、松手几次、修正几次、Δv 多大」写进设置界面能读到的地方，
     * 才能区分三种完全不同的情况 —— 没注入、注入了但看不到写入、看到了但 Δv 本来就接近 0。
     */
    private void diagTick(long now) {
        if (now - lastDiag < 1_000_000_000L) {
            return;
        }
        lastDiag = now;
        android.content.SharedPreferences sp = prefs.raw();
        if (sp == null) {
            return;
        }
        try {
            sp.edit()
                    .putLong("diag." + kind.pkg + ".beat", System.currentTimeMillis())
                    .putString("diag." + kind.pkg + ".text", report())
                    .apply();
        } catch (Throwable ignored) {
            // 远程设置不可写时静默失败，不影响功能。
        }
    }

    /** 出错时降级：所有改写立刻停掉，只留旁路记录。 */
    public void fail(String what, Throwable t) {
        errors++;
        HLog.e(what, t);
        if (errors >= 3) {
            degraded = true;
            degradedReason = what;
            layerWatch.setAdditive(false);
            layerWatch.setTakeover(false);
            driver.stop();
            HLog.w("连续 " + errors + " 次异常，已降级为旁路（效果等同未修改的系统）");
        }
    }

    public boolean degraded() {
        return degraded;
    }

    public String degradedReason() {
        return degradedReason;
    }

    public int errors() {
        return errors;
    }

    /** 诊断报告：一行摘要 + 分项，日志页里能一眼看到。 */
    public String report() {
        StringBuilder b = new StringBuilder();
        b.append("进程 ").append(kind.pkg)
                .append("｜HyperOS ").append(hyperOs)
                .append("｜Android ").append(Build.VERSION.SDK_INT)
                .append("｜帧 ").append(driver.frames()).append('\n');
        b.append("τ=").append(clock.timeNanos() / 1_000_000L)
                .append(" ms，扣下滞后 ").append(clock.lagNanos() / 1_000_000L)
                .append(" ms，追赶 ").append(clock.jumpCount()).append(" 次\n");
        b.append(layerWatch.describe()).append('\n');
        b.append("异常 ").append(errors).append(" 次")
                .append(degraded ? "（已降级：" + degradedReason + "）" : "")
                .append("｜setMatrix ").append(Sf.hasSetMatrix() ? "可用" : "不可用")
                .append("｜stretch ").append(Sf.hasStretchEffect() ? "可用" : "不可用");
        return b.toString();
    }

    private static String readProp(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, def);
            return v == null ? def : String.valueOf(v);
        } catch (Throwable t) {
            return def;
        }
    }
}
