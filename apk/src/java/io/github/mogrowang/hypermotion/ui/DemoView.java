package io.github.mogrowang.hypermotion.ui;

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
import android.graphics.Shader;
import android.view.Choreographer;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

import io.github.mogrowang.hypermotion.core.Arbiter;
import io.github.mogrowang.hypermotion.core.Channel;
import io.github.mogrowang.hypermotion.core.Facts;
import io.github.mogrowang.hypermotion.core.Genie;
import io.github.mogrowang.hypermotion.core.GenieMesh;
import io.github.mogrowang.hypermotion.core.GestureProgress;
import io.github.mogrowang.hypermotion.core.Hysteresis;
import io.github.mogrowang.hypermotion.core.MotionSpec;
import io.github.mogrowang.hypermotion.core.Rect;
import io.github.mogrowang.hypermotion.core.VelocityFit;
import io.github.mogrowang.hypermotion.core.WindowMotion;
import io.github.mogrowang.hypermotion.rt.HLog;

/**
 * 演示的场景与绘制。
 *
 * <p>手指是脚本模拟的白点（和文章一样：真实触摸的采样点太少，速度不可控）。窗口由
 * {@link WindowMotion} 驱动：拖动时它跟随手指给出的位置，松手时把<b>窗口在屏幕上的</b>速度
 * （不是手指的速度）交给弹簧。
 *
 * <p>桌面的缩放、背景的模糊、图标的不透明度各是一个 {@link Channel}，目标由一张
 * {@link Arbiter} 规则表给出 —— 和注入到桌面进程里的那份是同一套结构。
 *
 * <h3>变形怎么画</h3>
 * 合成器里是逐像素的着色器（见 {@link Genie} 的注释），桌面应用没有这个能力。这里把同一套
 * 映射换个写法：窗口内容只画一次成位图，之后每帧只算一块 {@code drawBitmapMesh} 的顶点
 * （{@link GenieMesh}）。行宽与行中心在行内是线性的，所以加密顶点就够了，物理模型仍然是
 * 每行一根弹簧。1.5.0 之前是「每行画一个自己的矩形 + 每行一条独立渐变」，行与行之间台阶外露、
 * 内容也被切成 24 条 —— 那就是「画面错位」的来源。
 */
public final class DemoView extends View implements Choreographer.FrameCallback {

    static final String[] NAMES = {
            "打开，再慢慢上滑回家",
            "快速上甩",
            "拖到一半又放回去",
            "飞回途中点一下掉头",
            "刚点开就上滑",
            "一个在落地，另一个在打开",
            "Chaos：超高速连续操作",
            "只打开",
    };

    private static final String[] NOTES = {
            "窗口始终跟着手指；松手时把速度交给弹簧，落回它的图标上。",
            "同样的手势、不同的速度：落点相同，末段速度不同。",
            "拖到中途松手，目标改回桌面 —— 只是一次重定目标。",
            "飞行途中再次点开同一个图标，窗口在任意一帧掉头，不先停住。",
            "打开的动画尚未结束，新的手势已经开始；速度从旧控制方接过来。",
            "两段飞行同时进行，各自的记录互不影响，桌面不会被反复放大缩小。",
            "间隔短于动画时长的一串操作，全部由同一组规则驱动。",
            "只看打开：从图标长出整个窗口，24 行各自到位。",
    };

    /** 网格行数。文章图 1 的复刻用 24 行。 */
    private static final int ROWS = 24;

    /**
     * 绘制用的顶点密度。物理模型 24 行、着色器只吃两行，画的时候按 48 行加密 ——
     * 行与行之间不再有台阶，而参数仍然只有四个。
     */
    private static final int MESH_ROWS = 48;
    private static final int MESH_COLS = 6;

    private static final int TAP = 0;
    private static final int DOWN = 1;
    private static final int DRAG = 2;
    private static final int UP = 3;

    private static final class Key {
        final float at;
        final int kind;
        final int icon;

        Key(float at, int kind, int icon) {
            this.at = at;
            this.kind = kind;
            this.icon = icon;
        }
    }

    private static final class Scene {
        final List<Key> keys = new ArrayList<Key>();
        int icon;
    }

    private static final class Win {
        final WindowMotion motion = new WindowMotion(ROWS);
        int icon;
        boolean active;
        boolean opening;
        boolean closed;
        long flyingUntil;
        long iconFrom;
        final VelocityFit fitCy = new VelocityFit();
        final VelocityFit fitW = new VelocityFit();
        long lastTau;
        float g;
        /** 抓住这一帧时窗口的进度与手指位置：拖动从这里接着算，窗口不会在手里跳一下。 */
        float grabP;
        float grabY;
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
    private final List<Win> wins = new ArrayList<Win>();

    // ---- 场景
    private final Rect full = new Rect();
    private final RectF tmp = new RectF();
    private final RectF tmp2 = new RectF();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] geo = new float[ROWS * 3];

    // ---- 变形绘制：内容位图 + 每帧重算的顶点
    private Bitmap content;
    private Bitmap blurBuf;
    private final android.graphics.Rect srcI = new android.graphics.Rect();
    private final android.graphics.Rect dstI = new android.graphics.Rect();
    private Canvas blurCanvas;
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final float[] mesh = new float[(MESH_ROWS + 1) * (MESH_COLS + 1) * 2];
    private final float[] outline = new float[(MESH_ROWS + 1) * 4];
    private final Path path = new Path();

    /** 图标的配色：每个图标一个色相，变形时靠它看出「哪一块在动」。 */
    private static final int[] ICON_COLORS = {
            0xFF5B8DEF, 0xFF3FBFA0, 0xFFE8A33D, 0xFFD96E7E,
            0xFF8C7BE0, 0xFF4FA8C7, 0xFFE0745F, 0xFF6FBF73,
            0xFFB07BD6, 0xFF4C74C9, 0xFFD9A03C, 0xFF58A88F,
            0xFFC96B8E, 0xFF7C8CD9, 0xFF62A85C, 0xFFD18A4E,
            0xFF8E9BB3, 0xFF5F87B8, 0xFFB9756B, 0xFF6C9E8A,
    };

    private final int cols = 4;
    private final int iconRows = 5;
    private float iconSize;
    private float gridLeft;
    private float gridTop;
    private float gap;

    private Scene scene;
    private int sceneIndex;
    private float tSim;
    private int keyIndex;
    private Key cur;

    private float fingerY;
    private float fingerX;
    private boolean fingerDown;
    private float dragStartY;
    private int dragWin = -1;

