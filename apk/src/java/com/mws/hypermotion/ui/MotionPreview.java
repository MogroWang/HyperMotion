package com.mws.hypermotion.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

import com.mws.hypermotion.core.Genie;
import com.mws.hypermotion.core.GenieMesh;
import com.mws.hypermotion.core.GestureProgress;
import com.mws.hypermotion.core.MotionSpec;
import com.mws.hypermotion.core.Rect;
import com.mws.hypermotion.core.WindowMotion;
import com.mws.hypermotion.core.WindowPath;
import com.mws.hypermotion.rt.Prefs;

/**
 * 手感预览：一小块屏幕上循环播放「打开 → 停 → 收进图标」，改了滑块不用回演示页去看。
 *
 * <h3>为什么不做成第二个演示页</h3>
 * 演示页是诊断工具：24 行物理网格、8 个情境、脚下能拖、逐行显示。这里只回答一个问题 ——
 * <b>当前这组参数摸起来快不快、形状对不对</b>。所以：一个窗口、一次打开、一次收起，其余全砍掉。
 *
 * <h3>它为什么能代表真机</h3>
 * 用的是和运行时、和演示页同一份代码：{@link WindowMotion}（三组弹簧、24 行、可打断）、
 * {@link Genie}（打开 0.231 全部弹簧、关闭 0.45 只作用于水平、远端因子封顶 1）、
 * {@link GenieMesh}（两行模型 → 绘制顶点）、{@link WindowPath}（进度 → 内容淡出、图标淡入、
 * 圆角过渡）；参数直接读设置页那三根 response，再按「动画速度」整体缩放。
 * <b>不要</b>在这里另写一条缓动曲线或另摆一个矩形 —— 预览与真机不一致比没有预览更糟。
 *
 * <h3>循环</h3>
 * 停（收）0.35 s → 开 → 停（开）0.9 s → 收 → 停（收）…… 点一下画面可以暂停/继续。
 * 预览有自己的时钟：暂停时它不走，所以继续时不会跳一帧，当前进度也不清。
 */
final class MotionPreview extends View {

    /** 与演示页同一套网格：24 行物理网格、绘制时加密到 48 行。 */
    private static final int ROWS = 24;
    private static final int MESH_ROWS = 48;
    private static final int MESH_COLS = 6;

    private static final long HOLD_CLOSED_NS = 350_000_000L;
    private static final long HOLD_OPEN_NS = 900_000_000L;
    /** 一段飞行的兜底时长：弹簧再怎么拖也不能卡在这里。 */
    private static final long FLIGHT_LIMIT_NS = 2_000_000_000L;
    /** 单帧最长推进：掉帧或从暂停回来时不跳。 */
    private static final long MAX_STEP_NS = 50_000_000L;

    /** 0 停在图标 / 1 正在打开 / 2 停在全屏 / 3 正在收起。 */
    private int phase = 0;

    private final WindowMotion motion = new WindowMotion(ROWS);
    private final MotionSpec spec = new MotionSpec();

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clip = new Path();
    private final Path glyph = new Path();
    private final Rect full = new Rect();
    private final Rect iconR = new Rect();
    private final RectF tmp = new RectF();
    private final float[] mesh = new float[(MESH_ROWS + 1) * (MESH_COLS + 1) * 2];
    private final M3 m;

    /** 窗口内容：只画一次，之后每帧只算顶点（与演示页同一条路）。 */
    private Bitmap content;

    /** 预览自己的时钟（ns）：暂停时不走。 */
    private long tau;
    private long lastReal;
    private long phaseSince;

    private boolean playing = true;
    private float speed = 1f;
    /** 进度：0 全屏 … 1 图标，由窗口宽度反推（与演示页同一个函数）。 */
    private float p = 1f;

    MotionPreview(Context c, M3 m) {
        super(c);
        this.m = m;
        fill.setStyle(Paint.Style.FILL);
        glyph.setFillType(Path.FillType.WINDING);
        setContentDescription("手感预览");
        setOnClickListener(new OnClickListener() {
            public void onClick(View v) {
                toggle();
            }
        });
    }

