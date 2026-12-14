package com.mws.hypermotion.core;

/**
 * 发行版版本号：{@code x.y.z} 或 {@code x.y.z-beta.N}。
 *
 * <p>「检查更新」不能只比字符串：{@code 1.0.10} 按字典序小于 {@code 1.0.9}，而
 * {@code 1.0.0-beta.2} 必须排在 {@code 1.0.0} 之前。这里把三段数字与 beta 序号分开，
 * 正式版的 beta 记为 0：
 *
 * <pre>
 *   1.0.0-beta.1 &lt; 1.0.0-beta.2 &lt; 1.0.0 &lt; 1.0.1
 * </pre>
 *
 * <p>纯 Java，可在主机上断言（tools/HostTest.java）。
 */
public final class ReleaseVersion implements Comparable<ReleaseVersion> {

    public final int major;
    public final int minor;
    public final int patch;
    /** 0 表示正式版；1..49 是 beta 序号。 */
    public final int beta;

    private final String text;

    private ReleaseVersion(int major, int minor, int patch, int beta, String text) {
        this.major = major;
        this.minor = minor;
        this.patch = patch;
        this.beta = beta;
        this.text = text;
    }

    /** 解析；认不出来返回 null（不要抛：调用方读的是网络内容）。 */
    public static ReleaseVersion parse(String s) {
        if (s == null) {
            return null;
        }
        String v = s.trim();
        while (v.startsWith("v") || v.startsWith("V")) {
            v = v.substring(1);
        }
        if (v.length() == 0 || v.length() > 40) {
            return null;
        }
        int dash = v.indexOf('-');
        String core = dash < 0 ? v : v.substring(0, dash);
        String pre = dash < 0 ? "" : v.substring(dash + 1);
        String[] p = core.split("\\.");
        if (p.length != 3) {
            return null;
        }
        int major;
        int minor;
        int patch;
        try {
            major = Integer.parseInt(p[0]);
            minor = Integer.parseInt(p[1]);
            patch = Integer.parseInt(p[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (major < 0 || minor < 0 || patch < 0) {
            return null;
        }
        int beta = 0;
        if (pre.length() > 0) {
            // 只认 beta.N。别的后缀（rc、alpha）按 beta.0 处理：排在正式版之前，
            // 具体序号不参与比较 —— 我们自己的版本号只会是 beta。
            beta = 1;
            int dot = pre.indexOf('.');
            if (pre.startsWith("beta") && dot > 0) {
                try {
                    beta = Integer.parseInt(pre.substring(dot + 1));
                } catch (NumberFormatException e) {
                    return null;
                }
                if (beta < 1) {
                    beta = 1;
                }
            }
        }
        return new ReleaseVersion(major, minor, patch, beta, v);
    }

    public boolean isPrerelease() {
        return beta > 0;
    }

    /** 「预发布」/「正式版」。 */
    public String stage() {
        return isPrerelease() ? "预发布" : "正式版";
    }

    /** 用于显示：原样（不含 v 前缀）。 */
    public String name() {
        return text;
    }

    @Override
    public int compareTo(ReleaseVersion o) {
        if (o == null) {
            return 1;
        }
        if (major != o.major) {
            return major < o.major ? -1 : 1;
        }
        if (minor != o.minor) {
            return minor < o.minor ? -1 : 1;
        }
        if (patch != o.patch) {
            return patch < o.patch ? -1 : 1;
        }
        // 0 是正式版，要排在所有 beta 之后 —— 直接把 0 当序号比较会得到相反的次序。
        int a = beta == 0 ? Integer.MAX_VALUE : beta;
        int b = o.beta == 0 ? Integer.MAX_VALUE : o.beta;
        return Integer.compare(a, b);
    }

    /** 本版本是否比 {@code current} 新。current 读不出来时一律认为有更新（不拦住用户）。 */
    public boolean isNewerThan(ReleaseVersion current) {
        return current == null || compareTo(current) > 0;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ReleaseVersion && compareTo((ReleaseVersion) o) == 0;
    }

    @Override
    public int hashCode() {
        return major * 1_000_000 + minor * 10_000 + patch * 100 + beta;
    }

    @Override
    public String toString() {
        return text;
    }
}
