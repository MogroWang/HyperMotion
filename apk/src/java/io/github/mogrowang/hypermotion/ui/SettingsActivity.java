package io.github.mogrowang.hypermotion.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import io.github.mogrowang.hypermotion.rt.Prefs;

/**
 * 设置界面。没有用 AndroidX / Compose：一个模块的设置页不值得为它拖进一整套依赖，
 * 手写 View 的代价是把一些边距算清楚。
 *
 * <p>写的是模块自己那份 SharedPreferences；注入进程靠 {@code xposedsharedprefs} 读同一份。
 * 改完点右上角「重启作用域」让桌面与 SystemUI 重新加载。
 */
public final class SettingsActivity extends Activity {

    private static final int BG = 0xFFF7F7F8;
    private static final int CARD = 0xFFFFFFFF;
    private static final int TEXT = 0xFF17181A;
    private static final int DIM = 0xFF6B7076;
    private static final int ACCENT = 0xFF2F6BFF;

    private Prefs prefs;
    private LinearLayout content;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = Prefs.local(this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        setContentView(build());
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(24), dp(18), dp(32));
        scroll.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = text("HyperMotion", 26, TEXT, true);
        content.addView(title);
        TextView sub = text("把设计稿的 easeOutExpo 换成会带手指速度的临界阻尼弹簧。\n"
                + "为 HyperOS 3（Android 16）适配，需要 root + LSPosed / Vector。", 13, DIM, false);
        sub.setPadding(0, dp(6), 0, dp(18));
        content.addView(sub);

