package com.mws.hypermotion.rt;

import android.content.SharedPreferences;
import android.os.Build;
import android.util.DisplayMetrics;

import java.lang.reflect.Method;

import com.mws.hypermotion.core.MotionClock;
import com.mws.hypermotion.core.MotionSpec;
import com.mws.hypermotion.core.TakeoverPolicy;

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
     * 变形着色器协议版本，也就是 {@link #PROP_SF_PATCHED} 必须等于的值才算「新版补丁实测在位」。
     *
     * <p>为什么是属性值而不是 0/1：旧版脚本在挂载完就写 1（而且只看哈希就当作验证通过 ——
     * 那并不证明 SurfaceFlinger 真的映射了补丁版）。新版脚本 post-fs-data 只挂载、不写属性，
     * 由 service.sh 核对运行中 SurfaceFlinger 的映射（设备号 + inode）之后才写 2。所以：
     * <ul>
     *   <li>读到 {@code 2}：新版协议补丁已被实测映射 → 才允许 {@code setStretchEffect} 写变形；</li>
     *   <li>读到 {@code 1}：旧版补丁（旧协议，着色器不认行打包编码）→ 拒绝，保持安全降级；</li>
     *   <li>读到 {@code 0} 或其它：未确认 / 已卸载 / 挂载失败 → 不发。</li>
     * </ul>
     * 数字必须与 {@code ui/SfPatchManager.PROTOCOL}、{@code core/GeniePacket}（着色器协议 2）、
     * 模块脚本里的 {@code PROTO=2} 一致。
     */
    private static final String SF_PROTOCOL = "2";

    /**
     * 轮询「设置页有没有请求重启本进程」的间隔。
     *
     * <p>这里<b>不再</b>把诊断写进远程设置：注入进程拿到的 {@code getRemotePreferences()}
     * 是只读实现，{@code edit()} 会抛 {@code UnsupportedOperationException}。旧版把
     * 「装入 / 存活 / 最后一帧」往那儿写，等于写进一个永远不存在的通道 —— 模块明明在跑，
     * 设置页却永远显示「未装入」。现在诊断只走日志（见 {@code ui/ModuleLog}），
     * 这条线程只负责读重启请求。
     */
    private static final long WATCH_PERIOD_MS = 2_000L;

    private static MotionRuntime instance;

    private final Kind kind;
    private final Prefs prefs;
    private final LayerWatch layerWatch = new LayerWatch();
    private final TouchTrace touch = new TouchTrace();
    private final FrameDriver driver;
    private final MotionClock clock;
    private final MotionSpec spec = new MotionSpec();
    /**
     * 补丁是否「已确认新版协议且在位」。非 final：service.sh 在开机约 1 分钟后才激活属性，
     * 而桌面 / system_server 进程通常早于它启动；每 2 秒的 applyPrefs 会重读一次。
     */
    private volatile boolean patchedCompositor;
    /** 最近一次读到的属性原值（诊断用）。 */
    private volatile String sfPropValue = "0";
    private volatile boolean sfPatchLogged;
    /** system_server 里 Resources.getSystem() 的显示尺寸可能是 0 或早期默认值，运行中会刷新。 */
    private float viewportW;
    private float viewportH;
    private float cornerPx;
    private long lastViewportRead;
    /**
     * 诊断键的前缀。主进程用包名，子进程用进程名（{@code com.miui.home:recents}）——
     * 否则两个进程会往同一组键里写，界面上「装入 / 存活」会在两者之间来回跳。
     */
    private final String diagBase;

    private int errors;
    /** 装入时刻（wall clock）。重启请求据此区分「本次会话之前发出的」与「现在的」。 */
    private final long bootAt = System.currentTimeMillis();
    /** 上一次打「活动」行时的写入计数与时刻（节流用）。 */
    private int lastLoggedWrites = -1;
    private long lastActivityLog;

    /** 上一帧的时间戳。多条 Binder 线程会同时调 {@link #tick}，读写都要在这个锁里。 */
    private final Object tickLock = new Object();
    private long lastTick;
    /** 同一时刻只允许一条线程推进一帧：帧回调和写入路径会撞在一起。 */
    private final java.util.concurrent.locks.ReentrantLock frameLock =
            new java.util.concurrent.locks.ReentrantLock();
    private boolean degraded;
    private String degradedReason;
    private String hyperOs = "unknown";
    /** 事务写入点的认领情况（由 TransactionHooks 写进来，诊断页读它）。 */
    private String writePoints = "（本进程还没认领：注入后没走到装 hook 那一步）";
    private long lastPrefsRead;
    private boolean lastEnabled;

    /** 系统动画倍率（窗口 / 过渡 / 动画程序）。偏离 1× 时停用接管，只留加法偏移。 */
    private float animScale = 1f;
    private float windowScale = 1f;
    private float transitionScale = 1f;
    private boolean animScalesNormal = true;
    private boolean animScalesLogged;
    private long lastScaleRead;

    private MotionRuntime(Kind kind, SharedPreferences remote) {
        this.kind = kind;
        this.prefs = Prefs.remote(remote);
        this.diagBase = diagBase(kind);
        this.hyperOs = readProp("ro.mi.os.version.name", readProp("ro.miui.ui.version.name", ""));
        this.clock = new MotionClock(8_333_333L, 250_000_000L);
        refreshPatchedCompositor(true);
        DisplayMetrics dm = displayMetrics();
        boolean dmOk = dm != null && dm.widthPixels > 1 && dm.heightPixels > 1;
        this.viewportW = dmOk ? dm.widthPixels : 1080f;
        this.viewportH = dmOk ? dm.heightPixels : 2400f;
        this.cornerPx = dmOk ? dm.density * 18f : 48f;
        if (!dmOk) {
            HLog.w("显示尺寸还没就绪（DisplayMetrics="
                    + (dm == null ? "null" : dm.widthPixels + "x" + dm.heightPixels)
                    + "），先用 " + (int) viewportW + "x" + (int) viewportH
                    + "，运行中会重新读取");
        }

        boolean on = prefs.enabled();
        this.lastEnabled = on;
        refreshAnimationScales(true);
        this.layerWatch.setPrefs(prefs);
        this.layerWatch.setSpec(spec);
        this.layerWatch.setViewport(viewportW, viewportH, cornerPx);
        // 形状覆盖层在两个进程都开：应用打开/关闭在 system_server，手势回桌面/进入应用由
        // com.miui.home 的 RecentsAnimation 进程写事务。桌面自己的内容层靠名字过滤掉。
        this.layerWatch.setShapeProcess(true);
        // 总开关关掉时仍然装 hook，但只旁路：诊断页照常有心跳，改写一处都不做。
        this.layerWatch.setAdditive(on && prefs.additive());
        // 系统动画倍率不是 1× 时停用接管：时间轴与接管弹簧对不上（见 TakeoverPolicy）。
        this.layerWatch.setTakeover(on && prefs.takeover() && animScalesNormal);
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
                layerWatch.onTouchDown(clock.timeNanos(), y);
                poke();
            }

            public void onUp(long nanos, float x, float y, double vx, double vy, long dur) {
                layerWatch.onRelease(nanos, clock.timeNanos());
                poke();
            }

            public void onMove(long nanos, float x, float y, double vy) {
                layerWatch.onTouchMove(clock.timeNanos(), y, vy);
                poke();
            }
        });

        // 只轮询重启请求；诊断走日志，见类注释。
        scheduleWatcher();
    }

    /**
     * 每 {@link #WATCH_PERIOD_MS} 读一次「设置页请求重启本进程」。
     *
     * <p>用独立线程而不是主线程 {@code Handler}：远程设置是框架侧的 IPC，读一次可能等几毫秒；
     * 手势开始前的主线程不该为它付钱（文章「触摸按下」那一节），system_server 的主线程更不该。
     */
    private void scheduleWatcher() {
        try {
            Thread t = new Thread(new Runnable() {
                public void run() {
                    while (true) {
                        try {
                            Thread.sleep(WATCH_PERIOD_MS);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (honorRestartRequest()) {
                            return;
                        }
                    }
                }
            }, "HyperMotion-watch");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            HLog.w("重启请求的轮询线程起不来：" + t);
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
            HLog.w("按设置页的请求重启进程 " + diagBase + "（" + (System.currentTimeMillis() - req)
                    + " ms 前发出的）");
            // 不用把请求清掉：远程设置本来就写不进去；新进程的 bootAt 已经比它新，
            // 条件自然不成立，不会反复自杀。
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
            HLog.i("装入 " + instance.diagBase + " · v" + BuildInfo.VERSION
                    + "（HyperOS " + instance.hyperOs + "，Android "
                    + Build.VERSION.SDK_INT + "，总开关 "
                    + (instance.prefs.enabled() ? "开" : "关") + "，加法偏移 "
                    + (instance.additiveOn() ? "开" : "关")
                    + "，接管 " + (instance.takeoverOn() ? "开" : "关")
                    + "，变形 " + (instance.genieOn() ? "开" : instance.genieOffReason()) + "）");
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
        return prefs.enabled() && prefs.takeover() && animScalesNormal;
    }

    public boolean genieOn() {
        return prefs.enabled() && prefs.genie() && patchedCompositor;
    }

    /** 打过补丁的合成器是否在位且是新协议（由配套的 ksu 模块实测确认后写系统属性）。 */
    public boolean patchedCompositor() {
        return patchedCompositor;
    }

    /**
     * 重读补丁激活属性。属性值 = 着色器协议号，见 {@link #SF_PROTOCOL}。
     *
     * <p>每 2 秒跟着设置一起读一次；读属性是内存操作，不碰文件。状态切换时打一行日志，
     * 方便诊断「开机后变形一会儿自己好了」或「装了新补丁还是不动」。
     */
    private void refreshPatchedCompositor(boolean force) {
        String v = readProp(PROP_SF_PATCHED, "0");
        // A persistent property alone can survive module removal or a skipped boot script.
        boolean on = SF_PROTOCOL.equals(v) && SF_PROTOCOL.equals(readProp("sys.hypermotion.sf", "0"));
        boolean changed = on != patchedCompositor;
        sfPropValue = v;
        patchedCompositor = on;
        if (changed || force || !sfPatchLogged) {
            sfPatchLogged = true;
            if (on) {
                HLog.i("变形着色器补丁：协议 " + SF_PROTOCOL + " 已确认映射，允许发送变形参数");
            } else if ("1".equals(v)) {
                HLog.w("变形着色器补丁：检测到旧版补丁（协议 1），新版运行时不往它写变形参数"
                        + "（安全降级：位置 / 缩放 / 接管照常，只是没有变形形状）。"
                        + "请用新版「一键安装 / 更新补丁」重新生成并重启手机");
            } else {
                HLog.i("变形着色器补丁未激活（" + PROP_SF_PATCHED + "=" + v
                        + "）：变形不写入；若刚装好补丁，等开机校验（约 1 分钟）后再试");
            }
        }
    }

    /** 变形为什么关着（一行，给装入日志与诊断页）。 */
    private String genieOffReason() {
        if (!prefs.genie()) {
            return "关（设置）";
        }
        if ("1".equals(sfPropValue)) {
            return "关（旧版补丁协议 1，需重新安装）";
        }
        return "关（合成器补丁未确认映射）";
    }

    /** 当前运动时钟 τ，纳秒。所有弹簧都用它求值。 */
    public long tau() {
        maybeRefreshViewport();
        return clock.timeNanos();
    }

    /**
     * 重新读显示尺寸（每 2 s 最多一次）。system_server 在开机早期拿到的 DisplayMetrics 可能
     * 是 0x0，固定下来后窗口进度永远算成 0（beta.7 真机日志里 maxp=0.00、vp 不可见）。
     */
    private void maybeRefreshViewport() {
        long now = System.nanoTime();
        if (now - lastViewportRead < 2_000_000_000L) {
            return;
        }
        lastViewportRead = now;
        DisplayMetrics dm = displayMetrics();
        if (dm == null) {
            return;
        }
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        if (w <= 1 || h <= 1) {
            return;
        }
        if (w != (int) viewportW || h != (int) viewportH) {
            viewportW = w;
            viewportH = h;
            cornerPx = dm.density * 18f;
            LayerWatch lw = layerWatch;
            if (lw != null) {
                lw.setViewport(viewportW, viewportH, cornerPx);
            }
            HLog.i("显示尺寸刷新为 " + w + "x" + h);
        }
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
        // 认领这一帧：只有一个线程能把 lastTick 推到 real，其余直接返回。
        // 早先这里是「读一次、写一次」，几十条 Binder 线程会一起涌进 onFrame。
        synchronized (tickLock) {
            if (real - lastTick < 4_000_000L) {
                return;
            }
            lastTick = real;
        }
        onFrame();
    }

    /** 一帧：时钟、观测、偏移在这里一起推进一次。 */
    private void onFrame() {
        if (degraded) {
            // 降级不是无期：异常停 10 秒就重新试。以前一旦降级就再也不会开，
            // 于是一次并发异常（或一次调试中的失误）会把这个进程的效果永久关掉 ——
            // 用户那边的观感就是「重启作用域也没用」。
            maybeRecover();
            return;
        }
        // 帧回调与写入路径可能同时进来。拿不到锁就丢掉这一帧 —— 下一帧马上还会来，
        // 而两条线程同时改 LayerWatch 的状态只会互相踩。
        if (!frameLock.tryLock()) {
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
            // 活动摘要：只要写入计数变了（或还有活儿在跑）就打一行，最多 0.9 s 一次。
            // 没有这一行，诊断页读到的永远是「装入那一刻」的数字 —— 用户上滑十次，
            // 页面还写着「松手 0 · 还没见到接管」，看着像模块没动。
            int w = layerWatch.writes() + layerWatch.geometryWrites() + layerWatch.cropWrites();
            if ((w != lastLoggedWrites || layerWatch.busy())
                    && now - lastActivityLog > 900_000_000L) {
                lastActivityLog = now;
                lastLoggedWrites = w;
                HLog.i(layerWatch.activityLine());
            }
        } catch (Throwable t) {
            fail("帧处理异常", t);
        } finally {
            frameLock.unlock();
        }
    }

    /** 降级的自愈：异常停够久就按当前设置重新开张。 */
    private void maybeRecover() {
        if (System.nanoTime() - lastErrorNanos < 10_000_000_000L) {
            return;
        }
        degraded = false;
        degradedReason = null;
        errors = 0;
        try {
            applyPrefs();
            HLog.w("异常已停止 10 秒，退出降级，重新按设置改写");
        } catch (Throwable t) {
            HLog.w("退出降级时出错，保持旁路：" + t);
        }
    }

    /** 把设置里的开关同步到观测层；总开关关掉时只留旁路。 */
    private void applyPrefs() {
        boolean on = prefs.enabled();
        lastEnabled = on;
        refreshAnimationScales(false);
        layerWatch.setAdditive(on && prefs.additive());
        layerWatch.setTakeover(on && prefs.takeover() && animScalesNormal);
        refreshPatchedCompositor(false);
        layerWatch.setGenie(on && prefs.genie() && patchedCompositor);
        layerWatch.setShapeProcess(true);
        HLog.setVerbose(prefs.verbose());
    }

    /**
     * 读系统动画倍率。读不到时按 1× 处理（不能因为读不到设置就把功能关掉）。
     *
     * <p>开发者选项把倍率调成 0.5× / 10×，或无障碍「移除动画」把倍率置 0 时，系统 transition 的
     * 结束时刻与接管弹簧不再一致：接管先结束会被系统曲线拉回去，系统先结束会把接管截断。
     * 所以只要偏离 1×，就只保留加法偏移、停用接管。
     */
    private void refreshAnimationScales(boolean force) {
        long now = System.nanoTime();
        // applyPrefs 每两秒来一次；读 Settings.Global 走 ContentResolver，节流到 5 秒一次，
        // 免得动画期间在 system_server 主线程上反复查询。
        if (!force && now - lastScaleRead < 5_000_000_000L) {
            return;
        }
        lastScaleRead = now;
        // system_server 启动早期 SettingsProvider 还没就绪：这时读 ContentResolver 可能阻塞
        // 主线程，所以只认 boot_completed 之后的读数；之前按 1× 处理（保持原行为，不做改写）。
        if (!"1".equals(readProp("sys.boot_completed", "0"))) {
            animScalesNormal = true;
            return;
        }
        boolean before = animScalesNormal;
        try {
            android.content.ContentResolver cr = contentResolver();
            if (cr == null) {
                animScalesNormal = true;
                return;
            }
            animScale = android.provider.Settings.Global.getFloat(cr,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            windowScale = android.provider.Settings.Global.getFloat(cr,
                    android.provider.Settings.Global.WINDOW_ANIMATION_SCALE, 1f);
            transitionScale = android.provider.Settings.Global.getFloat(cr,
                    android.provider.Settings.Global.TRANSITION_ANIMATION_SCALE, 1f);
            animScalesNormal = TakeoverPolicy.animationsNormal(
                    animScale, windowScale, transitionScale);
        } catch (Throwable t) {
            // 失败即按 1× 处理：保守地保持原有行为，不让一次异常把接管永久关掉。
            animScalesNormal = true;
        }
        if (animScalesNormal != before || !animScalesLogged) {
            animScalesLogged = true;
            if (animScalesNormal) {
                HLog.i(String.format("系统动画倍率 %.2f/%.2f/%.2f，接管可用",
                        animScale, windowScale, transitionScale));
            } else {
                HLog.w(String.format("系统动画倍率 %.2f/%.2f/%.2f 不是 1×，已停用接管，"
                        + "只保留加法偏移；调回 1× 后自动恢复", animScale, windowScale,
                        transitionScale));
            }
        }
    }

    /** 取当前进程的 ContentResolver（桌面走 Application，system_server 走 system context）。 */
    private static android.content.ContentResolver contentResolver() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                return null;
            }
            Object context = null;
            try {
                context = at.getMethod("getApplication").invoke(thread);
            } catch (Throwable ignored) {
            }
            if (!(context instanceof android.content.Context)) {
                try {
                    context = at.getMethod("getSystemContext").invoke(thread);
                } catch (Throwable ignored) {
                }
            }
            if (context instanceof android.content.Context) {
                return ((android.content.Context) context).getContentResolver();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 诊断用的一行：当前系统动画倍率与接管是否被它挡住。 */
    private String animationSummary() {
        return String.format("系统动画倍率 %.2f/%.2f/%.2f（%s）",
                animScale, windowScale, transitionScale,
                animScalesNormal ? "接管可用" : "已停用接管");
    }

    /** 事务写入点的认领情况（诊断用）。 */
    public void noteWritePoints(String summary) {
        this.writePoints = summary;
        HLog.i("写入点：" + summary);
    }

    public String writePoints() {
        return writePoints;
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

    /** 出错时降级：所有改写立刻停掉，只留旁路记录。 */
    /** 异常停下之后隔了多久。降级是否解除就看它。 */
    private long lastErrorNanos;

    public void fail(String what, Throwable t) {
        errors++;
        lastErrorNanos = System.nanoTime();
        lastErrorNanos = System.nanoTime();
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
            HLog.w("连续 " + errors + " 次异常，已降级为旁路（效果等同未修改的系统）；"
                    + "异常停下 10 秒后会自动重试");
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
                .append("｜合成器补丁 ")
                .append(patchedCompositor ? "在位（协议 " + SF_PROTOCOL + " 已确认映射）"
                        : "未确认（属性=" + sfPropValue + "）")
                .append('\n').append(animationSummary());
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
