package io.github.mogrowang.hypermotion.core;

/**
 * 带滞回的阈值判定（施密特触发器）：进入与退出用不同的阈值。
 *
 * <pre>
 *   s_k = 1,          v_k &lt; θ − δ
 *   s_k = 0,          v_k &gt; θ + δ
 *   s_k = s_(k−1),    其他
 * </pre>
 *
 * <p>拖动途中系统要在每一帧判断「手指是否已经停住」，界面据此淡入最近任务卡片。直接用
 * s_k = [v_k &lt; θ] 的话，手指在阈值附近减速时测量噪声与手的自然抖动会让它数帧内反复翻转，
 * 每次翻转都触发一次图标的淡入或淡出。
 *
 * <p>驻留时间可以抑制翻转，但每一次真实的状态变化也被同样推迟。滞回两头都占：幅度小于 2δ
 * 的波动不改变判定，真实的停顿也不会被推迟。
 */
public final class Hysteresis {

    private final double enterBelow;
    private final double exitAbove;
    private boolean state;

    /** @param theta 停顿阈值（px/s）@param delta 滞回带宽的一半（px/s） */
    public Hysteresis(double theta, double delta, boolean initial) {
        this.enterBelow = theta - delta;
        this.exitAbove = theta + delta;
        this.state = initial;
    }

    /** 喂一个速度，返回判定结果。 */
    public boolean update(double velocity) {
        if (velocity < enterBelow) {
            state = true;
        } else if (velocity > exitAbove) {
            state = false;
        }
        return state;
    }

    public boolean state() {
        return state;
    }

    public void reset(boolean state) {
        this.state = state;
    }
}
