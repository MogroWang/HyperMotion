package io.github.mogrowang.hypermotion.ui;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * 拿 root 跑一条命令，以及「把某个进程重启掉」。
 *
 * <p>1.3.0 之前设置页只做一件事：{@code Runtime.exec(new String[]{"su", "-c", cmd})}，
 * 失败原因被吞掉，只留下一句「su 不可用」。1.3.0 补了「路径 × 写法」的探测，但仍然有两个
 * 真问题，1.4.0 修掉：
 *
 * <ul>
 *   <li><b>超时是假的。</b>旧实现先把输出读完再 {@code waitFor(timeout)}，而读输出会一直阻塞到
 *       子进程关管道 —— root 管理器弹「允许」而用户没点时，线程就永远卡在读上，那个 10 秒超时
 *       一辈子不会触发。表现就是：点了按钮，界面毫无反应。现在输出在单独的线程里读，
 *       {@code waitFor} 的超时是真的。</li>
 *   <li><b>命令本身在很多机器上就是失败的。</b>旧命令是
 *       {@code killall com.android.systemui || pkill -f com.android.systemui}：
 *       toybox 的 {@code killall} 按进程名（comm）匹配，而 comm 被截到 15 个字符，
 *       {@code com.android.systemui} 有 20 个 —— 必然「找不到进程」；
 *       {@code pkill -f com.miui.home} 又会匹配到<b>我们自己这条 su 命令行</b>（参数里就带着
 *       这个包名），把自己的 shell 杀掉，整条命令以非零码收场，于是被报成「root 不可用」。</li>
 * </ul>
 *
 * <p>现在按「先探明、再动手、结果用标记回传」的方式做：{@code pidof} 拿到 pid 再 {@code kill}，
 * 让系统自己把进程重新拉起来（崩溃式重启，桌面与 SystemUI 都会自动回来）；
 * 杀不动（SELinux 不让应用域发信号）时退到 {@code am force-stop}，它走的是 system_server 的
 * IPC，不依赖我们这个域的信号权限。回传用 {@code HM_} 开头的标记，避开 su 可能打印的横幅。
 *
 * <p>不引用任何 Android 类，所以能在主机 JVM 上用假的 su 脚本做断言（tools/HostTest.java）。
 */
public final class RootShell {

