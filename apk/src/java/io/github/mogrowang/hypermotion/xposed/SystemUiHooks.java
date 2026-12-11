package io.github.mogrowang.hypermotion.xposed;

import android.view.MotionEvent;
import android.view.View;

import de.robv.android.xposed.XC_MethodHook;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;

/**
 * SystemUI 进程里的 hook。
 *
 * <p>这一版只做两件事：把触摸时间戳也收一份（SystemUI 有时先拿到手势），以及确认注入存活。
 * 导航条与手势条的位移通道（{@code sysui.handleY} / {@code sysui.navBarY}）在引擎里已经就位，
 * 但把它们接到 HyperOS 3 的具体实现上需要先看到那台机器的类名，见 docs/HYPEROS3.md。
 *
 * <p>刻意不在这里改任何东西：SystemUI 崩掉的代价比桌面上大得多。
 */
public final class SystemUiHooks {

    private SystemUiHooks() {
    }

    public static void install(HookEngine engine, final MotionRuntime rt, Targets targets,
                               ClassLoader loader) {
        // 存活探针：SystemUI 的小窗避让类（HyperOS 3 实证）。
        if (targets.clazz("SystemUI 小窗避让") != null) {
            HLog.i("SystemUI 侧解析成功，注入存活");
        }

        engine.hookMethod("android.view.View", "dispatchTouchEvent",
                new Object[]{MotionEvent.class}, "SystemUI.View.dispatchTouchEvent",
                new HookEngine.HookBody() {
                    @Override
                    protected void onBefore(XC_MethodHook.MethodHookParam param) {
                        Object e = param.args[0];
                        if (e instanceof MotionEvent) {
                            MotionEvent ev = (MotionEvent) e;
                            int act = ev.getActionMasked();
                            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_UP) {
                                rt.touch().feed(ev, System.nanoTime());
                            }
                        }
                    }
                }, View.class.getClassLoader());
    }
}
