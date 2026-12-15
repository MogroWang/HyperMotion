package com.mws.hypermotion.xposed;

import android.os.Build;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import com.mws.hypermotion.rt.BuildInfo;
import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.MotionRuntime;
import com.mws.hypermotion.rt.Prefs;

/**
 * 模块入口，libxposed API 102。
 *
 * <p>与旧的 legacy API（{@code IXposedHookLoadPackage} / {@code assets/xposed_init}）相比，
 * 这一版有三处实质差别，正好都是这个模块需要的：
 *
 * <ul>
 *   <li><b>拦截链</b>：{@code chain.proceed(args)} 显式传入改写的参数，而不是在
 *       {@code param.args} 上就地改。改矩阵这种「换副本」的操作因此不会污染调用方的对象。
 *   <li><b>远程设置</b>：{@code getRemotePreferences(group)} 是框架托管的正规通道，
 *       不必再依赖把模块的 SharedPreferences 文件改成世界可读。
 *   <li><b>作用域</b>：{@code META-INF/xposed/scope.list} 声明，进程名在
 *       {@link XposedModuleInterface.ModuleLoadedParam} 里直接可读。
 * </ul>
 *
 * <h3>注入范围：桌面（含子进程）与 system_server</h3>
 *
 * <p>窗口的位置与缩放由窗口管理器在 system_server 里写事务，所以作用域必须有 {@code system}。
 * 桌面侧的最近任务常常跑在 {@code com.miui.home:recents} 这个<b>子进程</b>里 —— 1.5.x 之前
 * 代码会把所有子进程 {@code detach()} 掉，于是「手势从最近任务开始」的那条路径上一处 hook
 * 都没有，表现就是「有时有效果，有时完全没反应」。现在子进程照常注入：每个进程各有一份
 * 静态状态，互不干扰，代价只是多一次装载。
 *
 * <p>SystemUI 自 1.0.0-beta.8 起移出作用域：那里只收得到触摸事件、一个图层写入点都不挂，
 * 各进程静态状态又互不相通 —— 它的触摸服务不了桌面或 system_server，只多一条热路径 hook
 * 和与 SystemUI 美化模块的接触面。
 *
 * <h3>为什么要重试</h3>
 *
 * <p>{@code onPackageLoaded} 发生在 Application 之前，个别固件此时还没把
 * {@code SurfaceControl$Transaction} 准备好；一次性安装失败后如果就此放弃，整个进程都不会再
 * 有第二次机会。所以 {@code onPackageReady} 里会再试一次，直到真的挂上至少一个写入点。
 */
public final class Module extends XposedModule {

    /** 支持的下界：HyperOS 3 基于 Android 16，部分机型是 Android 15。 */
    private static final int MIN_SDK = 34;

