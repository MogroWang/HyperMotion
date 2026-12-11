package io.github.mogrowang.hypermotion.xposed;

import android.graphics.Matrix;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.SurfaceControl;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.LayerWatch;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;
import io.github.mogrowang.hypermotion.rt.Sf;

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

    public static void install(Hooks hooks, Targets targets, ClassLoader loader) {
        MotionRuntime rt = MotionRuntime.get();
        installTransactions(hooks, rt);
        installTouch(hooks, rt);
        installProbes(hooks, targets, rt);
    }

    // ---------------------------------------------------------------- 事务

    private static void installTransactions(Hooks hooks, final MotionRuntime rt) {
        final LayerWatch watch = rt.layerWatch();
        Class<?> tx;
        try {
            tx = Class.forName("android.view.SurfaceControl$Transaction", false,
                    ClassLoader.getSystemClassLoader());
        } catch (Throwable t) {
            HLog.e("没有 SurfaceControl$Transaction，桌面上无法接管", t);
            return;
        }

        // setMatrix(sc, matrix, float9)：窗口的位置与缩放主要走这里。
        try {
            final Method setMatrix = tx.getMethod("setMatrix", SurfaceControl.class,
                    Matrix.class, float[].class);
            hooks.hook(setMatrix, "tx.setMatrix", "Transaction.setMatrix",
                    new Hooks.Body() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc == null) {
                                return chain.proceed();
                            }
                            long id = Sf.layerId(sc);
                            long real = System.nanoTime();
                            long tau = rt.tau();
                            Matrix m = (Matrix) chain.getArg(1);
                            float[] f9 = (float[]) chain.getArg(2);
                            watch.onMatrix(id, m, f9, real, tau);
                            watch.resolvePending(id, real, tau);
                            LayerWatch.Patch p = watch.patchMatrix(id, m, f9, tau);
                            if (p == null) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{
                                    sc,
                                    p.matrix != null ? p.matrix : m,
                                    p.float9 != null ? p.float9 : f9});
                        }
                    });
        } catch (Throwable t) {
            HLog.v("没有 setMatrix(SurfaceControl, Matrix, float[])");
        }

        // setPosition(sc, x, y)：另一条常见路径。
        try {
            final Method setPosition = tx.getMethod("setPosition", SurfaceControl.class,
                    float.class, float.class);
            hooks.hook(setPosition, "tx.setPosition", "Transaction.setPosition",
                    new Hooks.Body() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc == null) {
                                return chain.proceed();
                            }
                            long id = Sf.layerId(sc);
                            long real = System.nanoTime();
                            float x = (Float) chain.getArg(1);
                            float y = (Float) chain.getArg(2);
                            watch.onPosition(id, x, y, real, rt.tau());
                            watch.resolvePending(id, real, rt.tau());
                            float[] shifted = watch.patchPosition(x, y);
                            if (shifted == null) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{sc, shifted[0], shifted[1]});
                        }
                    });
        } catch (Throwable t) {
            HLog.v("没有 setPosition(SurfaceControl, float, float)");
        }

        // setGeometry(sc, src, dst, orientation)：有些过渡把位置与缩放写在目标帧上。
        // 这条路径本版只观察（见 LayerWatch.onGeometry），但它能解释「为什么没效果」。
        try {
            final Method setGeometry = tx.getMethod("setGeometry", SurfaceControl.class,
                    android.graphics.Rect.class, android.graphics.Rect.class, int.class);
            hooks.hook(setGeometry, "tx.setGeometry", "Transaction.setGeometry",
                    new Hooks.Body() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc != null) {
                                watch.onGeometry(Sf.layerId(sc),
                                        (android.graphics.Rect) chain.getArg(1),
                                        (android.graphics.Rect) chain.getArg(2),
                                        System.nanoTime());
                            }
                            return chain.proceed();
                        }
                    });
        } catch (Throwable t) {
            HLog.v("没有 setGeometry(SurfaceControl, Rect, Rect, int)");
        }

        // setAlpha(sc, alpha)：窗口淡入淡出。
        try {
            final Method setAlpha = tx.getMethod("setAlpha", SurfaceControl.class, float.class);
            hooks.hook(setAlpha, "tx.setAlpha", "Transaction.setAlpha",
                    new Hooks.Body() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc == null) {
                                return chain.proceed();
                            }
                            long id = Sf.layerId(sc);
                            float a = (Float) chain.getArg(1);
                            watch.onAlpha(id, a, System.nanoTime());
                            float patched = watch.patchAlpha(a);
                            if (patched == a) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{sc, patched});
                        }
                    });
        } catch (Throwable t) {
            HLog.v("没有 setAlpha(SurfaceControl, float)");
        }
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
