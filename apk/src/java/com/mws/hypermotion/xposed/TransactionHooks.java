package com.mws.hypermotion.xposed;

import android.graphics.Matrix;
import android.view.SurfaceControl;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;
import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.LayerWatch;
import com.mws.hypermotion.rt.MotionRuntime;
import com.mws.hypermotion.rt.Reentry;
import com.mws.hypermotion.rt.Sf;
import com.mws.hypermotion.rt.WritePoints;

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
 * <h3>认领全部重载，并挡住转发造成的重复</h3>
 *
 * <p>真机上的三个坑，都在这里收口：
 *
 * <ol>
 *   <li>固件可能直接调四参 {@code setMatrix} 或 {@code setScale}。只挂三参版本时，
 *       模块一次写入都看不到（诊断里是「写入 0」）。现在按 {@link WritePoints} 的分类把每个
 *       重载都挂上，并把「认出了哪些」写进诊断 —— 某个固件没有某个方法时，一眼能看出来。</li>
 *   <li>三参重载在 AOSP 里只是转发：它把矩阵拆成四参 {@code setMatrix} + {@code setPosition}
 *       再调一遍。这两个调用同样会走进 hook —— 同一帧同一图层被观测两次、偏移被叠两次。
 *       外层在 {@code proceed} 期间打上 {@link Reentry} 标记，期间进来的写入点原样放行。</li>
 *   <li>{@code getMethods()} 只返回 public 的；部分固件把 {@code setMatrix} 声明在实现类上。
 *       这里沿继承链取 {@code getDeclaredMethods()}，并按「名字 + 参数个数」去重。</li>
 * </ol>
 */
final class TransactionHooks {

    private TransactionHooks() {
    }

