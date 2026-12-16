package com.mws.hypermotion.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.Shader;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

import com.mws.hypermotion.core.Arbiter;
import com.mws.hypermotion.core.Channel;
import com.mws.hypermotion.core.Facts;
import com.mws.hypermotion.core.Genie;
import com.mws.hypermotion.core.GenieMesh;
import com.mws.hypermotion.core.GestureProgress;
import com.mws.hypermotion.core.Hysteresis;
import com.mws.hypermotion.core.MotionSpec;
import com.mws.hypermotion.core.Rect;
import com.mws.hypermotion.core.VelocityFit;
import com.mws.hypermotion.core.WindowMotion;
import com.mws.hypermotion.core.WindowPath;
import com.mws.hypermotion.rt.HLog;

/**
 * 文章图 1 的本地复刻：一次上滑的完整生命周期，以及它被打断、被并行时的样子。
 *
 * <h3>一个进度驱动一切</h3>
 * 窗口的矩形只由<b>进度</b> {@code p} 决定：{@code p=0} 是全屏，{@code p=1} 缩进图标。
 * 手指、脚本、弹簧改的都是这一个量 ——
 *
 * <ul>
 *   <li>拖动：{@code p = p0 + (y0 − y)/travel}，增量映射（见 {@link GestureProgress#dragged}）；</li>
 *   <li>松手：把 {@code p} 的变化率换算成窗口在屏幕上的速度，交给弹簧；</li>
 *   <li>飞行：弹簧直接驱动 {@link WindowMotion} 的五根通道，每一行再乘自己的 {@code f(ν)}。</li>
 * </ul>
 *
 * <p>第一版不是这样：窗口按手指的<b>绝对位置</b>摆，进度却在松手时按窗口中心反推。两种映射
 * 互不对应，于是「上滑」常常在按下的一瞬间把窗口拽到别处、松手后又朝反方向飞 —— 那是这一版
 * 重写的直接原因。现在只剩一条路径，位置与进度永远一致。
 *
 * <h3>变形怎么画</h3>
 * 合成器里是逐像素着色器（见 {@link Genie}），桌面应用没有这个能力。这里把同一套映射换个写法：
 * 内容只画一次成位图，之后每帧只算一块 {@code drawBitmapMesh} 的顶点（{@link GenieMesh}）。
 * 行宽与行中心在行内是线性的，所以顶点加密到 48 行就够；物理模型仍然是 24 行、每行一根弹簧。
 */
public final class DemoView extends View implements Choreographer.FrameCallback {

    /** 情境名（按钮上显示的短名）。 */
    public static final String[] NAMES = {
            "打开，再慢慢回家",
            "快速上甩",
            "拖到一半又放回",
            "飞回途中点一下",
            "刚点开就上滑",
            "一个落地，一个打开",
            "超高速连点",
            "只打开",
    };

    static final String[] NOTES = {
            "窗口始终跟着手指；松手时把速度交给弹簧，落回它的图标上。",
            "同样的手势、更快的速度：落点相同，末段速度不同。",
            "拖到中途松手，目标改回全屏 —— 只是一次重定目标，没有先停住。",
            "飞行途中再点同一个图标：窗口在任意一帧掉头，速度从旧控制方接过来。",
            "上一个窗口还没长满，新手势已经开始；它从当前形状直接被抓住。",
            "两段飞行同时进行，各有一份记录，桌面不会被反复放大缩小。",
            "间隔短于动画时长的一串操作，全部由同一组规则驱动。",
            "只看打开：从图标长出整个窗口，24 行各自到位。",
    };

    /** 物理网格行数（文章图 1 用 24 行）。 */
    private static final int ROWS = 24;

    /** 窗口落地后，与桌面图标交叉淡入的时长（ns）。 */
    private static final long ICON_HANDOFF_NS = 140_000_000L;
    /** 绘制顶点密度：物理 24 行、着色器只吃两行，画的时候加密到 48 行，行间没有台阶。 */
    private static final int MESH_ROWS = 48;
    private static final int MESH_COLS = 6;
    private static final int SLOTS = 6;

    private static final int TAP = 2;
    private static final int DOWN = 3;
    private static final int DRAG = 4;
    private static final int UP = 5;

    /** 一段飞行。 */
    private static final class Win {
        final WindowMotion motion = new WindowMotion(ROWS);
        int icon;
        boolean active;
        /** 终点是图标（关闭中）。 */
        boolean homeTarget;
        /** 已经落地，等飞行中的图标退场。 */
        boolean landed;
        long flyingUntil;
        long iconFrom;
        /** 当前进度：飞行时由宽度反推，拖动时由手指给出。 */
        float p;
        /** 抓住窗口那一刻的矩形与进度：拖动从「抓住的那一点」接续，不跳。 */
        final Rect grabRect = new Rect();
        float grabP;
        float grabY;
        final VelocityFit fitP = new VelocityFit();
        long lastTau;

        void reset() {
            active = false;
            homeTarget = false;
            landed = false;
            flyingUntil = 0;
            iconFrom = 0;
            p = 0f;
            motion.snap();
            fitP.reset();
            lastTau = 0;
        }
    }

    private static final class Key {
        final float at;
        final int kind;
        final int icon;
        final float p;

        Key(float at, int kind, int icon, float p) {
            this.at = at;
            this.kind = kind;
            this.icon = icon;
            this.p = p;
        }
    }

    private static final class Scene {
        final List<Key> keys = new ArrayList<Key>();
        int icon;
        String note;
    }

    // ---- 引擎
    private final MotionSpec spec = new MotionSpec();
    private WindowMotion.Params params;
    private final Channel scaleCh = new Channel("launcher.scale");
    private final Channel blurCh = new Channel("launcher.blur");
    private final Channel iconCh = new Channel("icon.alpha");
    private final Hysteresis pauseHys = new Hysteresis(240, 60, false);
    private final Hysteresis pauseRaw = new Hysteresis(240, 0, false);
    private final Facts facts = new Facts();
    private final Arbiter arbiter = new Arbiter();
    private final Win[] wins = new Win[SLOTS];

