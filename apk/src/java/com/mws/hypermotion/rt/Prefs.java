package com.mws.hypermotion.rt;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 设置。
 *
 * <p>注入进程里读的是框架托管的远程设置（API 102 的 {@code getRemotePreferences(group)}），
 * 设置界面写的是自己进程里的同名 group —— 框架保证两边是同一份。不再需要把 prefs 文件改成
 * 世界可读那种老办法。
 *
 * <p>分两层：<b>基础</b>（风格预设、整体速度、跟手强度、变形开关）给不想理解弹簧参数的人；
 * <b>高级</b>（四根 response、停顿阈值、接管与偏移的开关）给要对着文章调的人。预设写的就是那四根
 * response，所以两层不会各说各话 —— 动过高级滑块，预设自动变成「自定义」。
 */
public final class Prefs {

    public static final String PKG = "com.mws.hypermotion";
    /** 远程设置的 group 名，读写两边必须一致。 */
    public static final String GROUP = "hypermotion";

    // ---- 键名：一旦发布就不要改名（旧版本用户的设置会丢）。
    public static final String K_ENABLED = "enabled";
    public static final String K_ADDITIVE = "additive";
    public static final String K_TAKEOVER = "takeover";
    public static final String K_GENIE = "genie";
    public static final String K_HYSTERESIS = "hysteresis";
    public static final String K_SYSTEM_SERVER = "system_server";
    public static final String K_POS_RESPONSE = "pos_response";
    public static final String K_SCALE_RESPONSE = "scale_response";
    public static final String K_LAYOUT_RESPONSE = "layout_response";
    public static final String K_EXTRA_RESPONSE = "extra_response";
    public static final String K_PAUSE_THETA = "pause_theta";
    public static final String K_PAUSE_DELTA = "pause_delta";
    public static final String K_VERBOSE = "verbose";
    /**
     * 跟随壁纸取色（Monet / M3E 动态色）。关掉就用固定的紫调 ——
     * 有些机型把系统取色关掉了，那时候「跟随壁纸」其实是一个很灰的中性色。
     */
    public static final String K_DYNAMIC_COLOR = "dynamic_color";
    // ---- 1.3.0 新增：基础设置
    public static final String K_PRESET = "preset";
    public static final String K_SPEED = "speed";
    public static final String K_VELOCITY_GAIN = "velocity_gain";

    // ---- 让注入进程自己重启的请求（不需要 root）
    /**
     * 重启请求的时间戳（毫秒，wall clock）。注入进程的存活线程每 2 s 读一次，比自己的装入时刻
     * 新、且包名对得上，就 {@code Process.killProcess(myPid())} —— 它是被系统拉起来的，会自己回来。
     *
     * <p>为什么需要这条路：改完作用域之后必须让目标进程重新加载模块，而「重启进程」在
     * 没有 root 的设备上原本无解（应用的域不能给系统进程发信号，{@code am force-stop} 又会把
     * 桌面留在停止状态）。模块自己就跑在那个进程里，让它自己退出是最短的那条路。
     */
    public static final String K_RESTART = "restart_request";
    /** 请求针对哪个包（{@code com.miui.home} / {@code com.android.systemui}）。 */
    public static final String K_RESTART_PKG = "restart_pkg";

    // ---- 1.0.0：检查更新
    /** 下载走 gh-proxy（国内直连 github releases 常常超时）。 */
    public static final String K_GH_PROXY = "gh_proxy";
    /** 代理前缀，默认 https://gh-proxy.com/ 。 */
    public static final String K_GH_PROXY_URL = "gh_proxy_url";
    /** 是否接受预发布版本（beta）。 */
    public static final String K_ALLOW_BETA = "allow_beta";

    // ---- 风格预设。数值是四根 response（秒）：位置、尺寸、布局、修正。
    //      response 越小越快；标准档就是文章与逐帧测量给出的默认值。
    public static final int PRESET_STANDARD = 0;
    public static final int PRESET_SNAPPY = 1;
    public static final int PRESET_SOFT = 2;
    public static final int PRESET_QUICK = 3;
    public static final int PRESET_CUSTOM = 4;

    public static final String[] PRESET_NAMES = {"标准", "跟手", "柔和", "轻快", "自定义"};

