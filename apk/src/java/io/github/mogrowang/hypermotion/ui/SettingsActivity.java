package io.github.mogrowang.hypermotion.ui;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.ScrollView;

import io.github.mogrowang.hypermotion.rt.Prefs;

/**
 * 设置页，Material 3 Expressive。
 *
 * <p>写的是模块自己进程里的 {@code hypermotion} group；注入进程通过框架的
 * {@code getRemotePreferences()} 读同一份，所以不需要把 prefs 文件改成世界可读。
 */
public final class SettingsActivity extends Activity {

    private M3 m;
    private SharedPreferences sp;
    private TextView diagView;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        m = new M3(this);
        sp = getSharedPreferences(Prefs.GROUP, MODE_PRIVATE);
        getWindow().setStatusBarColor(m.background);
        getWindow().setNavigationBarColor(m.background);
        getWindow().getDecorView().setSystemUiVisibility(m.dark ? 0
                : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        setContentView(build());
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(m.background);
        scroll.setFillViewport(true);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(m.dp(20), m.dp(28), m.dp(20), m.dp(36));
        scroll.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- Hero
        col.addView(m.display("HyperMotion"));
        LinearLayout badgeRow = new LinearLayout(this);
        badgeRow.setOrientation(LinearLayout.HORIZONTAL);
        badgeRow.setPadding(0, m.dp(10), 0, m.dp(4));
        badgeRow.addView(chip("v1.1.0", m.primaryContainer, m.onPrimaryContainer));
        badgeRow.addView(chip("HyperOS " + hyperOs() + " · Android " + Build.VERSION.SDK_INT,
                m.tertiaryContainer, m.onSurface));
        col.addView(badgeRow);

        TextView sub = m.body("手势动画换成会带手指速度的临界阻尼弹簧：连贯、可打断、可并行。\n"
                + "需要 root + LSPosed / Vector（libxposed API 102）。");
        sub.setPadding(0, m.dp(10), 0, m.dp(6));
        col.addView(sub);

        // ---- 运动
        col.addView(m.section("运动"));
        LinearLayout motion = m.card(m.surface);
        motion.addView(m.row("启用", "关掉后所有进程保持系统原样", bool(Prefs.K_ENABLED, true),
                new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_ENABLED, v);
                    }
                }));
        motion.addView(m.divider());
        motion.addView(m.row("松手带上速度", "加法偏移：只补一个衰减的误差项，系统曲线继续跑。不依赖固件类名",
                bool(Prefs.K_ADDITIVE, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_ADDITIVE, v);
                    }
                }));
        motion.addView(m.divider());
        motion.addView(m.row("接管打开动画", "用弹簧直接驱动图层矩阵，终点取全屏。加法偏移在很多 ROM 上 Δv≈0 看不出变化，只有它才真的替换曲线",
                bool(Prefs.K_TAKEOVER, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_TAKEOVER, v);
                    }
                }));
        motion.addView(m.divider());
        motion.addView(m.row("变形（genie）", "需要配套的 SurfaceFlinger 补丁；没打补丁时退化为轻微拉伸",
                bool(Prefs.K_GENIE, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_GENIE, v);
                    }
                }));
        col.addView(motion);

        // ---- 弹簧
        col.addView(m.section("弹簧"));
        LinearLayout spring = m.card(m.surface);
        spring.addView(m.slider("位置 response", "窗口中心。静止松手时 ω ≈ 1.58λ",
                flt(Prefs.K_POS_RESPONSE, 0.35f), 0.15f, 0.6f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_POS_RESPONSE, v);
                    }
                }));
        spring.addView(m.divider());
        spring.addView(m.slider("尺寸 response", "缩放与宽高",
                flt(Prefs.K_SCALE_RESPONSE, 0.35f), 0.15f, 0.6f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_SCALE_RESPONSE, v);
                    }
                }));
        spring.addView(m.divider());
        spring.addView(m.slider("布局 response", "宽高比，决定形变的滞后",
                flt(Prefs.K_LAYOUT_RESPONSE, 0.42f), 0.2f, 0.7f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_LAYOUT_RESPONSE, v);
                    }
                }));
        spring.addView(m.divider());
        spring.addView(m.slider("修正 response", "补速度那个误差项的衰减，比主飞行短",
                flt(Prefs.K_EXTRA_RESPONSE, 0.28f), 0.12f, 0.5f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_EXTRA_RESPONSE, v);
                    }
                }));
        col.addView(spring);

        // ---- 停顿判定
        col.addView(m.section("拖动途中的停顿判定"));
        LinearLayout pause = m.card(m.surface);
        pause.addView(m.row("滞回", "两个阈值，消除图标在阈值附近反复淡入淡出",
                bool(Prefs.K_HYSTERESIS, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_HYSTERESIS, v);
                    }
                }));
        pause.addView(m.divider());
        pause.addView(m.slider("阈值 θ", "低于它就是「停住」",
                flt(Prefs.K_PAUSE_THETA, 240f), 60f, 600f, " px/s", 1f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_PAUSE_THETA, v);
                    }
                }));
        pause.addView(m.divider());
        pause.addView(m.slider("滞回带 δ", "进与出各偏 δ，幅度小于 2δ 的抖动不改变判定",
                flt(Prefs.K_PAUSE_DELTA, 60f), 10f, 160f, " px/s", 1f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_PAUSE_DELTA, v);
                    }
                }));
        col.addView(pause);

        // ---- 验证
        col.addView(m.section("验证"));
        LinearLayout verify = m.card(m.primaryContainer);
        TextView vt = m.text("运动演示", 16, m.onPrimaryContainer, 600);
        verify.addView(vt);
        TextView vs = m.text("文章图 1 的本地复刻：24 行网格、8 个情境、慢放、逐行显示。"
                + "跑的是同一套引擎，不 root 也能先确认观感。", 12.5f, m.onPrimaryContainer, 400);
        vs.setAlpha(0.85f);
        vs.setPadding(0, m.dp(4), 0, m.dp(14));
        verify.addView(vs);
        verify.addView(m.button("打开运动演示", m.onPrimaryContainer, m.primaryContainer,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        startActivity(new Intent(SettingsActivity.this, DemoActivity.class));
                    }
                }));
        verify.addView(m.gap(m.dp(10)));
        verify.addView(m.row("详细日志", "排查用。日志在 LSPosed / Vector 管理器的日志页，筛 HyperMotion",
                bool(Prefs.K_VERBOSE, false), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_VERBOSE, v);
                    }
                }));
        col.addView(verify);

        // ---- 诊断
        col.addView(m.section("诊断"));
        LinearLayout diag = m.card(m.surfaceHigh);
        diag.addView(m.gap(m.dp(8)));
        diagView = m.mono("读取中…");
        diag.addView(diagView);
        TextView dh = m.text("每秒一次心跳。看不到心跳说明注入没成功；有心跳但「写入 0」说明"
                + "过渡不在我们能看到的那条路径上；写入很多但「修正 0」说明 Δv 本来就接近 0。",
                11.5f, m.onSurfaceVariant, 400);
        dh.setPadding(0, m.dp(8), 0, m.dp(12));
        diag.addView(dh);
        diag.addView(m.button("重启作用域（桌面 + 系统界面）", m.primary, m.onPrimary,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        restartScope();
                    }
                }));
        diag.addView(m.gap(m.dp(12)));
        col.addView(diag);

        // ---- 作用域
        col.addView(m.section("作用域"));
        LinearLayout scope = m.card(m.surfaceHigh);
        scope.addView(m.gap(m.dp(8)));
        scope.addView(m.mono("com.miui.home            系统桌面 —— 必需\n"
                + "com.android.systemui     系统界面 —— 必需\n"
                + "system                   system_server —— 不用勾"));
        TextView st = m.text("勾选后要重启对应进程才生效：桌面 killall com.miui.home，"
                + "系统界面 killall com.android.systemui。子进程（如 :recents）不会被注入。",
                12, m.onSurfaceVariant, 400);
        st.setPadding(0, m.dp(10), 0, m.dp(12));
        scope.addView(st);
        col.addView(scope);

        // ---- 说明
        col.addView(m.section("说明"));
        LinearLayout about = m.card(m.surface);
        about.addView(m.gap(m.dp(8)));
        TextView at = m.body("生效方式：改完开关后重启作用域，system_server 里的部分要重启手机。\n\n"
                + "降级：任一环节连续出错三次，模块自动退回旁路，效果与未修改的系统相同。\n\n"
                + "变形：genie 需要按你自己的固件构建 ksu-hypermotion，见仓库 README。");
        at.setPadding(0, m.dp(4), 0, m.dp(14));
        about.addView(at);
        col.addView(about);

        View foot = m.label("MIT · 设计出自小翁同学丶的同名文章");
        foot.setPadding(m.dp(4), m.dp(8), 0, 0);
        col.addView(foot);

        return scroll;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshDiag();
    }

    /** 从远程设置里读注入进程写下的心跳与计数。 */
    private void refreshDiag() {
        if (diagView == null) {
            return;
        }
        StringBuilder b = new StringBuilder();
        long now = System.currentTimeMillis();
        for (String pkg : new String[]{"com.miui.home", "com.android.systemui"}) {
            long beat = sp.getLong("diag." + pkg + ".beat", 0);
            String text = sp.getString("diag." + pkg + ".text", null);
            b.append(pkg).append('\n');
            if (beat == 0) {
                b.append("  未检测到心跳 —— 模块没启用、框架不是 API 102，或者进程没重启\n");
            } else {
                long age = (now - beat) / 1000;
                b.append("  ").append(age).append(" 秒前").append(text == null ? "" : "\n  " + text.replace("\n", "\n  ")).append('\n');
            }
        }
        diagView.setText(b.toString());
    }

    /**
     * 重启作用域。改完开关必须让目标进程重新加载模块，否则新值读不到。
     * 走 su：模块本身是 root 场景，这个前提总归成立。
     */
    private void restartScope() {
        new Thread(new Runnable() {
            public void run() {
                String out;
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{
                            "su", "-c", "killall com.android.systemui; killall com.miui.home"});
                    int code = p.waitFor();
                    out = code == 0 ? "已重启桌面与系统界面" : "命令退出码 " + code;
                } catch (Throwable t) {
                    out = "需要 root：su 不可用（" + t.getClass().getSimpleName() + "）";
                }
                final String msg = out;
                runOnUiThread(new Runnable() {
                    public void run() {
                        android.widget.Toast.makeText(SettingsActivity.this, msg,
                                android.widget.Toast.LENGTH_LONG).show();
                        refreshDiag();
                    }
                });
            }
        }).start();
    }

    // ---------------------------------------------------------------- 小工具

    private View chip(String s, int bg, int fg) {
        TextView t = m.text(s, 11.5f, fg, 600);
        t.setBackground(m.shape(bg, 999));
        t.setPadding(m.dp(10), m.dp(4), m.dp(10), m.dp(4));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.rightMargin = m.dp(8);
        t.setLayoutParams(p);
        return t;
    }

    private boolean bool(String key, boolean def) {
        return sp.getBoolean(key, def);
    }

    private float flt(String key, float def) {
        return sp.getFloat(key, def);
    }

    private void write(String key, boolean v) {
        Prefs.putBool(sp, key, v);
        // 改完提示一下：注入进程要重启才读到新值。
        toast("已保存；重启作用域后生效");
    }

    private void write(String key, float v) {
        Prefs.putFloat(sp, key, v);
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    private String hyperOs() {
        for (String k : new String[]{"ro.mi.os.version.name", "ro.miui.ui.version.name"}) {
            try {
                Class<?> c = Class.forName("android.os.SystemProperties");
                Object v = c.getMethod("get", String.class, String.class).invoke(null, k, "");
                if (v != null && String.valueOf(v).length() > 0) {
                    return String.valueOf(v);
                }
            } catch (Throwable ignored) {
            }
        }
        return "?";
    }
}