    // ---- 几何
    private final Rect full = new Rect();
    private final RectF tmp = new RectF();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] geo = new float[ROWS * 3];
    private final Rect scratchRect = new Rect();
    private float insetTop;
    private float insetBottom;

    private final int cols = 4;
    private final int iconRows = 4;
    private float iconSize;
    private float gridLeft;
    private float gridTop;
    private float gap;
    /** 手指走完整段手势需要的位移（px）。 */
    private float travel;

    // ---- 变形绘制
    private Bitmap content;
    private Bitmap blurBuf;
    private final android.graphics.Rect srcI = new android.graphics.Rect();
    private final android.graphics.Rect dstI = new android.graphics.Rect();
    private Canvas blurCanvas;
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    /** 窗口圆角裁剪用的路径（每帧重填，别 new）。 */
    private final Path clipPath = new Path();
    private final float[] mesh = new float[(MESH_ROWS + 1) * (MESH_COLS + 1) * 2];
    private final float[] outline = new float[(MESH_ROWS + 1) * 4];
    private final Path path = new Path();

    private static final int[] ICON_COLORS = {
            0xFF5B8DEF, 0xFF3FBFA0, 0xFFE8A33D, 0xFFD96E7E,
            0xFF8C7BE0, 0xFF4FA8C7, 0xFFE0745F, 0xFF6FBF73,
            0xFFB07BD6, 0xFF4C74C9, 0xFFD9A03C, 0xFF58A88F,
            0xFFC96B8E, 0xFF7C8CD9, 0xFF62A85C, 0xFFD18A4E,
    };

    // ---- 脚本
    private Scene scene;
    private int sceneIndex = -1;
    private float tSim;
    private int keyIndex;
    private Key cur;

    // ---- 手指（脚本与真人共用）
    private float fingerY;
    private float fingerX;
    private boolean fingerDown;
    private float dragY0;
    private int dragWin = -1;
    /** 脚本按下那一刻的锚点：之后按同一个「进度 ↔ 手指」映射反推位置，窗口不会被拽偏。 */
    private float scriptAnchorY;
    private float scriptAnchorP;
    private static final int HOME_DIR = -1; // 返回手势始终上滑，图标位置只决定飞行方向。

    // ---- 运行
    private boolean running;
    private boolean slow;
    private boolean showRows;
    private float speed = 1f;
    private float gain = 1f;
    private boolean genieOn = true;
    private boolean manual;
    private long lastFrameNanos;
    private boolean scheduled;
    private String failure;

    // ---- 诊断
    private int rawFlips;
    private int hysFlips;
    private boolean prevRaw;
    private boolean prevHys;
    private float firstReact = -1f;
    private int interrupts;
    private double lastProgressV;
    private double displayScale = 1.0;
    private Choreographer choreographer;
    private float lastPauseY = -1;
    private long lastPauseTau;

    // ---- 触摸
    private float downX;
    private float downY;
    private float slop;
    private boolean grabbed;
    private int pendingIcon = -1;
    private long lastTouchTau;

    private final M3 m;
    Runnable onManual;

    DemoView(Context c, M3 m) {
        super(c);
        this.m = m;
        params = scaledParams();
        slop = m.dpf(8);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(m.dpf(1.2f));
        txt.setColor(0xFFB9BEC6);
        txt.setTextSize(m.dpf(10.5f));
        setFocusable(true);
        for (int i = 0; i < SLOTS; i++) {
            wins[i] = new Win();
        }
        buildArbiter();
        play(0);
    }

    private void buildArbiter() {
        arbiter.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 10, "打开中",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.windowsOpening > 0;
                    }
                }, new Arbiter.Target() {
                    public double value(Facts f) {
                        return 0.94;
                    }
                }));
        arbiter.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 20, "手势中",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.gestureActive;
                    }
                }, new Arbiter.Target() {
                    public double value(Facts f) {
                        return 0.94 + 0.06 * f.gestureProgress;
                    }
                }));
        arbiter.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 30, "应用在前台",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.state == Facts.State.APP;
                    }
                }, new Arbiter.Target() {
                    public double value(Facts f) {
                        return 0.94;
                    }
                }));
        arbiter.fallback(Arbiter.ChannelId.LAUNCHER_SCALE, 1.0);
    }

    // ---------------------------------------------------------------- 对外

    /** 切到第 {@code index} 个预设情境（脚本的手指）。 */
    void play(int index) {
        manual = false;
        sceneIndex = index;
        scene = build(index);
        reset();
    }

    /** 自己上手：没有脚本，窗口完全由手指驱动。 */
    void playManual() {
        manual = true;
        sceneIndex = -1;
        scene = new Scene();
        scene.icon = 2;
        scene.note = "点图标打开；按住窗口，往家的方向拖；飞行途中再按住就是打断。";
        reset();
    }

    /** 场景变化时清空一切（含弹簧），但保留速度/跟手/变形这些偏好。 */
    private void reset() {
        boolean broken = failure != null;
        tSim = 0;
        keyIndex = 0;
        cur = null;
        failure = null;
        for (Win w : wins) {
            w.reset();
        }
        fingerDown = false;
        grabbed = false;
        pendingIcon = -1;
        dragWin = -1;
        interrupts = 0;
        lastProgressV = 0;
        rawFlips = 0;
        hysFlips = 0;
        prevRaw = false;
        prevHys = false;
        firstReact = -1f;
        lastTouchTau = 0;
        lastPauseY = -1;
        lastPauseTau = 0;
        pauseHys.reset(false);
        pauseRaw.reset(false);
        scaleCh.settle(1.0);
        blurCh.settle(0.0);
        iconCh.settle(1.0);
        facts.reset();
        arbiter.forgetTargets();
        lastFrameNanos = 0;
        displayScale = 1.0;
        invalidate();
        if (broken) {
            start();
        }
    }

    void setSpeed(float v) {
        speed = v < 0.4f ? 0.4f : (v > 2.5f ? 2.5f : v);
        params = scaledParams();
    }

    void setGain(float v) {
        gain = v < 0f ? 0f : (v > 2f ? 2f : v);
    }

    void toggleGenie() {
        genieOn = !genieOn;
    }

    void toggleSlow() {
        slow = !slow;
    }

    void toggleRows() {
        showRows = !showRows;
    }

    boolean isManual() {
        return manual;
    }

    float speed() {
        return speed;
    }

    float gain() {
        return gain;
    }

    boolean genieOn() {
        return genieOn;
    }

    boolean slow() {
        return slow;
    }

    boolean showRows() {
        return showRows;
    }

    int interrupts() {
        return interrupts;
    }

    private WindowMotion.Params scaledParams() {
        double k = Math.max(0.2, speed);
        return new WindowMotion.Params(
                new WindowMotion.SpringParams(spec.damping, clampResp(spec.positionResponse / k, 0.08, 1.2)),
                new WindowMotion.SpringParams(spec.damping, clampResp(spec.scaleResponse / k, 0.08, 1.2)),
                new WindowMotion.SpringParams(spec.damping, clampResp(spec.layoutResponse / k, 0.08, 1.4)));
    }

    private static double clampResp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    void start() {
        running = true;
        if (choreographer == null) {
            try {
                choreographer = Choreographer.getInstance();
            } catch (Throwable t) {
                fail(t);
                return;
            }
        }
        if (!scheduled) {
            scheduled = true;
            choreographer.postFrameCallback(this);
        }
    }

    void stop() {
        running = false;
        if (scheduled && choreographer != null) {
            scheduled = false;
            choreographer.removeFrameCallback(this);
        }
    }

    // ---------------------------------------------------------------- 触摸

    /**
     * 手指真的来了。两种意图，各自一条路径：
     *
     * <ul>
     *   <li><b>点图标</b>（按下、抬起、位移小于 slop）→ 窗口从图标长出来；</li>
     *   <li><b>按住窗口</b> → 拖动；往家的方向拖是关闭，反方向拖是推回全屏。松手时把速度交给弹簧。</li>
     * </ul>
     *
     * <p>按在图标上拖动<b>不会</b>打开再关闭 —— 第一版是「先 tap 再 beginDrag」，于是窗口
     * 被钉在图标尺寸上，上滑看起来就是「动画没反应」。现在按住图标拖动什么都不做。
     */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (failure != null) {
            return true;
        }
        long tau = (long) (tSim * 1e9);
        float x = e.getX();
        float y = e.getY();
        try {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    if (!manual) {
                        enterManual();
                    }
                    downX = x;
                    downY = y;
                    fingerX = x;
                    fingerY = y;
                    lastTouchTau = tau;
                    grabbed = false;
                    pendingIcon = hitIcon(x, y);
                    int wi = hitWindow(x, y);
                    if (wi >= 0) {
                        Win w = wins[wi];
                        // 压在一个正在飞的窗口上：这是打断，从当下这一点抓起来。
                        if (!w.motion.isSettled(spec)) {
                            interrupts++;
                        }
                        beginDrag(w, tau);
                        grabbed = dragWin >= 0;
                    }
                    fingerDown = grabbed;
                    facts.gestureActive = grabbed;
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (!manual) {
                        return true;
                    }
                    fingerX = x;
                    fingerY = y;
                    if (!grabbed) {
                        if (Math.hypot(x - downX, y - downY) < slop) {
                            return true;
                        }
                        // 按住图标划走：不是点击，也不是关闭（图标下面没有窗口）。
                        if (pendingIcon >= 0) {
                            pendingIcon = -1;
                        }
                        lastTouchTau = tau;
                        return true;
                    }
                    drag(tau);
                    lastTouchTau = tau;
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (grabbed) {
                        boolean cancel = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                        if (!cancel && dragWin >= 0 && wins[dragWin].homeTarget
                                && Math.hypot(x - downX, y - downY) < slop) {
                            // A tap during closing reverses the live rows, not a zero-speed restart.
                            int icon = wins[dragWin].icon;
                            dragWin = -1;
                            tap(icon, tau);
                        } else {
                            if (!cancel && Math.abs(y - fingerY) > .5f) {
                                fingerX = x; fingerY = y; drag(tau);
                            }
                            release(tau, cancel);
                        }
                    } else if (pendingIcon >= 0 && e.getActionMasked() == MotionEvent.ACTION_UP) {
                        tap(pendingIcon, tau);
                    }
                    grabbed = false;
                    pendingIcon = -1;
                    fingerDown = false;
                    dragWin = -1;
                    facts.gestureActive = false;
                    lastTouchTau = 0;
                    invalidate();
                    return true;
                }
                default:
                    return true;
            }
        } catch (Throwable t) {
            fail(t);
            return true;
        }
    }

    /** 从脚本切到实操，但<b>不清空正在飞的窗口</b>：一碰就重置会闪一下，也抓不到飞行中的窗口。 */
    private void enterManual() {
        manual = true;
        sceneIndex = -1;
        scene = new Scene();
        scene.icon = 2;
        scene.note = "点图标打开；按住窗口，往家的方向拖；飞行途中再按住就是打断。";
        keyIndex = 0;
        cur = null;
        dragWin = -1;
        grabbed = false;
        pendingIcon = -1;
        fingerDown = false;
        facts.gestureActive = false;
        if (onManual != null) {
            onManual.run();
        }
    }

    /** 手指下面有没有图标。 */
    private int hitIcon(float x, float y) {
        int total = cols * iconRows;
        float r = iconSize * 0.62f;
        for (int i = 0; i < total; i++) {
            if (Math.hypot(x - iconCx(i), y - iconCy(i)) <= r) {
                return i;
            }
        }
        return -1;
    }

    /** 手指下面有没有正在飞的窗口（取最上面那个）。 */
    private int hitWindow(float x, float y) {
        for (int i = SLOTS - 1; i >= 0; i--) {
            Win w = wins[i];
            if (!w.active || w.landed) {
                continue;
            }
            Rect r = w.motion.rect;
            if (!r.isEmpty() && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 拖动 / 松手

    private void beginDrag(Win w, long tau) {
        dragWin = indexOf(w);
        if (dragWin < 0) {
            return;
        }
        // 飞行途中抓住：先求值一次，记录矩形、进度与手指位置。
        w.motion.evaluate(tau, spec);
        w.grabRect.set(w.motion.rect);
        w.grabP = GestureProgress.fromWidth((float) w.motion.width(), full.width(),
                iconRect(w.icon).width());
        w.grabY = fingerY;
        w.p = w.grabP;
        w.fitP.reset();
        w.fitP.add(tau, w.grabP);
        w.lastTau = tau;
        w.landed = false;
        fingerDown = true;
    }

    /**
     * 拖动：{@code p} 由手指增量给出，窗口落在 path(p) 上；再叠一个「抓住那一刻」的偏移，
     * 使第一帧与当前形状完全重合。
     */
    private void drag(long tau) {
        if (dragWin < 0) {
            return;
        }
        Win w = wins[dragWin];
        if (!w.active) {
            return;
        }
        float p = GestureProgress.dragged(w.grabP, fingerY - w.grabY, travel, HOME_DIR);
        w.p = p;
        // 增量 + 偏移：p = grabP 时正好是抓住那一刻的矩形，不会跳（见 WindowPath）。
        WindowPath.draggedRect(full, iconRect(w.icon), w.grabRect, w.grabP, p, scratchRect);
        w.motion.follow(scratchRect, tau);
        facts.gestureProgress = p;
        if (w.lastTau != 0 && tau > w.lastTau) {
            w.fitP.add(tau, p);
            w.fitP.trim(tau);
        }
        w.lastTau = tau;
    }

    /**
     * 松手：把「进度在屏幕上的变化率」换算成窗口的速度，交给弹簧。
     *
     * <p>为什么用窗口的宽度反推而不是直接用手指的速度：上滑时窗口一边缩小一边上升，
     * 它在屏幕上的速度明显低于手指；用错了窗口会在松手后突然加速（文章「打断」一节）。
     * 这里的 {@code p} 本身就是窗口位置的参数，所以两者的换算只是链式法则。
     */
    private void release(long tau, boolean cancelled) {
        fingerDown = false;
        facts.gestureActive = false;
        if (dragWin < 0) {
            return;
        }
        Win w = wins[dragWin];
        dragWin = -1;
        if (!w.active) {
            return;
        }
        // 先按 50 ms 的窗口裁一次：手指停住之后再抬手，窗口里剩下的旧采样会算出一个
        // 早已不存在的速度（「明明停住了，松手却飞出去」）。
        w.fitP.trim(tau);
        double vp = w.fitP.count() >= 4 ? w.fitP.quadratic() : w.fitP.linear();
        vp *= gain;
        // 速度上限：脚本的手是 60 fps 的采样点，二次拟合偶尔会给出很夸张的数。
        if (vp > 14) {
            vp = 14;
        } else if (vp < -14) {
            vp = -14;
        }
        lastProgressV = vp;
        boolean home = cancelled ? w.p > 0.5f
                : GestureProgress.settlesHome(w.p, vp, 0.12);
        Rect to = home ? iconRect(w.icon) : new Rect(full);
        double iconCx = iconCx(w.icon);
        double iconCy = iconCy(w.icon);
        // 三条通道都按链式法则：矩形是 p 的函数，所以每一项都是 vp 乘以它对 p 的导数。
        // x 方向以前写死成 0：图标不在屏幕正中时窗口的横移在松手那一帧就「掉速」（停在原地
        // 等弹簧重新加速），正好是文章说的松手要传递的那个速度。
        double vx = vp * (iconCx - full.centerX());
        double vy = vp * (iconCy - full.centerY());
        double vw = vp * (iconRect(w.icon).width() - full.width());
        // 原始 g（不要取反）：打开的取反在 WindowMotion.rowG 里做。
        double g = genieOn ? Genie.g((float) iconCy, full) : 0.0;
        w.motion.start(new Rect(w.motion.rect), to, vx, vy, vw, tau, params, g, !home, spec);
        w.motion.evaluate(tau, spec);
        w.homeTarget = home;
        w.landed = false;
        HLog.v(String.format("松手 p=%.2f vp=%.2f/s → %s", w.p, vp, home ? "回家" : "回全屏"));
    }

    private int indexOf(Win w) {
        for (int i = 0; i < SLOTS; i++) {
            if (wins[i] == w) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 打开 / 打断

    private void tap(int icon, long tau) {
        Win w = find(icon);
        if (w == null) {
            w = free();
        }
        if (w == null) {
            return;
        }
        double g = genieOn ? Genie.g(iconCy(icon), full) : 0.0;
        if (w.active && !w.landed) {
            // 已经全屏停在那儿：点自己的图标什么都不做（不是一次打断）。
            if (w.motion.isSettled(spec) && w.motion.rect.width() >= full.width() - 2f) {
                return;
            }
            // 已经在飞：换终点，位置与速度都保留。开→关 / 关→开 都走这里。
            w.icon = icon;
            w.motion.interrupt(new Rect(full), tau, params, g, true);
            w.homeTarget = false;
            interrupts++;
            return;
        }
        // 新的一段：放在图标尺寸上再朝全屏走，绝不「凭空出现」。
        if (!w.active) {
            w.reset();
            w.active = true;
            w.icon = icon;
            w.motion.start(iconRect(icon), iconRect(icon), 0, 0, 0, tau, params, g, true, spec);
            w.motion.evaluate(tau, spec);
        }
        w.active = true;
        w.landed = false;
        w.homeTarget = false;
        w.icon = icon;
        w.motion.start(new Rect(w.motion.rect), new Rect(full), 0, 0, 0, tau, params, g, true,
                spec);
        w.motion.evaluate(tau, spec);
        closeFullyOpenOthers(w);
    }

    /** 打开另一个应用时，已经全屏的那个直接让位（那是「切换应用」，不在这个演示的范围里）。 */
    private void closeFullyOpenOthers(Win keep) {
        for (Win w : wins) {
            if (w == keep || !w.active || w.homeTarget) {
                continue;
            }
            if (w.motion.isSettled(spec) && w.motion.rect.width() >= full.width() - 2f) {
                w.reset();
            }
        }
    }

    private Win find(int icon) {
        for (Win w : wins) {
            if (w.active && !w.landed && w.icon == icon) {
                return w;
            }
        }
        return null;
    }

    private Win free() {
        for (Win w : wins) {
            if (!w.active) {
                return w;
            }
        }
        for (Win w : wins) {
            if (w.landed) {
                w.reset();
                return w;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 帧

    @Override
    public void doFrame(long frameTimeNanos) {
        scheduled = false;
        if (!running) {
            return;
        }
        float dt = lastFrameNanos == 0 ? 1f / 120f
                : Math.min(0.05f, (frameTimeNanos - lastFrameNanos) / 1e9f);
        lastFrameNanos = frameTimeNanos;
        try {
            step(dt * (slow ? 0.25f : 1f));
        } catch (Throwable t) {
            fail(t);
        }
        invalidate();
        if (failure == null && running) {
            scheduled = true;
            choreographer.postFrameCallback(this);
        }
    }

    private void fail(Throwable t) {
        failure = t.getClass().getSimpleName()
                + (t.getMessage() == null ? "" : ": " + t.getMessage());
        running = false;
        android.util.Log.e("HyperMotion", "演示页运行期异常", t);
        HLog.e("演示页运行期异常", t);
    }

    private void step(float dt) {
        if (full.isEmpty()) {
            layoutScene();
        }
        tSim += dt;
        long tau = (long) (tSim * 1e9);
        runScript(tau);
        // 正在被手指拖着的那个窗口，p 就是手指给的（见 drag()）—— 不要在这里用宽度反推
        // 把它盖掉：拖动用的是「增量 + 偏移」（WindowPath.draggedRect），抓住时窗口还在飞的话
        // 宽度反推出来的 p 与手指的 p 不是同一个数，松手时回不回家的判定会跟着偏。
        for (int i = 0; i < SLOTS; i++) {
            Win w = wins[i];
            if (!w.active || w.landed || i == dragWin) {
                continue;
            }
            w.motion.evaluate(tau, spec);
            w.p = GestureProgress.fromWidth((float) w.motion.width(), full.width(),
                    iconRect(w.icon).width());
        }
        updateFacts();
        updateChannels(tau);
        updatePause();
        settleCheck(tau);
    }

    // ---------------------------------------------------------------- 脚本

    private void runScript(long tau) {
        if (manual || scene == null) {
            return;
        }
        List<Key> keys = scene.keys;
        while (keyIndex < keys.size() && tSim >= keys.get(keyIndex).at) {
            cur = keys.get(keyIndex);
            handle(cur, tau);
            keyIndex++;
        }
        if (cur == null || (cur.kind != DOWN && cur.kind != DRAG)) {
            return;
        }
        // 每一帧都要把手指的位置喂给 drag()：既是为了让窗口跟手，也是为了速度采样连续。
        // 只在「下一拍也是 DRAG」时插值；抬手前那几帧保持当前进度，采样仍在继续 ——
        // 否则松手时最后一批采样已经过期，甩动的速度会被算成 0。
        float p = cur.kind == DOWN ? scriptAnchorP : cur.p;
        if (keyIndex < keys.size() && keys.get(keyIndex).kind == DRAG) {
            Key nxt = keys.get(keyIndex);
            float span = Math.max(1e-4f, nxt.at - cur.at);
            float f = GestureProgress.clamp01((tSim - cur.at) / span);
            float from = cur.kind == DOWN ? scriptAnchorP : cur.p;
            p = lerp(from, nxt.p, ease(f));
        }
        fingerY = scriptAnchorY + HOME_DIR * (p - scriptAnchorP) * travel;
        fingerX = iconCx(scene.icon);
        facts.gestureActive = true;
        drag(tau);
    }

    private void handle(Key k, long tau) {
        switch (k.kind) {
            case TAP:
                tap(k.icon, tau);
                break;
            case DOWN: {
                scene.icon = k.icon;
                Win target = find(k.icon);
                if (target == null) {
                    // 脚本不会按住一个还没打开的图标：那在真实交互里也不是「关闭」。
                    break;
                }
                fingerDown = true;
                dragY0 = full.bottom - full.height() * 0.04f;
                travel = travel();
                fingerY = dragY0 - k.p * travel;
                fingerX = iconCx(k.icon);
                facts.gestureActive = true;
                beginDrag(target, tau);
                // 以「抓住那一刻」为锚：脚本接下来按进度反推手指，第一帧不会跳。
                scriptAnchorP = target.p;
                scriptAnchorY = fingerY;
                drag(tau);
                break;
            }
            case DRAG: {
                fingerDown = true;
                facts.gestureActive = true;
                drag(tau);
                break;
            }
            case UP:
                release(tau, false);
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- 状态

    private void updateFacts() {
        facts.windowsOpening = 0;
        facts.windowsClosing = 0;
        for (Win w : wins) {
            if (!w.active || w.landed) {
                continue;
            }
            if (w.homeTarget) {
                facts.windowsClosing++;
            } else {
                facts.windowsOpening++;
            }
        }
        if (facts.windowsOpening > 0) {
            facts.state = Facts.State.APP;
        } else if (facts.windowsClosing > 0 || facts.gestureActive) {
            facts.state = Facts.State.GOING_HOME;
        } else {
            facts.state = Facts.State.IDLE;
        }
    }

    private void updateChannels(long tau) {
        Double t = arbiter.changedTarget(Arbiter.ChannelId.LAUNCHER_SCALE, facts);
        if (t != null) {
            scaleCh.retarget(t, tau);
        }
        scaleCh.evaluate(tau);
        displayScale = scaleCh.value();

        double blurTarget = Math.max(0, (1.0 - scaleCh.value()) / 0.06 * 26.0);
        blurCh.retarget(blurTarget, tau);
        blurCh.evaluate(tau);

        // 拖动途中停住 → 图标淡出（图 3）。用滞回的输出来驱动，不是逐帧原始判定。
        boolean paused = pauseHys.state();
        double iconTarget = paused && facts.gestureActive ? 0.25 : 1.0;
        iconCh.retarget(iconTarget, tau);
        iconCh.evaluate(tau);
    }

    private void updatePause() {
        if (!facts.gestureActive) {
            return;
        }
        double v = Math.abs(fingerVelocity());
        boolean raw = pauseRaw.update(v);
        boolean hys = pauseHys.update(v);
        if (raw != prevRaw) {
            rawFlips++;
        }
        if (hys != prevHys) {
            hysFlips++;
            if (firstReact < 0 && hys) {
                firstReact = tSim;
            }
        }
        prevRaw = raw;
        prevHys = hys;
    }

    private float fingerVelocity() {
        long tau = (long) (tSim * 1e9);
        if (lastPauseY < 0 || tau <= lastPauseTau) {
            lastPauseY = fingerY;
            lastPauseTau = tau;
            return 0;
        }
        float v = (fingerY - lastPauseY) / ((tau - lastPauseTau) / 1e9f);
        lastPauseY = fingerY;
        lastPauseTau = tau;
        return v;
    }

    /** 收尾：关闭的窗口落地后，真实图标与它的最后一帧落在同一帧上。 */
    private void settleCheck(long tau) {
        for (int i = 0; i < SLOTS; i++) {
            Win w = wins[i];
            if (i == dragWin || !w.active || w.landed || !w.homeTarget) {
                continue;
            }
            if (!w.motion.isSettled(spec)) {
                continue;
            }
            w.landed = true;
            w.p = 1f;
            // 旧表示在新的表示确认上屏之后再移除 —— 但不能只留一帧：那样内容的最后一帧
            // 和桌面图标之间没有任何过渡，看着就是「啪」地消失。这里留 140 ms 让两者交叉。
            w.iconFrom = tau;
            w.flyingUntil = tau + ICON_HANDOFF_NS;
            iconCh.retarget(1.0, tau);
        }
    }

    // ---------------------------------------------------------------- 几何

    private void layoutScene() {
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        full.set(0, insetTop, w, h - insetBottom);
        float margin = w * 0.085f;
        gap = w * 0.045f;
        iconSize = (w - margin * 2 - gap * (cols - 1)) / cols;
        gridLeft = margin;
        // 图标网格从屏幕上部开始。这不只是好看：g 由图标在窗口中的纵向位置决定，
        // 网格越靠上 |g| 越大，关闭时那一侧的行才真的「先收窄」，变形才看得出来。
        gridTop = full.top + full.height() * 0.10f;
        travel = travel();
        if (content != null) {
            content.recycle();
            content = null;
        }
    }

    /** 走完整段手势的手指位移：屏幕高度的 0.62，至少 180dp。 */
    private float travel() {
        return Math.max(m.dpf(180), full.height() * 0.62f);
    }

    private float iconCx(int icon) {
        return gridLeft + (icon % cols) * (iconSize + gap) + iconSize / 2f;
    }

    private float iconCy(int icon) {
        return gridTop + (icon / cols) * (iconSize + gap) + iconSize / 2f;
    }

    private Rect iconRect(int icon) {
        float cx = iconCx(icon);
        float cy = iconCy(icon);
        float r = iconSize / 2f;
        return new Rect(cx - r, cy - r, cx + r, cy + r);
    }

    /**
     * 进度 → 矩形。全屏与图标之间线性插值：中心、宽、高同时到位，
     * 所以 {@code p} 的变化率可以直接换算成窗口在屏幕上的速度。
     */
    private Rect rectFor(int icon, float p, Rect out) {
        WindowPath.rectAt(full, iconRect(icon), p, out);
        return out;
    }

    /** 图 7：桌面缩放尚未归位时给真实图标一个平移 δ，使它落在窗口要落的位置。 */
    private float[] landingDelta(float rx, float ry) {
        float s = (float) displayScale;
        if (s <= 1e-3f || Math.abs(s - 1f) < 1e-4f) {
            return new float[]{0, 0};
        }
        float px = full.centerX();
        float py = full.centerY();
        float k = (1f - s) / s;
        return new float[]{(rx - px) * k, (ry - py) * k};
    }

    // ---------------------------------------------------------------- 尺寸 / 绘制

    /** 由 Activity 把系统栏的高度传进来：状态栏之下才是「手机屏幕」。 */
    void setInsets(float top, float bottom) {
        if (Math.abs(top - insetTop) < 0.5f && Math.abs(bottom - insetBottom) < 0.5f) {
            return;
        }
        insetTop = top;
        insetBottom = bottom;
        layoutScene();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        layoutScene();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        if (full.isEmpty()) {
            layoutScene();
        }
        try {
            drawScene(c, w, h);
        } catch (Throwable t) {
            fail(t);
            c.drawColor(0xFF131317);
            txt.setColor(0xFFFF8A8A);
            txt.setTextSize(m.dpf(13));
            c.drawText("演示页绘制失败：" + failure, m.dpf(16), m.dpf(48), txt);
        }
    }

    private void drawScene(Canvas c, int w, int h) {
        float scale = (float) displayScale;
        float blur = (float) blurCh.value();

        // 壁纸铺满整屏（含状态栏后面），桌面内容按缩放走形变。
        drawWallpaper(c, w, h);
        c.save();
        c.translate(full.centerX(), full.centerY());
        c.scale(scale, scale);
        c.translate(-full.centerX(), -full.centerY());
        drawLauncher(c, w, h, blur);
        c.restore();

        for (Win win : wins) {
            if (win.active) {
                drawWindow(c, win);
            }
        }
        drawHomeBar(c);
        if (fingerDown) {
            fill.setShader(null);
            fill.setColor(0x28FFFFFF);
            c.drawCircle(fingerX, fingerY, m.dpf(19), fill);
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(235);
            c.drawCircle(fingerX, fingerY, m.dpf(9.5f), fill);
            fill.setAlpha(255);
        }
        drawHud(c, w, h);
    }

    /** 底部小白条：手势提示，也是「这一屏可以上滑回家」的唯一可见线索。 */
    private void drawHomeBar(Canvas c) {
        float bw = Math.min(getWidth() * 0.34f, m.dpf(132));
        float bh = Math.max(m.dpf(4.2f), getHeight() * 0.004f);
        float by = full.bottom - bh - Math.max(m.dpf(4), insetBottom * 0.35f);
        float cy = by + bh / 2f;
        boolean overLight = false;
        for (Win win : wins) {
            if (!win.active || win.landed) {
                continue;
            }
            Rect r = win.motion.rect;
            if (r.left <= getWidth() / 2f && r.right >= getWidth() / 2f
                    && r.bottom >= cy && r.top <= cy) {
                overLight = true;
            }
        }
        fill.setShader(null);
        fill.setColor(overLight ? 0xFF2A2E38 : 0xFFFFFFFF);
        fill.setAlpha(overLight ? 120 : 200);
        tmp.set(getWidth() / 2f - bw / 2f, by, getWidth() / 2f + bw / 2f, by + bh);
        c.drawRoundRect(tmp, bh / 2f, bh / 2f, fill);
        fill.setAlpha(255);
    }

    /** 桌面层：模糊 → 内容。降分辨率再放大是一次盒式模糊，任何画布都能用。 */
    private void drawLauncher(Canvas c, int w, int h, float blur) {
        if (blur < 0.6f) {
            drawIcons(c, w, h);
            return;
        }
        float k = Math.max(2f, blur * 0.55f);
        int bw = Math.max(4, (int) (w / k));
        int bh = Math.max(4, (int) (h / k));
        if (blurBuf == null || blurBuf.getWidth() != bw || blurBuf.getHeight() != bh) {
            if (blurBuf != null) {
                blurBuf.recycle();
            }
            try {
                blurBuf = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                blurCanvas = new Canvas(blurBuf);
            } catch (Throwable t) {
                blurBuf = null;
                blurCanvas = null;
                HLog.w("模糊缓冲建不起来，直出：" + t);
                drawIcons(c, w, h);
                return;
            }
        }
        blurCanvas.save();
        blurCanvas.scale(bw / (float) w, bh / (float) h);
        blurCanvas.drawColor(0, PorterDuff.Mode.CLEAR);
        // 壁纸与图标一起进模糊缓冲：文章里「背景的模糊」是桌面这一层整体糊掉，
        // 只糊图标会让远山保持清晰，看着不像同一层。
        drawWallpaper(blurCanvas, w, h);
        drawIcons(blurCanvas, w, h);
        blurCanvas.restore();
        bmpPaint.setAlpha((int) Math.min(255, 255 - blur * 2.0f));
        srcI.set(0, 0, bw, bh);
        dstI.set(0, 0, w, h);
        c.drawBitmap(blurBuf, srcI, dstI, bmpPaint);
        bmpPaint.setAlpha(255);
    }

    /** 壁纸：黄昏的山与湖（文章用的是 CC0 的《Mountain Lake Dusk》，这里按同样的明暗关系画）。 */
    private void drawWallpaper(Canvas c, int w, int h) {
        fill.setShader(new LinearGradient(0, 0, 0, h,
                new int[]{0xFF1A2336, 0xFF2F3550, 0xFF5D5266, 0xFF3A2C38, 0xFF191A22},
                new float[]{0f, 0.34f, 0.62f, 0.82f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(-w, -h, w * 2f, h * 2f, fill);
        fill.setShader(null);

        float sunX = w * 0.68f;
        float sunY = h * 0.60f;
        fill.setShader(new RadialGradient(sunX, sunY, w * 0.42f,
                new int[]{0x66FFC98A, 0x22FFB273, 0x00000000},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(sunX, sunY, w * 0.42f, fill);
        fill.setShader(null);
        fill.setColor(0xFFFFD3A0);
        fill.setAlpha(210);
        c.drawCircle(sunX, sunY, w * 0.052f, fill);
        fill.setAlpha(255);

        ridge(c, w, h, 0.70f, 0.055f, 0xFF2E3448);
        ridge(c, w, h, 0.755f, 0.075f, 0xFF242A3C);
        ridge(c, w, h, 0.80f, 0.045f, 0xFF1B2030);

        fill.setShader(new LinearGradient(0, h * 0.80f, 0, h,
                new int[]{0xFF232838, 0xFF171A25}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, h * 0.80f, w, h, fill);
        fill.setShader(null);
        fill.setColor(0x33FFCB96);
        for (int i = 0; i < 5; i++) {
            float y = h * (0.83f + i * 0.033f);
            float half = w * (0.16f - i * 0.021f);
            c.drawRect(sunX - half, y, sunX + half, y + h * 0.004f, fill);
        }
    }

    private void ridge(Canvas c, int w, int h, float base, float amp, int color) {
        path.reset();
        path.moveTo(-w * 0.1f, base * h);
        path.lineTo(-w * 0.1f, base * h - amp * h * 0.7f);
        path.lineTo(w * 0.10f, base * h - amp * h * 0.2f);
        path.lineTo(w * 0.28f, base * h - amp * h * 1.35f);
        path.lineTo(w * 0.42f, base * h - amp * h * 0.55f);
        path.lineTo(w * 0.58f, base * h - amp * h * 1.0f);
        path.lineTo(w * 0.76f, base * h - amp * h * 0.35f);
        path.lineTo(w * 0.92f, base * h - amp * h * 0.85f);
        path.lineTo(w * 1.1f, base * h - amp * h * 0.25f);
        path.lineTo(w * 1.1f, h);
        path.lineTo(-w * 0.1f, h);
        path.close();
        fill.setShader(null);
        fill.setColor(color);
        c.drawPath(path, fill);
    }

    /** 桌面：图标网格 + 底部 dock。 */
    private void drawIcons(Canvas c, int w, int h) {
        long tau = (long) (tSim * 1e9);
        float base = (float) iconCh.value();
        int total = cols * iconRows;
        for (int i = 0; i < total; i++) {
            float alpha = base;
            float ax = iconCx(i);
            float ay = iconCy(i);
            for (Win win : wins) {
                if (!win.active || win.icon != i) {
                    continue;
                }
                if (win.landed) {
                    // 平滑淡入：tau 到点就直接置 1 会在落地那一帧闪一下（见 settleCheck）。
                    alpha = base * fadeIn((tau - win.iconFrom) / (float) ICON_HANDOFF_NS);
                    float[] d = landingDelta(ax, ay);
                    ax += d[0];
                    ay += d[1];
                } else {
                    // 还在窗口里飞，桌面上不该有它
                    alpha = 0f;
                }
            }
            if (alpha <= 0.01f) {
                continue;
            }
            drawIcon(c, i, ax, ay, iconSize * 0.40f, alpha, true);
        }
        drawDock(c, w, h, base);
    }

    private void drawDock(Canvas c, int w, int h, float alpha) {
        if (alpha <= 0.01f) {
            return;
        }
        float dockH = iconSize * 0.92f;
        float left = w * 0.06f;
        float right = w * 0.94f;
        float top = full.bottom - dockH - h * 0.03f;
        fill.setShader(null);
        fill.setColor(0x33FFFFFF);
        fill.setAlpha((int) (alpha * 255));
        tmp.set(left, top, right, top + dockH);
        c.drawRoundRect(tmp, dockH * 0.42f, dockH * 0.42f, fill);
        fill.setAlpha(255);
        for (int i = 0; i < 4; i++) {
            float cx = left + (right - left) * (0.16f + 0.226f * i);
            drawIcon(c, 12 + i, cx, top + dockH * 0.5f, iconSize * 0.34f, alpha, false);
        }
    }

    /** 一个图标：圆角方块 + 一个几何字形 +（桌面上）下面一条标签。 */
    private void drawIcon(Canvas c, int index, float cx, float cy, float r, float alpha,
                          boolean withLabel) {
        fill.setShader(null);
        fill.setColor(ICON_COLORS[index % ICON_COLORS.length]);
        fill.setAlpha((int) (255 * alpha));
        tmp.set(cx - r, cy - r, cx + r, cy + r);
        c.drawRoundRect(tmp, r * 0.30f, r * 0.30f, fill);

        fill.setColor(0xE6FFFFFF);
        fill.setAlpha((int) (225 * alpha));
        switch (index % 4) {
            case 0:
                c.drawCircle(cx, cy, r * 0.40f, fill);
                break;
            case 1:
                tmp.set(cx - r * 0.42f, cy - r * 0.36f, cx + r * 0.42f, cy + r * 0.08f);
                c.drawRoundRect(tmp, r * 0.10f, r * 0.10f, fill);
                c.drawCircle(cx + r * 0.1f, cy + r * 0.34f, r * 0.16f, fill);
                break;
            case 2:
                path.reset();
                path.moveTo(cx, cy - r * 0.42f);
                path.lineTo(cx + r * 0.44f, cy + r * 0.34f);
                path.lineTo(cx - r * 0.44f, cy + r * 0.34f);
                path.close();
                c.drawPath(path, fill);
                break;
            default:
                tmp.set(cx - r * 0.42f, cy - r * 0.30f, cx + r * 0.42f, cy + r * 0.30f);
                stroke.setShader(null);
                stroke.setColor(0xE6FFFFFF);
                stroke.setAlpha((int) (225 * alpha));
                stroke.setStrokeWidth(Math.max(1.5f, r * 0.16f));
                c.drawRoundRect(tmp, r * 0.30f, r * 0.30f, stroke);
                break;
        }

        fill.setColor(0x59FFFFFF);
        fill.setAlpha((int) (95 * alpha));
        if (withLabel) {
            tmp.set(cx - r * 0.62f, cy + r * 1.16f, cx + r * 0.62f, cy + r * 1.16f + r * 0.20f);
            c.drawRoundRect(tmp, r * 0.1f, r * 0.1f, fill);
        }
        fill.setAlpha(255);
    }

    /**
     * 画一个窗口。变形不是「每行一个矩形」，而是把整块内容按两行模型的映射掰弯：
     * 顶点来自 {@link GenieMesh}，内容是 {@link #ensureContent()} 里烘焙好的位图。
     */
    private void drawWindow(Canvas c, Win win) {
        WindowMotion motion = win.motion;
        Rect r = motion.rect;
        if (r.isEmpty() || r.width() < 1.5f || r.height() < 1.5f) {
            return;
        }
        long tau = (long) (tSim * 1e9);
        if (win.landed && tau >= win.flyingUntil) {
            return;
        }

        // 进度：飞行/拖动时由宽度反推，落地就是 1。内容不透明度与圆角都由它推出来 ——
        // 这样「收进图标」是一个连续的形变，而不是到点消失（见 WindowsPath 的曲线）。
        float p = win.landed ? 1f : GestureProgress.clamp01(win.p);
        int alpha = Math.round(255f * WindowPath.contentAlpha(p));
        float radius = WindowPath.cornerRadius(fullCorner(), iconCorner(), p);

        float[] shape = motion.genieShape();
        int n = GenieMesh.verts(mesh, r.left, r.top, r.width(), r.height(),
                shape[0], shape[2], shape[1], shape[3], motion.genieSign, MESH_COLS, MESH_ROWS);

        ensureContent();
        boolean warped = false;
        if (alpha > 2 && n > 0 && content != null && !content.isRecycled()) {
            // 位图网格是直角矩形的：内容收小之后如果还带着直角，和圆角图标接不上，
            // 所以先裁一块圆角再画。裁剪失败就退回不裁（宁可直角，也别整帧不画）。
            c.save();
            c.clipPath(roundClip(r, radius), Region.Op.INTERSECT);
            bmpPaint.setAlpha(alpha);
            try {
                c.drawBitmapMesh(content, MESH_COLS, MESH_ROWS, mesh, 0, null, 0, bmpPaint);
                warped = true;
            } catch (Throwable t) {
                HLog.v("drawBitmapMesh 不可用，退回矩形：" + t);
            }
            bmpPaint.setAlpha(255);
            c.restore();
        }
        if (!warped && alpha > 2) {
            fill.setShader(null);
            fill.setColor(0xFFF3F6FC);
            fill.setAlpha(alpha);
            tmp.set(r.left, r.top, r.right, r.bottom);
            c.drawRoundRect(tmp, radius, radius, fill);
            fill.setAlpha(255);
        }

        // 图标接管：窗口收得差不多时，图标在窗口里淡入，与内容的淡出重叠。
        // 尺寸按窗口边长等比缩，落地那一帧正好等于桌面图标的半径 —— 交接不跳。
        float iconA = WindowPath.iconAlpha(p);
        if (iconA > 0.01f) {
            drawIcon(c, win.icon, r.centerX(), r.centerY(),
                    Math.min(r.width(), r.height()) * 0.40f, iconA, false);
        }

        if (showRows) {
            drawRows(c, motion, r);
        }
    }

    /** 全屏状态的圆角：跟系统窗口一致，别做成「带小圆角的方块」。 */
    private float fullCorner() {
        return m.dpf(26);
    }

    /** 图标状态的圆角：和 {@link #drawIcon} 里 {@code r * 0.30} 对齐（r = iconSize * 0.40）。 */
    private float iconCorner() {
        return iconSize * 0.12f;
    }

    private Path roundClip(Rect r, float radius) {
        clipPath.reset();
        clipPath.addRoundRect(r.left, r.top, r.right, r.bottom, radius, radius,
                Path.Direction.CW);
        return clipPath;
    }

    /** 「显示每一条」：拟合后的形状边界（红）与 24 行物理网格的分界（黄，仅诊断）。 */
    private void drawRows(Canvas c, WindowMotion motion, Rect r) {
        float[] shape = motion.genieShape();
        int n = GenieMesh.outline(outline, r.left, r.top, r.width(), r.height(),
                shape[0], shape[2], shape[1], shape[3], motion.genieSign, MESH_ROWS);
        stroke.setShader(null);
        if (n > 0) {
            path.reset();
            for (int j = 0; j <= MESH_ROWS; j++) {
                float x = outline[j * 4];
                float y = outline[j * 4 + 1];
                if (j == 0) {
                    path.moveTo(x, y);
                } else {
                    path.lineTo(x, y);
                }
            }
            for (int j = MESH_ROWS; j >= 0; j--) {
                path.lineTo(outline[j * 4 + 2], outline[j * 4 + 3]);
            }
            path.close();
            stroke.setColor(0x99FF6B6B);
            stroke.setStrokeWidth(Math.max(1f, m.dpf(0.9f)));
            c.drawPath(path, stroke);
        }

        motion.rowGeometry(geo);
        stroke.setColor(0x55FFD166);
        stroke.setStrokeWidth(Math.max(0.8f, m.dpf(0.7f)));
        for (int i = 0; i < ROWS; i++) {
            float cx = geo[i * 3];
            float halfW = geo[i * 3 + 1] / 2f;
            float y = i == 0 ? r.top : geo[i * 3 + 2];
            if (!finite(cx - halfW, y, cx + halfW, y)) {
                continue;
            }
            c.drawLine(cx - halfW, y, cx + halfW, y, stroke);
        }
    }

    /** 窗口内容：只画一次，之后每帧只做变形。 */
    private void ensureContent() {
        int w = (int) full.width();
        int h = (int) full.height();
        if (w <= 1 || h <= 1) {
            return;
        }
        float k = Math.min(1f, 760f / w);
        int cw = Math.max(2, Math.round(w * k));
        int ch = Math.max(2, Math.round(h * k));
        if (content != null && content.getWidth() == cw && content.getHeight() == ch) {
            return;
        }
        Bitmap b = null;
        try {
            b = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
            drawContent(new Canvas(b), cw, ch);
        } catch (Throwable t) {
            HLog.w("内容位图建不起来（窗口退化为纯色）：" + t);
            if (b != null) {
                b.recycle();
            }
            b = null;
        }
        if (content != null && content != b) {
            content.recycle();
        }
        content = b;
    }

    /** 一个像样的应用窗口：标题、一张大图、两张卡片、三条列表、底部按钮。 */
    private void drawContent(Canvas c, float w, float h) {
        fill.setShader(new LinearGradient(0, 0, 0, h, 0xFFFCFDFF, 0xFFEDF1F8,
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, fill);
        fill.setShader(null);

        txt.setShader(null);
        txt.setColor(0xFF1A1C22);
        txt.setTextSize(h * 0.026f);
        txt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        c.drawText("9:41", w * 0.070f, h * 0.050f, txt);
        txt.setTypeface(android.graphics.Typeface.DEFAULT);
        fill.setColor(0xFF1A1C22);
        float sx = w * 0.86f;
        for (int i = 0; i < 3; i++) {
            tmp.set(sx + i * w * 0.030f, h * 0.036f, sx + i * w * 0.030f + w * 0.020f,
                    h * 0.050f);
            c.drawRoundRect(tmp, w * 0.006f, w * 0.006f, fill);
        }

        txt.setColor(0xFF12151B);
        txt.setTextSize(h * 0.050f);
        txt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        c.drawText("今天", w * 0.070f, h * 0.130f, txt);
        txt.setTypeface(android.graphics.Typeface.DEFAULT);
        fill.setColor(0xFFCBD3E1);
        tmp.set(w * 0.070f, h * 0.147f, w * 0.400f, h * 0.147f + h * 0.012f);
        c.drawRoundRect(tmp, h * 0.006f, h * 0.006f, fill);

        tmp.set(w * 0.055f, h * 0.175f, w * 0.945f, h * 0.470f);
        fill.setShader(new LinearGradient(0, h * 0.175f, 0, h * 0.470f,
                new int[]{0xFF2B3550, 0xFF6A5A6E, 0xFFE0A578, 0xFF3A2E3A},
                new float[]{0f, 0.45f, 0.78f, 1f}, Shader.TileMode.CLAMP));
        c.drawRoundRect(tmp, w * 0.030f, w * 0.030f, fill);
        fill.setShader(null);
        fill.setColor(0xFFFFD9AE);
        c.drawCircle(w * 0.66f, h * 0.395f, w * 0.048f, fill);
        path.reset();
        path.moveTo(w * 0.055f, h * 0.470f);
        path.lineTo(w * 0.055f, h * 0.430f);
        path.lineTo(w * 0.24f, h * 0.395f);
        path.lineTo(w * 0.40f, h * 0.440f);
        path.lineTo(w * 0.58f, h * 0.405f);
        path.lineTo(w * 0.76f, h * 0.445f);
        path.lineTo(w * 0.945f, h * 0.415f);
        path.lineTo(w * 0.945f, h * 0.470f);
        path.close();
        fill.setColor(0xFF1F2432);
        c.drawPath(path, fill);

        card(c, w * 0.055f, h * 0.495f, w * 0.485f, h * 0.600f, 0xFFE8EEFA);
        card(c, w * 0.515f, h * 0.495f, w * 0.945f, h * 0.600f, 0xFFE9F4EC);
        fill.setColor(0xFF4E6FBF);
        c.drawCircle(w * 0.115f, h * 0.535f, w * 0.024f, fill);
        fill.setColor(0xFF3E8A63);
        c.drawCircle(w * 0.575f, h * 0.535f, w * 0.024f, fill);
        fill.setColor(0xFFB9C4D8);
        tmp.set(w * 0.155f, h * 0.527f, w * 0.400f, h * 0.535f);
        c.drawRoundRect(tmp, h * 0.004f, h * 0.004f, fill);
        tmp.set(w * 0.615f, h * 0.527f, w * 0.860f, h * 0.535f);
        c.drawRoundRect(tmp, h * 0.004f, h * 0.004f, fill);

        for (int i = 0; i < 3; i++) {
            float y = h * (0.645f + i * 0.085f);
            fill.setColor(0xFFDCE3EF);
            c.drawCircle(w * 0.095f, y + h * 0.022f, w * 0.028f, fill);
            fill.setColor(0xFFAEB9CD);
            tmp.set(w * 0.145f, y + h * 0.008f, w * (0.62f - i * 0.06f), y + h * 0.018f);
            c.drawRoundRect(tmp, h * 0.005f, h * 0.005f, fill);
            tmp.set(w * 0.145f, y + h * 0.026f, w * (0.50f + i * 0.05f), y + h * 0.034f);
            c.drawRoundRect(tmp, h * 0.004f, h * 0.004f, fill);
        }

        tmp.set(w * 0.30f, h * 0.885f, w * 0.70f, h * 0.935f);
        fill.setColor(0xFF2B3550);
        c.drawRoundRect(tmp, h * 0.025f, h * 0.025f, fill);
        fill.setColor(0xCCFFFFFF);
        tmp.set(w * 0.44f, h * 0.906f, w * 0.56f, h * 0.914f);
        c.drawRoundRect(tmp, h * 0.004f, h * 0.004f, fill);

        // 圆角不烘在这里：它要随窗口收缩从全屏圆角过渡到图标圆角（见 drawWindow 的
        // WindowPath.cornerRadius）。烘进位图就等于按位图宽度定死，落地时和图标接不上。
        txt.setTypeface(android.graphics.Typeface.DEFAULT);
    }

    private void card(Canvas c, float l, float t, float r, float b, int color) {
        fill.setShader(null);
        fill.setColor(color);
        tmp.set(l, t, r, b);
        c.drawRoundRect(tmp, (r - l) * 0.10f, (r - l) * 0.10f, fill);
    }

    private static boolean finite(float... v) {
        for (float x : v) {
            if (Float.isNaN(x) || Float.isInfinite(x)) {
                return false;
            }
        }
        return true;
    }

    /** 顶部一条说明 + 数字。演示是诊断工具，数字要能读，但别压住画面。 */
    private void drawHud(Canvas c, int w, int h) {
        float pad = m.dpf(14);
        float top = full.top + m.dpf(12);
        String note = manual
                ? (scene != null && scene.note != null ? scene.note : "")
                : (sceneIndex >= 0 && sceneIndex < NOTES.length ? NOTES[sceneIndex] : "");
        txt.setTextSize(m.dpf(11.5f));
        float boxW = Math.min(w - pad * 2, m.dpf(330));
        int lines = note.length() > 26 ? 2 : 1;
        float boxH = m.dpf(18) + lines * m.dpf(15);
        fill.setShader(null);
        fill.setColor(0xCC1A1C22);
        tmp.set(pad, top, pad + boxW, top + boxH);
        c.drawRoundRect(tmp, m.dpf(12), m.dpf(12), fill);

        txt.setColor(0xFFE8EBF0);
        drawWrapped(c, note, pad + m.dpf(11), top + m.dpf(15), boxW - m.dpf(22), m.dpf(15), 2);

        txt.setColor(0xFF9AA3B2);
        txt.setTextSize(m.dpf(10f));
        int opening = 0;
        int closing = 0;
        for (Win win : wins) {
            if (win.active && !win.landed) {
                if (win.homeTarget) {
                    closing++;
                } else {
                    opening++;
                }
            }
        }
        String line = String.format(java.util.Locale.US,
                "翻转 %d/%d · 打断 %d · 飞行 %d 开 %d 关 · 桌面 %.2f",
                rawFlips, hysFlips, interrupts, opening, closing, displayScale);
        c.drawText(line, pad + m.dpf(11), top + boxH + m.dpf(13), txt);

        if (failure != null) {
            txt.setColor(0xFFFF8A8A);
            txt.setTextSize(m.dpf(11));
            c.drawText("运行期异常（点任意情境重试）：" + failure, pad,
                    top + boxH + m.dpf(30), txt);
        }
    }

    private void drawWrapped(Canvas c, String s, float x, float y, float maxW, float lh,
                             int maxLines) {
        if (s == null || s.length() == 0) {
            return;
        }
        int start = 0;
        int line = 0;
        while (start < s.length() && line < maxLines) {
            int end = s.length();
            while (end > start && txt.measureText(s, start, end) > maxW) {
                end--;
            }
            c.drawText(s, start, end, x, y + line * lh, txt);
            start = end;
            while (start < s.length() && s.charAt(start) == ' ') {
                start++;
            }
            line++;
        }
    }

    // ---------------------------------------------------------------- 情境

    private Scene build(int index) {
        Scene s = new Scene();
        s.icon = 2;
        switch (index) {
            case 0: {
                s.keys.add(new Key(0.20f, TAP, 2, 0f));
                s.keys.add(new Key(1.45f, DOWN, 2, 0f));
                s.keys.add(new Key(2.55f, DRAG, 2, 0.52f));
                // 手指停住：原始判定会在这儿反复翻转，滞回不会
                s.keys.add(new Key(2.95f, DRAG, 2, 0.54f));
                s.keys.add(new Key(3.75f, DRAG, 2, 0.92f));
                s.keys.add(new Key(3.82f, UP, 2, 0f));
                break;
            }
            case 1: {
                s.keys.add(new Key(0.20f, TAP, 2, 0f));
                s.keys.add(new Key(1.30f, DOWN, 2, 0f));
                s.keys.add(new Key(1.44f, DRAG, 2, 0.34f));
                s.keys.add(new Key(1.46f, UP, 2, 0f));
                break;
            }
            case 2: {
                s.keys.add(new Key(0.20f, TAP, 2, 0f));
                s.keys.add(new Key(1.20f, DOWN, 2, 0f));
                s.keys.add(new Key(1.95f, DRAG, 2, 0.56f));
                s.keys.add(new Key(2.55f, DRAG, 2, 0.50f));
                s.keys.add(new Key(2.60f, UP, 2, 0f));
                break;
            }
            case 3: {
                s.keys.add(new Key(0.20f, TAP, 2, 0f));
                s.keys.add(new Key(1.20f, DOWN, 2, 0f));
                s.keys.add(new Key(1.40f, DRAG, 2, 0.30f));
                s.keys.add(new Key(1.42f, UP, 2, 0f));
                s.keys.add(new Key(1.72f, TAP, 2, 0f));
                break;
            }
            case 4: {
                s.keys.add(new Key(0.20f, TAP, 2, 0f));
                // 打开还没结束就按住它：从当下这一帧开始接管
                s.keys.add(new Key(0.40f, DOWN, 2, 0f));
                s.keys.add(new Key(1.10f, DRAG, 2, 0.95f));
                s.keys.add(new Key(1.16f, UP, 2, 0f));
                break;
            }
            case 5: {
                s.keys.add(new Key(0.20f, TAP, 2, 0f));
                s.keys.add(new Key(0.95f, DOWN, 2, 0f));
                s.keys.add(new Key(1.20f, DRAG, 2, 0.62f));
                s.keys.add(new Key(1.22f, UP, 2, 0f));
                // 上一个还在落地，另一个已经打开
                s.keys.add(new Key(1.42f, TAP, 9, 0f));
                break;
            }
            case 6: {
                s.keys.add(new Key(0.10f, TAP, 2, 0f));
                s.keys.add(new Key(0.34f, TAP, 9, 0f));
                s.keys.add(new Key(0.50f, TAP, 1, 0f));
                s.keys.add(new Key(0.62f, DOWN, 1, 0f));
                s.keys.add(new Key(0.74f, DRAG, 1, 0.55f));
                s.keys.add(new Key(0.76f, UP, 1, 0f));
                s.keys.add(new Key(0.88f, TAP, 9, 0f));
                s.keys.add(new Key(1.02f, TAP, 2, 0f));
                s.keys.add(new Key(1.16f, DOWN, 2, 0f));
                s.keys.add(new Key(1.34f, DRAG, 2, 0.72f));
                s.keys.add(new Key(1.38f, UP, 2, 0f));
                s.keys.add(new Key(1.54f, TAP, 9, 0f));
                break;
            }
            default: {
                s.icon = 3;
                s.keys.add(new Key(0.25f, TAP, 3, 0f));
                s.keys.add(new Key(2.40f, TAP, 3, 0f));
                break;
            }
        }
        return s;
    }

    // ---------------------------------------------------------------- 小工具

    private static float lerp(float a, float b, float f) {
        return a + (b - a) * f;
    }

    /**
     * 脚本的手：匀速位移。
     *
     * <p>不用 smoothstep —— 它的末端导数为 0，而「快速上甩」要的正是松手那一刻的最大速度；
     * 用缓动会把每一次甩动都算成「慢慢放下」，落点判定整条路径都是错的。
     */
    /** 0…1 的平滑过渡；夹到区间，避免落后/超前的一帧算出负值或大于 1。 */
    private static float fadeIn(float t) {
        return ease(GestureProgress.clamp01(t));
    }

    private static float ease(float f) {
        return f;
    }
}
