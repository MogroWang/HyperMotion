package com.mws.hypermotion.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 把 {@code logcat} 的输出解析成「模块在不在这台设备上、在哪个进程里」。
 *
 * <h3>为什么这件事必须在主机上测</h3>
 * 这段逻辑没法在模拟器里验：真正的日志来自注入进程，模拟器上根本没有。而它一旦解析错，
 * 整页诊断会给出反的结论 —— 上一版就因为「找『装入 』（带空格）」与 {@code -t 400} 两处，
 * 在模块明明跑着的时候断言「没有任何进程加载模块」。所以这里只做纯字符串处理，
 * 放进 {@code core/}，由 {@code tools/HostTest} 用真实格式的样例行锁住。
 *
 * <h3>认哪些行</h3>
 * <ul>
 *   <li>{@code 模块已装入进程 com.miui.home · v1.0.0-beta.3（框架 LSPosed …）}（入口）</li>
 *   <li>{@code 装入 com.miui.home · v1.0.0-beta.3（HyperOS …）}（运行时）</li>
 *   <li>{@code 写入点：认出 8 个 …}、{@code 已降级：…}、{@code 松手 layer=…}</li>
 *   <li>{@code 存活写不进去} —— 只有 beta.1 及更早有这行，出现即「进程里是旧代码」</li>
 * </ul>
 *
 * <p>bod 两种行首都要能吃：{@code -v threadtime}（{@code 12-14 22:06:26.851  2606  2606 W
 * HyperMotion: …}）与 {@code -v brief}（{@code W/HyperMotion( 2606): …}）。
 */
public final class LogScan {

    public static final String TAG = "HyperMotion";

    /** 一次扫描的结果。字段都是「最后一次出现」，因为日志是时间序。 */
    public static final class Scan {
        /** 有没有任何一条本 tag 的输出。有，就说明模块进过进程。 */
        public boolean any;
        /** 出现过「装入」。 */
        public boolean loaded;
        /** 最后一条装入记录里的进程名。 */
        public String process = "";
        /** 最后一条装入记录里的模块版本，可能为空（旧版日志没有版本号）。 */
        public String version = "";
        /** 最后一条输出所在的 pid；解析不出就是 0。 */
        public int pid;
        /** 最后一条「写入点：…」。 */
        public String writePoints = "";
        /** 最后一条「活动 写入 …」—— 运行时的实时计数，比装入那一刻的那行有用得多。 */
        public String activity = "";
        /** 从「活动」行解析出来的实时数字；-1 表示还没见过。 */
        public int liveWrites = -1;
        public int liveGeom;
        public int liveCrop;
        public int liveReleases;
        public int liveInferred;
        public int liveTakeovers;
        public int liveCorrections;
        /** 活动行末尾的「变形 N」（补丁在位后运行时写入的形状帧数）；旧日志没有就是 0。 */
        public int liveShapes;
        /** 「推断松手（写入停顿）」日志的行数（没有实时活动行时兜底）。 */
        public int inferred;
        /** 最后一条「松手 …」（不管有没有目标）。 */
        public String lastRelease = "";
        /** 「system_server 已注入」。 */
        public boolean systemServer;
        /** 「已降级：…」。 */
        public String degraded = "";
        /** 「检测到打开过渡」。 */
        public boolean takeoverSeen;
        /** 「存活写不进去」—— 旧版代码的指纹。 */
        public boolean legacyWrite;
        /** 「松手 layer=…」的次数。 */
        public int releases;
        /** 保留下来的原始行（给界面直接显示）。 */
        public final List<String> lines = new ArrayList<String>();
        /** 按 pid 分组的进程。日志里同时有桌面与 system_server 时，这里就有两条。 */
        public final List<Proc> procs = new ArrayList<Proc>();

        /** 最后一条「装入」所在的 pid（比 {@link #pid} 更接近「模块在哪个前台进程里」）。 */
        public int loadedPid;

        public Proc proc(int pid) {
            if (pid <= 0) {
                return null;
            }
            for (Proc p : procs) {
                if (p.pid == pid) {
                    return p;
                }
            }
            Proc p = new Proc();
            p.pid = pid;
            procs.add(p);
            return p;
        }

