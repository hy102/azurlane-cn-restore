package com.al.swaphelper;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

public final class ApkInstaller {
    public static final String ACTION_INSTALL_RESULT = "com.al.swaphelper.INSTALL_RESULT";

    public interface InstallCallback {
        void onLog(String msg);
        void onDone(boolean success, String message);
    }

    private ApkInstaller() {}

    /**
     * Installs an APK file reliably via PackageInstaller.Session (works cleanly on MIUI/HyperOS
     * with explicit status callback), or via Shizuku/Root `pm install -r` when privileged shell is ready.
     */
    public static void installApkFile(Context ctx, PrivShell shell, File apkFile, InstallCallback cb) {
        try {
            // Fast path: Shizuku/Root silent overwrite install via stdin streaming (-S <size> < file)
            // Avoids Android 14-16 SELinux denial when system_server tries to read /sdcard FUSE directly
            if (shell != null && shell.hasPrivShell()) {
                if (cb != null) cb.onLog("检测到特权通道，正在通过 pm install -r 流式安装 " + apkFile.getName() + " ...");
                String cmd = "pm install -r -S " + apkFile.length() + " < " + IoUtils.shQuote(apkFile.getAbsolutePath());
                String out = shell.runPrivCmd(cmd, 180).trim();
                if (out.contains("Success")) {
                    if (cb != null) cb.onDone(true, "pm install -r 安装成功！");
                    return;
                }
                if (cb != null) cb.onLog("pm install -r 返回：" + out + "，自动回退至系统安装会话...");
            }

            installViaSession(ctx, new FileInputStream(apkFile), apkFile.length(), apkFile.getName(), cb);
        } catch (Exception e) {
            if (cb != null) cb.onDone(false, "安装失败：" + e.getMessage());
        }
    }

    public static void installApkUri(Context ctx, Uri uri, String displayName, InstallCallback cb) {
        try {
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) {
                if (cb != null) cb.onDone(false, "无法读取所选 APK");
                return;
            }
            installViaSession(ctx, in, -1, displayName, cb);
        } catch (Exception e) {
            if (cb != null) cb.onDone(false, "唤起安装会话失败：" + e.getMessage());
        }
    }

    private static void installViaSession(Context ctx, InputStream in, long sizeBytes, String name, InstallCallback cb) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        if (sizeBytes > 0) params.setSize(sizeBytes);

        int sessionId = pi.createSession(params);
        if (cb != null) cb.onLog("正在写入系统安装会话：" + name + " ...");

        try (PackageInstaller.Session session = pi.openSession(sessionId);
             InputStream src = in) {
            try (OutputStream out = session.openWrite("base.apk", 0, sizeBytes > 0 ? sizeBytes : -1)) {
                IoUtils.copyStream(src, out, new byte[256 * 1024]);
                session.fsync(out);
            }

            final Context appCtx = ctx.getApplicationContext();
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                    String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                        if (confirm != null) {
                            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            c.startActivity(confirm);
                            if (cb != null) cb.onLog("已弹出系统安装确认界面，请在弹窗中点击安装。");
                        }
                        return;
                    }
                    try { appCtx.unregisterReceiver(this); } catch (Exception ignored) {}
                    if (status == PackageInstaller.STATUS_SUCCESS) {
                        if (cb != null) cb.onDone(true, "系统安装成功！");
                    } else {
                        if (cb != null) cb.onDone(false, "系统安装未完成（status=" + status + " " + (msg != null ? msg : "") + "）");
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_INSTALL_RESULT + "." + sessionId);
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, filter);
            }

            Intent callbackIntent = new Intent(ACTION_INSTALL_RESULT + "." + sessionId);
            callbackIntent.setPackage(appCtx.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pending = PendingIntent.getBroadcast(appCtx, sessionId, callbackIntent, flags);
            session.commit(pending.getIntentSender());
        }
    }
}
