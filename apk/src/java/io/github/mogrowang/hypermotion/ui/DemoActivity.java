package io.github.mogrowang.hypermotion.ui;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import io.github.mogrowang.hypermotion.core.Genie;
import io.github.mogrowang.hypermotion.core.MotionSpec;
import io.github.mogrowang.hypermotion.core.Rect;
import io.github.mogrowang.hypermotion.core.WindowMotion;

/**
 * 文章里图 1 那个复刻的本地版本：同一组规则驱动 8 个情境，没有针对某个情境专门写的分支。
 *
 * <p>它存在的理由不是好看，而是<b>可验证</b>：运动引擎（闭式弹簧、9 行网格、打断、并行的记录）
 * 在真机上跑起来是这种感觉，不需要先 root、也不需要先打补丁。桌面那边的注入用的是同一套
 * 代码，所以这里看到的加速度曲线、落地的时机、掉头时有没有停顿，都不是另写的一份。
 *
 * <p>手指是脚本模拟的（文章也是这么做的：真实触摸的采样点太少，速度不可控）。窗口由
 * {@link WindowMotion} 驱动：拖动时它跟随脚本给出的位置，松手时把脚本给出的速度交给弹簧。
 */
public final class DemoActivity extends Activity {

    private DemoView view;
    private TextView status;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(buildUi());
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101014);

        status = new TextView(this);
        status.setTextColor(0xFFB9BEC6);
        status.setTextSize(12);
        status.setPadding(dp(14), dp(10), dp(14), dp(8));
        status.setText("选一个情境；慢放 ×4 看得清一点");
        root.addView(status);

        view = new DemoView();
        root.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        String[] names = SCENARIO_NAMES;
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            Button btn = chip(names[i]);
            btn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    view.play(idx);
                    status.setText(SCENARIO_NOTES[idx]);
                }
            });
            row.addView(btn);
        }
        hs.addView(row);
        root.addView(hs);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), 0, dp(12), dp(14));

        final Button slow = chip("慢放 ×4");
        slow.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                view.toggleSlow();
                slow.setText(view.slow() ? "慢放 ×4（开）" : "慢放 ×4");
            }
        });
        bar.addView(slow);

        final Button rows = chip("显示每一条");
        rows.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                view.toggleRows();
                rows.setText(view.showRows() ? "显示每一条（开）" : "显示每一条");
            }
        });
        bar.addView(rows);

        Button reset = chip("重置");
        reset.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                view.reset();
            }
        });
        bar.addView(reset);

        root.addView(bar);
        return root;
    }

    private Button chip(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xFF1E1F25);
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.rightMargin = dp(8);
        b.setLayoutParams(p);
        return b;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private int dpf(float v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (view != null) {
            view.stop();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (view != null) {
            view.start();
        }
    }

    // ---------------------------------------------------------------- 演示视图

    /** 8 个情境，与文章图 1 一致。 */
    static final String[] SCENARIO_NAMES = {
            "打开再慢慢上滑回家", "快速上甩", "拖到一半又放回去", "飞回途中点一下，掉头",
            "刚点开就上滑（打断启动）", "一个在落地，另一个在打开", "Chaos：超高速连续操作", "只打开",
    };

    static final String[] SCENARIO_NOTES = {
            "窗口始终跟着手指；松手时把速度交给弹簧，落回它的图标上。",
            "同样的手势、不同的速度：落点相同，但末段速度不同。",
            "拖到中途松手，目标由「最近任务」改回「桌面」—— 只是一次重定目标。",
            "飞行途中再次点开同一个图标，窗口在任意一帧掉头，不先停住。",
            "打开的动画尚未结束，新的手势已经开始；窗口在三个图层之间交接。",
            "两段飞行同时进行，各自的记录互不影响。",
            "间隔短于动画时长的一串操作，全部由同一组规则驱动。",
            "只看打开：从图标长出整个窗口，9 行各自到位。",
    };

    private static final class Win {
        final WindowMotion motion = new WindowMotion();
        int icon;
        boolean used;
    }

    private static final class Key {
        final float atSeconds;
        final int kind;   // 0 按下 1 拖动到 2 松手 3 点图标 4 等待
        final float value;

        Key(float at, int k, float v) {
            atSeconds = at;
            kind = k;
            value = v;
        }
    }

    private static final class Scene {
        final List<Key> keys = new ArrayList<Key>();
        float duration = 1.6f;
        int initialIcon;
    }

    private final class DemoView extends View implements Choreographer.FrameCallback {

        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF tmpF = new RectF();
        private final Rect tmpRect = new Rect();
        private final float[] rowsGeo = new float[Genie.ROWS * 3];

        private final MotionSpec spec = new MotionSpec();
        private final WindowMotion.Params params = spec.windowParams();
        private final List<Win> windows = new ArrayList<Win>();

        private final Rect full = new Rect();
        private final Rect iconRect = new Rect();
        private int iconCols = 4;
        private int iconRows = 5;
        private float iconSize;
        private float gridLeft;
        private float gridTop;
        private float gap;

        private Scene scene;
        private float tSim;
        private float fingerX;
        private float fingerY;
        private boolean fingerDown;
        private float lastFingerY;
        private long lastFrameNanos;
        private boolean running;
        private boolean slow;
        private boolean showRows;

        private int gestureIcon = -1;
        private int keyIndex;
        private Key cur;
        private int dragWindow = -1;
        private float dragFromProgress;

        DemoView() {
            super(DemoActivity.this);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(dpf(1.5f));
            stroke.setColor(0x33FFFFFF);
            text.setColor(0xFFE8EBF0);
            text.setTextSize(dp(11));
            start();
        }

        // ---- 场景脚本

        void play(int index) {
            scene = build(index);
            tSim = 0;
            windows.clear();
            for (int i = 0; i < 3; i++) {
                Win w = new Win();
                windows.add(w);
            }
            gestureIcon = scene.initialIcon;
            fingerDown = false;
            fingerY = getHeight() > 0 ? getHeight() * 0.92f : 1200f;
            fingerX = iconCenterX(scene.initialIcon);
            dragWindow = -1;
            keyIndex = 0;
            cur = null;
            lastFrameNanos = 0;
            postInvalidateOnAnimation();
        }

        void reset() {
            scene = null;
            windows.clear();
            postInvalidateOnAnimation();
        }

        void toggleSlow() {
            slow = !slow;
        }

        boolean slow() {
            return slow;
        }

        void toggleRows() {
            showRows = !showRows;
        }

        boolean showRows() {
            return showRows;
        }

        void start() {
            running = true;
            Choreographer.getInstance().postFrameCallback(this);
        }

        void stop() {
            running = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            float dt = lastFrameNanos == 0 ? 1f / 120f
                    : Math.min(0.05f, (frameTimeNanos - lastFrameNanos) / 1e9f);
            lastFrameNanos = frameTimeNanos;
            step(dt * (slow ? 0.25f : 1f), now);
            invalidate();
            Choreographer.getInstance().postFrameCallback(this);
        }

        // ---- 每帧推进

        private void step(float dt, long now) {
            if (full.isEmpty()) {
                layoutScene();
            }
            if (scene != null) {
                tSim += dt;
                applyScript(tSim);
            }
            long tau = (long) (tSim * 1e9);
            for (Win w : windows) {
                if (w.used) {
                    w.motion.evaluate(tau, spec);
                }
            }
        }

        private void applyScript(float t) {
            List<Key> keys = scene.keys;
            while (keyIndex < keys.size() && t >= keys.get(keyIndex).atSeconds) {
                cur = keys.get(keyIndex);
                handleKey(cur);
                keyIndex++;
            }
            // 拖动段：手指在前后两个 keyframe 之间走，窗口每一帧都跟着它
            if (cur != null && (cur.kind == 0 || cur.kind == 1)
                    && keyIndex < keys.size() && keys.get(keyIndex).kind == 1) {
                Key nxt = keys.get(keyIndex);
                float span = Math.max(1e-4f, nxt.atSeconds - cur.atSeconds);
                float f = clamp01((t - cur.atSeconds) / span);
                fingerY = lerp(cur.value, nxt.value, ease(f));
                fingerDown = true;
                dragTo();
            }
        }

        private void handleKey(Key k) {
            switch (k.kind) {
                case 0:
                    fingerDown = true;
                    fingerY = k.value;
                    fingerX = iconCenterX(gestureIcon);
                    break;
                case 1:
                    fingerDown = true;
                    fingerY = k.value;
                    dragTo();
                    break;
                case 2:
                    fingerDown = false;
                    release(k.value);
                    break;
                case 3:
                    tapIcon((int) k.value);
                    break;
                default:
                    break;
            }
        }

        private void dragTo() {
            int idx = ensureWindow(gestureIcon);
            Win w = windows.get(idx);
            dragWindow = idx;
            float progress = clamp01((fingerStartY() - fingerY) / (fingerStartY() - iconCenterY(gestureIcon)));
            dragFromProgress = progress;
            Rect r = blend(full, iconRect(gestureIcon), progress);
            w.motion.follow(r, (long) (tSim * 1e9));
        }

        private float fingerStartY() {
            return full.bottom * 0.98f;
        }

        private void release(float speedPxPerSec) {
            if (dragWindow < 0 || dragWindow >= windows.size()) {
                return;
            }
            Win w = windows.get(dragWindow);
            float progress = dragFromProgress;
            // 目标：速度朝上且过得去 → 桌面；否则回到应用
            boolean goHome = speedPxPerSec < -600 || progress > 0.55f;
            Rect to = goHome ? iconRect(gestureIcon) : full;
            double vx = 0;
            double vy = speedPxPerSec;
            double vw = (to.width() - w.motion.width()) / 0.35;
            w.motion.launch(to, vx, vy, vw, (long) (tSim * 1e9), params);
            dragWindow = -1;
        }

        private void tapIcon(int icon) {
            int idx = ensureWindow(icon);
            Win w = windows.get(idx);
            if (w.used && !w.motion.isSettled(spec)) {
                // 掉头：转向全屏，速度保留
                w.motion.interrupt(full, (long) (tSim * 1e9), params, 1.0, true);
            } else {
                w.icon = icon;
                w.used = true;
                w.motion.start(iconRect(icon), full, 0, 0, 0, (long) (tSim * 1e9),
                        params, 1.0, true, spec);
            }
            gestureIcon = icon;
        }

        private int ensureWindow(int icon) {
            for (int i = 0; i < windows.size(); i++) {
                Win w = windows.get(i);
                if (w.used && w.icon == icon) {
                    return i;
                }
            }
            for (int i = 0; i < windows.size(); i++) {
                Win w = windows.get(i);
                if (!w.used) {
                    w.used = true;
                    w.icon = icon;
                    w.motion.start(iconRect(icon), iconRect(icon), 0, 0, 0,
                            (long) (tSim * 1e9), params, 1.0, false, spec);
                    return i;
                }
            }
            return 0;
        }

        // ---- 场景定义

        private Scene build(int index) {
            Scene s = new Scene();
            switch (index) {
                case 0: // 打开，再慢慢上滑回家
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.10f, 3, 6));
                    s.keys.add(new Key(0.55f, 0, 0.96f));
                    s.keys.add(new Key(0.70f, 1, 0.85f));
                    s.keys.add(new Key(1.25f, 1, 0.30f));
                    s.keys.add(new Key(1.35f, 2, -900f));
                    s.duration = 2.4f;
                    break;
                case 1: // 快速上甩
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.10f, 3, 6));
                    s.keys.add(new Key(0.50f, 0, 0.96f));
                    s.keys.add(new Key(0.56f, 1, 0.40f));
                    s.keys.add(new Key(0.60f, 2, -7000f));
                    s.duration = 1.8f;
                    break;
                case 2: // 拖到一半又放回去
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.10f, 3, 6));
                    s.keys.add(new Key(0.50f, 0, 0.96f));
                    s.keys.add(new Key(0.85f, 1, 0.58f));
                    s.keys.add(new Key(1.10f, 1, 0.52f));
                    s.keys.add(new Key(1.16f, 2, -120f));
                    s.duration = 2.2f;
                    break;
                case 3: // 飞回途中点一下，掉头
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.10f, 3, 6));
                    s.keys.add(new Key(0.45f, 0, 0.96f));
                    s.keys.add(new Key(0.50f, 1, 0.30f));
                    s.keys.add(new Key(0.54f, 2, -5200f));
                    s.keys.add(new Key(0.72f, 3, 6));
                    s.duration = 2.0f;
                    break;
                case 4: // 刚点开就上滑
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.10f, 3, 6));
                    s.keys.add(new Key(0.16f, 0, 0.96f));
                    s.keys.add(new Key(0.22f, 1, 0.55f));
                    s.keys.add(new Key(0.26f, 2, -3000f));
                    s.duration = 2.0f;
                    break;
                case 5: // 一个在落地，另一个在打开
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.10f, 3, 6));
                    s.keys.add(new Key(0.55f, 0, 0.96f));
                    s.keys.add(new Key(0.60f, 1, 0.20f));
                    s.keys.add(new Key(0.64f, 2, -4200f));
                    s.keys.add(new Key(0.70f, 3, 9));
                    s.duration = 2.2f;
                    break;
                case 6: // chaos
                    s.initialIcon = 6;
                    s.keys.add(new Key(0.06f, 3, 6));
                    s.keys.add(new Key(0.16f, 3, 9));
                    s.keys.add(new Key(0.24f, 3, 6));
                    s.keys.add(new Key(0.30f, 0, 0.96f));
                    s.keys.add(new Key(0.34f, 2, -6500f));
                    s.keys.add(new Key(0.40f, 3, 9));
                    s.keys.add(new Key(0.46f, 3, 6));
                    s.keys.add(new Key(0.52f, 0, 0.96f));
                    s.keys.add(new Key(0.56f, 1, 0.62f));
                    s.keys.add(new Key(0.60f, 2, 900f));
                    s.keys.add(new Key(0.66f, 3, 9));
                    s.duration = 2.4f;
                    break;
                default: // 只打开
                    s.initialIcon = 7;
                    s.keys.add(new Key(0.10f, 3, 7));
                    s.duration = 1.8f;
                    break;
            }
            return s;
        }

        // ---- 绘制

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            layoutScene();
        }

        private void layoutScene() {
            int w = getWidth();
            int h = getHeight();
            if (w == 0 || h == 0) {
                return;
            }
            full.set(0, 0, w, h);
            float margin = w * 0.10f;
            gap = w * 0.055f;
            iconSize = (w - margin * 2 - gap * (iconCols - 1)) / iconCols;
            gridLeft = margin;
            gridTop = h * 0.26f;
            iconRect.set(0, 0, (int) iconSize, (int) iconSize);
        }

        private float iconCenterX(int icon) {
            int col = icon % iconCols;
            return gridLeft + col * (iconSize + gap) + iconSize / 2f;
        }

        private float iconCenterY(int icon) {
            int row = icon / iconCols;
            return gridTop + row * (iconSize + gap) + iconSize / 2f;
        }

        private Rect iconRect(int icon) {
            float cx = iconCenterX(icon);
            float cy = iconCenterY(icon);
            float r = iconSize / 2f;
            return new Rect(cx - r, cy - r, cx + r, cy + r);
        }

        private Rect blend(Rect a, Rect b, float p) {
            tmpRect.set(lerp(a.left, b.left, p), lerp(a.top, b.top, p),
                    lerp(a.right, b.right, p), lerp(a.bottom, b.bottom, p));
            return new Rect(tmpRect);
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
            // 壁纸
            fill.setShader(new LinearGradient(0, 0, 0, h, 0xFF2A3140, 0xFF11141A, Shader.TileMode.CLAMP));
            fill.setAlpha(255);
            c.drawRect(0, 0, w, h, fill);
            fill.setShader(null);

            // 图标网格
            for (int i = 0; i < iconCols * iconRows; i++) {
                float cx = iconCenterX(i);
                float cy = iconCenterY(i);
                float r = iconSize * 0.42f;
                float alpha = 1f;
                if (scene != null && !windows.isEmpty()) {
                    // 飞行中的那个图标不该出现在桌面上（交接的那一帧除外）
                    for (Win win : windows) {
                        if (win.used && win.icon == i && !win.motion.isSettled(spec)) {
                            alpha = 0f;
                        }
                    }
                }
                if (alpha <= 0f) {
                    continue;
                }
                fill.setColor(0xFF39445C);
                fill.setAlpha((int) (255 * alpha));
                tmpF.set(cx - r, cy - r, cx + r, cy + r);
                c.drawRoundRect(tmpF, r * 0.42f, r * 0.42f, fill);
            }

            // 窗口
            for (Win win : windows) {
                if (!win.used) {
                    continue;
                }
                drawWindow(c, win);
            }

            // 手指
            if (fingerDown) {
                fill.setColor(0xFFFFFFFF);
                fill.setAlpha(230);
                c.drawCircle(fingerX, fingerY, dp(9), fill);
                stroke.setColor(0x14000000);
                c.drawCircle(fingerX, fingerY, dp(9), stroke);
                stroke.setColor(0x33FFFFFF);
            }
        }

        private void drawWindow(Canvas c, Win win) {
            WindowMotion m = win.motion;
            Rect r = m.rect;
            if (r.isEmpty()) {
                return;
            }
            if (showRows) {
                m.rowGeometry(rowsGeo);
                for (int i = 0; i < Genie.ROWS; i++) {
                    float cx = rowsGeo[i * 3];
                    float wd = rowsGeo[i * 3 + 1] / 2f;
                    float y = rowsGeo[i * 3 + 2];
                    float next = i + 1 < Genie.ROWS ? rowsGeo[(i + 1) * 3 + 2] : r.bottom;
                    float alpha = 40f + 200f * (i / (float) (Genie.ROWS - 1));
                    fill.setColor(0xE8F3F6FF);
                    fill.setAlpha((int) alpha);
                    tmpF.set(cx - wd, y, cx + wd, Math.max(y + 1, next));
                    c.drawRect(tmpF, fill);
                    stroke.setColor(0x22000000);
                    c.drawRect(tmpF, stroke);
                }
            } else {
                float radius = Math.min(r.width(), r.height()) * 0.06f;
                fill.setColor(0xFFF2F5FB);
                fill.setAlpha(248);
                tmpF.set(r.left, r.top, r.right, r.bottom);
                c.drawRoundRect(tmpF, radius, radius, fill);
                // 内容：几条占位线
                fill.setColor(0xFFB9C4D6);
                float pad = r.width() * 0.08f;
                for (int i = 0; i < 4; i++) {
                    float y = r.top + r.height() * (0.14f + i * 0.09f);
                    tmpF.set(r.left + pad, y, r.right - pad - (i % 2) * r.width() * 0.2f, y + dp(6));
                    c.drawRoundRect(tmpF, dp(3), dp(3), fill);
                }
            }
            // 外框：让人看清「外接矩形」在哪
            stroke.setColor(0x55FF5A5A);
            stroke.setStrokeWidth(dp(1));
            tmpF.set(r.left, r.top, r.right, r.bottom);
            c.drawRoundRect(tmpF, dp(2), dp(2), stroke);
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static float lerp(float a, float b, float f) {
        return a + (b - a) * f;
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : (v > 1 ? 1 : v);
    }

    /** 脚本里的「手」用 easeInOut 走，避免速度突变把观感判断带偏。 */
    private static float ease(float f) {
        return f * f * (3 - 2 * f);
    }
}
