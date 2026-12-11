package io.github.mogrowang.hypermotion.rt;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.lang.reflect.Method;

/**
 * 设置。跨进程读的是模块自己那份 SharedPreferences —— 用 Xposed 的 {@link XSharedPreferences}
 * 反射封装，因为设置界面进程里没有 Xposed 的类。
 *
 * <p>模块声明了 {@code xposedsharedprefs=true}，LSPosed 会把该文件置为世界可读，注入到桌面 /
 * SystemUI 的代码于是能读到同一份开关。读不到时一律退回默认值（功能开、模式 auto），
 * 而不是崩掉。
 */
public final class Prefs {

    /** 模块自己的包名。 */
    public static final String PKG = "io.github.mogrowang.hypermotion";
    public static final String FILE = "hypermotion";

    // ---- 键名：一旦发布就不要改名（旧版本用户的设置会丢）。
    public static final String K_ENABLED = "enabled";
    public static final String K_MODE = "mode";
    public static final String K_ADDITIVE = "additive";
    public static final String K_GENIE = "genie";
    public static final String K_HYSTERESIS = "hysteresis";
    public static final String K_POS_RESPONSE = "pos_response";
    public static final String K_SCALE_RESPONSE = "scale_response";
    public static final String K_LAYOUT_RESPONSE = "layout_response";
    public static final String K_EXTRA_RESPONSE = "extra_response";
    public static final String K_PAUSE_THETA = "pause_theta";
    public static final String K_PAUSE_DELTA = "pause_delta";
    public static final String K_BLUR = "blur";
    public static final String K_VERBOSE = "verbose";
    public static final String K_TARGETS = "targets_override";

    /** 模式：auto 只做 ROM 无关的加法偏移；structured 尝试结构化接管；off 不注入。 */
    public static final String MODE_AUTO = "auto";
    public static final String MODE_STRUCTURED = "structured";
    public static final String MODE_OFF = "off";

    private final SharedPreferences sp;
    private final boolean remoteFlag;

    private Prefs(SharedPreferences sp, boolean remote) {
        this.sp = sp;
        this.remoteFlag = remote;
    }

    /** 设置界面进程：直接写自己的 SharedPreferences。 */
    public static Prefs local(Context context) {
        return new Prefs(context.getSharedPreferences(FILE, Context.MODE_PRIVATE), false);
    }

    /** 注入进程：反射读 XSharedPreferences。 */
    public static Prefs remote() {
        try {
            Class<?> c = Class.forName("de.robv.android.xposed.XSharedPreferences");
            Object inst = c.getConstructor(String.class, String.class).newInstance(PKG, FILE);
            Method reload = c.getMethod("reload");
            reload.invoke(inst);
            Method changed = null;
            try {
                changed = c.getMethod("hasFileChanged");
            } catch (Throwable ignored) {
            }
            if (changed != null) {
                changed.invoke(inst);
            }
            return new Prefs((SharedPreferences) inst, true);
        } catch (Throwable t) {
            HLog.w("读不到 XSharedPreferences，退回默认值: " + t);
            return new Prefs(new MemoryPrefs(), true);
        }
    }

    public boolean isRemote() {
        return remoteFlag;
    }

    /** 注入进程每帧前确认一次文件有没有变，变了就重载。 */
    public void refresh() {
        if (!remoteFlag) {
            return;
        }
        try {
            Class<?> c = sp.getClass();
            c.getMethod("reload").invoke(sp);
        } catch (Throwable ignored) {
        }
    }

    public SharedPreferences raw() {
        return sp;
    }

    public boolean enabled() {
        return sp.getBoolean(K_ENABLED, true);
    }

    public String mode() {
        return sp.getString(K_MODE, MODE_AUTO);
    }

    public boolean additive() {
        return sp.getBoolean(K_ADDITIVE, true);
    }

    public boolean genie() {
        return sp.getBoolean(K_GENIE, true);
    }

    public boolean hysteresis() {
        return sp.getBoolean(K_HYSTERESIS, true);
    }

    public boolean blur() {
        return sp.getBoolean(K_BLUR, false);
    }

    public float posResponse() {
        return sp.getFloat(K_POS_RESPONSE, 0.35f);
    }

    public float scaleResponse() {
        return sp.getFloat(K_SCALE_RESPONSE, 0.35f);
    }

    public float layoutResponse() {
        return sp.getFloat(K_LAYOUT_RESPONSE, 0.42f);
    }

    /**
     * 松手后的「修正」用多长的 response。比主飞行短一些：它是一个误差项，不是运动本身，
     * 拖太久会与系统的曲线互相拉扯。
     */
    public float extraResponse() {
        return sp.getFloat(K_EXTRA_RESPONSE, 0.28f);
    }

    public float pauseTheta() {
        return sp.getFloat(K_PAUSE_THETA, 240f);
    }

    public float pauseDelta() {
        return sp.getFloat(K_PAUSE_DELTA, 60f);
    }

    public String targetsOverride() {
        return sp.getString(K_TARGETS, "");
    }

    /** 判断某个进程该不该注入。桌面与 SystemUI 走不同分支，framework 只放最小的一部分。 */
    public boolean shouldInject(String packageName) {
        return enabled() && !MODE_OFF.equals(mode());
    }

    /** 极简的内存实现：XSharedPreferences 不可用时的兜底，读出来都是默认值。 */
    private static final class MemoryPrefs implements SharedPreferences {
        public java.util.Map<String, ?> getAll() {
            return new java.util.HashMap<String, Object>();
        }

        public String getString(String k, String d) {
            return d;
        }

        public java.util.Set<String> getStringSet(String k, java.util.Set<String> d) {
            return d;
        }

        public int getInt(String k, int d) {
            return d;
        }

        public long getLong(String k, long d) {
            return d;
        }

        public float getFloat(String k, float d) {
            return d;
        }

        public boolean getBoolean(String k, boolean d) {
            return d;
        }

        public boolean contains(String k) {
            return false;
        }

        public Editor edit() {
            throw new UnsupportedOperationException("read-only fallback");
        }

        public void registerOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener l) {
        }

        public void unregisterOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener l) {
        }
    }

    /** 设置界面的写入端。 */
    public static void write(SharedPreferences sp, String key, boolean value) {
        sp.edit().putBoolean(key, value).apply();
    }

    public static void write(SharedPreferences sp, String key, float value) {
        sp.edit().putFloat(key, value).apply();
    }

    public static void write(SharedPreferences sp, String key, String value) {
        sp.edit().putString(key, value).apply();
    }

    /** 让模块自己的 prefs 文件可被其他进程读（设置界面在改动后调用一次）。 */
    public static void makeWorldReadable(Context context) {
        try {
            File dir = new File(context.getApplicationInfo().dataDir, "shared_prefs");
            File f = new File(dir, FILE + ".xml");
            if (f.exists()) {
                f.setReadable(true, false);
                f.setExecutable(false, false);
                File parent = f.getParentFile();
                if (parent != null) {
                    parent.setReadable(true, false);
                    parent.setExecutable(true, false);
                }
            }
        } catch (Throwable t) {
            HLog.e("makeWorldReadable 失败", t);
        }
    }
}
