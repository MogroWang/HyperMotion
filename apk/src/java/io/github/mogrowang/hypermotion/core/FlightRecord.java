package io.github.mogrowang.hypermotion.core;

/**
 * 一段飞行的记录。同时飞行的窗口有几个，记录就有几份，各自开始、各自结束 ——
 * 这对应状态图里的正交区域，用来替代「当前阶段」这种单一变量。
 *
 * <p>每份记录带着一个<b>代号</b>（{@link #epoch}）。系统的结束通知可能晚于新流程的开始：
 * 被打断的打开动画在它最后一个事务生效后才执行收尾，收尾时恢复桌面上原图标的显示，而此时
 * 新手势已经因为「应用正在飞行」把该图标隐藏了 —— 于是图标在应用飞行期间出现在桌面上。
 * 处理方式是回调返回时代号不匹配就丢弃。
 */
public final class FlightRecord {

    public enum Kind {
        OPEN,
        CLOSE
    }

    private static int sNextId = 1;

    /** 记录编号，仅用于日志。 */
    public final int id = sNextId++;
    /** 流程代号：被新流程接替后，旧流程的回调一律丢弃。 */
    public final int epoch;
    public final Kind kind;
    /** 这段飞行完整的弹簧模型（含 9 行网格）。 */
    public final WindowMotion motion = new WindowMotion();

    /** 图标在未缩放桌面坐标中的矩形。 */
    public final Rect icon = new Rect();
    /** 起点的屏幕矩形。 */
    public final Rect from = new Rect();
    /** 终点的屏幕矩形（飞行期间<b>不变</b>）。 */
    public final Rect to = new Rect();

    /** 慢行在哪一侧。 */
    public double genieG;
    /** 打开为 true。 */
    public boolean opening;

    public long startNanos;
    public long endNanos;
    public boolean settled;
    public boolean discarded;
    /** 已经通知过收尾（避免重复回调）。 */
    public boolean finished;

    /** 落地补偿：桌面局部坐标中给真实图标的平移，见 {@link #landingOffset}。 */
    public float landingDx;
    public float landingDy;

    /** 最近一帧推给合成器的状态，供诊断。 */
    public final Rect publishedRect = new Rect();
    public float publishedWTop = 1f;
    public float publishedCxTop;
    public float publishedWBottom = 1f;
    public float publishedCxBottom;
    public int publishedBlend = 1;

    public FlightRecord(int epoch, Kind kind) {
        this.epoch = epoch;
        this.kind = kind;
        this.opening = kind == Kind.OPEN;
    }

    /**
     * 飞行的目标在整个过程中保持不变，差异放在落地时补偿。
     *
     * <p>让窗口追踪一个运动中的目标（桌面此时也在缩放）等于追踪一个运动对象，需要预测、提前量
     * 以及追不上时的兜底。改为：目标取图标在参考缩放 S_ref 下的屏幕位置
     * {@code P + S_ref(r − P)}；落地时桌面缩放是 s，真实图标在 {@code P + s(r − P)}。为使两者
     * 重合，在桌面局部坐标中给真实图标一个平移 δ：
     *
     * <pre>
     *   δ = (r − P)·(S_ref − s)/s
     * </pre>
     *
     * <p>随着 s → S_ref，δ 连续地趋于零：窗口的飞行不需要预测桌面的运动，落地时也不出现跳变。
     */
    public static float[] landingOffset(float px, float py, float rx, float ry, float s, float sRef) {
        if (s <= 1e-4f) {
            return new float[]{0f, 0f};
        }
        float k = (sRef - s) / s;
        return new float[]{(rx - px) * k, (ry - py) * k};
    }

    /** 代号是否已被接替。 */
    public boolean isStale(int currentEpoch) {
        return discarded || epoch != currentEpoch;
    }

    /** 把最近一帧的结果抄一份，便于在别处读而不必担心并发。 */
    public void capturePublished() {
        publishedRect.set(motion.rect);
        float[] s = motion.genieShape();
        publishedWTop = s[0];
        publishedCxTop = s[1];
        publishedWBottom = s[2];
        publishedCxBottom = s[3];
        publishedBlend = motion.genieSign;
    }

    @Override
    public String toString() {
        return "#" + id + " " + kind + " epoch=" + epoch + (settled ? " settled" : "")
                + (discarded ? " discarded" : "");
    }
}
