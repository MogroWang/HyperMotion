package io.github.mogrowang.hypermotion.xposed;

import android.graphics.Matrix;
import android.view.SurfaceControl;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.LayerWatch;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;
import io.github.mogrowang.hypermotion.rt.Sf;

/**
 * 挂在 {@code SurfaceControl$Transaction} 上的那四个观察点，桌面与 system_server 共用。
 *
 * <p>为什么两边都要挂：文章的系统模型里有三个进程 —— 桌面、窗口管理器、合成器。桌面只画自己的
 * 界面，<b>窗口的位置与缩放由窗口管理器在 system_server 里写事务</b>。只注入桌面的话，
 * 「打开应用」那段写入一次都看不到，模块自然「开了没效果」（docs/HYPEROS3.md 里那句
 * 「可能窗口过渡跑在 system_server」说的就是这件事）。
 *
 * <p>改写发生在调用方<b>那个事务内部</b>：我们改的是参数，变形也是往同一个事务对象上追加的
 * {@code setStretchEffect}，所以矩阵、裁剪与形状必然同帧生效 —— 这正是文章「应当同时出现的
 * 变化放进同一个事务」要的性质。
 */
final class TransactionHooks {

    private TransactionHooks() {
    }

    static void install(Hooks hooks, final MotionRuntime rt, ClassLoader loader) {
        final LayerWatch watch = rt.layerWatch();
        final LayerWatch.Target target = new LayerWatch.Target();
        Class<?> tx;
        try {
            tx = Class.forName("android.view.SurfaceControl$Transaction", false, loader);
        } catch (Throwable t) {
            try {
                tx = Class.forName("android.view.SurfaceControl$Transaction", false,
                        ClassLoader.getSystemClassLoader());
            } catch (Throwable t2) {
                HLog.e("没有 SurfaceControl$Transaction，无法接管", t2);
                return;
            }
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
                            target.set(id, sc, chain.getThisObject());
                            LayerWatch.Patch p = watch.patchMatrix(target, m, f9, tau);
                            afterWrite(rt, watch, real);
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
                            long tau = rt.tau();
                            float x = (Float) chain.getArg(1);
                            float y = (Float) chain.getArg(2);
                            watch.onPosition(id, x, y, real, tau);
                            watch.resolvePending(id, real, tau);
                            target.set(id, sc, chain.getThisObject());
                            float[] shifted = watch.patchPosition(target, x, y);
                            afterWrite(rt, watch, real);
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
                            long real = System.nanoTime();
                            float a = (Float) chain.getArg(1);
                            watch.onAlpha(id, a, real);
                            target.set(id, sc, chain.getThisObject());
                            float patched = watch.patchAlpha(target, a);
                            afterWrite(rt, watch, real);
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

    /**
     * 写完之后：还有活儿就把帧驱动叫起来；没有帧驱动的进程改为在这里推进一帧。
     *
     * <p>只在「有偏移 / 有接管 / 等新曲线」时才 poke —— 否则 system_server 里任何一次图层写入
     * 都会让帧回调一直空转。
     */
    private static void afterWrite(MotionRuntime rt, LayerWatch watch, long real) {
        if (watch.busy()) {
            rt.poke();
        }
        rt.tick(real);
    }
}
