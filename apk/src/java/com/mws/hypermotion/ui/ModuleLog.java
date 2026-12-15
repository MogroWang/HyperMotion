package com.mws.hypermotion.ui;

import com.mws.hypermotion.core.LogScan;
import com.mws.hypermotion.rt.BuildInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * 读「模块自己写的日志」——诊断的唯一可靠信源。
 *
 * <h3>为什么不用远程设置</h3>
 * 注入进程里的 {@code getRemotePreferences()} 是<b>只读</b>的（libxposed / LSPosed 的实现一致：
 * {@code edit()} 会抛 {@code UnsupportedOperationException}）。旧版把「装入 / 存活 / 最后一帧」
 * 用 {@code sp.edit().commit()} 写回设置，写了一个从未成功的通道：模块跑得好好的，设置页却永远
 * 显示「未装入」。
 *
 * <h3>为什么不能带 {@code -t N}</h3>
 * {@code -t} 截的是<b>整个缓冲区</b>的最后 N 行，不是「本 tag 的最后 N 行」。设备上没触摸就没有帧，
 * 几小时里别的应用会把缓冲区刷过好几轮，模块装入时那几行早就滚出去了 —— 界面据此断言
 * 「没有任何进程加载模块」。
 *
 * <h3>为什么按 pid 分开</h3>
 * 设备的日志里通常同时有两个进程：桌面（刚装的那一版）与开机时装进去的 system_server
 * （SystemUI 自 1.0.0-beta.8 起不在作用域内）。App 升级不会换掉已经在跑的进程，所以
 * system_server 往往还是旧版 —— 它会一直刷「存活写不进去」。把所有行揉成一句，就会得到
 * 「pid 2606（system_server），模块版本 v1.0.0-beta.3」这种自相矛盾的结论。这里按
 * {@link LogScan.Proc} 分组，各自报告版本与存活。
 *
 * <p>解析在 {@link LogScan}：纯字符串处理、不碰 Android，主机测试能锁住（模拟器装不出真日志）。
 */
final class ModuleLog {

    static final String TAG = LogScan.TAG;

    /** 一个进程的诊断视图：日志里说了什么 + 它此刻还在不在。 */
    static final class View {
        final int pid;
        final String name;
        final String version;
        final boolean legacy;
        final boolean server;
        final boolean alive;
        final String cmdline;

        final String writePoints;

        View(LogScan.Proc p, boolean alive, String cmdline) {
            this.pid = p.pid;
            this.name = p.name.length() > 0 ? p.name : cmdline;
            this.version = p.version;
            this.legacy = p.legacy;
            this.writePoints = p.writePoints;
            // 名字里带 system_server 也算：有的进程没打「system_server 已注入」那一行，
            // 但 /proc/<pid>/cmdline 就是它 —— 不能因为少一行日志就当它是普通进程。
            this.server = p.server || this.name.contains("system_server");
            this.alive = alive;
            this.cmdline = cmdline;
        }

        boolean sameVersion() {
            return version.length() == 0 || version.equals(BuildInfo.VERSION);
        }

        String describe() {
            StringBuilder b = new StringBuilder();
            b.append(name.length() > 0 ? name : "pid " + pid);
            b.append("（pid ").append(pid).append(alive ? "，运行中" : "，已退出");
            if (version.length() > 0) {
                b.append("，v").append(version);
            }
            b.append("）");
            return b.toString();
        }
    }

    /** 一次读取的结果。 */
    static final class Snapshot {
        boolean ok;
        String error;
        long at;
        LogScan.Scan scan = new LogScan.Scan();
        final List<View> procs = new ArrayList<View>();

        int lineCount() {
            return scan.lines.size();
        }

        /** 装了模块、且不是 system_server 的那个进程（桌面）。没有就退到任意一个。 */
        View primary() {
            View fallback = null;
            for (View v : procs) {
                if (v.server) {
                    continue;
                }
                if (v.name.length() > 0) {
                    fallback = v;
                }
            }
            if (fallback != null) {
                return fallback;
            }
            return procs.isEmpty() ? null : procs.get(procs.size() - 1);
        }

        /** 有没有 system_server 的装入记录。 */
        boolean hasServer() {
            for (View v : procs) {
                if (v.server) {
                    return true;
                }
            }
            return false;
        }

        /** 跑着旧代码的进程（多半是没重启过的 system_server）。 */
        View stale() {
            for (View v : procs) {
                if (v.legacy || (v.pid > 0 && !v.sameVersion())) {
                    return v;
                }
            }
            return null;
        }

