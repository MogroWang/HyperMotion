package com.mws.hypermotion.ui;

import com.mws.hypermotion.core.LogScan;
import com.mws.hypermotion.rt.BuildInfo;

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
 * 「没有任何进程加载模块」。现在读整个缓冲区（它本身有上限），在内存里再截。
 *
 * <h3>解析在 core</h3>
 * 逐行认什么、怎么认，全在 {@link LogScan}：纯字符串处理，不碰 Android，主机测试能锁住
 * （模拟器装不出日志，这段逻辑只能这样验）。
 */
final class ModuleLog {

    static final String TAG = LogScan.TAG;

    /** 一次读取的结果：解析结果 + 这次读取本身是否成功。 */
    static final class Snapshot {
        boolean ok;
        String error;
        long at;
        LogScan.Scan scan = new LogScan.Scan();

        /** 最后一条输出所在的 pid（0 表示解析不出）。 */
        int pid() {
            return scan.pid;
        }

        /** 那个 pid 的命令行（读不到就是空）。 */
        String pidProcess = "";
        /** 那个 pid 还在不在。 */
        boolean pidAlive;

        int lineCount() {
            return scan.lines.size();
        }

        /** 进程里跑的是不是当前这一版代码。 */
        boolean sameVersion() {
            return scan.version.length() == 0 || scan.version.equals(BuildInfo.VERSION);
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
            if (scan.loaded) {
                b.append("已装入：").append(scan.process.length() > 0
                        ? scan.process : "（未解析出进程名）");
            } else {
                // 有输出但没有装入行：模块确实在进程里跑过，只是那条记录被缓冲刷掉了。
                b.append("模块有输出（").append(scan.lines.size())
                        .append(" 条），但装入记录已被缓冲刷掉");
            }
            if (scan.pid > 0) {
                b.append("\npid ").append(scan.pid);
                if (pidProcess.length() > 0) {
                    b.append("（").append(pidProcess).append("）");
                }
                b.append(pidAlive ? " 仍在运行" : " 已退出");
            }
            if (!sameVersion()) {
                b.append("\n进程里是 v").append(scan.version).append("，当前 v")
                        .append(BuildInfo.VERSION).append(" —— 装的是新版，进程里还是旧代码，"
                        + "重启作用域后才会换");
            } else if (scan.version.length() > 0) {
                b.append("\n模块版本 v").append(scan.version);
            } else if (scan.legacyWrite) {
                // 这一行只有 beta.1 及更早的代码会打：说明进程里是旧版 dex。
                b.append("\n日志里有「存活写不进去」：那是 beta.1 及更早的代码，"
                        + "说明进程里跑的是旧版 —— 重启作用域");
            }
            if (scan.systemServer) {
                b.append("\nsystem_server 也在");
            }
            b.append('\n');
            if (scan.writePoints.length() > 0) {
                b.append("写入点：").append(scan.writePoints).append('\n');
            }
            if (scan.degraded.length() > 0) {
                b.append("已降级：").append(scan.degraded).append('\n');
            }
            b.append("松手 ").append(scan.releases).append(" 次")
                    .append(scan.takeoverSeen ? " · 接管跑过" : " · 还没见到接管");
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
        if (s.scan.pid > 0) {
            probePid(s, s.scan.pid);
        }
        return s;
    }

    /** pid 还活着吗、它是什么进程。读不到就是不知道，不当成「没注入」。 */
    private static void probePid(Snapshot s, int pid) {
        try {
            RootShell.Result r = RootShell.run(
                    "cat /proc/" + pid + "/cmdline 2>/dev/null", RootShell.SU_PATHS, 4L);
            if (!r.ok()) {
                return;
            }
            String cmd = r.output == null ? "" : r.output.replace('\0', ' ').trim();
            if (cmd.length() == 0) {
                s.pidAlive = false;
                return;
            }
            s.pidAlive = true;
            String[] parts = cmd.split("\\s+");
            s.pidProcess = parts.length > 0 ? parts[0] : cmd;
        } catch (Throwable ignored) {
        }
    }

    /** 最后 {@code n} 行。 */
    static String tail(Snapshot s, int n) {
        return s == null ? "" : LogScan.tail(s.scan, n);
    }
}
