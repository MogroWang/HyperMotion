package com.mws.hypermotion.rt;

import android.view.MotionEvent;

import com.mws.hypermotion.core.VelocityFit;

/**
 * 触摸观察：只关心三件事 —— 按下的时刻、抬起的时刻、抬起之前手指有多快。
 *
 * <p>为什么不接系统的「停顿检测」就够了：文章说拖动途中要在每一帧判断手指是否停住，而系统
 * 自带的判定已经带滞回，可以直接采用它的输出。但「松手时刻」必须精确到帧，否则速度交接会
 * 落在错误的采样点上，所以这个类自己记时间戳。
 *
 * <p>不消费事件、不改事件，纯旁路。这也是降级路径的前提：即使后续所有改写都关掉，
 * 这里也只多了一次时间戳记录。
 */
public final class TouchTrace {

    private final VelocityFit fingerY = new VelocityFit();
    private final VelocityFit fingerX = new VelocityFit();

    private boolean tracking;
    private long downNanos;
    private long lastNanos;
    private float downY;
    private float lastY;
    /** 同一个 MotionEvent 可能被多个 InputEventReceiver 或 View 层级重复喂进来，按事件时间去重。 */
    private long lastEventTime = Long.MIN_VALUE;
    private int lastAction = -1;
    private int lastPointerCount = -1;

    public interface Listener {
        void onDown(long nanos, float x, float y);

        void onUp(long nanos, float x, float y, double vx, double vy, long durationNanos);

        void onMove(long nanos, float x, float y, double vy);
    }

    private Listener listener;

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** 喂一个 MotionEvent；返回 true 表示这是我们关心的事件。 */
    public boolean feed(MotionEvent ev, long eventNanos) {
        if (ev == null) {
            return false;
        }
        int action = ev.getActionMasked();
        int pointers = ev.getPointerCount();
        long eventTime = ev.getEventTime();
        if (eventTime == lastEventTime && action == lastAction && pointers == lastPointerCount) {
            return false; // 同一事件被重复投递（多级 View / 多个接收者），只算一次
        }
        lastEventTime = eventTime;
        lastAction = action;
        lastPointerCount = pointers;
        if (action == MotionEvent.ACTION_DOWN) {
            tracking = true;
            downNanos = eventNanos;
            lastNanos = eventNanos;
            downY = ev.getY();
            lastY = downY;
            fingerY.reset();
            fingerX.reset();
            fingerX.add(eventNanos, ev.getX());
            fingerY.add(eventNanos, ev.getY());
            if (listener != null) {
                listener.onDown(eventNanos, ev.getX(), ev.getY());
            }
            return true;
        }
        if (!tracking) {
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            fingerX.add(eventNanos, ev.getX());
            fingerY.add(eventNanos, ev.getY());
            fingerX.trim(eventNanos);
            fingerY.trim(eventNanos);
            lastY = ev.getY();
            lastNanos = eventNanos;
            if (listener != null) {
                listener.onMove(eventNanos, ev.getX(), ev.getY(), fingerY.quadratic());
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            fingerX.add(eventNanos, ev.getX());
            fingerY.add(eventNanos, ev.getY());
            fingerX.trim(eventNanos);
            fingerY.trim(eventNanos);
            double vy = fingerY.count() >= 4 ? fingerY.quadratic() : fingerY.linear();
            double vx = fingerX.count() >= 4 ? fingerX.quadratic() : fingerX.linear();
            tracking = false;
            if (listener != null) {
                listener.onUp(eventNanos, ev.getX(), ev.getY(), vx, vy, eventNanos - downNanos);
            }
            return true;
        }
        return false;
    }

    /** 拖动进度：0 = 起点（按下处），1 = 手指走了该走的距离。用按下时的位置做参照。 */
    public float dragProgress(float travelPx) {
        if (travelPx <= 0f) {
            return 0f;
        }
        float p = (downY - lastY) / travelPx;
        return p < 0f ? 0f : (p > 1f ? 1f : p);
    }

    public boolean tracking() {
        return tracking;
    }

    public long downNanos() {
        return downNanos;
    }
}
