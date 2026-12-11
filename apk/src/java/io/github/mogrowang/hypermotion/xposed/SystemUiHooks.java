package io.github.mogrowang.hypermotion.xposed;

import android.view.MotionEvent;

import io.github.libxposed.api.XposedInterface;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;

/**
 * SystemUI 进程里的 hook。
 *
 * <p>只做两件事：把触摸时间戳也收一份（SystemUI 有时先拿到手势），以及确认注入存活。
 * 刻意不在这里改任何东西 —— SystemUI 崩掉的代价比桌面上大得多。
 */
public final class SystemUiHooks {

    private SystemUiHooks() {
    }

    public static void install(Hooks hooks, Targets targets, ClassLoader loader) {
        final MotionRuntime rt = MotionRuntime.get();
        if (targets != null && targets.clazz("SystemUI 小窗避让") != null) {
            HLog.i("SystemUI 侧解析成功，注入存活");
        }
        hooks.hookMethod("android.view.View", ClassLoader.getSystemClassLoader(),
                "dispatchTouchEvent", new Class<?>[]{MotionEvent.class}, "view.touch",
                "SystemUI.View.dispatchTouchEvent", new Hooks.Body() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object e = chain.getArg(0);
                        if (e instanceof MotionEvent) {
                            MotionEvent ev = (MotionEvent) e;
                            int act = ev.getActionMasked();
                            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_UP) {
                                rt.touch().feed(ev, System.nanoTime());
                            }
                        }
                        return chain.proceed();
                    }
                });
    }
}
