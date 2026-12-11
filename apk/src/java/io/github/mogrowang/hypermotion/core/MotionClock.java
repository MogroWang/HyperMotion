package io.github.mogrowang.hypermotion.core;

/**
 * 全局唯一的运动时钟：所有通道在同一时刻求值，每帧只读一次时间。
 *
 * <p>两个作用。其一，避免各动画框架各自维护时钟、彼此相差一帧，于是两段动画交接时多出或
 * 缺少一帧的位移。其二，闭式求值本身有个副作用：主线程停顿后，按真实时间求值的动画会在下一帧
 * 一次补齐停顿期间的全部位移，表现为一次跳跃。所以这里限制每帧的步长：
 *
 * <pre>
 *   τ_k = τ_(k−1) + min(Δt_k, c·Δt_f),   c = 2.5
 * </pre>
 *
 * <p>超出的部分不再补回，动画整体推迟相同的时间 —— 停顿表现为「全部属性同时暂停、同时继续」，
 * 它们之间的相对关系不变。只有累计滞后超过 {@link #maxLagNanos} 时才一次追上，并记为一次跳变
 * （{@link #advance} 返回 true），因为它确实是不连续的。
 */
public final class MotionClock {

    /** 每帧最多前进 2.5 个标称帧间隔。 */
    public static final double STEP_FACTOR = 2.5;
    /** 累计滞后超过这个值才一次追上：默认 250 ms。 */
    public static final long DEFAULT_MAX_LAG_NANOS = 250_000_000L;

    private final long frameNanos;
    private final long maxLagNanos;

    private long lastRealNanos = 0L;
    private long tauNanos = 0L;
    private long lagNanos = 0L;
    private boolean started = false;
    private int jumps = 0;

    public MotionClock(long frameNanos, long maxLagNanos) {
        this.frameNanos = frameNanos <= 0 ? 8_333_333L : frameNanos;
        this.maxLagNanos = maxLagNanos <= 0 ? DEFAULT_MAX_LAG_NANOS : maxLagNanos;
    }

    public MotionClock(long frameNanos) {
        this(frameNanos, DEFAULT_MAX_LAG_NANOS);
    }

    /** 用一帧的真实时刻推进时钟；返回本帧是否发生了追赶（跳变）。 */
    public boolean advance(long realNanos) {
        if (!started) {
            started = true;
            lastRealNanos = realNanos;
            tauNanos = realNanos;
            return false;
        }
        long dt = realNanos - lastRealNanos;
        lastRealNanos = realNanos;
        if (dt <= 0) {
            return false;
        }
        long cap = (long) (frameNanos * STEP_FACTOR);
        long step = Math.min(dt, cap);
        lagNanos += dt - step;
        tauNanos += step;
        if (lagNanos >= maxLagNanos) {
            // 追上一个上界，剩下的继续扣着：只追 maxLag，不追全部。
            tauNanos += maxLagNanos;
            lagNanos -= maxLagNanos;
            jumps++;
            return true;
        }
        return false;
    }

    /** 当前的运动时间（纳秒）。所有通道用这一个值求值。 */
    public long timeNanos() {
        return tauNanos;
    }

    /** 被扣下的累计滞后，用于诊断。 */
    public long lagNanos() {
        return lagNanos;
    }

    public int jumpCount() {
        return jumps;
    }

    /**
     * 标称帧间隔：120 Hz 为 8.33 ms。用设备的真实刷新率初始化，
     * 但 c·Δt_f 的上限按 120 Hz 算，不受 60 Hz 屏影响。
     */
    public long frameNanos() {
        return frameNanos;
    }

    /** 复位到某一时刻（跳变，需记录原因）。 */
    public void reset(long realNanos) {
        started = true;
        lastRealNanos = realNanos;
        tauNanos = realNanos;
        lagNanos = 0L;
    }
}
