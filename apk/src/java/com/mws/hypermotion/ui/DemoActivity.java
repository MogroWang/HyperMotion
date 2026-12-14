package com.mws.hypermotion.ui;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.mws.hypermotion.rt.Prefs;

/**
 * 文章图 1 的本地复刻。
 *
 * <p>它存在的理由不是好看，而是<b>可验证</b>：运动引擎（闭式弹簧、24 行网格、打断、并行的
 * 记录、单一写入者）在真机上跑起来是这种感觉，不需要先 root，也不需要先打补丁。桌面那边用的是
 * 同一套代码，所以这里看到的加速度曲线、落地时机、掉头时有没有停顿，都不是另写的一份。
 *
 * <p>界面刻意压到最少：一排情境、三个开关。速度与跟手强度跟着设置页走 —— 演示要验证的
 * 是「和桌面同一套参数」，而不是再给一套自己的旋钮。
 */
public final class DemoActivity extends Activity {

    private M3 m;
    private DemoView view;
    private TextView[] chips;
    private TextView[] toggles;
    private FrameLayout root;
    private LinearLayout panel;
    private int insetTop;
    private int insetBottom;
    private boolean finishing;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            m = new M3(this, getSharedPreferences(Prefs.GROUP, MODE_PRIVATE)
                    .getBoolean(Prefs.K_DYNAMIC_COLOR, true));
        } catch (Throwable t) {
            android.util.Log.e("HyperMotion", "演示页初始化失败", t);
            setContentView(fallback(t));
            return;
        }
        try {
            setupWindow();
            setContentView(build());
            // 同设置页：DecorView 建好之后才能取 WindowInsetsController。
            applyBarIcons();
            registerBack();
        } catch (Throwable t) {
            android.util.Log.e("HyperMotion", "演示页初始化失败", t);
            setContentView(fallback(t));
        }
    }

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

    /** 深色壁纸配浅色图标。必须在 setContentView 之后（DecorView 才存在）。 */
    private void applyBarIcons() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c =
                        getWindow().getDecorView().getWindowInsetsController();
                if (c != null) {
                    c.setSystemBarsAppearance(0,
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("HyperMotion", "系统栏图标没设上：" + t);
        }
    }

    /** 出错时的兜底页：把异常栈画出来，而不是闪退。 */
    private View fallback(Throwable t) {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF131317);
        box.setPadding(Math.round(20 * density), Math.round(48 * density),
                Math.round(20 * density), Math.round(20 * density));

        TextView title = new TextView(this);
        title.setText("演示页没能起来");
        title.setTextColor(0xFFFF8A8A);
        title.setTextSize(18);
        box.addView(title);

        TextView hint = new TextView(this);
        hint.setText("把下面这段发给开发者就够了。桌面上的功能不受影响。");
        hint.setTextColor(0xFF9AA3B2);
        hint.setTextSize(13);
        hint.setPadding(0, Math.round(10 * density), 0, Math.round(12 * density));
        box.addView(hint);

        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        TextView trace = new TextView(this);
        trace.setText(sw.toString());
        trace.setTextColor(0xFFD8DEE9);
        trace.setTextSize(11);
        trace.setTypeface(android.graphics.Typeface.MONOSPACE);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(trace);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return box;
    }

    private View build() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF131317);

        view = new DemoView(this, m);
        SharedPreferences sp = getSharedPreferences(Prefs.GROUP, MODE_PRIVATE);
        view.setSpeed(sp.getFloat(Prefs.K_SPEED, 1f));
        view.setGain(sp.getFloat(Prefs.K_VELOCITY_GAIN, 1f));
        if (!sp.getBoolean(Prefs.K_GENIE, true)) {
            view.toggleGenie();
        }
        view.onManual = new Runnable() {
            public void run() {
                select(0);
            }
        };
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xE60E0F12);
        this.panel = panel;

        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(m.dp(12), m.dp(10), m.dp(12), m.dp(4));
        chips = new TextView[DemoView.NAMES.length + 1];
        chips[0] = chip("自己上手");
        chips[0].setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                guard("切到自己上手", new Runnable() {
                    public void run() {
                        view.playManual();
                        select(0);
                    }
                });
            }
        });
        row.addView(chips[0]);
        for (int i = 0; i < DemoView.NAMES.length; i++) {
            final int idx = i;
            chips[i + 1] = chip(DemoView.NAMES[i]);
            chips[i + 1].setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    guard("切换情境", new Runnable() {
                        public void run() {
                            view.play(idx);
                            select(idx + 1);
                        }
                    });
                }
            });
            row.addView(chips[i + 1]);
        }
        scroller.addView(row);
        panel.addView(scroller);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(m.dp(12), 0, m.dp(12), m.dp(10));
        toggles = new TextView[3];
        toggles[0] = toggle("慢放 ×4", new Runnable() {
            public void run() {
                view.toggleSlow();
            }
        }, 0);
        toggles[1] = toggle("显示每行", new Runnable() {
            public void run() {
                view.toggleRows();
            }
        }, 1);
        toggles[2] = toggle("变形", new Runnable() {
            public void run() {
                view.toggleGenie();
            }
        }, 2);
        for (TextView t : toggles) {
            tools.addView(t);
        }
        panel.addView(tools);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        root.addView(panel, plp);

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets b = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    insetTop = b.top;
                    insetBottom = b.bottom;
                } else {
                    insetTop = insets.getSystemWindowInsetTop();
                    insetBottom = insets.getSystemWindowInsetBottom();
                }
                applyInsets();
                return insets;
            }
        });
        // 面板高度到布局结束才知道：用它的实测高度当作「手机屏幕」的下边界。
        panel.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot,
                                       int or, int ob) {
                applyInsets();
            }
        });
        select(1);
        return root;
    }

    /** 把系统栏与底部面板让出来：演示里的「手机屏幕」只到面板上沿。 */
    private void applyInsets() {
        if (panel != null) {
            panel.setPadding(0, 0, 0, insetBottom);
        }
        if (view != null) {
            int panelH = panel == null ? m.dp(96) : Math.max(m.dp(72), panel.getHeight()
                    - insetBottom);
            view.setInsets(insetTop, insetBottom + panelH);
        }
    }

    private TextView chip(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(12.5f);
        t.setTextColor(0xFFE8EBF0);
        t.setBackground(m.shape(0xFF26262C, 999));
        t.setPadding(m.dp(14), m.dp(8), m.dp(14), m.dp(8));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.rightMargin = m.dp(8);
        t.setLayoutParams(p);
        return t;
    }

    private TextView toggle(final String name, final Runnable r, final int index) {
        final TextView t = chip(name);
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                guard(name, new Runnable() {
                    public void run() {
                        r.run();
                        t.setText(label(index));
                        t.setTextColor(0xFFE8EBF0);
                    }
                });
            }
        });
        t.setText(label(index));
        return t;
    }

    private String label(int index) {
        switch (index) {
            case 0:
                return view.slow() ? "慢放 ×4 ·开" : "慢放 ×4";
            case 1:
                return view.showRows() ? "显示每行 ·开" : "显示每行";
            default:
                return view.genieOn() ? "变形 ·开" : "变形 ·关";
        }
    }

    /** 高亮当前情境：0 是「自己上手」。 */
    private void select(int index) {
        if (chips == null) {
            return;
        }
        for (int i = 0; i < chips.length; i++) {
            boolean on = i == index;
            chips[i].setTextColor(on ? 0xFF131317 : 0xFFE8EBF0);
            chips[i].setBackground(m.shape(on ? 0xFFFFFFFF : 0xFF26262C, 999));
        }
    }

    private void guard(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            android.util.Log.e("HyperMotion", "演示页操作失败：" + what, t);
            android.widget.Toast.makeText(this,
                    what + " 失败：" + t.getClass().getSimpleName(), android.widget.Toast.LENGTH_LONG)
                    .show();
        }
    }

    private void registerBack() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        new android.window.OnBackInvokedCallback() {
                            public void onBackInvoked() {
                                finishSoftly();
                            }
                        });
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        finishSoftly();
    }

    /** 返回：先让画面淡出，再结束 —— 手势返回不该「啪」一下切走。 */
    private void finishSoftly() {
        if (finishing) {
            return;
        }
        finishing = true;
        if (view != null) {
            try {
                view.stop();
            } catch (Throwable ignored) {
            }
        }
        root.animate().alpha(0f).setDuration(140).withEndAction(new Runnable() {
            public void run() {
                finish();
                overridePendingTransition(0, 0);
            }
        }).start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (view != null) {
            try {
                view.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (view != null) {
            try {
                view.start();
            } catch (Throwable t) {
                android.util.Log.e("HyperMotion", "演示页启动失败", t);
            }
        }
    }
}
