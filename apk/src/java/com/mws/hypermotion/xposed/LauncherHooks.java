package com.mws.hypermotion.xposed;

import android.view.InputEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.MotionRuntime;

/**
 * 桌面进程里的 hook。挂的东西只有三类，全都不依赖小米的私有实现：
 *
 * <ol>
 *   <li>{@code SurfaceControl$Transaction} 的 setMatrix / setPosition / setAlpha ——
 *       任何启动器都要经过它把窗口放到屏幕上。
 *   <li>{@code ViewRootImpl#dispatchInputEvent} —— 拿到精确到帧的松手时刻。
 *   <li>两个 HyperOS 3 的实名类，只做存活探针。
 * </ol>
 *
 * <p>小米自己的过渡动画类（{@code LaunchAnimator} 一族）在这里<b>不挂</b>：签名逐版本变化，
 * 硬挂上去只会「某个版本静默失效」。原因见 docs/HYPEROS3.md。
 */
public final class LauncherHooks {

    private LauncherHooks() {
    }

    /** @return 挂上的事务写入点数（0 表示这个进程里没有可改写的路径） */
    public static int install(Hooks hooks, Targets targets, ClassLoader loader) {
        MotionRuntime rt = MotionRuntime.get();
        int wrote = TransactionHooks.install(hooks, rt, loader);
        installTouch(hooks, rt);
        installProbes(hooks, targets, rt);
        return wrote;
    }

    // ---------------------------------------------------------------- 触摸

    private static void installTouch(Hooks hooks, final MotionRuntime rt) {
        boolean ok = hooks.hookMethod("android.view.ViewRootImpl",
                ClassLoader.getSystemClassLoader(), "dispatchInputEvent",
                new Class<?>[]{InputEvent.class}, "viewroot.input",
                "ViewRootImpl.dispatchInputEvent", new Hooks.Body() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object e = chain.getArg(0);
                        if (e instanceof MotionEvent) {
                            rt.touch().feed((MotionEvent) e, System.nanoTime());
                        }
                        return chain.proceed();
                    }
                });
        if (ok) {
            return;
        }
        // 兜底：挂在 View 上。噪声大一些，但拿得到同样的时间戳。
        hooks.hookMethod("android.view.View", ClassLoader.getSystemClassLoader(),
                "dispatchTouchEvent", new Class<?>[]{MotionEvent.class}, "view.touch",
                "View.dispatchTouchEvent", new Hooks.Body() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object e = chain.getArg(0);
                        if (e instanceof MotionEvent) {
                            MotionEvent ev = (MotionEvent) e;
                            int act = ev.getActionMasked();
                            if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_UP
                                    || act == MotionEvent.ACTION_MOVE
                                    || act == MotionEvent.ACTION_CANCEL) {
                                rt.touch().feed(ev, System.nanoTime());
                            }
                        }
                        return chain.proceed();
                    }
                });
    }

    // ---------------------------------------------------------------- 探针

    private static void installProbes(Hooks hooks, Targets targets, final MotionRuntime rt) {
        Class<?> stub = targets == null ? null : targets.clazz("手势区（边缘返回）");
        Method m = Targets.method(stub, "shouldRedirectEvent", 1);
        if (m != null) {
            hooks.hook(m, "stub.redirect", "GestureStubView.shouldRedirectEvent",
                    new Hooks.Body() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            rt.driver().poke();
                            return chain.proceed();
                        }
                    });
        }
        Class<?> recents = targets == null ? null : targets.clazz("手势区初始化");
        Method init = Targets.method(recents, "initGestureStub", 0);
        if (init != null) {
            hooks.hook(init, "recents.initstub", "BaseRecentsImpl.initGestureStub",
                    new Hooks.Body() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            HLog.i("HyperOS 手势区已初始化（注入存活）");
                            return chain.proceed();
                        }
                    });
        }
    }
}
