package com.mws.hypermotion.ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 读「模块自己写的日志」——诊断的唯一可靠信源。
 *
 * <h3>为什么不用远程设置</h3>
 * 注入进程里的 {@code getRemotePreferences()} 是<b>只读</b>的（libxposed / LSPosed 的实现一致：
 * {@code edit()} 会抛 {@code UnsupportedOperationException}）。旧版把「装入 / 存活 / 最后一帧」
 * 用 {@code sp.edit().commit()} 写回设置，写了一个从未成功的通道：模块跑得好好的，设置页却永远
 * 显示「未装入」。写入方向只能用日志。
 *
 * <p>读日志要 root，而这个模块本来就要 root。一次 `logcat -d` 立即返回，不必常驻。
 */
final class ModuleLog {

    static final String TAG = "HyperMotion";

    /** 一次读取的结果。 */
    static final class Snapshot {
        boolean ok;
        String error;
        String[] lines = new String[0];
        long at;

        /** 日志里出现过「装入 …」。 */
        boolean loaded;
        /** 最后一条装入记录的进程名。 */
        String process = "";
        /** 最后一条「写入点：…」。 */
        String writePoints = "";
        /** 「system_server 已注入」。 */
        boolean systemServer;
        /** 「已降级：…」。 */
        String degraded = "";
        /** 出现过的「检测到打开过渡」（说明接管真的跑过）。 */
        boolean takeoverSeen;
        /** 「松手 layer=…」的次数。 */
        int releases;

        String summary() {
            if (!ok) {
                return error == null ? "读不到日志" : error;
            }
            if (!loaded) {
                return "日志里没有装入记录 —— 模块没有被任何进程加载";
            }
            StringBuilder b = new StringBuilder();
            b.append("已装入：").append(process);
            if (systemServer) {
                b.append(" · system_server 也在");
            }
            b.append('\n');
            if (writePoints.length() > 0) {
                b.append("写入点：").append(writePoints).append('\n');
            }
            if (degraded.length() > 0) {
                b.append("已降级：").append(degraded).append('\n');
            }
            b.append("松手 ").append(releases).append(" 次")
                    .append(takeoverSeen ? " · 接管跑过" : " · 还没见到接管");
            return b.toString();
        }
    }

    private ModuleLog() {
    }

    /** 读最近 400 行（阻塞，调用方放在后台线程）。 */
    static Snapshot read() {
        Snapshot s = new Snapshot();
        s.at = System.currentTimeMillis();
        RootShell.Result r = RootShell.run(
                "logcat -d -v brief -s " + TAG + ":V -t 400", RootShell.SU_PATHS, 8L);
        if (!r.ok()) {
            String why = r.classification();
            s.error = "读日志失败：" + (why.length() > 0 ? why : r.message());
            return s;
        }
        s.ok = true;
        String out = r.output;
        if (out == null) {
            out = "";
        }
        String[] lines = out.split("\n");
        List<String> kept = new ArrayList<String>();
        int releases = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.length() == 0) {
                continue;
            }
            kept.add(t);
            int at = t.indexOf("装入 ");
            if (at >= 0) {
                s.loaded = true;
                String rest = t.substring(at + 3).trim();
                int cut = rest.indexOf('（');
                s.process = cut > 0 ? rest.substring(0, cut).trim() : firstToken(rest);
            }
            int wp = t.indexOf("写入点：");
            if (wp >= 0) {
                s.writePoints = t.substring(wp + 4).trim();
            }
            if (t.contains("system_server 已注入")) {
                s.systemServer = true;
            }
            int dg = t.indexOf("已降级");
            if (dg >= 0) {
                s.degraded = t.substring(dg).trim();
            }
            if (t.contains("检测到打开过渡")) {
                s.takeoverSeen = true;
            }
            if (t.contains("松手 layer=")) {
                releases++;
            }
        }
        s.releases = releases;
        s.lines = kept.toArray(new String[0]);
        return s;
    }

    /** 最后 {@code n} 行。 */
    static String tail(Snapshot s, int n) {
        if (s == null || s.lines == null || s.lines.length == 0) {
            return "";
        }
        int from = Math.max(0, s.lines.length - n);
        StringBuilder b = new StringBuilder();
        for (int i = from; i < s.lines.length; i++) {
            if (b.length() > 0) {
                b.append('\n');
            }
            b.append(s.lines[i]);
        }
        return b.toString();
    }

    private static String firstToken(String s) {
        int sp = s.indexOf(' ');
        return sp < 0 ? s : s.substring(0, sp);
    }
}
