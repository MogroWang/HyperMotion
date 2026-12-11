package io.github.mogrowang.hypermotion.core;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 按优先级仲裁目标：{@code x* = g_(i*)，i* = min{i : P_i(系统状态, 手势, 飞行记录)}}。
 *
 * <p>规则的次序决定了并发情形下的行为。例如「存在正在打开的窗口」排在「正在回到桌面」之前，
 * 因此在一个应用关闭的过程中点开另一个应用时，桌面保持在后退的状态，不会先放大再缩小。
 *
 * <p>通道只负责按弹簧求值，并作为唯一的写入者输出到屏幕；它不关心谁提出的目标。
 */
public final class Arbiter {

    /** 一条规则：在某组事实成立时，给某个通道一个目标。 */
    public static final class Rule {
        public final ChannelId channel;
        /** 越小越优先。 */
        public final int priority;
        public final String note;
        private final Condition condition;
        private final Target target;

        public Rule(ChannelId channel, int priority, String note, Condition condition, Target target) {
            this.channel = channel;
            this.priority = priority;
            this.note = note;
            this.condition = condition;
            this.target = target;
        }

        public boolean matches(Facts f) {
            return condition.test(f);
        }

        public double target(Facts f) {
            return target.value(f);
        }
    }

    public interface Condition {
        boolean test(Facts facts);
    }

    public interface Target {
        double value(Facts facts);
    }

    /** 各通道的编号。新增通道时在这里加一项，规则表与推送端都会跟着检查到。 */
    public enum ChannelId {
        /** 桌面的缩放（1 = 原尺寸）。 */
        LAUNCHER_SCALE("launcher.scale"),
        /** 壁纸/桌面内容的模糊半径（px，0 = 清晰）。 */
        WALLPAPER_BLUR("launcher.blur"),
        /** 应用窗口的不透明度（1 = 不透明）。 */
        WINDOW_ALPHA("window.alpha"),
        /** 桌面上该应用图标的不透明度。 */
        ICON_ALPHA("icon.alpha"),
        /** 窗口后的压暗层。 */
        SCRIM("launcher.scrim"),
        /** 手势条的纵向位移（dp）。 */
        HANDLE_Y("sysui.handleY"),
        /** 导航条窗口的纵向偏移（px）。 */
        NAV_BAR_Y("sysui.navBarY");

        public final String key;

        ChannelId(String key) {
            this.key = key;
        }
    }

    private final Map<ChannelId, List<Rule>> rules = new EnumMap<ChannelId, List<Rule>>(ChannelId.class);
    private final Map<ChannelId, double[]> fallback = new EnumMap<ChannelId, double[]>(ChannelId.class);
    private final Map<String, Double> lastTarget = new HashMap<String, Double>();

    /** 加一条规则。同一通道内按 priority 升序排列，取第一条成立的。 */
    public Arbiter add(Rule rule) {
        List<Rule> list = rules.get(rule.channel);
        if (list == null) {
            list = new ArrayList<Rule>();
            rules.put(rule.channel, list);
        }
        list.add(rule);
        // 插入排序：规则表很小，而且要保持稳定（同优先级按加入顺序）。
        for (int i = list.size() - 1; i > 0; i--) {
            if (list.get(i - 1).priority > list.get(i).priority) {
                Rule tmp = list.get(i - 1);
                list.set(i - 1, list.get(i));
                list.set(i, tmp);
            } else {
                break;
            }
        }
        return this;
    }

    /** 一条规则都不成立时用这个值（通常是「没有过渡」）。 */
    public Arbiter fallback(ChannelId channel, double value) {
        fallback.put(channel, new double[]{value});
        return this;
    }

    /** 某个通道在当前事实下的目标。 */
    public double target(ChannelId channel, Facts facts) {
        List<Rule> list = rules.get(channel);
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                Rule r = list.get(i);
                if (r.matches(facts)) {
                    return r.target(facts);
                }
            }
        }
        double[] f = fallback.get(channel);
        return f != null ? f[0] : 0.0;
    }

    /** 哪条规则赢了（诊断用）。返回规则说明或「fallback」。 */
    public String winner(ChannelId channel, Facts facts) {
        List<Rule> list = rules.get(channel);
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                Rule r = list.get(i);
                if (r.matches(facts)) {
                    return r.note;
                }
            }
        }
        return "fallback";
    }

    /** 目标变了才重定目标，避免每帧对同一目标做无用的重解。 */
    public Double changedTarget(ChannelId channel, Facts facts) {
        double t = target(channel, facts);
        Double last = lastTarget.get(channel.key);
        if (last != null && Math.abs(last - t) < 1e-6) {
            return null;
        }
        lastTarget.put(channel.key, t);
        return t;
    }

    public void forgetTargets() {
        lastTarget.clear();
    }

    /** 通道编号 → 显示用的名字。 */
    public static String label(ChannelId id) {
        switch (id) {
            case LAUNCHER_SCALE:
                return "桌面缩放";
            case WALLPAPER_BLUR:
                return "背景模糊";
            case WINDOW_ALPHA:
                return "窗口不透明度";
            case ICON_ALPHA:
                return "图标不透明度";
            case SCRIM:
                return "压暗层";
            case HANDLE_Y:
                return "手势条位移";
            case NAV_BAR_Y:
                return "导航条偏移";
            default:
                return id.key;
        }
    }
}
