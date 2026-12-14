package com.mws.hypermotion.ui;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import com.mws.hypermotion.core.ReleaseVersion;
import com.mws.hypermotion.rt.HLog;
import com.mws.hypermotion.rt.Prefs;

/**
 * 从 GitHub Release 读版本列表、下载 APK。
 *
 * <p>仓库固定为 {@code MogroWang/HyperMotion}：模块的更新源就是它自己的发行页，不引入别的服务。
 * 只用 {@code HttpURLConnection} 与 {@code org.json}（都在系统里），没有第三方依赖。
 *
 * <p><b>gh-proxy</b>：国内直连 {@code github.com/releases/download/...} 经常超时。打开代理后
 * 只在<b>下载 APK</b> 时给 URL 加一个前缀（默认 {@code https://gh-proxy.com/}），API 查询仍然
 * 直连 —— 代理只镜像文件，不代理 API，这样版本列表不会因为代理的缓存而过期。
 */
public final class UpdateChecker {

    public static final String REPO = "MogroWang/HyperMotion";
    public static final String API = "https://api.github.com/repos/" + REPO + "/releases";
    public static final String DEFAULT_PROXY = "https://gh-proxy.com/";
    /** 预置的几个镜像，第一个是默认值。 */
    public static final String[] PROXIES = {
            "https://gh-proxy.com/",
            "https://ghfast.top/",
            "https://gh-proxy.net/",
    };

    /** 一条发行版。 */
    public static final class Release {
        public final String tag;
        public final String name;
        public final String body;
        public final boolean prerelease;
        public final boolean draft;
        public final String publishedAt;
        public final String apkUrl;
        public final long sizeBytes;
        public final ReleaseVersion version;

        Release(String tag, String name, String body, boolean prerelease, boolean draft,
                String publishedAt, String apkUrl, long sizeBytes) {
            this.tag = tag;
            this.name = name;
            this.body = body;
            this.prerelease = prerelease;
            this.draft = draft;
            this.publishedAt = publishedAt;
            this.apkUrl = apkUrl;
            this.sizeBytes = sizeBytes;
            this.version = ReleaseVersion.parse(tag);
        }

        /** 「1.0.0-beta.1」或 tag 本身。 */
        public String versionName() {
            return version != null ? version.name() : tag;
        }

        public String stage() {
            return prerelease ? "预发布" : "正式版";
        }

        /** 2026-12-14 这样的日期。 */
        public String date() {
            if (publishedAt == null || publishedAt.length() < 10) {
                return "";
            }
            return publishedAt.substring(0, 10);
        }

        public String size() {
            if (sizeBytes <= 0) {
                return "";
            }
            return String.format(java.util.Locale.US, "%.1f MB", sizeBytes / 1048576.0);
        }
    }

    /** 一次查询的结果：列表 + 一句话（失败时是原因）。 */
    public static final class Result {
        public final List<Release> releases;
        public final String error;

        Result(List<Release> releases, String error) {
            this.releases = releases;
            this.error = error;
        }

        public boolean ok() {
            return error == null;
        }
    }

    private UpdateChecker() {
    }

