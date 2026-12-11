package io.github.mogrowang.hypermotion.core;

/** 纯 Java 的浮点矩形，让 core 不依赖 Android，可以在主机 JVM 上跑断言。 */
public final class Rect {

    public float left;
    public float top;
    public float right;
    public float bottom;

    public Rect() {
    }

    public Rect(float left, float top, float right, float bottom) {
        set(left, top, right, bottom);
    }

    public Rect(Rect other) {
        set(other);
    }

    public void set(float left, float top, float right, float bottom) {
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
    }

    public void set(Rect o) {
        set(o.left, o.top, o.right, o.bottom);
    }

    public float width() {
        return right - left;
    }

    public float height() {
        return bottom - top;
    }

    public float centerX() {
        return (left + right) * 0.5f;
    }

    public float centerY() {
        return (top + bottom) * 0.5f;
    }

    public boolean isEmpty() {
        return right <= left || bottom <= top;
    }

    /** 宽高比（高/宽）。 */
    public double aspect() {
        return width() > 0f ? (double) height() / width() : 1.0;
    }

    public void union(Rect o) {
        left = Math.min(left, o.left);
        top = Math.min(top, o.top);
        right = Math.max(right, o.right);
        bottom = Math.max(bottom, o.bottom);
    }

    @Override
    public String toString() {
        return "Rect(" + left + ", " + top + ", " + right + ", " + bottom + ")";
    }
}
