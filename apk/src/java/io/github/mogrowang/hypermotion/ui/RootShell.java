package io.github.mogrowang.hypermotion.ui;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 拿 root 跑一条命令，以及「把某个进程重启掉」。
 *
 * <p>1.5.1 之前这里仍然会报「su 无法运行」，原因不是命令写错了，而是<b>连 su 都没被真正试过</b>：
 *
 * <ul>
 *   <li>候选路径用 {@code new File(su).canExecute()} 先筛一遍。KernelSU / APatch 的 su 常常只在
 *       {@code /data/adb/ksu/bin/su}，或者根本没给普通应用可见的可执行位；被这一筛就直接跳过，
 *       最后一个都没跑，返回的是那句笼统的「没有可用的 su」—— 用户看到的就是「su 无法运行」。</li>
 *   <li>{@link ProcessBuilder} 继承的是本应用的环境：Magisk 的 su 在 {@code /debug_ramdisk}，
 *       KernelSU 的在 {@code /data/adb/ksu/bin}，而应用进程的 {@code PATH} 里没有这些目录。
 *       子 shell 里再调 {@code pidof} / {@code kill} / {@code am} 也会因此找不到。</li>
 *   <li>失败原因只留「最长的那一段输出」。execl 失败（ENOENT / EACCES）根本没有输出，
 *       于是最有价值的那条 errno 被丢掉了。</li>
 * </ul>
 *
 * <p>现在的做法：<b>每条候选都真的 exec 一次</b>（不预筛），显式给子进程一个包含各家 su 目录的
 * {@code PATH}，并把每次尝试的「路径 + 写法 + errno 或输出」都留在 {@link Result#trail} 里，
 * 失败时原样展示。{@link #classification()} 把常见失败翻译成能直接照做的结论：
 * 没装 root / 没授权 / 这个进程不能执行 su / 管理器没响应。
 *
 * <p>不引用任何 Android 类，所以能在主机 JVM 上用假的 su 脚本做断言（tools/HostTest.java）。
 */
public final class RootShell {

    /** 常见安装位置 + 兜底的 PATH 查找。前六个覆盖 Magisk / KernelSU / APatch / 原厂。 */
    public static final String[] SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su",
            "/data/adb/ap/bin/su",
            "/apex/com.android.runtime/bin/su",
            "su",
    };

    /** 子进程的环境。su 与它要调用的 pidof / kill / am 都得能找到。 */
    private static final String CHILD_PATH = "/system/bin:/system/xbin:/system/sbin:/sbin:"
            + "/vendor/bin:/product/bin:/apex/com.android.runtime/bin:"
            + "/debug_ramdisk:/data/adb/ksu/bin:/data/adb/magisk:/data/adb/ap/bin";

    public static final long TIMEOUT_SECONDS = 10L;

    /** 探测 / 重启时的短超时：拿不到 root 就不该让用户等 10 秒。 */
    public static final long PROBE_SECONDS = 4L;

    public static final class Result {
        /** 退出码，-1 表示没跑起来或超时。 */
        public final int code;
        /** 合并后的 stdout / stderr。 */
        public final String output;
        /** 用的是哪条路径、哪种写法。 */
        public final String via;
        /** 每次尝试的记录（路径 + 写法 → errno / 输出），失败时给用户看。 */
        public final String trail;

        public Result(int code, String output, String via) {
            this(code, output, via, "");
        }

        public Result(int code, String output, String via, String trail) {
            this.code = code;
            this.output = output == null ? "" : output.trim();
            this.via = via == null ? "su" : via;
            this.trail = trail == null ? "" : trail;
        }

        public boolean ok() {
            return code == 0;
        }

        /** 一句话结论：为什么失败，以及下一步该做什么。 */
        public String classification() {
            if (ok()) {
                return "";
            }
            String s = output.toLowerCase(java.util.Locale.US);
            if (s.contains("超时")) {
                return "root 管理器没有响应 —— 弹窗可能在后台，或者被系统拦了";
            }
            if (s.contains("permission denied") || s.contains("not allowed")
                    || s.contains("denied") || s.contains("uid 2000")) {
                return "su 拒绝了这个应用 —— 在 root 管理器里给 HyperMotion 授权";
            }
            if (s.contains("cannot run program") || s.contains("error=13")
                    || s.contains("error=2") || s.contains("no such file")) {
                return "这个进程不能执行 su —— 没装 root，或者 su 不在应用可见的路径上";
            }
            return output.isEmpty() ? "退出码 " + code : "";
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
            String verdict = classification();
            return (verdict.isEmpty() ? "" : verdict + "\n") + via + "：" + why;
        }
    }

    private RootShell() {
    }

    /** 以 root 跑一条 shell 命令。 */
    public static Result run(String command) {
        return run(command, SU_PATHS, TIMEOUT_SECONDS);
    }

    /**
     * 同上，路径与超时可指定（主机测试用假的 su 脚本）。
     *
     * <p>每条路径的三种写法都会真的试一次；它们不是「同一件事的三种拼法」而是三种不同的
     * 调用约定：{@code -c}（Magisk / KernelSU）、{@code 0 sh -c}（部分 APatch 构建）、
     * stdin（老式 su 只从标准输入读命令）。
     */
    public static Result run(String command, String[] suPaths, long timeoutSeconds) {
        StringBuilder trail = new StringBuilder();
        Result best = null;
        for (String su : suPaths) {
            String[] forms = {"-c", "0sh", "stdin"};
            for (String form : forms) {
                Result r;
                if ("-c".equals(form)) {
                    r = exec(new String[]{su, "-c", command}, null, su + " -c", timeoutSeconds);
                } else if ("0sh".equals(form)) {
                    r = exec(new String[]{su, "0", "sh", "-c", command}, null,
                            su + " 0 sh -c", timeoutSeconds);
                } else {
                    r = exec(new String[]{su}, command + "\nexit\n", su + "（stdin）",
                            timeoutSeconds);
                }
                if (r.ok()) {
                    return new Result(0, r.output, r.via, trail.toString());
                }
                trail.append("· ").append(r.via).append(" → ")
                        .append(oneLine(r.output)).append('\n');
                if (best == null || r.output.length() > best.output.length()) {
                    best = r;
                }
                // 超时说明管理器弹了窗没人点：再换写法只会再等一轮，没有意义。
                if (r.output.contains("超时")) {
                    return new Result(-1, r.output, r.via, trail.toString());
                }
            }
        }
        if (best == null) {
            return new Result(-1, "没有可用的 su（候选路径都不可执行）", "su", trail.toString());
        }
        return new Result(best.code, best.output, best.via, trail.toString());
    }

    /** 探测 root 是否可用（不执行任何改动）。 */
    public static boolean available() {
        return available(SU_PATHS, PROBE_SECONDS);
    }

    public static boolean available(String[] suPaths, long timeoutSeconds) {
        Result r = run("echo HM_UID $(id -u)", suPaths, timeoutSeconds);
        return r.ok() && r.output.contains("HM_UID 0");
    }

    /**
     * 完整探测：uid 是多少、走的哪条路径、失败的话卡在哪一步。
     *
     * <p>设置页的「重新检测 root」用它，把 {@link Result#trail} 原样显示出来 —— 用户和作者都能
     * 一眼看出是「没装 root」还是「装了但没授权」还是「这个应用的域不能 exec su」。
     */
    public static Result probe() {
        return probe(SU_PATHS, PROBE_SECONDS);
    }

    public static Result probe(String[] suPaths, long timeoutSeconds) {
        Result r = run("id -u", suPaths, timeoutSeconds);
        if (r.ok()) {
            // 有的 su 会在前面打横幅（或包一层 echo），所以取最后一个 token 里的数字。
            String uid = lastNumber(r.output);
            if ("0".equals(uid)) {
                return new Result(0, "root 可用（" + r.via + "）", r.via, r.trail);
            }
            return new Result(-1, "su 跑起来了但不是 root（uid=" + uid + "）", r.via, r.trail);
        }
        return r;
    }

    /** 把一次失败的尝试整理成可以直接贴给别人的几行。 */
    public static String diagnose() {
        Result r = probe();
        StringBuilder b = new StringBuilder();
        b.append(r.classification());
        if (!r.trail.isEmpty()) {
            b.append('\n').append(r.trail.trim());
        }
        return b.toString();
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
        return restartProcess(pkg, SU_PATHS, PROBE_SECONDS);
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
            return new Result(0, "已结束 " + pkg + "，系统会重新拉起它", r.via, r.trail);
        }
        if (r.output.contains("HM_NOT_RUNNING")) {
            return new Result(0, pkg + " 没在运行（可能刚重启过）", r.via, r.trail);
        }
        // kill 失败：多半是应用域没权限给系统进程发信号。走 system_server 的 IPC。
        String force = "am force-stop " + pkg + " >/dev/null 2>&1; echo HM_FORCE $?";
        Result f = run(force, suPaths, timeoutSeconds);
        if (f.ok() && f.output.contains("HM_FORCE 0")) {
            return new Result(0, "已 force-stop " + pkg + "（按 Home 键重新进入桌面）", f.via,
                    f.trail);
        }
        return new Result(-1, "杀不掉 " + pkg + "：" + firstLine(r.output) + " / "
                + firstLine(f.output), r.via, r.trail);
    }

    /** 输出里最后一个 token 中的数字（"0"、"uid=0"、"HM_UID 0" 都认）。 */
    private static String lastNumber(String s) {
        if (s == null) {
            return "";
        }
        String line = firstLine(s).trim();
        int sp = line.lastIndexOf(' ');
        String token = sp < 0 ? line : line.substring(sp + 1);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (ch >= '0' && ch <= '9') {
                b.append(ch);
            }
        }
        return b.toString();
    }

    private static String oneLine(String s) {
        if (s == null || s.isEmpty()) {
            return "（无输出）";
        }
        int nl = s.indexOf('\n');
        String line = nl < 0 ? s : s.substring(0, nl);
        return line.length() > 160 ? line.substring(0, 160) + "…" : line;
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
        // 显式给 PATH：各家 su 与它要调用的 pidof / kill / am 分散在不同目录。
        try {
            Map<String, String> env = pb.environment();
            // 前缀而不是覆盖：设备上要补上各家 su 的目录，主机上（用假脚本做断言）
            // 还得留着 /bin 与 /usr/bin，否则连 sh 都找不到。
            String inherited = env.get("PATH");
            env.put("PATH", inherited == null || inherited.length() == 0
                    ? CHILD_PATH : CHILD_PATH + ":" + inherited);
            env.put("HOME", "/");
            if (!env.containsKey("ANDROID_DATA")) {
                env.put("ANDROID_DATA", "/data");
            }
        } catch (Throwable ignored) {
            // 改不了环境也照样试：很多 su 自己不依赖 PATH。
        }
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
            // 这里最要紧的是把 errno 留下：它区分「没有这个文件」（error=2）与
            // 「有这个文件但当前域不能执行」（error=13），两者的修法完全不同。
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

    /** 判断一条路径是否看起来存在（只用于诊断文字，不再用来决定要不要试）。 */
    public static boolean looksPresent(String path) {
        try {
            return new File(path).exists();
        } catch (Throwable t) {
            return false;
        }
    }
}
