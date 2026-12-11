package io.github.mogrowang.hypermotion.ui;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 拿 root 跑一条命令。
 *
 * <p>1.3.0 之前设置页只做一件事：{@code Runtime.exec(new String[]{"su", "-c", cmd})}。
 * 这在很多机器上直接失败，而且失败原因被吞掉，只留下一句「su 不可用」：
 *
 * <ul>
 *   <li>应用进程的 {@code PATH} 里未必有 {@code su}（KernelSU / Magisk 装的位置各不相同）；
 *   <li>有的实现只认 {@code su 0 sh -c …}，有的只认交互式的 stdin；
 *   <li>没授权时 {@code su} 会挂住等用户点允许，必须带超时。
 * </ul>
 *
 * <p>所以这里按「路径 × 写法」逐个试，把 stderr 读回来（失败原因就在里面），
 * 成功即止，全部失败时把最后一次的真实输出带回去 —— 界面上要能看见到底卡在哪一步。
 */
final class RootShell {

    /** 常见安装位置 + 兜底的 PATH 查找。 */
    private static final String[] SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/apex/com.android.runtime/bin/su",
            "su",
    };

    private static final long TIMEOUT_SECONDS = 10L;

    static final class Result {
        /** 退出码，-1 表示没跑起来。 */
        final int code;
        /** 合并后的 stdout / stderr。 */
        final String output;
        /** 用的是哪条路径、哪种写法。 */
        final String via;

        Result(int code, String output, String via) {
            this.code = code;
            this.output = output == null ? "" : output.trim();
            this.via = via;
        }

        boolean ok() {
            return code == 0;
        }

        /** 给用户看的一句话。 */
        String message() {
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
    static Result run(String command) {
        Result last = new Result(-1, "没有可用的 su", "su");
        for (String su : SU_PATHS) {
            if (!"su".equals(su) && !new File(su).canExecute()) {
                continue;
            }
            // 三种写法：-c、0 sh -c、交互式 stdin。不同实现认的不一样。
            last = exec(new String[]{su, "-c", command}, null, su + " -c");
            if (last.ok()) {
                return last;
            }
            Result second = exec(new String[]{su, "0", "sh", "-c", command}, null, su + " 0 sh -c");
            if (second.ok()) {
                return second;
            }
            Result third = exec(new String[]{su}, command + "\nexit\n", su + "（stdin）");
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
    static boolean available() {
        return run("id -u").ok();
    }

    private static Result exec(String[] argv, String stdin, String via) {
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
            // 必须先把输出读完再 waitFor：管道满了子进程会卡住。
            String out = read(p.getInputStream());
            boolean done = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!done) {
                p.destroy();
                return new Result(-1, "等待超时（" + TIMEOUT_SECONDS + " 秒）——"
                        + "多半是 root 管理器在等你点「允许」", via);
            }
            return new Result(p.exitValue(), out, via);
        } catch (Throwable t) {
            return new Result(-1, t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()), via);
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }

    private static String read(InputStream in) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[2048];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > 64 * 1024) {
                    break;
                }
            }
            return new String(buf.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    /** 把要执行的命令拼成一行，方便在提示里显示（用户可以自己在终端里跑）。 */
    static String manualHint(String command) {
        List<String> parts = new ArrayList<String>();
        parts.add("su -c '" + command + "'");
        return parts.get(0);
    }
}
