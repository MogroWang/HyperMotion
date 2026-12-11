package io.github.mogrowang.hypermotion.rt;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 日志：一条去 logcat（tag {@code HyperMotion}），一条留在环形缓冲里，供设置界面的
 * 「诊断」页读出来 —— 手机上的问题没法接 adb 时，只能靠这条路径。
 *
 * <p>Xposed 的 {@code XposedBridge.log} 用反射调用：这个类在模块自己的进程（设置界面）里
 * 也会被用到，那里没有 XposedBridge。
 */
public final class HLog {

    public static final String TAG = "HyperMotion";

    private static final int CAPACITY = 400;
    private static final ArrayDeque<String> RING = new ArrayDeque<String>(CAPACITY);
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static volatile boolean verbose;
    private static volatile boolean logcat = true;

    private HLog() {
    }

    public static void setVerbose(boolean v) {
        verbose = v;
    }

    public static boolean verbose() {
        return verbose;
    }

    public static void v(String msg) {
        if (verbose) {
            i(msg);
        }
    }

    public static void i(String msg) {
        String line = TIME.format(new Date()) + " " + msg;
        synchronized (RING) {
            RING.addLast(line);
            while (RING.size() > CAPACITY) {
                RING.removeFirst();
            }
        }
        emit(line);
    }

    public static void w(String msg) {
        i("W " + msg);
    }

    public static void e(String msg, Throwable t) {
        i("E " + msg + (t == null ? "" : ": " + t.getClass().getSimpleName() + " "
                + String.valueOf(t.getMessage())));
    }

    /** 最近的日志，新的在后。 */
    public static String[] recent(int max) {
        synchronized (RING) {
            int n = Math.min(max, RING.size());
            String[] out = new String[n];
            int i = 0;
            int skip = RING.size() - n;
            for (String s : RING) {
                if (skip-- > 0) {
                    continue;
                }
                out[i++] = s;
            }
            return out;
        }
    }

    public static void clear() {
        synchronized (RING) {
            RING.clear();
        }
    }

    private static void emit(String line) {
        if (logcat) {
            try {
                android.util.Log.i(TAG, line);
            } catch (Throwable ignored) {
                // 极少数环境里 Log 不可用，别为了日志把功能弄崩。
            }
        }
        try {
            Class<?> bridge = Class.forName("de.robv.android.xposed.XposedBridge");
            bridge.getMethod("log", String.class).invoke(null, TAG + ": " + line);
        } catch (Throwable ignored) {
            // 不在注入环境里（设置界面进程），只留环形缓冲。
        }
    }
}
