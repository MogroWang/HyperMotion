package io.github.mogrowang.hypermotion.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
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
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] geo = new float[ROWS * 3];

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
        scene.icon = 6;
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
            long tau = (long) (tSim * 1e9);
            float x = e.getX();
            float y = e.getY();
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN: {
                    if (!manual) {
                        // 脚本的手和用户的手不能同时在拖同一个窗口：一碰就接管。
                        playManual();
                        tau = 0;
                    }
                    downX = x;
                    downY = y;
                    fingerX = x;
                    fingerY = y;
                    grabbed = false;
                    pendingIcon = hitIcon(x, y);
                    int w = hitWindow(x, y);
                    if (pendingIcon < 0 && w >= 0) {
                        // 抓的是已经在飞的窗口：这是打断，不是打开。
                        Win win = wins.get(w);
                        scene.icon = win.icon;
                        if (!win.motion.isSettled(spec)) {
                            interrupts++;
                        }
                        beginDrag(tau);
                        grabbed = dragWin >= 0;
                        fingerDown = grabbed;
                        facts.gestureActive = grabbed;
                    }
                    return true;
                }
                case android.view.MotionEvent.ACTION_MOVE: {
                    if (!manual) {
                        return true;
                    }
                    fingerX = x;
                    fingerY = y;
                    lastFingerV = Math.abs(velocityOf(fingerY));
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
        w.fitCy.reset();
        w.fitW.reset();
        w.lastTau = tau;
    }

    /** 拖动：窗口 1:1 跟着手指，并记录它在屏幕上的位置与宽度。 */
    private void drag(long tau) {
        if (dragWin < 0 || dragWin >= wins.size() || !wins.get(dragWin).active) {
            return;
        }
        Win w = wins.get(dragWin);
        float p;
        if (manual) {
            // 实操：窗口跟的是手指的绝对位置 —— 手指在全屏中心时窗口全开，移到图标中心时缩成图标。
            // 不用「从按下的地方算起」：用户可能从窗口中间抓住它，那样进度一上来就饱和。
            p = GestureProgress.progress(fingerY, full.centerY(), iconCy(w.icon));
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
        if (w.active && !w.closed && !w.motion.isSettled(spec) && !w.opening) {
            // 飞回途中又点开：掉头，速度保留
            w.g = -w.g;
            w.motion.interrupt(full, tau, params, w.g, true);
            w.opening = true;
            interrupts++;
        } else {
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
                w.flyingUntil = tau;
                w.iconFrom = tau + frame;
            } else if (handoff == 1) {
                w.flyingUntil = tau + frame;
                w.iconFrom = tau;
            } else {
                w.flyingUntil = tau;
                w.iconFrom = tau;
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
        gridTop = h * 0.30f;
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

        c.save();
        c.translate(w / 2f, h * 0.5f);
        c.scale(scale, scale);
        c.translate(-w / 2f, -h * 0.5f);
        fill.setShader(new LinearGradient(0, 0, w, h, 0xFF2C3346, 0xFF141821,
                Shader.TileMode.CLAMP));
        fill.setAlpha(255);
        c.drawRect(-w, -h, w * 2f, h * 2f, fill);
        fill.setShader(null);
        fill.setColor(0xFF3A4359);
        for (int i = 0; i < 7; i++) {
            float x = w * (0.05f + i * 0.13f);
            tmp.set(x, h * 0.1f, x + w * 0.08f, h * 0.9f);
            c.drawRoundRect(tmp, w * 0.04f, w * 0.04f, fill);
        }
        c.restore();

        if (blur > 0.2f) {
            fill.setColor(0xFF101319);
            fill.setAlpha((int) Math.min(140, blur * 3.2f));
            c.drawRect(0, 0, w, h, fill);
        }

        drawIcons(c);
        for (Win win : wins) {
            if (win.active) {
                drawWindow(c, win);
            }
        }
        if (fingerDown) {
            fill.setColor(0x33FFFFFF);
            c.drawCircle(fingerX, fingerY, m.dpf(16), fill);
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(235);
            c.drawCircle(fingerX, fingerY, m.dpf(9), fill);
        }
        drawHud(c);
    }

    private void drawIcons(Canvas c) {
        long tau = (long) (tSim * 1e9);
        int total = cols * iconRows;
        // 图 3：手指停住 → 终点变成最近任务，桌面图标整体淡出，为任务卡片让位。
        // 这是一次通道写入（iconCh），不是每帧各自算的。
        float base = (float) iconCh.value();
        for (int i = 0; i < total; i++) {
            float alpha = base;
            for (Win win : wins) {
                if (win.active && win.icon == i) {
                    if (win.closed) {
                        // 交接：起飞行的图标藏起来，真实图标按模式出现
                        alpha = tau >= win.iconFrom ? base : 0f;
                    } else {
                        // 还在窗口里飞，桌面上不该有它
                        alpha = 0f;
                    }
                }
            }
            if (alpha <= 0.01f) {
                continue;
            }
            float ax = iconCx(i);
            float ay = iconCy(i);
            for (Win win : wins) {
                if (win.closed && win.icon == i) {
                    float[] d = landingDelta(ax, ay);
                    ax += d[0];
                    ay += d[1];
                }
            }
            float r = iconSize * 0.40f;
            fill.setColor(0xFF3B4763);
            fill.setAlpha((int) (255 * alpha));
            tmp.set(ax - r, ay - r, ax + r, ay + r);
            c.drawRoundRect(tmp, r * 0.34f, r * 0.34f, fill);
            fill.setColor(0xFF8FA3C9);
            fill.setAlpha((int) (200 * alpha));
            c.drawCircle(ax, ay, r * 0.42f, fill);
        }
    }

    private void drawWindow(Canvas c, Win win) {
        WindowMotion motion = win.motion;
        Rect r = motion.rect;
        if (r.isEmpty() || r.width() < 1f) {
            return;
        }
        long tau = (long) (tSim * 1e9);
        if (win.closed && tau >= win.flyingUntil) {
            return;
        }
        motion.rowGeometry(geo);
        for (int i = 0; i < ROWS; i++) {
            float cx = geo[i * 3];
            float halfW = geo[i * 3 + 1] / 2f;
            float y0 = i == 0 ? r.top : geo[i * 3 + 2];
            float y1 = i == ROWS - 1 ? r.bottom : geo[(i + 1) * 3 + 2];
            if (y1 <= y0) {
                y1 = y0 + 1f;
            }
            if (showRows) {
                y1 -= Math.max(1f, m.dpf(1.1f));
            }
            if (halfW < 0.5f || y1 - y0 < 0.5f) {
                continue;
            }
            // 退化几何（NaN / 无穷）不能交给 LinearGradient：它要么抛，要么画出一帧垃圾。
            if (!finite(cx - halfW, y0, cx + halfW, y1)) {
                continue;
            }
            fill.setShader(new LinearGradient(cx - halfW, y0, cx + halfW, y1,
                    0xFFF4F7FF, 0xFFDDE4F3, Shader.TileMode.CLAMP));
            fill.setAlpha(250);
            tmp.set(cx - halfW, y0, cx + halfW, y1);
            c.drawRect(tmp, fill);
            fill.setShader(null);
            fill.setColor(0xFFAFC0DA);
            fill.setAlpha(205);
            tmp.set(cx - halfW * 0.72f, y0 + (y1 - y0) * 0.34f,
                    cx + halfW * 0.72f, y0 + (y1 - y0) * 0.56f);
            c.drawRect(tmp, fill);
            if (showRows) {
                stroke.setColor(0x66FF5A5A);
                c.drawRect(cx - halfW, y0, cx + halfW, y1, stroke);
            }
        }
        stroke.setColor(0x88FF5A5A);
        stroke.setStrokeWidth(m.dpf(1.2f));
        tmp.set(r.left, r.top, r.right, r.bottom);
        c.drawRoundRect(tmp, m.dpf(2), m.dpf(2), stroke);

        stroke.setColor(0x44FFFFFF);
        stroke.setStrokeWidth(m.dpf(1f));
        tmp.set(motion.window.left, motion.window.top, motion.window.right,
                motion.window.bottom);
        c.drawRoundRect(tmp, m.dpf(6), m.dpf(6), stroke);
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
        s.icon = 6;
        switch (index) {
            case 0:
                s.keys.add(new Key(0.10f, TAP, 6));
                s.keys.add(new Key(0.55f, DOWN, 96));
                s.keys.add(new Key(0.80f, DRAG, 78));
                s.keys.add(new Key(1.30f, DRAG, 30));
                s.keys.add(new Key(1.34f, UP, 0));
                break;
            case 1:
                s.keys.add(new Key(0.10f, TAP, 6));
                s.keys.add(new Key(0.50f, DOWN, 96));
                s.keys.add(new Key(0.62f, DRAG, 38));
                s.keys.add(new Key(0.63f, UP, 0));
                break;
            case 2:
                s.keys.add(new Key(0.10f, TAP, 6));
                s.keys.add(new Key(0.50f, DOWN, 96));
                s.keys.add(new Key(0.78f, DRAG, 58));
                s.keys.add(new Key(1.05f, DRAG, 54));
                s.keys.add(new Key(1.08f, UP, 0));
                break;
            case 3:
                s.keys.add(new Key(0.10f, TAP, 6));
                s.keys.add(new Key(0.50f, DOWN, 96));
                s.keys.add(new Key(0.58f, DRAG, 32));
                s.keys.add(new Key(0.59f, UP, 0));
                s.keys.add(new Key(0.78f, TAP, 6));
                break;
            case 4:
                s.keys.add(new Key(0.10f, TAP, 6));
                s.keys.add(new Key(0.18f, DOWN, 96));
                s.keys.add(new Key(0.26f, DRAG, 52));
                s.keys.add(new Key(0.27f, UP, 0));
                break;
            case 5:
                s.keys.add(new Key(0.10f, TAP, 6));
                s.keys.add(new Key(0.55f, DOWN, 96));
                s.keys.add(new Key(0.63f, DRAG, 28));
                s.keys.add(new Key(0.64f, UP, 0));
                s.keys.add(new Key(0.72f, TAP, 9));
                break;
            case 6:
                s.keys.add(new Key(0.06f, TAP, 6));
                s.keys.add(new Key(0.16f, TAP, 9));
                s.keys.add(new Key(0.26f, TAP, 6));
                s.keys.add(new Key(0.30f, DOWN, 96));
                s.keys.add(new Key(0.36f, DRAG, 22));
                s.keys.add(new Key(0.37f, UP, 0));
                s.keys.add(new Key(0.44f, TAP, 9));
                s.keys.add(new Key(0.52f, TAP, 6));
                s.keys.add(new Key(0.56f, DOWN, 96));
                s.keys.add(new Key(0.66f, DRAG, 62));
                s.keys.add(new Key(0.70f, DRAG, 68));
                s.keys.add(new Key(0.72f, UP, 0));
                s.keys.add(new Key(0.80f, TAP, 9));
                break;
            default:
                s.icon = 7;
                s.keys.add(new Key(0.10f, TAP, 7));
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
