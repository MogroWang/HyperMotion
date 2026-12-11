package io.github.mogrowang.hypermotion.core;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 手势动画系统的主体：把时钟、通道、仲裁、飞行记录串成一条每帧的流水线。
 *
 * <p>一次上滑回到桌面的一生，在这里被拆成四步，和文章的时间顺序一致：
 *
 * <ol>
 *   <li><b>按下 / 拖动</b>：窗口位置由手指决定（{@link WindowMotion#follow}），主线程只保留建立
 *       过渡所必需的工作。
 *   <li><b>松手</b>：把手指（或更准确地说，窗口在屏幕上的）速度作为 v0 交给弹簧
 *       （{@link WindowMotion#launch}），response 由 {@link SpringAlign} 按 T95 相等的准则选出。
 *   <li><b>飞行 / 打断</b>：任意一帧都可以重定目标，位置与速度由模型本身保证连续；同时飞行的
 *       窗口各有一份 {@link FlightRecord}，互不影响。
 *   <li><b>上屏</b>：各通道的当前值由唯一写入者推出，交由 rt 层在同一个事务里提交。
 * </ol>
 *
 * <p>线程模型：单线程。所有入口（触摸、帧回调、系统回调）都必须在同一个线程上调用 ——
 * 在注入场景里就是目标进程的主线程。这样通道不需要锁，也不会出现「同一帧两个写入者」。
 */
public final class MotionController {

    /** 每帧把结果推给谁。rt 层实现它，负责真正写合成器。 */
    public interface Listener {
        /** 时钟已推进、所有通道与飞行都已求值。在同一个帧回调里调用。 */
        void onFrame(MotionController controller, long tauNanos);

        /** 一段飞行收尾（落地或取消）。rt 层据此做「旧表示确认上屏后再移除」。 */
        void onFlightFinished(FlightRecord flight);

        /** 通道发生了跳变（唯一允许的不连续）。 */
        void onJump(String channel, Channel.Jump jump);
    }

    private final MotionSpec spec;
    private final Arbiter arbiter;
    private final Facts facts = new Facts();
    private final Map<Arbiter.ChannelId, Channel> channels =
            new EnumMap<Arbiter.ChannelId, Channel>(Arbiter.ChannelId.class);
    private final List<FlightRecord> flights = new ArrayList<FlightRecord>();
    private final List<FlightRecord> pendingFinish = new ArrayList<FlightRecord>();

    /** 惰性创建：注入时还不知道设备的刷新率，等第一次帧回调再定。 */
    private MotionClock clockRef;

    private Listener listener;
    private int epoch = 0;
    private boolean frozen;
    private String degradedReason;

    public MotionController(MotionSpec spec, Arbiter arbiter) {
        this.spec = spec;
        this.arbiter = arbiter;
        for (Arbiter.ChannelId id : Arbiter.ChannelId.values()) {
            channels.put(id, new Channel(id.key));
        }
    }

    public MotionSpec spec() {
        return spec;
    }

    public MotionClock clock() {
        return clockRef;
    }

    public Facts facts() {
        return facts;
    }

    public Arbiter arbiter() {
        return arbiter;
    }

    public Channel channel(Arbiter.ChannelId id) {
        return channels.get(id);
    }

    /**
     * 新建一个控制器。时钟在第一次帧回调时才创建（届时才知道设备刷新率）。
     */
    public static MotionController create(MotionSpec spec, Arbiter arbiter) {
        return new MotionController(spec, arbiter);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    private MotionClock ensureClock(long realNanos) {
        if (clockRef == null) {
            clockRef = new MotionClock(spec.nominalFrameNanos, spec.maxLagNanos);
            clockRef.reset(realNanos);
        }
        return clockRef;
    }

    /** 降级：把一切交还给系统原有的动画。降级后的效果与未修改的系统相同，不输出错误画面。 */
    public void degrade(String reason) {
        degradedReason = reason;
        frozen = true;
        for (FlightRecord f : flights) {
            f.discarded = true;
        }
        flights.clear();
        pendingFinish.clear();
        facts.reset();
        arbiter.forgetTargets();
    }

    public boolean isDegraded() {
        return frozen;
    }

    public String degradedReason() {
        return degradedReason;
    }

    /** 解除降级（重新接管）。 */
    public void resume() {
        frozen = false;
        degradedReason = null;
    }

    // ---------------------------------------------------------------- 触摸

    /** 手指按下：建立过渡。这一刻主线程上的开销必须最小。 */
    public void onTouchDown(long realNanos) {
        if (frozen) {
            return;
        }
        MotionClock c = ensureClock(realNanos);
        facts.gestureActive = true;
        facts.gesturePaused = false;
    }

    /** 拖动：跟随手指。{@code progress} 0 = 应用全屏，1 = 完全回到桌面。 */
    public void onDrag(double progress, long realNanos) {
        if (frozen) {
            return;
        }
        facts.gestureActive = true;
        facts.gestureProgress = progress;
    }

    /** 手指停住（由滞回判定给出，不是逐帧原始判定）。 */
    public void onPauseChanged(boolean paused) {
        facts.gesturePaused = paused;
    }

    public void onGestureEnd(boolean cancelled, long realNanos) {
        facts.gestureActive = false;
        if (cancelled) {
            facts.gestureProgress = 0.0;
        }
    }

    // ---------------------------------------------------------------- 飞行

    /** 新开一段飞行，代号自增。已有的同类飞行不被打断（并行）。 */
    public FlightRecord beginFlight(FlightRecord.Kind kind) {
        epoch++;
        FlightRecord f = new FlightRecord(epoch, kind);
        flights.add(f);
        return f;
    }

    /** 打断某段飞行：代号自增，旧记录作废，新记录从旧记录的状态里长出速度。 */
    public FlightRecord interrupt(FlightRecord old, FlightRecord.Kind kind, long realNanos) {
        epoch++;
        if (old != null) {
            old.discarded = true;
            old.settled = true;
            flights.remove(old);
            pendingFinish.add(old);
        }
        FlightRecord f = new FlightRecord(epoch, kind);
        if (old != null) {
            // 交接需要传递速度：新控制方从旧控制方的位置与速度出发。
            f.motion.copyFrom(old.motion);
        }
        flights.add(f);
        return f;
    }

    public List<FlightRecord> flights() {
        return flights;
    }

    public int epoch() {
        return epoch;
    }

    public void finishFlight(FlightRecord f) {
        if (f != null && !f.finished) {
            f.finished = true;
            f.settled = true;
            flights.remove(f);
            pendingFinish.add(f);
        }
    }

    /** 丢掉某个代号的所有回调（迟到的结束通知）。 */
    public boolean isStale(int flightEpoch) {
        return flightEpoch != epoch;
    }

    // ---------------------------------------------------------------- 每帧

    /**
     * 一帧。返回本帧时钟是否发生了追赶（跳变）。
     *
     * <p>次序是有意的：先推进时钟，再由事实仲裁出目标，再让通道与飞行用<b>同一个</b> τ 求值，
     * 最后一次性通知 rt 层提交。所有属性在同一刻采样，因此停顿表现为全部同时暂停、同时继续。
     */
    public boolean frame(long realNanos) {
        if (frozen) {
            return false;
        }
        MotionClock c = ensureClock(realNanos);
        boolean jumped = c.advance(realNanos);
        long tau = c.timeNanos();

        facts.windowsOpening = 0;
        facts.windowsClosing = 0;
        for (int i = 0; i < flights.size(); i++) {
            FlightRecord f = flights.get(i);
            if (f.opening) {
                facts.windowsOpening++;
            } else {
                facts.windowsClosing++;
            }
        }
        if (facts.state == Facts.State.IDLE && facts.windowsOpening > 0) {
            facts.state = Facts.State.APP;
        }

        // 每个通道：目标变了才重定目标（不引入不连续）。
        for (Arbiter.ChannelId id : Arbiter.ChannelId.values()) {
            Double target = arbiter.changedTarget(id, facts);
            if (target != null) {
                channels.get(id).retarget(target, tau);
            }
            channels.get(id).evaluate(tau);
        }

        // 每段飞行：与通道同一个 τ。
        for (int i = flights.size() - 1; i >= 0; i--) {
            FlightRecord f = flights.get(i);
            if (f.discarded) {
                continue;
            }
            f.motion.evaluate(tau, spec);
            f.capturePublished();
            if (!f.settled && f.motion.isSettled(spec)) {
                f.settled = true;
                f.endNanos = tau;
            }
        }

        if (listener != null) {
            listener.onFrame(this, tau);
        }

        // 收尾放在推送之后：合成器要先看到最后一帧，才轮到「旧表示确认上屏后再移除」。
        if (!pendingFinish.isEmpty()) {
            for (int i = 0; i < pendingFinish.size(); i++) {
                FlightRecord f = pendingFinish.get(i);
                if (listener != null) {
                    listener.onFlightFinished(f);
                }
            }
            pendingFinish.clear();
        }
        return jumped;
    }

    /** 全部通道是否都已静止（用于「桌面触摸锁」这类收尾判断）。 */
    public boolean allSettled() {
        for (Arbiter.ChannelId id : Arbiter.ChannelId.values()) {
            if (!channels.get(id).isSettled(spec.epsilonPx)) {
                return false;
            }
        }
        for (int i = 0; i < flights.size(); i++) {
            if (!flights.get(i).motion.isSettled(spec)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "MotionController(" + facts + ", flights=" + flights.size()
                + (frozen ? ", DEGRADED: " + degradedReason : "") + ")";
    }
}