    static int install(Hooks hooks, final MotionRuntime rt, ClassLoader loader) {
        final LayerWatch watch = rt.layerWatch();
        Class<?> tx = transactionClass(loader);
        if (tx == null) {
            rt.noteWritePoints("找不到 android.view.SurfaceControl$Transaction");
            return 0;
        }

        List<Method> methods = geometryMethods(tx);
        List<String> found = new ArrayList<String>();
        int installed = 0;
        for (Method m : methods) {
            WritePoints.Kind kind = WritePoints.classify(m.getName(), m.getParameterTypes());
            if (kind == WritePoints.Kind.UNKNOWN) {
                continue;
            }
            found.add(m.getName() + "/" + m.getParameterTypes().length);
            Hooks.Body body = body(kind, rt, watch);
            if (body == null) {
                continue;
            }
            String id = WritePoints.hookId(kind, m.getParameterTypes().length);
            String label = "Transaction." + m.getName() + "/" + m.getParameterTypes().length
                    + "（" + kind.name().toLowerCase() + "）";
            if (hooks.hook(m, id, label, body)) {
                installed++;
            }
        }
        // reparent：记录「动画 leash（容器）→ 真实窗口 buffer 子层」的映射，形状必须写到子层，
        // 写在没有 buffer 的 leash 上不会画出任何东西。不计入写入点数量（写入点仍是那 7 个）。
        boolean reparentHooked = false;
        try {
            Method rep = tx.getMethod("reparent", SurfaceControl.class, SurfaceControl.class);
            reparentHooked = hooks.hook(rep, "tx.reparent", "Transaction.reparent（父子层映射）",
                    new Hooks.Body() {
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object a = chain.getArg(0);
                            Object b = chain.getArg(1);
                            if (a instanceof SurfaceControl) {
                                watch.onReparent((SurfaceControl.Transaction) chain.getThisObject(), (SurfaceControl) a,
                                        b instanceof SurfaceControl ? (SurfaceControl) b : null,
                                        System.nanoTime());
                            }
                            return chain.proceed();
                        }
                    });
        } catch (Throwable t) {
            HLog.v("找不到 Transaction.reparent（" + t.getClass().getSimpleName() + "）");
        }
        if (reparentHooked) {
            HLog.i("父子层映射：reparent 已挂（变形会写到窗口 buffer 子层）");
        } else {
            HLog.w("父子层映射：reparent 没挂上 —— 形状只能写到被 hook 的图层");
        }
        String summary = "认出 " + found.size() + " 个：" + join(found)
                + "；挂上 " + installed + " 个";
        rt.noteWritePoints(summary);
        if (installed == 0) {
            HLog.e("Transaction 上一个写入点都没挂上 —— " + summary, null);
        } else {
            HLog.i("事务写入点：" + summary);
        }
        return installed;
    }

    /** 沿继承链收集所有非静态、非抽象方法，按名字与参数个数去重。 */
    static List<Method> geometryMethods(Class<?> tx) {
        Map<String, Method> unique = new LinkedHashMap<String, Method>();
        for (Class<?> c = tx; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] ms;
            try {
                ms = c.getDeclaredMethods();
            } catch (Throwable t) {
                // 某些 ROM 的类带缺失的注解类型，getDeclaredMethods 会抛 —— 跳过这一层。
                HLog.w("读取 " + c.getName() + " 的方法失败：" + t);
                continue;
            }
            for (Method m : ms) {
                int mod = m.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isAbstract(mod) || m.isSynthetic()
                        || m.isBridge()) {
                    continue;
                }
                String key = m.getName() + "/" + m.getParameterTypes().length;
                if (!unique.containsKey(key)) {
                    unique.put(key, m);
                }
            }
        }
        List<Method> out = new ArrayList<Method>(unique.values());
        Collections.sort(out, new Comparator<Method>() {
            public int compare(Method a, Method b) {
                int n = a.getName().compareTo(b.getName());
                return n != 0 ? n : a.getParameterTypes().length - b.getParameterTypes().length;
            }
        });
        return out;
    }

    private static String join(List<String> v) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < v.size(); i++) {
            if (i > 0) {
                b.append(", ");
            }
            b.append(v.get(i));
        }
        return b.toString();
    }

    private static Class<?> transactionClass(ClassLoader loader) {
        for (ClassLoader l : new ClassLoader[]{loader, ClassLoader.getSystemClassLoader()}) {
            try {
                return Class.forName("android.view.SurfaceControl$Transaction", false, l);
            } catch (Throwable ignored) {
            }
        }
        HLog.e("没有 SurfaceControl$Transaction，无法接管", null);
        return null;
    }

    private static Hooks.Body body(final WritePoints.Kind kind, final MotionRuntime rt,
                                   final LayerWatch watch) {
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
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
                            LayerWatch.Patch p = watch.patchMatrix(target, m, f9, tau);
                            afterWrite(rt, watch, real);
                            if (p == null) {
                                return chain.proceed();
                            }
                            Matrix out = p.matrix != null ? p.matrix : m;
                            if (kind == WritePoints.Kind.MATRIX9) {
                                return chain.proceed(new Object[]{sc, out,
                                        f9});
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
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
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
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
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
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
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
                            long tau = rt.tau();
                            float a = (Float) chain.getArg(1);
                            watch.onAlpha(id, a, real);
                            watch.resolvePending(id, real, tau);
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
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
                // 有些过渡把位置/缩放写在源裁剪与目标帧上。以前这条路径只观察，等于
                // 「看得到、不接管」；目标帧是父坐标里的矩形，量纲与位置一致，所以加法偏移
                // 可以直接落在它上面（见 LayerWatch.patchGeometry）。源裁剪不动。
                // 与其它写入点一样走 Reentry：若这个方法内部再转发到 setCrop 等被认领的方法，
                // 内层原样放行，避免同一帧同一事务里偏移被叠加两次。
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
                            android.graphics.Rect src = (android.graphics.Rect) chain.getArg(1);
                            android.graphics.Rect dst = (android.graphics.Rect) chain.getArg(2);
                            watch.onGeometry(id, src, dst, real);
                            watch.resolvePending(id, real, tau);
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
                            android.graphics.Rect moved = watch.patchGeometry(target, dst);
                            afterWrite(rt, watch, real);
                            if (moved == null) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{sc, src, moved, chain.getArg(3)});
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            case CROP:
                // 裁剪以前只观察。HyperOS 的窗口过渡大量走它（真机日志：crop 785 次、
                // 矩阵 0 次），而这条通道上的图层没有任何 setPosition —— 不在这里施加偏移，
                // 就永远「写入几千次、画面纹丝不动」。偏移是衰减的误差项，不会把画面挪走。
                // 同样走 Reentry，挡住内部转发或其它路径的重复进入。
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
                            android.graphics.Rect crop =
                                    (android.graphics.Rect) chain.getArg(1);
                            watch.onCrop(id, crop, real);
                            // 只写 setCrop 的图层：下一帧的裁剪就是「新曲线的第一个值」，
                            // 不动它（这里不 resolve），裁剪通道的 Δv 永远算不出来。
                            watch.resolvePending(id, real, tau);
                            LayerWatch.Target target = new LayerWatch.Target();
                            target.set(id, sc, chain.getThisObject());
                            watch.applyShape(target, real, tau);
                            android.graphics.Rect moved = watch.patchCrop(target, crop);
                            afterWrite(rt, watch, real);
                            if (moved == null) {
                                return chain.proceed();
                            }
                            return chain.proceed(new Object[]{sc, moved});
                        } finally {
                            Reentry.exit();
                        }
                    }
                };

            default:
                return null;
        }
    }

    /**
     * 写完之后：每次写入都要把帧驱动推起来，没有帧驱动的进程改为在这里推进一帧。
     *
     * <p>以前只在 {@code watch.busy()} 时 poke —— 但 system_server 里没有触摸 hook，
     * 而 {@code busy()} 要等接管 / 偏移 / 待起跳先开始；写入侧的松手推断又必须在「最后一次写入
     * 之后停顿 80 ms」才能跑。结果就是写入涨到几千次，帧回调一次都没来，推断永远不发生，
     * 诊断里「松手 0、接管 0、修正 0」。写入本身就是活动：由它来推进驱动窗口（空闲时
     * 1.2 s 后自动停），推断才能等到停顿的那一帧。
     */
    private static void afterWrite(MotionRuntime rt, LayerWatch watch, long real) {
        rt.poke();
        rt.tick(real);
    }
}
