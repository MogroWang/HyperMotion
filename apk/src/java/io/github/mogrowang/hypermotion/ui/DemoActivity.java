package io.github.mogrowang.hypermotion.ui;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

/**
 * 文章图 1 的本地复刻。
 *
 * <p>它存在的理由不是好看，而是<b>可验证</b>：运动引擎（闭式弹簧、24 行网格、打断、并行的
 * 记录、单一写入者）在真机上跑起来是这种感觉，不需要先 root、也不需要先打补丁。桌面那边用的
 * 是同一套代码，所以这里看到的加速度曲线、落地时机、掉头时有没有停顿，都不是另写的一份。
 *
 * <p>复刻了文章里几张图的要点：
 * <ul>
 *   <li>图 1：窗口沿纵向划分为 24 行，每行由自己的弹簧驱动；手指是脚本模拟的白点。
 *   <li>图 3：拖到中途停住时，<b>逐帧原始判定</b>会在阈值附近反复翻转，滞回不会。顶部那条
 *       细带同时画出两者，并记翻转次数与首次反应时刻。
 *   <li>图 6：桌面缩放有两个写入者时会在两值之间跳动；打开「模拟两个写入者」就能看到。
 *   <li>图 7 / 并行：关窗的目标固定，落地时用 δ 补偿桌面的缩放，窗口与图标才重合。
 *   <li>图 11：图标交接有三种做法（立刻藏 / 晚一帧 / 同一批提交），其中「立刻藏」会闪缺一帧。
 * </ul>
 */
public final class DemoActivity extends Activity {

    private M3 m;
    private DemoView view;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            m = new M3(this);
        } catch (Throwable t) {
            // 连设计系统都起不来时也要给出画面，而不是闪退。
            android.util.Log.e("HyperMotion", "演示页初始化失败", t);
            setContentView(fallback(t));
            return;
        }
        try {
            setContentView(build());
        } catch (Throwable t) {
            // 演示页是个诊断工具，它自己崩掉就什么都查不了了。把栈原样摊在屏幕上，
            // 同时写 logcat（tag HyperMotion），至少能拿到可复现的信息。
            android.util.Log.e("HyperMotion", "演示页初始化失败", t);
            setContentView(fallback(t));
        }
    }

    /** 出错时的兜底页：把异常栈画出来，而不是闪退。 */
    private View fallback(Throwable t) {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF131317);
        box.setPadding(Math.round(20 * density), Math.round(40 * density),
                Math.round(20 * density), Math.round(20 * density));

        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("演示页没能起来");
        title.setTextColor(0xFFFF8A8A);
        title.setTextSize(18);
        box.addView(title);

        android.widget.TextView hint = new android.widget.TextView(this);
        hint.setText("把下面这段发给开发者就够了。桌面上的功能不受影响。");
        hint.setTextColor(0xFF9AA3B2);
        hint.setTextSize(13);
        hint.setPadding(0, Math.round(10 * density), 0, Math.round(12 * density));
        box.addView(hint);

        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        android.widget.TextView trace = new android.widget.TextView(this);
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
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF131317);

        view = new DemoView(this, m);
        root.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        HorizontalScrollView chips = new HorizontalScrollView(this);
        chips.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(m.dp(12), m.dp(10), m.dp(12), m.dp(10));
        for (int i = 0; i < DemoView.NAMES.length; i++) {
            final int idx = i;
            View c = chip(DemoView.NAMES[i], false);
            c.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    guard("切换情境", new Runnable() {
                        public void run() {
                            view.play(idx);
                        }
                    });
                }
            });
            row.addView(c);
        }
        chips.addView(row);
        root.addView(chips);

        LinearLayout toggles = new LinearLayout(this);
        toggles.setOrientation(LinearLayout.HORIZONTAL);
        toggles.setPadding(m.dp(12), 0, m.dp(12), m.dp(14));
        addToggle(toggles, "慢放 ×4", new Runnable() {
            public void run() {
                view.toggleSlow();
            }
        });
        addToggle(toggles, "显示每一条", new Runnable() {
            public void run() {
                view.toggleRows();
            }
        });
        addToggle(toggles, "滞回", new Runnable() {
            public void run() {
                view.toggleHysteresis();
            }
        });
        addToggle(toggles, "两个写入者", new Runnable() {
            public void run() {
                view.toggleTwoWriters();
            }
        });
        addToggle(toggles, "交接方式", new Runnable() {
            public void run() {
                view.cycleHandoff();
            }
        });
        // 五个开关在窄屏上放不下：包一层横向滚动，别让最后一个被裁掉。
        HorizontalScrollView toggleScroll = new HorizontalScrollView(this);
        toggleScroll.setHorizontalScrollBarEnabled(false);
        toggleScroll.addView(toggles);
        root.addView(toggleScroll);

        return root;
    }

    private View chip(String s, boolean on) {
        android.widget.TextView t = new android.widget.TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(on ? 0xFF131317 : 0xFFFFFFFF);
        t.setBackgroundColor(on ? 0xFFFFFFFF : 0xFF26262C);
        t.setPadding(m.dp(14), m.dp(8), m.dp(14), m.dp(8));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.rightMargin = m.dp(8);
        t.setLayoutParams(p);
        return t;
    }

    private void addToggle(LinearLayout parent, final String name, final Runnable r) {
        final android.widget.TextView t = (android.widget.TextView) chip(name, false);
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                guard(name, new Runnable() {
                    public void run() {
                        r.run();
                        t.setText(view.label(name));
                    }
                });
            }
        });
        parent.addView(t);
    }

    /** 点击里出的任何异常都留在屏幕上：演示页是诊断工具，不能因为点一下就闪退。 */
    private void guard(String what, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            android.util.Log.e("HyperMotion", "演示页操作失败：" + what, t);
            android.widget.Toast.makeText(this,
                    what + " 失败：" + t.getClass().getSimpleName() + " " + t.getMessage(),
                    android.widget.Toast.LENGTH_LONG).show();
        }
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
