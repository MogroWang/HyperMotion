package io.github.mogrowang.hypermotion.core;

/**
 * 全部可调参数集中在一处。运行时由设置界面写入，默认值来自文章与逐帧测量。
 *
 * <p>单位：长度 px，时间秒（Spring 的 response / 速度按秒），阈值速度 px/s。
 */
public final class MotionSpec {

    // ---- 窗口的三组弹簧（iOS SpringBoard 用三组各自到位的弹簧：位置、尺寸、布局比值，
    //      它们的滞后差就是窗口在路上的形变）。全部临界阻尼：不产生过冲的最快响应。
    public double positionResponse = 0.35;
    public double scaleResponse = 0.35;
    public double layoutResponse = 0.42;
    public double damping = 1.0;

    // ---- 关闭时的窗口尺寸：地面（桌面）缩放尚未归位时，落地补偿用
    public double referenceScale = 1.0;

    // ---- 到位判定
    /** 单个弹簧的位移容差（px）。 */
    public double epsilonPx = 0.5;
    /** 宽高比的容差。 */
    public double epsilonRatio = 2e-3;
    /** 整体落地容差（px）：飞行图标与真实图标交接的判据。 */
    public double nearPx = 1.0;

    // ---- 沿运动方向的拉伸（没有打过补丁的合成器时的仿射代替方案）
    public double strainMax = 0.08;
    public double strainSpeed = 6000.0;
    public double strainResponse = 0.15;

    // ---- 运动时钟
    public double clockStepFactor = MotionClock.STEP_FACTOR;
    public long maxLagNanos = MotionClock.DEFAULT_MAX_LAG_NANOS;
    /** 标称帧间隔按 120 Hz 算，c·Δt_f 的上限不随屏幕刷新率变化。 */
    public long nominalFrameNanos = 8_333_333L;

    // ---- 拖动途中的停住判定（滞回）
    public double pauseTheta = 240.0;
    public double pauseDelta = 60.0;

    // ---- 手势开始到过渡建立的最大容忍延迟，超过就记一次降级
    public long gestureBuildBudgetNanos = 12_000_000L;

    // ---- 飞行期间的图标：落地前一帧开始交接
    public long iconHandoffNanos = 16_000_000L;

    public MotionSpec copy() {
        MotionSpec s = new MotionSpec();
        s.positionResponse = positionResponse;
        s.scaleResponse = scaleResponse;
        s.layoutResponse = layoutResponse;
        s.damping = damping;
        s.referenceScale = referenceScale;
        s.epsilonPx = epsilonPx;
        s.epsilonRatio = epsilonRatio;
        s.nearPx = nearPx;
        s.strainMax = strainMax;
        s.strainSpeed = strainSpeed;
        s.strainResponse = strainResponse;
        s.clockStepFactor = clockStepFactor;
        s.maxLagNanos = maxLagNanos;
        s.nominalFrameNanos = nominalFrameNanos;
        s.pauseTheta = pauseTheta;
        s.pauseDelta = pauseDelta;
        s.gestureBuildBudgetNanos = gestureBuildBudgetNanos;
        s.iconHandoffNanos = iconHandoffNanos;
        return s;
    }

    public WindowMotion.Params windowParams() {
        return new WindowMotion.Params(
                new WindowMotion.SpringParams(damping, positionResponse),
                new WindowMotion.SpringParams(damping, scaleResponse),
                new WindowMotion.SpringParams(damping, layoutResponse));
    }
}
