package com.mws.hypermotion.ui;

import android.content.Context;

import com.mws.hypermotion.core.ShaderPatch;
import com.mws.hypermotion.rt.BuildInfo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 设置页的「一键安装变形着色器补丁」：APK 里直接完成「找目标 → 读原厂二进制 → 打着色器 →
 * 写 root 模块」，不需要再在电脑上用 build.sh 打包。
 *
 * <h3>目标不止 {@code /system/bin/surfaceflinger}</h3>
 * 新一些的 Android / HyperOS 里，{@code /system/bin/surfaceflinger} 只是入口，真正的合成与
 * 拉伸着色器在它映射的共享库（如 {@code librenderengine.so} / {@code libsurfaceflinger.so}）。
 * 所以这里不写死文件，而是读运行中 SurfaceFlinger 的 {@code /proc/<pid>/maps} 与
 * {@code /proc/<pid>/exe}，在它真正加载的文件里按三个 uniform 名找含拉伸着色器的那一份；
 * 找不到时把检查了多少个库、有没有只含部分锚点的文件一起报出来。
 *
 * <h3>后路</h3>
 * <ul>
 *   <li>安装前把每个目标的原厂二进制备份到 {@code /data/adb/hypermotion_sf/stock/stock_<i>.bin}
 *       （连同系统指纹与 SHA-256，记录在 {@code targets.conf}）；</li>
 *   <li>不改系统分区：模块只是开机时 bind-mount 到目标路径，卸载后重启即回到原厂；</li>
 *   <li>模块自身的 pending / SHA-256 / disable 三道开机保险对每个目标逐个校验；
 *       设置页卸载会写 disable、删除模块目录并保留备份。</li>
 * </ul>
 *
 * <p>所有方法都在后台线程调用（内部会起多次 su），不要放在主线程。
 */
final class SfPatchManager {

    static final String ID = "hypermotion_sf";
    static final String DATA = "/data/adb/hypermotion_sf";
    static final String MODULE = "/data/adb/modules/hypermotion_sf";
    static final String UPDATE = "/data/adb/modules_update/hypermotion_sf";
    static final String PROP = "persist.hypermotion.sf";
    static final String STOCK_DIR = DATA + "/stock";
    static final String STOCK_NEW = DATA + "/stock.new";
    static final String META = DATA + "/targets.conf";
    static final String META_NEW = DATA + "/targets.conf.new";
    static final String BACKUP_FP = DATA + "/stock.fingerprint";
    static final String BACKUP_FP_NEW = DATA + "/stock.fingerprint.new";
    static final String DISABLE = DATA + "/disable";
    static final String PENDING = DATA + "/pending";
    static final String LOG = DATA + "/log";
    static final String MOUNT_LIST = MODULE + "/mount.list";
    static final String STAGED = DATA + "/staged";

    /**
     * 变形着色器协议版本。四处的数字必须一致：本常量、{@code rt/Sf.setGenie} 的编码、
     * {@code ksu-hypermotion/sksl/sf_genie.sksl}（协议 2 是 core/GeniePacket 的行打包）、
     * 模块脚本里的 {@code PROTO=2}。
     *
     * <p>系统属性 {@code persist.hypermotion.sf} 的值就是这个协议号：开机时 post-fs-data 只挂载、
     * 不激活；service.sh 确认运行中的 SurfaceFlinger 真的映射了补丁版（设备号 + inode 与目标
     * 挂载一致）之后才把它置成这个数。所以读到 2 = 新版补丁实测在位；读到 1 = 旧协议补丁
     * （旧版脚本写死的 1），新 APK 会拒绝往它发变形参数；读到别的值 = 没确认，不发。
     */
    static final int PROTOCOL = 2;
    /** 协议 2 着色器必有的两个记号（行打包的 unpackRow 与量化单位 4194304）。 */
    private static final String[] PROTOCOL_SIG = {"unpackRow(", "4194304"};

    private static final String[] SCRIPTS = {
            "customize.sh", "post-fs-data.sh", "service.sh", "uninstall.sh",
    };

