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

    /**
     * 三个作用域进程里最近一次「装入」的时刻（毫秒）；0 表示一个都没装进去。
     *
     * <p>它比「管理器装没装」更接近用户真正想知道的事：模块有没有进到进程里。
     * 管理器包名各家不同，而且会被包可见性挡住，注入时间戳不会。
     */
    static long lastInjected(android.content.SharedPreferences sp) {
        long best = 0;
        String[] keys = {
                "com.miui.home", "com.android.systemui", "system", "com.miui.home:recents",
        };
        for (String p : keys) {
            long t = sp.getLong("diag." + p + ".boot", 0);
            if (t > best) {
                best = t;
            }
        }
        return best;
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