    private boolean running;
    private boolean slow;
    private boolean showRows;
    private boolean useHysteresis = true;
    private boolean twoWriters;
    private int handoff;

    private int rawFlips;
    private int hysFlips;
    private boolean prevRaw;
    private boolean prevHys;
    private float firstReact = -1f;
    private long lastFrameNanos;
    /** 实际画出来的桌面缩放：双写入者时每帧在两个值之间跳。 */
    private double displayScale = 1.0;
    private long frameCount;

    private final M3 m;
    private float lastFingerY = -1;
    private long lastFingerTau;
    /** 触摸自己的速度采样：和 {@link #velocityOf} 分开，否则两边互相覆写，HUD 与滞回都在抖。 */
    private float lastTouchY;
    private long lastTouchTau;
    /** 运行期出错时的说明；非 null 时循环已停，原因画在屏幕上。 */
    private String failure;
    private boolean scheduled;

    // ---- 1.4.0：自己上手
    /** 手指真的在拖：脚本停掉，窗口由用户驱动。 */
    private boolean manual;
    /** 整体速度倍率（作用在四根 response 上）与跟手强度（交给弹簧的初速度比例）。 */
    private float speed = 1f;
    private float gain = 1f;
    private boolean genieOn = true;
    private float downX;
    private float downY;
    private boolean grabbed;
    private int pendingIcon = -1;
    private float slop;
    /** 飞行途中被抓住的次数 —— 「可打断」这件事的计数。 */
    private int interrupts;
    private double lastFingerV;
    private double lastWindowV;
    /** 切到实操时通知外面（模式按钮要跟着高亮）。 */
    Runnable onManual;