    /** 由「动画速度」滑块调用：> 1 更快。response 与它成反比（与运行时同一条式子）。 */
    void setSpeed(float s) {
        this.speed = s <= 0.05f ? 1f : s;
    }

    boolean playing() {
        return playing;
    }

    /** 暂停 / 继续。暂停只停时钟，当前进度与形状都留在原处。 */
    void toggle() {
        playing = !playing;
        lastReal = 0;
        invalidate();
    }

    /**
     * 与注入路径同一组参数：设置页那三根 response，按「动画速度」整体缩放
     * （见 {@code rt/Prefs.effective*Response}，这里只是用本地这份速度倍率）。
     */
    private WindowMotion.Params params() {
        Prefs pf = Prefs.local(getContext());
        double k = Math.max(0.2f, speed);
        return new WindowMotion.Params(
                new WindowMotion.SpringParams(1.0, clamp(pf.posResponse() / k, 0.08, 1.2)),
                new WindowMotion.SpringParams(1.0, clamp(pf.scaleResponse() / k, 0.08, 1.2)),
                new WindowMotion.SpringParams(1.0, clamp(pf.layoutResponse() / k, 0.08, 1.4)));
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    @Override
    protected void onDetachedFromWindow() {
        lastReal = 0;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (w <= 0 || h <= 0) {
            return;
        }
        float padX = m.dpf(30);
        float padY = m.dpf(10);
        full.set(padX, padY, w - padX, h - padY);
        float iconSize = Math.max(m.dpf(26), h * 0.26f);
        float cx = w / 2f;
        float cy = full.bottom - iconSize * 0.10f - iconSize / 2f;
        iconR.set(cx - iconSize / 2f, cy - iconSize / 2f,
                cx + iconSize / 2f, cy + iconSize / 2f);
        if (content != null) {
            content.recycle();
            content = null;
        }
        // 尺寸变了：把窗口放回图标上，循环从头开始。
        phase = 0;
        phaseSince = tau;
        motion.start(new Rect(iconR), new Rect(iconR), 0, 0, 0, tau, params(), 0.0, true, spec);
        motion.evaluate(tau, spec);
        p = 1f;
    }

    @Override
    protected void onDraw(Canvas c) {
        if (playing) {
            advance();
        }
        drawPhone(c);
        if (full.isEmpty() || iconR.isEmpty()) {
            return;
        }
        float radius = WindowPath.cornerRadius(m.dpf(13), iconR.width() * 0.12f, p);
        drawIcon(c, WindowPath.iconAlpha(p));

        // 窗口：进度 → 内容不透明度与圆角，形状来自 24 行的模型（两行 → 网格顶点）。
        Rect r = motion.rect;
        int alpha = Math.round(255f * WindowPath.contentAlpha(p));
        if (alpha > 2 && r.width() > 1.5f && r.height() > 1.5f) {
            ensureContent();
            float[] shape = motion.genieShape();
            int n = GenieMesh.verts(mesh, r.left, r.top, r.width(), r.height(),
                    shape[0], shape[2], shape[1], shape[3], motion.genieSign,
                    MESH_COLS, MESH_ROWS);
            boolean warped = false;
            if (n > 0 && content != null && !content.isRecycled()) {
                clip.reset();
                clip.addRoundRect(r.left, r.top, r.right, r.bottom, radius, radius,
                        Path.Direction.CW);
                c.save();
                c.clipPath(clip);
                bmpPaint.setAlpha(alpha);
                try {
                    c.drawBitmapMesh(content, MESH_COLS, MESH_ROWS, mesh, 0, null, 0, bmpPaint);
                    warped = true;
                } catch (Throwable t) {
                    // 个别 GPU 上 drawBitmapMesh 会抛：退回纯色矩形，别让预览消失。
                    warped = false;
                }
                bmpPaint.setAlpha(255);
                c.restore();
            }
            if (!warped) {
                fill.setShader(null);
                fill.setColor(0xFFF7F9FF);
                fill.setAlpha(alpha);
                tmp.set(r.left, r.top, r.right, r.bottom);
                c.drawRoundRect(tmp, radius, radius, fill);
                fill.setAlpha(255);
            }
        }
        if (playing) {
            postInvalidateOnAnimation();
        }
    }

    // ---------------------------------------------------------------- 循环

    /** 推进预览时钟并按相位驱动 {@link WindowMotion}。 */
    private void advance() {
        long now = System.nanoTime();
        if (lastReal == 0) {
            lastReal = now;
        }
        long dt = now - lastReal;
        if (dt < 0) {
            dt = 0;
        }
        if (dt > MAX_STEP_NS) {
            dt = MAX_STEP_NS;
        }
        lastReal = now;
        tau += dt;
        step();
    }

    private void step() {
        switch (phase) {
            case 0:
                if (tau - phaseSince >= HOLD_CLOSED_NS) {
                    fly(true);
                }
                break;
            case 1:
                motion.evaluate(tau, spec);
                if (motion.isSettled(spec) || tau - phaseSince > FLIGHT_LIMIT_NS) {
                    phase = 2;
                    phaseSince = tau;
                }
                break;
            case 2:
                if (tau - phaseSince >= HOLD_OPEN_NS) {
                    fly(false);
                }
                break;
            default:
                motion.evaluate(tau, spec);
                if (motion.isSettled(spec) || tau - phaseSince > FLIGHT_LIMIT_NS) {
                    phase = 0;
                    phaseSince = tau;
                }
                break;
        }
        p = GestureProgress.fromWidth((float) motion.width(), full.width(), iconR.width());
    }

    /**
     * 开始一段飞行。起点与终点和演示页一致（图标 ⇄ 全屏），g 给的是<b>原始值</b>：
     * 打开时取反是 {@link WindowMotion} 自己的事（它知道方向），这里不要自己乘 −1。
     */
    private void fly(boolean opening) {
        WindowMotion.Params ps = params();
        double g = Prefs.local(getContext()).genie() ? Genie.g(iconR.centerY(), full) : 0;
        Rect from = opening ? new Rect(iconR) : new Rect(full);
        Rect to = opening ? new Rect(full) : new Rect(iconR);
        motion.start(from, to, 0, 0, 0, tau, ps, g, opening, spec);
        motion.evaluate(tau, spec);
        phase = opening ? 1 : 3;
        phaseSince = tau;
    }

    // ---------------------------------------------------------------- 绘制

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
        fill.setShader(null);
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

    /** 窗口内容：只画一次成位图，之后每帧只做网格变形。 */
    private void ensureContent() {
        int w = Math.max(2, Math.round(full.width()));
        int h = Math.max(2, Math.round(full.height()));
        float k = Math.min(1f, 360f / w);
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

    /** 一屏像样的内容：标题条、三条列表、底部按钮。 */
    private void drawContent(Canvas c, float w, float h) {
        fill.setShader(new LinearGradient(0, 0, 0, h, 0xFFFCFDFF, 0xFFEDF1F8,
                Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, fill);
        fill.setShader(null);

        fill.setColor(0xFF2B3550);
        float barH = Math.max(2f, h * 0.075f);
        tmp.set(w * 0.12f, h * 0.16f, w * 0.48f, h * 0.16f + barH);
        c.drawRoundRect(tmp, barH / 2f, barH / 2f, fill);

        fill.setColor(0xFFD8DFEC);
        for (int i = 0; i < 3; i++) {
            float y = h * (0.38f + i * 0.16f);
            float bh = Math.max(1.5f, h * 0.055f);
            tmp.set(w * 0.12f, y, w * 0.88f, y + bh);
            c.drawRoundRect(tmp, bh / 2f, bh / 2f, fill);
        }

        fill.setColor(0xFF9FB0C8);
        float bhh = Math.max(1.5f, h * 0.065f);
        tmp.set(w * 0.12f, h * 0.86f, w * 0.88f, h * 0.86f + bhh);
        c.drawRoundRect(tmp, bhh / 2f, bhh / 2f, fill);
    }
}
