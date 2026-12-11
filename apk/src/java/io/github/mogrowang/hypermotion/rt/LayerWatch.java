package io.github.mogrowang.hypermotion.rt;

import android.graphics.Matrix;

import io.github.mogrowang.hypermotion.core.VelocityFit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 观察并改写 {@code SurfaceControl.Transaction} 对图层的写入。
 *
 * <p>这是整个模块里唯一真正「跨 ROM」的一层：{@code setMatrix} / {@code setPosition} /
 * {@code setAlpha} 是任何 Android 启动器都要用到的公共面（虽然是 {@code @hide}），不必知道
 * 小米把过渡写在哪个类里。分工是：
 *
 * <ul>
 *   <li><b>旁路（默认）</b>：只记录每个图层每帧写了什么，据此拟合出窗口在屏幕上的位置、
 *       缩放与其速度。不做任何改写 —— 这就是文章里「先接入真实事件，只记录判定」那一步。
 *   <li><b>接管</b>：松手后把速度差做成一个衰减的偏移叠加到系统自己的值上（{@link Additive}）。
 *       系统的曲线继续跑，我们只补一个误差项，因此位置连续、速度也连续。
 * </ul>
 *
 * <p>这样做的代价是：一次只能有一段活跃的修正（并行飞行要结构化接管才做得到），
 * 且修正只作用于「正在动的那一个图层」。收益是它不依赖任何固件特定的类名，装上去就有效果。
 */
public final class LayerWatch {

    /** 一段修正的延迟起跳信息。 */
    private static final class Pending {
        long layerId;
        long releaseNanos;
        double vPreX;
        double vPreY;
        double vPreScale;
        float m0x;
        float m0y;
        float m0scale;
        boolean valid;
    }

    /** 单个图层的观测。 */
    private static final class Track {
        long id;
        float x;
        float y;
        float scale = 1f;
        float alpha = 1f;
        boolean hasWrite;
        long lastWriteNanos;
        long lastFrameNanos;
        int writesInFrame;
        int recentWrites;
        long recentWindowStart;
        final VelocityFit fitX = new VelocityFit();
        final VelocityFit fitY = new VelocityFit();
        final VelocityFit fitScale = new VelocityFit();
        float prevX;
        float prevY;
        float prevScale;
        long prevNanos;

        void sample(long now) {
            if (prevNanos != 0 && now > prevNanos) {
                fitX.add(now, x);
                fitY.add(now, y);
                fitScale.add(now, scale);
                fitX.trim(now);
                fitY.trim(now);
                fitScale.trim(now);
            }
            prevX = x;
            prevY = y;
            prevScale = scale;
            prevNanos = now;
        }
    }

    private final Map<Long, Track> tracks = new HashMap<Long, Track>();
    private final Additive offset = new Additive();
    private final Pending pending = new Pending();

    private final List<Long> scratch = new ArrayList<Long>();
    private Prefs prefs;
    private boolean takeover = true;
    private boolean observing;
    private long lastReleaseNanos;
    private int corrections;

    public void setPrefs(Prefs p) {
        this.prefs = p;
    }

    public void setTakeover(boolean on) {
        this.takeover = on;
    }

    public boolean takeover() {
        return takeover;
    }

    public void setObserving(boolean on) {
        this.observing = on;
    }

    public boolean observing() {
        return observing;
    }

    public Additive offset() {
        return offset;
    }

    public int corrections() {
        return corrections;
    }

    // ---------------------------------------------------------------- 观测

    /** setMatrix 被调用：{@code float9} 可能是 null（此时用 Matrix 本体）。 */
    public void onMatrix(long layerId, Matrix matrix, float[] float9, long now) {
        Track t = track(layerId, now);
        if (float9 != null && float9.length >= 9) {
            t.scale = float9[0];
            t.x = float9[2];
            t.y = float9[5];
        } else if (matrix != null) {
            float[] v = new float[9];
            matrix.getValues(v);
            t.scale = v[0];
            t.x = v[2];
            t.y = v[5];
        }
        t.hasWrite = true;
        t.writesInFrame++;
        bumpRecent(t, now);
        t.sample(now);
        resolvePending(t, now);
    }

