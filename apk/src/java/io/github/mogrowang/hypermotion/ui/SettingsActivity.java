package io.github.mogrowang.hypermotion.ui;

import android.app.Activity;
import android.app.ActivityManager;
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
 *
 * <p>1.3.0 起分成两层：<b>基础</b>给只想调观感的人（风格预设、整体速度、跟手强度、变形开关、
 * 重启作用域），<b>高级设置</b>收着原来的那些开关与四根 response。预设写的就是那四根 response，
 * 所以两层不会各说各话 —— 动过高级滑块，预设自动变成「自定义」。
 */
public final class SettingsActivity extends Activity {

    private M3 m;
    private SharedPreferences sp;
    private TextView diagView;
    private android.os.Handler poll;
    /** 缓存的 root 探测结果：确认框要显示它，别每次开框都再探一遍（一次 4 秒）。 */
    private RootShell.Result rootProbe;
    /** 上一次「重启作用域」的完整结果（Toast 装不下，放进诊断卡片）。 */
    private String lastRestart;
    /** 缓存的 root 探测结果：确认框要显示它，别每次开框都再探一遍（一次 4 秒）。 */
    private M3.Segmented presetView;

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
        badgeRow.addView(chip("v" + versionName(), m.primaryContainer, m.onPrimaryContainer));
        badgeRow.addView(chip("HyperOS " + hyperOs() + " · Android " + Build.VERSION.SDK_INT,
                m.tertiaryContainer, m.onSurface));
        col.addView(badgeRow);

        TextView sub = m.body("手势动画换成会带手指速度的临界阻尼弹簧：连贯、可打断、可并行。\n"
                + "需要 root + LSPosed / Vector（libxposed API 102）。");
        sub.setPadding(0, m.dp(10), 0, m.dp(6));
        col.addView(sub);

