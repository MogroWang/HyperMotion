package com.mws.hypermotion.rt;

import android.view.Choreographer;

import java.util.Timer;
import java.util.TimerTask;

/**
 * 每帧一次的驱动。所有通道在这一刻一起求值，用的也是同一个 τ（{@link MotionRuntime#clockNanos()}）。
 *
 * <p>刻意不用「每帧常驻」：常驻的 Choreographer 回调会在桌面空闲时也每帧唤醒一次，纯属耗电。
 * 这里只在活动之后跑一段时间（默认 1.2 s），没有活动就自己停，下一次写入或触摸再起。
 *
 * <p>为什么要 Timer 兜底：system_server 的注入回调不一定在带 Looper 的线程上，
 * {@code Choreographer.getInstance()} 会抛。没有它既不能求值弹簧，也没法在「最后一次写入
 * 80 ms 之后」再看一眼 —— 写入侧的松手推断（{@link LayerWatch#inferRelease}）正是等那一帧。
 * 所以退回一个 8 ms 的守护定时器，只在活动窗口内跑。
 */
public final class FrameDriver implements Choreographer.FrameCallback {

    private static final long ACTIVE_WINDOW_NANOS = 1_200_000_000L;
    private static final long FALLBACK_FRAME_MS = 8L;

    /** Choreographer 拿不到时为 null（改用 {@link #timer}）。 */
    private final Choreographer choreographer;
    private final Timer timer;
    private final Runnable onFrame;
    /** poke 与 doFrame（主线程 / 定时器线程）共用的调度状态。 */
    private final Object lock = new Object();
    private boolean scheduled;
    private volatile long lastActivityNanos;
    private long frames;
    private long lastFrameNanos;
    private long lastIntervalNanos;

    public FrameDriver(Runnable onFrame) {
        Choreographer c = null;
        try {
            c = Choreographer.getInstance();
        } catch (Throwable ignored) {
            // 当前线程没有 Looper：走 Timer 兜底。
        }
        this.choreographer = c;
        this.timer = c == null ? new Timer("HyperMotion-frame", true) : null;
        this.onFrame = onFrame;
    }

    /** 记录一次活动（写入、触摸、松手、收尾），把驱动窗口往后推。 */
    public void poke() {
        synchronized (lock) {
            lastActivityNanos = System.nanoTime();
            ensureScheduledLocked();
        }
    }

    private void ensureScheduledLocked() {
        if (scheduled) {
            return;
        }
        scheduled = true;
        if (choreographer != null) {
            try {
                choreographer.postFrameCallback(this);
            } catch (Throwable t) {
                scheduled = false;
            }
        } else {
            try {
                timer.schedule(new TimerTask() {
                    @Override
                    public void run() {
                        synchronized (lock) {
                            if (!scheduled) {
                                return;
                            }
                        }
                        doFrame(System.nanoTime());
                    }
                }, FALLBACK_FRAME_MS);
            } catch (Throwable t) {
                scheduled = false;
            }
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        long now = System.nanoTime();
        synchronized (lock) {
            scheduled = false;
            if (lastFrameNanos != 0) {
                lastIntervalNanos = now - lastFrameNanos;
            }
            lastFrameNanos = now;
            frames++;
        }
        try {
            onFrame.run();
        } catch (Throwable t) {
            // 一帧出错不能让整个模块悬着：记录后继续，下一帧还会来。
            HLog.e("帧回调异常", t);
        }
        synchronized (lock) {
            if (now - lastActivityNanos < ACTIVE_WINDOW_NANOS) {
                ensureScheduledLocked();
            }
        }
    }

    public void stop() {
        synchronized (lock) {
            scheduled = false;
            if (choreographer != null) {
                try {
                    choreographer.removeFrameCallback(this);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public long frames() {
        synchronized (lock) {
            return frames;
        }
    }

    public long lastIntervalNanos() {
        synchronized (lock) {
            return lastIntervalNanos;
        }
    }

    /**
     * 标称帧间隔：按实际观测到的最短间隔推。120 Hz 屏约 8.33 ms。
     * 运动时钟的 c·Δt_f 上限用它，60 Hz 屏上不会因此变慢。
     */
    public long nominalFrameNanos() {
        synchronized (lock) {
            long i = lastIntervalNanos;
            if (i <= 0 || i > 20_000_000L) {
                return 8_333_333L;
            }
            return i;
        }
    }
}