    interface Progress {
        void step(String message);
    }

    /** 设置页显示的一眼状态。 */
    static final class Status {
        boolean rootOk;
        String error = "";
        /** 属性原值（persist.hypermotion.sf）。 */
        String propValue = "";
        /** 属性等于当前协议号 = 新版补丁经开机映射校验后实测在位。 */
        boolean propOn;
        /** 属性不是 0（挂载着的补丁可能是旧协议，也可能还没被 service.sh 确认）。 */
        boolean propMounted;
        boolean moduleInstalled;
        /** 模块目录里 proto 文件的内容（"2" 才是当前协议）。 */
        String moduleProto = "";
        /** 这次开机已挂载、通过了 post-fs-data 的校验，等 service.sh 确认映射后激活。 */
        boolean staged;
        boolean disabled;
        boolean pending;
        boolean backup;
        String moduleVersion = "";
        String logTail = "";
        /** 模块里记录的着色器 SHA 与当前 APK 内置着色器不一致：补丁是旧版，需要重新安装。 */
        boolean stale;
        String shaderSha = "";

        /** 补丁可能是挂载态（装/换补丁必须走原厂备份而不是读系统当前文件）。 */
        boolean mountedLikely() {
            return propMounted || (!disabled && (pending || staged));
        }
    }

    /** 一个目标的安装结果。 */
    static final class TargetInfo {
        public String path = "";
        public int offset;
        public int capacity;
        public int shaderBytes;
        public String stockSha = "";
        public String patchedSha = "";
    }

    /** 一次安装的结果（用于结果弹窗与日志）。 */
    static final class Installed {
        boolean fromBackup;
        int protocol = PROTOCOL;
        TargetInfo[] targets = new TargetInfo[0];
    }

    /** 内部目标：原厂二进制、补丁后二进制、模块内文件名与指标。 */
    private static final class Target {
        String path;
        String base;
        String moduleFile;
        byte[] stock;
        byte[] patched;
        int offset;
        int capacity;
        int shaderBytes;
        String stockSha;
        String patchedSha;
    }

    private SfPatchManager() {
    }