    /** 读发行版列表（新→旧）。网络操作，别在主线程调用。 */
    public static Result fetch() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(API + "?per_page=30").openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(15000);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "HyperMotion-Android");
            int code = c.getResponseCode();
            if (code == 403) {
                return new Result(null, "GitHub 限流了（403），过一会儿再试");
            }
            if (code != 200) {
                return new Result(null, "GitHub 返回 HTTP " + code);
            }
            String json = read(c.getInputStream());
            JSONArray arr = new JSONArray(json);
            List<Release> out = new ArrayList<Release>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String tag = o.optString("tag_name", "");
                if (tag.length() == 0) {
                    continue;
                }
                String apk = null;
                long size = 0;
                JSONArray assets = o.optJSONArray("assets");
                if (assets != null) {
                    for (int j = 0; j < assets.length(); j++) {
                        JSONObject a = assets.getJSONObject(j);
                        String n = a.optString("name", "");
                        if (n.toLowerCase(java.util.Locale.US).endsWith(".apk")) {
                            apk = a.optString("browser_download_url", null);
                            size = a.optLong("size", 0);
                            break;
                        }
                    }
                }
                out.add(new Release(tag, o.optString("name", tag), o.optString("body", ""),
                        o.optBoolean("prerelease", false), o.optBoolean("draft", false),
                        o.optString("published_at", ""), apk, size));
            }
            // 不显示草稿；按版本号从新到旧。
            List<Release> visible = new ArrayList<Release>();
            for (Release r : out) {
                if (!r.draft) {
                    visible.add(r);
                }
            }
            java.util.Collections.sort(visible, new java.util.Comparator<Release>() {
                public int compare(Release a, Release b) {
                    if (a.version == null || b.version == null) {
                        return a.tag.compareTo(b.tag);
                    }
                    return b.version.compareTo(a.version);
                }
            });
            return new Result(visible, null);
        } catch (Throwable t) {
            HLog.w("检查更新失败：" + t);
            return new Result(null, "网络错误：" + brief(t));
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 当前安装版本的 {@link ReleaseVersion}（读不出来返回 null）。 */
    public static ReleaseVersion current(Context c) {
        try {
            return ReleaseVersion.parse(
                    c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 代理开关与地址。 */
    public static boolean proxyOn(SharedPreferences sp) {
        return sp.getBoolean(Prefs.K_GH_PROXY, true);
    }

    public static String proxyPrefix(SharedPreferences sp) {
        String p = sp.getString(Prefs.K_GH_PROXY_URL, DEFAULT_PROXY);
        if (p == null || p.length() == 0) {
            p = DEFAULT_PROXY;
        }
        if (!p.endsWith("/")) {
            p = p + "/";
        }
        return p;
    }

    /** 下载用的地址：开了代理就加前缀。 */
    public static String downloadUrl(String raw, SharedPreferences sp) {
        if (raw == null || !proxyOn(sp)) {
            return raw;
        }
        return proxyPrefix(sp) + raw;
    }

    /**
     * 下载 APK 到 {@code dir}，文件名取 {@code HyperMotion-<tag>.apk}。
     *
     * @param progress 0..1；-1 表示大小未知
     */
    public static File download(Context c, Release r, SharedPreferences sp, Progress progress)
            throws Exception {
        if (r.apkUrl == null) {
            throw new IllegalStateException("这一版没有 APK 资产");
        }
        File dir = new File(c.getCacheDir(), "update");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("建不了下载目录");
        }
        String safe = r.tag.replaceAll("[^A-Za-z0-9._-]", "_");
        File out = new File(dir, "HyperMotion-" + safe + ".apk");
        File part = new File(dir, out.getName() + ".part");
        HttpURLConnection conn = null;
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            conn = (HttpURLConnection) new URL(downloadUrl(r.apkUrl, sp)).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "HyperMotion-Android");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("下载失败：HTTP " + code);
            }
            long total = conn.getContentLength();
            in = new BufferedInputStream(conn.getInputStream(), 32 * 1024);
            fos = new FileOutputStream(part);
            byte[] buf = new byte[32 * 1024];
            long got = 0;
            int n;
            long last = 0;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                got += n;
                if (progress != null && (got - last > 256 * 1024 || got == total)) {
                    last = got;
                    progress.onProgress(total > 0 ? (float) got / total : -1f);
                }
            }
            fos.flush();
            fos.close();
            fos = null;
            if (out.exists() && !out.delete()) {
                // 旧文件删不掉就直接覆盖，下面的 rename 会失败 —— 先以为覆盖成功。
                HLog.w("旧安装包删不掉：" + out);
            }
            if (!part.renameTo(out)) {
                throw new IllegalStateException("下载完成但无法改名");
            }
            return out;
        } finally {
            close(in);
            close(fos);
            if (conn != null) {
                conn.disconnect();
            }
            if (part.exists()) {
                part.delete();
            }
        }
    }

    public interface Progress {
        void onProgress(float fraction);
    }

    private static void close(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            b.write(buf, 0, n);
            if (b.size() > 4 * 1024 * 1024) {
                break;
            }
        }
        return new String(b.toByteArray(), "UTF-8");
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : "：" + m);
    }
}
