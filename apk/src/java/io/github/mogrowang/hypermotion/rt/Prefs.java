package io.github.mogrowang.hypermotion.rt;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 设置。
 *
 * <p>注入进程里读的是框架托管的远程设置（API 102 的 {@code getRemotePreferences(group)}），
 * 设置界面写的是自己进程里的同名 group —— 框架保证两边是同一份。不再需要把 prefs 文件改成
 * 世界可读那种老办法。
 */
public final class Prefs {

    public static final String PKG = "io.github.mogrowang.hypermotion";
    /** 远程设置的 group 名，读写两边必须一致。 */
    public static final String GROUP = "hypermotion";

    // ---- 键名：一旦发布就不要改名（旧版本用户的设置会丢）。
    public static final String K_ENABLED = "enabled";
    public static final String K_ADDITIVE = "additive";
    public static final String K_TAKEOVER = "takeover";
    public static final String K_GENIE = "genie";
    public static final String K_HYSTERESIS = "hysteresis";
    public static final String K_POS_RESPONSE = "pos_response";
    public static final String K_SCALE_RESPONSE = "scale_response";
    public static final String K_LAYOUT_RESPONSE = "layout_response";
    public static final String K_EXTRA_RESPONSE = "extra_response";
    public static final String K_PAUSE_THETA = "pause_theta";
    public static final String K_PAUSE_DELTA = "pause_delta";
    public static final String K_VERBOSE = "verbose";

    private final SharedPreferences sp;

    private Prefs(SharedPreferences sp) {
        this.sp = sp;
    }

    /** 设置界面进程。 */
    public static Prefs local(Context context) {
        return new Prefs(context.getSharedPreferences(GROUP, Context.MODE_PRIVATE));
    }

    /** 注入进程：框架给的远程设置。可能为 null（框架没提供时），那就全用默认值。 */
    public static Prefs remote(SharedPreferences remote) {
        return new Prefs(remote);
    }

    public SharedPreferences raw() {
        return sp;
    }

    private boolean bool(String key, boolean def) {
        return sp == null ? def : sp.getBoolean(key, def);
    }

    private float flt(String key, float def) {
        return sp == null ? def : sp.getFloat(key, def);
    }

    /** 总开关。默认开：装上去就有效果是「可用」的前提；不满意的人可以一键关掉。 */
    public boolean enabled() {
        return bool(K_ENABLED, true);
    }

    public boolean additive() {
        return bool(K_ADDITIVE, true);
    }

    /**
     * 接管打开动画（矩阵级，目标 = 全屏）：默认开 —— 加法偏移在很多 ROM 上 Δv ≈ 0，
     * 看不出任何变化，而打开应用是唯一终点已知的情形，接管才能真的替换掉系统曲线。
     *
     * <p>它是真正「替换」动画的那条路，也最容易误伤 —— 认错图层窗口就会飞错地方。
     * 所以放在开关后面，由使用者自己承担。
     */
    public boolean takeover() {
        return bool(K_TAKEOVER, true);
    }

    public boolean genie() {
        return bool(K_GENIE, true);
    }

    public boolean hysteresis() {
        return bool(K_HYSTERESIS, true);
    }

    public boolean verbose() {
        return bool(K_VERBOSE, false);
    }

    public float posResponse() {
        return flt(K_POS_RESPONSE, 0.35f);
    }

    public float scaleResponse() {
        return flt(K_SCALE_RESPONSE, 0.35f);
    }

    public float layoutResponse() {
        return flt(K_LAYOUT_RESPONSE, 0.42f);
    }

    /** 修正项（误差）的 response：比主飞行短，它不该和系统曲线抢主导。 */
    public float extraResponse() {
        return flt(K_EXTRA_RESPONSE, 0.28f);
    }

    public float pauseTheta() {
        return flt(K_PAUSE_THETA, 240f);
    }

    public float pauseDelta() {
        return flt(K_PAUSE_DELTA, 60f);
    }

    public static void putBool(SharedPreferences sp, String key, boolean v) {
        sp.edit().putBoolean(key, v).apply();
    }

    public static void putFloat(SharedPreferences sp, String key, float v) {
        sp.edit().putFloat(key, v).apply();
    }
}