    /** 读一次安装状态（root 一次 shell，几行输出）。 */
    static Status readStatus() {
        Status st = new Status();
        String cmd = "echo HM_PROP_RAW=$(getprop " + PROP + " 2>/dev/null); "
                + "echo HM_BOOT=$(getprop sys.hypermotion.sf 2>/dev/null); "
                + "if [ -f '" + MODULE + "/module.prop' ]; then echo HM_MODULE=1; "
                + "grep '^version=' '" + MODULE + "/module.prop' 2>/dev/null | head -1; "
                + "else echo HM_MODULE=0; fi; "
                + "[ -f '" + DISABLE + "' ] && echo HM_DISABLE=1 || echo HM_DISABLE=0; "
                + "[ -f '" + PENDING + "' ] && echo HM_PENDING=1 || echo HM_PENDING=0; "
                + "[ -f '" + META + "' ] && echo HM_BACKUP=1 || echo HM_BACKUP=0; "
                + "[ -f '" + STAGED + "' ] && echo HM_STAGED=1 || echo HM_STAGED=0; "
                + "echo HM_MODPROTO=$(cat '" + MODULE + "/proto' 2>/dev/null); "
                + "echo HM_SHADER=$(cat '" + MODULE + "/shader.sha256' 2>/dev/null); "
                + "echo HM_LOG_BEGIN; tail -n 4 '" + LOG + "' 2>/dev/null; echo HM_LOG_END";
        RootShell.Result r = RootShell.run(cmd, RootShell.SU_PATHS, 20L);
        if (!r.ok()) {
            st.rootOk = false;
            st.error = r.message();
            return st;
        }
        st.rootOk = true;
        boolean inLog = false;
        StringBuilder tail = new StringBuilder();
        for (String raw : r.output.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("HM_PROP_RAW=")) {
                st.propValue = line.substring(12).trim();
                st.propOn = String.valueOf(PROTOCOL).equals(st.propValue);
                st.propMounted = st.propValue.length() > 0 && !"0".equals(st.propValue);
            } else if (line.startsWith("HM_BOOT=")) {
                st.propOn &= String.valueOf(PROTOCOL).equals(line.substring(8).trim());
            } else if (line.startsWith("HM_STAGED=")) {
                st.staged = "1".equals(line.substring(10).trim());
            } else if (line.startsWith("HM_MODPROTO=")) {
                st.moduleProto = line.substring(12).trim();
            } else if (line.startsWith("HM_MODULE=")) {
                st.moduleInstalled = "1".equals(line.substring(10).trim());
            } else if (line.startsWith("HM_DISABLE=")) {
                st.disabled = "1".equals(line.substring(11).trim());
            } else if (line.startsWith("HM_PENDING=")) {
                st.pending = "1".equals(line.substring(11).trim());
            } else if (line.startsWith("HM_BACKUP=")) {
                st.backup = "1".equals(line.substring(10).trim());
            } else if (line.startsWith("HM_SHADER=")) {
                st.shaderSha = line.substring(10).trim();
            } else if (line.startsWith("HM_LOG_BEGIN")) {
                inLog = true;
            } else if (line.startsWith("HM_LOG_END")) {
                inLog = false;
            } else if (line.startsWith("version=")) {
                st.moduleVersion = line.substring(8).trim();
            } else if (inLog && line.length() > 0) {
                if (tail.length() > 0) {
                    tail.append('\n');
                }
                tail.append(line);
            }
        }
        st.logTail = tail.toString();
        return st;
    }

    private static String prop(String key) {
        RootShell.Result r = RootShell.run("getprop " + key, RootShell.SU_PATHS, 8L);
        return r.ok() ? r.output.trim() : "";
    }

    /** 当前 APK 内置着色器（去注释/折叠空白后）的 SHA-256；补丁标记与它比对判断是否旧版。 */
    static String currentShaderSha(Context ctx) {
        try {
            String sksl = assetText(ctx, "sf_genie.sksl");
            return ShaderPatch.sha256(ShaderPatch.minify(sksl)
                    .getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 在 SurfaceFlinger 真正加载的文件里找含拉伸着色器的那个（按与 sf_patch.py 相同的
     * 三个 anchor 判断）。
     *
     * @return 选中的目标路径；找不到返回 null，{@code err[0]} 里写清检查了哪些候选/近似文件
     */
    private static String discover(String[] err) {
        String cmd = "PID=$(pidof surfaceflinger 2>/dev/null); "
                + "LIST='/system/bin/surfaceflinger'; "
                + "if [ -n \"$PID\" ]; then "
                + "  EXE=$(readlink /proc/$PID/exe 2>/dev/null); "
                + "  MAPS=$(awk '{print $6}' /proc/$PID/maps 2>/dev/null | sort -u | tr '\\n' ' '); "
                + "  LIST=\"$LIST $EXE $MAPS\"; "
                + "fi; "
                + "N=0; "
                + "for f in $LIST; do "
                + "  case \"$f\" in *.so|*/surfaceflinger) ;; *) continue;; esac; "
                + "  [ -f \"$f\" ] || continue; "
                + "  N=$((N+1)); "
                + "  if grep -q uMaxStretchIntensity \"$f\" 2>/dev/null "
                + "     && grep -q uOverscrollX \"$f\" 2>/dev/null "
                + "     && grep -q uDistanceStretchedX \"$f\" 2>/dev/null; then "
                + "    echo \"HM_HIT $f\"; "
                + "  elif grep -q uDistanceStretchedX \"$f\" 2>/dev/null; then "
                + "    echo \"HM_NEAR $f\"; "
                + "  fi; "
                + "done; "
                + "echo \"HM_SCANNED $N\"";
        RootShell.Result r = RootShell.run(cmd, RootShell.SU_PATHS, 30L);
        if (!r.ok()) {
            err[0] = "查找原厂着色器失败：" + r.message();
            return null;
        }
        List<String> hits = new ArrayList<String>();
        List<String> near = new ArrayList<String>();
        int scanned = 0;
        for (String raw : r.output.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("HM_HIT ")) {
                hits.add(line.substring(7).trim());
            } else if (line.startsWith("HM_NEAR ")) {
                near.add(line.substring(8).trim());
            } else if (line.startsWith("HM_SCANNED ")) {
                try {
                    scanned = Integer.parseInt(line.substring(11).trim());
                } catch (Throwable ignored) {
                }
            }
        }
        if (hits.isEmpty()) {
            StringBuilder b = new StringBuilder();
            b.append("在原厂二进制里找不到拉伸着色器：已检查 SurfaceFlinger 及其映射的 ")
                    .append(scanned).append(" 个文件（/system/bin/surfaceflinger 与 proc maps 里的库）。\n");
            if (!near.isEmpty()) {
                b.append("这些文件含 uDistanceStretchedX 但不含全部三个锚点（可能 uniform 名改过）：\n");
                for (int i = 0; i < near.size() && i < 6; i++) {
                    b.append("· ").append(near.get(i)).append('\n');
                }
            } else {
                b.append("映射文件里没有任何一个含这个着色器的锚点字符串 —— ")
                        .append("可能是着色器换了实现（资源文件 / 预编译二进制）或被压缩了。\n");
            }
            b.append("请把这段提示和 /data/adb/hypermotion_sf/log 发给开发者。");
            err[0] = b.toString();
            return null;
        }
        // 多个命中时按「最可能是 SurfaceFlinger 用的那份」排优先级，只补一个。
        hits.sort(new Comparator<String>() {
            public int compare(String a, String b) {
                int ra = rank(a);
                int rb = rank(b);
                if (ra != rb) {
                    return ra - rb;
                }
                return a.compareTo(b);
            }
        });
        return hits.get(0);
    }

    private static int rank(String path) {
        if ("/system/bin/surfaceflinger".equals(path)) {
            return 0;
        }
        String p = path.toLowerCase(java.util.Locale.US);
        if (p.contains("renderengine")) {
            return 1;
        }
        if (p.contains("surfaceflinger")) {
            return 2;
        }
        if (p.contains("compositionengine")) {
            return 3;
        }
        if (p.contains("hwui")) {
            return 4;
        }
        return 5;
    }

    private static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    private static List<Target> loadFromBackup(Status st, String fingerprint) throws IOException {
        if (!st.backup) {
            throw new IOException("当前补丁正在运行，但没有找到原厂备份（" + META + "）。\n"
                    + "请先点「卸载补丁」并重启手机，回到原厂后再点安装。");
        }
        RootShell.Result meta = RootShell.run("cat '" + META + "' 2>/dev/null",
                RootShell.SU_PATHS, 15L);
        if (!meta.ok() || meta.output.trim().length() == 0) {
            throw new IOException("读取原厂备份记录失败：" + meta.message());
        }
        RootShell.Result fp = RootShell.run("cat '" + BACKUP_FP + "' 2>/dev/null",
                RootShell.SU_PATHS, 10L);
        String backFp = fp.ok() ? fp.output.trim() : "";
        if (fingerprint.length() > 0 && backFp.length() > 0 && !fingerprint.equals(backFp)) {
            throw new IOException("系统版本已经变化，旧的原厂备份不再可靠。\n"
                    + "备份时：" + backFp + "\n当前：" + fingerprint
                    + "\n请先卸载补丁并重启手机，再重新安装。");
        }
        List<Target> out = new ArrayList<Target>();
        for (String raw : meta.output.split("\n")) {
            String line = raw.trim();
            if (line.length() == 0) {
                continue;
            }
            String[] p = line.split("\\|", -1);
            if (p.length < 5) {
                throw new IOException("原厂备份记录格式不对：" + line);
            }
            Target t = new Target();
            t.path = p[0];
            t.base = p[1];
            t.stockSha = p[2];
            t.patchedSha = p[3];
            String backupFile = p[4];
            RootShell.Capture c = RootShell.capture(
                    "cat '" + STOCK_DIR + "/" + backupFile + "'", 60L);
            if (!c.ok() || c.out.length == 0) {
                throw new IOException("读取原厂备份失败：" + backupFile + "（" + c.error() + "）");
            }
            String got = ShaderPatch.sha256(c.out);
            if (!got.equals(t.stockSha)) {
                throw new IOException("原厂备份与记录的哈希不一致：" + backupFile
                        + "\n备份：" + got + "\n记录：" + t.stockSha
                        + "\n请先卸载补丁并重启手机，再重新安装。");
            }
            t.stock = c.out;
            out.add(t);
        }
        if (out.isEmpty()) {
            throw new IOException("原厂备份记录为空（" + META + "），请先卸载补丁并重启后再安装。");
        }
        return out;
    }

    private static List<Target> readFresh(Progress progress, String[] err) throws IOException {
        String[] derr = new String[1];
        String targetPath = discover(derr);
        if (targetPath == null) {
            err[0] = derr[0];
            throw new IOException(derr[0]);
        }
        if (progress != null) {
            progress.step("读取目标文件 " + targetPath + "…");
        }
        RootShell.Capture c = RootShell.capture("cat '" + targetPath + "'", 60L);
        if (!c.ok() || c.out.length == 0) {
            throw new IOException("读取 " + targetPath + " 失败：" + c.error());
        }
        if (looksPatched(c.out)) {
            throw new IOException("读到的 " + targetPath + " 仍是补丁版（含 HyperMotion 着色器标记），"
                    + "不能把它当成原厂文件再打一次补丁。\n"
                    + "当前开机里补丁还在挂载（属性可能是 0 但还没重启）。"
                    + "请先重启手机回到原厂，再点「一键安装 / 更新补丁」。");
        }
        Target t = new Target();
        t.path = targetPath;
        t.base = baseName(targetPath);
        t.stock = c.out;
        List<Target> list = new ArrayList<Target>();
        list.add(t);
        return list;
    }

    /** 二进制里是否已经含着色器协议 2 的记号（= 已经是补丁版，不能当原厂文件）。 */
    private static boolean looksPatched(byte[] bin) {
        if (bin == null || bin.length == 0) {
            return false;
        }
        for (ShaderPatch.Range r : ShaderPatch.findCandidates(bin)) {
            String text = new String(bin, r.start, r.length(), StandardCharsets.ISO_8859_1);
            if (text.contains("unpackRow(") || text.contains("12345.0")) return true;
        }
        return false;
    }

    /** 内置着色器是不是当前协议的版本；不是就返回原因（空串 = 可以装）。 */
    private static String shaderProtocolProblem(String sksl) {
        if (sksl == null) {
            return "读不到内置着色器";
        }
        for (String sig : PROTOCOL_SIG) {
            if (!sksl.contains(sig)) {
                return "APK 内置着色器不是协议 " + PROTOCOL + " 的版本（缺标记 " + sig
                        + "）。这个 APK 的安装程序与着色器资源不一致，已中止，未改动系统。";
            }
        }
        return "";
    }

    /**
     * 一键安装 / 更新补丁：保存原厂备份、生成并写入模块目录。成功后仍需重启手机才生效。
     */
    static Installed install(Context ctx, Progress progress) throws IOException {
        if (progress != null) {
            progress.step("检查 root 权限…");
        }
        RootShell.Result probe = RootShell.probe();
        if (!probe.ok()) {
            throw new IOException("root 不可用：" + probe.message());
        }
        Status st = readStatus();
        if (!st.rootOk) {
            throw new IOException("读取状态失败：" + st.error);
        }
        String fingerprint = prop("ro.build.fingerprint");
        List<Target> targets;
        boolean fromBackup = false;
        // 不只是「属性已激活」才算挂载着：旧协议属性 1、开机早期还没被 service.sh 确认
        // （staged/pending 在、属性 0）也是挂载态 —— 这时系统里看到的是补丁版，不能当原厂再打一次。
        if (st.mountedLikely()) {
            if (progress != null) {
                progress.step("当前补丁在运行：读取上次保存的原厂备份…");
            }
            targets = loadFromBackup(st, fingerprint);
            fromBackup = true;
        } else {
            targets = readFresh(progress, new String[1]);
        }

        if (progress != null) {
            progress.step("在内存里找着色器并替换…");
        }
        String sksl = assetText(ctx, "sf_genie.sksl");
        String protoProblem = shaderProtocolProblem(sksl);
        if (protoProblem.length() > 0) {
            throw new IOException(protoProblem);
        }
        for (int i = 0; i < targets.size(); i++) {
            Target t = targets.get(i);
            t.moduleFile = i + "_" + t.base;
            ShaderPatch.Result pr = ShaderPatch.patch(t.stock, sksl);
            if (!pr.ok) {
                String msg = "目标 " + t.path + "：" + pr.error;
                if (!st.propOn && pr.error.contains("找不到拉伸着色器")) {
                    msg += "\n如果刚才卸载过补丁但还没重启，系统里仍挂着上一份补丁版：请先重启一次再安装。";
                }
                throw new IOException(msg);
            }
            t.patched = pr.patched;
            t.offset = pr.offset;
            t.capacity = pr.capacity;
            t.shaderBytes = pr.replacementLength;
            t.stockSha = pr.stockSha256;
            t.patchedSha = pr.patchedSha256;
        }
        byte[][] scriptBytes = new byte[SCRIPTS.length][];
        for (int i = 0; i < SCRIPTS.length; i++) {
            scriptBytes[i] = assetBytes(ctx, "sf_module/" + SCRIPTS[i]);
        }

        // 备份先写到临时目录，校验通过后再原子替换旧备份：失败不破坏上一份可用备份。
        if (progress != null) {
            progress.step("保存原厂备份与记录…");
        }
        runOrThrow("mkdir -p '" + DATA + "'; rm -rf '" + STOCK_NEW + "'; mkdir -p '" + STOCK_NEW + "'",
                "准备备份目录");
        StringBuilder meta = new StringBuilder();
        for (int i = 0; i < targets.size(); i++) {
            Target t = targets.get(i);
            String backupFile = "stock_" + i + ".bin";
            writeFileOrThrow(STOCK_NEW + "/" + backupFile, t.stock, "600");
            meta.append(t.path).append('|').append(t.base).append('|')
                    .append(t.stockSha).append('|').append(t.patchedSha).append('|')
                    .append(backupFile).append('\n');
        }
        writeFileOrThrow(META_NEW, meta.toString().getBytes(StandardCharsets.UTF_8), "600");
        writeFileOrThrow(BACKUP_FP_NEW, (fingerprint + "\n").getBytes(StandardCharsets.UTF_8), "600");
        StringBuilder backCheck = new StringBuilder("cd '" + STOCK_NEW + "' && ");
        for (int i = 0; i < targets.size(); i++) {
            backCheck.append("[ \"$(sha256sum stock_").append(i)
                    .append(".bin | cut -d' ' -f1)\" = '").append(targets.get(i).stockSha)
                    .append("' ] && echo HM_OK_BACK_").append(i)
                    .append(" || echo HM_BAD_BACK_").append(i).append("; ");
        }
        RootShell.Result bc = RootShell.run(backCheck.toString(), RootShell.SU_PATHS, 20L);
        String bco = bc.ok() ? bc.output : "";
        for (int i = 0; i < targets.size(); i++) {
            if (!bco.contains("HM_OK_BACK_" + i)) {
                throw new IOException("原厂备份写入后校验失败（目标 " + targets.get(i).path
                        + "），已中止，未改动系统现有补丁。");
            }
        }
        runOrThrow("rm -rf '" + STOCK_DIR + "'; mv '" + STOCK_NEW + "' '" + STOCK_DIR + "'; "
                        + "mv '" + META_NEW + "' '" + META + "'; "
                        + "mv '" + BACKUP_FP_NEW + "' '" + BACKUP_FP + "'",
                "保存原厂备份");

        if (progress != null) {
            progress.step("写入 root 模块（替换 " + targets.size() + " 个文件）…");
        }
        String moduleProp = "id=" + ID + "\n"
                + "name=HyperMotion 变形着色器\n"
                + "version=" + BuildInfo.VERSION + "\n"
                + "versionCode=" + BuildInfo.CODE + "\n"
                + "author=MogroWang\n"
                + "description=为 HyperMotion 的窗口变形（genie）替换合成器/图形库的拉伸着色器。按本机固件生成，校验失败则保持原厂。\n";
        runOrThrow("setprop " + PROP + " 0; "
                + "rm -rf '" + MODULE + "' '" + UPDATE + "'; "
                + "rm -f '" + DISABLE + "' '" + PENDING + "' '" + STAGED + "' '"
                + DATA + "/.legacy_mount.list'; "
                + "mkdir -p '" + MODULE + "'", "准备模块目录");
        StringBuilder mountList = new StringBuilder();
        try {
            writeFileOrThrow(MODULE + "/module.prop",
                    moduleProp.getBytes(StandardCharsets.UTF_8), "644");
            for (int i = 0; i < targets.size(); i++) {
                Target t = targets.get(i);
                writeFileOrThrow(MODULE + "/" + t.moduleFile, t.patched,
                        "surfaceflinger".equals(t.base) ? "755" : "644");
                mountList.append(t.moduleFile).append('|').append(t.path).append('|')
                        .append(t.stockSha).append('|').append(t.patchedSha).append('\n');
            }
            writeFileOrThrow(MOUNT_LIST, mountList.toString().getBytes(StandardCharsets.UTF_8), "644");
            // 着色器协议号：开机脚本只认与脚本里的 PROTO 相同的模块，不匹配就保持原厂。
            writeFileOrThrow(MODULE + "/proto",
                    (PROTOCOL + "\n").getBytes(StandardCharsets.UTF_8), "644");
            for (int i = 0; i < SCRIPTS.length; i++) {
                writeFileOrThrow(MODULE + "/" + SCRIPTS[i], scriptBytes[i], "755");
            }
            String shaderSha = currentShaderSha(ctx);
            if (shaderSha.length() > 0) {
                writeFileOrThrow(MODULE + "/shader.sha256",
                        (shaderSha + "\n").getBytes(StandardCharsets.UTF_8), "644");
            }
            runOrThrow("chcon -R u:object_r:ksu_file:s0 '" + MODULE + "' 2>/dev/null || true",
                    "设置模块 SELinux 上下文");
            StringBuilder verify = new StringBuilder("cd '" + MODULE + "' && ");
            verify.append("[ -f module.prop ] && echo HM_OK_PROP || echo HM_BAD_PROP; ");
            verify.append("[ -s mount.list ] && echo HM_OK_LIST || echo HM_BAD_LIST; ");
            verify.append("[ -x post-fs-data.sh ] && echo HM_OK_SCRIPT || echo HM_BAD_SCRIPT; ");
            verify.append("[ \"$(cat proto 2>/dev/null | tr -d ' \\r\\n')\" = '")
                    .append(PROTOCOL).append("' ] && echo HM_OK_PROTO || echo HM_BAD_PROTO; ");
            for (int i = 0; i < targets.size(); i++) {
                Target t = targets.get(i);
                verify.append("[ \"$(sha256sum '").append(t.moduleFile)
                        .append("' | cut -d' ' -f1)\" = '").append(t.patchedSha)
                        .append("' ] && echo HM_OK_PATCH_").append(i)
                        .append(" || echo HM_BAD_PATCH_").append(i).append("; ");
            }
            RootShell.Result v = RootShell.run(verify.toString(), RootShell.SU_PATHS, 20L);
            String o = v.ok() ? v.output : "";
            boolean good = o.contains("HM_OK_PROP") && o.contains("HM_OK_LIST")
                    && o.contains("HM_OK_SCRIPT") && o.contains("HM_OK_PROTO");
            for (int i = 0; i < targets.size() && good; i++) {
                good = o.contains("HM_OK_PATCH_" + i);
            }
            if (!good) {
                cleanupModule();
                throw new IOException("模块写入后校验失败（"
                        + (o.isEmpty() ? v.message() : o.replace('\n', ' ')) + "），已清理模块目录。");
            }
        } catch (IOException e) {
            cleanupModule();
            throw e;
        }

        if (progress != null) {
            progress.step("完成，等待重启…");
        }
        Installed out = new Installed();
        out.fromBackup = fromBackup;
        out.targets = new TargetInfo[targets.size()];
        for (int i = 0; i < targets.size(); i++) {
            Target t = targets.get(i);
            TargetInfo ti = new TargetInfo();
            ti.path = t.path;
            ti.offset = t.offset;
            ti.capacity = t.capacity;
            ti.shaderBytes = t.shaderBytes;
            ti.stockSha = t.stockSha;
            ti.patchedSha = t.patchedSha;
            out.targets[i] = ti;
        }
        return out;
    }

    /**
     * 卸载补丁：关闭属性、写 disable、删除模块目录，保留原厂备份。
     * 重启后不再挂载补丁版目标文件，系统回到原厂；不修改系统分区。
     */
    static void uninstall(Progress progress) throws IOException {
        if (progress != null) {
            progress.step("检查 root 权限…");
        }
        RootShell.Result probe = RootShell.probe();
        if (!probe.ok()) {
            throw new IOException("root 不可用：" + probe.message());
        }
        if (progress != null) {
            progress.step("移除模块并关闭补丁属性…");
        }
        runOrThrow("setprop " + PROP + " 0; mkdir -p '" + DATA + "'; touch '" + DISABLE + "'; "
                + "rm -f '" + PENDING + "' '" + STAGED + "' '" + META_NEW + "' '"
                + BACKUP_FP_NEW + "' '" + DATA + "/.legacy_mount.list' '"
                + DATA + "/.mount_check.tmp'; "
                + "rm -rf '" + MODULE + "' '" + UPDATE + "' '" + STOCK_NEW + "'; sync",
                "卸载模块");
        RootShell.Result v = RootShell.run("if [ ! -e '" + MODULE + "' ] && [ ! -e '"
                + UPDATE + "' ] && [ \"$(getprop " + PROP + ")\" = \"0\" ]; then echo HM_OK; "
                + "else echo HM_BAD; fi", RootShell.SU_PATHS, 20L);
        if (!v.ok() || !v.output.contains("HM_OK")) {
            throw new IOException("卸载校验失败（" + (v.ok() ? v.output : v.message())
                    + "）。可能仍有模块文件残留，请重启后重试。");
        }
    }

    private static void cleanupModule() {
        RootShell.run("rm -rf '" + MODULE + "' '" + UPDATE + "'", RootShell.SU_PATHS, 15L);
    }

    private static void runOrThrow(String cmd, String what) throws IOException {
        RootShell.Result r = RootShell.run(cmd, RootShell.SU_PATHS, 20L);
        if (!r.ok()) {
            throw new IOException(what + "失败：" + r.message());
        }
    }

    private static void writeFileOrThrow(String path, byte[] data, String mode) throws IOException {
        RootShell.Capture c = RootShell.send(
                "umask 077; cat > '" + path + "' && chmod " + mode + " '" + path + "'",
                data, 120L);
        if (!c.ok()) {
            throw new IOException("写入 " + path + " 失败：" + c.error());
        }
    }

    private static byte[] assetBytes(Context ctx, String name) throws IOException {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(name);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                b.write(buf, 0, n);
            }
            if (b.size() == 0) {
                throw new IOException("内置资源为空：" + name);
            }
            return b.toByteArray();
        } catch (IOException e) {
            throw new IOException("读不到内置资源 " + name + "（APK 不完整）", e);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String assetText(Context ctx, String name) throws IOException {
        return new String(assetBytes(ctx, name), StandardCharsets.UTF_8);
    }
}
