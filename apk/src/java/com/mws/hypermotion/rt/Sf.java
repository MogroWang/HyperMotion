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
     * <p><b>编码必须与 ksu-hypermotion/sksl/sf_genie.sksl 和 Android 16 的
     * StretchShaderFactory 完全对齐</b>（旧版传 width=height=0 且假设 maxAmountX/Y 直接进
     * uniform —— 实际它们不进 shader，还会被 StretchEffect::sanitize() 整个清空，
     * 表现是「变形帧在涨、画面完全没变化」）：
     *
     * <pre>
     *   width / height  = 视口尺寸（必须 > 0，否则 sanitize 清空）
     *   vectorX         = 收窄后的宽度比例 narrow（着色器读 uOverscrollX）
     *   vectorY         = 方向 ±1（着色器读 uOverscrollY：≥0 下窄，&lt;0 上窄；必须非 0 才有 hasEffect）
     *   maxAmountX / Y  = -1 / 1（只用于通过 sanitize 的非 0 检查；不进 shader uniform）
     *   mappedChild.left = -12345 × width → uScrollX = -12345 当 genie 标记
     *   mappedChild.top  = radiusRatio × height → uScrollY = 圆角比例
     * </pre>
     *
     * @param viewportW 视口宽（像素，必须 > 0）
     * @param viewportH 视口高（像素，必须 > 0）
     * @param narrow    最窄处宽度比例（0.05..1）
     * @param blend     > 0 底边收窄（漏斗下窄），< 0 顶边收窄
     * @param radiusRatio 圆角半径 / min(视口宽, 视口高)
     */
    public static boolean setGenie(SurfaceControl.Transaction tx, SurfaceControl sc,
                                   float viewportW, float viewportH,
                                   float narrow, float blend, float radiusRatio) {
        probe();
        if (mSetStretchEffect == null || tx == null || sc == null) {
            return false;
        }
        if (!(viewportW > 1f) || !(viewportH > 1f)) {
            return false;
        }
        if (!isValid(sc)) {
            return false;
        }
        float d = blend >= 0f ? 1f : -1f;
        try {
            mSetStretchEffect.invoke(tx, sc,
                    viewportW, viewportH,            // width / height：必须非 0
                    narrow, d,                       // vectorX / vectorY → uOverscrollX / uOverscrollY
                    -1f, 1f,                         // maxAmountX / maxAmountY：仅防 sanitize 清空
                    -12345f * viewportW,             // mappedChild.left → uScrollX = -12345（标记）
                    radiusRatio * viewportH,         // mappedChild.top → uScrollY
                    0f, 0f);                         // right / bottom（未用）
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
                    0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0f);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