    private boolean installed;
    private boolean serverInstalled;
    private String processName = "";
    private MotionRuntime rt;
    private Hooks hooks;
    private int attempts;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        final Module self = this;
        try {
            processName = param.getProcessName() == null ? "" : param.getProcessName();
        } catch (Throwable ignored) {
        }
        HLog.attach(new HLog.Sink() {
            @Override
            public void log(int priority, String tag, String msg, Throwable tr) {
                if (tr != null) {
                    self.log(priority, tag, msg, tr);
                } else {
                    self.log(priority, tag, msg);
                }
            }
        });
        HLog.i("模块已装入进程 " + processName + " · v" + BuildInfo.VERSION
                + "（框架 " + getFrameworkName() + " " + getFrameworkVersion()
                + "，API " + getApiVersion() + (param.isSystemServer() ? "，system_server" : "")
                + "）");
    }

    /**
     * system_server：窗口过渡的矩阵是窗口管理器在这里写的。
     *
     * <p>挂的东西与桌面那边完全一样（{@code SurfaceControl$Transaction} 的公共面），不碰任何
     * 小米私有类。这里出问题要重启整机，所以：只在设置里开着的时候注入；拦截体里的异常一律
     * 退回 {@code proceed()}；连续三次异常自动降级为旁路。
     */
    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        if (serverInstalled) {
            return;
        }
        serverInstalled = true;
        HLog.i("system_server 已注入：Android " + Build.VERSION.SDK_INT);
        android.content.SharedPreferences remote = null;
        try {
            remote = getRemotePreferences(Prefs.GROUP);
        } catch (Throwable t) {
            HLog.w("框架没给远程设置，全部用默认值：" + t);
        }
        MotionRuntime runtime = MotionRuntime.setup(MotionRuntime.Kind.SYSTEM_SERVER, remote);
        rt = runtime;
        if (!runtime.prefs().systemServer()) {
            HLog.i("设置里关掉了 system_server 注入，只留旁路");
            return;
        }
        hooks = new Hooks(this, runtime, null);
        try {
            hooks.install(param.getClassLoader());
        } catch (Throwable t) {
            HLog.e("注入 system_server 失败，保持原样", t);
        }
        HLog.i("system_server：" + hooks.report());
        HLog.i(runtime.report());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        String pkg = param.getPackageName();
        MotionRuntime.Kind kind = MotionRuntime.Kind.of(pkg);
        if (kind == null) {
            return;
        }
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            HLog.w("Android " + Build.VERSION.SDK_INT + " 低于 " + MIN_SDK + "，不注入");
            try {
                detach();
            } catch (Throwable ignored) {
            }
            return;
        }
        String proc = processName.length() > 0 ? processName : lazyProcessName();
        if (proc.length() > 0 && !proc.equals(pkg) && !proc.startsWith(pkg + ":")) {
            // 不是这个包（框架把别的包也送进来了）：不碰。
            HLog.v("跳过 " + proc + "（不属于 " + pkg + "）");
            return;
        }
        install(kind, param.getDefaultClassLoader(), proc.length() == 0 ? pkg : proc);
    }

    /**
     * PackageReady 是第二次机会：个别固件在 PackageLoaded 时还没有目标类，
     * 或者第一次挂载因为类初始化顺序失败。已经挂上就不再重复。
     */
    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String pkg = param.getPackageName();
        MotionRuntime.Kind kind = MotionRuntime.Kind.of(pkg);
        if (kind == null || installed) {
            return;
        }
        install(kind, param.getClassLoader(), processName.length() > 0 ? processName : pkg);
    }

    private void install(MotionRuntime.Kind kind, ClassLoader loader, String proc) {
        if (installed) {
            return;
        }
        attempts++;
        if (rt == null) {
            android.content.SharedPreferences remote = null;
            try {
                remote = getRemotePreferences(Prefs.GROUP);
            } catch (Throwable t) {
                HLog.w("框架没给远程设置，全部用默认值：" + t);
            }
            rt = MotionRuntime.setup(kind, remote);
        }
        Targets targets = new Targets();
        try {
            targets.resolve(loader);
        } catch (Throwable t) {
            HLog.e("目标解析失败", t);
        }
        if (hooks == null) {
            hooks = new Hooks(this, rt, targets);
        }
        int wrote = 0;
        try {
            wrote = hooks.install(loader);
        } catch (Throwable t) {
            HLog.e("注入 " + proc + " 失败，保持原样", t);
        }
        // 只有真的挂上至少一个「会改图层」的写入点才算注入成功。否则留着重试的机会，
        // 而不是让诊断页显示「已装入」却一处都没生效。
        installed = wrote > 0;
        HLog.i(proc + "：" + hooks.report() + "，写入点 " + wrote
                + (installed ? "" : "（还没挂上，等待下一次机会）"));
        HLog.i(targets.report());
        HLog.i(rt.report());
        if (!installed && attempts >= 3) {
            HLog.w("尝试 " + attempts + " 次仍未挂上任何写入点：这台固件可能把过渡写在别处，"
                    + "见诊断里的「写入点」一行");
        }
    }

    /** 进程名：ModuleLoadedParam 之后框架才知道，这里从 ActivityThread 侧兜底。 */
    private String lazyProcessName() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object current = at.getMethod("currentActivityThread").invoke(null);
            if (current != null) {
                Object name = at.getMethod("getProcessName").invoke(current);
                if (name != null) {
                    processName = String.valueOf(name);
                    return processName;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 给 {@link Hooks} 用的框架能力：远程设置 + 日志。 */
    android.content.SharedPreferences remotePrefs(String group) {
        return getRemotePreferences(group);
    }

    XposedInterface iface() {
        return this;
    }
}
