package io.github.mogrowang.hypermotion.core;

/**
 * 阻尼弹簧（单位质量），按 Apple 的参数化描述：{@code response}（秒，无阻尼周期，
 * 刚度 = (2π/response)²）与 {@code damping}（阻尼比 ζ，1 为临界阻尼）。
 *
 * <p>它按绝对帧时间<b>闭式求值</b>（{@link #evaluate}），从不逐帧积分，所以掉帧或刷新率
 * 切换只改变采样时刻，不改变轨迹。重定目标时从当下的值与速度重新求解 —— 弹簧方程是线性的，
 * 因此位置与速度在那一瞬间精确连续，正是 additive 动画做的事。
 *
 * <p>单位由调用方决定（px、比值……），速度是「每秒」。非线程安全。
 */
public final class Spring {

    private double response = 0.5;
    private double damping = 1.0;
    private double target = 0.0;

    /** 相对 {@link #target} 的初始偏移与速度，在 {@code t0} 时刻。 */
    private double x0 = 0.0;
    private double v0 = 0.0;
    private long t0 = 0L;

    /** 最近一次 {@link #evaluate} 得到的值与速度。 */
    private double value = 0.0;
    private double velocity = 0.0;

    public double response() {
        return response;
    }

    public double damping() {
        return damping;
    }

    public double target() {
        return target;
    }

    public double value() {
        return value;
    }

    public double velocity() {
        return velocity;
    }

    /** 以 {@code value} 与 {@code velocity} 起步，朝 {@code target} 运动，起点时刻 {@code timeNanos}。 */
    public Spring start(double value, double velocity, double target, long timeNanos,
                        double response, double damping) {
        this.response = response <= 0 ? 0.5 : response;
        this.damping = damping <= 0 ? 1.0 : damping;
        this.target = target;
        this.x0 = value - target;
        this.v0 = velocity;
        this.t0 = timeNanos;
        this.value = value;
        this.velocity = velocity;
        return this;
    }

    /**
     * 从 {@code timeNanos} 时刻所在的位置继续朝 {@code target} 走，速度保留；
     * 可以在路上换成新的 response / damping。不引入不连续。
     */
    public void retarget(double target, long timeNanos, double response, double damping) {
        evaluate(timeNanos);
        start(value, velocity, target, Math.max(timeNanos, t0), response, damping);
    }

    public void retarget(double target, long timeNanos) {
        retarget(target, timeNanos, response, damping);
    }

    /** 求 {@code timeNanos} 时刻的值与速度（早于起点时钳到起点）。 */
    public void evaluate(long timeNanos) {
        // 时钟被扣住时 timeNanos 可能早于 t0，钳住即可：同一时刻只应求值一次。
        double t = (timeNanos - t0) / 1e9;
        if (t < 0) {
            t = 0;
        }
        double w = 2.0 * Math.PI / response;
        double z = damping;
        double x;
        double v;
        if (Math.abs(z - 1.0) < 1e-4) {
            // 临界阻尼：x = (x0 + (v0 + ωx0)t)e^(-ωt)
            double c = v0 + w * x0;
            double e = Math.exp(-w * t);
            x = e * (x0 + c * t);
            v = e * (v0 - w * c * t);
        } else if (z < 1.0) {
            // 欠阻尼：会过冲，本模块不用，保留给对照。
            double a = z * w;
            double wd = w * Math.sqrt(1.0 - z * z);
            double b = (v0 + a * x0) / wd;
            double e = Math.exp(-a * t);
            double cs = Math.cos(wd * t);
            double sn = Math.sin(wd * t);
            x = e * (x0 * cs + b * sn);
            v = e * ((b * wd - a * x0) * cs - (x0 * wd + a * b) * sn);
        } else {
            // 过阻尼：两个实根。
            double a = z * w;
            double s = w * Math.sqrt(z * z - 1.0);
            double r1 = -a + s;
            double r2 = -a - s;
            double c2 = (v0 - r1 * x0) / (r2 - r1);
            double c1 = x0 - c2;
            double e1 = Math.exp(r1 * t);
            double e2 = Math.exp(r2 * t);
            x = c1 * e1 + c2 * e2;
            v = c1 * r1 * e1 + c2 * r2 * e2;
        }
        value = target + x;
        velocity = v;
    }

    /**
     * 最近一次求值的状态是否已停在 {@code epsilon} 之内。
     *
     * <p>判据用能量幅值 A = √(x² + (v/ω)²) 而不是只看位移：由运动方程 dA²/dt = −4v²/ω ≤ 0，
     * A 单调不增，所以不会在弹簧高速经过目标的那一刻误判到位。
     */
    public boolean isSettled(double epsilon) {
        double x = value - target;
        double vw = velocity * response / (2.0 * Math.PI);
        return x * x + vw * vw < epsilon * epsilon;
    }

    /** 独立副本，供另一线程向前求值。 */
    public Spring copy() {
        Spring s = new Spring();
        s.set(this);
        return s;
    }

    public void set(Spring other) {
        response = other.response;
        damping = other.damping;
        target = other.target;
        x0 = other.x0;
        v0 = other.v0;
        t0 = other.t0;
        value = other.value;
        velocity = other.velocity;
    }

    /** 直接停在目标上，速度为 0。唯一的「不连续」，由调用方记录原因。 */
    public void snap() {
        value = target;
        velocity = 0.0;
        x0 = 0.0;
        v0 = 0.0;
    }
}
