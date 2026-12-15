package com.mws.hypermotion.core;

/**
 * 松手时从候选图层里挑「正在动的那一个」的纯逻辑（主机可测）。
 *
 * <p>真机日志暴露出旧判据的两个错：
 * <ul>
 *   <li>隐藏图层的矩阵缩放假 0（{@code s=0.000}），旧判据把 {@code |scale−1|>0.004} 当成「在动」，
 *       于是松手时总挑到它：{@code v=(0,0) px/s}、Δv≈0，偏移对屏幕没有任何作用。</li>
 *   <li>按「写入次数最多」排序会偏向状态栏/壁纸/模糊层这些每帧都写的图层，而不是真正在飞的
 *       那个窗口。现在按几何速度（矩阵平移速度与裁剪边缘速度取大者）排序，写入次数只在同速时
 *       做次序。</li>
 * </ul>
 *
 * <p>速度来源不再只认矩阵 x/y：HyperOS 3 上有图层只写 {@code setCrop}，裁剪边缘的速度
 * 由调用方算好传进来；{@link #useCrop} 决定这次交接走裁剪通道还是矩阵通道。
 */
public final class LayerPick {

    /** 至少要有两次几何写入，才配叫「正在动」。 */
    public static final int MIN_RECENT_WRITES = 2;

    /** 距离上一次写入超过它的图层不参与。 */
    public static final long MAX_AGE_NANOS = 60_000_000L;

    /** 低于这个速度当作静止（数值噪声）。 */
    public static final double MIN_SPEED_PX_S = 1.0;

    /** 可见图层的缩放下界：s=0 的图层是隐藏/未挂载层，不能当成过渡目标。 */
    public static final float MIN_VISIBLE_SCALE = 0.04f;
    public static final float MAX_VISIBLE_SCALE = 4.0f;

    /** 完全透明的图层不参与。 */
    public static final float MIN_VISIBLE_ALPHA = 0.02f;

    /** 裁剪空到几像素时也不参与。 */
    public static final float MIN_CROP_PX = 4f;

    /** 一个候选图层的摘要。 */
    public static final class Candidate {
        public final long id;
        public final int recentWrites;
        /** 几何速度（px/s）：矩阵平移与裁剪边缘速度取大者。 */
        public final double speed;
        /** 是否可见（不是 s≈0 / α≈0 / 退化裁剪的图层）。 */
        public final boolean visible;
        public final long lastWriteReal;

        public Candidate(long id, int recentWrites, double speed, boolean visible,
                         long lastWriteReal) {
            this.id = id;
            this.recentWrites = recentWrites;
            this.speed = speed;
            this.visible = visible;
            this.lastWriteReal = lastWriteReal;
        }
    }

    private LayerPick() {
    }

    /** 这个图层像不像屏幕上看得到的那一个。 */
    public static boolean visible(float scale, float alpha, boolean hasCrop,
                                  float cropW, float cropH) {
        if (!(scale >= MIN_VISIBLE_SCALE && scale <= MAX_VISIBLE_SCALE)) {
            return false;
        }
        if (!(alpha >= MIN_VISIBLE_ALPHA)) {
            return false;
        }
        if (hasCrop && (!(cropW > MIN_CROP_PX) || !(cropH > MIN_CROP_PX))) {
            return false;
        }
        return true;
    }

    /**
     * 这次交接该用裁剪通道还是矩阵通道。
     *
     * <p>有裁剪写入且裁剪边缘速度比矩阵平移更快时用裁剪；否则用矩阵。退化时用矩阵保持旧行为。
     */
    public static boolean useCrop(boolean hasCrop, double xySpeed, double cropSpeed) {
        return hasCrop && cropSpeed >= MIN_SPEED_PX_S && cropSpeed > xySpeed;
    }

    /**
     * 返回最佳候选的下标；没有合格候选返回 -1。
     *
     * <p>过滤：可见、在动（speed ≥ {@link #MIN_SPEED_PX_S}）、写入次数够、没过期。
     * 排序：速度高优先；同速时写入多优先；再同则最近写过的优先。
     */
    public static int best(Candidate[] candidates, int count, long now) {
        if (candidates == null) {
            return -1;
        }
        int n = Math.min(count, candidates.length);
        int best = -1;
        double bestSpeed = 0;
        int bestWrites = 0;
        long bestAge = Long.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            Candidate c = candidates[i];
            if (c == null || !c.visible || !(c.speed >= MIN_SPEED_PX_S)
                    || c.recentWrites < MIN_RECENT_WRITES) {
                continue;
            }
            long age = now - c.lastWriteReal;
            if (age < 0) {
                age = 0;
            }
            if (age > MAX_AGE_NANOS) {
                continue;
            }
            boolean better = c.speed > bestSpeed
                    || (c.speed == bestSpeed && c.recentWrites > bestWrites)
                    || (c.speed == bestSpeed && c.recentWrites == bestWrites && age < bestAge);
            if (better) {
                best = i;
                bestSpeed = c.speed;
                bestWrites = c.recentWrites;
                bestAge = age;
            }
        }
        return best;
    }
}
