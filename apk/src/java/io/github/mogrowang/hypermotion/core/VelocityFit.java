package io.github.mogrowang.hypermotion.core;

/**
 * 从采样序列估计速度：最小二乘直线的斜率，以及（给正在减速的对象用的）二次拟合的线性项。
 *
 * <p>松手与交接都需要「对象此刻在屏幕上有多快」。逐帧差分噪声太大；对最近约
 * {@link #WINDOW_NANOS} 内的采样做最小二乘直线拟合是稳的：
 *
 * <pre>
 *   v̂ = Σ(t_i − t̄)(x_i − x̄) / Σ(t_i − t̄)²
 * </pre>
 *
 * <p>但对<b>正在减速</b>的对象，直线拟合给出的是一段时间内的平均速度，高于末端的瞬时速度 ——
 * 松手后窗口会比手指实际的速度更快。改用二次拟合
 *
 * <pre>
 *   x(t) ≈ a + b·(t − t_n) + c·(t − t_n)²,   v̂ = b
 * </pre>
 *
 * <p>可以消掉这个偏差。时间单位是秒，速度单位是「每秒」。
 */
public final class VelocityFit {

    /** 取样的时间窗：约 50 ms。 */
    public static final long WINDOW_NANOS = 50_000_000L;
    private static final int CAPACITY = 32;

    private final long[] times = new long[CAPACITY];
    private final double[] values = new double[CAPACITY];
    private int head = 0;
    private int size = 0;

    public void add(long timeNanos, double value) {
        times[head] = timeNanos;
        values[head] = value;
        head = (head + 1) % CAPACITY;
        if (size < CAPACITY) {
            size++;
        }
    }

    /** 丢掉 {@code now} 之前超过窗口的旧采样。 */
    public void trim(long now) {
        while (size > 0) {
            int oldest = (head - size + CAPACITY) % CAPACITY;
            if (now - times[oldest] > WINDOW_NANOS) {
                size--;
            } else {
                break;
            }
        }
    }

    public void reset() {
        head = 0;
        size = 0;
    }

    public int count() {
        return size;
    }

    private int index(int i) {
        return (head - size + i + CAPACITY) % CAPACITY;
    }

    /** 窗口内的平均速度（px/s）。采样不足两个时返回 0。 */
    public double linear() {
        if (size < 2) {
            return 0.0;
        }
        double tRef = times[index(size - 1)];
        double st = 0;
        double sx = 0;
        for (int i = 0; i < size; i++) {
            st += (times[index(i)] - tRef) / 1e9;
            sx += values[index(i)];
        }
        double tm = st / size;
        double xm = sx / size;
        double num = 0;
        double den = 0;
        for (int i = 0; i < size; i++) {
            double dt = (times[index(i)] - tRef) / 1e9 - tm;
            num += dt * (values[index(i)] - xm);
            den += dt * dt;
        }
        return den < 1e-12 ? 0.0 : num / den;
    }

    /**
     * 二次拟合的线性项（px/s），即末端的瞬时速度估计。
     * 采样不足四个或矩阵退化时退回 {@link #linear()}。
     */
    public double quadratic() {
        if (size < 4) {
            return linear();
        }
        double tRef = times[index(size - 1)];
        // 正规方程 AᵀA·c = Aᵀx，A = [1, dt, dt²]
        double s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0;
        double b0 = 0, b1 = 0, b2 = 0;
        for (int i = 0; i < size; i++) {
            double dt = (times[index(i)] - tRef) / 1e9;
            double dt2 = dt * dt;
            double x = values[index(i)];
            s0 += 1;
            s1 += dt;
            s2 += dt2;
            s3 += dt2 * dt;
            s4 += dt2 * dt2;
            b0 += x;
            b1 += dt * x;
            b2 += dt2 * x;
        }
        double[][] m = {{s0, s1, s2}, {s1, s2, s3}, {s2, s3, s4}};
        double[] r = {b0, b1, b2};
        double[] c = solve3(m, r);
        if (c == null) {
            return linear();
        }
        return c[1];
    }

    private static double[] solve3(double[][] a, double[] b) {
        double[][] m = new double[3][4];
        for (int i = 0; i < 3; i++) {
            System.arraycopy(a[i], 0, m[i], 0, 3);
            m[i][3] = b[i];
        }
        for (int col = 0; col < 3; col++) {
            int pivot = col;
            for (int row = col + 1; row < 3; row++) {
                if (Math.abs(m[row][col]) > Math.abs(m[pivot][col])) {
                    pivot = row;
                }
            }
            if (Math.abs(m[pivot][col]) < 1e-14) {
                return null;
            }
            double[] tmp = m[pivot];
            m[pivot] = m[col];
            m[col] = tmp;
            for (int row = col + 1; row < 3; row++) {
                double f = m[row][col] / m[col][col];
                for (int k = col; k < 4; k++) {
                    m[row][k] -= f * m[col][k];
                }
            }
        }
        double[] out = new double[3];
        for (int row = 2; row >= 0; row--) {
            double s = m[row][3];
            for (int k = row + 1; k < 3; k++) {
                s -= m[row][k] * out[k];
            }
            out[row] = s / m[row][row];
        }
        return out;
    }
}
