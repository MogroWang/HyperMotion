package io.github.mogrowang.hypermotion.xposed;

import android.os.Build;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;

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
 * <p>注入范围只放两个包：桌面与 SystemUI。{@code system}（system_server）刻意不放进 scope ——
 * 这一版没有任何功能需要它，而 system_server 里出问题要重启整机。
 */
public final class Module extends XposedModule {

    /** 支持的下界：HyperOS 3 基于 Android 16，部分机型是 Android 15。 */
    private static final int MIN_SDK = 34;

    private boolean installed;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        final Module self = this;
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
        HLog.i("模块已装入进程 " + param.getProcessName()
                + "（框架 " + getFrameworkName() + " " + getFrameworkVersion()
                + "，API " + getApiVersion() + "）");
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        // 只有把 "system" 放进 scope.list 才会走到这里。这一版不做事，只留一行记录，
        // 方便排查时区分「没注入」和「注入了但没做事」。
        HLog.i("system_server 已注入（只读）：Android " + Build.VERSION.SDK_INT);
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (installed) {
            return;
        }
        String pkg = param.getPackageName();
        MotionRuntime.Kind kind = MotionRuntime.Kind.of(pkg);
        if (kind == null) {
            return;
        }
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            HLog.w("Android " + Build.VERSION.SDK_INT + " 低于 " + MIN_SDK + "，不注入");
            detach();
            return;
        }
        // API 102 会把模块注入 scope 里那个包的所有进程；只留主进程。
        String proc = getProcessName();
        if (proc != null && !proc.equals(pkg)) {
            HLog.v("跳过子进程 " + proc);
            detach();
            return;
        }
        installed = true;
        android.content.SharedPreferences remote = null;
        try {
            remote = getRemotePreferences(io.github.mogrowang.hypermotion.rt.Prefs.GROUP);
        } catch (Throwable t) {
            HLog.w("框架没给远程设置，全部用默认值：" + t);
        }
        MotionRuntime rt = MotionRuntime.setup(kind, remote);
        Targets targets = new Targets();
        try {
            targets.resolve(param.getDefaultClassLoader());
        } catch (Throwable t) {
            HLog.e("目标解析失败", t);
        }
        Hooks hooks = new Hooks(this, rt, targets);
        try {
            hooks.install(param.getDefaultClassLoader());
        } catch (Throwable t) {
            HLog.e("注入 " + pkg + " 失败，保持原样", t);
        }
        HLog.i(pkg + "：" + hooks.report());
        HLog.i(targets.report());
        HLog.i(rt.report());
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        // 用 PackageReady 而不是 PackageLoaded 也能拿到 classloader，但 target 的类要
        // 等 AppComponentFactory 建好才齐。这里不重复安装，只记一行 —— 有的固件把
        // 桌面类延后到这一步才可解析。
        if (installed) {
            HLog.v("package ready: " + param.getPackageName());
        }
    }

    /** 进程名：ModuleLoadedParam 之后框架才知道，这里从 ApplicationInfo 侧兜底。 */
    private String getProcessName() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object current = at.getMethod("currentActivityThread").invoke(null);
            if (current != null) {
                Object name = at.getMethod("getProcessName").invoke(current);
                if (name != null) {
                    return String.valueOf(name);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 给 {@link Hooks} 用的框架能力：远程设置 + 日志。 */
    android.content.SharedPreferences remotePrefs(String group) {
        return getRemotePreferences(group);
    }

    XposedInterface iface() {
        return this;
    }
}
