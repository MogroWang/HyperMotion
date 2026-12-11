package io.github.mogrowang.hypermotion.rt;

import android.graphics.Matrix;

import io.github.mogrowang.hypermotion.core.MotionSpec;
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
 * {@code setAlpha} 是任何启动器都要经过的公共面（虽标 {@code @hide}），不必知道小米把过渡写在
 * 哪个类里。分工：
 *
 * <ul>
 *   <li><b>旁路</b>：只记录每个图层每帧写了什么，据此拟合出它在屏幕上的位置、缩放与速度。
 *   <li><b>加法偏移</b>（默认）：松手后把速度差做成衰减的误差项叠上去，位置与速度都连续。
 *   <li><b>接管</b>（可选）：打开应用时终点已知（全屏），直接用弹簧驱动矩阵。
 * </ul>
 *
 * <h3>两个时间基，别混</h3>
 * 速度拟合只用<b>真实时间</b>（{@link System#nanoTime()}）—— 它只关心差分。弹簧状态只用
 * <b>运动时钟 τ</b>（{@link MotionClock}）—— 它必须和其他通道同一刻求值。混用会让偏移的
 * 起跳时刻晚于求值时刻，弹簧被钳在 t=0，于是「明明在跑但画面上没有变化」。
 *
 * <h3>为什么改写要换副本</h3>
 * {@code setMatrix} 的 {@code Matrix} 与 {@code float[]} 往往是调用方复用的对象。就地改会污染
 * 它们，进而影响同一帧里别人的写入。所以这里一律产出新对象。
 */
public final class LayerWatch {

    /** 一段等待「新曲线第一个值」的延迟起跳。 */
    private static final class Pending {
        long layerId;
        long releaseReal;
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
        long lastWriteReal;
        int writesInFrame;
        int recentWrites;
        long recentWindowStart;
        long lastScaleUpReal;
        float prevScale = 1f;
        int upStreak;
        final VelocityFit fitX = new VelocityFit();
        final VelocityFit fitY = new VelocityFit();
        final VelocityFit fitScale = new VelocityFit();
        long prevReal;

        void sample(long real) {
            if (prevReal != 0 && real > prevReal) {
                fitX.add(real, x);
                fitY.add(real, y);
                fitScale.add(real, scale);
                fitX.trim(real);
                fitY.trim(real);
                fitScale.trim(real);
            }
            prevReal = real;
        }

        double vx() {
            return fitX.count() >= 4 ? fitX.quadratic() : fitX.linear();
        }

        double vy() {
            return fitY.count() >= 4 ? fitY.quadratic() : fitY.linear();
        }

        double vs() {
            return fitScale.count() >= 4 ? fitScale.quadratic() : fitScale.linear();
        }
    }

    /** setMatrix 的改写结果。 */
    public static final class Patch {
        public float[] float9;
        public Matrix matrix;
    }

    private static final Patch NO_PATCH = new Patch();

    private final Map<Long, Track> tracks = new HashMap<Long, Track>();
    private final List<Long> recycle = new ArrayList<Long>();
    private final Additive offset = new Additive();
    private final Takeover takeover = new Takeover();
    private final Pending pending = new Pending();
    private final Patch patch = new Patch();

    private Prefs prefs;
    private MotionSpec spec;
    private boolean additiveOn = true;
    private boolean takeoverOn;
    private long lastReleaseTau;
    private int corrections;
    private int takeovers;
    private int writes;
    private int geometryWrites;
    private long lastGeometryReal;
    private int releases;
    private int skips;
    private double lastDeltaV;

    public void setPrefs(Prefs p) {
        this.prefs = p;
    }

    public void setSpec(MotionSpec s) {
        this.spec = s;
    }

    public void setAdditive(boolean on) {
        this.additiveOn = on;
    }

    public void setTakeover(boolean on) {
        this.takeoverOn = on;
    }

    public Additive offset() {
        return offset;
    }

    public Takeover takeover() {
        return takeover;
    }

    public int corrections() {
        return corrections;
    }

    /** 观察到的图层写入次数（setMatrix / setPosition / setAlpha 合计）。 */
    public int writes() {
        return writes;
    }

    /** setGeometry 的写入次数。这条路径本版只观察、不接管，但它能解释「为什么没效果」。 */
    public int geometryWrites() {
        return geometryWrites;
    }

    /**
     * 观察 {@code Transaction.setGeometry}：有些过渡把位置/缩放写在源裁剪与目标帧上，
     * 而不是矩阵。这条路径本版不改写（矩阵的偏移量纲套不到目标帧上），但记下来，
     * 松手时如果只看到它，日志就能直接说清楚。
     */
    public void onGeometry(long id, android.graphics.Rect src, android.graphics.Rect dst,
                           long real) {
        geometryWrites++;
        lastGeometryReal = real;
        if (dst != null && src != null && src.width() > 0) {
            float scale = (float) dst.width() / src.width();
            HLog.v(String.format("setGeometry #%d scale=%.3f dst=(%d, %d, %d, %d)",
                    id, scale, dst.left, dst.top, dst.right, dst.bottom));
        }
    }

    public int releases() {
        return releases;
    }

    /** 松手时找不到目标图层的次数。这个数一直涨，说明过渡不在我们能看到的写入里。 */
    public int skips() {
        return skips;
    }

    /** 最近一次交接的速度差的绝对值（px/s）。 */
    public double lastDeltaV() {
        return lastDeltaV;
    }

    public int takeovers() {
        return takeovers;
    }

    // ---------------------------------------------------------------- 观测

    /** 读一个矩阵的 9 个分量。 */
    private static void values(Matrix m, float[] out) {
        if (m != null) {
            m.getValues(out);
        }
    }

    public void onMatrix(long id, Matrix matrix, float[] float9, long real, long tau) {
        writes++;
        Track t = track(id, real);
        float[] v = new float[9];
        if (float9 != null && float9.length >= 9) {
            System.arraycopy(float9, 0, v, 0, 9);
        } else {
            values(matrix, v);
        }
        t.prevScale = t.scale;
        t.scale = v[0];
        t.x = v[2];
        t.y = v[5];
        t.hasWrite = true;
        t.lastWriteReal = real;
        if (t.scale > t.prevScale + 0.002f) {
            t.lastScaleUpReal = real;
        }
        t.writesInFrame++;
        bumpRecent(t, real);
        t.sample(real);
        detectOpening(t, tau);
    }

    public void onPosition(long id, float x, float y, long real, long tau) {
        writes++;
        Track t = track(id, real);
        t.x = x;
        t.y = y;
        t.hasWrite = true;
        t.lastWriteReal = real;
        t.writesInFrame++;
        bumpRecent(t, real);
        t.sample(real);
    }

    public void onAlpha(long id, float a, long real) {
        writes++;
        Track t = track(id, real);
        t.alpha = a;
        t.hasWrite = true;
        t.lastWriteReal = real;
        t.writesInFrame++;
        bumpRecent(t, real);
    }

    private void bumpRecent(Track t, long real) {
        if (real - t.recentWindowStart > 100_000_000L) {
            t.recentWindowStart = real;
            t.recentWrites = 0;
        }
        t.recentWrites++;
    }

    private Track track(long id, long real) {
        Track t = tracks.get(id);
        if (t == null) {
            t = new Track();
            t.id = id;
            t.recentWindowStart = real;
            tracks.put(id, t);
            HLog.v("新图层 #" + id);
        }
        return t;
    }

    // ---------------------------------------------------------------- 改写

    /** 改写 setMatrix 的参数。返回 null 表示不动。 */
    public Patch patchMatrix(long id, Matrix matrix, float[] float9, long tau) {
        Track t = tracks.get(id);
        if (t == null) {
            return null;
        }
        // 接管优先：整段矩阵由我们给。
        if (takeover.isFor(id)) {
            takeover.evaluate(tau);
            float s = takeover.scaleValue();
            float x = takeover.txValue();
            float y = takeover.tyValue();
            if (float9 != null && float9.length >= 9) {
                float[] copy = float9.clone();
                copy[0] = s;
                copy[2] = x;
                copy[4] = s;
                copy[5] = y;
                patch.float9 = copy;
                patch.matrix = null;
                return patch;
            }
            float[] v = new float[9];
            values(matrix, v);
            v[0] = s;
            v[2] = x;
            v[4] = s;
            v[5] = y;
            Matrix m = new Matrix();
            m.setValues(v);
            patch.matrix = m;
            patch.float9 = null;
            return patch;
        }

        if (!additiveOn || !offset.active()) {
            return null;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        float sx = offset.scaleX();
        float sy = offset.scaleY();
        if (Math.abs(dx) < 0.02f && Math.abs(dy) < 0.02f
                && Math.abs(sx - 1f) < 1e-4f && Math.abs(sy - 1f) < 1e-4f) {
            return null;
        }
        if (float9 != null && float9.length >= 9) {
            float[] copy = float9.clone();
            copy[0] *= sx;
            copy[4] *= sy;
            copy[2] += dx;
            copy[5] += dy;
            patch.float9 = copy;
            patch.matrix = null;
            return patch;
        }
        float[] v = new float[9];
        values(matrix, v);
        v[0] *= sx;
        v[4] *= sy;
        v[2] += dx;
        v[5] += dy;
        Matrix m = new Matrix();
        m.setValues(v);
        patch.matrix = m;
        patch.float9 = null;
        return patch;
    }

    public float[] patchPosition(float x, float y) {
        if (takeover.active()) {
            return new float[]{takeover.txValue(), takeover.tyValue()};
        }
        if (!additiveOn || !offset.active()) {
            return null;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        if (Math.abs(dx) < 0.02f && Math.abs(dy) < 0.02f) {
            return null;
        }
        return new float[]{x + dx, y + dy};
    }

    public float patchAlpha(float a) {
        if (!additiveOn || !offset.active()) {
            return a;
        }
        float v = a * offset.alphaMul();
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ---------------------------------------------------------------- 松手

    /**
     * 手指抬起：挑出「正在动的那一个图层」，记下它的速度，等下一帧系统写下新曲线的第一个值
     * 再起跳。
     *
     * <p>v_后(0) 没法在松手那一瞬间观测到（那是下一帧才写出来的），所以延迟一帧：
     * 用差分求出新曲线的初速度，再算 Δv。误差因此只落在一帧上，而不是整段飞行。
     */
    public void onRelease(long real, long tau) {
        Track hot = hottest(real);
        lastReleaseTau = tau;
        releases++;
        if (hot == null) {
            skips++;
            pending.valid = false;
            if (real - lastGeometryReal < 80_000_000L) {
                HLog.w("松手：这段时间只有 setGeometry 写入 —— 过渡走的是目标帧那条路径，"
                        + "本版不接管它（矩阵偏移套不到目标帧上）");
            } else {
                HLog.v("松手：没有正在动的图层，不介入");
            }
            return;
        }
        double vx = hot.vx();
        double vy = hot.vy();
        double vs = hot.vs();
        pending.layerId = hot.id;
        pending.releaseReal = real;
        pending.vPreX = vx;
        pending.vPreY = vy;
        pending.vPreScale = vs;
        pending.m0x = hot.x;
        pending.m0y = hot.y;
        pending.m0scale = hot.scale;
        // 阈值别定太高：一个缓慢的上滑也可能只有 200 px/s，那同样需要交接。
        pending.valid = Math.abs(vx) > 40 || Math.abs(vy) > 40 || Math.abs(vs) > 0.01;
        HLog.v(String.format("松手 layer=%d：v=(%.0f, %.0f) px/s, vs=%.3f/s, m=(%.1f, %.1f) s=%.3f",
                hot.id, vx, vy, vs, hot.x, hot.y, hot.scale));

        // 接管：打开应用时缩放朝 1 变化、终点已知（全屏）。
        if (takeoverOn && vs > 0.02 && hot.scale < 0.995f) {
            takeover.begin(hot.id, hot.scale, hot.x, hot.y, vs, vx, vy, tau, spec);
            takeovers++;
            pending.valid = false;
        }
    }

    /**
     * 过渡检测：不靠「松手」，靠「这个图层正在朝 1 放大」。
     *
     * <p>为什么非要这样：最常见的交互是<b>点一下图标</b>开应用 —— 没有拖动、没有松手，
     * 打开动画由点击直接触发。只在 ACTION_UP 起跳的话，这一下模块什么都不会做，
     * 使用者看到的就是「开了没效果」。
     *
     * <p>判据要求连续两帧放大、最近写过至少三次、缩放还在 (0.03, 0.995) 之间、速度为正值。
     * 同时只允许一段接管，避免把别的缩放动画一并劫走。
     */
    private void detectOpening(Track t, long tau) {
        if (!takeoverOn || spec == null || takeover.active()) {
            return;
        }
        if (t.scale >= 0.995f || t.scale < 0.03f) {
            t.upStreak = 0;
            return;
        }
        if (t.scale > t.prevScale + 0.0008f) {
            t.upStreak++;
        } else {
            t.upStreak = 0;
            return;
        }
        if (t.upStreak < 2 || t.recentWrites < 3) {
            return;
        }
        // 只在「小窗长大」时接管。打开应用从图标尺寸（约 0.1）长到 1，起点必然偏小；
        // 对话框之类从 0.8 起步，不该被我们掰成全屏。
        if (t.scale > 0.75f) {
            return;
        }
        if (Math.abs(t.x) < 4f && Math.abs(t.y) < 4f) {
            return;
        }
        double vs = t.vs();
        if (vs <= 0.05) {
            return;
        }
        takeover.begin(t.id, t.scale, t.x, t.y, vs, t.vx(), t.vy(), tau, spec);
        takeovers++;
        t.upStreak = 0;
        HLog.i("检测到打开过渡，开始接管（点图标也会走到这里）");
    }

    /** 新曲线的第一个值到了：算出它的初速度，确定 Δv，起跳。 */
    public void resolvePending(long id, long real, long tau) {
        if (!pending.valid || id != pending.layerId || takeover.active()) {
            return;
        }
        Track t = tracks.get(id);
        if (t == null) {
            pending.valid = false;
            return;
        }
        long dt = real - pending.releaseReal;
        if (dt < 2_000_000L) {
            return; // 同一帧里的另一次写入，看不出新曲线的斜率
        }
        if (dt > 120_000_000L) {
            pending.valid = false;
            return;
        }
        // 新曲线的第一帧可能还写着原来的值（那一帧它还没起步）。这时候算出来的
        // v_后 是 0，Δv 就等于整个松手速度 —— 再叠上去会变成双倍速度。
        // 所以等它真的动了再算；等了超过两帧还没动，说明这段过渡根本没在我们管的
        // 图层上，放弃。
        double mdx = t.x - pending.m0x;
        double mdy = t.y - pending.m0y;
        double mds = t.scale - pending.m0scale;
        boolean moved = Math.abs(mdx) > 0.5 || Math.abs(mdy) > 0.5 || Math.abs(mds) > 0.001;
        if (!moved) {
            if (dt < 34_000_000L) {
                return;
            }
            pending.valid = false;
            HLog.v("松手后系统两帧内没动这个图层，不介入");
            return;
        }
        double s = dt / 1e9;
        double vRomX = (t.x - pending.m0x) / s;
        double vRomY = (t.y - pending.m0y) / s;
        double vRomScale = (t.scale - pending.m0scale) / s;
        double dvx = pending.vPreX - vRomX;
        double dvy = pending.vPreY - vRomY;
        double dvs = pending.vPreScale - vRomScale;
        pending.valid = false;

        lastDeltaV = Math.hypot(dvx, dvy);
        if (Math.abs(dvx) < 8 && Math.abs(dvy) < 8 && Math.abs(dvs) < 0.004) {
            HLog.v("Δv 可以忽略（系统的曲线本来就跟手），不介入");
            return;
        }
        float response = prefs != null ? prefs.extraResponse() : 0.28f;
        offset.tag("layer=" + id);
        offset.begin(tau, dvx, dvy, dvs, dvs, 0.0, response);
        corrections++;
        HLog.v(String.format("起跳 Δv=(%.0f, %.0f) px/s, Δs=%.3f/s, response=%.0f ms",
                dvx, dvy, dvs, response * 1000));
    }

    /**
     * 「正在动的那一个图层」：最近 100 ms 内写入最多、并且确实在变形或位移的那个。
     * 不猜类名，只看写入行为。
     */
    private Track hottest(long real) {
        Track best = null;
        int bestWrites = 0;
        recycle.clear();
        for (Iterator<Map.Entry<Long, Track>> it = tracks.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Track> e = it.next();
            Track t = e.getValue();
            if (real - t.lastWriteReal > 400_000_000L) {
                recycle.add(e.getKey());
                continue;
            }
            // 只有「刚刚写过」的才算：之前的 bug 是这个字段从没被赋值，
            // 于是所有图层都被判为过期，松手时永远找不到目标。
            if (real - t.lastWriteReal > 60_000_000L) {
                continue;
            }
            boolean moving = Math.abs(t.scale - 1f) > 0.004f
                    || Math.abs(t.x) > 2f || Math.abs(t.y) > 2f;
            if (!moving) {
                continue;
            }
            if (t.recentWrites > bestWrites) {
                bestWrites = t.recentWrites;
                best = t;
            }
        }
        for (int i = 0; i < recycle.size(); i++) {
            tracks.remove(recycle.get(i));
        }
        return bestWrites >= 2 ? best : null;
    }

    /** 又按住屏幕：系统重新接管，偏移快速让出，接管立刻结束。 */
    public void onTouchDown(long tau) {
        pending.valid = false;
        if (takeover.active()) {
            takeover.end("用户重新按住");
        }
        if (offset.active()) {
            offset.foldAway(tau);
        }
    }

    // ---------------------------------------------------------------- 每帧

    public void frame(long tau, long real) {
        if (takeover.active()) {
            takeover.evaluate(tau);
            Track t = tracks.get(takeover.layerId());
            if (t == null || real - t.lastWriteReal > 100_000_000L) {
                // 这段过渡已经不写了（结束或被别人接手）：放手，别继续压在别人的帧上。
                takeover.end("图层不再写入");
            } else if (takeover.settled()) {
                takeover.end("到位");
            }
        }
        if (offset.active()) {
            offset.evaluate(tau);
            if (offset.isSettled() || offset.elapsedNanos() > 700_000_000L) {
                HLog.v("修正结束 " + offset.elapsedNanos() / 1_000_000L + " ms");
                offset.end();
            }
        }
        for (Track t : tracks.values()) {
            t.writesInFrame = 0;
        }
    }

    /** 诊断用的一行摘要。 */
    public String describe() {
        StringBuilder b = new StringBuilder();
        b.append("写入 ").append(writes)
                .append("（其中 setGeometry ").append(geometryWrites).append("）")
                .append("｜松手 ").append(releases)
                .append("（无目标 ").append(skips).append("）")
                .append("｜修正 ").append(corrections)
                .append("｜接管 ").append(takeovers)
                .append("｜Δv ").append(String.format("%.0f", lastDeltaV)).append(" px/s")
                .append("｜图层 ").append(tracks.size());
        if (offset.active()) {
            b.append("｜偏移 dx=").append(String.format("%.1f", offset.dx()))
                    .append(" dy=").append(String.format("%.1f", offset.dy()))
                    .append(" s=").append(String.format("%.3f", offset.scaleX()))
                    .append("（").append(offset.elapsedNanos() / 1_000_000L).append(" ms）");
        }
        if (takeover.active()) {
            b.append("｜接管中 s=").append(String.format("%.3f", takeover.scaleValue()))
                    .append("（").append(takeover.elapsedMs()).append(" ms）");
        }
        return b.toString();
    }
}
