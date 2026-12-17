package com.al.swaphelper;

import android.content.Context;
import android.net.Uri;
import android.os.StatFs;

import com.android.apksig.ApkSigner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * On-device streaming APK repacker & v1/v2/v3 signer:
 *   - Supports installed base.apk (official OR existing modified APK) or SAF Uri
 *   - Preserves original entry compression (STORED/DEFLATED) and 4B/4KB alignment for STORED entries
 *   - Applies clean patch.zip entries + optional JMBQ payload (classes4.dex + assets/arch/*)
 *   - Automatically strips stale assets/arch/* when rebuilding Clean Edition from a Full Edition base.apk
 *   - Signs with the exact uber-apk-signer debug_cert.p12 so pm install -r / upgrade install works seamlessly
 */
public final class ApkRepacker {
    public interface Callback {
        void onLog(String msg);
        void onProgress(int pct, String stage);
    }

    private static final class OverrideEntry {
        final String path;
        final boolean store;
        final File localFile;
        OverrideEntry(String path, boolean store, File localFile) {
            this.path = path;
            this.store = store;
            this.localFile = localFile;
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        long count = 0;
        CountingOutputStream(OutputStream d) { this.delegate = d; }
        @Override public void write(int b) throws java.io.IOException { delegate.write(b); count++; }
        @Override public void write(byte[] b, int off, int len) throws java.io.IOException { delegate.write(b, off, len); count += len; }
        @Override public void flush() throws java.io.IOException { delegate.flush(); }
        @Override public void close() throws java.io.IOException { delegate.close(); }
    }

    private final Context ctx;

    public ApkRepacker(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public File repackAndSign(
            File srcApkFile,
            Uri srcApkUri,
            File patchZipFile,
            File jmbqArchiveFile, // nullable: if non-null, builds Full Edition with JMBQ
            File outSignedApk,
            Callback cb
    ) throws Exception {
        long t0 = System.currentTimeMillis();
        File workRoot = new File(ctx.getExternalFilesDir("repack_work"), "run");
        IoUtils.deleteRecursive(workRoot);
        workRoot.mkdirs();

        // 1. Check free disk space (>= 2.2 GB for unsigned + signed or >= srcSize * 2.2)
        long approxSrc = (srcApkFile != null && srcApkFile.exists()) ? srcApkFile.length() : 2_100_000_000L;
        StatFs sf = new StatFs(workRoot.getAbsolutePath());
        long freeBytes = sf.getAvailableBytes();
        long needBytes = (long) (approxSrc * 2.15);
        if (freeBytes < needBytes) {
            throw new IllegalStateException("可用存储空间不足：需要约 " + IoUtils.formatBytes(needBytes)
                    + "，当前仅剩 " + IoUtils.formatBytes(freeBytes) + "。请清理空间后重试。");
        }

        // 2. Extract patch.zip entries & parse patch.json
        if (cb != null) cb.onProgress(5, "解析功能还原补丁载荷...");
        File patchExtractDir = new File(workRoot, "patch_entries");
        patchExtractDir.mkdirs();
        Map<String, OverrideEntry> overrides = new LinkedHashMap<>();
        Set<String> stripWhenClean = new HashSet<>();

        try (ZipFile pzf = new ZipFile(patchZipFile)) {
            ZipEntry metaEntry = pzf.getEntry("patch.json");
            if (metaEntry == null) throw new IllegalStateException("补丁包缺少 patch.json");
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream in = pzf.getInputStream(metaEntry)) {
                IoUtils.copyStream(in, baos, new byte[16 * 1024]);
            }
            JSONObject meta = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            JSONArray stripArr = meta.optJSONArray("strip_entries_when_clean");
            if (stripArr != null) {
                for (int i = 0; i < stripArr.length(); i++) stripWhenClean.add(stripArr.getString(i));
            }
            JSONArray entriesArr = meta.getJSONArray("entries");
            byte[] buf = new byte[128 * 1024];
            for (int i = 0; i < entriesArr.length(); i++) {
                JSONObject eo = entriesArr.getJSONObject(i);
                String arcPath = eo.getString("path");
                boolean store = eo.optBoolean("store", false);
                ZipEntry ze = pzf.getEntry("entries/" + arcPath);
                if (ze == null) throw new IllegalStateException("补丁包缺少条目：" + arcPath);
                File dst = new File(patchExtractDir, arcPath);
                File p = dst.getParentFile();
                if (p != null && !p.exists()) p.mkdirs();
                try (InputStream in = pzf.getInputStream(ze);
                     OutputStream out = new FileOutputStream(dst)) {
                    IoUtils.copyStream(in, out, buf);
                }
                overrides.put(arcPath, new OverrideEntry(arcPath, store, dst));
            }
        }
        if (cb != null) cb.onLog("已加载基础补丁载荷：" + overrides.size() + " 个条目。");

        // 3. Optional JMBQ 3.4.0 payload (verbatim smali_classes4 -> classes4.dex + assets/arch/*)
        boolean withJmbq = (jmbqArchiveFile != null && jmbqArchiveFile.exists());
        if (withJmbq) {
            if (cb != null) cb.onProgress(12, "汇编 JMBQ smali 并准备架构库...");
            File jmbqWork = new File(workRoot, "jmbq");
            SmaliAssembler.JmbqPayload jp = SmaliAssembler.prepareFromArchive(
                    jmbqArchiveFile, jmbqWork, msg -> { if (cb != null) cb.onLog(msg); });
            overrides.put("classes4.dex", new OverrideEntry("classes4.dex", false, jp.classes4Dex));
            File[] archFiles = jp.archDir.listFiles();
            if (archFiles != null) {
                for (File af : archFiles) {
                    if (af.isFile()) {
                        String arc = "assets/arch/" + af.getName();
                        overrides.put(arc, new OverrideEntry(arc, false, af));
                    }
                }
            }
            stripWhenClean.clear();
        }

        // 4. Stream-rewrite source APK -> unsigned.apk
        File unsignedApk = new File(workRoot, "unsigned.apk");
        if (cb != null) cb.onProgress(18, "正在流式重写 APK（约 2 GB，请勿关闭）...");
        if (srcApkFile != null && srcApkFile.exists()) {
            rewriteFromZipFile(srcApkFile, unsignedApk, overrides, stripWhenClean, cb);
        } else if (srcApkUri != null) {
            rewriteFromUri(srcApkUri, unsignedApk, overrides, stripWhenClean, cb);
        } else {
            throw new IllegalArgumentException("未指定源 APK");
        }

        long tRewrite = System.currentTimeMillis();
        if (cb != null) cb.onLog("流式组装完成（耗时 " + ((tRewrite - t0) / 1000) + "s，大小 " + IoUtils.formatBytes(unsignedApk.length()) + "），开始 v1/v2/v3 签名...");

        // 5. Sign with apksig (v1 + v2 + v3) using embedded debug_cert.p12 (same cert as uber-apk-signer)
        if (cb != null) cb.onProgress(80, "正在执行 APK v1/v2/v3 签名...");
        File outParent = outSignedApk.getParentFile();
        if (outParent != null && !outParent.exists()) outParent.mkdirs();
        if (outSignedApk.exists()) outSignedApk.delete();

        signApkWithEmbeddedDebugCert(unsignedApk, outSignedApk);

        // Cleanup staging immediately to free ~2 GB
        IoUtils.deleteRecursive(workRoot);

        long totalSec = (System.currentTimeMillis() - t0) / 1000;
        if (cb != null) {
            cb.onProgress(100, "打包与签名完成！");
            cb.onLog("本地打包完成！耗时 " + totalSec + "s，输出：" + outSignedApk.getName() + " (" + IoUtils.formatBytes(outSignedApk.length()) + ")");
        }
        return outSignedApk;
    }

    private static boolean isSignatureMetaEntry(String name) {
        if (!name.startsWith("META-INF/")) return false;
        return name.equals("META-INF/MANIFEST.MF")
                || name.endsWith(".SF")
                || name.endsWith(".RSA")
                || name.endsWith(".DSA")
                || name.endsWith(".EC");
    }

    private void rewriteFromZipFile(
            File srcApk,
            File dstApk,
            Map<String, OverrideEntry> overrides,
            Set<String> stripEntries,
            Callback cb
    ) throws Exception {
        byte[] buf = new byte[256 * 1024];
        Set<String> written = new HashSet<>();
        int copied = 0, replaced = 0, stripped = 0;

        try (ZipFile zf = new ZipFile(srcApk);
             CountingOutputStream cos = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(dstApk), 256 * 1024));
             ZipOutputStream zos = new ZipOutputStream(cos)) {
            int totalEntries = zf.size();
            int idx = 0;
            long lastUi = 0;

            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry inEntry = en.nextElement();
                idx++;
                String name = inEntry.getName();
                if (isSignatureMetaEntry(name)) continue;
                if (stripEntries.contains(name)) {
                    stripped++;
                    continue;
                }

                OverrideEntry ov = overrides.get(name);
                if (ov != null) {
                    writeFileEntry(zos, cos, ov.path, ov.localFile, ov.store, buf);
                    written.add(name);
                    replaced++;
                } else {
                    if (inEntry.isDirectory()) {
                        ZipEntry outE = new ZipEntry(name);
                        zos.putNextEntry(outE);
                        zos.closeEntry();
                    } else if (inEntry.getMethod() == ZipEntry.STORED) {
                        ZipEntry outE = new ZipEntry(name);
                        outE.setMethod(ZipEntry.STORED);
                        outE.setSize(inEntry.getSize());
                        outE.setCompressedSize(inEntry.getSize());
                        outE.setCrc(inEntry.getCrc());
                        alignStoredEntry(outE, cos.count, name.endsWith(".so") ? 4096 : 4);
                        zos.putNextEntry(outE);
                        try (InputStream in = zf.getInputStream(inEntry)) {
                            IoUtils.copyStream(in, zos, buf);
                        }
                        zos.closeEntry();
                    } else {
                        ZipEntry outE = new ZipEntry(name);
                        outE.setMethod(ZipEntry.DEFLATED);
                        zos.putNextEntry(outE);
                        try (InputStream in = zf.getInputStream(inEntry)) {
                            IoUtils.copyStream(in, zos, buf);
                        }
                        zos.closeEntry();
                    }
                    copied++;
                }

                long now = System.currentTimeMillis();
                if (cb != null && totalEntries > 0 && (now - lastUi >= 400)) {
                    lastUi = now;
                    int pct = 18 + (int) ((idx * 58L) / totalEntries);
                    cb.onProgress(pct, "流式写入条目 " + idx + " / " + totalEntries);
                }
            }

            int added = 0;
            for (OverrideEntry ov : overrides.values()) {
                if (!written.contains(ov.path)) {
                    writeFileEntry(zos, cos, ov.path, ov.localFile, ov.store, buf);
                    added++;
                }
            }
            if (cb != null) {
                cb.onLog("条目汇总：原样拷贝=" + copied + "，替换=" + replaced + "，新增=" + added + (stripped > 0 ? "，清理旧版JMBQ残留=" + stripped : ""));
            }
        }
    }

    private void rewriteFromUri(
            Uri srcUri,
            File dstApk,
            Map<String, OverrideEntry> overrides,
            Set<String> stripEntries,
            Callback cb
    ) throws Exception {
        // Stage SAF Uri to ZipFile if needed? Better: stream ZipInputStream directly (handles STORED by computing CRC if unknown)
        byte[] buf = new byte[256 * 1024];
        Set<String> written = new HashSet<>();
        int copied = 0, replaced = 0, stripped = 0;
        long lastUi = 0;

        try (InputStream rawIn = ctx.getContentResolver().openInputStream(srcUri);
             ZipInputStream zis = new ZipInputStream(rawIn);
             CountingOutputStream cos = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(dstApk), 256 * 1024));
             ZipOutputStream zos = new ZipOutputStream(cos)) {
            if (rawIn == null) throw new IllegalStateException("无法打开所选 APK 输入流");
            ZipEntry inEntry;
            while ((inEntry = zis.getNextEntry()) != null) {
                String name = inEntry.getName();
                if (isSignatureMetaEntry(name)) continue;
                if (stripEntries.contains(name)) {
                    stripped++;
                    continue;
                }
                OverrideEntry ov = overrides.get(name);
                if (ov != null) {
                    writeFileEntry(zos, cos, ov.path, ov.localFile, ov.store, buf);
                    written.add(name);
                    replaced++;
                } else if (inEntry.isDirectory()) {
                    zos.putNextEntry(new ZipEntry(name));
                    zos.closeEntry();
                } else if (inEntry.getMethod() == ZipEntry.STORED && inEntry.getSize() >= 0 && inEntry.getCrc() >= 0) {
                    ZipEntry outE = new ZipEntry(name);
                    outE.setMethod(ZipEntry.STORED);
                    outE.setSize(inEntry.getSize());
                    outE.setCompressedSize(inEntry.getSize());
                    outE.setCrc(inEntry.getCrc());
                    alignStoredEntry(outE, cos.count, name.endsWith(".so") ? 4096 : 4);
                    zos.putNextEntry(outE);
                    IoUtils.copyStream(zis, zos, buf);
                    zos.closeEntry();
                    copied++;
                } else {
                    // For resources.arsc or .so without known size in ZipInputStream, buffer small/store? Most APKs have size+crc in local header for STORED entries!
                    ZipEntry outE = new ZipEntry(name);
                    outE.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(outE);
                    IoUtils.copyStream(zis, zos, buf);
                    zos.closeEntry();
                    copied++;
                }
                long now = System.currentTimeMillis();
                if (cb != null && now - lastUi >= 450) {
                    lastUi = now;
                    int pct = Math.min(76, 18 + (copied / 750));
                    cb.onProgress(pct, "流式处理条目：" + copied + " ...");
                }
            }
            int added = 0;
            for (OverrideEntry ov : overrides.values()) {
                if (!written.contains(ov.path)) {
                    writeFileEntry(zos, cos, ov.path, ov.localFile, ov.store, buf);
                    added++;
                }
            }
            if (cb != null) {
                cb.onLog("条目汇总：原样拷贝=" + copied + "，替换=" + replaced + "，新增=" + added + (stripped > 0 ? "，清理旧版JMBQ残留=" + stripped : ""));
            }
        }
    }

    private static void writeFileEntry(
            ZipOutputStream zos, CountingOutputStream cos,
            String arcPath, File file, boolean store, byte[] buf
    ) throws Exception {
        ZipEntry outE = new ZipEntry(arcPath);
        if (store) {
            CRC32 crc = new CRC32();
            long size = 0;
            try (InputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    crc.update(buf, 0, n);
                    size += n;
                }
            }
            outE.setMethod(ZipEntry.STORED);
            outE.setSize(size);
            outE.setCompressedSize(size);
            outE.setCrc(crc.getValue());
            alignStoredEntry(outE, cos.count, arcPath.endsWith(".so") ? 4096 : 4);
        } else {
            outE.setMethod(ZipEntry.DEFLATED);
        }
        zos.putNextEntry(outE);
        try (InputStream in = new FileInputStream(file)) {
            IoUtils.copyStream(in, zos, buf);
        }
        zos.closeEntry();
    }

    private static void alignStoredEntry(ZipEntry entry, long currentOffset, int align) {
        int nameLen = entry.getName().getBytes(StandardCharsets.UTF_8).length;
        long dataStartNoExtra = currentOffset + 30L + nameLen;
        int rem = (int) (dataStartNoExtra % align);
        if (rem != 0) {
            int pad = align - rem;
            entry.setExtra(new byte[pad]);
        }
    }

    private void signApkWithEmbeddedDebugCert(File unsignedApk, File signedApk) throws Exception {
        // Load raw PKCS#8 DER private key + X.509 DER cert directly (avoids Android 8-12 BouncyCastle PKCS12 MAC incompatibility)
        ByteArrayOutputStream keyBuf = new ByteArrayOutputStream();
        try (InputStream in = ctx.getAssets().open("signing/debug_key.pk8")) {
            IoUtils.copyStream(in, keyBuf, new byte[4096]);
        }
        PrivateKey privateKey = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(keyBuf.toByteArray()));

        X509Certificate cert;
        try (InputStream in = ctx.getAssets().open("signing/debug_cert.der")) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        if (privateKey == null || cert == null) {
            throw new IllegalStateException("无法加载内置签名密钥 signing/debug_key.pk8");
        }
        List<X509Certificate> certs = Collections.singletonList(cert);
        ApkSigner.SignerConfig signerConfig = new ApkSigner.SignerConfig.Builder("CERT", privateKey, certs).build();
        ApkSigner signer = new ApkSigner.Builder(Collections.singletonList(signerConfig))
                .setInputApk(unsignedApk)
                .setOutputApk(signedApk)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setMinSdkVersion(21)
                .build();
        signer.sign();
    }
}