        String summary() {
            if (!ok) {
                return error == null ? "读不到日志" : error;
            }
            if (!scan.any) {
                return "日志里一条模块输出都没有 —— 模块没有被任何进程加载"
                        + "（也可能是 logcat 缓冲被清过；重启作用域后再读一次）";
            }
            StringBuilder b = new StringBuilder();
            View p = primary();
            if (scan.loaded && p != null) {
                b.append("已装入：").append(p.describe());
            } else if (scan.loaded) {
                b.append("已装入：").append(scan.process);
            } else {
                b.append("模块有输出（").append(scan.lines.size())
                        .append(" 条），但装入记录已被缓冲刷掉");
            }
            // 其它进程单独一行：它们的版本可能和主进程不一样，混在一起就会得出错误结论。
            for (View v : procs) {
                if (p != null && v.pid == p.pid) {
                    continue;
                }
                if (v.pid <= 0) {
                    continue;
                }
                b.append('\n').append(v.describe());
                if (v.legacy) {
                    b.append(" 是旧版代码（重启手机才会换）");
                } else if (!v.sameVersion()) {
                    b.append(" 与当前 v").append(BuildInfo.VERSION).append(" 不一致");
                }
            }
            if (p != null && !p.sameVersion()) {
                b.append("\n主进程里是 v").append(p.version).append("，当前 v")
                        .append(BuildInfo.VERSION)
                        .append(" —— 装的是新版，进程里还是旧代码，重启作用域后才会换");
            }
            if (!hasServer()) {
                // system_server 没进来这件事必须明说：打开应用的窗口过渡在它那边，
                // 只有桌面注入时「点开应用」的动画怎么调都不会变。
                b.append("\nsystem_server 没有装入记录 —— 打开动画在它那边；"
                        + "确认作用域勾了 system，再重启手机");
            }
            if (!hasServer()) {
                // system_server 没进来这件事必须明说：打开应用的窗口过渡在它那边，
                // 只有桌面注入时「点开应用」的动画怎么调都不会变。
                b.append("\nsystem_server 没有装入记录 —— 打开动画在它那边；"
                        + "确认作用域勾了 system，再重启手机");
            }
            b.append('\n');
            String wp = p != null && p.writePoints.length() > 0 ? p.writePoints : scan.writePoints;
            if (wp.length() > 0) {
                b.append("写入点：").append(wp).append('\n');
            }
            if (scan.degraded.length() > 0) {
                b.append("已降级：").append(scan.degraded).append('\n');
            }
            if (scan.liveWrites >= 0) {
                b.append("活动：写入 ").append(scan.liveWrites)
                        .append("（geom ").append(scan.liveGeom)
                        .append(" / crop ").append(scan.liveCrop).append("）")
                        .append("｜松手 ").append(scan.liveReleases)
                        .append("（推断 ").append(scan.liveInferred).append("）")
                        .append("｜接管 ").append(scan.liveTakeovers)
                        .append("｜修正 ").append(scan.liveCorrections)
                        .append("｜变形 ").append(scan.liveShapes);
                if (scan.liveWrites == 0) {
                    b.append("\n还没看到任何图层写入 —— 做一次上滑再看");
                }
            } else {
                b.append("松手 ").append(scan.releases).append(" 次")
                        .append(" · 推断松手 ").append(scan.inferred).append(" 次")
                        .append(scan.takeoverSeen ? " · 接管跑过" : " · 还没见到接管");
                b.append("\n（还没有活动记录：做一次上滑，最多一秒就会有一行）");
            }
            if (scan.lastRelease.length() > 0) {
                b.append('\n').append(scan.lastRelease);
            }
            return b.toString();
        }
    }

    private ModuleLog() {
    }

    /**
     * 读整个缓冲区（阻塞，调用方放在后台线程）。
     *
     * <p>不带 {@code -t}：见类注释。{@code -b main,system,crash} 是因为个别固件把应用日志分流。
     */
    static Snapshot read() {
        Snapshot s = new Snapshot();
        s.at = System.currentTimeMillis();
        RootShell.Result r = RootShell.run(
                "logcat -d -v threadtime -b main,system,crash -s " + TAG + ":V",
                RootShell.SU_PATHS, 10L);
        if (!r.ok()) {
            String why = r.classification();
            s.error = "读日志失败：" + (why.length() > 0 ? why : r.message());
            return s;
        }
        s.ok = true;
        s.scan = LogScan.of(r.output);
        // 最多探四个进程：每次是一条 su，探太多会把这一步拖成好几秒。
        int probed = 0;
        for (LogScan.Proc p : s.scan.procs) {
            if (p.pid <= 0 || probed >= 4) {
                continue;
            }
            probed++;
            String cmd = probePid(p.pid);
            s.procs.add(new View(p, cmd != null, cmd == null ? "" : cmd));
        }
        return s;
    }

    /** 命令行；null 表示这个 pid 已经没了（或读不到）。 */
    private static String probePid(int pid) {
        try {
            RootShell.Result r = RootShell.run(
                    "cat /proc/" + pid + "/cmdline 2>/dev/null", RootShell.SU_PATHS, 4L);
            if (!r.ok()) {
                return null;
            }
            String cmd = r.output == null ? "" : r.output.replace('\0', ' ').trim();
            if (cmd.length() == 0) {
                return null;
            }
            String[] parts = cmd.split("\\s+");
            return parts.length > 0 ? parts[0] : cmd;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 最后 {@code n} 行。 */
    static String tail(Snapshot s, int n) {
        return s == null ? "" : LogScan.tail(s.scan, n);
    }
}