    public void onPosition(long layerId, float x, float y, long now) {
        Track t = track(layerId, now);
        t.x = x;
        t.y = y;
        t.hasWrite = true;
        t.writesInFrame++;
        bumpRecent(t, now);
        t.sample(now);
        resolvePending(t, now);
    }

    public void onAlpha(long layerId, float a, long now) {
        Track t = track(layerId, now);
        t.alpha = a;
        t.hasWrite = true;
        t.writesInFrame++;
        bumpRecent(t, now);
    }

    private void bumpRecent(Track t, long now) {
        if (now - t.recentWindowStart > 100_000_000L) {
            t.recentWindowStart = now;
            t.recentWrites = 0;
        }
        t.recentWrites++;
    }

    private Track track(long id, long now) {
        Track t = tracks.get(id);
        if (t == null) {
            t = new Track();
            t.id = id;
            t.recentWindowStart = now;
            tracks.put(id, t);
        }
        return t;
    }

    // ---------------------------------------------------------------- 改写

    /**
     * 把偏移叠到系统写下的矩阵上。返回 true 表示已经改过 {@code float9}。
     *
     * <p>顺序要紧：{@code out = m ∘ offset}，即先按系统的缩放/平移，再叠加我们的偏移。
     */
    public boolean applyMatrix(long layerId, float[] float9, Matrix matrix) {
        if (!takeover || !offset.active() || layerId == 0) {
            return false;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        float sx = offset.scaleX();
        float sy = offset.scaleY();
        if (Math.abs(dx) < 0.01f && Math.abs(dy) < 0.01f
                && Math.abs(sx - 1f) < 1e-4f && Math.abs(sy - 1f) < 1e-4f) {
            return false;
        }
        if (float9 != null && float9.length >= 9) {
            float9[0] *= sx;
            float9[4] *= sy;
            float9[2] += dx;
            float9[5] += dy;
        }
        if (matrix != null) {
            matrix.postTranslate(dx, dy);
            matrix.postScale(sx, sy);
        }
        return true;
    }

    public float[] applyPosition(float x, float y) {
        if (!takeover || !offset.active()) {
            return null;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        if (Math.abs(dx) < 0.01f && Math.abs(dy) < 0.01f) {
            return null;
        }
        return new float[]{x + dx, y + dy};
    }

    public float applyAlpha(float a) {
        if (!takeover || !offset.active()) {
            return a;
        }
        float v = a * offset.alphaMul();
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ---------------------------------------------------------------- 松手

    /**
     * 手指抬起。挑出「正在动的那一个图层」，把它的速度记下来，等下一帧系统写下新曲线的第一个值
     * 再起跳。
     */
    public void onRelease(long now) {
        if (!takeover) {
            return;
        }
        Track hot = hottest(now);
        if (hot == null) {
            pending.valid = false;
            HLog.v("松手：没有正在动的图层，不介入");
            return;
        }
        double vx = hot.fitX.count() >= 4 ? hot.fitX.quadratic() : hot.fitX.linear();
        double vy = hot.fitY.count() >= 4 ? hot.fitY.quadratic() : hot.fitY.linear();
        double vs = hot.fitScale.count() >= 4 ? hot.fitScale.quadratic() : hot.fitScale.linear();
        pending.layerId = hot.id;
        pending.releaseNanos = now;
        pending.vPreX = vx;
        pending.vPreY = vy;
        pending.vPreScale = vs;
        pending.m0x = hot.x;
        pending.m0y = hot.y;
        pending.m0scale = hot.scale;
        pending.valid = Math.abs(vx) > 60 || Math.abs(vy) > 60 || Math.abs(vs) > 0.02;
        lastReleaseNanos = now;
        HLog.v(String.format("松手：layer=%d v=(%.0f, %.0f) px/s, vs=%.3f /s, m0=(%.1f, %.1f) s=%.3f",
                hot.id, vx, vy, vs, hot.x, hot.y, hot.scale));
    }

    /** 新曲线第一个值到了：算出它的初速度，确定 Δv，起跳。 */
    private void resolvePending(Track t, long now) {
        if (!pending.valid || t.id != pending.layerId) {
            return;
        }
        long dt = now - pending.releaseNanos;
        if (dt < 2_000_000L) {
            return; // 同一帧内的另一次写入，还看不出新曲线的斜率
        }
        if (dt > 120_000_000L) {
            pending.valid = false; // 太晚了，已经不是「新曲线」而是后续帧
            return;
        }
        double s = dt / 1e9;
        double vRomX = (t.x - pending.m0x) / s;
        double vRomY = (t.y - pending.m0y) / s;
        double vRomScale = (t.scale - pending.m0scale) / s;
        double dvx = pending.vPreX - vRomX;
        double dvy = pending.vPreY - vRomY;
        double dvs = pending.vPreScale - vRomScale;

        // 位移偏差本可以按 T95 准则由 Δv / 剩余距离 求出 response，但剩余距离要等系统
        // 自己走完才知道；这里用设置里那个较短的 response（默认 280 ms）。它是误差项，
        // 不该比主飞行还长，否则会和系统的曲线互相拉扯。
        float response = prefs != null ? prefs.extraResponse() : 0.28f;
        offset.tag("layer=" + t.id);
        offset.begin(now, dvx, dvy, dvs, dvs, 0.0, response);
        corrections++;
        pending.valid = false;
        HLog.v(String.format("起跳：Δv=(%.0f, %.0f) px/s, Δs=%.3f /s, response=%.0f ms",
                dvx, dvy, dvs, response * 1000));
    }

    /**
     * 挑「正在动的那一个图层」：最近 100 ms 内写入最多、并且确实在变形或位移的那个。
     * 不猜类名，只看写入行为。
     */
    private Track hottest(long now) {
        Track best = null;
        int bestWrites = 0;
        scratch.clear();
        for (Iterator<Map.Entry<Long, Track>> it = tracks.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Track> e = it.next();
            Track t = e.getValue();
            if (now - t.lastWriteNanos > 200_000_000L) {
                scratch.add(e.getKey()); // 一分钟没写过，回收
                continue;
            }
            boolean moving = Math.abs(t.scale - 1f) > 0.005f
                    || Math.abs(t.x) > 2f || Math.abs(t.y) > 2f;
            if (!moving) {
                continue;
            }
            if (t.recentWrites > bestWrites) {
                bestWrites = t.recentWrites;
                best = t;
            }
        }
        for (int i = 0; i < scratch.size(); i++) {
            tracks.remove(scratch.get(i));
        }
        return bestWrites >= 2 ? best : null;
    }

    /** 又按住了屏幕：系统重新接管，偏移快速让出。 */
    public void onTouchDown(long now) {
        pending.valid = false;
        if (offset.active()) {
            offset.foldAway(now);
        }
    }

    // ---------------------------------------------------------------- 每帧

    public void frame(long tauNanos) {
        if (offset.active()) {
            offset.evaluate(tauNanos);
            if (offset.isSettled() || offset.elapsedNanos() > 700_000_000L) {
                HLog.v("修正结束：" + offset.elapsedNanos() / 1_000_000L + " ms");
                offset.end();
            }
        }
        for (Iterator<Track> it = tracks.values().iterator(); it.hasNext(); ) {
            Track t = it.next();
            t.writesInFrame = 0;
        }
    }

    /** 诊断用的一行摘要。 */
    public String describe() {
        StringBuilder b = new StringBuilder();
        b.append("图层 ").append(tracks.size()).append(" 个，修正 ").append(corrections).append(" 次");
        if (offset.active()) {
            b.append("，偏移 dx=").append(String.format("%.1f", offset.dx()))
                    .append(" dy=").append(String.format("%.1f", offset.dy()))
                    .append(" s=").append(String.format("%.3f", offset.scaleX()))
                    .append(" (").append(offset.elapsedNanos() / 1_000_000L).append("ms)");
        }
        return b.toString();
    }
}
