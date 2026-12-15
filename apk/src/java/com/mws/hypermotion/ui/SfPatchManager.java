package com.mws.hypermotion.ui;

import android.content.Context;

import com.mws.hypermotion.core.ShaderPatch;
import com.mws.hypermotion.rt.BuildInfo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 设置页的「一键安装变形着色器补丁」：APK 里直接完成「读原厂二进制 → 打着色器 → 写 root 模块」，
 * 不需要再在电脑上用 build.sh 打包。
 *
 * <h3>为什么做在 APK 里而不是预置补丁二进制</h3>
 * 补丁只对<b>本机当前固件</b>的 {@code /system/bin/surfaceflinger} 有效，每台机器/每次 OTA 都不同；
 * 预置一份改过的二进制装到别的固件上可能直接开不了机。所以这里每次都在手机上现读、现打，
 * 校验失败就中止，不写任何模块文件。
 *
 * <h3>后路</h3>
 * <ul>
 *   <li>安装前把原厂二进制备份到 {@code /data/adb/hypermotion_sf/stock.bin}（连同系统指纹）；</li>
 *   <li>根目录不碰系统分区：模块只是开机时 bind-mount 到 {@code /system/bin/surfaceflinger}，
 *       卸载后重启即回到原厂；</li>
 *   <li>继续复用模块自身的 pending / SHA-256 / disable 三道开机保险；设置页卸载会同时写 disable
 *       并删除模块目录。</li>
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
    static final String BACKUP = DATA + "/stock.bin";
    static final String BACKUP_FP = DATA + "/stock.fingerprint";
    static final String DISABLE = DATA + "/disable";
    static final String PENDING = DATA + "/pending";
    static final String LOG = DATA + "/log";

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
        boolean propOn;
        boolean moduleInstalled;
        boolean disabled;
        boolean pending;
        boolean backup;
        String moduleVersion = "";
        String logTail = "";
    }

    /** 一次安装的结果（用于结果弹窗与日志）。 */
    static final class Installed {
        String stockSha256 = "";
        String patchedSha256 = "";
        boolean fromBackup;
        int offset;
        int capacity;
        int shaderBytes;
    }

    private SfPatchManager() {
    }

    /** 读一次安装状态（root 一次 shell，几行输出）。 */
    static Status readStatus() {
        Status st = new Status();
        String cmd = "echo HM_PROP=$(getprop " + PROP + " 2>/dev/null); "
                + "if [ -f '" + MODULE + "/module.prop' ]; then echo HM_MODULE=1; "
                + "grep '^version=' '" + MODULE + "/module.prop' 2>/dev/null | head -1; "
                + "else echo HM_MODULE=0; fi; "
                + "[ -f '" + DISABLE + "' ] && echo HM_DISABLE=1 || echo HM_DISABLE=0; "
                + "[ -f '" + PENDING + "' ] && echo HM_PENDING=1 || echo HM_PENDING=0; "
                + "[ -f '" + BACKUP + "' ] && echo HM_BACKUP=1 || echo HM_BACKUP=0; "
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
            if (line.startsWith("HM_PROP=")) {
                st.propOn = "1".equals(line.substring(8).trim());
            } else if (line.startsWith("HM_MODULE=")) {
                st.moduleInstalled = "1".equals(line.substring(10).trim());
            } else if (line.startsWith("HM_DISABLE=")) {
                st.disabled = "1".equals(line.substring(11).trim());
            } else if (line.startsWith("HM_PENDING=")) {
                st.pending = "1".equals(line.substring(11).trim());
            } else if (line.startsWith("HM_BACKUP=")) {
                st.backup = "1".equals(line.substring(10).trim());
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

    /**
     * 一键安装 / 更新补丁：写原厂备份、生成并写入模块目录。成功后仍需重启手机才生效。
     *
     * <p>如果当前已经挂着补丁（{@code persist.hypermotion.sf=1}），读到的是补丁版 SF，不是原厂：
     * 这时用上次安装留下的原厂备份（并核对系统指纹与 stock.sha256）来重打；备份缺失或指纹
     * 不一致就拒绝，要求先卸载并重启回到原厂。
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

        byte[] stock;
        boolean fromBackup = false;
        if (st.propOn) {
            if (!st.backup) {
                throw new IOException("当前补丁正在运行，但没有找到原厂备份（" + BACKUP + "）。\n"
                        + "请先点「卸载补丁」并重启手机，回到原厂后再点安装。");
            }
            if (progress != null) {
                progress.step("当前补丁在运行：读取上次保存的原厂备份…");
            }
            RootShell.Capture c = RootShell.capture("cat '" + BACKUP + "'", 60L);
            if (!c.ok() || c.out.length == 0) {
                throw new IOException("读取原厂备份失败：" + c.error());
            }
            RootShell.Result fp = RootShell.run("cat '" + BACKUP_FP + "' 2>/dev/null",
                    RootShell.SU_PATHS, 10L);
            String backFp = fp.ok() ? fp.output.trim() : "";
            if (fingerprint.length() > 0 && backFp.length() > 0 && !fingerprint.equals(backFp)) {
                throw new IOException("系统版本已经变化，旧的原厂备份不再可靠。\n"
                        + "备份时：" + backFp + "\n当前：" + fingerprint
                        + "\n请先卸载补丁并重启手机，再重新安装。");
            }
            String stockSha = ShaderPatch.sha256(c.out);
            RootShell.Result old = RootShell.run("cat '" + MODULE + "/stock.sha256' 2>/dev/null",
                    RootShell.SU_PATHS, 10L);
            String oldStock = old.ok() ? old.output.trim() : "";
            if (oldStock.length() > 0 && !oldStock.equals(stockSha)) {
                throw new IOException("原厂备份与已安装模块记录的哈希不一致。\n"
                        + "备份：" + stockSha + "\n模块：" + oldStock
                        + "\n请先卸载补丁并重启手机，再重新安装。");
            }
            stock = c.out;
            fromBackup = true;
        } else {
            if (progress != null) {
                progress.step("读取本机原厂 SurfaceFlinger（约几 MB）…");
            }
            RootShell.Capture c = RootShell.capture("cat /system/bin/surfaceflinger", 60L);
            if (!c.ok() || c.out.length == 0) {
                throw new IOException("读取 /system/bin/surfaceflinger 失败：" + c.error());
            }
            stock = c.out;
        }

        if (progress != null) {
            progress.step("在内存里找着色器并替换…");
        }
        String sksl = assetText(ctx, "sf_genie.sksl");
        ShaderPatch.Result pr = ShaderPatch.patch(stock, sksl);
        if (!pr.ok) {
            String msg = pr.error;
            if (!st.propOn && msg.contains("找不到拉伸着色器")) {
                msg += "\n如果刚才卸载过补丁但还没重启，系统里仍挂着上一份补丁版：请先重启一次再安装。";
            }
            throw new IOException(msg);
        }
        byte[][] scriptBytes = new byte[SCRIPTS.length][];
        for (int i = 0; i < SCRIPTS.length; i++) {
            scriptBytes[i] = assetBytes(ctx, "sf_module/" + SCRIPTS[i]);
        }

        if (progress != null) {
            progress.step("保存原厂备份到 /data/adb/hypermotion_sf/…");
        }
        runOrThrow("mkdir -p '" + DATA + "'", "创建数据目录");
        writeFileOrThrow(BACKUP, stock, "600");
        writeFileOrThrow(BACKUP_FP, (fingerprint + "\n").getBytes(StandardCharsets.UTF_8), "600");
        RootShell.Result backCheck = RootShell.run(
                "sha256sum '" + BACKUP + "' 2>/dev/null", RootShell.SU_PATHS, 15L);
        if (!backCheck.ok() || !backCheck.output.contains(pr.stockSha256)) {
            throw new IOException("原厂备份写入后校验失败（" + BACKUP + "），已中止，未改动系统现有补丁。");
        }

        if (progress != null) {
            progress.step("写入 root 模块（替换 SurfaceFlinger）…");
        }
        String moduleProp = "id=" + ID + "\n"
                + "name=HyperMotion 变形着色器\n"
                + "version=" + BuildInfo.VERSION + "\n"
                + "versionCode=" + BuildInfo.CODE + "\n"
                + "author=MogroWang\n"
                + "description=为 HyperMotion 的窗口变形（genie）替换 SurfaceFlinger 的拉伸着色器。按本机固件生成，校验失败则保持原厂。\n";
        Pref pack = new Pref();
        pack.prop = moduleProp.getBytes(StandardCharsets.UTF_8);
        pack.stockSha = (pr.stockSha256 + "\n").getBytes(StandardCharsets.UTF_8);
        pack.patchedSha = (pr.patchedSha256 + "\n").getBytes(StandardCharsets.UTF_8);
        pack.sf = pr.patched;
        pack.scripts = scriptBytes;

        runOrThrow("setprop " + PROP + " 0; "
                + "rm -rf '" + MODULE + "' '" + UPDATE + "'; "
                + "rm -f '" + DISABLE + "' '" + PENDING + "'; "
                + "mkdir -p '" + MODULE + "'", "准备模块目录");
        try {
            writeFileOrThrow(MODULE + "/module.prop", pack.prop, "644");
            writeFileOrThrow(MODULE + "/stock.sha256", pack.stockSha, "644");
            writeFileOrThrow(MODULE + "/patched.sha256", pack.patchedSha, "644");
            writeFileOrThrow(MODULE + "/surfaceflinger", pack.sf, "755");
            for (int i = 0; i < SCRIPTS.length; i++) {
                writeFileOrThrow(MODULE + "/" + SCRIPTS[i], scriptBytes[i], "755");
            }
            runOrThrow("chcon -R u:object_r:ksu_file:s0 '" + MODULE + "' 2>/dev/null || true",
                    "设置模块 SELinux 上下文");
            String verify = "cd '" + MODULE + "' && "
                    + "[ \"$(sha256sum surfaceflinger | cut -d' ' -f1)\" = '"
                    + pr.patchedSha256 + "' ] && echo HM_OK_PATCH || echo HM_BAD_PATCH; "
                    + "[ \"$(cat stock.sha256)\" = '" + pr.stockSha256
                    + "' ] && echo HM_OK_STOCK || echo HM_BAD_STOCK; "
                    + "[ -x post-fs-data.sh ] && echo HM_OK_SCRIPT || echo HM_BAD_SCRIPT; "
                    + "[ -f module.prop ] && echo HM_OK_PROP || echo HM_BAD_PROP";
            RootShell.Result v = RootShell.run(verify, RootShell.SU_PATHS, 20L);
            String o = v.ok() ? v.output : "";
            if (!o.contains("HM_OK_PATCH") || !o.contains("HM_OK_STOCK")
                    || !o.contains("HM_OK_SCRIPT") || !o.contains("HM_OK_PROP")) {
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
        out.stockSha256 = pr.stockSha256;
        out.patchedSha256 = pr.patchedSha256;
        out.fromBackup = fromBackup;
        out.offset = pr.offset;
        out.capacity = pr.capacity;
        out.shaderBytes = pr.replacementLength;
        return out;
    }

    /**
     * 卸载补丁：关闭属性、写 disable、删除模块目录，保留原厂备份。
     * 重启后不再挂载补丁版 SurfaceFlinger，系统回到原厂；不修改系统分区。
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
                + "rm -f '" + PENDING + "'; rm -rf '" + MODULE + "' '" + UPDATE + "'; sync",
                "卸载模块");
        RootShell.Result v = RootShell.run("if [ ! -e '" + MODULE + "' ] && [ ! -e '"
                + UPDATE + "' ] && [ \"$(getprop " + PROP + ")\" = \"0\" ]; then echo HM_OK; "
                + "else echo HM_BAD; fi", RootShell.SU_PATHS, 20L);
        if (!v.ok() || !v.output.contains("HM_OK")) {
            throw new IOException("卸载校验失败（" + (v.ok() ? v.output : v.message())
                    + "）。可能仍有模块文件残留，请重启后重试。");
        }
    }

    private static final class Pref {
        byte[] prop;
        byte[] stockSha;
        byte[] patchedSha;
        byte[] sf;
        byte[][] scripts;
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
                data, 90L);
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
