package com.mws.hypermotion.rt;

import android.graphics.Matrix;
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
    private static Field mNativeObject;
    private static Field mName;
    private static boolean probed;

    private Sf() {
    }

    private static void probe() {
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

    /** 图层的原生指针，用作身份标识；拿不到时退回 identityHashCode。 */
    public static long layerId(SurfaceControl sc) {
        if (sc == null) {
            return 0;
        }
        probe();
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

    /**
     * 调 setStretchEffect 写入 genie 参数。
     *
     * <p>打包表与 {@code ksu-hypermotion/sksl/sf_genie.sksl} 里的注释逐项对应：
     *
     * <pre>
     *   maxAmountX = −1  → 这一帧画 genie（否则走原来的拉伸分支）
     *   maxAmountY       → 混合符号：> 0 为 √u，< 0 为 1 − √(1 − u)
     *   vectorX / vectorY        → 顶行宽度、顶行中心偏移（以矩形宽度为单位）
     *   childL / childT          → 底行宽度、底行中心偏移
     *   childR / childB          → 圆角半径（px）、内容高度与矩形高度之比 k
     *   width / height           → 不用（0）
     * </pre>
     *
     * <p>没打过补丁的合成器会把这一串当作普通的过滚动拉伸，看起来是一点轻微变形而不是漏斗，
     * 属于可接受的降级 —— 它不会让画面出错，也不会崩。
     *
     * @param wTop     顶行宽度
     * @param cxTop    顶行中心偏移
     * @param wBottom  底行宽度
     * @param cxBottom 底行中心偏移
     * @param blend    -1 或 +1
     * @param radius   圆角半径（px）
     */
    public static boolean setGenie(SurfaceControl.Transaction tx, SurfaceControl sc,
                                   float wTop, float cxTop, float wBottom, float cxBottom,
                                   float blend, float radius) {
        probe();
        if (mSetStretchEffect == null || tx == null || sc == null) {
            return false;
        }
        try {
            mSetStretchEffect.invoke(tx, sc,
                    0f, 0f,                          // width / height：不用
                    wTop, cxTop,                     // vectorX / vectorY
                    -1f, blend,                      // maxAmountX 为 genie 标记，maxAmountY 为混合符号
                    wBottom, cxBottom, radius, 1f);  // childRelative*
            return true;
        } catch (Throwable t) {
            HLog.e("setStretchEffect 失败", t);
            mSetStretchEffect = null;
            return false;
        }
    }

    /** 关掉某个图层的拉伸效果（每段飞行结束后必须显式清除）。 */
    public static boolean clearStretch(SurfaceControl.Transaction tx, SurfaceControl sc) {
        probe();
        if (mSetStretchEffect == null || tx == null || sc == null) {
            return false;
        }
        try {
            mSetStretchEffect.invoke(tx, sc,
                    0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0f);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