        /** 跑着旧代码的进程（例如升级后没重启手机的 system_server）。 */
        public boolean hasLegacy() {
            for (Proc p : procs) {
                if (p.legacy) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 一个进程在日志里的样子。
     *
     * <p>为什么必须分开：设备的日志里通常同时有桌面（新装的那一版）和 system_server（开机时
     * 装进去的旧版）。混成一句「pid 2606（system_server），模块版本 v…」会把两个进程的信息拼在
     * 一起 —— 用户看到的就是「明明是 beta.3，却又写着 system_server」。
     */
    public static final class Proc {
        public int pid;
        public String name = "";
        public String version = "";
        public boolean legacy;
        public boolean server;
        public int lines;
        /** 这个进程自己的「写入点：…」。必须分开：system_server 可能还停在「还没认领」，
         *  混成全局最后一条就会把桌面认领成功的 7 个盖掉。 */
        public String writePoints = "";
    }

    private LogScan() {
    }

    public static Scan of(String raw) {
        Scan s = new Scan();
        if (raw == null || raw.length() == 0) {
            return s;
        }
        java.util.HashSet<String> legacySeen = new java.util.HashSet<String>();
        for (String piece : raw.split("\n")) {
            String line = piece.trim();
            if (line.length() == 0) {
                continue;
            }
            String body = bodyOf(line);
            if (body == null || body.length() == 0) {
                continue;
            }
            s.any = true;
            int pid = pidOf(line);
            boolean legacyLine = body.contains("存活写不进去");
            // 旧版每 2 秒刷一条同样的 W 级日志：保留第一条用于说明「进程里是旧版」，
            // 其余丢掉 —— 否则 174 行里绝大多数都是它，把真正有用的几行挤没了。
            if (!legacyLine || legacySeen.add(body)) {
                s.lines.add(line);
            }
            Proc proc = s.proc(pid);
            if (proc != null) {
                proc.lines++;
                if (legacyLine) {
                    proc.legacy = true;
                }
            }
            if (pid > 0) {
                s.pid = pid;
            }
            int at = body.indexOf("装入");
            if (at >= 0) {
                s.loaded = true;
                s.process = processOf(body.substring(at + 2));
                String v = versionOf(body);
                if (v.length() > 0) {
                    s.version = v;
                }
                if (pid > 0) {
                    s.loadedPid = pid;
                }
                if (proc != null) {
                    proc.name = s.process;
                    if (v.length() > 0) {
                        proc.version = v;
                    }
                }
            }
            int wp = body.indexOf("写入点：");
            if (wp >= 0) {
                String wpText = body.substring(wp + 4).trim();
                s.writePoints = wpText;
                if (proc != null) {
                    proc.writePoints = wpText;
                }
            }
            if (body.contains("system_server 已注入")) {
                s.systemServer = true;
                if (proc != null) {
                    proc.server = true;
                    if (proc.name.length() == 0) {
                        proc.name = "system_server";
                    }
                }
            }
            int dg = body.indexOf("已降级");
            if (dg >= 0) {
                s.degraded = body.substring(dg).trim();
            }
            if (body.contains("检测到打开过渡")) {
                s.takeoverSeen = true;
            }
            if (body.contains("松手 layer=")) {
                s.releases++;
            }
            if (legacyLine) {
                s.legacyWrite = true;
            }
            if (body.startsWith("活动 写入 ")) {
                s.activity = body;
                int[] n = numbersOf(body);
                if (n.length >= 7) {
                    // 活动 写入 N（geom G / crop C）｜松手 R（无目标 S / 推断 I）｜接管 K｜修正 X｜…
                    s.liveWrites = n[0];
                    s.liveGeom = n[1];
                    s.liveCrop = n[2];
                    s.liveReleases = n[3];
                    if (body.contains("推断")) {
                        // beta.8 起的新格式：松手括号里第三个数是写入侧推断的次数。
                        s.liveInferred = n[5];
                        s.liveTakeovers = n[6];
                        s.liveCorrections = n.length > 7 ? n[7] : 0;
                    } else {
                        // 兼容旧格式日志：括号里只有无目标数，接管/修正在后两位。
                        s.liveInferred = 0;
                        s.liveTakeovers = n[5];
                        s.liveCorrections = n[6];
                    }
                    s.liveShapes = numberAfter(body, "变形 ");
                }
            }
            if (body.startsWith("推断松手")) {
                s.inferred++;
                s.lastRelease = body;
            }
            if (body.startsWith("松手")) {
                s.lastRelease = body;
            }
        }
        return s;
    }

    /** 取 tag 之后、冒号之后的正文；不是本 tag 的行返回 null。 */
    private static String bodyOf(String line) {
        int tag = line.indexOf(TAG);
        if (tag < 0) {
            return null;
        }
        int colon = line.indexOf(':', tag + TAG.length());
        if (colon < 0) {
            return null;
        }
        String body = line.substring(colon + 1).trim();
        // HLog 在正文最前面加了自己的 "HH:mm:ss.SSS "。剥掉它：页面按正文开头判断类型
        // （活动 / 松手 / 装入），带着时间戳就一条都对不上。
        if (body.length() > 12 && body.charAt(2) == ':' && body.charAt(5) == ':'
                && body.charAt(8) == '.') {
            int sp = body.indexOf(' ', 12);
            if (sp > 0) {
                body = body.substring(sp + 1).trim();
            }
        }
        return body;
    }

    /**
     * 行首的 pid。
     *
     * <p>threadtime 用「第 3 个字段是数字、第 5 个字段是级别字母」确认；brief 从括号里取。
     * 两条路都不行就返回 0（不知道 pid 不影响别的结论）。
     */
    private static int pidOf(String line) {
        String[] t = line.split("\\s+");
        if (t.length >= 5 && t[4].length() == 1 && "VDIWEFA".indexOf(t[4].charAt(0)) >= 0) {
            try {
                return Integer.parseInt(t[2]);
            } catch (NumberFormatException ignored) {
                // 落到 brief 的括号形式。
            }
        }
        int open = line.indexOf('(');
        int close = line.indexOf(')', open + 1);
        if (open > 0 && close > open) {
            String inner = line.substring(open + 1, close).trim();
            try {
                return Integer.parseInt(inner);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 「装入」之后的进程名。
     *
     * <p>两种写法：「模块已装入进程 com.miui.home · v…」与「装入 com.miui.home（HyperOS …）」。
     * 进程名到第一个「（ / · / ： / 空格 / ，」为止。
     */
    private static String processOf(String rest) {
        String s = rest.trim();
        if (s.startsWith("进程")) {
            s = s.substring(2).trim();
        }
        int end = s.length();
        String[] stops = {"（", "·", "：", " ", "，", "(", "|", ")"};
        for (String st : stops) {
            int i = s.indexOf(st);
            if (i > 0 && i < end) {
                end = i;
            }
        }
        return s.substring(0, end).trim();
    }

    /** 行内的 {@code · v1.0.0-beta.3}；没有就是空串（旧版日志不打版本）。 */
    private static String versionOf(String body) {
        int i = body.indexOf("· v");
        if (i < 0) {
            return "";
        }
        StringBuilder b = new StringBuilder();
        for (int k = i + 3; k < body.length(); k++) {
            char c = body.charAt(k);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-'
                    || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                b.append(c);
            } else {
                break;
            }
        }
        return b.toString();
    }

    /** {@code key} 后第一个整数（用于「变形 N」这类尾部计数）；没有返回 0。 */
    private static int numberAfter(String body, String key) {
        int i = body.indexOf(key);
        if (i < 0) {
            return 0;
        }
        i += key.length();
        while (i < body.length() && body.charAt(i) == ' ') {
            i++;
        }
        int v = 0;
        boolean any = false;
        while (i < body.length()) {
            char ch = body.charAt(i);
            if (ch < '0' || ch > '9') {
                break;
            }
            v = v * 10 + (ch - '0');
            any = true;
            i++;
        }
        return any ? v : 0;
    }

    /** 行内的所有整数，按出现顺序。用于解析「活动 写入 12（geom 0 / crop 0）…」。 */
    private static int[] numbersOf(String body) {
        int count = 0;
        int[] buf = new int[16];
        int i = 0;
        while (i < body.length() && count < buf.length) {
            if (body.charAt(i) >= '0' && body.charAt(i) <= '9') {
                int v = 0;
                while (i < body.length() && body.charAt(i) >= '0' && body.charAt(i) <= '9') {
                    v = v * 10 + (body.charAt(i) - '0');
                    i++;
                }
                buf[count++] = v;
            } else {
                i++;
            }
        }
        int[] out = new int[count];
        System.arraycopy(buf, 0, out, 0, count);
        return out;
    }

    /** 最后 {@code n} 行，换行连接。 */
    public static String tail(Scan s, int n) {
        if (s == null || s.lines.isEmpty()) {
            return "";
        }
        int from = Math.max(0, s.lines.size() - n);
        StringBuilder b = new StringBuilder();
        for (int i = from; i < s.lines.size(); i++) {
            if (b.length() > 0) {
                b.append('\n');
            }
            b.append(s.lines.get(i));
        }
        return b.toString();
    }
}
