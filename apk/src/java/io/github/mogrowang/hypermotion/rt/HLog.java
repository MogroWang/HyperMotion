package io.github.mogrowang.hypermotion.rt;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 日志：一条走框架的 {@code log()}（进 LSPosed / Vector 的日志页），一条留在环形缓冲里。
 *
 * <p>模块代码在设置界面进程里也会用到这个类，那里没有框架，所以 logger 是可选的：
 * 没 attach 就只写 logcat。
 */
public final class HLog {

    public static final String TAG = "HyperMotion";

    private static final int CAPACITY = 500;
    private static final ArrayDeque<String> RING = new ArrayDeque<String>(CAPACITY);
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    /** 框架提供的日志出口。 */
    public interface Sink {
        void log(int priority, String tag, String msg, Throwable tr);
    }

    private static volatile Sink sink;
    private static volatile boolean verbose;

    private HLog() {
    }

    public static void attach(Sink s) {
        sink = s;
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
        write(Log.INFO, msg, null);
    }

    public static void w(String msg) {
        write(Log.WARN, msg, null);
    }

    public static void e(String msg, Throwable t) {
        write(Log.ERROR, msg, t);
    }

    private static void write(int priority, String msg, Throwable t) {
        String line = TIME.format(new Date()) + " " + msg;
        synchronized (RING) {
            RING.addLast(line);
            while (RING.size() > CAPACITY) {
                RING.removeFirst();
            }
        }
        try {
            Log.println(priority, TAG, t == null ? line : line + "\n" + Log.getStackTraceString(t));
        } catch (Throwable ignored) {
            // 有些进程里 Log 不可用，别为了日志把功能弄崩。
        }
        Sink s = sink;
        if (s != null) {
            try {
                s.log(priority, TAG, line, t);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 最近的日志，新的在后。 */
    public static String[] recent(int max) {
        synchronized (RING) {
            int n = Math.min(max, RING.size());
            String[] out = new String[n];
            int skip = RING.size() - n;
            int i = 0;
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
}
