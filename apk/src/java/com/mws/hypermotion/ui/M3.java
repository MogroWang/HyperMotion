package com.mws.hypermotion.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.mws.hypermotion.core.Spring;

/**
 * Material 3 Expressive 的一套小设计系统。
 *
 * <p>没有引 AndroidX / Compose：这个模块的设置页不值得为它拖进一整套依赖。代价是颜色角色、
 * 形状与排版得自己写，好处是能顺手做一件好玩的事 —— {@link Pill} 的按压回弹用的就是本项目
 * 自己的 {@code Spring}，所以设置页里的每一次点击都跑在跟窗口动画同一套动力学上。
 *
 * <p>颜色尽量取系统调色板（Android 12+ 的 {@code system_accent1_*} / {@code system_neutral1_*}），
 * 于是它跟着用户的主题色和深浅色走；取不到时退回一组固定的紫调。
 */
final class M3 {

    // ---- 颜色角色
    final int background;
    final int surface;
    final int surfaceHigh;
    final int onSurface;
    final int onSurfaceVariant;
    final int outline;
    final int primary;
    final int onPrimary;
    final int primaryContainer;
    final int onPrimaryContainer;
    final int tertiary;
    final int tertiaryContainer;
    /** 「通过」色：运行环境里打勾的那几行用它，而不是主题主色 —— 主色是紫的，绿才像「没问题」。 */
    final int success;
    final boolean dark;

    private final Context ctx;

    M3(Context ctx) {
        this(ctx, true);
    }

    /**
     * @param dynamic 是否跟随壁纸取色（Monet）。false 时用固定紫调 —— 值都是同一套 M3 角色，
     *                只是不再向系统要 accent。系统把取色关掉时，「动态」会退成灰的，很难看。
     */
    M3(Context ctx, boolean dynamic) {
        this.ctx = ctx;
        dark = (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        // Monet：Android 12 起系统按壁纸算出一整套 tonal palette，这里的角色直接对上。
        // 取不到（旧系统 / 关了取色）就退回固定紫调，颜色关系不变。
        int a1 = dynamic ? sys(ctx, "system_accent1_500", 0xFF6750A4) : 0xFF6750A4;
        int a1c = dynamic ? sys(ctx, "system_accent1_100", 0xFFEADDFF) : 0xFFEADDFF;
        int a3 = dynamic ? sys(ctx, "system_accent3_500", 0xFF7D5260) : 0xFF7D5260;
        if (dark) {
            background = dynamic ? sys(ctx, "system_neutral1_900", 0xFF141218) : 0xFF141218;
            // M3E 的「层」更靠色相：surface 带一点点主色，卡片之间才不像纯灰阶。
            surface = blend(background, 0xFFFFFFFF, 0.05f);
            surfaceHigh = blend(surface, a1, 0.10f);
            onSurface = dynamic ? sys(ctx, "system_neutral1_50", 0xFFE6E0E9) : 0xFFE6E0E9;
            onSurfaceVariant = blend(onSurface, background, 0.40f);
            outline = blend(onSurface, background, 0.72f);
            primary = lighten(a1, 0.35f);
            onPrimary = 0xFF1D1B20;
            primaryContainer = blend(background, a1, 0.42f);
            onPrimaryContainer = lighten(a1c, 0.10f);
            tertiary = lighten(a3, 0.30f);
            tertiaryContainer = blend(background, a3, 0.40f);
            success = 0xFF5BD98A;
        } else {
            background = dynamic ? sys(ctx, "system_neutral1_10", 0xFFFEF7FF) : 0xFFFEF7FF;
            surface = dynamic ? sys(ctx, "system_neutral2_50", 0xFFFFFBFE) : 0xFFFFFBFE;
            surfaceHigh = blend(background, a1, 0.06f);
            onSurface = dynamic ? sys(ctx, "system_neutral1_900", 0xFF1D1B20) : 0xFF1D1B20;
            onSurfaceVariant = blend(onSurface, background, 0.30f);
            outline = blend(onSurface, background, 0.62f);
            primary = a1;
            onPrimary = 0xFFFFFFFF;
            primaryContainer = a1c;
            onPrimaryContainer = blend(a1, 0xFF000000, 0.55f);
            tertiary = a3;
            tertiaryContainer = sys(ctx, "system_accent3_100", 0xFFFFD8E4);
            success = 0xFF1F8A4C;
        }
    }

    // ---- 尺寸
    int dp(float v) {
        return Math.round(ctx.getResources().getDisplayMetrics().density * v);
    }

    float sp() {
        return ctx.getResources().getDisplayMetrics().scaledDensity;
    }

    /** 浮点版本，画布坐标直接用。 */
    float dpf(float v) {
        return ctx.getResources().getDisplayMetrics().density * v;
    }

    // ---- 排版：Expressive 的层级靠字号 + 字重 + 字距拉开，不靠颜色堆叠
    TextView display(String s) {
        TextView t = text(s, 34, onSurface, 700);
        t.setLetterSpacing(-0.02f);
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    TextView headline(String s) {
        TextView t = text(s, 22, onSurface, 600);
        t.setLetterSpacing(-0.01f);
        return t;
    }

    TextView title(String s) {
        return text(s, 16, onSurface, 600);
    }

    TextView body(String s) {
        TextView t = text(s, 14, onSurfaceVariant, 400);
        t.setLineSpacing(dp(3), 1f);
        return t;
    }

    TextView label(String s) {
        TextView t = text(s, 12, onSurfaceVariant, 500);
        t.setLetterSpacing(0.04f);
        return t;
    }

    TextView mono(String s) {
        TextView t = text(s, 12, onSurfaceVariant, 400);
        t.setTypeface(Typeface.MONOSPACE);
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    TextView text(String s, float sizeSp, int color, int weight) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL), weight >= 600
                ? Typeface.BOLD : Typeface.NORMAL);
        return t;
    }

