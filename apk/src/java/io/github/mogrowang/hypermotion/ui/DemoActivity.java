package io.github.mogrowang.hypermotion.ui;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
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
        m = new M3(this);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setStatusBarColor(0xFF131317);
        getWindow().setNavigationBarColor(0xFF131317);
        setContentView(build());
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
                    view.play(idx);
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
        root.addView(toggles);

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
                r.run();
                t.setText(view.label(name));
            }
        });
        parent.addView(t);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (view != null) {
            view.stop();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (view != null) {
            view.start();
        }
    }
}
