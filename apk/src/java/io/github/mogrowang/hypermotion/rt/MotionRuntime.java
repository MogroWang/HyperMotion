package io.github.mogrowang.hypermotion.rt;

import android.os.Build;

import java.lang.reflect.Method;

import io.github.mogrowang.hypermotion.core.MotionClock;
import io.github.mogrowang.hypermotion.core.MotionSpec;

/**
 * 注入进程里的单例：把各种观察者、时钟和驱动接在一起。
 *
 * <p>每个进程（桌面 / SystemUI / framework）各有一份。它不是「全局阶段机」—— 状态被分成
 * 观测层（{@link LayerWatch}、{@link TouchTrace}）、时钟（{@link MotionClock}）、以及
 * 可选的执行层（结构化的 {@code MotionController}）。任一层出错都能单独摘掉。
 */
public final class MotionRuntime {

    /** 注入到哪一类进程。 */
    public enum Kind {
        LAUNCHER("com.miui.home"),
        SYSTEM_UI("com.android.systemui"),
        FRAMEWORK("android");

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
    private boolean degraded;
    private String degradedReason;
    private boolean structured;
    private String hyperOs = "unknown";

    private MotionRuntime(Kind kind) {
        this.kind = kind;
        this.prefs = Prefs.remote();
        this.hyperOs = readProp("ro.mi.os.version.name", readProp("ro.miui.ui.version.name", ""));
        this.clock = new MotionClock(prefs != null ? 8_333_333L : 8_333_333L, 250_000_000L);
        this.layerWatch.setPrefs(prefs);
        this.layerWatch.setTakeover(prefs == null || prefs.additive());
        this.driver = new FrameDriver(new Runnable() {
            public void run() {
                onFrame();
            }
        });
        this.touch.setListener(new TouchTrace.Listener() {
            public void onDown(long nanos, float x, float y) {
                clock.reset(nanos);
                layerWatch.onTouchDown(nanos);
                driver.poke();
            }

            public void onUp(long nanos, float x, float y, double vx, double vy, long dur) {
                layerWatch.onRelease(nanos);
                driver.poke();
            }

            public void onMove(long nanos, float x, float y, double vy) {
                driver.poke();
            }
        });
    }

    /** 在目标进程里装好。同一进程重复调用是安全的。 */
    public static synchronized MotionRuntime setup(Kind kind) {
        if (instance == null) {
            instance = new MotionRuntime(kind);
            HLog.i("装入 " + kind.pkg + "（HyperOS " + instance.hyperOs + "，Android "
                    + Build.VERSION.SDK_INT + "，模式 " + (instance.prefs == null
                    ? "?" : instance.prefs.mode()) + "）");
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

    public MotionClock clock() {
        return clock;
    }

    public MotionSpec spec() {
        return spec;
    }

    public long clockNanos() {
        return clock.timeNanos();
    }

    public boolean isHyperOs() {
        return hyperOs != null && hyperOs.length() > 0
                && (hyperOs.toLowerCase().contains("os") || hyperOs.contains("V"));
    }

    public String hyperOsVersion() {
        return hyperOs;
    }

    /** 是否已经启用结构化接管（需要解析到固件里的过渡类，见 {@code Targets}）。 */
    public void setStructured(boolean on, String why) {
        structured = on;
        HLog.i("结构化接管：" + (on ? "开" : "关") + (why == null ? "" : "（" + why + "）"));
    }

    public boolean structured() {
        return structured;
    }

    /** 一帧。时钟、观测、偏移在这里一起推进一次。 */
    private void onFrame() {
        if (degraded) {
            return;
        }
        try {
            long now = System.nanoTime();
            clock.advance(now);
            applySpec();
            layerWatch.frame(clock.timeNanos());
        } catch (Throwable t) {
            fail("帧处理异常", t);
        }
    }

    /** 把设置里的参数搬到运行时的 spec 上（改设置后不必重启进程就能生效的那部分）。 */
    private void applySpec() {
        if (prefs == null) {
            return;
        }
        spec.positionResponse = prefs.posResponse();
        spec.scaleResponse = prefs.scaleResponse();
        spec.layoutResponse = prefs.layoutResponse();
    }

    /** 出错时降级：所有改写立刻停掉，只留旁路记录。 */
    public void fail(String what, Throwable t) {
        errors++;
        HLog.e(what, t);
        if (errors >= 3) {
            degraded = true;
            degradedReason = what;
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

    /** 诊断报告：设置界面的「诊断」页读这一段。 */
    public String report() {
        StringBuilder b = new StringBuilder();
        b.append("进程 ").append(kind.pkg).append('\n');
        b.append("HyperOS ").append(hyperOs.length() == 0 ? "(读不到版本号)" : hyperOs)
                .append("，Android ").append(Build.VERSION.SDK_INT).append('\n');
        b.append("模式 ").append(prefs == null ? "?" : prefs.mode())
                .append("，结构化接管 ").append(structured ? "开" : "关").append('\n');
        b.append("帧驱动 ").append(driver.frames()).append(" 帧，最近间隔 ")
                .append(String.format("%.2f", driver.lastIntervalNanos() / 1e6)).append(" ms\n");
        b.append("运动时钟 τ=").append(clock.timeNanos() / 1_000_000L)
                .append(" ms，扣下滞后 ").append(clock.lagNanos() / 1_000_000L)
                .append(" ms，追赶 ").append(clock.jumpCount()).append(" 次\n");
        b.append(layerWatch.describe()).append('\n');
        b.append("异常 ").append(errors).append(" 次").append(degraded
                ? "（已降级：" + degradedReason + "）" : "").append('\n');
        b.append("setMatrix ").append(Sf.hasSetMatrix() ? "可用" : "不可用")
                .append("，setStretchEffect ").append(Sf.hasStretchEffect() ? "可用" : "不可用");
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