        // ---- 基础
        col.addView(m.section("基础"));
        LinearLayout basic = m.card(m.surface);
        basic.addView(m.row("启用", "关掉后所有进程保持系统原样（只留旁路记录）",
                bool(Prefs.K_ENABLED, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_ENABLED, v);
                    }
                }));
        basic.addView(m.divider());

        TextView styleTitle = m.title("风格");
        styleTitle.setPadding(0, m.dp(14), 0, m.dp(2));
        basic.addView(styleTitle);
        TextView styleSub = m.body("预设会直接改写高级设置里的四根 response；自己动过滑块就变成「自定义」。");
        styleSub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        styleSub.setPadding(0, m.dp(2), 0, m.dp(8));
        basic.addView(styleSub);
        presetView = new M3.Segmented(m, Prefs.PRESET_NAMES, preset());
        presetView.onChange = new M3.IntC() {
            public void onChanged(int index) {
                Prefs.applyPreset(sp, index);
                toast("已保存；重启作用域后生效");
            }
        };
        basic.addView(presetView);
        basic.addView(m.divider());

        basic.addView(m.slider("动画速度", "整体快慢。越大越快，1.00× 是默认值",
                flt(Prefs.K_SPEED, 1f), 0.6f, 1.6f, "×", 100f, new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_SPEED, v);
                    }
                }));
        basic.addView(m.divider());
        basic.addView(m.slider("跟手强度", "松手时交给弹簧的速度占「窗口在屏幕上的速度」的比例。"
                        + "0% 就是系统原来的曲线，100% 是文章的做法",
                flt(Prefs.K_VELOCITY_GAIN, 1f), 0f, 1.5f, "%", 100f, new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_VELOCITY_GAIN, v);
                    }
                }));
        basic.addView(m.divider());
        basic.addView(m.row("窗口变形（漏斗）", "需要配套的 SurfaceFlinger 补丁；没打补丁时自动不写，"
                        + "窗口以矩形飞行",
                bool(Prefs.K_GENIE, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_GENIE, v);
                    }
                }));
        basic.addView(m.divider());
        basic.addView(m.gap(m.dp(6)));
        basic.addView(m.button("重启作用域（桌面 + 系统界面）", m.primary, m.onPrimary,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        confirmRestart();
                    }
                }));
        // 1.3.0 起窗口过渡写在 system_server 里，那个进程重启不了 —— 得说清楚，别让人以为按钮坏了。
        TextView restartNote = m.body("只重启桌面与系统界面。system_server 里的那部分（窗口过渡）"
                + "要重启手机才生效。");
        restartNote.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        restartNote.setPadding(0, m.dp(8), 0, 0);
        basic.addView(restartNote);
        basic.addView(m.gap(m.dp(8)));
        col.addView(basic);

        // ---- 高级设置（折叠）
        col.addView(m.section("高级设置"));
        LinearLayout adv = m.card(m.surfaceHigh);
        final LinearLayout advBody = new LinearLayout(this);
        advBody.setOrientation(LinearLayout.VERTICAL);
        final TextView advHead = m.title("展开高级设置");
        advHead.setPadding(0, m.dp(14), 0, m.dp(14));
        advHead.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean show = advBody.getVisibility() != View.VISIBLE;
                advBody.setVisibility(show ? View.VISIBLE : View.GONE);
                advHead.setText(show ? "收起高级设置" : "展开高级设置");
            }
        });
        adv.addView(advHead);
        advBody.setVisibility(View.GONE);
        adv.addView(advBody);
        buildAdvanced(advBody);
        col.addView(adv);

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
        col.addView(verify);

        // ---- 诊断
        col.addView(m.section("诊断"));
        LinearLayout diag = m.card(m.surfaceHigh);
        diag.addView(m.gap(m.dp(8)));
        diagView = m.mono("读取中…");
        diag.addView(diagView);
        TextView dh = m.text("这里每秒刷新一次，分两件事看：\n"
                + "「装入」说明框架把模块放进了那个进程，「存活」每 2 秒一次；\n"
                + "「最后一帧」只在有东西真的在动时才前进 —— 桌面空闲时它本来是停着的，"
                + "不代表没注入。\n"
                + "装入过、存活也在，但「写入 0」：过渡不在我们认领的写入点上；"
                + "写入很多但「修正 0」：系统的曲线本来就带着手指速度，没有可修的东西。",
                11.5f, m.onSurfaceVariant, 400);
        dh.setPadding(0, m.dp(8), 0, m.dp(12));
        diag.addView(dh);
        col.addView(diag);

        // ---- 作用域
        col.addView(m.section("作用域"));
        LinearLayout scope = m.card(m.surfaceHigh);
        scope.addView(m.gap(m.dp(8)));
        scope.addView(m.mono("com.miui.home            系统桌面 —— 必需\n"
                + "com.android.systemui     系统界面 —— 必需\n"
                + "system                   system_server —— 窗口过渡在这里写，1.3.0 起必需"));
        TextView st = m.text("勾选后要重启对应进程才生效。system_server 只能重启整机；"
                + "在高级设置里可以单独关掉它的注入。子进程（如 :recents）不会被注入。",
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

    /** 高级设置：原来那套开关与四根 response。 */
    private void buildAdvanced(LinearLayout body) {
        body.addView(m.row("松手带上速度", "加法偏移：只补一个衰减的误差项，系统曲线继续跑。不依赖固件类名",
                bool(Prefs.K_ADDITIVE, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_ADDITIVE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("接管打开动画", "用弹簧直接驱动图层矩阵，终点取全屏。加法偏移在很多 ROM 上 Δv≈0 "
                        + "看不出变化，只有它才真的替换曲线",
                bool(Prefs.K_TAKEOVER, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_TAKEOVER, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("注入 system_server", "窗口的位置与缩放由窗口管理器在这里写事务 —— "
                        + "关掉它就看不到「打开应用」那段写入。出事时先关这一项",
                bool(Prefs.K_SYSTEM_SERVER, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_SYSTEM_SERVER, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("滞回", "两个阈值，消除图标在阈值附近反复淡入淡出",
                bool(Prefs.K_HYSTERESIS, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_HYSTERESIS, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("位置 response", "窗口中心。静止松手时 ω ≈ 1.58λ",
                flt(Prefs.K_POS_RESPONSE, 0.35f), 0.15f, 0.6f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        writeCustom(Prefs.K_POS_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("尺寸 response", "缩放与宽高",
                flt(Prefs.K_SCALE_RESPONSE, 0.35f), 0.15f, 0.6f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        writeCustom(Prefs.K_SCALE_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("布局 response", "宽高比，决定形变的滞后",
                flt(Prefs.K_LAYOUT_RESPONSE, 0.42f), 0.2f, 0.7f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        writeCustom(Prefs.K_LAYOUT_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("修正 response", "补速度那个误差项的衰减，比主飞行短",
                flt(Prefs.K_EXTRA_RESPONSE, 0.28f), 0.12f, 0.5f, " ms", 1000f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        writeCustom(Prefs.K_EXTRA_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("停顿阈值 θ", "低于它就是「停住」",
                flt(Prefs.K_PAUSE_THETA, 240f), 60f, 600f, " px/s", 1f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_PAUSE_THETA, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("滞回带 δ", "进与出各偏 δ，幅度小于 2δ 的抖动不改变判定",
                flt(Prefs.K_PAUSE_DELTA, 60f), 10f, 160f, " px/s", 1f,
                new M3.FloatC() {
                    public void onChanged(float v) {
                        write(Prefs.K_PAUSE_DELTA, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("详细日志", "排查用。日志在 LSPosed / Vector 管理器的日志页，筛 HyperMotion",
                bool(Prefs.K_VERBOSE, false), new M3.Compound() {
                    public void onChanged(boolean v) {
                        write(Prefs.K_VERBOSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.gap(m.dp(6)));
        body.addView(m.button("恢复默认设置", m.surface, m.onSurface, new View.OnClickListener() {
            public void onClick(View v) {
                resetDefaults();
            }
        }));
        body.addView(m.gap(m.dp(8)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshDiag();
        startPolling();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopPolling();
    }

    /** 每秒刷一次。原来只在 onResume 读一次快照，文案却写「每秒一次心跳」—— 打开页面看到的那一
     *  瞬间没有帧在跑，就永远显示「未检测到心跳」，连后续动起来也不会变。 */
    private void startPolling() {
        stopPolling();
        if (poll == null) {
            poll = new android.os.Handler(android.os.Looper.getMainLooper());
        }
        poll.post(new Runnable() {
            public void run() {
                refreshDiag();
                if (poll != null) {
                    poll.postDelayed(this, 1000L);
                }
            }
        });
    }

    private void stopPolling() {
        if (poll != null) {
            poll.removeCallbacksAndMessages(null);
        }
    }

    /**
     * 从远程设置里读注入进程写下的三个时间戳：装入、存活、最后一帧。
     *
     * <p>三者的组合才说明问题：「装入 0」是没进去；「装入有、只存活一次」是进程被冻结/结束；
     * 「装入有、存活在、最后一帧很旧」是注入了但没动过（正常）；「有 err」是已经降级。
     */
    private void refreshDiag() {
        if (diagView == null) {
            return;
        }
        StringBuilder b = new StringBuilder();
        long now = System.currentTimeMillis();
        for (String pkg : new String[]{"com.miui.home", "com.android.systemui", "system"}) {
            long boot = sp.getLong("diag." + pkg + ".boot", 0);
            long alive = sp.getLong("diag." + pkg + ".alive", 0);
            long beat = sp.getLong("diag." + pkg + ".beat", 0);
            String text = sp.getString("diag." + pkg + ".text", null);
            String err = sp.getString("diag." + pkg + ".err", null);
            b.append(pkg).append('\n');
            if (boot == 0) {
                b.append("  未装入 —— 模块没启用、框架不是 API 102，或进程没重启\n");
                continue;
            }
            b.append("  装入 ").append(ago(now, boot))
                    .append(" · 存活 ").append(alive == 0 ? "未知" : ago(now, alive))
                    .append('\n');
            if (beat == 0) {
                b.append("  最后一帧：还没跑过（进程刚起来，或触摸事件没挂上）\n");
            } else {
                b.append("  最后一帧 ").append(ago(now, beat)).append('\n');
            }
            if (err != null && err.length() > 0) {
                b.append("  已降级：").append(err).append('\n');
            }
            if (text != null) {
                b.append("  ").append(text.replace("\n", "\n  ")).append('\n');
            }
        }
        if (lastRestart != null) {
            b.append("\n上次重启作用域：\n").append(lastRestart.replace("\n", "\n  "));
        }
        diagView.setText(b.toString());
    }

    /** 「12 秒前」/「3 分钟前」/「2 小时前」。 */
    private static String ago(long now, long then) {
        long s = Math.max(0, (now - then) / 1000);
        if (s < 60) {
            return s + " 秒前";
        }
        if (s < 3600) {
            return (s / 60) + " 分钟前";
        }
        return (s / 3600) + " 小时前";
    }

    /**
     * 重启作用域。改完开关必须让目标进程重新加载模块，否则新值读不到。
     *
     * <p>走 {@link RootShell#restartProcess}：先 {@code pidof} 拿 pid 再 {@code kill}，
     * 让系统自己把桌面与 SystemUI 拉回来；杀不动时退到 {@code am force-stop}。
     * 1.3.0 那条 {@code killall … || pkill -f …} 的命令在很多机器上必然失败（comm 被截到
     * 15 字符、{@code pkill -f} 会匹配到自己那条命令行），而且把超时做成了假的 ——
     * 详见 {@link RootShell} 的类注释。
     *
     * <p>拿不到 root 时退到 {@code killBackgroundProcesses}，并在提示里说清楚它只能结束后台进程。
     */
    /**
     * 二次确认。重启作用域是唯一一个会让屏幕当场空一下的操作（桌面被杀之后要几百毫秒才回来），
     * 一次误触的代价不小，所以先问一句，并说清楚会发生什么、哪部分不会生效。
     */
    private void confirmRestart() {
        String scope = "会依次重启：\n"
                + "· 系统桌面 com.miui.home\n"
                + "· 系统界面 com.android.systemui\n\n"
                + "屏幕会黑一两秒，正在进行的操作会中断；桌面会被系统自己拉回来。\n\n"
                + "system_server 里的那部分（窗口过渡）重启不了 —— 它要重启手机才生效。";
        String root = rootLine();
        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                .setTitle("重启作用域？")
                .setMessage(scope + "\n\n" + root)
                .setNegativeButton("取消", null)
                .setPositiveButton("重启", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        restartScope();
                    }
                })
                .create();
        d.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            public void onShow(android.content.DialogInterface dialog) {
                styleDialog((android.app.AlertDialog) dialog);
            }
        });
        d.show();
    }

    private void styleDialog(android.app.AlertDialog d) {
        try {
            d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setTextColor(m.primary);
            d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)
                    .setTextColor(m.onSurfaceVariant);
        } catch (Throwable ignored) {
            // 主题不认这些颜色也无所谓，能点就行。
        }
    }

    /** 确认框里的那行 root 状态：有就直说，没有就说清楚会走哪条路。 */
    private String rootLine() {
        if (rootProbe == null) {
            rootProbe = RootShell.probe();
        }
        if (rootProbe.ok()) {
            return "root：" + rootProbe.output;
        }
        return "root 不可用（" + rootProbe.classification() + "）——\n"
                + "仍然可以重启：模块会在注入进程里自己退出，让系统把它拉回来。";
    }

    /**
     * 重启作用域。两条路，按代价从低到高：
     *
     * <ol>
     *   <li><b>root</b>：{@code pidof} 拿 pid 再 {@code kill -9}，系统立刻把进程拉回来；</li>
     *   <li><b>不用 root</b>：把「请重启」写进远程设置，注入进程的存活线程 2 秒内读到自己退出。
     *       这条路是 1.5.1 补的 —— 之前 root 一失败就只剩 {@code killBackgroundProcesses}，
     *       它对桌面与 SystemUI 基本没用，于是表现为「按钮点了没反应」。</li>
     * </ol>
     */
    private void restartScope() {
        toast("正在重启作用域…");
        new Thread(new Runnable() {
            public void run() {
                StringBuilder msg = new StringBuilder();
                boolean anyFailed = false;
                boolean askedSelf = false;
                for (String pkg : new String[]{"com.miui.home", "com.android.systemui"}) {
                    RootShell.Result r = RootShell.restartProcess(pkg);
                    msg.append(shortName(pkg)).append('：');
                    if (r.ok()) {
                        msg.append(r.output);
                    } else {
                        anyFailed = true;
                        msg.append("root 没跑通");
                        // 第二条路：让注入进程自己退出。它就在那个进程里，系统会把它拉回来。
                        if (requestSelfRestart(pkg)) {
                            askedSelf = true;
                            msg.append("；已请求模块在该进程内自行退出（2 秒内）");
                        } else {
                            msg.append("；那个进程里没有模块，只能重启手机让它重新装入");
                        }
                    }
                    msg.append('\n');
                }
                if (anyFailed && !askedSelf) {
                    msg.append(killInBackground()).append('\n');
                    msg.append("仍不行就在 root 管理器的终端里执行：\n")
                            .append(RootShell.manualHint("kill -9 $(pidof com.miui.home)"))
                            .append('\n');
                }
                if (anyFailed) {
                    msg.append("root 的原因：").append(RootShell.diagnose()).append('\n');
                }
                msg.append(askedSelf
                        ? "等三秒，诊断里的「装入」时间会变成新的那一刻"
                        : "system_server 里的改动要重启手机才生效");
                final String text = msg.toString();
                runOnUiThread(new Runnable() {
                    public void run() {
                        lastRestart = text;
                        toast("重启作用域已执行，结果见下面的诊断卡片");
                        refreshDiag();
                    }
                });
            }
        }).start();
    }

    /**
     * 往远程设置里写一条「请重启」请求。返回 false 表示那个进程里没有模块（诊断里没有 boot），
     * 写进去也没人接。
     */
    private boolean requestSelfRestart(String pkg) {
        long boot = sp.getLong("diag." + pkg + ".boot", 0);
        if (boot == 0) {
            return false;
        }
        try {
            sp.edit()
                    .putLong(Prefs.K_RESTART, System.currentTimeMillis())
                    .putString(Prefs.K_RESTART_PKG, pkg)
                    .commit();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String shortName(String pkg) {
        int dot = pkg.lastIndexOf('.');
        return dot < 0 ? pkg : pkg.substring(dot + 1);
    }

    /** 没有 root 时的兜底：结束后台进程（需要 KILL_BACKGROUND_PROCESSES，manifest 里已声明）。 */
    private String killInBackground() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) {
                return "拿不到 ActivityManager";
            }
            am.killBackgroundProcesses("com.miui.home");
            am.killBackgroundProcesses("com.android.systemui");
            return "已尝试结束后台进程（桌面可能已重启，系统界面通常需要 root）";
        } catch (Throwable t) {
            return "结束后台进程也失败了：" + t.getClass().getSimpleName();
        }
    }

    private void resetDefaults() {
        sp.edit().clear().apply();
        toast("已恢复默认设置；重启作用域后生效");
        // 界面上的值要跟着回去
        setContentView(build());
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

    private int preset() {
        return sp.getInt(Prefs.K_PRESET, Prefs.PRESET_STANDARD);
    }

    private void write(String key, boolean v) {
        Prefs.putBool(sp, key, v);
        // 改完提示一下：注入进程要重启才读到新值。
        toast("已保存；重启作用域后生效");
    }

    private void write(String key, float v) {
        Prefs.putFloat(sp, key, v);
    }

    /** 动了高级滑块：四根 response 不再是某个预设的值了。 */
    private void writeCustom(String key, float v) {
        Prefs.putFloat(sp, key, v);
        if (preset() != Prefs.PRESET_CUSTOM) {
            Prefs.putInt(sp, Prefs.K_PRESET, Prefs.PRESET_CUSTOM);
            if (presetView != null) {
                presetView.select(Prefs.PRESET_CUSTOM);
            }
        }
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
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