    DemoView(Context c, M3 m) {
        super(c);
        this.m = m;
        params = spec.windowParams();
        slop = m.dpf(8);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(m.dpf(1.2f));
        txt.setColor(0xFFB9BEC6);
        txt.setTextSize(m.dpf(10.5f));

        arbiter.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 10, "打开中",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.windowsOpening > 0;
                    }
                }, new Arbiter.Target() {
                    public double value(Facts f) {
                        return 0.84;
                    }
                }));
        arbiter.add(new Arbiter.Rule(Arbiter.ChannelId.LAUNCHER_SCALE, 20, "手势中",
                new Arbiter.Condition() {
                    public boolean test(Facts f) {
                        return f.gestureActive;
                    }
                }, new Arbiter.Target() {
                    public double value(Facts f) {
                        return 1.0 - 0.16 * f.gestureProgress;
                    }
                }));
        arbiter.fallback(Arbiter.ChannelId.LAUNCHER_SCALE, 1.0);

        play(0);
    }

    // ---------------------------------------------------------------- 对外

    void play(int index) {
        manual = false;
        sceneIndex = index;
        scene = build(index);
        reset();
    }

    /** 自己上手：没有脚本，窗口完全由手指驱动（点图标打开、拖动关闭、飞行途中再抓）。 */
    void playManual() {
        boolean was = manual;
        manual = true;
        sceneIndex = -1;
        scene = new Scene();
        scene.icon = 2;
        reset();
        if (!was && onManual != null) {
            onManual.run();
        }
    }

    private void reset() {
        boolean wasBroken = failure != null;
        tSim = 0;
        keyIndex = 0;
        cur = null;
        failure = null;
        wins.clear();
        for (int i = 0; i < 4; i++) {
            wins.add(new Win());
        }
        fingerDown = false;
        dragWin = -1;
        grabbed = false;
        pendingIcon = -1;
        interrupts = 0;
        lastFingerV = 0;
        lastWindowV = 0;
        rawFlips = 0;
        hysFlips = 0;
        prevRaw = false;
        prevHys = false;
        firstReact = -1f;
        lastFingerY = -1;
        pauseHys.reset(false);
        pauseRaw.reset(false);
        scaleCh.settle(1.0);
        blurCh.settle(0.0);
        iconCh.settle(1.0);
        facts.reset();
        lastFrameNanos = 0;
        invalidate();
        if (wasBroken) {
            // 上一次出错把循环停了；换一个情境就重新跑起来。
            start();
        }
    }

    /** 整体速度：乘在四根 response 上（> 1 更快）。与设置页里的那一项是同一个量。 */
    void setSpeed(float v) {
        speed = v < 0.4f ? 0.4f : (v > 2.5f ? 2.5f : v);
        params = scaledParams();
    }

    /** 跟手强度：松手时交给弹簧的速度占「窗口在屏幕上速度」的比例。 */
    void setGain(float v) {
        gain = v < 0f ? 0f : (v > 2f ? 2f : v);
    }

    void toggleGenie() {
        genieOn = !genieOn;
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

    int interrupts() {
        return interrupts;
    }

    private WindowMotion.Params scaledParams() {
        double k = Math.max(0.2, speed);
        return new WindowMotion.Params(
                new WindowMotion.SpringParams(spec.damping,
                        clampResp(spec.positionResponse / k, 0.08, 1.2)),
                new WindowMotion.SpringParams(spec.damping,
                        clampResp(spec.scaleResponse / k, 0.08, 1.2)),
                new WindowMotion.SpringParams(spec.damping,
                        clampResp(spec.layoutResponse / k, 0.08, 1.4)));
    }

    private static double clampResp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    void toggleSlow() {
        slow = !slow;
    }

    void toggleRows() {
        showRows = !showRows;
    }

    void toggleHysteresis() {
        useHysteresis = !useHysteresis;
    }

    void toggleTwoWriters() {
        twoWriters = !twoWriters;
    }

    void cycleHandoff() {
        handoff = (handoff + 1) % 3;
    }

    String label(String name) {
        if (name.startsWith("慢放")) {
            return slow ? "慢放 ×4（开）" : "慢放 ×4";
        }
        if (name.startsWith("显示")) {
            return showRows ? "显示每一条（开）" : "显示每一条";
        }
        if (name.startsWith("滞回")) {
            return useHysteresis ? "滞回（开）" : "原始判定";
        }
        if (name.startsWith("两个")) {
            return twoWriters ? "两个写入者（开）" : "一个写入者";
        }
        if (name.startsWith("变形")) {
            return genieOn ? "变形（开）" : "变形（关）";
        }
        return "交接：" + (handoff == 0 ? "立刻藏" : handoff == 1 ? "晚一帧" : "同一批");
    }

    void start() {
        running = true;
        if (!scheduled) {
            scheduled = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    void stop() {
        running = false;
        if (scheduled) {
            scheduled = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }
    }

    // ---------------------------------------------------------------- 实操

    /**
     * 手指真的来了。
     *
     * <p>预设情境里的手指是脚本（文章就是这么做的：真实触摸的采样点太少，速度不可控）。
     * 用户一碰就切到实操：脚本停掉，窗口交给手指。两种手势：
     *
     * <ul>
     *   <li><b>点一下图标</b>（按下、抬起、没怎么动）→ 窗口从图标长出来；</li>
     *   <li><b>按住拖动</b> → 窗口跟着手指；松手时把「窗口在屏幕上的速度」交给弹簧。
     *       按在正在飞的窗口上就是<b>打断</b>：它从当前形状直接被抓住，不先停住。</li>
     * </ul>
     */
    @Override
    public boolean onTouchEvent(android.view.MotionEvent e) {
        if (failure != null) {
            return true;
        }
        try {
            // 时间基要跟帧循环同一个：手指按下时 tSim 已经被推进过，不能从 0 重新算，
            // 否则接管的弹簧会以「τ=0」起步，画面上就是先定住再跳一下。
            long tau = (long) (tSim * 1e9);
            float x = e.getX();
            float y = e.getY();
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN: {
                    if (!manual) {
                        // 脚本的手和用户的手不能同时在拖同一个窗口：一碰就接管。
                        // 注意是 enterManual 而不是 playManual —— 后者会清空窗口，
                        // 正在飞的那一段会当场消失（「一碰就闪一下」就是这么来的）。
                        enterManual();
                    }
                    downX = x;
                    downY = y;
                    fingerX = x;
                    fingerY = y;
                    lastTouchY = y;
                    lastTouchTau = tau;
                    grabbed = false;
                    pendingIcon = hitIcon(x, y);
                    int wi = hitWindow(x, y);
                    // 手指压在一个还在飞的窗口上：那是打断（抓住它），不是再打开。
                    // 只有压在「已经落地的窗口」上时才让位给图标 —— 那种窗口本来就该点它自己。
                    if (wi >= 0 && !wins.get(wi).closed) {
                        Win win = wins.get(wi);
                        scene.icon = win.icon;
                        pendingIcon = -1;
                        if (!win.motion.isSettled(spec)) {
                            interrupts++;
                        }
                        beginDrag(tau);
                        grabbed = dragWin >= 0;
                        fingerDown = grabbed;
                        facts.gestureActive = grabbed;
                    }
                    invalidate();
                    return true;
                }
                case android.view.MotionEvent.ACTION_MOVE: {
                    if (!manual) {
                        return true;
                    }
                    fingerX = x;
                    fingerY = y;
                    if (lastTouchTau != 0 && tau > lastTouchTau) {
                        lastFingerV = Math.abs((y - lastTouchY) / ((tau - lastTouchTau) / 1e9f));
                    }
                    lastTouchY = y;
                    lastTouchTau = tau;
                    if (!grabbed) {
                        if (Math.hypot(x - downX, y - downY) < slop) {
                            return true;
                        }
                        if (pendingIcon < 0) {
                            return true;
                        }
                        // 先点开，再把它抓在手里 —— 就是「刚点开就上滑」那条路径。
                        tap(pendingIcon, tau);
                        beginDrag(tau);
                        grabbed = dragWin >= 0;
                        fingerDown = grabbed;
                        facts.gestureActive = grabbed;
                    }
                    if (grabbed) {
                        drag(tau);
                    }
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL: {
                    if (grabbed) {
                        release(tau);
                    } else if (pendingIcon >= 0 && manual
                            && e.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                        // 没怎么动就抬手：一次点击，打开它。
                        tap(pendingIcon, tau);
                    }
                    grabbed = false;
                    pendingIcon = -1;
                    fingerDown = false;
                    lastTouchTau = 0;
                    facts.gestureActive = false;
                    return true;
                }
                default:
                    return true;
            }
        } catch (Throwable t) {
            // 演示页是诊断工具：手势里出的异常同样留在画面上，不闪退。
            fail(t);
            return true;
        }
    }

    /**
     * 从脚本切到实操，<b>但不清空正在飞的窗口</b>。
     *
     * <p>原来这里调 {@code playManual()}，它顺手 {@code reset()} 了场景：手指一落，正在飞的窗口
     * 当场消失、桌面缩放从 0.84 跳回 1.0 —— 一次明显的闪烁，而且「抓住飞行中的窗口」这条
     * 路径永远也走不到（窗口刚被清空）。现在只停脚本，窗口继续飞。
     */
    private void enterManual() {
        if (manual) {
            return;
        }
        manual = true;
        sceneIndex = -1;
        scene = new Scene();
        scene.icon = 2;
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
        invalidate();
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
        for (int i = wins.size() - 1; i >= 0; i--) {
            Win w = wins.get(i);
            if (!w.active || w.closed) {
                continue;
            }
            Rect r = w.motion.rect;
            if (!r.isEmpty() && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                return i;
            }
        }
        return -1;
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
        // 演示页是诊断工具：它自己崩掉就什么都查不了了。异常一律留在画面上，不让它冒到
        // Choreographer 回调之外（那里没人接，直接闪退）。
        try {
            step(dt * (slow ? 0.25f : 1f));
        } catch (Throwable t) {
            fail(t);
        }
        invalidate();
        if (failure == null && running) {
            scheduled = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    /** 出错：停下循环，把原因留在屏幕上。 */
    private void fail(Throwable t) {
        failure = t.getClass().getSimpleName() + ": " + t.getMessage();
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
        for (Win w : wins) {
            if (w.active) {
                w.motion.evaluate(tau, spec);
            }
        }
        updateFacts();
        updateChannels(tau);
        updatePause();
        handoffCheck(tau);
    }

    // ---------------------------------------------------------------- 脚本

    private void runScript(long tau) {
        if (manual) {
            return;
        }
        List<Key> keys = scene.keys;
        while (keyIndex < keys.size() && tSim >= keys.get(keyIndex).at) {
            cur = keys.get(keyIndex);
            handle(cur, tau);
            keyIndex++;
        }
        if (cur != null && (cur.kind == DOWN || cur.kind == DRAG)
                && keyIndex < keys.size() && keys.get(keyIndex).kind == DRAG) {
            Key nxt = keys.get(keyIndex);
            float span = Math.max(1e-4f, nxt.at - cur.at);
            float f = clamp01((tSim - cur.at) / span);
            float from = cur.kind == DOWN ? fy(cur.icon / 100f) : fy(cur.icon / 100f);
            fingerY = lerp(from, fy(nxt.icon / 100f), ease(f));
            fingerDown = true;
            fingerX = iconCx(scene.icon);
            drag(tau);
        }
    }

    private void handle(Key k, long tau) {
        switch (k.kind) {
            case TAP:
                tap(k.icon, tau);
                break;
            case DOWN:
                fingerDown = true;
                dragStartY = fy(k.icon / 100f);
                fingerY = dragStartY;
                fingerX = iconCx(scene.icon);
                facts.gestureActive = true;
                beginDrag(tau);
                break;
            case DRAG:
                fingerDown = true;
                fingerY = fy(k.icon / 100f);
                fingerX = iconCx(scene.icon);
                drag(tau);
                break;
            case UP:
                release(tau);
                break;
            default:
                break;
        }
    }

    private void beginDrag(long tau) {
        int idx = ensureWindow(scene.icon, tau);
        if (idx < 0) {
            dragWin = -1;
            return;
        }
        dragWin = idx;
        Win w = wins.get(idx);
        w.g = genieOn ? (float) Genie.g(iconCy(scene.icon), full) : 0f;
        w.opening = false;
        w.motion.setGenie(w.g, w.motion.rect, tau, params, false);
        // 抓住的地点就是起点：进度按窗口当前的尺寸反推，手指的绝对位置不参与。
        // 否则「在飞行途中按住它」的第一帧会把窗口拽到手指算出来的位置 —— 那一跳就是
        // 「打断时闪一下」。
        w.grabP = progressOf(w.motion.rect, w.icon);
        w.grabY = fingerY;
        w.fitCy.reset();
        w.fitW.reset();
        w.lastTau = tau;
    }

    /** 一个矩形在「全屏 ⇄ 图标」之间的进度：0 是全屏，1 是图标。 */
    private float progressOf(Rect r, int icon) {
        float fullW = full.width();
        float iconW = iconRect(icon).width();
        return clamp01((fullW - r.width()) / Math.max(1f, fullW - iconW));
    }

    /** 拖动：窗口 1:1 跟着手指，并记录它在屏幕上的位置与宽度。 */
    private void drag(long tau) {
        if (dragWin < 0 || dragWin >= wins.size() || !wins.get(dragWin).active) {
            return;
        }
        Win w = wins.get(dragWin);
        float p;
        if (manual) {
            // 实操：从「抓住的那一点」接着算，位移按全屏中心到图标的距离归一。
            // 不用手指的绝对位置 —— 在飞行途中按住窗口时，那会让窗口当场跳一下。
            float travel = Math.max(1f, full.centerY() - iconCy(w.icon));
            p = clamp01(w.grabP + (fingerY - w.grabY) / travel);
        } else {
            float travel = Math.max(1f, dragStartY - iconCy(w.icon));
            p = clamp01((dragStartY - fingerY) / travel);
        }
        facts.gestureProgress = p;
        Rect r = blend(full, iconRect(w.icon), p);
        w.motion.follow(r, tau);
        if (w.lastTau != 0 && tau > w.lastTau) {
            w.fitCy.add(tau, w.motion.rect.centerY());
            w.fitW.add(tau, w.motion.width());
            w.fitCy.trim(tau);
            w.fitW.trim(tau);
        }
        w.lastTau = tau;
    }

    private void release(long tau) {
        fingerDown = false;
        facts.gestureActive = false;
        if (dragWin < 0 || dragWin >= wins.size()) {
            return;
        }
        Win w = wins.get(dragWin);
        dragWin = -1;
        if (!w.active) {
            return;
        }
        // 窗口在屏幕上的速度 —— 不是手指的速度。上滑时窗口随手指缩小并上升，
        // 它在屏幕上的速度明显低于手指；用错了会让它在松手后突然加速。
        double vy = w.fitCy.count() >= 4 ? w.fitCy.quadratic() : w.fitCy.linear();
        double vw = w.fitW.count() >= 4 ? w.fitW.quadratic() : w.fitW.linear();
        lastWindowV = Math.abs(vy);
        float p = GestureProgress.progress(w.motion.rect.centerY(), full.centerY(),
                iconCy(w.icon));
        // 图标在屏幕下半部分时，「往家拖」是往下拖 —— 速度判据要跟着方向走。
        boolean home = GestureProgress.goesHome(p, vy, iconCy(w.icon) > full.centerY());
        Rect to = home ? iconRect(w.icon) : new Rect(full);
        // 跟手强度：交给弹簧的初速度占「窗口在屏幕上速度」的比例。0% 就是系统原来的曲线。
        w.motion.launch(to, 0, vy * gain, vw * gain, tau, params);
        w.opening = !home;
        w.closed = false;
    }

    private void tap(int icon, long tau) {
        int idx = ensureWindow(icon, tau);
        if (idx < 0) {
            return;
        }
        Win w = wins.get(idx);
        scene.icon = icon;
        if (w.active && !w.closed) {
            // 已经在飞（不管上一段是打开还是关闭）：换终点，位置与速度都保留。
            // 1.5.0 这里按 opening 分了支，关闭中的窗口会走 start() —— 它把位置重置回图标，
            // 画面上就是一次明显的跳变（连点两下图标最明显）。
            w.g = genieOn ? (float) Genie.g(iconCy(icon), full) : 0f;
            w.motion.interrupt(full, tau, params, -w.g, true);
            w.opening = true;
            interrupts++;
            return;
        }
        w.active = true;
        w.closed = false;
        w.icon = icon;
        w.g = genieOn ? (float) Genie.g(iconCy(icon), full) : 0f;
        // 打开时慢行贴着图标，符号与关闭时相反
        w.motion.start(iconRect(icon), full, 0, 0, 0, tau, params, -w.g, true, spec);
        // start() 只摆好弹簧，不更新网格缓存；不求值的话第一帧会拿全 0 的 ws/cs/ys
        // 去建渐变色标（退化几何，画出来是一堆零宽的行）。
        w.motion.evaluate(tau, spec);
        w.opening = true;
    }

    private int ensureWindow(int icon, long tau) {
        for (int i = 0; i < wins.size(); i++) {
            Win w = wins.get(i);
            if (w.active && !w.closed && w.icon == icon) {
                return i;
            }
        }
        for (int i = 0; i < wins.size(); i++) {
            Win w = wins.get(i);
            if (!w.active || w.closed) {
                w.active = true;
                w.closed = false;
                w.icon = icon;
                w.opening = false;
                w.motion.start(full, iconRect(icon), 0, 0, 0, tau, params, 0, false, spec);
                w.motion.evaluate(tau, spec);
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- 状态

    private void updateFacts() {
        facts.windowsOpening = 0;
        facts.windowsClosing = 0;
        for (Win w : wins) {
            if (!w.active || w.closed) {
                continue;
            }
            if (w.opening) {
                facts.windowsOpening++;
            } else {
                facts.windowsClosing++;
            }
        }
        if (facts.windowsClosing > 0 && !facts.gestureActive) {
            facts.state = Facts.State.GOING_HOME;
        } else if (facts.windowsOpening > 0) {
            facts.state = Facts.State.APP;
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
        frameCount++;
        if (twoWriters) {
            // 图 6 左：两个写入者每帧都写同一个属性，屏幕显示后写的那个。
            // 这里用「上一段过渡遗留的跟随逻辑」当作第二个写入者。
            double legacy = 0.98 + 0.02 * Math.sin(tSim * 40.0);
            displayScale = (frameCount & 1) == 0 ? scaleCh.value() : legacy;
        } else {
            displayScale = scaleCh.value();
        }

        double blurTarget = Math.max(0, (1.0 - scaleCh.value()) / 0.16 * 28.0);
        blurCh.retarget(blurTarget, tau);
        blurCh.evaluate(tau);

        boolean paused = useHysteresis ? pauseHys.state() : pauseRaw.state();
        iconCh.retarget(paused && facts.gestureActive ? 0.0 : 1.0, tau);
        iconCh.evaluate(tau);
    }

    /** 图 3：逐帧原始判定 vs 滞回，记翻转次数与首次反应时刻。 */
    private void updatePause() {
        if (!facts.gestureActive) {
            return;
        }
        double v = Math.abs(velocityOf(fingerY));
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

    private float velocityOf(float y) {
        long tau = (long) (tSim * 1e9);
        if (lastFingerY < 0 || tau <= lastFingerTau) {
            lastFingerY = y;
            lastFingerTau = tau;
            return 0;
        }
        float v = (y - lastFingerY) / ((tau - lastFingerTau) / 1e9f);
        lastFingerY = y;
        lastFingerTau = tau;
        return v;
    }

    /** 图 11：落地时的图标交接。 */
    private void handoffCheck(long tau) {
        for (Win w : wins) {
            if (!w.active || w.closed || w.opening) {
                continue;
            }
            if (!w.motion.isSettled(spec)) {
                continue;
            }
            w.closed = true;
            long frame = 8_300_000L;
            if (handoff == 0) {
                w.flyingUntil = tau + frame;
                w.iconFrom = tau + frame;
            } else if (handoff == 1) {
                w.flyingUntil = tau + frame;
                w.iconFrom = tau;
            } else {
                w.flyingUntil = tau;
                w.iconFrom = tau;
            }
            // 飞行中的窗口一直留到真实图标出现的那一刻。原来「立刻藏」会让两者之间空一帧，
            // 桌面上就是一次闪缺 —— 图 11 要展示的正是这个，但演示页默认不该闪。
            // 三种模式的差别仍然看得到：真实图标出现的时刻分别是 +1 帧 / 现在 / 现在。
            if (w.flyingUntil < w.iconFrom) {
                w.flyingUntil = w.iconFrom;
            }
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
        full.set(0, 0, w, h);
        float margin = w * 0.085f;
        gap = w * 0.05f;
        iconSize = (w - margin * 2 - gap * (cols - 1)) / cols;
        gridLeft = margin;
        // 图标网格从屏幕上部开始（iOS 的桌面就是这样排的）。这不只是好看：g 由图标在窗口中的
        // 纵向位置决定，网格越靠上 |g| 越大，关闭时那一侧的行才真的「先收窄」，变形才看得出来。
        // 1.4.0 把它放在 0.30h，g 只有 −0.1 左右，画面上几乎是均匀缩小 —— 这正是「看不出变形」
        // 的一半原因（另一半是逐行各画一个矩形，见 drawWindow 的注释）。
        gridTop = h * 0.15f;
    }

    private float fy(float frac) {
        return getHeight() * frac;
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

    private Rect blend(Rect a, Rect b, float p) {
        return new Rect(lerp(a.left, b.left, p), lerp(a.top, b.top, p),
                lerp(a.right, b.right, p), lerp(a.bottom, b.bottom, p));
    }

    /**
     * 图 7：桌面缩放尚未归位时给真实图标一个平移 δ，使它落在窗口要落的位置。
     * δ = (r − P)(S_ref − s)/s，随着 s → S_ref 连续趋于零。
     */
    private float[] landingDelta(float rx, float ry) {
        float s = (float) displayScale;
        if (s <= 1e-3f || Math.abs(s - 1f) < 1e-4f) {
            return new float[]{0, 0};
        }
        float px = getWidth() / 2f;
        float py = getHeight() * 0.5f;
        float k = (1f - s) / s;
        return new float[]{(rx - px) * k, (ry - py) * k};
    }

    // ---------------------------------------------------------------- 绘制

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        layoutScene();
        // 内容位图是按全屏尺寸烘焙的：尺寸一变就得重建，否则那一帧会按旧尺寸拉伸。
        if (content != null) {
            content.recycle();
            content = null;
        }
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
            // 画的时候出错同样不能闪退：把原因写上去，这一帧之后由 fail() 停掉循环。
            fail(t);
            c.drawColor(0xFF131317);
            txt.setColor(0xFFFF8A8A);
            txt.setTextSize(m.dpf(13));
            c.drawText("演示页绘制失败：" + failure, m.dpf(16), m.dpf(40), txt);
        }
    }

    private void drawScene(Canvas c, int w, int h) {
        float scale = (float) displayScale;
        float blur = (float) blurCh.value();

        // 桌面整体按缩放走形变（回到桌面时它跟着窗口一起缩），模糊作用在这个图层上 ——
        // 文章里「背景的模糊半径」是一个可见属性，不是一层灰色遮罩。
        c.save();
        c.translate(w / 2f, h * 0.5f);
        c.scale(scale, scale);
        c.translate(-w / 2f, -h * 0.5f);
        drawLauncher(c, w, h, blur);
        c.restore();

        for (Win win : wins) {
            if (win.active) {
                drawWindow(c, win);
            }
        }
        drawHomeBar(c, w, h);
        if (fingerDown) {
            fill.setShader(null);
            fill.setColor(0x28FFFFFF);
            c.drawCircle(fingerX, fingerY, m.dpf(19), fill);
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(235);
            c.drawCircle(fingerX, fingerY, m.dpf(9.5f), fill);
            fill.setAlpha(255);
        }
        drawHud(c);
    }

    /**
     * 底部小白条：手势提示，也是「这一屏可以上滑回家」的唯一可见线索。
     *
     * <p>它压在所有窗口之上（系统的手势条就是这样），在深色壁纸上偏白、压着浅色窗口时偏灰，
     * 否则白条落在白色窗口上会看不见。窗口还在飞的时候跟着它一起淡，落地后回到常态。
     */
    private void drawHomeBar(Canvas c, int w, int h) {
        float bw = Math.min(w * 0.34f, m.dpf(132));
        float bh = Math.max(m.dpf(4.5f), h * 0.0042f);
        float by = h - bh - Math.max(m.dpf(7), h * 0.009f);
        float cy = by + bh / 2f;
        boolean overLight = false;
        for (Win win : wins) {
            if (!win.active || win.closed) {
                continue;
            }
            Rect r = win.motion.rect;
            if (r.left <= w / 2f && r.right >= w / 2f && r.bottom >= cy && r.top <= cy) {
                overLight = true;
            }
        }
        int alpha = 200;
        for (Win win : wins) {
            if (!win.active || win.closed) {
                continue;
            }
            // 窗口正在收/放的时候它跟着淡一点，别抢正在动的画面
            if (!win.motion.isSettled(spec)) {
                alpha = 150;
            }
        }
        fill.setShader(null);
        fill.setColor(overLight ? 0xFF2A2E38 : 0xFFFFFFFF);
        fill.setAlpha(overLight ? 120 : alpha);
        tmp.set(w / 2f - bw / 2f, by, w / 2f + bw / 2f, by + bh);
        c.drawRoundRect(tmp, bh / 2f, bh / 2f, fill);
        fill.setAlpha(255);
    }

    /**
     * 桌面图层开模糊。
     *
     * <p>没有用 {@code RenderEffect}：它在桌面应用侧要走图层与 {@code RenderNode} 那套，
     * 而这个演示只需要「背景确实糊了」这一个视觉事实。做法是降到 1/k 分辨率再放大回来 ——
     * 双线性放大本身就是一次盒式模糊，半径由 k 控制，任何 API 与画布都能用，代价是一个
     * 几百像素见方的位图。
     */
    private void drawLauncher(Canvas c, int w, int h, float blur) {
        if (blur < 0.6f) {
            drawWallpaper(c, w, h);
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
                drawWallpaper(c, w, h);
                drawIcons(c, w, h);
                return;
            }
        }
        blurCanvas.save();
        blurCanvas.scale(bw / (float) w, bh / (float) h);
        blurCanvas.drawColor(0, PorterDuff.Mode.CLEAR);
        drawWallpaper(blurCanvas, w, h);
        drawIcons(blurCanvas, w, h);
        blurCanvas.restore();
        // 放大回来：FILTER_BITMAP 给出平滑的过渡，比一层灰遮罩接近真模糊得多。
        bmpPaint.setAlpha((int) Math.min(255, 255 - blur * 2.2f));
        srcI.set(0, 0, bw, bh);
        dstI.set(0, 0, w, h);
        c.drawBitmap(blurBuf, srcI, dstI, bmpPaint);
        bmpPaint.setAlpha(255);
    }

    /**
     * 壁纸：黄昏的山与湖（文章用的是 CC0 的《Mountain Lake Dusk》，这里按同样的明暗关系画一张）。
     * 先上后下压暗，右下角留一条暖光，山脊在下三分之一处交叉。
     */
    private void drawWallpaper(Canvas c, int w, int h) {
        fill.setShader(new LinearGradient(0, 0, 0, h,
                new int[]{0xFF1A2336, 0xFF2F3550, 0xFF5D5266, 0xFF3A2C38, 0xFF191A22},
                new float[]{0f, 0.34f, 0.62f, 0.82f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(-w, -h, w * 2f, h * 2f, fill);
        fill.setShader(null);

        // 低悬的太阳与一圈暖光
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

        // 三层山脊：越远越亮（大气透视）
        ridge(c, w, h, 0.70f, 0.055f, 0xFF2E3448);
        ridge(c, w, h, 0.755f, 0.075f, 0xFF242A3C);
        ridge(c, w, h, 0.80f, 0.045f, 0xFF1B2030);

        // 湖面：反射带 + 几道横向高光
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

    /** 桌面上方的状态栏（时间与右侧指示）。放在网格之上，网格因此从 0.15h 起才自然。 */
    private void drawLauncherChrome(Canvas c, int w, int h, float alpha) {
        if (alpha <= 0.02f) {
            return;
        }
        txt.setShader(null);
        txt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        txt.setTextSize(h * 0.023f);
        txt.setColor(0xFFFFFFFF);
        txt.setAlpha((int) (235 * alpha));
        c.drawText("9:41", w * 0.072f, h * 0.052f, txt);
        txt.setTypeface(android.graphics.Typeface.DEFAULT);
        fill.setShader(null);
        fill.setColor(0xFFFFFFFF);
        fill.setAlpha((int) (225 * alpha));
        float sx = w * 0.845f;
        for (int i = 0; i < 4; i++) {
            float bh = h * (0.008f + i * 0.0022f);
            tmp.set(sx + i * w * 0.022f, h * 0.048f - bh, sx + i * w * 0.022f + w * 0.012f,
                    h * 0.048f);
            c.drawRoundRect(tmp, w * 0.004f, w * 0.004f, fill);
        }
        tmp.set(w * 0.928f, h * 0.040f, w * 0.960f, h * 0.052f);
        c.drawRoundRect(tmp, w * 0.004f, w * 0.004f, fill);
        fill.setAlpha(255);
    }

    /** 桌面：4×5 图标、标签与底部一组常驻图标（dock）。 */
    private void drawIcons(Canvas c, int w, int h) {
        long tau = (long) (tSim * 1e9);
        int total = cols * iconRows;
        // 图 3：手指停住 → 终点变成最近任务，桌面图标整体淡出，为任务卡片让位。
        // 这是一次通道写入（iconCh），不是每帧各自算的。
        float base = (float) iconCh.value();
        drawLauncherChrome(c, w, h, base);
        for (int i = 0; i < total; i++) {
            float alpha = base;
            float ax = iconCx(i);
            float ay = iconCy(i);
            for (Win win : wins) {
                if (!win.active || win.icon != i) {
                    continue;
                }
                if (win.closed) {
                    // 交接：飞行中的图标还在（窗口自己画），真实图标按模式出现
                    alpha = tau >= win.iconFrom ? base : 0f;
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
        float top = h - dockH - h * 0.035f;
        fill.setShader(null);
        fill.setColor(0x33FFFFFF);
        fill.setAlpha((int) (alpha * 255));
        tmp.set(left, top, right, top + dockH);
        c.drawRoundRect(tmp, dockH * 0.42f, dockH * 0.42f, fill);
        fill.setAlpha(255);
        for (int i = 0; i < 4; i++) {
            float cx = left + (right - left) * (0.16f + 0.226f * i);
            drawIcon(c, 16 + i, cx, top + dockH * 0.5f, iconSize * 0.34f, alpha, false);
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
     * 画一个窗口。变形不是「每行一个矩形」，而是把<b>整块内容</b>按两行模型的映射掰弯：
     * 顶点来自 {@link GenieMesh}，内容是 {@link #ensureContent()} 里烘焙好的位图。
     *
     * <p>这样行与行之间没有接缝，内容（标题、图片、列表）也跟着一起弯 —— 和合成器里那段
     * 逐像素着色器画出来的是同一个形状。
     */
    private void drawWindow(Canvas c, Win win) {
        WindowMotion motion = win.motion;
        Rect r = motion.rect;
        if (r.isEmpty() || r.width() < 1.5f || r.height() < 1.5f) {
            return;
        }
        long tau = (long) (tSim * 1e9);
        if (win.closed && tau >= win.flyingUntil) {
            return;
        }

        float[] shape = motion.genieShape();
        int n = GenieMesh.verts(mesh, r.left, r.top, r.width(), r.height(),
                shape[0], shape[2], shape[1], shape[3], motion.genieSign, MESH_COLS, MESH_ROWS);

        ensureContent();
        boolean warped = false;
        if (n > 0 && content != null && !content.isRecycled()) {
            try {
                c.drawBitmapMesh(content, MESH_COLS, MESH_ROWS, mesh, 0, null, 0, bmpPaint);
                warped = true;
            } catch (Throwable t) {
                // 个别 GPU / 软件画布上 drawBitmapMesh 会抛：退回矩形窗口，不闪退。
                HLog.v("drawBitmapMesh 不可用，退回矩形：" + t);
            }
        }
        if (!warped) {
            fill.setShader(null);
            fill.setColor(0xFFF3F6FC);
            tmp.set(r.left, r.top, r.right, r.bottom);
            c.drawRoundRect(tmp, m.dpf(18), m.dpf(18), fill);
        }

        // 飞行中的图标：窗口收得比图标大不了多少时，内容已经缩成一团，这时由图标接管外观。
        // 文章里它是独立图层，并把最后一行向下延伸；这里画在同一个位置并按大小淡入。
        if (!win.opening) {
            float k = (iconSize * 1.8f - r.width()) / Math.max(1f, iconSize * 0.8f);
            if (k > 0.01f) {
                drawIcon(c, win.icon, r.centerX(), r.centerY(),
                        Math.min(r.width(), r.height()) * 0.33f, clamp01(k), false);
            }
        }

        if (showRows) {
            drawRows(c, motion, r);
        }
    }

    /** 「显示每一条」：拟合后的形状边界（红）与 24 行物理网格的分界（黄，仅诊断显示）。 */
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

        // 物理行（24 行）的分界与宽度：这一层的台阶只作为诊断显示，不再参与绘制。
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

    /**
     * 窗口内容：只画一次，之后每帧只做变形。分辨率按 760 px 宽封顶（再高也看不出来，
     * 位图内存却按平方涨）。
     */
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

    /** 一个像样的应用窗口：状态栏、标题、一张大图、两张卡片、三条列表、底部按钮。 */
    private void drawContent(Canvas c, float w, float h) {
        fill.setShader(new LinearGradient(0, 0, 0, h, 0xFFFCFDFF, 0xFFEDF1F8,
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, fill);
        fill.setShader(null);

        // 状态栏
        txt.setShader(null);
        txt.setColor(0xFF1A1C22);
        txt.setTextSize(h * 0.024f);
        txt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        c.drawText("9:41", w * 0.070f, h * 0.043f, txt);
        txt.setTypeface(android.graphics.Typeface.DEFAULT);
        fill.setColor(0xFF1A1C22);
        float sx = w * 0.86f;
        for (int i = 0; i < 3; i++) {
            tmp.set(sx + i * w * 0.030f, h * 0.030f, sx + i * w * 0.030f + w * 0.020f,
                    h * 0.043f);
            c.drawRoundRect(tmp, w * 0.006f, w * 0.006f, fill);
        }

        // 标题
        txt.setColor(0xFF12151B);
        txt.setTextSize(h * 0.050f);
        txt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        c.drawText("今天", w * 0.070f, h * 0.125f, txt);
        txt.setTypeface(android.graphics.Typeface.DEFAULT);
        fill.setColor(0xFFCBD3E1);
        tmp.set(w * 0.070f, h * 0.142f, w * 0.400f, h * 0.142f + h * 0.012f);
        c.drawRoundRect(tmp, h * 0.006f, h * 0.006f, fill);

        // 大图：黄昏、山、湖（和壁纸同一套明暗，一眼能看出「这是窗口里的内容在弯」）
        tmp.set(w * 0.055f, h * 0.170f, w * 0.945f, h * 0.470f);
        fill.setShader(new LinearGradient(0, h * 0.170f, 0, h * 0.470f,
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

        // 两张卡片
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

        // 列表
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

        // 底部按钮
        tmp.set(w * 0.30f, h * 0.885f, w * 0.70f, h * 0.935f);
        fill.setColor(0xFF2B3550);
        c.drawRoundRect(tmp, h * 0.025f, h * 0.025f, fill);
        fill.setColor(0xCCFFFFFF);
        tmp.set(w * 0.44f, h * 0.906f, w * 0.56f, h * 0.914f);
        c.drawRoundRect(tmp, h * 0.004f, h * 0.004f, fill);

        // 圆角：最后用 DST_IN 这一步做出带抗锯齿的圆角（直接 clipPath 在软件画布上没有 AA）。
        fill.setShader(null);
        fill.setColor(0xFFFFFFFF);
        fill.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        tmp.set(1f, 1f, w - 1f, h - 1f);
        c.drawRoundRect(tmp, w * 0.055f, w * 0.055f, fill);
        fill.setXfermode(null);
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

    private void drawHud(Canvas c) {
        float pad = m.dpf(12);
        float top = m.dpf(10);
        float h = m.dpf(70);
        fill.setColor(0xE61A1C22);
        tmp.set(pad, top, getWidth() - pad, top + h);
        c.drawRoundRect(tmp, m.dpf(16), m.dpf(16), fill);

        txt.setColor(0xFFE8EBF0);
        txt.setTextSize(m.dpf(12));
        String note = manual
                ? "自己上手：点图标打开，按住拖动关闭，飞行途中再按住就是打断。"
                : (sceneIndex >= 0 && sceneIndex < NOTES.length ? NOTES[sceneIndex] : "");
        c.drawText(note, pad + m.dpf(14), top + m.dpf(22), txt);

        txt.setTextSize(m.dpf(10.5f));
        txt.setColor(0xFF9AA3B2);
        int opening = 0;
        int closing = 0;
        for (Win w : wins) {
            if (w.active && !w.closed) {
                if (w.opening) {
                    opening++;
                } else {
                    closing++;
                }
            }
        }
        String line2 = manual
                ? String.format("手指 %.0f px/s · 窗口 %.0f px/s · 打断 %d 次 · 飞行 %d 开 %d 关",
                lastFingerV, lastWindowV, interrupts, opening, closing)
                : String.format("翻转：原始 %d / 滞回 %d · 首次反应 %s ms · 飞行 %d 开 %d 关",
                rawFlips, hysFlips,
                firstReact < 0 ? "—" : String.valueOf(Math.round(firstReact * 1000)),
                opening, closing);
        c.drawText(line2, pad + m.dpf(14), top + m.dpf(41), txt);

        String line3 = manual
                ? String.format("速度 ×%.2f · 跟手 %d%% · 变形 %s · 桌面 %.3f",
                speed, Math.round(gain * 100), genieOn ? "开" : "关", displayScale)
                : String.format("桌面 %.3f · 模糊 %.0f px · 图标 %.2f · %s · %s",
                displayScale, blurCh.value(), iconCh.value(),
                handoff == 0 ? "立刻藏" : handoff == 1 ? "晚一帧" : "同一批",
                twoWriters ? "双写入者" : "单写入者");
        c.drawText(line3, pad + m.dpf(14), top + m.dpf(57), txt);

        float x0 = getWidth() - pad - m.dpf(16);
        dot(c, x0 - m.dpf(28), top + m.dpf(18), prevRaw, 0xFFFF6B6B);
        dot(c, x0 - m.dpf(14), top + m.dpf(18), prevHys, 0xFF7BE495);

        if (failure != null) {
            txt.setColor(0xFFFF8A8A);
            txt.setTextSize(m.dpf(11));
            c.drawText("运行期异常（点任意情境重试）：" + failure,
                    pad + m.dpf(14), top + h + m.dpf(18), txt);
        }
    }

    private void dot(Canvas c, float x, float y, boolean on, int color) {
        fill.setColor(on ? color : 0x33FFFFFF);
        c.drawCircle(x, y, m.dpf(5), fill);
    }

    // ---------------------------------------------------------------- 情境

    private Scene build(int index) {
        Scene s = new Scene();
        s.icon = 2;
        switch (index) {
            case 0:
                s.keys.add(new Key(0.10f, TAP, 2));
                s.keys.add(new Key(0.55f, DOWN, 96));
                s.keys.add(new Key(0.80f, DRAG, 78));
                s.keys.add(new Key(1.30f, DRAG, 30));
                s.keys.add(new Key(1.34f, UP, 0));
                break;
            case 1:
                s.keys.add(new Key(0.10f, TAP, 2));
                s.keys.add(new Key(0.50f, DOWN, 96));
                s.keys.add(new Key(0.62f, DRAG, 38));
                s.keys.add(new Key(0.63f, UP, 0));
                break;
            case 2:
                s.keys.add(new Key(0.10f, TAP, 2));
                s.keys.add(new Key(0.50f, DOWN, 96));
                s.keys.add(new Key(0.78f, DRAG, 58));
                s.keys.add(new Key(1.05f, DRAG, 54));
                s.keys.add(new Key(1.08f, UP, 0));
                break;
            case 3:
                s.keys.add(new Key(0.10f, TAP, 2));
                s.keys.add(new Key(0.50f, DOWN, 96));
                s.keys.add(new Key(0.58f, DRAG, 32));
                s.keys.add(new Key(0.59f, UP, 0));
                s.keys.add(new Key(0.78f, TAP, 2));
                break;
            case 4:
                s.keys.add(new Key(0.10f, TAP, 2));
                s.keys.add(new Key(0.18f, DOWN, 96));
                s.keys.add(new Key(0.26f, DRAG, 52));
                s.keys.add(new Key(0.27f, UP, 0));
                break;
            case 5:
                s.keys.add(new Key(0.10f, TAP, 2));
                s.keys.add(new Key(0.55f, DOWN, 96));
                s.keys.add(new Key(0.63f, DRAG, 28));
                s.keys.add(new Key(0.64f, UP, 0));
                s.keys.add(new Key(0.72f, TAP, 9));
                break;
            case 6:
                s.keys.add(new Key(0.06f, TAP, 2));
                s.keys.add(new Key(0.16f, TAP, 9));
                s.keys.add(new Key(0.26f, TAP, 1));
                s.keys.add(new Key(0.30f, DOWN, 96));
                s.keys.add(new Key(0.36f, DRAG, 22));
                s.keys.add(new Key(0.37f, UP, 0));
                s.keys.add(new Key(0.44f, TAP, 9));
                s.keys.add(new Key(0.52f, TAP, 2));
                s.keys.add(new Key(0.56f, DOWN, 96));
                s.keys.add(new Key(0.66f, DRAG, 62));
                s.keys.add(new Key(0.70f, DRAG, 68));
                s.keys.add(new Key(0.72f, UP, 0));
                s.keys.add(new Key(0.80f, TAP, 9));
                break;
            default:
                s.icon = 3;
                s.keys.add(new Key(0.10f, TAP, 3));
                break;
        }
        return s;
    }

    // ---------------------------------------------------------------- 小工具

    private static float lerp(float a, float b, float f) {
        return a + (b - a) * f;
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    private static float ease(float f) {
        return f * f * (3 - 2 * f);
    }
}
