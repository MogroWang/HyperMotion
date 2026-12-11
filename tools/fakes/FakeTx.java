package fakes;

/**
 * 假的事务：把 AOSP 里 {@code SurfaceControl.Transaction} 上会改几何的写法都摆出来，
 * 外加几个「不该认」的，用来锁住分类表（rt/WritePoints）。
 */
public final class FakeTx {

    public FakeTx setMatrix(SurfaceControl sc, Matrix m, float[] f9) {
        return this;
    }

    public FakeTx setMatrix(SurfaceControl sc, Matrix m) {
        return this;
    }

    public FakeTx setMatrix(SurfaceControl sc, float a, float b, float c, float d) {
        return this;
    }

    public FakeTx setScale(SurfaceControl sc, float sx, float sy) {
        return this;
    }

    public FakeTx setPosition(SurfaceControl sc, float x, float y) {
        return this;
    }

    public FakeTx setAlpha(SurfaceControl sc, float a) {
        return this;
    }

    public FakeTx setGeometry(SurfaceControl sc, Rect src, Rect dst, int o) {
        return this;
    }

    // ---- 以下都不该被认领

    public FakeTx setLayer(SurfaceControl sc, int z) {
        return this;
    }

    public FakeTx setCrop(SurfaceControl sc, Rect r) {
        return this;
    }

    public FakeTx setMatrix(float[] f9) {
        return this;
    }

    public FakeTx setMatrix(SurfaceControl sc, Matrix m, float a, float b) {
        return this;
    }
}