    // ---- 形状
    GradientDrawable shape(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    /** 一张 28dp 圆角的容器卡片。M3E 的容器层级靠色阶区分，不靠阴影。 */
    LinearLayout card(int color) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(shape(color, 32));
        l.setPadding(dp(20), dp(8), dp(20), dp(8));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(12);
        l.setLayoutParams(p);
        return l;
    }

    View gap(int h) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(h)));
        return v;
    }

    View divider() {
        View v = new View(ctx);
        v.setBackgroundColor(blend(outline, background, 0.75f));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f)));
        p.topMargin = dp(4);
        p.bottomMargin = dp(4);
        v.setLayoutParams(p);
        return v;
    }

    // ---- 组件

    /** 一行：左边标题 + 说明，右边开关。整行可点。 */
    View row(String title, String sub, boolean value, Compound c) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(14), 0, dp(14));

        LinearLayout texts = new LinearLayout(ctx);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(title(title));
        if (sub != null) {
            TextView s = body(sub);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            s.setPadding(0, dp(3), 0, 0);
            texts.addView(s);
        }
        r.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final Pill pill = new Pill(this, value);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(52), dp(32));
        lp.leftMargin = dp(12);
        pill.setLayoutParams(lp);
        pill.onChange = c;
        r.addView(pill);
        r.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pill.toggle();
            }
        });
        return r;
    }

    interface Compound {
        void onChanged(boolean value);
    }

    /** 滑块 + 数值；M3E 的滑块是「粗轨道 + 药丸拇指」。 */
    View slider(String title, String sub, float value, float min, float max,
                String unit, float scale, final FloatC c) {
        return slider(title, sub, value, min, max, unit, scale, 0, c);
    }

    /**
     * 同上，{@code decimals} 控制显示的小数位。
     *
     * <p>速度是 1.00×，不是 100×：{@code scale} 只负责把 0..1 的滑块值映射成「看起来的数」，
     * 显示几位小数是另一件事。以前用 {@code Math.round(v * scale)} 一把梭，1.0 就显示成 100。
     */
    View slider(String title, String sub, float value, float min, float max,
                String unit, float scale, int decimals, final FloatC c) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(14), 0, dp(16));

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(title(title), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView read = text(format(value * scale, decimals) + unit, 13, primary, 600);
        read.setBackground(shape(primaryContainer, 999));
        read.setPadding(dp(10), dp(3), dp(10), dp(3));
        head.addView(read);
        box.addView(head);

        if (sub != null) {
            TextView s = body(sub);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            s.setPadding(0, dp(3), 0, dp(6));
            box.addView(s);
        }

        SeekBar bar = new SeekBar(ctx);
        bar.setMax(1000);
        bar.setProgressDrawable(track(0.35f));
        bar.setThumb(thumb());
        bar.setSplitTrack(false);
        bar.setProgress((int) ((value - min) / (max - min) * 1000f));
        bar.setPadding(0, dp(8), 0, dp(8));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                float v = min + (max - min) * (p / 1000f);
                read.setText(format(v * scale, decimals) + unit);
                // 数值动一下：轻微放大再回弹，手指拖动时「读数在跟手」这件事才看得见。
                read.animate().cancel();
                read.setScaleX(1.10f);
                read.setScaleY(1.10f);
                read.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
                if (fromUser && c != null) {
                    c.onChanged(v);
                }
            }

            public void onStartTrackingTouch(SeekBar sb) {
            }

            public void onStopTrackingTouch(SeekBar sb) {
            }
        });
        box.addView(bar);
        return box;
    }

    interface FloatC {
        void onChanged(float v);
    }

    static String format(float v, int decimals) {
        if (decimals <= 0) {
            return String.valueOf(Math.round(v));
        }
        return String.format(java.util.Locale.US, "%." + decimals + "f", v);
    }

    interface IntC {
        void onChanged(int v);
    }

    /**
     * 分段选择：一排等宽的药丸，选中的那个填主色。
     *
     * <p>风格预设用它 —— 五个短标签在窄屏上刚好放得下，比下拉菜单少一次点击。
     */
    static final class Segmented extends LinearLayout {

        private final M3 m;
        private final TextView[] items;
        private int selected;
        IntC onChange;

        Segmented(M3 m, String[] labels, int selected) {
            super(m.ctx);
            this.m = m;
            this.selected = selected;
            setOrientation(HORIZONTAL);
            items = new TextView[labels.length];
            for (int i = 0; i < labels.length; i++) {
                final int index = i;
                TextView t = m.text(labels[i], 12.5f, m.onSurface, 600);
                t.setGravity(Gravity.CENTER);
                t.setPadding(m.dp(6), m.dp(10), m.dp(6), m.dp(10));
                t.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        select(index);
                        if (onChange != null) {
                            onChange.onChanged(index);
                        }
                    }
                });
                LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) {
                    lp.leftMargin = m.dp(6);
                }
                addView(t, lp);
                items[i] = t;
            }
            apply();
        }

        /** 只改选中态，不回调（预设被别处改掉时用）。 */
        void select(int index) {
            if (index < 0 || index >= items.length) {
                return;
            }
            selected = index;
            apply();
        }

        private void apply() {
            for (int i = 0; i < items.length; i++) {
                boolean on = i == selected;
                items[i].setBackground(m.shape(on ? m.primary : m.surfaceHigh, 999));
                items[i].setTextColor(on ? m.onPrimary : m.onSurface);
            }
        }
    }

    private GradientDrawable track(float radiusFactor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(blend(primary, surface, 0.70f));
        g.setCornerRadius(dp(999));
        g.setSize(1, dp(10));
        return g;
    }

    private GradientDrawable thumb() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(primary);
        g.setCornerRadius(dp(999));
        g.setSize(dp(6), dp(24));
        return g;
    }

    /** 药丸按钮。 */
    View button(String s, int bg, int fg, View.OnClickListener l) {
        TextView t = text(s, 14, fg, 600);
        t.setGravity(Gravity.CENTER);
        t.setBackground(shape(bg, 999));
        t.setPadding(dp(22), dp(13), dp(22), dp(13));
        t.setOnClickListener(l);
        press(t);
        return t;
    }

    /** 轻量按钮：只有文字与一点内边距，用在卡片里的次要操作上。 */
    TextView action(String s, View.OnClickListener l) {
        TextView t = text(s, 13.5f, primary, 600);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(11), dp(14), dp(11));
        t.setBackground(shape(surfaceHigh, 999));
        t.setOnClickListener(l);
        press(t);
        return t;
    }

    /**
     * 按下去缩小一点、松手弹回。
     *
     * <p>返回 false 是关键：监听器只负责看事件，点击照常派发。用 {@link View#animate()} 而不是
     * 自绘，是因为这里要的只是「有反应」，不必为一次点击再起一套弹簧。
     */
    private void press(final View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View view, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        view.animate().cancel();
                        view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
                        break;
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        view.animate().cancel();
                        view.animate().scaleX(1f).scaleY(1f).setDuration(160).start();
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
    }

    /** 小节标题。 */
    View section(String s) {
        TextView t = label(s.toUpperCase());
        t.setPadding(dp(4), dp(16), dp(4), dp(8));
        return t;
    }

    /**
     * 底部悬浮栏：三四个标签，选中的那个套一个药丸。
     *
     * <p>它不是 {@code BottomNavigationView}（那要 AndroidX），但结构和交互一样：
     * 一层浮起的圆角面、等宽标签、选中态用色阶区分。悬浮是刻意的 —— 内容滚到它下面时
     * 仍然看得出「这是一层独立的导航」，而不是连在页面底部的色带。
     */
    NavBar navBar(String[] labels, int selected, IndexC c) {
        return new NavBar(this, labels, selected, c);
    }

    interface IndexC {
        void onSelect(int index);
    }

    static final class NavBar extends LinearLayout {

        private final M3 m;
        private final TextView[] items;
        private int selected;
        IndexC onChange;

        NavBar(M3 m, String[] labels, int selected, IndexC c) {
            super(m.ctx);
            this.m = m;
            this.selected = selected;
            this.onChange = c;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(m.dp(8), m.dp(8), m.dp(8), m.dp(8));
            GradientDrawable bg = m.shape(m.surface, 28);
            bg.setStroke(Math.max(1, m.dp(0.7f)), m.blend(m.outline, m.surface, 0.55f));
            setBackground(bg);
            setElevation(m.dp(8));
            items = new TextView[labels.length];
            for (int i = 0; i < labels.length; i++) {
                final int index = i;
                TextView t = m.text(labels[i], 12.5f, m.onSurfaceVariant, 600);
                t.setGravity(Gravity.CENTER);
                t.setPadding(m.dp(6), m.dp(11), m.dp(6), m.dp(11));
                t.setOnClickListener(new OnClickListener() {
                    public void onClick(View v) {
                        select(index);
                        if (onChange != null) {
                            onChange.onSelect(index);
                        }
                    }
                });
                LayoutParams lp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
                addView(t, lp);
                items[i] = t;
            }
            apply();
        }

        void select(int index) {
            if (index < 0 || index >= items.length) {
                return;
            }
            selected = index;
            apply();
        }

        private void apply() {
            for (int i = 0; i < items.length; i++) {
                boolean on = i == selected;
                items[i].setBackground(m.shape(on ? m.primaryContainer : m.surface, 20));
                items[i].setTextColor(on ? m.onPrimaryContainer : m.onSurfaceVariant);
                // 选中的那个轻轻「鼓」起来，切换页签时视线知道停在哪。
                items[i].animate().cancel();
                items[i].animate()
                        .scaleX(on ? 1f : 0.95f)
                        .scaleY(on ? 1f : 0.95f)
                        .setDuration(160)
                        .start();
            }
        }
    }

    // ---- 工具
    private static int sys(Context ctx, String name, int def) {
        int id = ctx.getResources().getIdentifier(name, "color", "android");
        if (id == 0) {
            return def;
        }
        try {
            return ctx.getColor(id);
        } catch (Throwable t) {
            return def;
        }
    }

    static int blend(int a, int b, float f) {
        f = Math.max(0f, Math.min(1f, f));
        int ar = Color.red(a), ag = Color.green(a), ab = Color.blue(a);
        int br = Color.red(b), bg = Color.green(b), bb = Color.blue(b);
        return Color.rgb((int) (ar + (br - ar) * f), (int) (ag + (bg - ag) * f),
                (int) (ab + (bb - ab) * f));
    }

    private static int lighten(int c, float f) {
        return blend(c, 0xFFFFFFFF, f);
    }

    // ---------------------------------------------------------------- 开关

    /**
     * M3E 的开关：拇指不是瞬间移位，而是走过去 —— 用的就是本项目的临界阻尼弹簧。
     * 一个设置页里的开关跟窗口动画共享同一套动力学，这件事本身挺说明问题。
     */
    static final class Pill extends View {

        private final M3 m;
        private final Spring pos = new Spring();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float response = 0.28f;
        private boolean on;
        private long last;
        Compound onChange;

        Pill(M3 m, boolean initial) {
            super(m.ctx);
            this.m = m;
            this.on = initial;
            pos.start(initial ? 1 : 0, 0, initial ? 1 : 0, 0L, response, 1.0);
            // 之前这里只 setClickable(true) 却没给点击监听：触摸被这个 View 吃掉，
            // performClick 什么也不做，于是「只有点文字区域才有反应」。
            setClickable(true);
            setFocusable(true);
            setMinimumWidth(m.dp(52));
            setMinimumHeight(m.dp(40));
            setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggle();
                }
            });
        }

        void toggle() {
            on = !on;
            long now = System.nanoTime();
            pos.retarget(on ? 1 : 0, now, response, 1.0);
            last = now;
            invalidate();
            if (onChange != null) {
                onChange.onChanged(on);
            }
        }

        boolean value() {
            return on;
        }

        @Override
        protected void onDraw(Canvas c) {
            long now = System.nanoTime();
            if (last == 0) {
                last = now;
            }
            pos.evaluate(now);
            if (!pos.isSettled(0.002)) {
                postInvalidateOnAnimation();
            }
            float t = (float) pos.value();
            float w = getWidth(), h = getHeight();
            float radius = h / 2f;
            r.set(0, 0, w, h);
            int track = M3.blend(m.surfaceHigh, m.primary, t);
            paint.setColor(track);
            c.drawRoundRect(r, radius, radius, paint);

            // 拇指：关 = 小圆，开 = 拉长的药丸（M3E 的「形状变化」）
            float thumbW = h * (0.55f + 0.28f * t);
            float thumbH = h * 0.55f;
            float cx = h * 0.5f + (w - h) * t;
            float cy = h / 2f;
            int fg = M3.blend(m.outline, m.onPrimary, t);
            paint.setColor(fg);
            r.set(cx - thumbW / 2f, cy - thumbH / 2f, cx + thumbW / 2f, cy + thumbH / 2f);
            c.drawRoundRect(r, thumbH / 2f, thumbH / 2f, paint);
        }
    }

}
