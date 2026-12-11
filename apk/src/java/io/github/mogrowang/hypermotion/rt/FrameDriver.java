package io.github.mogrowang.hypermotion.rt;

import android.view.Choreographer;

/**
 * 每帧一次的驱动。所有通道在这一刻一起求值，用的也是同一个 τ（{@link MotionRuntime#clockNanos()}）。
 *
 * <p>刻意不用「每帧常驻」：常驻的 Choreographer 回调会在桌面空闲时也每帧唤醒一次，纯属耗电。
 * 这里只在活动之后跑一段时间（默认 1.2 s），没有活动就自己停，下一次触摸再起。
 */
public final class FrameDriver implements Choreographer.FrameCallback {

    private static final long ACTIVE_WINDOW_NANOS = 1_200_000_000L;

    private final Choreographer choreographer;
    private final Runnable onFrame;
    private boolean scheduled;
    private long lastActivityNanos;
    private long frames;
    private long lastFrameNanos;
    private long lastIntervalNanos;

    public FrameDriver(Runnable onFrame) {
        this.choreographer = Choreographer.getInstance();
        this.onFrame = onFrame;
    }

    /** 记录一次活动（触摸、松手、收尾），把驱动窗口往后推。 */
    public void poke() {
        lastActivityNanos = System.nanoTime();
        ensureScheduled();
    }

    private void ensureScheduled() {
        if (!scheduled) {
            scheduled = true;
            choreographer.postFrameCallback(this);
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        scheduled = false;
        long now = System.nanoTime();
        if (lastFrameNanos != 0) {
            lastIntervalNanos = now - lastFrameNanos;
        }
        lastFrameNanos = now;
        frames++;
        try {
            onFrame.run();
        } catch (Throwable t) {
            // 一帧出错不能让整个模块悬着：记录后继续，下一帧还会来。
            HLog.e("帧回调异常", t);
        }
        if (now - lastActivityNanos < ACTIVE_WINDOW_NANOS) {
            ensureScheduled();
        }
    }

    public void stop() {
        if (scheduled) {
            choreographer.removeFrameCallback(this);
            scheduled = false;
        }
    }

    public long frames() {
        return frames;
    }

    public long lastIntervalNanos() {
        return lastIntervalNanos;
    }

    /**
     * 标称帧间隔：按实际观测到的最短间隔推。120 Hz 屏约 8.33 ms。
     * 运动时钟的 c·Δt_f 上限用它，60 Hz 屏上不会因此变慢。
     */
    public long nominalFrameNanos() {
        long i = lastIntervalNanos;
        if (i <= 0 || i > 20_000_000L) {
            return 8_333_333L;
        }
        return i;
    }
}
