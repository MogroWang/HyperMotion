package com.mws.hypermotion.ui;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import com.mws.hypermotion.rt.BuildInfo;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

import com.mws.hypermotion.core.ReleaseVersion;
import com.mws.hypermotion.rt.Prefs;

/**
 * 设置页：设置 / 诊断 / 关于三页，底部一条悬浮导航。
 *
 * <p>为什么把它拆成三页：设置项本身不多，但「诊断」是排查用的长文本，「关于」里又有更新与
 * 来源，全塞进一个滚动页会让真正需要动手的那几项沉到看不见的地方。三页各管一件事，
 * 悬浮栏随时可切换，改过的设置也会在设置页顶部留一条「重启作用域后生效」的提示。
 *
 * <p>写法与仓库其它部分一致：只用框架自带的 View，不引 AndroidX / Compose。界面跟着系统
 * 深浅色与主题色走（见 {@link M3}）。
 */
public final class SettingsActivity extends Activity {

    private M3 m;
    private SharedPreferences sp;
    private FrameLayout content;
    private M3.NavBar nav;
    private int tab;

    /** 设置改过但注入进程还没重新装入。 */
    private boolean dirty;
    private TextView dirtyHint;

    /** root 探测结果（一次要几秒，缓存起来）。 */
    private RootShell.Result rootProbe;
    private boolean rootProbing;
    private EnvRow rootRow;
    private EnvRow lsposedRow;
    private EnvRow installRow;
    private EnvRow coexistRow;

    /** 上一次「重启作用域」的完整结果（Toast 装不下，放进诊断页）。 */
    private String lastRestart;

    /** 变形着色器（合成器补丁）的一键安装状态。 */
    private TextView sfStatusView;
    private SfPatchManager.Status sfStatus;
    private boolean sfProbing;
    private boolean sfBusy;

    /** 手感预览（循环播放打开/收起，可暂停）。 */
    private MotionPreview preview;
    private TextView previewBtn;

    /** 模块日志（root 读出的 logcat）——诊断的唯一可信来源。 */
    private ModuleLog.Snapshot log;
    private boolean logReading;
    private TextView logView;
    /** 框架探测（root 看包列表 + /data/adb/lspd），和日志一起读。 */
    private Env.Framework fw;