        // ---- 总开关
        LinearLayout master = card();
        master.addView(switchRow("启用", "关掉后所有进程保持系统原样",
                prefs.raw().getBoolean(Prefs.K_ENABLED, true),
                new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton b, boolean v) {
                        Prefs.write(prefs.raw(), Prefs.K_ENABLED, v);
                        writeThrough();
                    }
                }));
        master.addView(divider());
        master.addView(switchRow("松手带上速度（加法偏移）",
                "不依赖固件类名的那条路：只补一个衰减的误差项，系统曲线继续跑",
                prefs.raw().getBoolean(Prefs.K_ADDITIVE, true),
                new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton b, boolean v) {
                        Prefs.write(prefs.raw(), Prefs.K_ADDITIVE, v);
                        writeThrough();
                    }
                }));
        master.addView(divider());
        master.addView(switchRow("变形（genie）",
                "需要打过补丁的 SurfaceFlinger；未打补丁时退化为轻微拉伸",
                prefs.raw().getBoolean(Prefs.K_GENIE, true),
                new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton b, boolean v) {
                        Prefs.write(prefs.raw(), Prefs.K_GENIE, v);
                        writeThrough();
                    }
                }));
        master.addView(divider());
        master.addView(switchRow("停住判定用滞回",
                "两个阈值，消除拖动途中图标的反复淡入淡出",
                prefs.raw().getBoolean(Prefs.K_HYSTERESIS, true),
                new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton b, boolean v) {
                        Prefs.write(prefs.raw(), Prefs.K_HYSTERESIS, v);
                        writeThrough();
                    }
                }));
        master.addView(divider());
        master.addView(switchRow("详细日志", "排查用。日志在 LSPosed 管理器里看",
                prefs.raw().getBoolean(Prefs.K_VERBOSE, false),
                new CompoundButton.OnCheckedChangeListener() {
                    public void onCheckedChanged(CompoundButton b, boolean v) {
                        Prefs.write(prefs.raw(), Prefs.K_VERBOSE, v);
                        writeThrough();
                    }
                }));
        content.addView(master);

        // ---- 弹簧参数
        LinearLayout spring = card();
        spring.addView(section("弹簧"));
        spring.addView(slider("位置 response", "窗口中心。默认 350 ms",
                Prefs.K_POS_RESPONSE, 0.15f, 0.6f,
                prefs.raw().getFloat(Prefs.K_POS_RESPONSE, 0.35f), "ms", 1000f));
        spring.addView(slider("尺寸 response", "缩放与宽高。默认 350 ms",
                Prefs.K_SCALE_RESPONSE, 0.15f, 0.6f,
                prefs.raw().getFloat(Prefs.K_SCALE_RESPONSE, 0.35f), "ms", 1000f));
        spring.addView(slider("布局 response", "宽高比，决定形变的滞后。默认 420 ms",
                Prefs.K_LAYOUT_RESPONSE, 0.2f, 0.7f,
                prefs.raw().getFloat(Prefs.K_LAYOUT_RESPONSE, 0.42f), "ms", 1000f));
        spring.addView(slider("修正 response", "补速度那个误差项的衰减。默认 280 ms",
                Prefs.K_EXTRA_RESPONSE, 0.12f, 0.5f,
                prefs.raw().getFloat(Prefs.K_EXTRA_RESPONSE, 0.28f), "ms", 1000f));
        content.addView(spring);

        // ---- 停顿判定
        LinearLayout pause = card();
        pause.addView(section("拖动途中的停顿判定"));
        pause.addView(slider("阈值 θ", "低于它就是「停住」。默认 240 px/s",
                Prefs.K_PAUSE_THETA, 60f, 600f,
                prefs.raw().getFloat(Prefs.K_PAUSE_THETA, 240f), " px/s", 1f));
        pause.addView(slider("滞回带 δ", "进与出各偏 δ。默认 60 px/s",
                Prefs.K_PAUSE_DELTA, 10f, 160f,
                prefs.raw().getFloat(Prefs.K_PAUSE_DELTA, 60f), " px/s", 1f));
        content.addView(pause);

        // ---- 演示
        LinearLayout demo = card();
        demo.addView(section("验证"));
        TextView d = text("「运动演示」跑的是同一套引擎：8 个情境、慢放、逐行显示，"
                + "不需要重启系统。先在这里确认观感，再去桌面看注入效果。", 13, DIM, false);
        d.setPadding(0, dp(2), 0, dp(12));
        demo.addView(d);
        Button play = new Button(this);
        play.setText("打开运动演示");
        play.setAllCaps(false);
        play.setTextColor(Color.WHITE);
        GradientDrawable g = new GradientDrawable();
        g.setColor(ACCENT);
        g.setCornerRadius(dp(12));
        play.setBackground(g);
        play.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, DemoActivity.class));
            }
        });
        demo.addView(play, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));
        content.addView(demo);

        // ---- 说明
        LinearLayout about = card();
        about.addView(section("说明"));
        about.addView(text("生效方式：改完开关后重启作用域（桌面 + SystemUI）才生效，"
                + "system_server 里的部分要重启手机。\n\n"
                + "日志：LSPosed / Vector 管理器的日志页，筛 HyperMotion。\n\n"
                + "降级：任一环节连续出错三次，模块会自动退回旁路，效果与未修改的系统相同。",
                13, DIM, false));
        content.addView(about);

        return scroll;
    }

    // ---------------------------------------------------------------- 控件

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(CARD, 16));
        l.setPadding(dp(16), dp(6), dp(16), dp(6));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(14);
        l.setLayoutParams(p);
        return l;
    }

    private TextView section(String s) {
        TextView t = text(s, 13, DIM, true);
        t.setPadding(0, dp(10), 0, dp(6));
        return t;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x11000000);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        v.setLayoutParams(p);
        return v;
    }

    private View switchRow(String title, String sub, boolean value,
                           CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 15, TEXT, false));
        TextView s = text(sub, 12, DIM, false);
        s.setPadding(0, dp(2), 0, 0);
        texts.addView(s);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(value);
        sw.setOnCheckedChangeListener(l);
        row.addView(sw);
        return row;
    }

    private View slider(final String title, String sub, final String key,
                        final float min, final float max, float value,
                        final String unit, final float scale) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, dp(12));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.addView(text(title, 15, TEXT, false), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView read = text(fmt(value * scale, unit), 14, ACCENT, true);
        head.addView(read);
        box.addView(head);

        TextView s = text(sub, 12, DIM, false);
        s.setPadding(0, dp(2), 0, dp(4));
        box.addView(s);

        SeekBar bar = new SeekBar(this);
        bar.setMax(1000);
        bar.setProgress((int) ((value - min) / (max - min) * 1000f));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                float v = min + (max - min) * (p / 1000f);
                read.setText(fmt(v * scale, unit));
                if (fromUser) {
                    Prefs.write(prefs.raw(), key, v);
                }
            }

            public void onStartTrackingTouch(SeekBar sb) {
            }

            public void onStopTrackingTouch(SeekBar sb) {
                writeThrough();
            }
        });
        box.addView(bar);
        return box;
    }

    private static String fmt(float v, String unit) {
        return Math.round(v) + unit;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        }
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void writeThrough() {
        // 注入进程靠 prefs 文件跨进程读，LSPosed 会把这份文件置为世界可读。
        Prefs.makeWorldReadable(this);
    }
}
