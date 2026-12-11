package io.github.mogrowang.hypermotion.rt;

/**
 * 「这次调用是我们自己刚放行的那一次转发出来的」标记。
 *
 * <p>AOSP 的 {@code setMatrix(sc, Matrix, float9)} 自己并不落到 native：它把矩阵拆成
 * {@code setMatrix(sc, 四个 float)} 与 {@code setPosition(sc, x, y)} 再调一遍。这两个调用
 * 同样会走进我们的 hook，于是同一帧里同一个图层被观测两次、偏移被叠两次。
 *
 * <p>做法很朴素：外层 hook 在 {@code proceed} 之前 {@link #enter()}，返回之后
 * {@link #exit()}；期间进来的任何写入点一律原样放行 —— 既不再观测，也不再改写。
 * 这正是「一次写入只算一次」要的性质。
 *
 * <p>按线程存：事务的写入发生在调用方那个线程上，转发也在同一个线程里。
 */
public final class Reentry {

    private static final ThreadLocal<Boolean> INSIDE = new ThreadLocal<Boolean>();

    private Reentry() {
    }

    /** 现在是不是在「我们刚放行的那次调用」内部。 */
    public static boolean inside() {
        return Boolean.TRUE.equals(INSIDE.get());
    }

    public static void enter() {
        INSIDE.set(Boolean.TRUE);
    }

    public static void exit() {
        INSIDE.remove();
    }
}