    public static final float[][] PRESET_RESPONSES = {
            {0.35f, 0.35f, 0.42f, 0.28f},
            {0.28f, 0.28f, 0.34f, 0.22f},
            {0.48f, 0.48f, 0.56f, 0.36f},
            {0.22f, 0.22f, 0.28f, 0.18f},
    };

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

    private int integer(String key, int def) {
        return sp == null ? def : sp.getInt(key, def);
    }

    /**
     * 总开关。默认开：装上去就有效果是「可用」的前提；不满意的人可以一键关掉。
     *
     * <p>1.3.0 之前这个键被写进设置却<b>没有任何一处读它</b> —— 关掉总开关，注入进程照旧改写。
     * 现在 {@link MotionRuntime} 起来时先看它。
     */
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

    /** 默认跟随壁纸。 */
    public boolean dynamicColor() {
        return bool(K_DYNAMIC_COLOR, true);
    }


    /** 更新下载是否走 gh-proxy。 */
    public boolean ghProxy() {
        return bool(K_GH_PROXY, true);
    }

    /** 是否把预发布（beta）也当成可更新的版本。默认开：这个仓库目前只有 beta。 */
    public boolean allowBeta() {
        return bool(K_ALLOW_BETA, true);
    }

    /**
     * 是否注入 system_server。
     *
     * <p>窗口过渡的矩阵是窗口管理器在 system_server 里写的 —— 作用域里没有 {@code system}，
     * 模块就永远看不到那段写入，这正是「开了没效果」最常见的原因。默认开；万一某个固件上
     * 它出问题，关掉这一项即可退回只在桌面与 SystemUI 里观察。
     */
    public boolean systemServer() {
        return bool(K_SYSTEM_SERVER, true);
    }

    public int preset() {
        int p = integer(K_PRESET, PRESET_STANDARD);
        return p < 0 || p > PRESET_CUSTOM ? PRESET_STANDARD : p;
    }

    /** 整体速度倍率：> 1 更快。作用在所有 response 上。 */
    public float speed() {
        return clamp(flt(K_SPEED, 1f), 0.5f, 2f);
    }

    /** 跟手强度：交给弹簧的初速度占「窗口在屏幕上的速度」的比例。 */
    public float velocityGain() {
        return clamp(flt(K_VELOCITY_GAIN, 1f), 0f, 1.5f);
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

    /** 已经除过速度倍率的 response —— 注入路径只用这一组。 */
    public float effectivePosResponse() {
        return clamp(posResponse() / speed(), 0.08f, 1.2f);
    }

    public float effectiveScaleResponse() {
        return clamp(scaleResponse() / speed(), 0.08f, 1.2f);
    }

    public float effectiveLayoutResponse() {
        return clamp(layoutResponse() / speed(), 0.08f, 1.4f);
    }

    public float effectiveExtraResponse() {
        return clamp(extraResponse() / speed(), 0.06f, 1.0f);
    }

    public float pauseTheta() {
        return flt(K_PAUSE_THETA, 240f);
    }

    public float pauseDelta() {
        return flt(K_PAUSE_DELTA, 60f);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public static void putBool(SharedPreferences sp, String key, boolean v) {
        sp.edit().putBoolean(key, v).apply();
    }

    public static void putFloat(SharedPreferences sp, String key, float v) {
        sp.edit().putFloat(key, v).apply();
    }

    public static void putInt(SharedPreferences sp, String key, int v) {
        sp.edit().putInt(key, v).apply();
    }

    /** 选一个预设：把四根 response 写成该预设的值。 */
    public static void applyPreset(SharedPreferences sp, int preset) {
        if (preset < 0 || preset >= PRESET_RESPONSES.length) {
            putInt(sp, K_PRESET, PRESET_CUSTOM);
            return;
        }
        float[] r = PRESET_RESPONSES[preset];
        sp.edit()
                .putInt(K_PRESET, preset)
                .putFloat(K_POS_RESPONSE, r[0])
                .putFloat(K_SCALE_RESPONSE, r[1])
                .putFloat(K_LAYOUT_RESPONSE, r[2])
                .putFloat(K_EXTRA_RESPONSE, r[3])
                .apply();
    }
}
