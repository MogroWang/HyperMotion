package io.github.mogrowang.hypermotion.xposed;

import android.os.Build;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;

/**
 * 模块入口。按进程分发，只注入三处：
 *
 * <ul>
 *   <li>{@code com.miui.home}（HyperOS 桌面）—— 手势与窗口过渡都发生在这里。
 *   <li>{@code com.android.systemui} —— 导航条 / 手势条。
 *   <li>{@code android}（system_server）—— 只放最小的一部分，尽量不碰。
 * </ul>
 *
 * <p>任何异常都不向外抛：注入失败等于「未修改的系统」，而不是「桌面崩了」。
 */
public final class MotionModule implements IXposedHookLoadPackage {

    /** 支持的 Android 版本下界：HyperOS 3 基于 Android 16，老一些的机型是 Android 15。 */
    private static final int MIN_SDK = 34;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (lp == null || lp.packageName == null) {
            return;
        }
        MotionRuntime.Kind kind = MotionRuntime.Kind.of(lp.packageName);
        if (kind == null) {
            return;
        }
        // 只注入每个包的主进程：桌面还有 :recents 之类的子进程，那些地方没必要。
        if (lp.processName != null && !lp.processName.equals(lp.packageName)) {
            return;
        }
        try {
            boot(kind, lp);
        } catch (Throwable t) {
            HLog.e("注入 " + lp.packageName + " 失败，保持原样", t);
        }
    }

    private void boot(MotionRuntime.Kind kind, XC_LoadPackage.LoadPackageParam lp) {
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            HLog.w("Android " + Build.VERSION.SDK_INT + " 低于 " + MIN_SDK + "，不注入");
            return;
        }
        MotionRuntime rt = MotionRuntime.setup(kind);
        if (rt.prefs() != null && !rt.prefs().enabled()) {
            HLog.i("总开关关闭，不注入");
            return;
        }

        HookEngine engine = new HookEngine();
        Targets targets = new Targets();
        targets.resolve(lp.classLoader);

        switch (kind) {
            case LAUNCHER:
                LauncherHooks.install(engine, rt, targets, lp.classLoader);
                break;
            case SYSTEM_UI:
                SystemUiHooks.install(engine, rt, targets, lp.classLoader);
                break;
            case FRAMEWORK:
                FrameworkHooks.install(engine, rt, targets, lp.classLoader);
                break;
            default:
                break;
        }

        HLog.i(kind.pkg + "：" + engine.report() + "；" + rt.report().replace('\n', ' '));
        HLog.i(targets.report());
    }
}
