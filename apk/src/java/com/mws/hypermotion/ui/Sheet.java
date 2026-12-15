package com.mws.hypermotion.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 自定义弹窗（底部卡片），替代系统 {@code AlertDialog} / {@code ProgressDialog}。
 *
 * <h3>为什么不用原生的</h3>
 * 原生对话框跟应用的 M3E 视觉是两套东西：直角、系统按钮、灰底、字号不受控。这个模块的设置页
 * 全部是自己画的（{@link M3}），弹窗跟着系统走就会很跳。这里只用 {@link Dialog} 拿一个窗口，
 * 里面全部用 M3 的组件与圆角，进出带位移动画。
 *
 * <h3>用法</h3>
 * <pre>
 *   Sheet.confirm(this, m, "重启手机？", "……", "重启", new Runnable() { … }).show();
 *   Sheet.choice(this, m, "下载代理", names, checked, c).show();
 *   Sheet.progress(this, m, "下载 v1.0.0-beta.6").show();   // 拿返回值的 setProgress
 * </pre>
 *
 * <p>所有弹窗都靠 {@link #dismiss()} 关闭，按钮点击后自动关。返回的 {@link Sheet} 可以继续
 * 调 {@code setBody} / {@code setProgress}。
 */
final class Sheet {

    private final Dialog dialog;
    private final M3 m;
    private final LinearLayout card;
    private final LinearLayout items;
    private final LinearLayout actions;
    private final TextView titleView;
    private final TextView bodyView;
    private final TextView progressText;
    private final View progressTrack;
    private final View progressFill;
    private Runnable onCancel;

    private Sheet(Activity a, M3 m) {
        this.m = m;
        Context c = a;
        dialog = new Dialog(c);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = 0.5f;
            w.setAttributes(lp);
        }

        FrameLayout root = new FrameLayout(c);
        root.setPadding(m.dp(12), 0, m.dp(12), m.dp(12));

        card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = m.shape(m.surfaceHigh, 26);
        bg.setStroke(Math.max(1, m.dp(0.6f)), m.outline);
        card.setBackground(bg);
        card.setPadding(m.dp(20), m.dp(18), m.dp(20), m.dp(14));

        titleView = m.title("");
        titleView.setVisibility(View.GONE);
        card.addView(titleView);

        bodyView = m.body("");
        bodyView.setVisibility(View.GONE);
        bodyView.setPadding(0, m.dp(8), 0, m.dp(2));
        card.addView(bodyView);

        items = new LinearLayout(c);
        items.setOrientation(LinearLayout.VERTICAL);
        items.setPadding(0, m.dp(6), 0, 0);
        card.addView(items);

        // 进度条：一根细轨道 + 一根填充，宽度在 setProgress 里按比例改。
        FrameLayout track = new FrameLayout(c);
        progressTrack = track;
        GradientDrawable trackBg = m.shape(m.surface, 99);
        track.setBackground(trackBg);
        progressFill = new View(c);
        GradientDrawable fillBg = m.shape(m.primary, 99);
        progressFill.setBackground(fillBg);
        track.addView(progressFill, new FrameLayout.LayoutParams(0, m.dp(6)));
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, m.dp(6));
        tp.topMargin = m.dp(14);
        track.setLayoutParams(tp);
        track.setVisibility(View.GONE);
        card.addView(track);

        progressText = m.label("");
        progressText.setVisibility(View.GONE);
        progressText.setPadding(0, m.dp(8), 0, 0);
        card.addView(progressText);

        actions = new LinearLayout(c);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, m.dp(16), 0, 0);
        card.addView(actions);

        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.BOTTOM;
        root.addView(card, cp);

        ScrollView scroll = new ScrollView(c);
        scroll.setFillViewport(true);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(scroll);
        Window dw = dialog.getWindow();
        if (dw != null) {
            dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dw.setGravity(Gravity.BOTTOM);
        }
        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            public void onShow(android.content.DialogInterface d) {
                animateIn();
            }
        });
    }

    static Sheet build(Activity a, M3 m) {
        return new Sheet(a, m);
    }

    /** 一段说明 + 两个按钮。{@code primaryLabel} 为 null 时只留「取消」。 */
    static Sheet confirm(Activity a, M3 m, String title, String body, String primaryLabel,
                         final Runnable onPrimary) {
        final Sheet s = new Sheet(a, m);
        s.setTitle(title);
        s.setBody(body);
        s.addAction("取消", false, new Runnable() {
            public void run() {
            }
        });
        if (primaryLabel != null) {
            s.addAction(primaryLabel, true, onPrimary);
        }
        return s;
    }

    /** 纯提示（只有「知道了」一个按钮），用于显示安装结果或失败原因。 */
    static Sheet alert(Activity a, M3 m, String title, String body) {
        final Sheet s = new Sheet(a, m);
        s.setTitle(title);
        s.setBody(body);
        s.addAction("知道了", true, new Runnable() {
            public void run() {
            }
        });
        return s;
    }

    /** 单选列表（代理前缀那种）。 */
    static Sheet choice(Activity a, M3 m, String title, String[] labels, int checked,
                        final M3.IntC onPick) {
        return list(a, m, title, labels, checked, onPick);
    }

    /** 普通列表（版本列表那种）。 */
    static Sheet list(Activity a, M3 m, String title, String[] labels, int checked,
                      final M3.IntC onPick) {
        final Sheet s = new Sheet(a, m);
        s.setTitle(title);
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            final boolean on = i == checked;
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(m.shape(on ? m.primaryContainer : m.surface, 14));
            row.setPadding(m.dp(14), m.dp(12), m.dp(14), m.dp(12));
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rp.topMargin = m.dp(6);
            row.setLayoutParams(rp);
            TextView tv = m.body(labels[i]);
            tv.setTextColor(on ? m.onPrimaryContainer : m.onSurface);
            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f);
            row.addView(tv, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (on) {
                TextView tick = m.label("✓");
                tick.setTextColor(m.primary);
                row.addView(tick);
            }
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    s.dismiss();
                    if (onPick != null) {
                        onPick.onChanged(index);
                    }
                }
            });
            s.items.addView(row);
        }
        s.addAction("取消", false, new Runnable() {
            public void run() {
            }
        });
        return s;
    }

    /** 进度卡片（下载用）。{@link #setProgress(int)} 推动它。 */
    static Sheet progress(Activity a, M3 m, String title) {
        Sheet s = new Sheet(a, m);
        s.setTitle(title);
        s.progressTrack.setVisibility(View.VISIBLE);
        s.progressText.setVisibility(View.VISIBLE);
        s.progressText.setText("准备中…");
        s.addAction("取消", false, new Runnable() {
            public void run() {
            }
        });
        return s;
    }

    Sheet setTitle(String t) {
        titleView.setText(t);
        titleView.setVisibility(t == null || t.length() == 0 ? View.GONE : View.VISIBLE);
        return this;
    }

    Sheet setBody(String t) {
        bodyView.setText(t == null ? "" : t);
        bodyView.setVisibility(t == null || t.length() == 0 ? View.GONE : View.VISIBLE);
        return this;
    }

    /** 0…100。传 -1 表示不确定进度（只显示文字）。 */
    Sheet setProgress(int percent) {
        int width = progressTrack.getWidth();
        if (percent < 0) {
            progressText.setText("下载中…");
            return this;
        }
        progressText.setText(percent + "%");
        ViewGroup.LayoutParams lp = progressFill.getLayoutParams();
        lp.width = width > 0 ? Math.max(2, width * Math.min(100, percent) / 100) : 0;
        progressFill.setLayoutParams(lp);
        return this;
    }

    /** 进度卡片上的文字（下载出错时改成一句话）。 */
    Sheet setProgressText(String s) {
        progressText.setText(s);
        return this;
    }

    /** 取消按钮做什么（进度卡片用它中断下载）。 */
    Sheet onCancel(Runnable r) {
        this.onCancel = r;
        return this;
    }

    private void addAction(String label, boolean primary, final Runnable r) {
        View b = m.button(label, primary ? m.primary : Color.TRANSPARENT,
                primary ? m.onPrimary : m.onSurfaceVariant, new View.OnClickListener() {
                    public void onClick(View v) {
                        dismiss();
                        if (r != null) {
                            r.run();
                        }
                    }
                });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = m.dp(8);
        actions.addView(b, lp);
    }

    Sheet show() {
        try {
            dialog.show();
            Window w = dialog.getWindow();
            if (w != null) {
                w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        } catch (Throwable ignored) {
        }
        return this;
    }

    void dismiss() {
        if (onCancel != null) {
            Runnable r = onCancel;
            onCancel = null;
            r.run();
        }
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    boolean showing() {
        try {
            return dialog.isShowing();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 从底部推上来：卡片位移 + 淡入，160–220 ms。 */
    private void animateIn() {
        card.setTranslationY(m.dpf(26));
        card.setAlpha(0f);
        card.animate().translationY(0f).alpha(1f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }
}
