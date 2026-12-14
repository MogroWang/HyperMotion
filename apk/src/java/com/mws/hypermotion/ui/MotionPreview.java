package com.mws.hypermotion.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import com.mws.hypermotion.core.GestureProgress;
import com.mws.hypermotion.core.Rect;
import com.mws.hypermotion.core.Spring;
import com.mws.hypermotion.core.WindowPath;

/**
 * 手感预览：一小块屏幕上循环播放「打开 / 收进图标」，改了滑块不用回演示页去看。
 *
 * <h3>为什么不做成第二个演示页</h3>
 * 演示页是诊断工具：24 行物理网格、8 个情境、脚下能拖。这里只回答一个问题 —— <b>当前这组
 * response 摸起来快不快</b>。所以：一个窗口、一条进度、两根弹簧，其余全砍掉。
 *
 * <h3>它为什么能代表真机</h3>
 * 用的是和运行时同一份代码：{@link Spring}（闭式解、临界阻尼）、{@link WindowPath}
 * （进度 → 矩形、内容淡出、图标淡入、圆角过渡）。参数只有「response」，由设置里的
 * 动画速度换算过来。**不要**在这里另写一条缓动曲线 —— 那预览就和真机不一样了。
 *
 * <h3>循环</h3>
 * 收 → 停 0.35 s → 开 → 停 0.9 s → 收 …… 点一下画面可以暂停/继续（按钮在卡片标题上）。
 * 暂停时保留当前进度，方便盯着某一帧看形状。
 */
final class MotionPreview extends View {

    /** 打开 / 收起各用一根弹簧，避免上一次的残余速度把预览甩飞。 */
    private final Spring spring = new Spring();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final Path glyph = new Path();
    private final Rect full = new Rect();
    private final Rect iconR = new Rect();
    private final Rect rect = new Rect();
    private final RectF tmp = new RectF();
    private final M3 m;

    private boolean playing = true;
    private float p = 1f;
    private float speed = 1f;
    private long lastT;
    private long phaseSince;
    /** 0 收 → 1 停（收）→ 2 开 → 3 停（开）。 */
    private int phase = 1;

    private static final long HOLD_CLOSED = 350_000_000L;
    private static final long HOLD_OPEN = 900_000_000L;
    private static final double DAMPING = 1.0;

