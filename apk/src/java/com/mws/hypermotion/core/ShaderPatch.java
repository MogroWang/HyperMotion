package com.mws.hypermotion.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 把 genie 着色器换进本机 SurfaceFlinger 二进制 —— 与 {@code ksu-hypermotion/tools/sf_patch.py}
 * 同一套机械规则，只是搬进 APK 里，让设置页能一键装（需要 root）。
 *
 * <p>规则必须和 Python 工具逐条一致，否则「电脑上能打的固件、手机上打不了」会变成新的谜：
 *
 * <ul>
 *   <li>按 NUL 找候选段：长度 200..65536，且同时含有 {@link #ANCHORS} 三个 uniform 名；</li>
 *   <li>候选必须唯一 —— 找不到、不止一处、或新着色器比原字符串长，一律失败、一个字节不写；</li>
 *   <li>新着色器去掉行注释并折叠空白（SkSL 不认块注释），放得下就原地覆盖，余下用 NUL 填满。</li>
 * </ul>
 *
 * <p>纯 Java、零 Android 依赖，主机断言（tools/HostTest.java）直接跑 {@link #patch}。
 */
public final class ShaderPatch {

    /** 原厂拉伸着色器一定同时含有这几个名字；少一个就不是要找的那段。 */
    public static final String[] ANCHORS = {
            "uMaxStretchIntensity", "uOverscrollX", "uDistanceStretchedX",
    };

    /** 我们的着色器里必须用到的 uniform（换进去之后 SF 才会绑定）。 */
    public static final String[] REQUIRED_UNIFORMS = {
            "uContentTexture", "uScrollX", "uScrollY", "uInterpolationStrength",
            "uMaxStretchIntensity", "uInverseDistanceStretchedY",
            "uDistanceStretchedX",
            "uDistanceStretchedY",
            "uOverscrollX",
            "uOverscrollY",
            "uDistDiffX",
            "uDistDiffY",
            "uStretchAffectedDistX",
            "uStretchAffectedDistY",
            "uInverseDistanceStretchedX",
            "viewportWidth",
            "viewportHeight",
    };

    private static final int MIN_CHUNK = 200;
    private static final int MAX_CHUNK = 65536;

    private ShaderPatch() {
    }

    /** 一段 NUL 分隔的候选字符串（[start, end) 不含结尾 NUL）。 */
    public static final class Range {
        public final int start;
        public final int end;

        Range(int start, int end) {
            this.start = start;
            this.end = end;
        }

        public int length() {
            return end - start;
        }
    }

    /** 一次打补丁的结果。失败时 {@link #error} 是能直接展示的中文原因。 */
    public static final class Result {
        public final boolean ok;
        public final String error;
        public final byte[] patched;
        public final String stockSha256;
        public final String patchedSha256;
        public final int offset;
        public final int capacity;
        public final int replacementLength;

        private Result(boolean ok, String error, byte[] patched, String stockSha256,
                       String patchedSha256, int offset, int capacity, int replacementLength) {
            this.ok = ok;
            this.error = error == null ? "" : error;
            this.patched = patched;
            this.stockSha256 = stockSha256 == null ? "" : stockSha256;
            this.patchedSha256 = patchedSha256 == null ? "" : patchedSha256;
            this.offset = offset;
            this.capacity = capacity;
            this.replacementLength = replacementLength;
        }

        private static Result fail(String msg) {
            return new Result(false, msg, null, "", "", 0, 0, 0);
        }
    }

    /** 去掉行注释、折叠空白。SkSL 不认块注释，所以只处理 {@code //}。 */
    public static String minify(String sksl) {
        if (sksl == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String raw : sksl.split("\n", -1)) {
            String line = raw;
            int cut = line.indexOf("//");
            if (cut >= 0) {
                line = line.substring(0, cut);
            }
            line = line.trim();
            if (line.length() > 0) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    /** 缺少的必需 uniform（已去掉注释后检查）。 */
    public static String missingUniforms(String sksl) {
        StringBuilder b = new StringBuilder();
        if (sksl == null) return "uContentTexture";
        for (String u : REQUIRED_UNIFORMS) {
            String type = u.equals("uContentTexture") ? "shader" : "float";
            if (!sksl.contains("uniform " + type + " " + u + ";")) {
                if (b.length() > 0) b.append(", ");
                b.append(u);
            }
        }
        return b.toString();
    }

    /** 在二进制里找 NUL 分隔、同时含全部 anchor 的候选段。 */
    public static List<Range> findCandidates(byte[] blob) {
        List<Range> out = new ArrayList<Range>();
        if (blob == null || blob.length == 0) {
            return out;
        }
        byte[][] anchors = new byte[ANCHORS.length][];
        for (int k = 0; k < ANCHORS.length; k++) {
            anchors[k] = ANCHORS[k].getBytes(StandardCharsets.UTF_8);
        }
        int n = blob.length;
        int i = 0;
        while (i < n) {
            if (blob[i] == 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < n && blob[j] != 0) {
                j++;
            }
            int len = j - i;
            if (len >= MIN_CHUNK && len <= MAX_CHUNK) {
                boolean all = true;
                for (byte[] a : anchors) {
                    if (!contains(blob, i, j, a)) {
                        all = false;
                        break;
                    }
                }
                if (all) {
                    out.add(new Range(i, j));
                }
            }
            i = j + 1;
        }
        return out;
    }

    private static boolean contains(byte[] hay, int from, int to, byte[] needle) {
        if (needle.length == 0 || to - from < needle.length) {
            return false;
        }
        int last = to - needle.length;
        outer:
        for (int i = from; i <= last; i++) {
            for (int k = 0; k < needle.length; k++) {
                if (hay[i + k] != needle[k]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * 打补丁：找段 → 检查长度 → 原地替换 → NUL 填尾 → 算 SHA-256。
     *
     * @param stock 原厂 SurfaceFlinger 二进制内容
     * @param sksl  要换进去的着色器源码
     */
    public static Result patch(byte[] stock, String sksl) {
        if (stock == null || stock.length == 0) {
            return Result.fail("原厂 SurfaceFlinger 为空，读不到就不能打补丁");
        }
        if (sksl == null || sksl.trim().length() == 0) {
            return Result.fail("着色器资源为空（APK 打包不完整）");
        }
        String newText = minify(sksl);
        String missing = missingUniforms(newText);
        if (missing.length() > 0) {
            return Result.fail("着色器缺少必需的 uniform：" + missing);
        }
        List<Range> hits = findCandidates(stock);
        if (hits.isEmpty()) {
            return Result.fail("在原厂二进制里找不到拉伸着色器（anchor："
                    + ANCHORS[0] + ", " + ANCHORS[1] + ", " + ANCHORS[2] + "）。\n"
                    + "  · 这份文件可能已经是补丁版，或者不是表面合成器二进制\n"
                    + "  · 也可能这份固件的着色器在 librenderengine.so 里，或改了名字");
        }
        if (hits.size() > 1) {
            return Result.fail("找到 " + hits.size() + " 处候选，不知道该换哪一个（拒绝猜）");
        }
        Range r = hits.get(0);
        int capacity = r.length();
        byte[] replacement = newText.getBytes(StandardCharsets.UTF_8);
        if (replacement.length > capacity) {
            return Result.fail("新着色器比原字符串长 " + (replacement.length - capacity)
                    + " 字节，放不下。\n"
                    + "  字符串是编进只读段的，不能就地加长；需要精简着色器，"
                    + "或改用把文本搬到零填充区并修正指令引用的做法。");
        }
        String original = new String(stock, r.start, capacity, StandardCharsets.UTF_8);
        if (r.end == stock.length || !missingUniforms(minify(original)).isEmpty()
                || !original.contains("main(") || original.contains("unpackRow(")
                || original.contains("12345.0")) {
            return Result.fail("不是支持的原厂拉伸着色器，可能已有补丁。请先恢复原厂并重启。");
        }
        byte[] patched = Arrays.copyOf(stock, stock.length);
        System.arraycopy(replacement, 0, patched, r.start, replacement.length);
        Arrays.fill(patched, r.start + replacement.length, r.end, (byte) 0);
        return new Result(true, "", patched, sha256(stock), sha256(patched),
                r.start, capacity, replacement.length);
    }

    /** 小写十六进制 SHA-256。 */
    public static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data == null ? new byte[0] : data);
            char[] hex = "0123456789abcdef".toCharArray();
            char[] out = new char[d.length * 2];
            for (int i = 0; i < d.length; i++) {
                int v = d[i] & 0xff;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0f];
            }
            return new String(out);
        } catch (Throwable t) {
            return "";
        }
    }
}
