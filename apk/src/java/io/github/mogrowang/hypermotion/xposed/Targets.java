package io.github.mogrowang.hypermotion.xposed;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.mogrowang.hypermotion.rt.HLog;

/**
 * 目标解析：模块要挂的类不在 AOSP 里，在小米混淆过的 MiuiHome.apk 里。
 *
 * <p>做法是把候选写成表 —— 每项带「实证等级」：
 *
 * <ul>
 *   <li>{@link Level#VERIFIED}：有第三方逆向证据（HyperOS 3 OS3.0.307.0，Android 16）或
 *       AOSP 公共面，可以直接依赖。
 *   <li>{@link Level#CANDIDATE}：来自 MIUI / HyperOS 的历史谱系，可能在新版本里改名。
 *   <li>{@link Level#PROBE}：只用来证明「这台机器上能不能解析到」，不参与功能。
 * </ul>
 *
 * <p>解析结果会写进诊断报告。这也是适配新固件的入口：跑一次诊断，看到哪个候选命中、哪个落空，
 * 就知道要补什么。模块不会因为解析失败而报错 —— 失败只是意味着退回 ROM 无关的加法偏移。
 */
public final class Targets {

    public enum Level {
        VERIFIED,
        CANDIDATE,
        PROBE
    }

    /** 一个候选类。 */
    public static final class Spec {
        public final String purpose;
        public final String[] classes;
        public final Level level;
        public final String note;

        public Spec(String purpose, Level level, String note, String... classes) {
            this.purpose = purpose;
            this.level = level;
            this.note = note;
            this.classes = classes;
        }
    }

    /** 解析结果。 */
    public static final class Hit {
        public final Spec spec;
        public final String className;
        public final Class<?> clazz;
        public final int methodCount;
        public final int fieldCount;

        Hit(Spec spec, String className, Class<?> clazz) {
            this.spec = spec;
            this.className = className;
            this.clazz = clazz;
            this.methodCount = clazz.getDeclaredMethods().length;
            this.fieldCount = clazz.getDeclaredFields().length;
        }
    }

    /**
     * 候选表。改这里就是在适配一个新固件 —— 不必动别处的代码。
     *
     * <p>小米的过渡实现历来不叫同一个名字，所以这里给的是<b>谱系</b>而不是一个名字。
     */
    public static final Spec[] SPECS = {
            // ---- 实证：HyperOS 3 手势区在桌面进程里的那个贴边窗口
            new Spec("手势区（边缘返回）", Level.VERIFIED,
                    "HyperOS 3 把边缘返回放在桌面的 GestureStubView，不是 SystemUI",
                    "com.miui.home.recents.GestureStubView"),
            new Spec("手势区初始化", Level.VERIFIED,
                    "BaseRecentsImpl#initGestureStub() 创建左右各一个",
                    "com.miui.home.recents.BaseRecentsImpl"),

            // ---- 候选：MIUI / HyperOS 历代桌面与最近任务的过渡实现
            new Spec("桌面主 Activity", Level.CANDIDATE,
                    "历代都在，但内部结构变化很大",
                    "com.miui.home.launcher.Launcher"),
            new Spec("最近任务", Level.CANDIDATE,
                    "最近任务的活动，过渡的宿主",
                    "com.miui.home.recents.RecentsActivity",
                    "com.miui.home.recents.BaseRecentsActivity"),
            new Spec("窗口过渡动画", Level.CANDIDATE,
                    "应用打开/关闭时驱动窗口的那个类；名字在 MIUI 各代都变过",
                    "com.miui.home.launcher.anim.LaunchAnimator",
                    "com.miui.home.recents.anim.RecentsAnimHelper",
                    "com.miui.home.launcher.anim.AppLaunchAnimator"),
            new Spec("动画工具", Level.CANDIDATE,
                    "插值/时长常量常在这里",
                    "com.miui.home.common.utils.AnimUtils",
                    "com.miui.home.launcher.Utilities"),

            // ---- 探针：只证明「能解析到」，不参与功能
            new Spec("SystemUI 小窗避让", Level.PROBE,
                    "HyperOS 3 的小窗避让算法，用来确认 SystemUI 侧也注入了",
                    "com.android.wm.shell.multitasking.miuifreeform.MiuiFreeformModeAvoidAlgorithm"),
    };

    private final Map<String, Hit> hits = new LinkedHashMap<String, Hit>();
    private final List<String> misses = new ArrayList<String>();

    /** 在目标进程的 classloader 里解析一遍。 */
    public void resolve(ClassLoader loader) {
        hits.clear();
        misses.clear();
        for (Spec spec : SPECS) {
            boolean found = false;
            for (String name : spec.classes) {
                try {
                    Class<?> c = Class.forName(name, false, loader);
                    hits.put(spec.purpose, new Hit(spec, name, c));
                    HLog.i("解析到「" + spec.purpose + "」→ " + name
                            + "（" + spec.level + "，" + c.getDeclaredMethods().length + " 方法）");
                    found = true;
                    break;
                } catch (Throwable ignored) {
                    // 试下一个候选
                }
            }
            if (!found) {
                misses.add(spec.purpose + "（" + spec.level + "）");
                HLog.v("未解析到「" + spec.purpose + "」：" + join(spec.classes));
            }
        }
    }

    public Hit get(String purpose) {
        return hits.get(purpose);
    }

    public Map<String, Hit> hits() {
        return hits;
    }

    public List<String> misses() {
        return misses;
    }

    /** 是否拿到了「足够驱动结构化接管」的那几项。 */
    public boolean canDriveWindow() {
        return get("窗口过渡动画") != null;
    }

    public Class<?> clazz(String purpose) {
        Hit h = hits.get(purpose);
        return h == null ? null : h.clazz;
    }

    /** 找方法：名字精确、参数个数匹配即可（参数类型未知时用它兜底）。 */
    public static Method method(Class<?> c, String name, int paramCount) {
        if (c == null) {
            return null;
        }
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) {
                return m;
            }
        }
        return null;
    }

    /** 找任意一个名字命中、参数个数命中的方法（混淆后名字还在的情形）。 */
    public static Method byParamShape(Class<?> c, int paramCount, Class<?>... firstParams) {
        if (c == null) {
            return null;
        }
        for (Method m : c.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length != paramCount) {
                continue;
            }
            if (firstParams.length > 0 && p[0] != firstParams[0]) {
                continue;
            }
            return m;
        }
        return null;
    }

    /** 诊断报告里的一段。 */
    public String report() {
        StringBuilder b = new StringBuilder();
        b.append("解析到 ").append(hits.size()).append(" / ").append(SPECS.length).append(" 组：\n");
        for (Hit h : hits.values()) {
            b.append("  [").append(h.spec.level).append("] ").append(h.spec.purpose)
                    .append(" → ").append(h.className).append('\n');
        }
        if (!misses.isEmpty()) {
            b.append("未解析到：\n");
            for (String m : misses) {
                b.append("  ").append(m).append('\n');
            }
            b.append("  （未解析不影响功能：模块会退回 ROM 无关的加法偏移）\n");
        }
        return b.toString();
    }

    private static String join(String[] a) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            if (i > 0) {
                b.append(", ");
            }
            b.append(a[i]);
        }
        return b.toString();
    }
}
