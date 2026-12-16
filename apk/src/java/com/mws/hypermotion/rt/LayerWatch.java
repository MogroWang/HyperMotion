package com.mws.hypermotion.rt;

import android.graphics.Matrix;
import android.view.SurfaceControl;

import com.mws.hypermotion.core.LayerPick;
import com.mws.hypermotion.core.MotionSpec;
import com.mws.hypermotion.core.ShapeCurve;
import com.mws.hypermotion.core.TakeoverPolicy;
import com.mws.hypermotion.core.VelocityFit;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 观察并改写 {@code SurfaceControl.Transaction} 对图层的写入。
 *
 * <p>这是整个模块里唯一真正「跨 ROM」的一层：{@code setMatrix} / {@code setPosition} /
 * {@code setAlpha} 是任何启动器、窗口管理器都要经过的公共面（虽标 {@code @hide}），不必知道小米把
 * 过渡写在哪个类里。分工：
 *
 * <ul>
 *   <li><b>旁路</b>：只记录每个图层每帧写了什么，据此拟合出它在屏幕上的位置、缩放与速度。
 *   <li><b>加法偏移</b>（默认）：松手后把速度差做成衰减的误差项叠上去，位置与速度都连续。
 *   <li><b>接管</b>（可选）：打开应用时终点已知（全屏），直接用弹簧驱动矩阵，并把变形写进同一个事务。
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
 *
 * <h3>改写只作用于目标图层</h3>
 * 1.3.0 之前偏移不看图层号，同一帧里所有写事务的图层都被叠上同一个偏移 —— 真正的窗口只占其中
 * 一层，其余的（桌面自己的图层、壁纸、通知）被一起推走。现在偏移与接管都记着图层号，
 * {@link Additive#isFor} / {@link Takeover#isFor} 不匹配就原样放行。
 */
public final class LayerWatch {

    /** 图层表上限：system_server 里图层生灭不断，给表一个硬上限，防止被异常场景撑大。 */
    private static final int MAX_TRACKS = 128;
    /**
     * 父子层表上限。旧版到 256 个父层就把整张表清空 —— 真机上动画 leash 每帧生灭，清一次就把
     * 「Task → ActivityRecord → 窗口面」这些早就建立的静态层级边一起丢了，之后从 leash 往下
     * BFS 永远走不到窗口面（实测：动 2308 次里 2144 次「无目标」）。改成按插入顺序淘汰最旧
     * 的父层，容量给足，不会整表失忆。
     */
    private static final int MAX_SHAPE_PARENTS = 1024;
    private static final int MAX_SHAPE_EDGES = 4096;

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
        /** 这次交接走裁剪通道（速度取裁剪边缘，而不是矩阵 x/y）。 */
        boolean useCrop;
        float m0CropL;
        float m0CropT;
        boolean useRight, useBottom;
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
        /** 最近一次写入带着的 SurfaceControl，用于拿图层名调试（不持有强引用之外的东西）。 */
        SurfaceControl sc;
        /** 跨线程读（写入在 Binder 线程、回收在帧线程）：不加 volatile 会把活着的图层当成死的。 */
        volatile long lastWriteReal;
        int writesInFrame;
        int recentWrites;
        long recentWindowStart;
        long lastScaleUpReal;
        float prevScale = 1f;
        int upStreak;
        /** 裁剪几何：这条通道上的过渡只写 setCrop（桌面关闭动画常见）。 */
        boolean hasCrop;
        float cropWidth0 = -1f;
        float cropTop0 = -1f;
        /** 历史最大裁剪宽高：用于在 viewport 尺寸不对/为 0 时按相对收缩估进度。 */
        float maxCropW;
        float maxCropH;
        float cropL;
        float cropT;
        float cropR;
        float cropB;
        final VelocityFit fitCropL = new VelocityFit();
        final VelocityFit fitCropT = new VelocityFit();
        final VelocityFit fitCropR = new VelocityFit();
        final VelocityFit fitCropB = new VelocityFit();
        final VelocityFit fitX = new VelocityFit();
        final VelocityFit fitY = new VelocityFit();
        final VelocityFit fitScale = new VelocityFit();
        long prevReal;
        /** 变形覆盖层：这个图层当前是否被写过 setStretchEffect（要负责清掉）。 */
        boolean shapeOn;
        boolean opening;
        /** 上一次算出的收进进度，用来从「变小」判断这是打开过渡（不是松手）。 */
        float lastShapeP;
        /** 打开过渡的变形窗口截止时刻（真实纳秒）。 */
        long openingUntilReal;
        /** 任意方向几何在变的过渡窗口截止时刻：不依赖触摸/方向，兜底打开与关闭。 */
        long motionUntilReal;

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

        double cropLv() {
            return fitCropL.count() >= 4 ? fitCropL.quadratic() : fitCropL.linear();
        }

        double cropTv() {
            return fitCropT.count() >= 4 ? fitCropT.quadratic() : fitCropT.linear();
        }

        double cropRv() {
            return fitCropR.count() >= 4 ? fitCropR.quadratic() : fitCropR.linear();
        }

        double cropBv() {
            return fitCropB.count() >= 4 ? fitCropB.quadratic() : fitCropB.linear();
        }

        /** 裁剪通道的 x 速度：左/右边缘里动得更快的那条（对称扩张时取归一化方向）。 */
        double cropVx() {
            double l = cropLv();
            double r = cropRv();
            return Math.abs(l) >= Math.abs(r) ? l : r;
        }

        /** 裁剪通道的 y 速度：上/下边缘里动得更快的那条。 */
        double cropVy() {
            double t = cropTv();
            double b = cropBv();
            return Math.abs(t) >= Math.abs(b) ? t : b;
        }

        double cropSpeed() {
            return Math.hypot(cropVx(), cropVy());
        }

        boolean useCropChannel() {
            return LayerPick.useCrop(hasCrop, Math.hypot(vx(), vy()), cropSpeed());
        }
    }

    /** setMatrix 的改写结果。 */
    public static final class Patch {
        public Matrix matrix;
    }

    /** 一次写入的目标：哪个图层、哪个 SurfaceControl、哪个事务。每次拦截独立，不能跨 Binder 线程共享。 */
    public static final class Target {
        public long id;
        public SurfaceControl sc;
        public SurfaceControl.Transaction tx;

        public void set(long id, SurfaceControl sc, Object txObject) {
            this.id = id;
            this.sc = sc;
            this.tx = txObject instanceof SurfaceControl.Transaction
                    ? (SurfaceControl.Transaction) txObject : null;
        }
    }

    /**
     * 图层表。<b>必须并发安全</b>：写入点在 Binder 线程上跑（system_server 里每条事务一个线程），
     * 帧推进又可能在另一条线程上，普通 HashMap 在两者之间遍历就会抛
     * ConcurrentModificationException —— 真机日志里正是它：帧处理异常一次，整帧的观察、回收、
     * 计数全被跳过，表现就是「重启作用域后上滑没效果」。
     */
    private final Map<Long, Track> tracks = new ConcurrentHashMap<Long, Track>();
    private final Additive offset = new Additive();
    private final Takeover takeover = new Takeover();
    private final Pending pending = new Pending();
    private Prefs prefs;
    private MotionSpec spec;
    private boolean cropOffset;
    private boolean additiveOn = true;
    private boolean takeoverOn;
    private boolean genieOn;
    /** 只有 system_server 里的写入才是窗口过渡的几何（桌面进程只写自己的内容层）。 */
    private boolean shapeProcess;
    private boolean gestureCandidate;
    private boolean gestureDown;
    private float touchStartY;
    private float touchVy;
    private long lastReleaseReal;
    private final ShapeCurve.Shape shapeScratch = new ShapeCurve.Shape();
    private int shapeClears;
    private int shapeCalls;
    private int shapeTxNull;
    private int shapeNoTrack;
    private int shapeOff;
    private int shapeInRange;
    private int shapeActive;
    private int shapeFail;
    private float shapeMaxP;
    private long shapeMaxId;
    private float shapeMaxScale;
    private float shapeMaxCropW;
    private float shapeMaxCropH;
    private boolean shapeMaxHasCrop;
    private float shapeMinRel = 2f;
    private int cropNulls;
    private int cropEmpty;
    private int cropPositive;
    private float cropPosMinW = Float.MAX_VALUE;
    private float cropPosMaxW;
    private float cropPosMinH = Float.MAX_VALUE;
    private float cropPosMaxH;
    private float shapeScaleMin = Float.MAX_VALUE;
    private float shapeScaleMax = -Float.MAX_VALUE;
    private float shapeAlphaMin = Float.MAX_VALUE;
    private float shapeAlphaMax = -Float.MAX_VALUE;
    private long shapeMinId;
    private float shapeMinCropW;
    private float shapeMinCropH;
    private float shapeMinMaxW;
    private float shapeMinMaxH;
    private float shapeMinScale = 1f;
    private float shapeGlobalCropW;
    private float shapeGlobalCropH;
    private boolean shapeWarned;
    /** reparent 建立的父子关系：动画 leash（容器，无 buffer）→ 被挂进去的窗口/子层。 */
    private final Map<Long, List<SurfaceControl>> shapeChildren =
            new ConcurrentHashMap<Long, List<SurfaceControl>>();
    private final Map<Long, Long> shapeParentOf = new ConcurrentHashMap<Long, Long>();
    /** 父层插入顺序（淘汰用）：见 {@link #MAX_SHAPE_PARENTS}。 */
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> shapeParentOrder =
            new java.util.concurrent.ConcurrentLinkedQueue<Long>();
    private int shapeChildWrites;
    private int shapeNoTarget;
    /** 诊断去重：见过的无目标根层（按去掉动态地址的前缀）。 */
    private final java.util.HashSet<String> shapeSeenRoots = new java.util.HashSet<String>();
    private String shapeNoTargetName = "";
    private String shapeLastWroteName = "";
    private float viewportW;
    private float viewportH;
    private float cornerPx;
    private long lastReleaseTau;
    private int corrections;
    private int takeovers;
    private int genieWrites;
    private int writes;
    private int geometryWrites;
    private int matrixWrites;
    private int positionWrites;
    private int scaleWrites;
    private int alphaWrites;
    /** 最近一次任意写入的时刻，与「突发」检测：手指松开后系统曲线接手，写入会短暂停顿。 */
    private long lastAnyWriteReal;
    private int burstWrites;
    private boolean burstClosed;
    private int cropWrites;
    private int inferred;
    private long lastGeometryReal;
    private int releases;
    private long lastNoTargetLog;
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
        if (!on && takeover.active()) {
            takeover.end("接管已关闭");
        }
        this.takeoverOn = on;
    }

    /** 变形只在打过补丁的合成器上写；没打补丁时写进去只会被当成过滚动拉伸。 */
    public void setGenie(boolean on) {
        this.genieOn = on;
    }

    /** 形状覆盖层只在窗口管理器所在的 system_server 进程里驱动（那里写窗口的裁剪/矩阵）。 */
    public void setShapeProcess(boolean on) {
        this.shapeProcess = on;
    }

    /** 图层视口尺寸（打开动画的终点是全屏，所以取显示尺寸）与圆角上限。 */
    public void setViewport(float w, float h, float cornerPx) {
        this.viewportW = w;
        this.viewportH = h;
        this.cornerPx = cornerPx;
    }

    public Additive offset() {
        return offset;
    }

    public Takeover takeover() {
        return takeover;
    }

    /** 还有活儿在跑（帧驱动靠它决定要不要继续）。 */
    public boolean busy() {
        return takeover.active() || offset.active() || pending.valid;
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
     * 观察 {@code Transaction.setCrop}：有些过渡用裁剪把窗口「擦」出来。同样只观察 ——
     * 裁剪是图层坐标里的绝对矩形，矩阵的偏移量纲套不上去。它出现在诊断里，是为了在
     * 「写入 0」时能说清楚「过渡走的是裁剪那条路径」。
     */
    public void onCrop(long id, android.graphics.Rect crop, long real) {
        cropWrites++;
        lastGeometryReal = real;
        noteWrite(real);
        if (crop == null) {
            cropNulls++;
            Track prev = tracks.get(id);
            if (prev != null) {
                prev.hasCrop = false;
                prev.cropL = prev.cropT = prev.cropR = prev.cropB = 0;
                prev.fitCropL.reset(); prev.fitCropT.reset();
                prev.fitCropR.reset(); prev.fitCropB.reset();
                prev.lastWriteReal = real;
            }
            return;
        }
        int cw0 = crop.right - crop.left;
        int ch0 = crop.bottom - crop.top;
        if (cw0 <= 0 || ch0 <= 0) {
            cropEmpty++;
        } else {
            cropPositive++;
            if (cw0 < cropPosMinW) cropPosMinW = cw0;
            if (cw0 > cropPosMaxW) cropPosMaxW = cw0;
            if (ch0 < cropPosMinH) cropPosMinH = ch0;
            if (ch0 > cropPosMaxH) cropPosMaxH = ch0;
        }
        // 裁剪也要进 track：HyperOS 的窗口过渡大量走 setCrop，而这条通道上的图层
        // 从来没有 setPosition / setMatrix 写入 —— 不跟踪它，hottest() 永远找不到目标，
        // 表现就是「写入几千次、松手 0、接管 0、画面不动」。
        Track t = track(id, real);
        t.hasCrop = true;
        t.cropL = crop.left;
        t.cropT = crop.top;
        t.cropR = crop.right;
        t.cropB = crop.bottom;
        if (t.cropWidth0 < 0) {
            t.cropWidth0 = crop.width();
            t.cropTop0 = crop.top;
        }
        int cropW = crop.right - crop.left;
        int cropH = crop.bottom - crop.top;
        if (cropW > t.maxCropW) {
            t.maxCropW = cropW;
        }
        if (cropH > t.maxCropH) {
            t.maxCropH = cropH;
        }
        t.lastWriteReal = real;
        t.writesInFrame++;
        bumpRecent(t, real);
        t.sample(real);
        t.fitCropL.add(real, t.cropL);
        t.fitCropT.add(real, t.cropT);
        t.fitCropR.add(real, t.cropR);
        t.fitCropB.add(real, t.cropB);
        t.fitCropL.trim(real);
        t.fitCropT.trim(real);
        t.fitCropR.trim(real);
        t.fitCropB.trim(real);
        if (cropWrites <= 3) {
            HLog.i(String.format("setCrop #%d (%d, %d, %d, %d)",
                    id, crop.left, crop.top, crop.right, crop.bottom));
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** 记一次任意写入（用于「突发」检测）。 */
    private void noteWrite(long real) {
        lastAnyWriteReal = real;
        burstWrites++;
    }

    /**
     * 推断松手：写入突然停住就是系统曲线接手的那一刻。
     *
     * <p>为什么需要它：手机上「上滑回桌面」的窗口写入在 <b>system_server</b>，而手指抬起
     * 在桌面的触摸 hook 里 —— 两个进程各有各的静态状态，松手信号永远到不了写入这边。
     * 旧版因此一直「松手 0、接管 0」，一处偏移都没起跳过。
     *
     * <p>判据很朴素：连续 ≥6 次写入之后停顿 ≥80 ms。此时用裁剪左/上边缘的拟合速度起跳，
     * 让窗口在系统曲线之上多走一小段再衰减 —— 与文章里 additive 的语义一致，只是取速度
     * 的通道从矩阵换成了裁剪。
     */
    private void inferRelease(long real, long tau) {
        if (!additiveOn || takeover.active() || pending.valid || offset.active()) return;
        Track best = null;
        double bestSpeed = 0;
        for (Track t : tracks.values()) {
            if (!t.hasCrop || real - t.lastWriteReal > 200_000_000L || isChromeLayer(Sf.layerName(t.sc))) {
                continue;
            }
            double speed = t.cropSpeed();
            if (speed > bestSpeed) {
                bestSpeed = speed;
                best = t;
            }
        }
        if (best == null || bestSpeed < 60) {
            return;
        }
        double vl = best.cropVx();
        double vt = best.cropVy();
        float gain = prefs != null ? prefs.velocityGain() : 1f;
        float response = spec != null ? (float) spec.positionResponse : 0.42f;
        // 裁剪边缘的拟合偶尔会给出离谱的斜率（一帧里跳一大段）：限幅，否则偏移会把人吓一跳。
        double cap = 2_500;
        double vx = clamp(vl * gain, -cap, cap);
        double vy = clamp(vt * gain, -cap, cap);
        cropOffset = true;
        offset.begin(tau, best.id, vx, vy, 0, 0, 0, response);
        offset.tag("crop");
        inferred++;
        corrections++;
        HLog.i(String.format("推断松手（写入停顿）：layer=%d crop 边缘 v=(%.0f, %.0f) px/s",
                best.id, vl, vt));
    }

    public int cropWrites() {
        return cropWrites;
    }

    public int genieWrites() {
        return genieWrites;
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
        if (dst != null && src != null && !src.isEmpty() && !dst.isEmpty()) {
            noteWrite(real);
            Track t = track(id, real);
            t.prevScale = t.scale;
            t.scale = (float) dst.width() / src.width();
            t.x = dst.left - src.left * t.scale;
            t.y = dst.top - src.top * t.scale;
            t.hasCrop = true;
            t.cropL = src.left; t.cropR = src.right;
            t.cropT = src.top; t.cropB = src.bottom;
            t.maxCropW = Math.max(t.maxCropW, src.width());
            t.maxCropH = Math.max(t.maxCropH, src.height());
            t.lastWriteReal = real;
            t.hasWrite = true;
            bumpRecent(t, real);
            t.sample(real);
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

    public void onMatrix(long id, Matrix matrix, float[] float9, long real, long tau) {
        writes++;
        matrixWrites++;
        noteWrite(real);
        Track t = track(id, real);
        // setMatrix(sc, Matrix, float[]) writes into the array, never reads it.
        float[] values = new float[9];
        matrix.getValues(values);
        float sx = values[0], px = values[2], py = values[5];
        t.prevScale = t.scale;
        t.scale = sx;
        t.x = px;
        t.y = py;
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
        positionWrites++;
        noteWrite(real);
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
        alphaWrites++;
        noteWrite(real);
        Track t = track(id, real);
        t.alpha = a;
        t.hasWrite = true;
        t.lastWriteReal = real;
        // 透明度不改几何，不计入「热度」（recentWrites）：否则别的模块/自定义视图对透明度的
        // 频繁写入会把一个静止图层推成松手时的 hot layer，把偏移施加到错误的图层上。
        t.writesInFrame++;
    }

    /**
     * 观察 4 个 float 的 {@code setMatrix(sc, dsdx, dtdx, dtdy, dsdy)}。
     *
     * <p>这个重载里没有平移 —— AOSP 的三参版本就是把它和 {@code setPosition} 配对用的
     * （参数顺序是 MSCALE_X、MSKEW_Y、MSKEW_X、MSCALE_Y）。所以这里只更新缩放，
     * 位置沿用上一次的观测，等同一次调用里的 {@code setPosition} 把它补上。
     *
     * <p>1.3.0 之前这个重载没挂：固件直接调它时，模块一次写入都看不到。
     */
    public void onMatrix4(long id, float dsdx, float dtdx, float dtdy, float dsdy,
                          long real, long tau) {
        matrixWrites++;
        observeScale(id, dsdx, real, tau);
    }

    private void observeScale(long id, float dsdx, long real, long tau) {
        writes++;
        noteWrite(real);
        Track t = track(id, real);
        t.prevScale = t.scale;
        t.scale = dsdx;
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

    /** 观察 {@code setScale(sc, sx, sy)}（API 33 起的公开方法，同样会改几何）。 */
    public void onScale(long id, float sx, float sy, long real, long tau) {
        scaleWrites++;
        observeScale(id, sx, real, tau);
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
            if (tracks.size() >= MAX_TRACKS) {
                // 淘汰最久没写过的那条。并发容器上遍历是安全的；淘汰错了最多丢一条陈旧记录。
                long oldestId = 0L;
                long oldestWrite = Long.MAX_VALUE;
                for (Map.Entry<Long, Track> e : tracks.entrySet()) {
                    long w = e.getValue().lastWriteReal;
                    if (w < oldestWrite) {
                        oldestWrite = w;
                        oldestId = e.getKey();
                    }
                }
                if (oldestId != 0L) {
                    tracks.remove(oldestId);
                }
            }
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
    public Patch patchMatrix(Target target, Matrix matrix, float[] float9, long tau) {
        long id = target.id;
        boolean own = takeover.isFor(id);
        if (!own && (!additiveOn || cropOffset || !offset.isFor(id))) return null;
        float[] v = new float[9];
        matrix.getValues(v);
        if (own) {
            takeover.evaluate(tau);
            v[0] = v[4] = takeover.scaleValue();
            v[2] = takeover.txValue();
            v[5] = takeover.tyValue();
        } else {
            v[0] *= offset.scaleX(); v[4] *= offset.scaleY();
            v[2] += offset.dx(); v[5] += offset.dy();
        }
        Patch patch = new Patch();
        patch.matrix = new Matrix();
        patch.matrix.setValues(v);
        return patch;
    }

    public float[] patchPosition(Target target, float x, float y) {
        long id = target.id;
        if (takeover.isFor(id)) {
            return new float[]{takeover.txValue(), takeover.tyValue()};
        }
        if (!additiveOn || cropOffset || !offset.isFor(id)) {
            return null;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        if (Math.abs(dx) < 0.02f && Math.abs(dy) < 0.02f) {
            return null;
        }
        return new float[]{x + dx, y + dy};
    }

    public float patchAlpha(Target target, float a) {
        long id = target.id;
        if (!additiveOn || cropOffset || !offset.isFor(id)) {
            return a;
        }
        float v = a * offset.alphaMul();
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /**
     * 改写 4 个 float 的 {@code setMatrix}。返回 null 表示不动。
     *
     * <p>平移不在这个重载里：接管时位置由同一次调用里的 {@code setPosition} 改写
     * （{@link #patchPosition} 给的是绝对值），偏移时同理 —— 所以这里只动缩放。
     */
    public float[] patchMatrix4(Target target, float dsdx, float dtdx, float dtdy, float dsdy,
                                long tau) {
        long id = target.id;
        if (tracks.get(id) == null) {
            return null;
        }
        if (takeover.isFor(id)) {
            takeover.evaluate(tau);
            float s = takeover.scaleValue();
            return new float[]{s, 0f, 0f, s};
        }
        if (!additiveOn || cropOffset || !offset.isFor(id)) {
            return null;
        }
        float sx = offset.scaleX();
        float sy = offset.scaleY();
        if (Math.abs(sx - 1f) < 1e-4f && Math.abs(sy - 1f) < 1e-4f) {
            return null;
        }
        return new float[]{dsdx * sx, dtdx, dtdy, dsdy * sy};
    }

    /**
     * 改写 {@code setCrop}：裁剪矩形平移我们的偏移。
     *
     * <p>为什么这条也能平移：裁剪是「图层里哪一块可见」，把它整体平移，看见的内容就跟着平移 ——
     * 对一条只写裁剪的过渡来说，这是唯一能施加偏移的通道。偏移是逐渐衰减的误差项，不是新的终点，
     * 所以不会把画面永久挪走。
     *
     * @return 平移后的裁剪，null 表示不改写
     */
    public android.graphics.Rect patchCrop(Target target, android.graphics.Rect crop) {
        if (crop == null) {
            return null;
        }
        long id = target.id;
        if (!additiveOn || !cropOffset || !offset.isFor(id)) {
            return null;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        if (Math.abs(dx) < 0.5f && Math.abs(dy) < 0.5f) {
            return null;
        }
        android.graphics.Rect r = new android.graphics.Rect(crop);
        r.offset(Math.round(dx), Math.round(dy));
        return r;
    }

    /**
     * 改写 {@code setGeometry(sc, src, dst, orientation)} 的目标帧。
     *
     * <p>目标帧是父坐标里的矩形，量纲与位置一致，所以加法偏移可以直接落在它上面 ——
     * 这条路径以前只观察，等于「看得到、不接管」。HyperOS 的部分窗口过渡正是走它，
     * 表现就是「上滑/打开都没效果，但日志里 geom 在涨」。源裁剪不能动：那是图层自己的坐标系。
     *
     * @return 偏移后的新矩形，null 表示不改写
     */
    public android.graphics.Rect patchGeometry(Target target, android.graphics.Rect dst) {
        if (dst == null) {
            return null;
        }
        long id = target.id;
        if (!additiveOn || cropOffset || !offset.isFor(id)) {
            return null;
        }
        float dx = offset.dx();
        float dy = offset.dy();
        if (Math.abs(dx) < 0.5f && Math.abs(dy) < 0.5f) {
            return null;
        }
        android.graphics.Rect r = new android.graphics.Rect(dst);
        r.offset(Math.round(dx), Math.round(dy));
        corrections++;
        return r;
    }

    /** 改写 {@code setScale}。返回 null 表示不动。 */
    public float[] patchScale(Target target, float sx, float sy, long tau) {
        long id = target.id;
        if (tracks.get(id) == null) {
            return null;
        }
        if (takeover.isFor(id)) {
            takeover.evaluate(tau);
            float s = takeover.scaleValue();
            return new float[]{s, s};
        }
        if (!additiveOn || cropOffset || !offset.isFor(id)) {
            return null;
        }
        float ox = offset.scaleX();
        float oy = offset.scaleY();
        if (Math.abs(ox - 1f) < 1e-4f && Math.abs(oy - 1f) < 1e-4f) {
            return null;
        }
        return new float[]{sx * ox, sy * oy};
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
        if (gestureDown) {
            lastReleaseReal = real;
        }
        gestureDown = false;
        gestureCandidate = false;
        releases++;
        if (hot == null) {
            skips++;
            pending.valid = false;
            // 这一行必须是 INFO：诊断页靠日志回答「松手时到底有没有目标」。以前它在 verbose
            // 里，默认关着，于是页面永远显示「松手 0 · 还没见到接管」—— 看起来像模块没动，
            // 实际上只是没打日志。system_server 的触摸观察看到的是全屏所有触摸，普通点击也会
            // 走到这里，所以最多每秒打一行（计数照常累加）。
            String line = "松手：没有正在动的图层｜写入 " + writes
                    + "（geom " + geometryWrites + " / crop " + cropWrites + "）"
                    + (real - lastGeometryReal < 80_000_000L ? "｜这段时间只有 setGeometry 写入" : "");
            if (real - lastNoTargetLog > 1_000_000_000L) {
                lastNoTargetLog = real;
                HLog.i(line);
            } else {
                HLog.v(line);
            }
            return;
        }
        double xyVx = hot.vx();
        double xyVy = hot.vy();
        double vs = hot.vs();
        // 只写裁剪的图层矩阵 x/y 基本不动，速度必须从裁剪边缘取；
        // 否则这里读出来是 (0,0)，Δv≈0，偏移再起跳也看不见。
        boolean useCrop = hot.useCropChannel();
        double vx = useCrop ? hot.cropVx() : xyVx;
        double vy = useCrop ? hot.cropVy() : xyVy;
        pending.layerId = hot.id;
        pending.releaseReal = real;
        pending.vPreX = vx;
        pending.vPreY = vy;
        pending.vPreScale = vs;
        pending.m0x = hot.x;
        pending.m0y = hot.y;
        pending.m0scale = hot.scale;
        pending.useCrop = useCrop;
        pending.useRight = Math.abs(hot.cropRv()) > Math.abs(hot.cropLv());
        pending.useBottom = Math.abs(hot.cropBv()) > Math.abs(hot.cropTv());
        pending.m0CropL = pending.useRight ? hot.cropR : hot.cropL;
        pending.m0CropT = pending.useBottom ? hot.cropB : hot.cropT;
        // 阈值别定太高：一个缓慢的上滑也可能只有 200 px/s，那同样需要交接。
        pending.valid = Math.abs(vx) > 40 || Math.abs(vy) > 40 || Math.abs(vs) > 0.01;
        HLog.i(String.format("松手 layer=%d[%s] v=(%.0f, %.0f) px/s vs=%.3f/s s=%.3f a=%.2f 通道=%s 接管=%s",
                hot.id, Sf.layerName(hot.sc), vx, vy, vs, hot.scale, hot.alpha,
                useCrop ? "crop" : "matrix",
                pending.valid ? "等下一帧" : "速度太小，不介入"));

        // 接管走矩阵通道：打开应用时缩放朝 1 变化、终点已知（全屏）。裁剪小于视口的不接管。
        if (takeoverOn && vs > 0.02 && hot.scale < 0.995f && cropAllowsTakeover(hot)) {
            beginTakeover(hot.id, hot.scale, hot.x, hot.y, vs, xyVx, xyVy, tau);
            pending.valid = false;
        }
    }

    private void beginTakeover(long id, float s, float x, float y, double vs, double vx, double vy,
                               long tau) {
        Track candidate = tracks.get(id);
        if (spec == null || candidate == null || isChromeLayer(Sf.layerName(candidate.sc))) return;
        float gain = prefs != null ? prefs.velocityGain() : 1f;
        float speed = prefs != null ? prefs.speed() : 1f;
        takeover.begin(id, s, x, y, vs * gain, vx * gain, vy * gain, tau, spec,
                genieOn, viewportW, viewportH, cornerPx, speed);
        takeovers++;
        HLog.i(String.format("接管起跳 layer=%d s=%.3f vs=%.3f/s（gain %.2f）", id, s, vs, gain));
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
        if (!cropAllowsTakeover(t)) {
            // 有裁剪写入、但裁剪明显小于视口：端点只可能是小窗/分屏/PiP，不接管。
            // 加一点日志（verbose）方便排查「为什么这次没接管」。
            HLog.v(String.format("跳过接管：裁剪 %.0fx%.0f 小于视口 %.0fx%.0f（可能是小窗/分屏）",
                    t.cropR - t.cropL, t.cropB - t.cropT, viewportW, viewportH));
            t.upStreak = 0;
            return;
        }
        beginTakeover(t.id, t.scale, t.x, t.y, vs, t.vx(), t.vy(), tau);
        t.upStreak = 0;
        HLog.i("检测到打开过渡，开始接管（点图标也会走到这里）");
    }

    /** 带裁剪通道的图层：裁剪覆盖视口的大部才允许接管（规则在 core/TakeoverPolicy）。 */
    private boolean cropAllowsTakeover(Track t) {
        return TakeoverPolicy.cropAllowsTakeover(t.hasCrop,
                t.cropR - t.cropL, t.cropB - t.cropT, viewportW, viewportH);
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
        double s = dt / 1e9;
        double vRomX;
        double vRomY;
        double vRomScale = (t.scale - pending.m0scale) / s;
        boolean moved;
        if (pending.useCrop) {
            // 裁剪通道：读裁剪左/上边缘在新曲线下走了多少；只写 setCrop 的图层 x/y 不动，
            // 旧实现会在这里判「两帧内没动这个图层」而放弃。
            if (!t.hasCrop) { pending.valid = false; return; }
            double dL = (pending.useRight ? t.cropR : t.cropL) - pending.m0CropL;
            double dT = (pending.useBottom ? t.cropB : t.cropT) - pending.m0CropT;
            moved = Math.abs(dL) > 0.5 || Math.abs(dT) > 0.5;
            vRomX = dL / s;
            vRomY = dT / s;
        } else {
            double mdx = t.x - pending.m0x;
            double mdy = t.y - pending.m0y;
            double mds = t.scale - pending.m0scale;
            moved = Math.abs(mdx) > 0.5 || Math.abs(mdy) > 0.5 || Math.abs(mds) > 0.001;
            vRomX = mdx / s;
            vRomY = mdy / s;
        }
        if (!moved) {
            if (dt < 34_000_000L) {
                return;
            }
            pending.valid = false;
            HLog.v("松手后系统两帧内没动这个图层，不介入");
            return;
        }
        double dvx = pending.vPreX - vRomX;
        double dvy = pending.vPreY - vRomY;
        double dvs = pending.vPreScale - vRomScale;
        pending.valid = false;

        lastDeltaV = Math.hypot(dvx, dvy);
        if (Math.abs(dvx) < 8 && Math.abs(dvy) < 8 && Math.abs(dvs) < 0.004) {
            HLog.v("Δv 可以忽略（系统的曲线本来就跟手），不介入");
            return;
        }
        float response = prefs != null ? prefs.effectiveExtraResponse() : 0.28f;
        float gain = prefs != null ? prefs.velocityGain() : 1f;
        String channel = pending.useCrop ? "crop" : "matrix";
        cropOffset = pending.useCrop;
        offset.tag(channel + " layer=" + id);
        offset.begin(tau, id, dvx * gain, dvy * gain, dvs * gain, dvs * gain, 0.0, response);
        corrections++;
        HLog.v(String.format("起跳 layer=%d 通道=%s Δv=(%.0f, %.0f) px/s, Δs=%.3f/s, response=%.0f ms",
                id, channel, dvx, dvy, dvs, response * 1000));
    }

    /**
     * 「正在动的那一个图层」：最近 100 ms 内写入最多、并且确实在变形或位移的那个。
     * 不猜类名，只看写入行为；选择规则抽在 {@link LayerPick}，主机可测。
     */
    private Track hottest(long real) {
        recycleStale(real);
        int n = tracks.size();
        if (n == 0) {
            return null;
        }
        LayerPick.Candidate[] candidates = new LayerPick.Candidate[n];
        Track[] byIndex = new Track[n];
        int i = 0;
        for (Track t : tracks.values()) {
            // 只有「刚刚写过」的才算：之前的 bug 是这个字段从没被赋值，
            // 于是所有图层都被判为过期，松手时永远找不到目标。
            // 不再用「|scale-1|>0.004」判在动 —— 隐藏层 scale=0 会永远命中，把真目标挤掉；
            // 改为可见性过滤 + 几何速度排序（矩阵平移与裁剪边缘取大者，见 core/LayerPick）。
            boolean visible = LayerPick.visible(t.scale, t.alpha, t.hasCrop,
                    t.cropR - t.cropL, t.cropB - t.cropT);
            double speed = 0;
            if (visible && t.recentWrites >= LayerPick.MIN_RECENT_WRITES) {
                speed = Math.max(Math.hypot(t.vx(), t.vy()), t.cropSpeed());
            }
            if (i >= n) break;
            candidates[i] = new LayerPick.Candidate(t.id, t.recentWrites, speed, visible,
                    t.lastWriteReal);
            byIndex[i] = t;
            i++;
        }
        int best = LayerPick.best(candidates, i, real);
        return best < 0 ? null : byIndex[best];
    }

    /**
     * 回收不再写入的图层。
     *
     * <p>1.3.0 之前只在 {@link #hottest} 里回收，而它只在松手时跑 —— 注入 system_server 之后
     * 这个表会随着系统里图层的生灭一直涨。挪到每帧做。
     */
    private void recycleStale(long real) {
        // 回收名单必须是局部的：两个线程同时进来会互相清空对方的那一份。
        List<Long> recycle = new ArrayList<Long>();
        for (Map.Entry<Long, Track> e : tracks.entrySet()) {
            if (real - e.getValue().lastWriteReal > 400_000_000L) {
                recycle.add(e.getKey());
            }
        }
        for (int i = 0; i < recycle.size(); i++) {
            tracks.remove(recycle.get(i));
        }
    }

    /**
     * 又按住屏幕：系统重新接管，偏移快速让出，接管立刻结束。
     *
     * <p>形状覆盖层只在「从屏幕下部开始、向上滑」的手势里算拖动阶段；否则控制中心下拉、边缘
     * 返回这些触摸也会画出不该有的漏斗。
     */
    public void onTouchDown(long tau, float y) {
        pending.valid = false;
        gestureCandidate = y >= viewportH * 0.62f;
        gestureDown = false;
        touchStartY = y;
        touchVy = 0f;
        lastReleaseReal = 0L;
        if (takeover.active()) {
            takeover.end("用户重新按住");
        }
        if (offset.active()) {
            offset.foldAway(tau);
        }
    }

    /** 手指移动：只记「是否已经形成向上的拖动」与手指纵向速度，不消费事件。 */
    public void onTouchMove(long tau, float y, double vy) {
        if (vy > 100000 || vy < -100000 || Double.isNaN(vy)) {
            touchVy = 0f;
        } else {
            touchVy = (float) vy;
        }
        if (gestureCandidate && !gestureDown && y < touchStartY - 24f) {
            gestureDown = true;
        }
    }

    /**
     * 在同一个事务里追加形状：系统自己的裁剪/矩阵继续跟手，我们只写 setStretchEffect。
     *
     * <p>进度由当前可见比例估计；手上滑的拖动阶段、松手后的 1 s 内、以及检测到窗口连续变大的
     * 打开过渡里生效。图层重新写回全屏（p→0）或收完（p→0.92）/不可见时写一次清除，绝不留
     * 残留形状。
     */
    public synchronized void applyShape(Target target, long real, long tau) {
        shapeCalls++;
        if (target == null) {
            return;
        }
        if (target.tx == null || target.sc == null) {
            shapeTxNull++;
            return;
        }
        if (!owners.isEmpty()) {
            for (Long key : new ArrayList<Long>(owners.keySet())) {
                Track owner = owners.get(key);
                if (!genieOn || tracks.get(owner.id) != owner || real - owner.lastWriteReal > 400_000_000L)
                    release(target.tx, key);
            }
        }
        Track t = tracks.get(target.id);
        if (t == null) {
            shapeNoTrack++;
            return;
        }
        t.sc = target.sc;
        String targetName = Sf.layerName(target.sc);
        if (isChromeLayer(targetName)) {
            if (offset.isFor(t.id)) offset.end();
            if (takeover.isFor(t.id)) takeover.end("桌面或系统层");
            if (t.shapeOn) {
                clearShape(target, t);
            }
            return;
        }
        float cropW = t.cropR - t.cropL;
        float cropH = t.cropB - t.cropT;
        if (cropW > shapeGlobalCropW) {
            shapeGlobalCropW = cropW;
        }
        if (cropH > shapeGlobalCropH) {
            shapeGlobalCropH = cropH;
        }
        // viewport 在 system_server 早期可能是 0：用见过的最大裁剪尺寸兜底，至少让进度能算。
        float vpW = viewportW > 1f ? viewportW : shapeGlobalCropW;
        float vpH = viewportH > 1f ? viewportH : shapeGlobalCropH;
        if (t.scale < shapeScaleMin) shapeScaleMin = t.scale;
        if (t.scale > shapeScaleMax) shapeScaleMax = t.scale;
        if (t.alpha < shapeAlphaMin) shapeAlphaMin = t.alpha;
        if (t.alpha > shapeAlphaMax) shapeAlphaMax = t.alpha;
        float p = ShapeCurve.shrinkProgress(t.scale, t.hasCrop, cropW, cropH, vpW, vpH);
        // 兜底：按这个图层历史最大裁剪来归一化。关闭过渡从全屏开始缩，viewport 取错/为 0
        // 时仍能得到真实进度；打开过渡该值通常为 0，继续依赖 viewport 刷新后的主算法。
        if (t.hasCrop && t.maxCropW > 4f && t.maxCropH > 4f && cropW > 0f && cropH > 0f) {
            float pRel = ShapeCurve.shrinkProgress(t.scale, true, cropW, cropH,
                    t.maxCropW, t.maxCropH);
            if (pRel > p && pRel < 1f) {
                p = pRel;
            }
        }
        // 兜底 2：窗口可能不是靠缩放/裁剪收缩，而是淡出/淡入（HyperOS 3 的日志里缩放恒 0、
        // 裁剪大量为 null/空）。此时用透明度进度 1−alpha；跳过系统栏/桌面/壁纸这类内容层。
        if (p < ShapeCurve.MIN_P && t.alpha > 0.05f && t.alpha < 0.95f) {
            float pAlpha = 1f - t.alpha;
            if (pAlpha > p && pAlpha < 1f) {
                p = pAlpha;
            }
        }
        if (t.hasCrop && cropW > 0f && cropH > 0f && t.maxCropW > 0 && t.maxCropH > 0) {
            float rel = (float) Math.sqrt(
                    Math.min(1.0, cropW / t.maxCropW) * Math.min(1.0, cropH / t.maxCropH));
            if (rel < shapeMinRel) {
                shapeMinRel = rel;
                shapeMinId = target.id;
                shapeMinCropW = cropW;
                shapeMinCropH = cropH;
                shapeMinMaxW = t.maxCropW;
                shapeMinMaxH = t.maxCropH;
                shapeMinScale = t.scale;
            }
        }
        if (p > shapeMaxP) {
            shapeMaxP = p;
            shapeMaxId = target.id;
            shapeMaxScale = t.scale;
            shapeMaxCropW = t.cropR - t.cropL;
            shapeMaxCropH = t.cropB - t.cropT;
            shapeMaxHasCrop = t.hasCrop;
        }
        if (genieOn && shapeProcess && t.alpha >= .05f && !t.hasCrop && takeover.isFor(t.id) && takeover.genieReady()
                && !isLeashName(targetName) && looksLikeAppWindow(targetName)) {
            takeover.evaluate(tau);
            if (takeover.writeGenie(target.tx, target.sc)) {
                for (Long key : new ArrayList<Long>(owners.keySet())) {
                    if (owners.get(key) == t && key != t.id) release(target.tx, key);
                }
                t.shapeOn = true;
                remember(t, target.sc);
                genieWrites++;
                return;
            }
        }
        boolean canWrite = genieOn && shapeProcess && vpW > 1 && vpH > 1;
        if (!canWrite) {
            shapeOff++;
            if (t.shapeOn) {
                clearShape(target, t);
            }
            return;
        }
        if (!Sf.hasStretchEffect()) {
            shapeFail++;
            if (!shapeWarned) {
                shapeWarned = true;
                HLog.w("变形：setStretchEffect 反射不可用（Sf.hasStretchEffect=false）");
            }
            if (t.shapeOn) {
                clearShape(target, t);
            }
            return;
        }
        // 不依赖触摸：只要同一个图层的进度在连续写入里明显变化，就认为它正处在过渡里。
        // 打开（p 变小）与关闭（p 变大）都覆盖；触摸的 gestureDown 只是更早、更稳定的信号。
        if (t.lastShapeP > 0f && Math.abs(p - t.lastShapeP) > 0.004f
                && p > 0.04f && p < 0.9f && t.recentWrites >= 2) {
            t.motionUntilReal = real + 400_000_000L;
            t.opening = p < t.lastShapeP;
            if (t.opening) {
                t.openingUntilReal = real + 900_000_000L;
            }
        }
        t.lastShapeP = p;
        boolean activeWindow = gestureDown
                || (lastReleaseReal > 0 && real - lastReleaseReal < 1_000_000_000L)
                || real < t.openingUntilReal
                || real < t.motionUntilReal;
        boolean degenerateCrop = t.hasCrop && (cropW < 4f || cropH < 4f);
        boolean visible = t.alpha >= 0.05f && t.scale >= 0.04f && !degenerateCrop;
        if (visible && p > ShapeCurve.MIN_P && p < ShapeCurve.MAX_P && (t.recentWrites >= 2 || t.shapeOn)) {
            shapeInRange++;
            if (activeWindow) {
                shapeActive++;
                // 图标 / 终点方向用窗口当前中心近似：在下半屏就按「漏斗下窄」，上半屏反过来。
                double cy = t.y + t.scale * (t.hasCrop ? (t.cropT + t.cropB) * .5 : vpH * .5);
                double cx = t.x + t.scale * (t.hasCrop ? (t.cropL + t.cropR) * .5 : vpW * .5);
                boolean below = cy >= vpH * .5;
                double g = Math.min(1, Math.abs(2 * cy / vpH - 1) / p) * (below ? 1 : -.75);
                // A centered crop/fade alone contains no information about the icon slot.
                if (Math.abs(cy - vpH * .5) < 1 && Math.abs(t.y) < 1) g = .65;
                ShapeCurve.Shape sh = shapeScratch;
                if (ShapeCurve.compute(p, t.opening, g, (cx / vpW - .5) / p, cornerPx, sh)) {
                    float narrow = Math.min(sh.wBottom, sh.wTop);
                    float radiusRatio = sh.radius / Math.min(vpW, vpH);
                    List<SurfaceControl> drawTargets = shapeTargets(target.sc);
                    if (drawTargets.isEmpty()) {
                        shapeNoTarget++;
                        shapeNoTargetName = targetName;
                        if (shapeNoTarget <= 12 || shapeNoTarget % 200 == 0
                                || firstTimeRoot(targetName)) {
                            HLog.i("变形无目标层 layer=" + target.id + "[" + brief(targetName, 96) + "]"
                                    + " 直子=" + childNames(t.id, 4) + " 父表=" + shapeChildren.size());
                        }
                        if (t.shapeOn) {
                            clearShape(target, t);
                        }
                        return;
                    }
                    for (Long key : new ArrayList<Long>(owners.keySet())) {
                        if (owners.get(key) != t) continue;
                        boolean retained = false;
                        for (SurfaceControl candidate : drawTargets) {
                            if (Sf.layerId(candidate) == key) retained = true;
                        }
                        if (!retained) release(target.tx, key);
                    }
                    int wrote = 0;
                    String wroteName = "";
                    for (SurfaceControl gsc : drawTargets) {
                        Track local = tracks.get(Sf.layerId(gsc));
                        boolean crop = local != null && local.hasCrop;
                        if (Sf.setGenie(target.tx, gsc, crop ? local.cropL : 0, crop ? local.cropT : 0,
                                crop ? local.cropR - local.cropL : vpW, crop ? local.cropB - local.cropT : vpH,
                                sh.wTop, sh.cTop, sh.wBottom, sh.cBottom, sh.blend, sh.radius, t.scale)) {
                            remember(t, gsc);
                            wrote++;
                            if (wroteName.length() == 0) {
                                wroteName = Sf.layerName(gsc);
                            }
                        }
                    }
                    if (wrote > 0) {
                        genieWrites += wrote;
                        if (wrote > 1) {
                            shapeChildWrites += wrote - 1;
                        }
                        shapeLastWroteName = wroteName;
                        if (!t.shapeOn) {
                            t.shapeOn = true;
                            HLog.i(String.format(java.util.Locale.US,
                                    "变形开始 layer=%d[%s] 写层=%d[%s] 进度=%.2f 窄宽=%.2f 圆角=%.3f 方向=%s",
                                    target.id, targetName, wrote, wroteName,
                                    p, narrow, radiusRatio, below ? "下" : "上"));
                        }
                        return;
                    } else {
                        shapeFail++;
                        if (!shapeWarned) {
                            shapeWarned = true;
                            HLog.w("变形：Sf.setGenie 写入失败（setStretchEffect 不可用或抛异常）");
                        }
                    }
                }
            }
        }
        if (t.shapeOn) {
            clearShape(target, t);
        }
    }

    private static boolean isChromeLayer(String name) {
        if (name == null || name.length() == 0) {
            return false;
        }
        String n = name.toLowerCase(java.util.Locale.US);
        return n.contains("statusbar") || n.contains("status_bar")
                || n.contains("navigationbar") || n.contains("navigation_bar")
                || n.contains("notificationshade") || n.contains("notification_shade")
                || n.contains("notificationpanel") || n.contains("wallpaper")
                || n.contains("inputmethod") || n.contains("screendecor")
                || n.contains("roundcorner") || n.contains("systemui")
                || n.contains("com.miui.home") || n.contains("miui.home")
                || n.contains("miuihome") || n.contains("launcherhome")
                || n.contains("workspace") || n.contains("hotseat")
                || n.contains("dimmer") || n.contains("dim layer")
                || n.contains("magnification") || n.contains("recents")
                || n.contains("startingwindow") || n.contains("snapshotstarting")
                || n.contains("splashscreen") || n.contains("com.android.launcher")
                || n.contains("launcheroverlaywindow") || n.contains("splash_screen");
    }

    /**
     * 记录 reparent：动画 leash 是 {@code setEffectLayer()} 容器（没有 buffer），
     * {@code setStretchEffect} 写在 leash 上不会画出来；窗口的真实 buffer 层是被 reparent 进去
     * 的「子层」。LayerSnapshotBuilder 的 eStretchChanged 也不在 AFFECTS_CHILDREN 里，父层的
     * 效果不会动态传下去。所以必须把形状同时写到子层（BFS 最多 4 层，16 个目标）。
     */
    public synchronized void onReparent(SurfaceControl.Transaction tx, SurfaceControl child, SurfaceControl newParent, long real) {
        if (child == null) {
            return;
        }
        long cid = Sf.layerId(child);
        if (cid == 0L) {
            return;
        }
        // Clear while the old subtree is still identifiable, in this same transaction.
        if (!owners.isEmpty()) {
            for (SurfaceControl layer : shapeTargets(child)) release(tx, Sf.layerId(layer));
            release(tx, cid);
        }
        Long old = shapeParentOf.remove(cid);
        if (old != null) {
            List<SurfaceControl> oldList = shapeChildren.get(old);
            if (oldList != null) {
                synchronized (oldList) {
                    for (int i = oldList.size() - 1; i >= 0; i--) {
                        if (Sf.layerId(oldList.get(i)) == cid) {
                            oldList.remove(i);
                        }
                    }
                }
            }
        }
        if (newParent == null) {
            return;
        }
        long pid = Sf.layerId(newParent);
        if (pid == 0L || pid == cid) {
            return;
        }
        // 淘汰最旧的父层，而不是整表清空（见 MAX_SHAPE_PARENTS 的说明）。
        while (shapeChildren.size() >= MAX_SHAPE_PARENTS || shapeParentOf.size() >= MAX_SHAPE_EDGES) {
            Long oldParent = shapeParentOrder.poll();
            if (oldParent == null) {
                break;
            }
            List<SurfaceControl> gone = shapeChildren.remove(oldParent);
            if (gone != null) {
                synchronized (gone) {
                    for (SurfaceControl c : gone) {
                        Long key = Sf.layerId(c);
                        Long held = shapeParentOf.get(key);
                        if (held != null && held.equals(oldParent)) {
                            shapeParentOf.remove(key);
                        }
                    }
                }
            }
        }
        shapeParentOf.put(cid, pid);
        List<SurfaceControl> list = shapeChildren.get(pid);
        if (list == null) {
            List<SurfaceControl> fresh = new ArrayList<SurfaceControl>(2);
            List<SurfaceControl> prev = shapeChildren.putIfAbsent(pid, fresh);
            if (prev == null) {
                shapeParentOrder.add(pid);
                list = fresh;
            } else {
                list = prev;
            }
        }
        boolean exists = false;
        synchronized (list) {
            for (SurfaceControl s : list) {
                if (Sf.layerId(s) == cid) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                list.add(child);
            }
        }
        if (!exists) {
            HLog.v("父子层 " + pid + "[" + Sf.layerName(newParent) + "] ← "
                    + cid + "[" + Sf.layerName(child) + "]");
        }
    }

    /**
     * 形状要写的 SurfaceControl 列表。只写「像应用窗口」的 buffer 层：
     * <ul>
     *   <li>root 自己就是应用窗口面（非 leash、没有子层记录、名字过白名单）：只写 root；</li>
     *   <li>否则沿 reparent 关系向下 BFS（最多 4 层、最多 4 个目标），只收集名字过白名单且
     *       不是 leash 的层。Task/Transition 级别的动画容器直接子层常常是 `Task=…` 之类的
     *       中间容器，真正的应用窗口在下面几层 —— beta.6 只看直接子层，于是 175 次都成了
     *       「无目标」，只有少数直接挂窗口的 app 生效。</li>
     * </ul>
     * 白名单（`looksLikeAppWindow`）保证桌面/系统/壁纸/启动窗口层永远选不中。
     */
    private List<SurfaceControl> shapeTargets(SurfaceControl root) {
        List<SurfaceControl> out = new ArrayList<SurfaceControl>(2);
        if (root == null) {
            return out;
        }
        long rid = Sf.layerId(root);
        String rname = Sf.layerName(root);
        List<SurfaceControl> direct = directChildren(rid);
        boolean leash = isLeashName(rname);
        if (!leash && direct.isEmpty() && looksLikeAppWindow(rname)) {
            out.add(root);
            return out;
        }
        List<Long> visited = new ArrayList<Long>(8);
        visited.add(rid);
        List<Long> ids = new ArrayList<Long>(4);
        ids.add(rid);
        for (int depth = 0; depth < 4 && !ids.isEmpty() && out.size() < 4; depth++) {
            List<Long> next = new ArrayList<Long>(4);
            for (int k = 0; k < ids.size() && out.size() < 4; k++) {
                long id = ids.get(k);
                List<SurfaceControl> cs = directChildren(id);
                for (int j = 0; j < cs.size() && out.size() < 4; j++) {
                    SurfaceControl c = cs.get(j);
                    if (c == null) {
                        continue;
                    }
                    long cid = Sf.layerId(c);
                    if (cid == 0L || visited.contains(cid)) {
                        continue;
                    }
                    visited.add(cid);
                    String cn = Sf.layerName(c);
                    if (isLeashName(cn)) {
                        next.add(cid);
                        continue;
                    }
                    if (looksLikeAppWindow(cn)) {
                        out.add(c);
                    } else {
                        next.add(cid);
                    }
                }
            }
            ids = next;
        }
        if (out.isEmpty() && !leash && looksLikeAppWindow(rname)) out.add(root);
        return out;
    }

    /**
     * 白名单（HyperOS 3）：只认「窗口面」的名字。真机上见过的形态：
     * <ul>
     *   <li>{@code 60ce53 com.mws.hypermotion/com.mws.hypermotion.ui.SettingsActivity}
     *       （窗口面，��缀是窗口 token 的十六进制）</li>
     *   <li>{@code d93b127 com.miui.notes/com.miui.notes.ui.NotesListActivity}、
     *       {@code com.miui.notes/com.miui.notes.ui.NotesListActivity}（应用自己的 buffer 面）</li>
     *   <li>{@code dea3697 com.tencent.mm}（没有 Activity 段的包名窗口）</li>
     * </ul>
     * 排除容器与系统层：{@code ActivityRecord{…}}、{@code WindowToken{…}}、{@code Task=…}、
     * {@code Surface(…)}、带 leash 的、启动窗口/闪屏、{@link #isChromeLayer} 里的系统栏/桌面/壁纸。
     * 旧版要求名字里必须有「/」，于是 {@code dea3697 com.tencent.mm} 这类永远选不中；同时会把
     * {@code ActivityRecord{… pkg/Activity}} 这种没有 buffer 的容器当目标。
     */
    private static boolean looksLikeAppWindow(String name) {
        if (name == null || name.length() == 0) {
            return false;
        }
        if (isChromeLayer(name)) {
            return false;
        }
        String n = name.trim();
        String lower = n.toLowerCase(java.util.Locale.US);
        // 启动应用时的闪屏窗口（`a4ebd95 Splash Screen com.miui.notes#206`）：它是有画面的
        // 真实窗口，且正是冷启动过渡里被动画的那一层。快照型启动窗口（SnapshotStartingWindow）
        // 不是它，仍被 isChromeLayer 拒绝。
        if (lower.contains("splash screen") && lower.indexOf(".") > 0) {
            return true;
        }
        if (lower.contains("leash") || lower.contains("splash") || lower.contains("dim layer")
                || lower.contains("launcheroverlaywindow") || lower.contains("startingwindow")
                || lower.contains("windowtoken") || lower.contains("activityrecord")
                || lower.contains("task=") || lower.startsWith("surface(") || lower.startsWith("#")) {
            return false;
        }
        int sp = n.indexOf(' ');
        if (sp > 0) {
            if (!isHexToken(n.substring(0, sp))) {
                return false;
            }
            n = n.substring(sp + 1).trim();
            if (n.length() == 0) {
                return false;
            }
        }
        int slash = n.indexOf('/');
        if (slash == 0 || slash == n.length() - 1) {
            return false;
        }
        String pkg = slash > 0 ? n.substring(0, slash) : n;
        return isPackageName(pkg);
    }

    /** 4..12 位十六进制、且至少有一位数字（别把 dead 这种单词当哈希）。 */
    private static boolean isHexToken(String s) {
        if (s.length() < 4 || s.length() > 12) {
            return false;
        }
        boolean digit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
            if (c >= '0' && c <= '9') {
                digit = true;
            }
        }
        return digit;
    }

    /** 包名：小写字母/数字/下划线分隔的至少两段，例如 com.tencent.mm。 */
    private static boolean isPackageName(String p) {
        if (p.length() < 4) {
            return false;
        }
        int dots = 0;
        int seg = 0;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '.') {
                if (seg == 0) {
                    return false;
                }
                dots++;
                seg = 0;
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                seg++;
            } else {
                return false;
            }
        }
        return dots >= 1 && seg > 0;
    }

    /** 诊断：一个图层的直接子层名字（最多 max 个）。 */
    private String childNames(long id, int max) {
        List<SurfaceControl> cs = directChildren(id);
        if (cs.isEmpty()) {
            return "0";
        }
        StringBuilder b = new StringBuilder();
        b.append(cs.size()).append('{');
        for (int i = 0; i < cs.size() && i < max; i++) {
            if (i > 0) {
                b.append(" | ");
            }
            b.append(shortName(Sf.layerName(cs.get(i))));
        }
        return b.append('}').toString();
    }

    private static String brief(String name, int max) {
        if (name == null) {
            return "-";
        }
        return name.length() > max ? name.substring(0, max) : name;
    }

    /** 同一种根层（去掉动态地址）只记一次，最多 24 种。 */
    private boolean firstTimeRoot(String name) {
        if (name == null) {
            return false;
        }
        int cut = name.indexOf("/@");
        String key = cut > 0 ? name.substring(0, cut) : name;
        if (key.length() > 48) {
            key = key.substring(0, 48);
        }
        if (shapeSeenRoots.contains(key) || shapeSeenRoots.size() >= 24) {
            return false;
        }
        shapeSeenRoots.add(key);
        return true;
    }

    private List<SurfaceControl> directChildren(long id) {
        List<SurfaceControl> out = new ArrayList<SurfaceControl>(2);
        List<SurfaceControl> list = shapeChildren.get(id);
        if (list == null) {
            return out;
        }
        synchronized (list) {
            for (SurfaceControl c : list) {
                if (c != null && Sf.layerId(c) != 0L) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    private static boolean isLeashName(String name) {
        if (name == null || name.length() == 0) {
            return false;
        }
        String n = name.toLowerCase(java.util.Locale.US);
        return n.contains("animation-leash") || n.contains("leash") || n.contains("effectlayer");
    }

    private static String shortName(String name) {
        if (name == null || name.length() == 0) {
            return "-";
        }
        String s = name.replace(' ', '_');
        return s.length() > 44 ? s.substring(0, 44) : s;
    }

    // Bounded by tracked roots and the four-target cap. A newer writer supersedes an old one.
    private final Map<Long, Track> owners = new java.util.HashMap<>();
    private final Map<Long, SurfaceControl> surfaces = new java.util.HashMap<>();

    private void remember(Track t, SurfaceControl layer) {
        long id = Sf.layerId(layer);
        owners.put(id, t);
        surfaces.put(id, layer);
    }

    private void release(SurfaceControl.Transaction tx, long key) {
        SurfaceControl sc = surfaces.get(key);
        if (sc == null) return;
        if (sc.isValid() && !Sf.clearStretch(tx, sc)) return;
        surfaces.remove(key);
        Track old = owners.remove(key);
        if (old != null && !owners.containsValue(old)) old.shapeOn = false;
        shapeClears++;
    }

    private void clearShape(Target target, Track t) {
        for (Long key : new ArrayList<Long>(owners.keySet())) {
            if (owners.get(key) == t) release(target.tx, key);
        }
        t.shapeOn = owners.containsValue(t);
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
        // 写入停顿 = 系统曲线接手。在这里推断「松手」，因为触摸 hook 在别的进程里。
        if (!burstClosed && burstWrites >= 6 && real - lastAnyWriteReal > 80_000_000L) {
            burstClosed = true;
            inferRelease(real, tau);
        }
        if (burstClosed && real - lastAnyWriteReal > 400_000_000L) {
            burstWrites = 0;
            burstClosed = false;
        }
        recycleStale(real);
        for (Track t : tracks.values()) {
            t.writesInFrame = 0;
        }
    }

    /** 诊断用的一行摘要。 */
    /** 一行活动摘要：只在真的有写入时由帧循环打出来，诊断页据此判断「到底有没有动」。 */
    public String activityLine() {
        return String.format("活动 写入 %d（geom %d / crop %d）｜松手 %d（无目标 %d / 推断 %d）"
                        + "｜接管 %d｜修正 %d｜Δv %.0f｜图层 %d"
                        + "｜分项 矩阵 %d 位置 %d 缩放 %d 透明 %d｜变形 %d"
                        + String.format(java.util.Locale.US,
                        "｜形状 调%d 空%d 无%d 关%d 域%d 动%d 败%d 子写%d 无目标%d 子层%d maxp=%.2f(id=%d s=%.2f crop=%.0fx%.0f%s) "
                        + "minRel=%.2f(id=%d crop=%.0fx%.0f max=%.0fx%.0f) "
                        + "cropN 空%d 零%d 正%d %.0f..%.0fx%.0f..%.0f "
                        + "s=%.2f..%.2f a=%.2f..%.2f vp=%.0fx%.0f g=%d p=%d 写层名=%s 无目标名=%s",
                        shapeCalls, shapeTxNull, shapeNoTrack, shapeOff, shapeInRange,
                        shapeActive, shapeFail, shapeChildWrites, shapeNoTarget,
                        shapeChildren.size(), shapeMaxP, shapeMaxId, shapeMaxScale,
                        shapeMaxCropW, shapeMaxCropH, shapeMaxHasCrop ? "C" : "-",
                        shapeMinRel, shapeMinId, shapeMinCropW, shapeMinCropH,
                        shapeMinMaxW, shapeMinMaxH,
                        cropNulls, cropEmpty, cropPositive,
                        cropPositive > 0 ? cropPosMinW : 0f,
                        cropPositive > 0 ? cropPosMaxW : 0f,
                        cropPositive > 0 ? cropPosMinH : 0f,
                        cropPositive > 0 ? cropPosMaxH : 0f,
                        shapeScaleMin == Float.MAX_VALUE ? 0f : shapeScaleMin,
                        shapeScaleMax == -Float.MAX_VALUE ? 0f : shapeScaleMax,
                        shapeAlphaMin == Float.MAX_VALUE ? 0f : shapeAlphaMin,
                        shapeAlphaMax == -Float.MAX_VALUE ? 0f : shapeAlphaMax,
                        viewportW, viewportH,
                        genieOn ? 1 : 0, shapeProcess ? 1 : 0,
                        shortName(shapeLastWroteName), shortName(shapeNoTargetName)),
                writes, geometryWrites, cropWrites, releases, skips, inferred, takeovers,
                corrections, lastDeltaV, tracks.size(), matrixWrites, positionWrites,
                scaleWrites, alphaWrites, genieWrites);
    }

    public String describe() {
        StringBuilder b = new StringBuilder();
        b.append("写入 ").append(writes)
                .append("（setGeometry ").append(geometryWrites)
                .append(" / setCrop ").append(cropWrites).append("）")
                .append("｜松手 ").append(releases)
                .append("（无目标 ").append(skips).append("）")
                .append("｜修正 ").append(corrections)
                .append("｜接管 ").append(takeovers)
                .append("（变形帧 ").append(genieWrites).append("）")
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
