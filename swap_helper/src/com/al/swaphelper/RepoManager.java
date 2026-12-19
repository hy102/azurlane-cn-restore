package com.al.swaphelper;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class RepoManager {
    public static final String INDEX_URL =
            "https://raw.githubusercontent.com/hy102/azurlane-cn-restore/main/releases/index.json";
    public static final String JMBQ_340_URL =
            "https://github.com/JMBQ01/azurlan/releases/download/3.4.0/MOD_MENU_3.4.0.zip";
    public static final String JMBQ_340_SHA256 =
            "918fc6871af98b71bc0b9bd30cdd100ca6402fd979416540ffcfa2a71ce12fb7";
    public static final long JMBQ_340_SIZE = 2158534L;

    public static final String[] BUILTIN_MIRRORS = new String[]{
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "https://mirror.ghproxy.com/",
            "" // direct GitHub fallback
    };

    public interface ProgressListener {
        void onProgress(long downloaded, long total, String status);
    }

    public static final class AssetMeta {
        public final String url;
        public final long size;
        public final String sha256;
        public AssetMeta(String url, long size, String sha256) {
            this.url = url;
            this.size = size;
            this.sha256 = sha256;
        }
    }

    public static final class PackInfo {
        public final String tag;
        public final String gameVersion;
        public final String date;
        public final String notes;
        public final int overlayCount;
        public final AssetMeta overlayAsset;
        public final AssetMeta patchAsset;

        public PackInfo(String tag, String gameVersion, String date, String notes,
                        int overlayCount, AssetMeta overlayAsset, AssetMeta patchAsset) {
            this.tag = tag;
            this.gameVersion = gameVersion;
            this.date = date;
            this.notes = notes;
            this.overlayCount = overlayCount;
            this.overlayAsset = overlayAsset;
            this.patchAsset = patchAsset;
        }
    }

    public static final class HelperReleaseInfo {
        public final String version;
        public final int versionCode;
        public final String date;
        public final String notes;
        public final AssetMeta apk;

        public HelperReleaseInfo(String version, int versionCode, String date, String notes, AssetMeta apk) {
            this.version = version;
            this.versionCode = versionCode;
            this.date = date;
            this.notes = notes;
            this.apk = apk;
        }
    }

    public static final class IndexResult {
        public final List<PackInfo> packs;
        public final HelperReleaseInfo helper;
        public IndexResult(List<PackInfo> packs, HelperReleaseInfo helper) {
            this.packs = packs;
            this.helper = helper;
        }
    }

    private final Context ctx;
    private volatile String customMirrorPrefix = "";

    public RepoManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public void setCustomMirrorPrefix(String prefix) {
        if (prefix == null) prefix = "";
        prefix = prefix.trim();
        if (!prefix.isEmpty() && !prefix.endsWith("/")) prefix += "/";
        this.customMirrorPrefix = prefix;
    }

    public String getCustomMirrorPrefix() {
        return customMirrorPrefix;
    }

    private List<String> buildCandidateUrls(String rawUrl) {
        List<String> list = new ArrayList<>();
        if (!customMirrorPrefix.isEmpty()) {
            list.add(customMirrorPrefix + rawUrl);
        }
        for (String m : BUILTIN_MIRRORS) {
            String u = m.isEmpty() ? rawUrl : (m + rawUrl);
            if (!list.contains(u)) list.add(u);
        }
        return list;
    }

    public IndexResult fetchIndex() throws Exception {
        Exception lastErr = null;
        String jsonStr = null;
        for (String u : buildCandidateUrls(INDEX_URL)) {
            try {
                jsonStr = httpGetString(u, 12000);
                if (jsonStr != null && jsonStr.trim().startsWith("{")) break;
            } catch (Exception e) {
                lastErr = e;
            }
        }
        if (jsonStr == null) {
            throw new Exception("无法拉取仓库版本索引（请检查网络或配置镜像）：" + (lastErr != null ? lastErr.getMessage() : "unknown"));
        }
        JSONObject root = new JSONObject(jsonStr);
        JSONArray arr = root.optJSONArray("packs");
        List<PackInfo> out = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                JSONObject assets = o.optJSONObject("assets");
                AssetMeta ov = parseAsset(assets != null ? assets.optJSONObject("overlay.zip") : null);
                AssetMeta pa = parseAsset(assets != null ? assets.optJSONObject("patch.zip") : null);
                out.add(new PackInfo(
                        o.optString("tag"),
                        o.optString("game_version"),
                        o.optString("date"),
                        o.optString("notes"),
                        o.optInt("overlay_count", 0),
                        ov,
                        pa
                ));
            }
        }
        HelperReleaseInfo helperInfo = null;
        JSONObject ho = root.optJSONObject("helper");
        if (ho != null) {
            AssetMeta apkMeta = parseAsset(ho.optJSONObject("apk"));
            if (apkMeta != null) {
                helperInfo = new HelperReleaseInfo(
                        ho.optString("version", ""),
                        ho.optInt("version_code", 0),
                        ho.optString("date", ""),
                        ho.optString("notes", ""),
                        apkMeta
                );
            }
        }
        return new IndexResult(out, helperInfo);
    }

    public File ensureHelperApkDownloaded(HelperReleaseInfo info, ProgressListener cb) throws Exception {
        if (info == null || info.apk == null) throw new IllegalArgumentException("助手更新信息缺失");
        String fname = "SwapHelper_v" + info.version + ".apk";
        return ensureAssetDownloaded("helper_updates", fname, info.apk, cb);
    }

    private static AssetMeta parseAsset(JSONObject o) {
        if (o == null) return null;
        String u = o.optString("url", "");
        if (u.isEmpty()) return null;
        return new AssetMeta(u, o.optLong("size", 0), o.optString("sha256", ""));
    }

    public File getPacksRootDir() {
        File base = ctx.getExternalFilesDir("packs");
        if (base == null) base = new File(ctx.getFilesDir(), "packs");
        if (!base.exists()) base.mkdirs();
        return base;
    }

    public File getCachedAsset(String tag, String fileName) {
        return new File(new File(getPacksRootDir(), tag), fileName);
    }

    public boolean isAssetCachedAndValid(String tag, String fileName, AssetMeta meta) {
        if (meta == null) return false;
        File f = getCachedAsset(tag, fileName);
        if (!f.exists() || !f.isFile()) return false;
        if (meta.size > 0 && f.length() != meta.size) return false;
        try {
            return meta.sha256 == null || meta.sha256.isEmpty() || IoUtils.sha256File(f).equalsIgnoreCase(meta.sha256);
        } catch (Exception e) {
            return false;
        }
    }

    public File ensureAssetDownloaded(String tag, String fileName, AssetMeta meta, ProgressListener cb) throws Exception {
        if (meta == null || meta.url == null || meta.url.isEmpty()) {
            throw new IllegalArgumentException("资产元数据缺失：" + fileName);
        }
        File target = getCachedAsset(tag, fileName);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();

        if (isAssetCachedAndValid(tag, fileName, meta)) {
            if (cb != null) cb.onProgress(target.length(), target.length(), "命中本地缓存：" + fileName);
            return target;
        }

        File part = new File(parent, fileName + ".part");
        downloadWithMirrors(meta.url, part, meta.size, cb);

        if (meta.sha256 != null && !meta.sha256.isEmpty()) {
            if (cb != null) cb.onProgress(part.length(), part.length(), "正在校验 SHA-256...");
            String actual = IoUtils.sha256File(part);
            if (!actual.equalsIgnoreCase(meta.sha256)) {
                part.delete();
                throw new Exception(fileName + " SHA-256 校验失败（期望 " + meta.sha256.substring(0, 12) + "，实际 " + actual.substring(0, 12) + "）");
            }
        }
        if (target.exists()) target.delete();
        if (!part.renameTo(target)) {
            throw new Exception("保存缓存文件失败：" + target.getAbsolutePath());
        }
        return target;
    }

    public File ensureJmbq340Downloaded(ProgressListener cb) throws Exception {
        AssetMeta meta = new AssetMeta(JMBQ_340_URL, JMBQ_340_SIZE, JMBQ_340_SHA256);
        return ensureAssetDownloaded("jmbq_upstream", "MOD_MENU_3.4.0.zip", meta, cb);
    }

    private void downloadWithMirrors(String rawUrl, File partFile, long expectedSize, ProgressListener cb) throws Exception {
        Exception lastErr = null;
        for (String url : buildCandidateUrls(rawUrl)) {
            try {
                if (cb != null) cb.onProgress(0, expectedSize, "连接节点：" + shortenUrl(url));
                downloadResumable(url, partFile, expectedSize, cb);
                return;
            } catch (Exception e) {
                lastErr = e;
            }
        }
        throw new Exception("所有下载节点均失败：" + (lastErr != null ? lastErr.getMessage() : "unknown"));
    }

    private void downloadResumable(String urlStr, File partFile, long expectedSize, ProgressListener cb) throws Exception {
        long existing = partFile.exists() ? partFile.length() : 0;
        if (expectedSize > 0 && existing > expectedSize) {
            partFile.delete();
            existing = 0;
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "AzurLaneSwapHelper/2.0");
        if (existing > 0) {
            conn.setRequestProperty("Range", "bytes=" + existing + "-");
        }
        int code = conn.getResponseCode();
        boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existing > 0);
        if (code != HttpURLConnection.HTTP_OK && !append) {
            if (code == 416) {
                partFile.delete();
            }
            conn.disconnect();
            throw new Exception("HTTP " + code);
        }
        long contentLen = conn.getContentLengthLong();
        long total = (contentLen > 0) ? (append ? existing + contentLen : contentLen) : expectedSize;
        long done = append ? existing : 0;
        long lastReport = 0;

        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(partFile, append)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (cb != null && (now - lastReport >= 350 || (total > 0 && done >= total))) {
                    lastReport = now;
                    cb.onProgress(done, total, "下载中 " + IoUtils.formatBytes(done) + (total > 0 ? " / " + IoUtils.formatBytes(total) : ""));
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private String httpGetString(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "AzurLaneSwapHelper/2.0");
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) throw new Exception("HTTP " + code);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                IoUtils.copyStream(in, baos, new byte[16 * 1024]);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    private static String shortenUrl(String u) {
        try {
            return new URL(u).getHost();
        } catch (Exception e) {
            return u;
        }
    }
}
