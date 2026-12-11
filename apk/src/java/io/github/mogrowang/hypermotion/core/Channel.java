package io.github.mogrowang.hypermotion.core;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * 通道：一个可见属性唯一的写入者。
 *
 * <p>窗口落回图标的瞬间桌面抖一下、模糊在某帧恢复清晰，这类现象的根源常常不在某个动画内部，
 * 而在动画之间：同一个属性被两个模块在同一帧写入，屏幕上的值取决于谁后写，而这个顺序在各帧
 * 之间并不固定。所以这里不为写入者规定先后，而是把每个属性的写入收归一处。
 *
 * <p>通道保存该属性的当前值、速度、目标与动力学参数，并且是<b>唯一</b>向屏幕写它的对象。
 * 其他模块只能通过三种操作影响它：
 *
 * <ul>
 *   <li>{@link #retarget} —— 自当前的值与速度出发，朝新目标运动；不引入不连续。
 *   <li>{@link #follow} —— 令值等于输入给出的值，同时保留最近一段采样，用于估计松手时的初速度。
 *   <li>{@link #jump} —— 直接设定值。这是唯一允许的不连续，调用时必须给出原因并写入日志。
 * </ul>
 *
 * <p>与 Jetpack Compose 的 {@code Animatable}（用互斥量保证同一时刻只有一段动画写入）出发点
 * 相同，差别在于：通道在重定目标时保留速度，而被互斥量取消的动画需要调用方自行把速度传下去。
 */
public final class Channel {

    /** 一次跳变：谁、什么时候、为什么。 */
    public static final class Jump {
        public final long timeNanos;
        public final double from;
        public final double to;
        public final String reason;

        Jump(long timeNanos, double from, double to, String reason) {
            this.timeNanos = timeNanos;
            this.from = from;
            this.to = to;
            this.reason = reason;
        }

        @Override
        public String toString() {
            return "jump(" + from + "→" + to + " @ " + timeNanos + "ns: " + reason + ")";
        }
    }

    private final String name;
    private final Spring spring = new Spring();
    private final VelocityFit track = new VelocityFit();
    private final ArrayDeque<Jump> jumps = new ArrayDeque<Jump>();
    private boolean following;

    public Channel(String name) {
        this.name = name;
    }

    public String name() {
        return name;
    }

    public double value() {
        return spring.value();
    }

    public double velocity() {
        return spring.velocity();
    }

    public double target() {
        return spring.target();
    }

    public Spring spring() {
        return spring;
    }

    public boolean isFollowing() {
        return following;
    }

    /** 自当前状态朝新目标运动，速度保留。 */
    public void retarget(double target, long timeNanos) {
        following = false;
        spring.retarget(target, timeNanos);
    }

    /** 自当前状态朝新目标运动，并换一组动力学参数（response 秒、ζ）。 */
    public void retarget(double target, long timeNanos, double response, double damping) {
        following = false;
        spring.retarget(target, timeNanos, response, damping);
    }

    /**
     * 跟随：值等于输入，并把它记进采样。拖动期间窗口位置就由手指这样直接决定。
     * 这里不产生速度 —— 速度要在松手时从采样里拟合出来。
     */
    public void follow(double value, long timeNanos) {
        following = true;
        spring.start(value, 0.0, value, timeNanos, spring.response(), spring.damping());
        track.add(timeNanos, value);
        track.trim(timeNanos);
    }

    /**
     * 松手：把采样拟合出的速度交给弹簧，朝 {@code target} 走。
     *
     * @param target     终点
     * @param timeNanos  松手时刻
     * @param quadratic  true 用二次拟合（正在减速的对象），false 用直线拟合
     * @return 交给弹簧的初速度（px/s）
     */
    public double release(double target, long timeNanos, boolean quadratic) {
        double v = quadratic ? track.quadratic() : track.linear();
        double distance = target - spring.value();
        double response = SpringAlign.responseFor(v, distance);
        following = false;
        spring.start(spring.value(), v, target, timeNanos, response, 1.0);
        track.reset();
        return v;
    }

    /** 松手，但用调用方给的响应（例如窗口与图标不同的响应）。 */
    public double release(double target, long timeNanos, double response, boolean quadratic) {
        double v = quadratic ? track.quadratic() : track.linear();
        following = false;
        spring.start(spring.value(), v, target, timeNanos, response, 1.0);
        track.reset();
        return v;
    }

    /** 估算当前速度但不改状态（交接时用）。 */
    public double estimateVelocity() {
        return track.count() >= 4 ? track.quadratic() : track.linear();
    }

    /** 唯一的允许的不连续：直接设定值。 */
    public void jump(double value, long timeNanos, String reason) {
        jumps.addLast(new Jump(timeNanos, spring.value(), value, reason));
        while (jumps.size() > 16) {
            jumps.removeFirst();
        }
        following = false;
        spring.start(value, 0.0, value, timeNanos, spring.response(), spring.damping());
        track.reset();
    }

    /** 停在 {@code target} 上（过渡正常结束时的收尾，不是跳变）。 */
    public void settle(double target) {
        spring.start(target, 0.0, target, 0L, spring.response(), spring.damping());
        spring.snap();
        following = false;
    }

    public void evaluate(long timeNanos) {
        spring.evaluate(timeNanos);
    }

    public boolean isSettled(double epsilon) {
        return spring.isSettled(epsilon);
    }

    public Iterator<Jump> jumps() {
        return jumps.iterator();
    }

    public void clearJumpLog() {
        jumps.clear();
    }

    /** 换 response 而不动位置（下一帧求值就会按新参数走，位置连续）。 */
    public void setResponse(double response, long timeNanos) {
        spring.retarget(spring.target(), timeNanos, response, spring.damping());
    }
}
