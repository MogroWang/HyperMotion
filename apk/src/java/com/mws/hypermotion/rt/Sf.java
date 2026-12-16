package com.mws.hypermotion.rt;

import android.graphics.Matrix;
import com.mws.hypermotion.core.GeniePacket;
import android.view.SurfaceControl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 对 SurfaceControl / Transaction 的反射访问。
 *
 * <p>这几个方法都是 {@code @hide}：{@code setMatrix(SurfaceControl, Matrix, float[])}、
 * {@code setPosition}、{@code setStretchEffect}。用反射而不是编译期依赖，一是编译期不需要
 * 隐藏 API 的 stub，二是不同 Android 版本上签名变化时可以逐项降级而不是整个模块加载失败。
 */
public final class Sf {

    private static Method mSetMatrix;
    private static Method mSetPosition;
    private static Method mSetStretchEffect;
    private static Method mLayerId;
    private static Field mNativeObject;
    private static Field mName;
    private static boolean probed;

    private Sf() {
    }

    private static synchronized void probe() {
        if (probed) {
            return;
        }
        probed = true;
        Class<?> tx = null;
        try {
            tx = Class.forName("android.view.SurfaceControl$Transaction");
        } catch (Throwable t) {
            HLog.e("找不到 SurfaceControl$Transaction", t);
            return;
        }
        try {
            mSetMatrix = tx.getMethod("setMatrix", SurfaceControl.class, Matrix.class, float[].class);
        } catch (Throwable ignored) {
        }
        try {
            mSetPosition = tx.getMethod("setPosition", SurfaceControl.class, float.class, float.class);
        } catch (Throwable ignored) {
        }
        try {
            mSetStretchEffect = tx.getMethod("setStretchEffect", SurfaceControl.class,
                    float.class, float.class, float.class, float.class, float.class, float.class,
                    float.class, float.class, float.class, float.class);
        } catch (Throwable ignored) {
            // Android 31 之前没有拉伸效果，genie 变形也就没有载体。
        }
        try {
            mLayerId = SurfaceControl.class.getMethod("getLayerId");
        } catch (Throwable ignored) {
        }
        try {
            mNativeObject = SurfaceControl.class.getDeclaredField("mNativeObject");
            mNativeObject.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            mName = SurfaceControl.class.getDeclaredField("mName");
            mName.setAccessible(true);
        } catch (Throwable ignored) {
            // 字段名因固件而异；拿不到就只用于诊断，不影响功能。
        }
    }

    /** 图层名（只用于诊断/按名字避开系统栏与桌面层）；拿不到退回空串。 */
    public static String layerName(SurfaceControl sc) {
        if (sc == null) {
            return "";
        }
        probe();
        if (mName != null) {
            try {
                Object v = mName.get(sc);
                if (v instanceof String) {
                    return (String) v;
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    public static boolean hasSetMatrix() {
        probe();
        return mSetMatrix != null;
    }

    public static boolean hasSetPosition() {
        probe();
        return mSetPosition != null;
    }

    public static boolean hasStretchEffect() {
        probe();
        return mSetStretchEffect != null;
    }

    /** 同一图层可有多个 Java / native 包装；优先使用 SF 图层编号，负数空间避免混入指针。 */
    public static long layerId(SurfaceControl sc) {
        if (sc == null) {
            return 0;
        }
        probe();
        if (mLayerId != null) {
            try {
                int id = (Integer) mLayerId.invoke(sc);
                if (id >= 0) return -1L - id;
            } catch (Throwable ignored) {}
        }
        if (mNativeObject != null) {
            try {
                Object v = mNativeObject.get(sc);
                if (v instanceof Long && (Long) v != 0L) {
                    return (Long) v;
                }
            } catch (Throwable ignored) {
            }
        }
        return System.identityHashCode(sc);
    }

    /** Geometry is local to the receiving layer; only six independent floats reach SkSL. */
    public static boolean setGenie(SurfaceControl.Transaction tx, SurfaceControl sc,
                                   float left, float top, float w, float h,
                                   float wt, float ct, float wb, float cb,
                                   float blend, float radius, float scale) {
        probe();
        if (mSetStretchEffect == null || tx == null || sc == null || !isValid(sc)
                || !(w > 1 && h > 1 && w <= 16384 && h <= 16384)
                || !(Math.abs(left) < 8190 && Math.abs(top) < 8190)
                || !Float.isFinite(radius) || !(scale > 0 && scale <= 4)) return false;
        float a = GeniePacket.row(wt, ct), b = GeniePacket.row(wb, cb);
        if (!Float.isFinite(a) || !Float.isFinite(b)) return false;
        float l = GeniePacket.left(left, scale), encodedTop = GeniePacket.top(top, radius);
        try {
            mSetStretchEffect.invoke(tx, sc, w, h, blend > 0 ? a : -a, b,
                    1f, 1f, l, encodedTop, l + w, encodedTop + h);
            return true;
        } catch (Throwable t) {
            // 单个子图层句柄失效不应该把整个方法永久关掉（旧代码这里把 mSetStretchEffect 置空，
            // 一次坏图层就让后面所有变形都不再写）。只记一次。
            if (!stretchErrLogged) {
                stretchErrLogged = true;
                HLog.w("setStretchEffect 单次失败（后续失败不再刷日志）：" + t);
            }
            return false;
        }
    }

    private static boolean stretchErrLogged;

    private static boolean isValid(SurfaceControl sc) {
        try {
            return sc.isValid();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 关掉某个图层的拉伸效果（每段飞行结束后必须显式清除）。 */
    public static boolean clearStretch(SurfaceControl.Transaction tx, SurfaceControl sc) {
        probe();
        if (mSetStretchEffect == null || tx == null || sc == null || !isValid(sc)) {
            return false;
        }
        try {
            mSetStretchEffect.invoke(tx, sc,
                    0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
