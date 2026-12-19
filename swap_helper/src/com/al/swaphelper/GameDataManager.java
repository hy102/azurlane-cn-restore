package com.al.swaphelper;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class GameDataManager {
    public static final String TARGET_PKG = "com.bilibili.azurlane";
    public static final String BACKUP_DIR_NAME = "com.bilibili.azurlane.al_keep";
    public static final String DEBUG_CERT_SHA256 = "1e08a903aef9c3a721510b64ec764d01d3d094eb954161b62544ea8f187b5953";

    private final Context ctx;
    private final PrivShell shell;

    public GameDataManager(Context ctx, PrivShell shell) {
        this.ctx = ctx.getApplicationContext();
        this.shell = shell;
    }

    public String getTargetPath() { return shell.getEffectiveAndroidDataPath() + "/" + TARGET_PKG; }
    public String getBackupPath() { return shell.getEffectiveAndroidDataPath() + "/" + BACKUP_DIR_NAME; }

    public String getInstalledVersion() {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(TARGET_PKG, 0);
            return pi.versionName + " (code " + pi.versionCode + ")";
        } catch (Exception e) {
            return null;
        }
    }

    public int getTargetAppUid() {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(TARGET_PKG, 0);
            return ai.uid;
        } catch (Exception e) {
            return -1;
        }
    }

    public File getInstalledBaseApk() {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(TARGET_PKG, 0);
            if (ai.sourceDir != null) {
                File f = new File(ai.sourceDir);
                if (f.exists() && f.canRead()) return f;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public String getInstalledSignatureSha256() {
        try {
            PackageManager pm = ctx.getPackageManager();
            Signature[] sigs;
            if (Build.VERSION.SDK_INT >= 28) {
                PackageInfo pi = pm.getPackageInfo(TARGET_PKG, PackageManager.GET_SIGNING_CERTIFICATES);
                sigs = pi.signingInfo != null ? pi.signingInfo.getApkContentsSigners() : null;
            } else {
                @SuppressWarnings("deprecation")
                PackageInfo pi = pm.getPackageInfo(TARGET_PKG, PackageManager.GET_SIGNATURES);
                sigs = pi.signatures;
            }
            if (sigs != null && sigs.length > 0) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                return IoUtils.toHex(md.digest(sigs[0].toByteArray()));
            }
        } catch (Exception ignored) {}
        return null;
    }

    public boolean isInstalledModifiedEdition() {
        String sha = getInstalledSignatureSha256();
        return sha != null && sha.equalsIgnoreCase(DEBUG_CERT_SHA256);
    }

    public boolean fixOwnershipIfRoot(String targetPath, SmaliAssembler.Logger log) {
        if (!shell.hasRoot() && !shell.isShizukuRoot()) return true;
        int uid = getTargetAppUid();
        if (uid <= 0) {
            if (log != null) log.log("无法获取 " + TARGET_PKG + " 的 UID（请确认已安装游戏）。");
            return false;
        }
        String gid = shell.detectTargetGid(targetPath);
        String q = IoUtils.shQuote(targetPath);
        String cmd = "chown -R " + uid + ":" + gid + " " + q + " && chmod -R u+rwX,g+rwX " + q +
                " && (command -v restorecon >/dev/null 2>&1 && restorecon -RF " + q + " || true) && echo OK || echo FAIL";
        String out = shell.runPrivCmd(cmd, 60).trim();
        if (out.endsWith("OK")) {
            if (log != null) log.log("已修正底层目录属主与权限：" + targetPath + " -> " + uid + ":" + gid);
            return true;
        }
        if (log != null) log.log("修正目录属主失败：" + out);
        return false;
    }

    public int countBuiltInOverlayFiles() {
        int c = 0;
        try (InputStream is = ctx.getAssets().open("overlay_manifest.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) c++;
            }
        } catch (Exception ignored) {}
        return c;
    }

    public int stageBuiltInOverlay(File stageDir) throws Exception {
        List<String> relPaths = new ArrayList<>();
        try (InputStream is = ctx.getAssets().open("overlay_manifest.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) relPaths.add(line);
            }
        }
        int count = 0;
        byte[] buf = new byte[128 * 1024];
        for (String rel : relPaths) {
            File outFile = new File(stageDir, rel);
            File parent = outFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (InputStream in = ctx.getAssets().open("overlay/" + rel);
                 OutputStream out = new FileOutputStream(outFile)) {
                IoUtils.copyStream(in, out, buf);
            }
            count++;
        }
        return count;
    }

    public boolean stageBuiltInLocalization(File outLocFile) {
        try (InputStream in = ctx.getAssets().open("localization.txt");
             OutputStream out = new FileOutputStream(outLocFile)) {
            IoUtils.copyStream(in, out, new byte[4096]);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public int stageZipOverlay(File overlayZip, File stageDir, File outLocFile) throws Exception {
        int count = 0;
        byte[] buf = new byte[128 * 1024];
        try (ZipFile zf = new ZipFile(overlayZip)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.equals("overlay_manifest.txt") || name.contains("..")) continue;
                if ((name.equals("localization.txt") || name.endsWith("/localization.txt")) && outLocFile != null) {
                    try (InputStream in = zf.getInputStream(e);
                         OutputStream out = new FileOutputStream(outLocFile)) {
                        IoUtils.copyStream(in, out, buf);
                    }
                    continue;
                }
                if (name.startsWith("AssetBundles/")) name = name.substring("AssetBundles/".length());
                if (name.isEmpty()) continue;
                File outF = new File(stageDir, name);
                File p = outF.getParentFile();
                if (p != null && !p.exists()) p.mkdirs();
                try (InputStream in = zf.getInputStream(e);
                     OutputStream out = new FileOutputStream(outF)) {
                    IoUtils.copyStream(in, out, buf);
                }
                count++;
            }
        }
        return count;
    }

    public int stageCustomOverlayTree(Uri treeUri, File stageDir) throws Exception {
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        byte[] sharedBuf = new byte[128 * 1024];
        int count = copySafTreeRecursive(treeUri, rootDocId, "", stageDir, sharedBuf);
        File maybeAb = new File(stageDir, "AssetBundles");
        if (maybeAb.exists() && maybeAb.isDirectory()) {
            File tmp = new File(stageDir.getParentFile(), "overlay_unwrap_tmp");
            IoUtils.deleteRecursive(tmp);
            if (maybeAb.renameTo(tmp)) {
                IoUtils.deleteRecursive(stageDir);
                if (!tmp.renameTo(stageDir)) {
                    IoUtils.copyDirectory(tmp, stageDir, sharedBuf);
                    IoUtils.deleteRecursive(tmp);
                }
            }
        }
        return count;
    }

    private int copySafTreeRecursive(Uri treeUri, String parentDocId, String relPrefix, File stageDir, byte[] buf) throws Exception {
        int count = 0;
        ContentResolver cr = ctx.getContentResolver();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] proj = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor c = cr.query(childrenUri, proj, null, null, null)) {
            if (c == null) return 0;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (name == null || name.isEmpty() || name.contains("..")) continue;
                String rel = relPrefix.isEmpty() ? name : (relPrefix + "/" + name);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    count += copySafTreeRecursive(treeUri, docId, rel, stageDir, buf);
                } else {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    File outFile = new File(stageDir, rel);
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    try (InputStream in = cr.openInputStream(docUri);
                         OutputStream out = new FileOutputStream(outFile)) {
                        if (in != null) {
                            IoUtils.copyStream(in, out, buf);
                            count++;
                        }
                    }
                }
            }
        }
        return count;
    }

    public String verifyRestoredSummary(String targetPath) {
        boolean hasHashes = shell.pathIsFileNonEmpty(targetPath + "/files/hashes.csv");
        boolean hasVer = shell.pathIsFileNonEmpty(targetPath + "/files/version.txt");
        boolean hasDep = shell.pathIsFileNonEmpty(targetPath + "/files/AssetBundles/dependencies");
        boolean hasLogo = shell.pathIsFileNonEmpty(targetPath + "/files/AssetBundles/clutter/logo");
        return "核验结果：hashes.csv=" + (hasHashes ? "OK" : "缺失!") +
                ", version.txt=" + (hasVer ? "OK" : "缺失!") +
                ", dependencies=" + (hasDep ? "OK" : "缺失!") +
                ", clutter/logo=" + (hasLogo ? "OK" : "未写入") +
                "（注：dependencies_patched 会在启动游戏时按最新官方清单自动动态生成）";
    }

    public String buildDiagnosticReport(String appVersion, boolean storageOk, String recentLog) {
        shell.updateShizukuState();
        StringBuilder r = new StringBuilder();
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        r.append("===== 碧蓝航线换包助手诊断报告 (v").append(appVersion).append(") =====\n");
        r.append("时间: ").append(now).append("\n");
        r.append("设备: ").append(Build.BRAND).append(" ").append(Build.MODEL)
         .append(" | Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        r.append("ABI: ").append(Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown").append("\n");
        r.append("权限: hasRoot=").append(shell.hasRoot())
         .append(", useDataMediaRoot=").append(shell.useDataMediaRoot())
         .append(", shizukuReady=").append(shell.isShizukuBinderReady())
         .append(", shizukuGranted=").append(shell.isShizukuGranted())
         .append(", shizukuUid=").append(shell.getShizukuUid())
         .append(", MANAGE_EXT_STORAGE=").append(storageOk).append("\n");

        String ver = getInstalledVersion();
        int appUid = getTargetAppUid();
        r.append("游戏包(").append(TARGET_PKG).append("): ").append(ver != null ? ver : "未安装")
         .append(" | appUid=").append(appUid)
         .append(" | 签名类型=").append(ver == null ? "-" : (isInstalledModifiedEdition() ? "修改版(可直接覆盖更新)" : "官方原版"))
         .append("\n");

        List<String> issues = new ArrayList<>();
        String targetPath = getTargetPath();
        String bakPath = getBackupPath();
        r.append("\n--- 目录状态 ---\n有效路径: ").append(targetPath).append("\n");

        if (shell.hasPrivShell()) {
            String qt = IoUtils.shQuote(targetPath);
            String qb = IoUtils.shQuote(bakPath);
            r.append("目录 stat:\n")
             .append(shell.runPrivCmd("stat -c '%u:%g %a %n' " + qt + " " + IoUtils.shQuote(targetPath + "/files") + " " + IoUtils.shQuote(targetPath + "/files/hashes.csv") + " 2>&1", 10).trim())
             .append("\n");
            if (shell.hasRoot() || shell.isShizukuRoot()) {
                String dirUid = shell.runPrivCmd("stat -c '%u' " + qt + " 2>/dev/null", 10).trim();
                if (appUid > 0 && dirUid.matches("\\d+") && !dirUid.equals(String.valueOf(appUid))) {
                    issues.add("目录属主 UID(" + dirUid + ") 与当前游戏 UID(" + appUid + ") 不一致 -> 点「修复目录属主/嵌套」即可修复！");
                }
            }
            String bakStat = shell.runPrivCmd("[ -d " + qb + " ] && ls -ld " + qb + " || echo NONE", 10).trim();
            r.append("备份目录: ").append(bakStat).append("\n");
            if (!bakStat.equals("NONE")) issues.add("备份目录 " + BACKUP_DIR_NAME + " 仍存在（尚未迁回）！");
            if (!shell.pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                issues.add("files/hashes.csv 缺失或为空（游戏会触发 17GB 完整下载）！");
            }
            String abUid = shell.runPrivCmd("stat -c '%u' " + IoUtils.shQuote(targetPath + "/files/AssetBundles") + " 2>/dev/null", 10).trim();
            if ("2000".equals(abUid)) {
                issues.add("files/AssetBundles 目录属主为 shell(2000)，Android 14–16 下游戏会报 Permission denied 无法下载资源！请点「修复目录属主/嵌套」并先启动一次游戏。");
            }
            r.append("关键 AssetBundles:\n")
             .append(shell.runPrivCmd("ls -la " + IoUtils.shQuote(targetPath + "/files/AssetBundles/dependencies") + "* " + IoUtils.shQuote(targetPath + "/files/AssetBundles/clutter/logo") + " 2>&1", 10).trim())
             .append("\n");
        } else {
            issues.add("当前无 Root 且未授权 Shizuku，Android " + Build.VERSION.RELEASE + " 禁止普通应用访问 Android/data。");
        }

        StringBuilder out = new StringBuilder("【自动诊断结论】\n");
        if (issues.isEmpty()) out.append("• 目录、权限与关键校验文件状态正常。\n");
        else for (String is : issues) out.append("• [异常] ").append(is).append("\n");
        out.append("\n").append(r);
        if (recentLog != null && !recentLog.trim().isEmpty()) {
            String trimmed = recentLog.length() > 3000 ? recentLog.substring(recentLog.length() - 3000) : recentLog;
            out.append("\n--- 最近执行日志 ---\n").append(trimmed).append("\n");
        }
        return out.toString();
    }
}