    /** 常见安装位置 + 兜底的 PATH 查找。 */
    public static final String[] SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/apex/com.android.runtime/bin/su",
            "su",
    };

    public static final long TIMEOUT_SECONDS = 10L;

    public static final class Result {
        /** 退出码，-1 表示没跑起来或超时。 */
        public final int code;
        /** 合并后的 stdout / stderr。 */
        public final String output;
        /** 用的是哪条路径、哪种写法。 */
        public final String via;

        Result(int code, String output, String via) {
            this.code = code;
            this.output = output == null ? "" : output.trim();
            this.via = via;
        }

        public boolean ok() {
            return code == 0;
        }

        /** 给用户看的一句话。 */
        public String message() {
            if (ok()) {
                return output.isEmpty() ? "已执行（" + via + "）" : output;
            }
            String why = output.isEmpty() ? "退出码 " + code : output;
            if (why.length() > 240) {
                why = why.substring(0, 240) + "…";
            }
            return via + "：" + why;
        }
    }

    private RootShell() {
    }

    /** 以 root 跑一条 shell 命令。 */
    public static Result run(String command) {
        return run(command, SU_PATHS, TIMEOUT_SECONDS);
    }

    /** 同上，路径与超时可指定（主机测试用假的 su 脚本）。 */
    public static Result run(String command, String[] suPaths, long timeoutSeconds) {
        Result last = new Result(-1, "没有可用的 su", "su");
        for (String su : suPaths) {
            if (!"su".equals(su) && !new File(su).canExecute()) {
                continue;
            }
            // 三种写法：-c、0 sh -c、交互式 stdin。不同实现认的不一样。
            last = exec(new String[]{su, "-c", command}, null, su + " -c", timeoutSeconds);
            if (last.ok()) {
                return last;
            }
            Result second = exec(new String[]{su, "0", "sh", "-c", command}, null,
                    su + " 0 sh -c", timeoutSeconds);
            if (second.ok()) {
                return second;
            }
            Result third = exec(new String[]{su}, command + "\nexit\n", su + "（stdin）",
                    timeoutSeconds);
            if (third.ok()) {
                return third;
            }
            // 留信息量最大的那个失败原因
            if (second.output.length() > last.output.length()) {
                last = second;
            }
            if (third.output.length() > last.output.length()) {
                last = third;
            }
        }
        return last;
    }

    /** 探测 root 是否可用（不执行任何改动）。 */
    public static boolean available() {
        return available(SU_PATHS, TIMEOUT_SECONDS);
    }

    public static boolean available(String[] suPaths, long timeoutSeconds) {
        Result r = run("echo HM_UID $(id -u)", suPaths, timeoutSeconds);
        return r.ok() && r.output.contains("HM_UID 0");
    }

    /**
     * 重启一个进程：找到它的 pid 再杀掉，让系统自己把它拉回来。
     *
     * <p>不用 {@code am force-stop} 作为首选 —— 被 force-stop 的桌面不会自动重启，
     * 用户会看到一个没有桌面的屏幕。杀进程是「崩溃」，ActivityManager 会把桌面与 SystemUI 拉回来。
     *
     * @return 成功（含「本来就没在运行」）时 {@link Result#ok()} 为真
     */
    public static Result restartProcess(String pkg) {
        return restartProcess(pkg, SU_PATHS, TIMEOUT_SECONDS);
    }

    public static Result restartProcess(String pkg, String[] suPaths, long timeoutSeconds) {
        // 一条命令里做完「探测 + 杀」，结果用标记回传：su 可能打印横幅，不能靠退出码猜。
        String kill = "pids=$(pidof " + pkg + " 2>/dev/null); "
                + "if [ -z \"$pids\" ]; then echo HM_NOT_RUNNING; "
                + "elif kill -9 $pids 2>/dev/null; then echo HM_KILLED $pids; "
                + "else echo HM_KILL_FAILED $pids; fi";
        Result r = run(kill, suPaths, timeoutSeconds);
        if (!r.ok()) {
            return r;
        }
        if (r.output.contains("HM_KILLED")) {
            return new Result(0, "已结束 " + pkg + "，系统会重新拉起它", r.via);
        }
        if (r.output.contains("HM_NOT_RUNNING")) {
            return new Result(0, pkg + " 没在运行（可能刚重启过）", r.via);
        }
        // kill 失败：多半是应用域没权限给系统进程发信号。走 system_server 的 IPC。
        String force = "am force-stop " + pkg + " >/dev/null 2>&1; echo HM_FORCE $?";
        Result f = run(force, suPaths, timeoutSeconds);
        if (f.ok() && f.output.contains("HM_FORCE 0")) {
            return new Result(0, "已 force-stop " + pkg + "（按 Home 键重新进入桌面）", f.via);
        }
        return new Result(-1, "杀不掉 " + pkg + "：" + firstLine(r.output) + " / "
                + firstLine(f.output), r.via);
    }

    private static String firstLine(String s) {
        if (s == null || s.isEmpty()) {
            return "（无输出）";
        }
        int nl = s.indexOf('\n');
        String line = nl < 0 ? s : s.substring(0, nl);
        return line.length() > 120 ? line.substring(0, 120) + "…" : line;
    }

    private static Result exec(String[] argv, String stdin, String via, long timeoutSeconds) {
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.redirectErrorStream(true);
        Process p = null;
        try {
            p = pb.start();
            if (stdin != null) {
                OutputStream os = p.getOutputStream();
                os.write(stdin.getBytes("UTF-8"));
                os.flush();
                os.close();
            } else {
                p.getOutputStream().close();
            }
            // 输出必须在另一个线程里读：读到 EOF 会一直阻塞，子进程不关管道（root 管理器在等
            // 用户点「允许」）时，主线程就永远卡在这儿，超时形同虚设。
            final Process proc = p;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(new Runnable() {
                public void run() {
                    drain(proc.getInputStream(), buf);
                }
            }, "hypermotion-su-reader");
            reader.setDaemon(true);
            reader.start();

            boolean done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!done) {
                p.destroy();
                try {
                    p.destroyForcibly();
                } catch (Throwable ignored) {
                    // 旧实现没有这个方法时忽略；进程反正已经 destroy 过。
                }
                return new Result(-1, "等待超时（" + timeoutSeconds + " 秒）——"
                        + "多半是 root 管理器在等你点「允许」", via);
            }
            reader.join(500);
            return new Result(p.exitValue(), new String(buf.toByteArray(), "UTF-8"), via);
        } catch (Throwable t) {
            return new Result(-1, t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()), via);
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static void drain(InputStream in, ByteArrayOutputStream buf) {
        try {
            byte[] chunk = new byte[2048];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > 64 * 1024) {
                    break;
                }
            }
        } catch (Throwable ignored) {
            // 进程被杀时读端会抛；已经读到的内容仍然有用。
        }
    }

    /** 把要执行的命令拼成一行，方便在提示里显示（用户可以自己在终端里跑）。 */
    public static String manualHint(String command) {
        return "su -c '" + command + "'";
    }
}
