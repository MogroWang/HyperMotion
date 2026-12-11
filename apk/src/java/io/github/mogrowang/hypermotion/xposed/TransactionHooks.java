package io.github.mogrowang.hypermotion.xposed;

import android.graphics.Matrix;
import android.view.SurfaceControl;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.mogrowang.hypermotion.rt.HLog;
import io.github.mogrowang.hypermotion.rt.LayerWatch;
import io.github.mogrowang.hypermotion.rt.MotionRuntime;
import io.github.mogrowang.hypermotion.rt.Reentry;
import io.github.mogrowang.hypermotion.rt.Sf;
import io.github.mogrowang.hypermotion.rt.WritePoints;

/**
 * 挂在 {@code SurfaceControl$Transaction} 上的那些写入点，桌面与 system_server 共用。
 *
 * <p>为什么两边都要挂：文章的系统模型里有三个进程 —— 桌面、窗口管理器、合成器。桌面只画自己的
 * 界面，<b>窗口的位置与缩放由窗口管理器在 system_server 里写事务</b>。只注入桌面的话，
 * 「打开应用」那段写入一次都看不到，模块自然「开了没效果」。
 *
 * <p>改写发生在调用方<b>那个事务内部</b>：我们改的是参数，变形也是往同一个事务对象上追加的
 * {@code setStretchEffect}，所以矩阵、裁剪与形状必然同帧生效 —— 这正是文章「应当同时出现的
 * 变化放进同一个事务」要的性质。
 *
 * <h3>1.4.0：认领全部重载，并挡住转发造成的重复</h3>
 *
 * <p>1.3.0 只挂了 {@code setMatrix(sc, Matrix, float[])}。两个后果：
 *
 * <ol>
 *   <li>固件直接调 {@code setMatrix(sc, 四个 float)} 或 {@code setScale(sc, sx, sy)} 时，
 *       模块一次写入都看不到（诊断里是「写入 0」）。现在按 {@link WritePoints} 的分类把
 *       每个重载都挂上。</li>
 *   <li>三参重载在 AOSP 里只是转发：它把矩阵拆成四参 {@code setMatrix} + {@code setPosition}
 *       再调一遍。这两个调用同样会走进 hook —— 同一帧同一图层被观测两次、偏移被叠两次。
 *       现在外层在 {@code proceed} 期间打上 {@link Reentry} 标记，期间进来的写入点原样放行。</li>
 * </ol>
 */
final class TransactionHooks {

    private TransactionHooks() {
    }

    static void install(Hooks hooks, final MotionRuntime rt, ClassLoader loader) {
        final LayerWatch watch = rt.layerWatch();
        final LayerWatch.Target target = new LayerWatch.Target();
        Class<?> tx = transactionClass(loader);
        if (tx == null) {
            return;
        }

        int installed = 0;
        int seen = 0;
        for (Method m : tx.getMethods()) {
            final WritePoints.Kind kind = WritePoints.classify(m.getName(), m.getParameterTypes());
            if (kind == WritePoints.Kind.UNKNOWN) {
                continue;
            }
            seen++;
            Hooks.Body body = body(kind, rt, watch, target);
            if (body == null) {
                continue;
            }
            String label = "Transaction." + m.getName() + "（" + kind.name().toLowerCase() + "）";
            if (hooks.hook(m, WritePoints.hookId(kind), label, body)) {
                installed++;
            }
        }
        if (installed == 0) {
            HLog.e("Transaction 上一个写入点都没挂上（认出来 " + seen + " 个）", null);
        } else {
            HLog.i("事务写入点：挂上 " + installed + " / 认出 " + seen);
        }
    }

    private static Class<?> transactionClass(ClassLoader loader) {
        try {
            return Class.forName("android.view.SurfaceControl$Transaction", false, loader);
        } catch (Throwable t) {
            try {
                return Class.forName("android.view.SurfaceControl$Transaction", false,
                        ClassLoader.getSystemClassLoader());
            } catch (Throwable t2) {
                HLog.e("没有 SurfaceControl$Transaction，无法接管", t2);
                return null;
            }
        }
    }