    MotionPreview(Context c, M3 m) {
        super(c);
        this.m = m;
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        txt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        txt.setTextAlign(Paint.Align.CENTER);
        setContentDescription("手感预览");
        setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                toggle();
            }
        });
    }

    /** 由「动画速度」滑块调用：> 1 更快。response 与它成反比。 */
    void setSpeed(float s) {
        this.speed = s <= 0.05f ? 1f : s;
    }

    boolean playing() {
        return playing;
    }

    void toggle() {
        playing = !playing;
        if (playing) {
            lastT = 0;
            // 继续时从当前进度接着走，不要跳回起点。
            spring.start(p, 0, phase == 2 ? 0 : 1, System.nanoTime(), response(), DAMPING);
            phaseSince = System.nanoTime();
        }
        invalidate();
    }

    private double response() {
        // 与 Prefs 的默认 positionResponse 同量级：0.42 s / 速度倍率。
        return 0.42 / speed;
    }

    @Override
    protected void onDetachedFromWindow() {
        playing = false;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        float padX = m.dpf(30);
        float padY = m.dpf(10);
        full.set(padX, padY, w - padX, h - padY);
        float iconSize = Math.max(m.dpf(26), h * 0.26f);
        float cx = w / 2f;
        float cy = full.bottom - iconSize * 0.10f - iconSize / 2f;
        iconR.set(cx - iconSize / 2f, cy - iconSize / 2f,
                cx + iconSize / 2f, cy + iconSize / 2f);
    }

    @Override
    protected void onDraw(Canvas c) {
        long now = System.nanoTime();
        if (playing) {
            step(now);
        }
        drawPhone(c);
        float radius = WindowPath.cornerRadius(m.dpf(13), iconR.width() * 0.12f, p);

        drawIcon(c, WindowPath.iconAlpha(p));
        // 窗口：进度 → 矩形，内容按圆角裁剪，透明度由 contentAlpha 决定 —— 全部与真机同一套曲线。
        WindowPath.rectAt(full, iconR, p, rect);
        int alpha = Math.round(255f * WindowPath.contentAlpha(p));
        if (alpha > 2 && rect.width() > 1 && rect.height() > 1) {
            c.save();
            clip.reset();
            clip.addRoundRect(rect.left, rect.top, rect.right, rect.bottom, radius, radius,
                    Path.Direction.CW);
            c.clipPath(clip);
            drawContent(c, rect, alpha);
            c.restore();
        }
        if (playing) {
            postInvalidateOnAnimation();
        }
    }

    /** 一段循环：收 → 停 → 开 → 停。 */
    private void step(long now) {
        if (lastT == 0) {
            lastT = now;
            phaseSince = now;
            spring.start(p, 0, phase == 2 ? 0 : 1, now, response(), DAMPING);
        }
        lastT = now;
        if (phase == 0 || phase == 2) {
            spring.evaluate(now);
            p = GestureProgress.clamp01((float) spring.value());
            if (spring.isSettled(0.004) || now - phaseSince > 2_000_000_000L) {
                p = phase == 0 ? 1f : 0f;
                phase = phase == 0 ? 1 : 3;
                phaseSince = now;
            }
            return;
        }
        long hold = phase == 1 ? HOLD_CLOSED : HOLD_OPEN;
        if (now - phaseSince >= hold) {
            phase = phase == 1 ? 2 : 0;
            phaseSince = now;
            spring.start(p, 0, phase == 0 ? 1 : 0, now, response(), DAMPING);
        }
    }

    /** 小手机：深色底 + 一点光，让浅色窗口看得清。 */
    private void drawPhone(Canvas c) {
        fill.setShader(new LinearGradient(0, 0, 0, getHeight(),
                new int[]{0xFF20242F, 0xFF333A4C, 0xFF1B1E27},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        tmp.set(0, 0, getWidth(), getHeight());
        c.drawRoundRect(tmp, m.dpf(14), m.dpf(14), fill);
        fill.setShader(new RadialGradient(getWidth() * 0.72f, getHeight() * 0.3f,
                getWidth() * 0.5f, 0x33FFC98A, 0x00000000, Shader.TileMode.CLAMP));
        c.drawRoundRect(tmp, m.dpf(14), m.dpf(14), fill);
        fill.setShader(null);

        // 底部的「家」：一条小白条，暗示这是手势的落点。
        fill.setColor(0x55FFFFFF);
        float bw = getWidth() * 0.30f;
        float bh = Math.max(m.dpf(3), getHeight() * 0.018f);
        float by = getHeight() - bh - m.dpf(5);
        tmp.set(getWidth() / 2f - bw / 2f, by, getWidth() / 2f + bw / 2f, by + bh);
        c.drawRoundRect(tmp, bh / 2f, bh / 2f, fill);
    }

    /** 图标：与真机演示同一个形状（圆角方块 + 字形），透明度由 iconAlpha 给。 */
    private void drawIcon(Canvas c, float alpha) {
        if (alpha <= 0.01f) {
            return;
        }
        float r = iconR.width() / 2f;
        tmp.set(iconR.left, iconR.top, iconR.right, iconR.bottom);
        fill.setColor(m.primary);
        fill.setAlpha((int) (255 * alpha));
        c.drawRoundRect(tmp, r * 0.30f, r * 0.30f, fill);
        fill.setColor(0xFFFFFFFF);
        fill.setAlpha((int) (235 * alpha));
        glyph.reset();
        float icx = (iconR.left + iconR.right) / 2f;
        float icy = (iconR.top + iconR.bottom) / 2f;
        glyph.moveTo(icx, icy - r * 0.40f);
        glyph.lineTo(icx + r * 0.42f, icy + r * 0.32f);
        glyph.lineTo(icx - r * 0.42f, icy + r * 0.32f);
        glyph.close();
        c.drawPath(glyph, fill);
        fill.setAlpha(255);
    }

    /** 窗口内容：几块色带，够看出「是一屏东西」就行。 */
    private void drawContent(Canvas c, Rect r, int alpha) {
        fill.setColor(0xFFF7F9FF);
        fill.setAlpha(alpha);
        c.drawRect(r.left, r.top, r.right, r.bottom, fill);
        float x = r.left + r.width() * 0.12f;
        float w = r.width() * 0.76f;
        float y = r.top + r.height() * 0.22f;
        fill.setColor(0xFF2B3550);
        fill.setAlpha((int) (alpha * 0.85f));
        c.drawRoundRect(x, y, x + w * 0.46f, y + r.height() * 0.05f,
                r.height() * 0.025f, r.height() * 0.025f, fill);
        fill.setColor(0xFFD8DFEC);
        fill.setAlpha(alpha);
        for (int i = 0; i < 3; i++) {
            float yy = y + r.height() * (0.16f + i * 0.13f);
            c.drawRoundRect(x, yy, x + w, yy + r.height() * 0.035f,
                    r.height() * 0.018f, r.height() * 0.018f, fill);
        }
        fill.setColor(0xFF9FB0C8);
        fill.setAlpha((int) (alpha * 0.9f));
        c.drawRoundRect(x, r.bottom - r.height() * 0.20f, x + w, r.bottom - r.height() * 0.14f,
                r.height() * 0.03f, r.height() * 0.03f, fill);
        fill.setAlpha(255);
    }
}
