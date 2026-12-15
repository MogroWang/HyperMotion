package com.mws.hypermotion.core;

/**
 * 松手时从候选图层里挑「正在动的那一个」的纯逻辑（主机可测）。
 *
 * <p>判据沿用原来的：最近 60 ms 内有几何写入、100 ms 窗口内至少写过 2 次、确实在变形或位移。
 * 变化只在于：同为最多写入时，选最近写过的那个（旧实现按哈希表遍历顺序，谁先被遍历到谁赢）；
 * 透明度写入由调用方排除在热度之外（它不改几何，却能把一个静止图层推成 hot layer）。
 */
public final class LayerPick {

    /** 至少要有两次几何写入，才配叫「正在动」。 */
    public static final int MIN_RECENT_WRITES = 2;

    /** 距离上一次写入超过它的图层不参与。 */
    public static final long MAX_AGE_NANOS = 60_000_000L;

    /** 一个候选图层的摘要。 */
    public static final class Candidate {
        public final long id;
        public final int recentWrites;
        public final boolean moving;
        public final long lastWriteReal;

        public Candidate(long id, int recentWrites, boolean moving, long lastWriteReal) {
            this.id = id;
            this.recentWrites = recentWrites;
            this.moving = moving;
            this.lastWriteReal = lastWriteReal;
        }
    }

    private LayerPick() {
    }

    /**
     * 返回最佳候选的下标；没有合格候选返回 -1。
     *
     * <p>先过滤（在动、写入次数够、没过期），再按「写入多优先、最近写优先」挑。
     */
    public static int best(Candidate[] candidates, int count, long now) {
        if (candidates == null) {
            return -1;
        }
        int n = Math.min(count, candidates.length);
        int best = -1;
        int bestWrites = 0;
        long bestAge = Long.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            Candidate c = candidates[i];
            if (c == null || !c.moving || c.recentWrites < MIN_RECENT_WRITES) {
                continue;
            }
            long age = now - c.lastWriteReal;
            if (age < 0) {
                age = 0;
            }
            if (age > MAX_AGE_NANOS) {
                continue;
            }
            if (c.recentWrites > bestWrites
                    || (c.recentWrites == bestWrites && age < bestAge)) {
                best = i;
                bestWrites = c.recentWrites;
                bestAge = age;
            }
        }
        return best;
    }
}