    private static Hooks.Body body(final WritePoints.Kind kind, final MotionRuntime rt,
                                   final LayerWatch watch, final LayerWatch.Target target) {
        switch (kind) {
            case MATRIX9:
            case MATRIX:
                return new Hooks.Body() {
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (Reentry.inside()) {
                            // 我们刚放行的三参 setMatrix 转发出来的，原样走。
                            return chain.proceed();
                        }
                        Reentry.enter();
                        try {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc == null) {
                                return chain.proceed();
                            }
                            long id = Sf.layerId(sc);
                            long real = System.nanoTime();
                            long tau = rt.tau();
                            Matrix m = (Matrix) chain.getArg(1);
                            float[] f9 = kind == WritePoints.Kind.MATRIX9
                                    ? (float[]) chain.getArg(2) : null;
                            watch.onMatrix(id, m, f9, real, tau);
                            watch.resolvePending(id, real, tau);
                            target.set(id, sc, chain.getThisObject());
                            LayerWatch.Patch p = watch.patchMatrix(target, m, f9, tau);
                            afterWrite(rt, watch, real);
                            if (p == null) {
                                return chain.proceed();
                            }
                            Matrix out = p.matrix != null ? p.matrix : m;
                            if (kind == WritePoints.Kind.MATRIX9) {
                                return chain.proceed(new Object[]{sc, out,
                                        p.float9 != null ? p.float9 : f9});
                            }
                            return chain.proceed(new Object[]{sc, out});
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            case MATRIX4:
                return new Hooks.Body() {
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (Reentry.inside()) {
                            return chain.proceed();
                        }
                        Reentry.enter();
                        try {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc == null) {
                                return chain.proceed();
                            }
                            long id = Sf.layerId(sc);
                            long real = System.nanoTime();
                            long tau = rt.tau();
                            float a = (Float) chain.getArg(1);
                            float b = (Float) chain.getArg(2);
                            float c = (Float) chain.getArg(3);
                            float d = (Float) chain.getArg(4);
                            watch.onMatrix4(id, a, b, c, d, real, tau);
                            watch.resolvePending(id, real, tau);
                            target.set(id, sc, chain.getThisObject());
                            float[] p = watch.patchMatrix4(target, a, b, c, d, tau);
                            afterWrite(rt, watch, real);
                            if (p == null) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{sc, p[0], p[1], p[2], p[3]});
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            case SCALE:
                return new Hooks.Body() {
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (Reentry.inside()) {
                            return chain.proceed();
                        }
                        Reentry.enter();
                        try {
                            SurfaceControl sc = (SurfaceControl) chain.getArg(0);
                            if (sc == null) {
                                return chain.proceed();
                            }
                            long id = Sf.layerId(sc);
                            long real = System.nanoTime();
                            long tau = rt.tau();
                            float sx = (Float) chain.getArg(1);
                            float sy = (Float) chain.getArg(2);
                            watch.onScale(id, sx, sy, real, tau);
                            watch.resolvePending(id, real, tau);
                            target.set(id, sc, chain.getThisObject());
                            float[] p = watch.patchScale(target, sx, sy, tau);
                            afterWrite(rt, watch, real);
                            if (p == null) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{sc, p[0], p[1]});
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            case POSITION:
                return new Hooks.Body() {
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (Reentry.inside()) {
                            return chain.proceed();
                        }
                        Reentry.enter();
                        try {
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
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            case ALPHA:
                return new Hooks.Body() {
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (Reentry.inside()) {
                            return chain.proceed();
                        }
                        Reentry.enter();
                        try {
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
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            case GEOMETRY:
                // 有些过渡把位置/缩放写在源裁剪与目标帧上。这条路径本版只观察
                // （见 LayerWatch.onGeometry），但它能解释「为什么没效果」。
                return new Hooks.Body() {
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
                };

            default:
                return null;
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
