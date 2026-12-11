package io.github.mogrowang.hypermotion.rt;

import java.lang.reflect.Method;

/**
 * 认领 {@code SurfaceControl.Transaction} 上「会改图层几何」的那些方法。
 *
 * <p>1.3.0 只挂了 {@code setMatrix(sc, Matrix, float[])} 一个重载，于是：
 *
 * <ul>
 *   <li>固件直接调 {@code setMatrix(sc, dsdx, dtdx, dtdy, dsdy)} 或 {@code setScale(sc, sx, sy)}
 *       时，模块一次写入都看不到 —— 诊断里写着「写入 0」，表现就是「开了没效果」；</li>
 *   <li>而 AOSP 的三参重载本身只是转发：
 *       <pre>
 *       setMatrix(sc, matrix, float9) {
 *           matrix.getValues(float9);
 *           setMatrix(sc, float9[MSCALE_X], float9[MSKEW_Y], float9[MSKEW_X], float9[MSCALE_Y]);
 *           setPosition(sc, float9[MTRANS_X], float9[MTRANS_Y]);
 *       }</pre>
 *       我们改过的矩阵会被原实现拆开再调一次 {@code setPosition}，偏移于是被加了两遍。</li>
 * </ul>
 *
 * <p>所以这里按「名字 + 参数形状」把每一个重载都认出来（{@link #classify}），调用方按
 * {@link Kind} 分别挂；转发造成的重复由 {@link Reentry} 挡掉。
 *
 * <p>刻意不引用任何 Android 类：这样它能在主机 JVM 上被断言（tools/HostTest.java），
 * 漏掉一个重载就不再是「碰巧没人发现」。类型按简单名匹配，够用且不需要 android.jar。
 */
public final class WritePoints {

    public enum Kind {
        /** {@code setMatrix(sc, Matrix, float[])}：完整的 9 个分量，含平移。 */
        MATRIX9,
        /** {@code setMatrix(sc, Matrix)}：同上，只是没有 float9 输出参数。 */
        MATRIX,
        /** {@code setMatrix(sc, float, float, float, float)}：只有缩放与错切，平移在 setPosition 里。 */
        MATRIX4,
        /** {@code setScale(sc, float, float)}：只有缩放。 */
        SCALE,
        /** {@code setPosition(sc, float, float)}。 */
        POSITION,
        /** {@code setAlpha(sc, float)}。 */
        ALPHA,
        /** {@code setGeometry(sc, Rect, Rect, int)}：只观察，不改写。 */
        GEOMETRY,
        /** 不归我们管。 */
        UNKNOWN
    }

    private WritePoints() {
    }

    /**
     * 这个方法是不是「会改图层几何」的写入点。
     *
     * @param name 方法名
     * @param p    参数类型
     */
    public static Kind classify(String name, Class<?>[] p) {
        if (name == null || p == null || p.length < 2) {
            return Kind.UNKNOWN;
        }
        // 第一个参数必须是图层本身；不是的话（比如 setMatrix(float[]) 那种静态工具）一律不管。
        if (!"SurfaceControl".equals(p[0].getSimpleName())) {
            return Kind.UNKNOWN;
        }
        if ("setMatrix".equals(name)) {
            if (p.length == 3 && isMatrix(p[1]) && p[2] == float[].class) {
                return Kind.MATRIX9;
            }
            if (p.length == 2 && isMatrix(p[1])) {
                return Kind.MATRIX;
            }
            if (p.length == 5 && floats(p, 1)) {
                return Kind.MATRIX4;
            }
            return Kind.UNKNOWN;
        }
        if ("setScale".equals(name) && p.length == 3 && floats(p, 1)) {
            return Kind.SCALE;
        }
        if ("setPosition".equals(name) && p.length == 3 && floats(p, 1)) {
            return Kind.POSITION;
        }
        if ("setAlpha".equals(name) && p.length == 2 && p[1] == float.class) {
            return Kind.ALPHA;
        }
        if ("setGeometry".equals(name) && p.length == 4
                && isRect(p[1]) && isRect(p[2]) && p[3] == int.class) {
            return Kind.GEOMETRY;
        }
        return Kind.UNKNOWN;
    }

    /** 遍历一个类上的全部方法并分类（只返回认得出来的）。 */
    public static Kind[] classifyAll(Method[] methods) {
        int n = 0;
        Kind[] tmp = new Kind[methods.length];
        for (Method m : methods) {
            Kind k = classify(m.getName(), m.getParameterTypes());
            if (k != Kind.UNKNOWN) {
                tmp[n++] = k;
            }
        }
        Kind[] out = new Kind[n];
        System.arraycopy(tmp, 0, out, 0, n);
        return out;
    }

    /** 挂 hook 用的 id：同一方法上换实现时要稳定且有意义。 */
    public static String hookId(Kind k) {
        switch (k) {
            case MATRIX9:
                return "tx.setMatrix";
            case MATRIX:
                return "tx.setMatrix2";
            case MATRIX4:
                return "tx.setMatrix4";
            case SCALE:
                return "tx.setScale";
            case POSITION:
                return "tx.setPosition";
            case ALPHA:
                return "tx.setAlpha";
            case GEOMETRY:
                return "tx.setGeometry";
            default:
                return "tx.unknown";
        }
    }

    private static boolean isMatrix(Class<?> c) {
        return "Matrix".equals(c.getSimpleName());
    }

    private static boolean isRect(Class<?> c) {
        return "Rect".equals(c.getSimpleName());
    }

    private static boolean floats(Class<?>[] p, int from) {
        for (int i = from; i < p.length; i++) {
            if (p[i] != float.class) {
                return false;
            }
        }
        return true;
    }
}
