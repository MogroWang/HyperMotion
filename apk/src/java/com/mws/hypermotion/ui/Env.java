package com.mws.hypermotion.ui;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;

import java.io.File;

/**
 * 运行环境：root、LSPosed/Vector、作用域是否真的生效。
 *
 * <p>这三件事必须分开看，因为它们的失败长得一模一样 —— 都是「开了没效果」，修法却完全不同：
 *
 * <ul>
 *   <li><b>没有 root</b>：su 根本执行不了，模块永远进不了目标进程；</li>
 *   <li><b>没有框架</b>：装了 LSPosed 但没启用模块，或者版本太老不支持 API 102；</li>
 *   <li><b>没有重启</b>：作用域勾了，进程还是旧的，模块不在里面。</li>
 * </ul>
 *
 * <p>这里只做「能不能看到」这一层判断：root 用 {@link RootShell#probe()} 真的跑一次 su；
 * 框架看管理器包在不在；作用域看注入进程有没有写过诊断心跳（{@link SettingsActivity} 里读）。
 */
final class Env {

    /**
     * LSPosed（新旧包名）、Vector、以及各家 root 管理器。
     *
     * <p>光列在这里还不够：Android 11 起应用默认看不到别的应用，必须在
     * {@code AndroidManifest.xml} 的 {@code <queries>} 里也声明一遍，否则
     * {@code getPackageInfo} 会抛 {@code NameNotFoundException} —— 表现就是
     * 「明明装了、也启用了，App 里却说没找到」。
     */
    static final String[] LSPOSED = {
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "com.lsposed.manager",
            "org.lsposed.vector",
    };
    static final String[] ROOT_MANAGERS = {
            "com.topjohnwu.magisk",
            "me.weishu.kernelsu",
            "me.bmax.apatch",
    };

    /**
     * 可能与动画时序 / 桌面几何相互影响的模块：HyperCeiler（西米露）与 HyperLight。
     *
     * <p>只做检测与提示，不阻断、也不写「已兼容」的结论 —— 它们改的是系统动画时长、桌面布局、
     * 手势区等；和 HyperMotion 的接管/启发式会不会打架要到真机上看日志才知道。
     * 包名也要写进 {@code AndroidManifest.xml} 的 {@code <queries>}，否则这里看不到（同 {@link #LSPOSED}）。
     */
    static final String[][] COEXIST = {
            {"com.sevtinge.hyperceiler", "HyperCeiler（西米露）"},
            {"com.kiminonawa.HyperLight", "HyperLight"},
    };

    /** 检测到的共存模块摘要（名称 + 版本，用 · 连接）；没有返回空串。 */
    static String coexistSummary(Context c) {
        StringBuilder b = new StringBuilder();
        for (String[] m : COEXIST) {
            String version = versionOf(c, m[0]);
            if (version == null) {
                continue;
            }
            if (b.length() > 0) {
                b.append(" · ");
            }
            b.append(m[1]);
            if (version.length() > 0) {
                b.append(' ').append(version);
            }
        }
        return b.toString();
    }

    /** 包版本名；没装返回 null，装了但版本名为空返回空串。 */
    static String versionOf(Context c, String pkg) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(pkg, 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 一个环境项。 */
    static final class Item {
        final String title;
        final boolean ok;
        final String detail;

        Item(String title, boolean ok, String detail) {
            this.title = title;
            this.ok = ok;
            this.detail = detail;
        }
    }

    private Env() {
    }

    static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 找到第一个装了的管理器包名；没有返回 null。 */
    static String first(Context c, String[] pkgs) {
        for (String p : pkgs) {
            if (installed(c, p)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 框架本体（LSPosed / Vector）的探测结果。
     *
     * <p>为什么不只用 {@link PackageManager}：管理器那只 APK 可能被「隐藏管理器」功能藏起来
     * （{@code pm hide}），也可能换了包名。那时 {@code getPackageInfo} 照样抛
     * {@code NameNotFoundException}，界面就会说「没找到 LSPosed」，而框架明明在跑。
     * 有 root 时改看两处更硬的证据：{@code pm list packages} 的完整列表，以及框架自己的
     * 工作目录 {@code /data/adb/lspd}。
     */
    static final class Framework {
        /** 管理器包名；空串表示没看到。 */
        String pkg = "";
        /** 显示名；空串表示连框架都没看到。 */
        String label = "";
        /** {@code /data/adb/lspd} 存在 —— 框架本体装上了（与管理器可见与否无关）。 */
        boolean lspdDir;
        /** 结论是不是来自 root（false 表示退回了 PackageManager）。 */
        boolean viaRoot;
        /** root 探测失败原因（不影响结论，只用于提示）。 */
        String note = "";

        boolean present() {
            return pkg.length() > 0 || lspdDir;
        }

        String describe() {
            if (pkg.length() > 0) {
                return label + "（" + pkg + "）";
            }
            if (lspdDir) {
                return "框架在位（管理器不可见）";
            }
            return "没找到";
        }
    }

    static Framework framework(Context c) {
        Framework f = new Framework();
        RootShell.Result r = RootShell.run(
                "pm list packages 2>/dev/null | grep -iE 'lsposed|vector'; "
                        + "ls -d /data/adb/lspd 2>/dev/null", RootShell.SU_PATHS, 8L);
        if (r.ok()) {
            f.viaRoot = true;
            String out = r.output == null ? "" : r.output;
            for (String raw : out.split("\n")) {
                String line = raw.trim();
                if (line.startsWith("package:")) {
                    String p = line.substring(8).trim();
                    if (p.length() > 0 && (f.pkg.length() == 0 || p.startsWith("org.lsposed"))) {
                        f.pkg = p;
                    }
                } else if (line.contains("/data/adb/lspd")) {
                    f.lspdDir = true;
                }
            }
            if (f.pkg.length() > 0) {
                f.label = f.pkg.contains("vector") ? "Vector" : "LSPosed";
            }
            return f;
        }
        f.note = r.classification();
        String p = first(c, LSPOSED);
        if (p != null) {
            f.pkg = p;
            f.label = p.contains("vector") ? "Vector" : "LSPosed";
        }
        return f;
    }

    /** 打开一个应用（没有就返回 false）。 */
    static boolean open(Context c, String pkg) {
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) {
                return false;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 打开系统里「安装未知应用」的授权页（部分 ROM 没有这一页，就退到应用详情）。 */
    static void openInstallPermission(Context c) {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + c.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 能不能装 APK（Android 8 起要单独授权）。 */
    static boolean canInstall(Context c) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                return c.getPackageManager().canRequestPackageInstalls();
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 管理器（root 或框架）里可能有的 su 痕迹，只用于诊断文字。 */
    static String rootTraces() {
        StringBuilder b = new StringBuilder();
        String[] paths = {"/data/adb/magisk", "/data/adb/ksu", "/data/adb/ap", "/debug_ramdisk/su"};
        for (String p : paths) {
            try {
                if (new File(p).exists()) {
                    b.append(p).append(' ');
                }
            } catch (Throwable ignored) {
            }
        }
        return b.toString().trim();
    }

    static String packageLabel(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable t) {
            return pkg;
        }
    }
}
