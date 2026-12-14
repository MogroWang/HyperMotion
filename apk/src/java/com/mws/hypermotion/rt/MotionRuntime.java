package com.mws.hypermotion.rt;

import android.content.SharedPreferences;
import android.os.Build;
import android.util.DisplayMetrics;

import java.lang.reflect.Method;

import com.mws.hypermotion.core.MotionClock;
import com.mws.hypermotion.core.MotionSpec;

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

    /**
     * 进程级存活的写入间隔。
     *
     * <p>它和「帧心跳」是两件事，必须分开：帧心跳只在帧循环真的跑过时才写，而帧循环只由触摸
     * 点火 —— 空闲设备上一个心跳都没有。把两者合成一个键，就会让「没注入」与「注入了但一次
     * 没动」在诊断页上长得一模一样，旧版的「勾了作用域却没心跳」正是这么误判出来的。
     */
    private static final long ALIVE_PERIOD_MS = 2_000L;

    /** 两个来源（帧、存活定时器）都会写诊断，别在同一秒里重复落盘。 */
    private static final long DIAG_GUARD_MS = 900L;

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
    /**
     * 诊断键的前缀。主进程用包名，子进程用进程名（{@code com.miui.home:recents}）——
     * 否则两个进程会往同一组键里写，界面上「装入 / 存活」会在两者之间来回跳。
     */
    private final String diagBase;

    private int errors;
    private long lastDiag;
    private long lastAliveMs;
    /** 装入时刻（wall clock）。诊断页据此区分「从未装入」与「装入过」。 */
    private final long bootAt = System.currentTimeMillis();
    private long lastTick;
    private boolean degraded;
    private String degradedReason;
    private String hyperOs = "unknown";
    /** 事务写入点的认领情况（由 TransactionHooks 写进来，诊断页读它）。 */
    private String writePoints = "（还没走到认领那一步）";
    private long lastPrefsRead;
    private boolean lastEnabled;

    private MotionRuntime(Kind kind, SharedPreferences remote) {
        this.kind = kind;
        this.prefs = Prefs.remote(remote);
        this.diagBase = diagBase(kind);
        this.hyperOs = readProp("ro.mi.os.version.name", readProp("ro.miui.ui.version.name", ""));
        this.clock = new MotionClock(8_333_333L, 250_000_000L);
        this.patchedCompositor = "1".equals(readProp(PROP_SF_PATCHED, "0"));
        DisplayMetrics dm = displayMetrics();
        this.viewportW = dm != null ? dm.widthPixels : 1080f;
        this.viewportH = dm != null ? dm.heightPixels : 2400f;
        this.cornerPx = dm != null ? dm.density * 18f : 48f;

        boolean on = prefs.enabled();
        this.lastEnabled = on;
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

        // 装入即留痕。没有这一步，诊断页拿到的是一个空的 prefs：究竟「模块没进来」还是
        // 「进来了但还没动过」完全没有区别，而这两种情况的修法相反。
        scheduleAlive();
    }

    /**
     * 每 {@link #ALIVE_PERIOD_MS} 写一次「进程还活着」，第一次立刻写。
     *
     * <p>为什么不能只在 {@link #onFrame} 里写：帧循环的空闲窗口只有 1.2 s，没有触摸就没有帧。
     * 这个定时器在设置页打开诊断时给出「装入于 X 前、最后一秒还活着」，与「跑过帧」分开呈现。
     *
     * <p>为什么是自己开线程而不是主线程 {@code Handler}：远程设置是框架侧的 IPC，写一次可能
     * 等几毫秒到几十毫秒。手势开始前的主线程不该为诊断付这个钱（文章「触摸按下」那一节）。
     * 它也不该拖住 {@code system_server} 的主线程。
     */
    private void scheduleAlive() {
        try {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    publishAlive();
                    while (true) {
                        try {
                            Thread.sleep(ALIVE_PERIOD_MS);
                        } catch (InterruptedException e) {
                            return;
                        }
                        publishAlive();
                        if (honorRestartRequest()) {
                            return;
                        }
                    }
                }
            }, "HyperMotion-diag");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            HLog.w("存活线程起不来，诊断只剩帧心跳：" + t);
        }
    }

    /**
     * 设置页请求重启本进程时，自己退出（不需要 root）。
     *
     * <p>为什么这件事由注入进程自己做：改完设置必须让目标进程重新加载模块，而没有 root 时
     * 应用域既不能给系统进程发信号，{@code am force-stop} 又会把桌面停在停止状态。模块就在那个
     * 进程里，{@code killProcess(myPid())} 等价于一次崩溃 —— 系统会把它拉回来，模块跟着重新装入。
     *
     * <p>三条硬约束：<b>system_server 绝不自杀</b>（那是整机重启）；只认比自己装入时刻新的请求
     * （{@code bootAt} 之前的请求是旧的，可能来自上一次会话）；包名要对得上。
     *
     * @return true 表示已经发出退出，调用方不要再循环
     */
    private boolean honorRestartRequest() {
        if (kind == Kind.SYSTEM_SERVER) {
            return false;
        }
        SharedPreferences sp = prefs.raw();
        if (sp == null) {
            return false;
        }
        try {
            long req = sp.getLong(Prefs.K_RESTART, 0L);
            if (req <= bootAt) {
                return false;
            }
            String target = sp.getString(Prefs.K_RESTART_PKG, null);
            if (target != null && target.length() > 0 && !target.equals(kind.pkg)) {
                return false;
            }
            HLog.w("按设置页的请求重启进程 " + kind.pkg + "（" + (System.currentTimeMillis() - req)
                    + " ms 前发出的）");
            // 把请求标记为已消费：万一系统把本进程拉起来之后 prefs 还没来得及清，
            // 新进程的 bootAt 已经比它新，条件自然不成立，不会反复自杀。
            try {
                sp.edit().putLong(Prefs.K_RESTART, 0L).commit();
            } catch (Throwable ignored) {
                // 写不进去也没关系：bootAt 已经把它挡在外面了。
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            android.os.Process.killProcess(android.os.Process.myPid());
            Runtime.getRuntime().halt(0);
            return true;
        } catch (Throwable t) {
            HLog.w("处理重启请求失败：" + t);
            return false;
        }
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
            // 每两秒重读一次开关：框架的远程设置在部分版本上会随文件变化，改完设置
            // 不必立刻重启进程；读不到变化也无害。速度倍率每帧都重读。
            if (lastPrefsRead == 0 || now - lastPrefsRead > 2_000_000_000L) {
                lastPrefsRead = now;
                applyPrefs();
            }
            spec.positionResponse = prefs.effectivePosResponse();
            spec.scaleResponse = prefs.effectiveScaleResponse();
            spec.layoutResponse = prefs.effectiveLayoutResponse();
            layerWatch.frame(clock.timeNanos(), now);
            if (layerWatch.busy()) {
                poke();
            }
        } catch (Throwable t) {
            fail("帧处理异常", t);
        } finally {
            // 必须在 finally 里：原来它在 try 的末尾，于是「每帧都抛」的那种故障会在
            // 第一次异常就把诊断一起带走 —— 页面显示「未检测到心跳」，指向的却是错的原因。
            diagTick(System.nanoTime());
        }
    }

    /** 把设置里的开关同步到观测层；总开关关掉时只留旁路。 */
    private void applyPrefs() {
        boolean on = prefs.enabled();
        lastEnabled = on;
        layerWatch.setAdditive(on && prefs.additive());
        layerWatch.setTakeover(on && prefs.takeover());
        layerWatch.setGenie(on && prefs.genie() && patchedCompositor);
        HLog.setVerbose(prefs.verbose());
    }

    /** 事务写入点的认领情况（诊断用）。 */
    public void noteWritePoints(String summary) {
        this.writePoints = summary;
        HLog.i("写入点：" + summary);
    }

    public String writePoints() {
        return writePoints;
    }

    private String key(String name) {
        return "diag." + diagBase + "." + name;
    }

    /** 诊断键前缀：主进程用包名，子进程用进程名（见 {@link #diagBase}）。 */
    private static String diagBase(Kind kind) {
        String proc = "";
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object current = at.getMethod("currentActivityThread").invoke(null);
            if (current != null) {
                Object name = at.getMethod("getProcessName").invoke(current);
                if (name != null) {
                    proc = String.valueOf(name);
                }
            }
        } catch (Throwable ignored) {
        }
        if (proc.length() > 0 && (proc.equals(kind.pkg) || proc.startsWith(kind.pkg + ":"))) {
            return proc;
        }
        return kind.pkg;
    }

    /**
     * 每秒把「跑过一帧」写进远程设置。
     *
     * <p>这是「开了没效果」唯一能被证伪的办法：注入进程在桌子那头，用户在手机这头。
     * 把「看到了多少次图层写入、松手几次、修正几次、Δv 多大」写进设置界面能读到的地方，
     * 才能区分三种完全不同的情况 —— 没注入、注入了但看不到写入、看到了但 Δv 本来就接近 0。
     */
    private void diagTick(long nanoNow) {
        if (nanoNow - lastDiag < 1_000_000_000L) {
            return;
        }
        lastDiag = nanoNow;
        SharedPreferences sp = prefs.raw();
        if (sp == null) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            sp.edit()
                    .putLong(key("beat"), now)
                    .putLong(key("boot"), bootAt)
                    .putString(key("text"), report())
                    .apply();
        } catch (Throwable t) {
            // 远程设置不可写时静默失败，不影响功能。
            HLog.v("心跳写不进去：" + t);
        }
    }

    /**
     * 进程级存活：装入时一次，之后每 {@link #ALIVE_PERIOD_MS} 一次，与帧无关。
     *
     * <p>实测 {@code apply()} 的结果没有返回值，写失败也无从得知，所以这里用 {@code commit()}
     * 并把结果记进日志 —— 「有心跳说明注入成功」这句话只有在写入真的成功时才成立。
     */
    private void publishAlive() {
        long now = System.currentTimeMillis();
        if (lastAliveMs != 0 && now - lastAliveMs < DIAG_GUARD_MS) {
            return;
        }
        lastAliveMs = now;
        SharedPreferences sp = prefs.raw();
        if (sp == null) {
            HLog.w("框架没给远程设置，诊断心跳写不出去（功能不受影响）");
            return;
        }
        String err = degraded
                ? (degradedReason + "（连续 " + errors + " 次异常，已降级为旁路）")
                : (errors > 0 ? ("已记录 " + errors + " 次异常") : "");
        try {
            sp.edit()
                    .putLong(key("boot"), bootAt)
                    .putLong(key("alive"), now)
                    .putString(key("err"), err)
                    .putString(key("text"), report())
                    .commit();
        } catch (Throwable t) {
            HLog.w("存活写不进去：" + t);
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
        // 降级之后帧回调已经停了，再不在这里落盘就只剩「没心跳」这一条线索 ——
        // 降级原因必须能被设置页读到，否则用户只能看到一句误导的「模块没启用」。
        lastAliveMs = 0;
        publishAlive();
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
        b.append("进程 ").append(diagBase)
                .append("｜HyperOS ").append(hyperOs)
                .append("｜Android ").append(Build.VERSION.SDK_INT)
                .append("｜帧 ").append(driver != null ? driver.frames() : -1)
                .append(driver == null ? "（无帧驱动，写入时推进）" : "")
                .append('\n');
        b.append("τ=").append(clock.timeNanos() / 1_000_000L)
                .append(" ms，扣下滞后 ").append(clock.lagNanos() / 1_000_000L)
                .append(" ms，追赶 ").append(clock.jumpCount()).append(" 次\n");
        b.append(layerWatch.describe()).append('\n');
        b.append("写入点：").append(writePoints).append('\n');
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