    private TextView updateStatus;
    private TextView updateProgress;
    private boolean checking;
    private volatile boolean downloading;
    private Sheet progress;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean finishing;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        m = new M3(this, sp != null && sp.getBoolean(Prefs.K_DYNAMIC_COLOR, true));
        sp = getSharedPreferences(Prefs.GROUP, MODE_PRIVATE);
        // 设置页是排查用的入口，它自己崩掉就什么都查不了了：把栈画在屏幕上，
        // 至少能拿到可复现的信息，而不是「点开就闪一下」。
        try {
            setupWindow();
            setContentView(buildShell());
            // 系统栏图标要在 setContentView 之后设：之前 DecorView 还是 null，
            // Window#getInsetsController() 会直接 NPE（上一版「打开即闪退」就是它）。
            applyBarIcons();
            show(0);
            registerBack();
            probeEnv();
            // 设置页的「运行环境」也要用日志判断注入，所以启动就读一次；
            // 结果回来时 refreshEnvRows() 会把这一行刷新掉。
            readLog();
        } catch (Throwable t) {
            android.util.Log.e("HyperMotion", "设置页初始化失败", t);
            try {
                setContentView(fallback(t));
            } catch (Throwable ignored) {
                // 连兜底页都起不来时至少 logcat 里有一条。
            }
        }
    }

    /** 兜底页：把异常栈原样摊开，而不是闪退。 */
    private View fallback(Throwable t) {
        int pad = m.dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFFF7F7F8);
        box.setPadding(pad, m.dp(48), pad, pad);

        TextView title = new TextView(this);
        title.setText("设置页没起来");
        title.setTextColor(0xFFB3261E);
        title.setTextSize(18);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        box.addView(title);

        TextView hint = new TextView(this);
        hint.setText("把下面这段（或 adb logcat -s HyperMotion）发给开发者就够了。"
                + "已装的模块注入不受影响。");
        hint.setTextColor(0xFF5F6368);
        hint.setTextSize(13);
        hint.setPadding(0, m.dp(10), 0, m.dp(12));
        box.addView(hint);

        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        TextView trace = new TextView(this);
        trace.setText(sw.toString());
        trace.setTextColor(0xFF1A1C22);
        trace.setTextSize(11);
        trace.setTextIsSelectable(true);
        trace.setTypeface(android.graphics.Typeface.MONOSPACE);
        ScrollView sv = new ScrollView(this);
        sv.addView(trace);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return box;
    }

    /** 状态栏/导航栏透明、内容延伸到系统栏后面，再由 insets 让开。 */
    private void setupWindow() {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /**
     * 状态栏/导航栏图标明暗。
     *
     * <p>必须在 {@code setContentView} 之后调用：{@code Window#getInsetsController()} 内部是
     * {@code mDecor.getWindowInsetsController()}，DecorView 还没建时直接 NPE。这里再从
     * {@code getDecorView()} 取一次控制器，并整体兜住 —— 图标颜色不值得让整个页面起不来。
     */
    private void applyBarIcons() {
        Window w = getWindow();
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = w.getDecorView().getWindowInsetsController();
                if (c != null) {
                    int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    c.setSystemBarsAppearance(m.dark ? 0 : light, light);
                }
            } else {
                w.getDecorView().setSystemUiVisibility(m.dark ? 0
                        : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        } catch (Throwable t) {
            android.util.Log.w("HyperMotion", "系统栏图标没设上：" + t);
        }
    }

    private View buildShell() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(m.background);

        content = new FrameLayout(this);
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        FrameLayout barHolder = new FrameLayout(this);
        barHolder.setPadding(m.dp(16), 0, m.dp(16), m.dp(14));
        nav = m.navBar(new String[]{"设置", "诊断", "关于"}, 0, new M3.IndexC() {
            public void onSelect(int index) {
                show(index);
            }
        });
        barHolder.addView(nav, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM));
        root.addView(barHolder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.BOTTOM));

        // 系统栏的高度由 insets 给：内容与悬浮栏都让开，壁纸色铺到边。
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top;
                int bottom;
                int left;
                int right;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets b = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    top = b.top;
                    bottom = b.bottom;
                    left = b.left;
                    right = b.right;
                } else {
                    top = insets.getSystemWindowInsetTop();
                    bottom = insets.getSystemWindowInsetBottom();
                    left = insets.getSystemWindowInsetLeft();
                    right = insets.getSystemWindowInsetRight();
                }
                v.setPadding(left, top, right, bottom);
                return insets;
            }
        });
        return root;
    }

    /**
     * 切换页签。
     *
     * <p>方向感：往左边的页签切，新页从右边推进来；往右边切则反过来。动画只做「进入」——
     * 旧页直接移除，不做交叉淡出，两个纯色页面叠在一起反而会闪。
     */
    private void show(int index) {
        int from = tab;
        tab = index;
        if (nav != null) {
            nav.select(index);
        }
        content.removeAllViews();
        View page = index == 0 ? settingsPage() : index == 1 ? diagPage() : aboutPage();
        content.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        float dx = m.dpf(index >= from ? 22f : -22f);
        page.setAlpha(0f);
        page.setTranslationX(dx);
        page.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(200)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
    }

    /** 每一页的外壳：滚动 + 统一的内边距。 */
    private ScrollView page() {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setClipToPadding(false);
        s.setPadding(0, 0, 0, m.dp(96));
        return s;
    }

    private LinearLayout column() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(m.dp(20), m.dp(22), m.dp(20), m.dp(24));
        return col;
    }

    // ---------------------------------------------------------------- 设置

    private View settingsPage() {
        ScrollView scroll = page();
        LinearLayout col = column();
        scroll.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(m.display("HyperMotion"));
        LinearLayout badges = new LinearLayout(this);
        badges.setOrientation(LinearLayout.HORIZONTAL);
        badges.setPadding(0, m.dp(10), 0, m.dp(2));
        badges.addView(chip("v" + versionName(), m.primaryContainer, m.onPrimaryContainer));
        badges.addView(chip("Android " + Build.VERSION.SDK_INT + " · HyperOS " + hyperOs(),
                m.tertiaryContainer, m.onSurface));
        // 版本串可能很长（HyperOS 的版本号带机型后缀），窄屏上让它横向滚动而不是被裁掉。
        android.widget.HorizontalScrollView badgeScroll =
                new android.widget.HorizontalScrollView(this);
        badgeScroll.setHorizontalScrollBarEnabled(false);
        badgeScroll.addView(badges);
        col.addView(badgeScroll);
        TextView sub = m.body("把手势动画换成会带手指速度的临界阻尼弹簧：连贯、可打断、可并行。");
        sub.setPadding(0, m.dp(8), 0, m.dp(4));
        col.addView(sub);

        // ---- 运行环境
        col.addView(m.section("运行环境"));
        LinearLayout env = m.card(m.surface);
        env.addView(m.gap(m.dp(6)));
        rootRow = envRow("root", "检测");
        rootRow.action.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                probeEnv();
            }
        });
        env.addView(rootRow.box);
        env.addView(m.divider());
        lsposedRow = envRow("LSPosed / Vector", "打开");
        lsposedRow.action.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String p = fw != null && fw.pkg.length() > 0 ? fw.pkg
                        : Env.first(SettingsActivity.this, Env.LSPOSED);
                if (p == null || !Env.open(SettingsActivity.this, p)) {
                    toast("没找到模块管理器。先装 LSPosed 或 Vector");
                }
            }
        });
        env.addView(lsposedRow.box);
        env.addView(m.divider());
        installRow = envRow("安装未知应用", "去允许");
        installRow.action.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Env.openInstallPermission(SettingsActivity.this);
            }
        });
        env.addView(installRow.box);
        env.addView(m.divider());
        coexistRow = envRow("共存模块", "刷新");
        coexistRow.action.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                refreshEnvRows();
            }
        });
        env.addView(coexistRow.box);
        TextView envNote = m.body("改了作用域要重启对应进程；system_server 只能重启手机。");
        envNote.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        envNote.setPadding(0, m.dp(8), 0, m.dp(10));
        env.addView(envNote);
        col.addView(env);
        refreshEnvRows();

        // ---- 变形着色器（合成器补丁）
        col.addView(m.section("变形着色器"));
        LinearLayout sfCard = m.card(m.surface);
        sfCard.addView(m.gap(m.dp(6)));
        sfStatusView = m.body("正在检测 root 与补丁状态…");
        sfStatusView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        sfStatusView.setPadding(0, 0, 0, m.dp(8));
        sfStatusView.setTextIsSelectable(true);
        sfCard.addView(sfStatusView);
        sfCard.addView(m.button("一键安装 / 更新补丁", m.primary, m.onPrimary,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        startSfInstall();
                    }
                }));
        sfCard.addView(m.gap(m.dp(6)));
        LinearLayout sfRow = new LinearLayout(this);
        sfRow.setOrientation(LinearLayout.HORIZONTAL);
        sfRow.addView(m.action("刷新状态", new View.OnClickListener() {
            public void onClick(View v) {
                refreshSfStatus();
            }
        }), weight());
        sfRow.addView(m.action("卸载补丁", new View.OnClickListener() {
            public void onClick(View v) {
                startSfUninstall();
            }
        }), weight());
        sfCard.addView(sfRow);
        TextView sfNote = m.body("补丁只替换本机固件 SurfaceFlinger 里的拉伸着色器，让窗口能画成弯曲的形状；"
                + "没装补丁时变形不会生效。需要 root（KernelSU / SukiSU）。\n"
                + "安装前会找出 SurfaceFlinger 实际加载的目标文件（可能是 /system/bin/surfaceflinger 或它映射的 lib*.so），把原厂二进制备份到 /data/adb/hypermotion_sf/stock/；"
                + "重启后生效，卸载后重启即回到原厂（不修改系统分区）。"
                + "万一开机异常，模块自身的校验会在下次开机自动退回原厂，"
                + "也可以进 root 管理器安全模式或删除 /data/adb/modules/hypermotion_sf 兜底。");
        sfNote.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        sfNote.setPadding(0, m.dp(8), 0, m.dp(10));
        sfCard.addView(sfNote);
        col.addView(sfCard);
        renderSfStatus();

        // ---- 演示
        col.addView(m.section("演示"));
        LinearLayout demo = m.card(m.primaryContainer);
        TextView dt = m.text("运动演示", 16, m.onPrimaryContainer, 600);
        demo.addView(dt);
        TextView ds = m.text("文章图 1 的本地复刻：24 行网格、8 个情境、慢放、逐行显示。"
                + "跑的是同一套引擎，不 root 也能先确认观感。", 12.5f, m.onPrimaryContainer, 400);
        ds.setAlpha(0.85f);
        ds.setPadding(0, m.dp(4), 0, m.dp(14));
        demo.addView(ds);
        demo.addView(m.button("打开运动演示", m.onPrimaryContainer, m.primaryContainer,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        startActivity(new Intent(SettingsActivity.this, DemoActivity.class));
                    }
                }));
        col.addView(demo);

        // ---- 手感
        col.addView(m.section("手感"));
        LinearLayout basic = m.card(m.surface);

        // ---- 预览：改滑块时不用回演示页看
        LinearLayout previewHead = new LinearLayout(this);
        previewHead.setOrientation(LinearLayout.HORIZONTAL);
        previewHead.setGravity(Gravity.CENTER_VERTICAL);
        previewHead.setPadding(0, m.dp(4), 0, m.dp(2));
        TextView previewTitle = m.title("预览");
        previewHead.addView(previewTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        previewBtn = (TextView) m.action("暂停", new View.OnClickListener() {
            public void onClick(View v) {
                if (preview != null) {
                    preview.toggle();
                    previewBtn.setText(preview.playing() ? "暂停" : "播放");
                }
            }
        });
        previewHead.addView(previewBtn);
        basic.addView(previewHead);

        preview = new MotionPreview(this, m);
        preview.setOnClickListener(v -> previewBtn.performClick());
        preview.setSpeed(flt(Prefs.K_SPEED, 1f));
        basic.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, m.dp(150)));
        TextView previewSub = m.body("本地模拟打开与收起，点画面暂停。窗口变形开关从下一段动画生效，不代表系统补丁已加载。");
        previewSub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        previewSub.setPadding(0, m.dp(2), 0, m.dp(8));
        basic.addView(previewSub);
        basic.addView(m.divider());

        dirtyHint = m.body("改过的设置要重启作用域才会生效。");
        dirtyHint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        dirtyHint.setPadding(0, m.dp(6), 0, m.dp(6));
        dirtyHint.setVisibility(dirty ? View.VISIBLE : View.GONE);
        basic.addView(dirtyHint);

        basic.addView(m.row("启用", "关掉后所有进程保持系统原样（只留旁路记录）",
                bool(Prefs.K_ENABLED, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        wBool(Prefs.K_ENABLED, v);
                    }
                }));
        basic.addView(m.divider());

        TextView styleTitle = m.title("风格");
        styleTitle.setPadding(0, m.dp(14), 0, m.dp(2));
        basic.addView(styleTitle);
        TextView styleSub = m.body("预设会改写四根 response；动过滑块就变成「自定义」。");
        styleSub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        styleSub.setPadding(0, m.dp(2), 0, m.dp(8));
        basic.addView(styleSub);
        int preset = preset();
        M3.Segmented seg = new M3.Segmented(m,
                new String[]{"标准", "跟手", "柔和", "轻快"},
                preset >= 0 && preset <= 3 ? preset : -1);
        seg.onChange = new M3.IntC() {
            public void onChanged(int index) {
                Prefs.applyPreset(sp, index);
                markDirty();
            }
        };
        basic.addView(seg);
        if (preset == Prefs.PRESET_CUSTOM) {
            TextView custom = m.label("当前：自定义（由高级设置里的滑块决定）");
            custom.setPadding(0, m.dp(8), 0, 0);
            basic.addView(custom);
        }
        basic.addView(m.divider());

        basic.addView(m.slider("动画速度", "整体快慢。越大越快，1.00× 是默认值",
                flt(Prefs.K_SPEED, 1f), 0.6f, 1.6f, "×", 1f, 2, new M3.FloatC() {
                    public void onChanged(float v) {
                        wFloat(Prefs.K_SPEED, v);
                        if (preview != null) {
                            preview.setSpeed(v);
                        }
                    }
                }));
        basic.addView(m.divider());
        basic.addView(m.slider("跟手强度", "松手时交给弹簧的速度占「窗口在屏幕上的速度」的比例。"
                        + "0% 就是系统原来的曲线",
                flt(Prefs.K_VELOCITY_GAIN, 1f), 0f, 1.5f, "%", 100f, 0, new M3.FloatC() {
                    public void onChanged(float v) {
                        wFloat(Prefs.K_VELOCITY_GAIN, v);
                    }
                }));
        basic.addView(m.divider());
        basic.addView(m.row("窗口变形（漏斗）", "上滑拖动与打开应用时按进度弯曲窗口；需要补丁在位，没打补丁时自动不写",
                bool(Prefs.K_GENIE, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        wBool(Prefs.K_GENIE, v);
                    }
                }));
        col.addView(basic);

        // ---- 生效
        col.addView(m.section("生效"));
        LinearLayout apply = m.card(m.surfaceHigh);
        apply.addView(m.gap(m.dp(6)));
        apply.addView(m.button("重启作用域（桌面）", m.primary, m.onPrimary,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        confirmRestart();
                    }
                }));
        TextView note = m.body("只重启桌面。system_server 里的那部分（窗口过渡）要重启手机才生效。");
        note.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        note.setPadding(0, m.dp(8), 0, m.dp(10));
        apply.addView(note);
        col.addView(apply);

        // ---- 高级设置（折叠）
        col.addView(m.section("高级"));
        LinearLayout adv = m.card(m.surface);
        adv.addView(m.row("跟随壁纸取色", "Monet。关掉退回固定紫调",
                bool(Prefs.K_DYNAMIC_COLOR, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        // 主题色在 Activity 构造时读一次，改完得重建界面。
                        sp.edit().putBoolean(Prefs.K_DYNAMIC_COLOR, v).commit();
                        recreate();
                    }
                }));
        adv.addView(m.divider());
        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        final TextView head = m.title("展开高级设置");
        head.setPadding(0, m.dp(14), 0, m.dp(14));
        head.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean open = body.getVisibility() != View.VISIBLE;
                body.setVisibility(open ? View.VISIBLE : View.GONE);
                head.setText(open ? "收起高级设置" : "展开高级设置");
            }
        });
        adv.addView(head);
        body.setVisibility(View.GONE);
        adv.addView(body);
        buildAdvanced(body);
        col.addView(adv);

        View foot = m.label("MIT · 设计出自小翁同学丶的同名文章");
        foot.setPadding(m.dp(4), m.dp(14), 0, 0);
        col.addView(foot);
        return scroll;
    }

    private void buildAdvanced(LinearLayout body) {
        body.addView(m.row("松手带上速度", "加法偏移：只补一个衰减的误差项，系统曲线继续跑",
                bool(Prefs.K_ADDITIVE, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        wBool(Prefs.K_ADDITIVE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("接管打开动画", "用弹簧直接驱动图层矩阵，终点取全屏。Δv≈0 的 ROM 上只有它看得出变化；"
                        + "系统动画倍率非 1×、或裁剪小于视口（疑似小窗/分屏）时会自动不接管",
                bool(Prefs.K_TAKEOVER, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        wBool(Prefs.K_TAKEOVER, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("注入 system_server", "窗口的位置与缩放由窗口管理器在这里写事务。出事时先关这一项",
                bool(Prefs.K_SYSTEM_SERVER, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        wBool(Prefs.K_SYSTEM_SERVER, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.row("详细日志", "排查用。日志在模块管理器的日志页，筛 HyperMotion",
                bool(Prefs.K_VERBOSE, false), new M3.Compound() {
                    public void onChanged(boolean v) {
                        wBool(Prefs.K_VERBOSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("位置 response", "窗口中心。静止松手时 ω ≈ 1.58λ",
                flt(Prefs.K_POS_RESPONSE, 0.35f), 0.15f, 0.6f, " ms", 1000f, 0, new M3.FloatC() {
                    public void onChanged(float v) {
                        wCustom(Prefs.K_POS_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("尺寸 response", "缩放与宽高",
                flt(Prefs.K_SCALE_RESPONSE, 0.35f), 0.15f, 0.6f, " ms", 1000f, 0, new M3.FloatC() {
                    public void onChanged(float v) {
                        wCustom(Prefs.K_SCALE_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("布局 response", "宽高比，决定形变的滞后",
                flt(Prefs.K_LAYOUT_RESPONSE, 0.42f), 0.2f, 0.7f, " ms", 1000f, 0, new M3.FloatC() {
                    public void onChanged(float v) {
                        wCustom(Prefs.K_LAYOUT_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.slider("修正 response", "补速度那个误差项的衰减，比主飞行短",
                flt(Prefs.K_EXTRA_RESPONSE, 0.28f), 0.12f, 0.5f, " ms", 1000f, 0, new M3.FloatC() {
                    public void onChanged(float v) {
                        wCustom(Prefs.K_EXTRA_RESPONSE, v);
                    }
                }));
        body.addView(m.divider());
        body.addView(m.gap(m.dp(6)));
        body.addView(m.button("恢复默认设置", m.surfaceHigh, m.onSurface,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        resetDefaults();
                    }
                }));
        body.addView(m.gap(m.dp(8)));
    }

    // ---------------------------------------------------------------- 诊断

    private View diagPage() {
        ScrollView scroll = page();
        LinearLayout col = column();
        scroll.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(m.display("诊断"));
        TextView sub = m.body("root 读出的模块日志（tag HyperMotion，整个缓冲区）。"
                + "「活动」那一行是实时计数，做完手势最多一秒出现。");
        sub.setPadding(0, m.dp(8), 0, m.dp(6));
        col.addView(sub);

        LinearLayout card = m.card(m.surface);
        card.addView(m.gap(m.dp(8)));
        logView = m.mono("正在读模块日志…");
        logView.setTextIsSelectable(true);
        card.addView(logView);
        card.addView(m.gap(m.dp(12)));
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.addView(m.action("刷新", new View.OnClickListener() {
            public void onClick(View v) {
                readLog();
            }
        }), weight());
        actions.addView(m.action("复制", new View.OnClickListener() {
            public void onClick(View v) {
                copy(logText());
            }
        }), weight());
        // 三个等宽按钮在这一屏放不下「重启作用域」五个字（会折成两行），短标签足够表达。
        actions.addView(m.action("重启", new View.OnClickListener() {
            public void onClick(View v) {
                confirmRestart();
            }
        }), weight());
        card.addView(actions);
        LinearLayout power = new LinearLayout(this);
        power.setOrientation(LinearLayout.HORIZONTAL);
        power.setPadding(0, m.dp(8), 0, 0);
        power.addView(m.action("重启手机", new View.OnClickListener() {
            public void onClick(View v) {
                confirmReboot();
            }
        }), weight());
        card.addView(power);
        card.addView(m.gap(m.dp(8)));
        col.addView(card);

        col.addView(m.section("怎么读"));
        LinearLayout help = m.card(m.surfaceHigh);
        help.addView(m.gap(m.dp(8)));
        TextView h = m.body("没有模块输出：模块没被加载 —— 先启用模块、勾作用域，再重启。\n"
                + "有输出但「写入 0」：这个固件的过渡没走我们认领的写入点。\n"
                + "「写入」在涨但「推断 / 修正」0：最后一次写入后没有帧可跑，或没达到推断条件（看详细日志「推断松手」/「停用接管」）。\n"
                + "「接管 0」：裁剪通道的过渡没有矩阵写入，接管替换不了它，走的是加法偏移（看「推断」/「修正」）。\n"
                + "「变形 0」：确认「变形着色器」补丁在位、「窗口变形（漏斗）」开着；开启后做一次上滑或打开应用。\n"
                + "有「装入」但挂上 0 个写入点：把这一行发出来。");
        h.setPadding(0, m.dp(4), 0, m.dp(14));
        help.addView(h);
        col.addView(help);

        readLog();
        return scroll;
    }

    /**
     * 重启手机。
     *
     * <p>为什么需要它：模块的 dex 是「进程启动时」装进去的，App 升级不会换掉已经在跑的进程。
     * 桌面可以靠「重启作用域」杀掉重来，<b>system_server 不能</b> —— 它只能靠重启
     * 整机。诊断里那句「system_server 还是旧版」对应的就是这个按钮。
     */
    private void confirmReboot() {
        // 两步：第一次说清楚会发生什么，第二次才是「真的重启吗」。整机重启是这里最重的操作，
        // 误触一次就是几十秒黑屏，值一次额外的点击。
        Sheet.confirm(this, m, "重启手机？",
                "会让 system_server 也换上当前这一版模块代码。"
                        + "桌面也会在这次重启里重新装入。",
                "继续", new Runnable() {
                    public void run() {
                        confirmRebootAgain();
                    }
                }).show();
    }

    private void confirmRebootAgain() {
        Sheet.confirm(this, m, "确认重启？",
                "手机马上重启。未保存的内容会丢失，重启过程大约需要 30 秒。",
                "确认重启", new Runnable() {
                    public void run() {
                        reboot();
                    }
                }).show();
    }

    private void reboot() {
        new Thread(new Runnable() {
            public void run() {
                final RootShell.Result r = RootShell.run("reboot");
                if (r.ok()) {
                    return;
                }
                ui.post(new Runnable() {
                    public void run() {
                        toast("重启失败：" + r.classification()
                                + "（需要 root；也可以手动重启）");
                    }
                });
            }
        }, "hypermotion-reboot").start();
    }

    /** 读一次模块日志（root，一次 logcat -d 就返回）。 */
    private void readLog() {
        if (logReading) {
            return;
        }
        logReading = true;
        if (logView != null) {
            logView.setText("正在读模块日志（需要 root，第一次可能弹一次授权）…");
        }
        new Thread(new Runnable() {
            public void run() {
                final ModuleLog.Snapshot s = ModuleLog.read();
                // 框架探测跟着日志一起做：两者都要 root，串行两次 su 比并发更稳
                // （并发会同时弹两个授权窗，部分管理器只接受一次）。
                final Env.Framework f = Env.framework(SettingsActivity.this);
                ui.post(new Runnable() {
                    public void run() {
                        log = s;
                        fw = f;
                        logReading = false;
                        if (logView != null) {
                            logView.setText(logText());
                        }
                        refreshEnvRows();
                    }
                });
            }
        }, "hypermotion-log").start();
    }

    private String logText() {
        if (log == null) {
            return "还没读。点「刷新」。";
        }
        StringBuilder b = new StringBuilder(log.summary());
        if (log.ok) {
            b.append("\n\n最近日志（共 ").append(log.lineCount()).append(" 条）：\n")
                    .append(ModuleLog.tail(log, 24));
        }
        if (lastRestart != null) {
            b.append("\n\n上次重启：\n").append(lastRestart);
        }
        return b.toString();
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    // ---------------------------------------------------------------- 关于

    private View aboutPage() {
        ScrollView scroll = page();
        LinearLayout col = column();
        scroll.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(m.display("关于"));
        col.addView(m.gap(m.dp(4)));
        TextView line = m.mono("HyperMotion " + versionName()
                + "\nAndroid " + Build.VERSION.SDK_INT + " · HyperOS " + hyperOs()
                + "\n包名 " + getPackageName());
        col.addView(line);

        // ---- 更新
        col.addView(m.section("更新"));
        LinearLayout update = m.card(m.surface);
        update.addView(m.gap(m.dp(6)));
        updateStatus = m.body("从 GitHub Release 获取。");
        updateStatus.setPadding(0, m.dp(6), 0, m.dp(8));
        update.addView(updateStatus);
        updateProgress = m.label("");
        updateProgress.setVisibility(View.GONE);
        updateProgress.setPadding(0, 0, 0, m.dp(8));
        update.addView(updateProgress);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(m.action("检查更新", new View.OnClickListener() {
            public void onClick(View v) {
                checkUpdate();
            }
        }), weight());
        row.addView(m.action("版本列表", new View.OnClickListener() {
            public void onClick(View v) {
                showVersionList();
            }
        }), weight());
        update.addView(row);
        update.addView(m.divider());
        update.addView(m.row("使用 gh-proxy 下载", "国内直连 GitHub 常常超时；只影响下载，版本列表仍然直连",
                sp.getBoolean(Prefs.K_GH_PROXY, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        sp.edit().putBoolean(Prefs.K_GH_PROXY, v).commit();
                    }
                }));
        update.addView(m.divider());
        update.addView(m.row("包含预发布版本", "beta 版可能有新功能，也可能有问题",
                sp.getBoolean(Prefs.K_ALLOW_BETA, true), new M3.Compound() {
                    public void onChanged(boolean v) {
                        sp.edit().putBoolean(Prefs.K_ALLOW_BETA, v).commit();
                    }
                }));
        final TextView proxy = m.label("代理前缀 " + UpdateChecker.proxyPrefix(sp) + "（点这里换）");
        proxy.setPadding(0, m.dp(8), 0, m.dp(10));
        proxy.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                chooseProxy(proxy);
            }
        });
        update.addView(proxy);
        col.addView(update);

        // ---- 来源
        col.addView(m.section("来源"));
        LinearLayout src = m.card(m.surfaceHigh);
        src.addView(m.gap(m.dp(8)));
        TextView s = m.body("设计与全部公式、测量值来自小翁同学丶的"
                + "《如何为移动操作系统构建连贯、可打断、可并行的现代手势动画系统》（2026-12-08）。"
                + "\n\n本仓库把那篇文章的设计约束实现成一个可安装的 HyperOS 3 模块；"
                + "演示页是它的本地复刻，跑的是同一套引擎。"
                + "\n\n参考实现：kev1nweng/NothingKit。");
        s.setPadding(0, m.dp(4), 0, m.dp(12));
        src.addView(s);
        LinearLayout links = new LinearLayout(this);
        links.setOrientation(LinearLayout.HORIZONTAL);
        links.addView(m.action("读文章", new View.OnClickListener() {
            public void onClick(View v) {
                open("https://blog.kev1nweng.space/zh/posts/gesture-motion/");
            }
        }), weight());
        links.addView(m.action("GitHub", new View.OnClickListener() {
            public void onClick(View v) {
                open("https://github.com/" + UpdateChecker.REPO);
            }
        }), weight());
        src.addView(links);
        src.addView(m.gap(m.dp(10)));
        col.addView(src);

        // ---- 许可
        col.addView(m.section("许可"));
        LinearLayout lic = m.card(m.surface);
        lic.addView(m.gap(m.dp(8)));
        TextView l = m.body("代码以 MIT 许可发布。文章的文字与图形不属于本仓库。"
                + "\n\n签名固定：升级可以直接覆盖安装，不需要卸载。");
        l.setPadding(0, m.dp(4), 0, m.dp(12));
        lic.addView(l);
        col.addView(lic);
        return scroll;
    }

    // ---------------------------------------------------------------- 环境

    private static final class EnvRow {
        LinearLayout box;
        TextView title;
        TextView detail;
        TextView action;
        String name;
    }

    private EnvRow envRow(String name, String action) {
        EnvRow r = new EnvRow();
        r.name = name;
        r.box = new LinearLayout(this);
        r.box.setOrientation(LinearLayout.HORIZONTAL);
        r.box.setGravity(Gravity.CENTER_VERTICAL);
        r.box.setPadding(0, m.dp(12), 0, m.dp(12));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        r.title = m.title(name);
        r.detail = m.body("—");
        r.detail.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        r.detail.setPadding(0, m.dp(2), 0, 0);
        texts.addView(r.title);
        texts.addView(r.detail);
        r.box.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        r.action = m.action(action, null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = m.dp(10);
        r.box.addView(r.action, lp);
        return r;
    }

    /** 重新探测 root（一次要几秒，放后台）与两个「看一眼就知道」的项。 */
    private void probeEnv() {
        refreshEnvRows();
        if (rootProbing) {
            return;
        }
        rootProbing = true;
        if (rootRow != null) {
            setEnv(rootRow, false, "检测中…（root 管理器可能弹窗要你允许）");
        }
        new Thread(new Runnable() {
            public void run() {
                final RootShell.Result r = RootShell.probe(RootShell.SU_PATHS, 8L);
                ui.post(new Runnable() {
                    public void run() {
                        rootProbe = r;
                        rootProbing = false;
                        refreshEnvRows();
                        // 根探测授权完成后才读补丁状态：避免一进页面同时弹多个 su 授权窗。
                        refreshSfStatus();
                    }
                });
            }
        }, "hypermotion-root-probe").start();
    }

    // ---------------------------------------------------------------- 变形着色器补丁

    private void refreshSfStatus() {
        if (sfBusy || sfProbing) {
            return;
        }
        if (rootProbe == null) {
            // 还没拿到 root 授权结果：等 probeEnv 回调再读。
            renderSfStatus();
            return;
        }
        sfProbing = true;
        renderSfStatus();
        new Thread(new Runnable() {
            public void run() {
                final SfPatchManager.Status st = SfPatchManager.readStatus();
                if (st.rootOk && st.moduleInstalled) {
                    String cur = SfPatchManager.currentShaderSha(getApplicationContext());
                    if (cur.length() > 0 && !cur.equals(st.shaderSha)) {
                        st.stale = true;
                    }
                }
                ui.post(new Runnable() {
                    public void run() {
                        sfStatus = st;
                        sfProbing = false;
                        renderSfStatus();
                    }
                });
            }
        }, "hypermotion-sf-status").start();
    }

    private void renderSfStatus() {
        if (sfStatusView == null) {
            return;
        }
        if (sfBusy) {
            sfStatusView.setText("正在处理，请稍候…（需要 root，root 管理器可能弹窗）");
            return;
        }
        SfPatchManager.Status st = sfStatus;
        if (st == null) {
            sfStatusView.setText(sfProbing ? "正在检查补丁状态…" : "还没读取：点「刷新状态」。");
            return;
        }
        StringBuilder b = new StringBuilder();
        if (!st.rootOk) {
            b.append("状态：无法读取（需要 root）\n").append(st.error);
        } else {
            if (st.propOn) {
                b.append("状态：补丁在位（变形着色器协议 ").append(SfPatchManager.PROTOCOL)
                        .append(" 已通过开机映射校验，实际效果请以屏幕为准）");
            } else if (st.propMounted) {
                b.append("状态：补丁挂着但没被确认（属性值 ").append(st.propValue)
                        .append("）—— 变形不会生效");
            } else if (st.disabled) {
                b.append("状态：已禁用 / 已卸载（重启后使用原厂 SurfaceFlinger）");
            } else if (st.moduleInstalled && st.staged) {
                b.append("状态：已挂载，等待开机校验（开机约 1 分钟后自动确认；\n"
                        + "期间变形不写入，确认后自动生效，不用重启）");
            } else if (st.moduleInstalled) {
                b.append("状态：已安装，等待重启生效");
            } else {
                b.append("状态：未安装（窗口变形不会生效）");
            }
            b.append("\n模块：").append(st.moduleInstalled
                    ? "已安装" + (st.moduleVersion.isEmpty() ? "" : " " + st.moduleVersion)
                    : "未安装");
            b.append(" · 原厂备份：").append(st.backup ? "有" : "无");
            if (st.moduleInstalled
                    && !String.valueOf(SfPatchManager.PROTOCOL).equals(st.moduleProto)) {
                b.append("\n注意：这套补丁是旧协议（").append(st.moduleProto.isEmpty() ? "未标记" : st.moduleProto)
                        .append("），新版运行时会拒绝发变形参数。\n"
                                + "请点「一键安装 / 更新补丁」重新生成并重启手机。");
            } else if (st.stale) {
                b.append("\n注意：补丁里的着色器是旧版，当前窗口变形不会生效。\n"
                        + "请点「一键安装 / 更新补丁」重新生成并重启手机。");
            }
            if (st.pending) {
                b.append("\n上次开机校验未完成：再次开机会自动退回原厂；"
                        + "可先重启一次再重新安装。");
            }
            if (st.logTail.length() > 0) {
                String[] lines = st.logTail.split("\n");
                String last = lines.length > 0 ? lines[lines.length - 1].trim() : "";
                if (last.length() > 120) {
                    last = last.substring(Math.max(0, last.length() - 120));
                }
                if (last.length() > 0) {
                    b.append("\n日志：").append(last);
                }
            }
        }
        sfStatusView.setText(b.toString());
    }

    private void startSfInstall() {
        if (sfBusy) {
            return;
        }
        sfBusy = true;
        renderSfStatus();
        final Sheet pd = Sheet.progress(this, m, "安装变形补丁");
        pd.show();
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                final SfPatchManager.Installed[] res = new SfPatchManager.Installed[1];
                final String[] err = new String[1];
                try {
                    res[0] = SfPatchManager.install(app, new SfPatchManager.Progress() {
                        public void step(final String message) {
                            ui.post(new Runnable() {
                                public void run() {
                                    if (pd.showing()) {
                                        pd.setProgressText(message);
                                    }
                                }
                            });
                        }
                    });
                } catch (Throwable t) {
                    String m0 = t.getMessage();
                    err[0] = m0 == null || m0.length() == 0
                            ? t.getClass().getSimpleName() : m0;
                }
                ui.post(new Runnable() {
                    public void run() {
                        sfBusy = false;
                        if (pd.showing()) {
                            pd.dismiss();
                        }
                        refreshSfStatus();
                        if (err[0] != null) {
                            Sheet.alert(SettingsActivity.this, m, "安装失败", err[0]).show();
                        } else {
                            showSfInstalled(res[0]);
                        }
                    }
                });
            }
        }, "hypermotion-sf-install").start();
    }

    private void showSfInstalled(SfPatchManager.Installed res) {
        if (res == null) {
            return;
        }
        StringBuilder body = new StringBuilder();
        if (res.fromBackup) {
            body.append("本次用上次保存的原厂备份重新生成。\n");
        }
        SfPatchManager.TargetInfo[] ts = res.targets == null
                ? new SfPatchManager.TargetInfo[0] : res.targets;
        if (ts.length == 0) {
            body.append("已写入模块。\n");
        }
        for (SfPatchManager.TargetInfo t : ts) {
            body.append("目标：").append(t.path).append('\n')
                    .append("着色器偏移 0x").append(Integer.toHexString(t.offset))
                    .append("，容量 ").append(t.capacity).append(" 字节，新着色器 ")
                    .append(t.shaderBytes).append(" 字节\n")
                    .append("原厂 SHA-256：").append(shortSha(t.stockSha)).append('\n')
                    .append("补丁 SHA-256：").append(shortSha(t.patchedSha)).append('\n');
        }
        body.append("着色器协议：v").append(res.protocol)
                .append("（新着色器只在开机校验确认真的被 SurfaceFlinger 映射后启用变形）。\n")
                .append("原厂二进制已备份到 ").append(SfPatchManager.STOCK_DIR).append("/。\n\n")
                .append("必须重启手机才会生效（SurfaceFlinger 只在开机时挂载）。")
                .append("重启后在设置页确认状态变成「补丁在位」。");
        Sheet.confirm(this, m, "变形补丁已安装", body.toString(), "立即重启", new Runnable() {
            public void run() {
                reboot();
            }
        }).show();
    }

    private void startSfUninstall() {
        if (sfBusy) {
            return;
        }
        Sheet.confirm(this, m, "卸载变形补丁？",
                "将关闭 persist.hypermotion.sf（值回到 0，下次刷新设置时停发变形参数）并删除模块目录 "
                        + SfPatchManager.MODULE + "；重启后 SurfaceFlinger 回到原厂，"
                        + "不修改系统分区。原厂备份会保留。\n\n"
                        + "重启前当前开机里已挂载的补丁版文件不会立刻消失。",
                "卸载", new Runnable() {
                    public void run() {
                        runSfUninstall();
                    }
                }).show();
    }

    private void runSfUninstall() {
        if (sfBusy) {
            return;
        }
        sfBusy = true;
        renderSfStatus();
        final Sheet pd = Sheet.progress(this, m, "卸载变形补丁");
        pd.show();
        new Thread(new Runnable() {
            public void run() {
                final String[] err = new String[1];
                try {
                    SfPatchManager.uninstall(new SfPatchManager.Progress() {
                        public void step(final String message) {
                            ui.post(new Runnable() {
                                public void run() {
                                    if (pd.showing()) {
                                        pd.setProgressText(message);
                                    }
                                }
                            });
                        }
                    });
                } catch (Throwable t) {
                    String m0 = t.getMessage();
                    err[0] = m0 == null || m0.length() == 0
                            ? t.getClass().getSimpleName() : m0;
                }
                ui.post(new Runnable() {
                    public void run() {
                        sfBusy = false;
                        if (pd.showing()) {
                            pd.dismiss();
                        }
                        refreshSfStatus();
                        if (err[0] != null) {
                            Sheet.alert(SettingsActivity.this, m, "卸载失败", err[0]).show();
                            return;
                        }
                        Sheet.confirm(SettingsActivity.this, m, "已卸载补丁",
                                "模块目录已删除，属性已置 0，重启后 SurfaceFlinger 回到原厂。"
                                        + "原厂备份仍保留在 " + SfPatchManager.STOCK_DIR + "/。",
                                "立即重启", new Runnable() {
                                    public void run() {
                                        reboot();
                                    }
                                }).show();
                    }
                });
            }
        }, "hypermotion-sf-uninstall").start();
    }

    private static String shortSha(String sha) {
        if (sha == null || sha.length() <= 16) {
            return sha == null ? "" : sha;
        }
        return sha.substring(0, 8) + "…" + sha.substring(sha.length() - 8);
    }

    private void refreshEnvRows() {
        if (rootRow == null) {
            return;
        }
        if (rootProbing) {
            setEnv(rootRow, false, "检测中…");
        } else if (rootProbe == null) {
            setEnv(rootRow, false, "点「检测」运行一次 su");
        } else if (rootProbe.ok()) {
            setEnv(rootRow, true, rootProbe.output);
        } else {
            setEnv(rootRow, false, rootProbe.classification());
        }
        if (lsposedRow != null) {
            refreshFrameworkRow();
        }
        if (installRow != null) {
            boolean install = Env.canInstall(this);
            setEnv(installRow, install, install ? "已允许" : "未允许：检查更新后用得到");
        }
        if (coexistRow != null) {
            String found = Env.coexistSummary(this);
            if (found.length() == 0) {
                setEnv(coexistRow, true, "未检测到 HyperCeiler / HyperLight");
            } else {
                // 只提示，不阻断；也不声称「已兼容」。真机日志才是判据。
                setEnv(coexistRow, false, "检测到 " + found
                        + "：可能与过渡时序或桌面布局相互影响。"
                        + "若出现过渡回弹或错位，先关掉「接管打开动画」，或关掉对应模块的动画时长项。"
                        + "此处只提示，不阻断。");
            }
        }
        if (rootProbe != null && !rootProbe.ok()) {
            rootRow.detail.setText(rootProbe.classification()
                    + (rootProbe.trail.length() > 0
                    ? "\n" + firstLine(rootProbe.trail) : ""));
        }
    }

    /**
     * 「LSPosed / Vector」这一行。
     *
     * <p>这一行回答的是两件事，而且顺序很重要：<b>模块进没进进程</b>（看日志与 pid），
     * 然后才是<b>框架装没装</b>（看 root 侧包列表）。以前把它写成「管理器包在不在」，
     * 于是管理器一被隐藏（{@code pm hide}），或者包可见性没匹配上，就显示成「没找到 LSPosed」——
     * 而模块其实正在桌面进程里跑。
     */
    private void refreshFrameworkRow() {
        if (lsposedRow == null) {
            return;
        }
        if (log == null) {
            setEnv(lsposedRow, false, "正在读取模块日志…");
            return;
        }
        String seen = fw != null && fw.present() ? fw.describe() : "";

        // 1) 日志里有模块输出 = 注入成立。主进程（桌面）与 system_server 分开报告，
        //    否则「system_server 还在跑旧版」会和「桌面已经注入 beta.3」拼成一句自相矛盾的话。
        if (log.ok && log.scan.any) {
            ModuleLog.View p = log.primary();
            StringBuilder b = new StringBuilder();
            b.append(p != null && p.name.length() > 0 ? "已注入 " + p.name : "已注入");
            if (p != null) {
                b.append("（pid ").append(p.pid)
                        .append(p.alive ? "，运行中" : "，已退出");
                if (p.version.length() > 0) {
                    b.append("，v").append(p.version);
                }
                b.append("）");
                if (!p.sameVersion()) {
                    b.append("\n主进程里是旧版，重启作用域后才会换");
                }
            }
            ModuleLog.View stale = log.stale();
            if (stale != null && (p == null || stale.pid != p.pid)) {
                b.append("\n").append(stale.name.length() > 0 ? stale.name : "另一个进程")
                        .append("（pid ").append(stale.pid).append("）还是旧版");
                if (stale.server) {
                    // system_server 里的旧 dex 只能靠重启手机换掉：它不影响桌面侧的手势，
                    // 但会一直刷「存活写不进去」，很容易被误读成「模块出问题了」。
                    b.append("，重启手机才会换（不影响桌面侧）");
                }
            }
            setEnv(lsposedRow, true, b.toString());
            return;
        }
        // 2) 日志读不到（多半 root 没授权）：这是「不知道」，不是「没有」。
        if (!log.ok) {
            setEnv(lsposedRow, false, (seen.length() > 0 ? seen + " · " : "")
                    + "读不到模块日志，无法判断是否已注入（" + log.error + "）");
            return;
        }
        // 3) 框架在、但一条模块输出都没有：装了没启用，或者进程还没换。
        if (fw != null && fw.present()) {
            setEnv(lsposedRow, false, seen + " · 还没有装入记录"
                    + (fw.lspdDir ? "（框架目录在位）" : "")
                    + "，点「重启作用域」再看");
            return;
        }
        // 4) 真的没找到框架。
        setEnv(lsposedRow, false, "没找到 LSPosed / Vector：确认已安装并在其中启用 HyperMotion"
                + (fw != null && fw.note.length() > 0 ? "（" + fw.note + "）" : ""));
    }

    private void setEnv(EnvRow row, boolean ok, String detail) {
        if (row == null) {
            return;
        }
        row.title.setText((ok ? "● " : "○ ") + row.name);
        row.title.setTextColor(ok ? m.success : m.onSurfaceVariant);
        row.detail.setTextColor(ok ? m.success : m.onSurfaceVariant);
        row.detail.setText(detail);
    }

    // ---------------------------------------------------------------- 更新

    private void checkUpdate() {
        if (checking) {
            return;
        }
        checking = true;
        setUpdateStatus("正在查询 GitHub…");
        new Thread(new Runnable() {
            public void run() {
                final UpdateChecker.Result r = UpdateChecker.fetch();
                ui.post(new Runnable() {
                    public void run() {
                        checking = false;
                        if (!r.ok()) {
                            setUpdateStatus(r.error);
                            return;
                        }
                        final ReleaseVersion cur = UpdateChecker.current(SettingsActivity.this);
                        UpdateChecker.Release best = null;
                        for (UpdateChecker.Release x : r.releases) {
                            if (x.version == null || x.apkUrl == null) {
                                continue;
                            }
                            boolean allowBeta = sp.getBoolean(Prefs.K_ALLOW_BETA, true);
                            if (x.prerelease && !allowBeta) {
                                continue;
                            }
                            if (x.version.isNewerThan(cur)) {
                                best = x;
                                break;
                            }
                        }
                        if (best == null) {
                            setUpdateStatus("已是最新（v" + (cur == null ? "?" : cur.name()) + "）");
                            return;
                        }
                        setUpdateStatus("发现新版本 v" + best.versionName() + "（" + best.stage() + "）");
                        offerUpdate(best);
                    }
                });
            }
        }, "hypermotion-update").start();
    }

    private void chooseProxy(final TextView label) {
        final String[] names = UpdateChecker.PROXIES;
        int checked = 0;
        String current = UpdateChecker.proxyPrefix(sp);
        for (int i = 0; i < names.length; i++) {
            if (names[i].equals(current)) {
                checked = i;
            }
        }
        Sheet.choice(this, m, "下载代理", names, checked, new M3.IntC() {
            public void onChanged(int which) {
                sp.edit().putString(Prefs.K_GH_PROXY_URL, names[which]).commit();
                label.setText("代理前缀 " + UpdateChecker.proxyPrefix(sp) + "（点这里换）");
            }
        }).show();
    }

    private void offerUpdate(final UpdateChecker.Release r) {
        String body = r.body == null ? "" : r.body.trim();
        if (body.length() > 600) {
            body = body.substring(0, 600) + "…";
        }
        Sheet.confirm(this, m, "HyperMotion v" + r.versionName(),
                (r.prerelease ? "预发布版本，可能不稳定。\n\n" : "") + body
                        + "\n\n" + r.date() + (r.size().length() > 0 ? " · " + r.size() : ""),
                "下载并安装", new Runnable() {
                    public void run() {
                        downloadAndInstall(r);
                    }
                }).show();
    }

    private void showVersionList() {
        setUpdateStatus("正在获取版本列表…");
        new Thread(new Runnable() {
            public void run() {
                final UpdateChecker.Result r = UpdateChecker.fetch();
                ui.post(new Runnable() {
                    public void run() {
                        if (!r.ok()) {
                            setUpdateStatus(r.error);
                            return;
                        }
                        final List<UpdateChecker.Release> list = r.releases;
                        ReleaseVersion cur = UpdateChecker.current(SettingsActivity.this);
                        String[] items = new String[list.size()];
                        for (int i = 0; i < list.size(); i++) {
                            UpdateChecker.Release x = list.get(i);
                            items[i] = "v" + x.versionName() + "  ·  " + x.stage()
                                    + (x.date().length() > 0 ? "  ·  " + x.date() : "")
                                    + (x.version != null && x.version.equals(cur) ? "  （当前）" : "")
                                    + (x.apkUrl == null ? "  · 无 APK" : "");
                        }
                        setUpdateStatus("共 " + list.size() + " 个版本");
                        if (list.isEmpty()) {
                            return;
                        }
                        Sheet.list(SettingsActivity.this, m, "版本列表", items, -1,
                                new M3.IntC() {
                                    public void onChanged(int which) {
                                        UpdateChecker.Release x = list.get(which);
                                        if (x.apkUrl == null) {
                                            toast("这一版没有可下载的 APK");
                                        } else {
                                            downloadAndInstall(x);
                                        }
                                    }
                                }).show();
                    }
                });
            }
        }, "hypermotion-update").start();
    }

    private void downloadAndInstall(final UpdateChecker.Release r) {
        if (downloading) {
            toast("正在下载另一个版本");
            return;
        }
        downloading = true;
        final Sheet pd = Sheet.progress(this, m, "下载 v" + r.versionName());
        pd.show();
        progress = pd;
        new Thread(new Runnable() {
            public void run() {
                try {
                    final File f = UpdateChecker.download(SettingsActivity.this, r, sp,
                            new UpdateChecker.Progress() {
                                public void onProgress(final float fraction) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (fraction < 0) {
                                                pd.setProgress(-1);
                                            } else {
                                                pd.setProgress(Math.round(fraction * 100));
                                            }
                                        }
                                    });
                                }
                            });
                    ui.post(new Runnable() {
                        public void run() {
                            downloading = false;
                            pd.dismiss();
                            setUpdateStatus("已下载 " + f.getName());
                            install(f);
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        public void run() {
                            downloading = false;
                            pd.dismiss();
                            String msg = t.getMessage() == null ? t.getClass().getSimpleName()
                                    : t.getMessage();
                            setUpdateStatus("下载失败：" + msg);
                            toast("下载失败：" + msg);
                        }
                    });
                }
            }
        }, "hypermotion-download").start();
    }

    /** 用系统安装器打开下载好的 APK。 */
    private void install(File f) {
        if (!Env.canInstall(this)) {
            Sheet.confirm(this, m, "需要安装权限",
                    "允许 HyperMotion 安装未知应用，然后重新点一次「检查更新」。",
                    "去允许", new Runnable() {
                        public void run() {
                            Env.openInstallPermission(SettingsActivity.this);
                        }
                    }).show();
            return;
        }
        Uri u = ApkProvider.uriFor(f.getName());
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(u, ApkProvider.MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Throwable t) {
            toast("打不开安装器：" + t.getClass().getSimpleName());
        }
    }

    private void setUpdateStatus(String s) {
        if (updateStatus != null) {
            updateStatus.setText(s);
        }
    }

    // ---------------------------------------------------------------- 重启作用域

    private void confirmRestart() {
        String msg = "会重启：\n"
                + "· 系统桌面 com.miui.home（含最近任务子进程）\n\n"
                + "屏幕会黑一两秒，正在进行的操作会中断。\n\n"
                + "system_server 里的那部分（窗口过渡）要重启手机才生效。";
        String root = rootLine();
        Sheet.confirm(this, m, "重启作用域？", msg + "\n\n" + root, "重启",
                new Runnable() {
                    public void run() {
                        restartScope();
                    }
                }).show();
    }

    private String rootLine() {
        if (rootProbing) {
            return "root：正在检测…";
        }
        if (rootProbe == null) {
            return "root：还没检测（点「运行环境」里的检测）";
        }
        if (rootProbe.ok()) {
            return "root：" + rootProbe.output;
        }
        return "root 不可用（" + rootProbe.classification() + "）——\n"
                + "仍然可以重启：模块会在注入进程里自己退出，让系统把它拉回来。";
    }

    private void restartScope() {
        toast("正在重启作用域…");
        new Thread(new Runnable() {
            public void run() {
                StringBuilder msg = new StringBuilder();
                boolean anyFailed = false;
                boolean askedSelf = false;
                for (String pkg : new String[]{"com.miui.home"}) {
                    RootShell.Result r = RootShell.restartProcess(pkg);
                    msg.append(shortName(pkg)).append('：');
                    if (r.ok()) {
                        msg.append(r.output);
                    } else {
                        anyFailed = true;
                        msg.append("root 没跑通");
                        // 这条请求不需要 root：模块就在那个进程里，读到就自己退出。
                        // 至于「那个进程里到底有没有模块」，现在不靠 prefs 判断 ——
                        // 注入侧写不进远程设置，那样只会永远返回「没有」。
                        if (requestSelfRestart(pkg)) {
                            askedSelf = true;
                            msg.append("；已请求模块自行退出（若它在该进程内，2 秒内生效）");
                        } else {
                            msg.append("；请求也写不进去（设置存储不可写）");
                        }
                    }
                    msg.append('\n');
                }
                if (anyFailed && !askedSelf) {
                    msg.append(killInBackground()).append('\n');
                    msg.append("仍不行就在 root 管理器的终端里执行：\n")
                            .append(RootShell.manualHint("kill -9 $(pidof com.miui.home)")).append('\n');
                }
                if (anyFailed) {
                    msg.append("root 的原因：").append(RootShell.diagnose()).append('\n');
                }
                msg.append(askedSelf
                        ? "等三秒，回诊断页点「刷新」读日志，应能看到一条新的「装入 …」"
                        : "system_server 里的改动要重启手机才生效");
                final String text = msg.toString();
                ui.post(new Runnable() {
                    public void run() {
                        lastRestart = text;
                        dirty = false;
                        toast("重启作用域已执行，结果见诊断页");
                        refreshDirty();
                        // 刚重启完：等进程真的回来（1–3 秒）再读，免得读到旧的最后一行。
                        ui.postDelayed(new Runnable() {
                            public void run() {
                                readLog();
                            }
                        }, 3_500L);
                        // miui.home 被系统重新拉起要几秒，第一次读到旧缓冲时再来一次。
                        ui.postDelayed(new Runnable() {
                            public void run() {
                                readLog();
                            }
                        }, 9_000L);
                        // miui.home 被系统重新拉起要几秒，第一次读到旧缓冲时再来一次。
                        ui.postDelayed(new Runnable() {
                            public void run() {
                                readLog();
                            }
                        }, 9_000L);
                    }
                });
            }
        }).start();
    }

    private boolean requestSelfRestart(String pkg) {
        try {
            // commit 而不是 apply：这条请求写完不到一秒就要杀进程，异步落盘可能还没写出去。
            sp.edit()
                    .putLong(Prefs.K_RESTART, System.currentTimeMillis())
                    .putString(Prefs.K_RESTART_PKG, pkg)
                    .commit();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private String killInBackground() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) {
                return "拿不到 ActivityManager";
            }
            am.killBackgroundProcesses("com.miui.home");
            return "已尝试结束后台进程（桌面可能已重启）";
        } catch (Throwable t) {
            return "结束后台进程也失败了：" + t.getClass().getSimpleName();
        }
    }

    private static String shortName(String pkg) {
        int dot = pkg.lastIndexOf('.');
        return dot < 0 ? pkg : pkg.substring(dot + 1);
    }

    // ---------------------------------------------------------------- 返回

    /** Android 13 起手势返回走 OnBackInvokedDispatcher；旧版仍然走 onBackPressed。 */
    private void registerBack() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        new android.window.OnBackInvokedCallback() {
                            public void onBackInvoked() {
                                handleBack();
                            }
                        });
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (finishing) {
            return;
        }
        if (tab != 0) {
            show(0);
            return;
        }
        finishing = true;
        content.animate().alpha(0f).translationX(m.dp(24)).setDuration(140)
                .withEndAction(new Runnable() {
                    public void run() {
                        finish();
                        overridePendingTransition(0, 0);
                    }
                }).start();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        // 下载还开着就退出页面时，别把对话框挂在已销毁的 Activity 上。
        if (progress != null && progress.showing()) {
            progress.dismiss();
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 小工具

    private void markDirty() {
        dirty = true;
        refreshDirty();
    }

    private void refreshDirty() {
        if (dirtyHint != null) {
            dirtyHint.setVisibility(dirty ? View.VISIBLE : View.GONE);
        }
    }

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

    /** 写设置一律 commit：紧接着的「重启作用域」会杀进程，异步落盘可能来不及。 */
    private void wBool(String key, boolean v) {
        sp.edit().putBoolean(key, v).commit();
        markDirty();
    }

    private void wFloat(String key, float v) {
        sp.edit().putFloat(key, v).commit();
        markDirty();
    }

    private void wCustom(String key, float v) {
        SharedPreferences.Editor e = sp.edit().putFloat(key, v);
        if (preset() != Prefs.PRESET_CUSTOM) {
            e.putInt(Prefs.K_PRESET, Prefs.PRESET_CUSTOM);
        }
        e.commit();
        markDirty();
    }

    private void resetDefaults() {
        sp.edit().clear().commit();
        dirty = true;
        toast("已恢复默认设置；重启作用域后生效");
        show(0);
    }

    private void copy(String s) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("HyperMotion 诊断", s));
            toast("已复制");
        } catch (Throwable t) {
            toast("复制失败：" + t.getClass().getSimpleName());
        }
    }

    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            toast("没有可用的浏览器");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 构建时写进的版本（{@code rt/BuildInfo}），与注入进程日志里的版本是同一个来源。 */
    private String versionName() {
        return BuildInfo.VERSION;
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

    private static String firstLine(String s) {
        if (s == null || s.length() == 0) {
            return "";
        }
        int nl = s.indexOf('\n');
        String line = nl < 0 ? s : s.substring(0, nl);
        return line.length() > 160 ? line.substring(0, 160) + "…" : line;
    }
}
