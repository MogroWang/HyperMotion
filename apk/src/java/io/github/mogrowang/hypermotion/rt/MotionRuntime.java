package io.github.mogrowang.hypermotion.rt;

import android.content.SharedPreferences;
import android.os.Build;
import android.util.DisplayMetrics;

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
        SYSTEM_UI("com.android.systemui"),
        /** 窗口管理器在这里写窗口过渡的矩阵 —— 不注入它就看不到「打开应用」那段写入。 */
        SYSTEM_SERVER("system");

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

    /** 打过补丁的合成器在位时，配套模块会写这个属性（见 ksu-hypermotion/post-fs-data.sh）。 */
    private static final String PROP_SF_PATCHED = "persist.hypermotion.sf";

    private static MotionRuntime instance;

    private final Kind kind;
    private final Prefs prefs;
    private final LayerWatch layerWatch = new LayerWatch();
    private final TouchTrace touch = new TouchTrace();
    private final FrameDriver driver;
    private final MotionClock clock;
    private final MotionSpec spec = new MotionSpec();
    private final boolean patchedCompositor;
    private final float viewportW;
    private final float viewportH;
    private final float cornerPx;

    private int errors;
    private long lastDiag;
    private long lastTick;
    private boolean degraded;
    private String degradedReason;
    private String hyperOs = "unknown";

    private MotionRuntime(Kind kind, SharedPreferences remote) {
        this.kind = kind;
        this.prefs = Prefs.remote(remote);
        this.hyperOs = readProp("ro.mi.os.version.name", readProp("ro.miui.ui.version.name", ""));
        this.clock = new MotionClock(8_333_333L, 250_000_000L);
        this.patchedCompositor = "1".equals(readProp(PROP_SF_PATCHED, "0"));
        DisplayMetrics dm = displayMetrics();
        this.viewportW = dm != null ? dm.widthPixels : 1080f;
        this.viewportH = dm != null ? dm.heightPixels : 2400f;
        this.cornerPx = dm != null ? dm.density * 18f : 48f;

        boolean on = prefs.enabled();
        this.layerWatch.setPrefs(prefs);
        this.layerWatch.setSpec(spec);
        this.layerWatch.setViewport(viewportW, viewportH, cornerPx);
        // 总开关关掉时仍然装 hook，但只旁路：诊断页照常有心跳，改写一处都不做。
        this.layerWatch.setAdditive(on && prefs.additive());
        this.layerWatch.setTakeover(on && prefs.takeover());
        // 变形只在打过补丁的合成器上写：原厂合成器会把那串参数当成过滚动拉伸，形状会走样。
        this.layerWatch.setGenie(on && prefs.genie() && patchedCompositor);
        HLog.setVerbose(prefs.verbose());

        FrameDriver d = null;
        try {
            d = new FrameDriver(new Runnable() {
                public void run() {
                    onFrame();
                }
            });
        } catch (Throwable t) {
            // 没有 Choreographer 的线程（例如某些固件在 system_server 里给的不是主线程）：
            // 退回到「写入时顺手推进一帧」，见 tick()。
            HLog.w("拿不到 Choreographer，改为在图层写入时推进帧：" + t);
        }
        this.driver = d;

        this.touch.setListener(new TouchTrace.Listener() {
            public void onDown(long nanos, float x, float y) {
                clock.reset(nanos);
                layerWatch.onTouchDown(clock.timeNanos());
                poke();
            }

            public void onUp(long nanos, float x, float y, double vx, double vy, long dur) {
                layerWatch.onRelease(nanos, clock.timeNanos());
                poke();
            }

            public void onMove(long nanos, float x, float y, double vy) {
                poke();
            }
        });
    }

    public static synchronized MotionRuntime setup(Kind kind, SharedPreferences remote) {
        if (instance == null) {
            instance = new MotionRuntime(kind, remote);
            HLog.i("装入 " + kind.pkg + "（HyperOS " + instance.hyperOs + "，Android "
                    + Build.VERSION.SDK_INT + "，总开关 "
                    + (instance.prefs.enabled() ? "开" : "关") + "，加法偏移 "
                    + (instance.additiveOn() ? "开" : "关")
                    + "，接管 " + (instance.takeoverOn() ? "开" : "关")
                    + "，变形 " + (instance.genieOn() ? "开" : "关（合成器未打补丁）") + "）");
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

    public boolean additiveOn() {
        return prefs.enabled() && prefs.additive();
    }

    public boolean takeoverOn() {
        return prefs.enabled() && prefs.takeover();
    }

    public boolean genieOn() {
        return prefs.enabled() && prefs.genie() && patchedCompositor;
    }

    /** 打过补丁的合成器是否在位（由配套的 ksu 模块写系统属性）。 */
    public boolean patchedCompositor() {
        return patchedCompositor;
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

    /** 记一次活动：把帧驱动窗口往后推。没有驱动时什么都不做（由 tick 兜底）。 */
    public void poke() {
        if (driver != null) {
            driver.poke();
        }
    }

    /**
     * 没有帧驱动时的兜底：两次调用之间超过 4 ms 就推进一帧。
     *
     * <p>挂在事务写入的路径上（{@code setMatrix} 等），所以只在真的有图层在动时才会跑 ——
     * 空闲时一次都不会被调用。
     */
    public void tick(long real) {
        if (driver != null) {
            return;
        }
        if (real - lastTick < 4_000_000L) {
            return;
        }
        lastTick = real;
        onFrame();
    }

    /** 一帧：时钟、观测、偏移在这里一起推进一次。 */
    private void onFrame() {
        if (degraded) {
            return;
        }
        try {
            long now = System.nanoTime();
            clock.advance(now);
            // 速度倍率作用在 response 上：> 1 更快。
            spec.positionResponse = prefs.effectivePosResponse();
            spec.scaleResponse = prefs.effectiveScaleResponse();
            spec.layoutResponse = prefs.effectiveLayoutResponse();
            layerWatch.frame(clock.timeNanos(), now);
            if (layerWatch.busy()) {
                poke();
            }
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
            layerWatch.setGenie(false);
            if (driver != null) {
                driver.stop();
            }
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
                .append("｜帧 ").append(driver != null ? driver.frames() : -1)
                .append(driver == null ? "（无帧驱动，写入时推进）" : "")
                .append('\n');
        b.append("τ=").append(clock.timeNanos() / 1_000_000L)
                .append(" ms，扣下滞后 ").append(clock.lagNanos() / 1_000_000L)
                .append(" ms，追赶 ").append(clock.jumpCount()).append(" 次\n");
        b.append(layerWatch.describe()).append('\n');
        b.append("异常 ").append(errors).append(" 次")
                .append(degraded ? "（已降级：" + degradedReason + "）" : "")
                .append("｜setMatrix ").append(Sf.hasSetMatrix() ? "可用" : "不可用")
                .append("｜stretch ").append(Sf.hasStretchEffect() ? "可用" : "不可用")
                .append("｜合成器补丁 ").append(patchedCompositor ? "在位" : "未检测到");
        return b.toString();
    }

    private static DisplayMetrics displayMetrics() {
        try {
            return android.content.res.Resources.getSystem().getDisplayMetrics();
        } catch (Throwable t) {
            return null;
        }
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
