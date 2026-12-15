package com.al.swaphelper;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {

    private static final String APP_VERSION = "1.2.0";
    private static final String TARGET_PKG = "com.bilibili.azurlane";
    private static final String BACKUP_DIR_NAME = "com.bilibili.azurlane.al_keep";
    private static final String ROOT_ANDROID_DATA = "/data/media/0/Android/data";

    private static final int REQ_STORAGE_PERM = 1001;
    private static final int REQ_PICK_APK = 1002;
    private static final int REQ_PICK_OVERLAY_DIR = 1003;
    private static final int REQ_UNINSTALL = 1004;
    private static final int REQ_SHIZUKU_PERM = 1005;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private TextView tvStatus;
    private TextView tvOverlaySource;
    private TextView tvSelectedApk;
    private TextView tvLog;
    private ScrollView logScroll;

    private Button btnGrantPerm;
    private Button btnShizukuPerm;
    private Button btnStep1Backup;
    private Button btnStep2Uninstall;
    private Button btnStep3InstallApk;
    private Button btnStep4RestoreApply;
    private Button btnOnlyApplyOverlay;
    private Button btnFixLoading;
    private Button btnFixPerm;
    private Button btnDiagnose;
    private Button btnLaunchGame;

    private boolean hasRoot = false;
    private boolean useDataMediaRoot = false;
    private boolean shizukuBinderReady = false;
    private boolean shizukuGranted = false;
    private int shizukuUid = -1;
    private boolean busy = false;

    private Uri customOverlayTreeUri = null;
    private String customOverlayLabel = null;
    private Uri selectedApkUri = null;
    private String selectedApkName = null;

    private final StringBuilder logBuf = new StringBuilder();

    private final Shizuku.OnBinderReceivedListener shizukuBinderListener = () -> {
        updateShizukuState();
        runOnUiThread(this::refreshStatus);
    };

    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener = (requestCode, grantResult) -> {
        if (requestCode == REQ_SHIZUKU_PERM) {
            updateShizukuState();
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                appendLog("Shizuku 授权成功（UID=" + shizukuUid + "），Android/data 读写通道已就绪！");
            } else {
                appendLog("Shizuku 授权被拒绝，请重新点击授权。");
            }
            runOnUiThread(this::refreshStatus);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener);
            Shizuku.addRequestPermissionResultListener(shizukuPermListener);
        } catch (Throwable ignored) {}
        checkChannelsAsync();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            Shizuku.removeBinderReceivedListener(shizukuBinderListener);
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener);
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateShizukuState();
        refreshStatus();
    }

    private void updateShizukuState() {
        try {
            shizukuBinderReady = Shizuku.pingBinder();
            if (shizukuBinderReady) {
                shizukuGranted = (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED);
                shizukuUid = shizukuGranted ? Shizuku.getUid() : -1;
            } else {
                shizukuGranted = false;
                shizukuUid = -1;
            }
        } catch (Throwable e) {
            shizukuBinderReady = false;
            shizukuGranted = false;
            shizukuUid = -1;
        }
    }

    private boolean isShizukuRoot() {
        return shizukuGranted && shizukuUid == 0;
    }

    private boolean hasPrivShell() {
        return hasRoot || shizukuGranted;
    }

    private boolean isAndroid11Blocked() {
        return Build.VERSION.SDK_INT >= 30 && !hasPrivShell();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private GradientDrawable roundBg(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private LinearLayout makeCard(LinearLayout parent, String title) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(0xFF1B2434, 12));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(0xFF8EC5FF);
        tv.setTextSize(15);
        tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(8);
        tv.setLayoutParams(tlp);
        card.addView(tv);

        parent.addView(card);
        return card;
    }

    private Button makeBtn(String text, int bgColor, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13);
        b.setBackground(roundBg(bgColor, 8));
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private void buildUi() {
        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setBackgroundColor(0xFF0F1622);
        rootScroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(18), dp(14), dp(24));
        rootScroll.addView(root);

        // Header
        TextView header = new TextView(this);
        header.setText("碧蓝航线 · 免重下换包与资源同步助手 v" + APP_VERSION);
        header.setTextColor(Color.WHITE);
        header.setTextSize(18);
        header.setTypeface(null, Typeface.BOLD);
        header.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(12);
        header.setLayoutParams(hlp);
        root.addView(header);

        // Card 1: Status & Permission
        LinearLayout statusCard = makeCard(root, "一、当前状态与权限通道（Root / Shizuku）");
        tvStatus = new TextView(this);
        tvStatus.setTextColor(0xFFDDE7F5);
        tvStatus.setTextSize(13);
        tvStatus.setLineSpacing(dp(3), 1.0f);
        statusCard.addView(tvStatus);

        LinearLayout permRow = new LinearLayout(this);
        permRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        prlp.topMargin = dp(8);
        permRow.setLayoutParams(prlp);

        btnShizukuPerm = makeBtn("授权 Shizuku", 0xFF0284C7, v -> requestShizukuPermission());
        LinearLayout.LayoutParams b0lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        b0lp.rightMargin = dp(6);
        btnShizukuPerm.setLayoutParams(b0lp);
        permRow.addView(btnShizukuPerm);

        btnGrantPerm = makeBtn("存储/安装权限", 0xFF2D6CDF, v -> requestAllPermissions());
        LinearLayout.LayoutParams b1lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        b1lp.rightMargin = dp(6);
        btnGrantPerm.setLayoutParams(b1lp);
        permRow.addView(btnGrantPerm);

        Button btnRefresh = makeBtn("刷新", 0xFF334155, v -> {
            checkChannelsAsync();
            refreshStatus();
        });
        LinearLayout.LayoutParams b2lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.55f);
        btnRefresh.setLayoutParams(b2lp);
        permRow.addView(btnRefresh);
        statusCard.addView(permRow);

        // Card 2: Overlay Source
        LinearLayout overlayCard = makeCard(root, "二、差异文件来源（默认使用内置包）");
        tvOverlaySource = new TextView(this);
        tvOverlaySource.setTextColor(0xFF93E5AB);
        tvOverlaySource.setTextSize(13);
        tvOverlaySource.setText("当前来源：内置差异包（16 个文件，无需额外下载）");
        overlayCard.addView(tvOverlaySource);

        LinearLayout ovRow = new LinearLayout(this);
        ovRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ovlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ovlp.topMargin = dp(8);
        ovRow.setLayoutParams(ovlp);

        Button btnPickDir = makeBtn("选择其它差异文件夹", 0xFF2563EB, v -> pickCustomOverlayFolder());
        LinearLayout.LayoutParams o1lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        o1lp.rightMargin = dp(6);
        btnPickDir.setLayoutParams(o1lp);
        ovRow.addView(btnPickDir);

        Button btnResetOv = makeBtn("恢复内置差异包", 0xFF475569, v -> {
            customOverlayTreeUri = null;
            customOverlayLabel = null;
            updateOverlaySourceText();
            appendLog("已切换回内置差异包（16 个文件）。");
        });
        LinearLayout.LayoutParams o2lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f);
        btnResetOv.setLayoutParams(o2lp);
        ovRow.addView(btnResetOv);
        overlayCard.addView(ovRow);

        // Card 3: 4-Step Wizard
        LinearLayout stepCard = makeCard(root, "三、免重下保数据换包步骤");

        btnStep1Backup = makeBtn("步骤 1 · 备份现有游戏数据（瞬时平移，不占空间）", 0xFF0E7490, v -> runStep1Backup());
        stepCard.addView(btnStep1Backup);

        btnStep2Uninstall = makeBtn("步骤 2 · 卸载当前旧版游戏（未备份自动拦截）", 0xFFB45309, v -> runStep2Uninstall());
        stepCard.addView(btnStep2Uninstall);

        tvSelectedApk = new TextView(this);
        tvSelectedApk.setTextColor(0xFFCBD5E1);
        tvSelectedApk.setTextSize(12);
        tvSelectedApk.setText("尚未选择要安装的 APK 文件");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        tvSelectedApk.setLayoutParams(slp);
        stepCard.addView(tvSelectedApk);

        btnStep3InstallApk = makeBtn("步骤 3 · 选择修改版 APK 文件并安装", 0xFF1D4ED8, v -> pickApkAndInstall());
        stepCard.addView(btnStep3InstallApk);

        btnStep4RestoreApply = makeBtn("步骤 4 · 恢复数据、修正权限并写入差异文件", 0xFF15803D, v -> runStep4RestoreAndApply(true));
        stepCard.addView(btnStep4RestoreApply);

        LinearLayout extraRow = new LinearLayout(this);
        extraRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams exlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        exlp.topMargin = dp(8);
        extraRow.setLayoutParams(exlp);

        btnOnlyApplyOverlay = makeBtn("仅写入差异文件", 0xFF334155, v -> runStep4RestoreAndApply(false));
        LinearLayout.LayoutParams e1lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        e1lp.rightMargin = dp(6);
        btnOnlyApplyOverlay.setLayoutParams(e1lp);
        extraRow.addView(btnOnlyApplyOverlay);

        btnFixLoading = makeBtn("修复卡Loading(免装包)", 0xFF0D9488, v -> runFixLoadingOnly());
        LinearLayout.LayoutParams e2lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f);
        e2lp.rightMargin = dp(6);
        btnFixLoading.setLayoutParams(e2lp);
        extraRow.addView(btnFixLoading);

        btnLaunchGame = makeBtn("启动游戏", 0xFF0F766E, v -> launchTargetGame());
        LinearLayout.LayoutParams e3lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f);
        btnLaunchGame.setLayoutParams(e3lp);
        extraRow.addView(btnLaunchGame);
        stepCard.addView(extraRow);

        // Card 4: Repair & Diagnostics
        LinearLayout diagCard = makeCard(root, "四、权限修复与问题诊断");
        LinearLayout diagRow = new LinearLayout(this);
        diagRow.setOrientation(LinearLayout.HORIZONTAL);
        diagRow.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        btnFixPerm = makeBtn("修复目录属主/嵌套", 0xFF6D28D9, v -> runFixOwnershipOnly());
        LinearLayout.LayoutParams d1lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f);
        d1lp.rightMargin = dp(6);
        btnFixPerm.setLayoutParams(d1lp);
        diagRow.addView(btnFixPerm);

        btnDiagnose = makeBtn("生成检测报告并复制", 0xFF0284C7, v -> runDiagnosticReport());
        LinearLayout.LayoutParams d2lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f);
        btnDiagnose.setLayoutParams(d2lp);
        diagRow.addView(btnDiagnose);
        diagCard.addView(diagRow);

        // Card 5: Log
        LinearLayout logCard = makeCard(root, "五、执行日志");
        logScroll = new ScrollView(this);
        logScroll.setBackground(roundBg(0xFF0B101A, 8));
        logScroll.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lslp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(200));
        logScroll.setLayoutParams(lslp);

        tvLog = new TextView(this);
        tvLog.setTextColor(0xFFB8C7DC);
        tvLog.setTextSize(12);
        tvLog.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(tvLog);
        logCard.addView(logScroll);

        setContentView(rootScroll);
        appendLog("助手 v" + APP_VERSION + " 已就绪（支持 Root 与 Shizuku 免 Root 通道）。未 Root 的 Android 11+ 手机请先激活 Shizuku 并点击「授权 Shizuku」。");
    }

    private void appendLog(final String msg) {
        runOnUiThread(() -> {
            if (logBuf.length() > 0) logBuf.append("\n");
            logBuf.append("• ").append(msg);
            tvLog.setText(logBuf.toString());
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void setBusy(final boolean b) {
        busy = b;
        runOnUiThread(() -> {
            btnStep1Backup.setEnabled(!b);
            btnStep2Uninstall.setEnabled(!b);
            btnStep3InstallApk.setEnabled(!b);
            btnStep4RestoreApply.setEnabled(!b);
            btnOnlyApplyOverlay.setEnabled(!b);
            btnFixLoading.setEnabled(!b);
            btnFixPerm.setEnabled(!b);
            btnDiagnose.setEnabled(!b);
        });
    }

    private void checkChannelsAsync() {
        executor.execute(() -> {
            updateShizukuState();
            boolean r = runDirectSu("id").contains("uid=0");
            boolean dm = false;
            if (r) {
                dm = runDirectSu("[ -d \"" + ROOT_ANDROID_DATA + "\" ] && echo YES || echo NO").trim().equals("YES");
            } else if (isShizukuRoot()) {
                dm = runShizukuCmd("[ -d \"" + ROOT_ANDROID_DATA + "\" ] && echo YES || echo NO").trim().equals("YES");
            }
            hasRoot = r;
            useDataMediaRoot = dm;
            runOnUiThread(this::refreshStatus);
        });
    }

    private void requestShizukuPermission() {
        updateShizukuState();
        if (!shizukuBinderReady) {
            appendLog("未检测到运行中的 Shizuku 服务。请先安装并打开 Shizuku（在开发者选项中通过「无线调试」激活），激活后再返回点击「授权 Shizuku」。");
            Toast.makeText(this, "请先打开并激活 Shizuku", Toast.LENGTH_LONG).show();
            try {
                Intent launch = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
                if (launch != null) startActivity(launch);
            } catch (Exception ignored) {}
            return;
        }
        if (shizukuGranted) {
            Toast.makeText(this, "Shizuku 已授权 (UID=" + shizukuUid + ")", Toast.LENGTH_SHORT).show();
            refreshStatus();
            return;
        }
        try {
            Shizuku.requestPermission(REQ_SHIZUKU_PERM);
        } catch (Throwable e) {
            appendLog("请求 Shizuku 授权失败：" + e.getMessage());
        }
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestAllPermissions() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
                appendLog("请在系统页面开启「所有文件访问权限」后返回。");
                return;
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    return;
                } catch (Exception ignored) {}
            }
        } else if (Build.VERSION.SDK_INT < 30 && !hasStoragePermission()) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE_PERM);
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            appendLog("请在系统页面允许「安装未知应用」后返回。");
            return;
        }
        Toast.makeText(this, "存储与安装权限已就绪", Toast.LENGTH_SHORT).show();
        refreshStatus();
    }

    private File getFuseAndroidDataDir() {
        return new File(Environment.getExternalStorageDirectory(), "Android/data");
    }

    private String getEffectiveAndroidDataPath() {
        if ((hasRoot || isShizukuRoot()) && useDataMediaRoot) {
            return ROOT_ANDROID_DATA;
        }
        return getFuseAndroidDataDir().getAbsolutePath();
    }

    private String getEffectiveTargetPath() {
        return getEffectiveAndroidDataPath() + "/" + TARGET_PKG;
    }

    private String getEffectiveBackupPath() {
        return getEffectiveAndroidDataPath() + "/" + BACKUP_DIR_NAME;
    }

    // Unified privileged command runner: Root su -> Shizuku shell
    private String runPrivCmd(String cmd) {
        if (hasRoot) return runDirectSu(cmd);
        if (shizukuGranted) return runShizukuCmd(cmd);
        return "";
    }

    private String runDirectSu(String cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append("\n");
            }
            p.waitFor();
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private String runShizukuCmd(String cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd}, null, null);
            if (p != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append("\n");
                }
                p.waitFor();
            }
        } catch (Throwable e) {
            sb.append("SHIZUKU_ERR: ").append(e.getMessage());
        }
        return sb.toString();
    }

    private boolean pathIsDir(String path) {
        if (hasPrivShell()) {
            return runPrivCmd("[ -d \"" + path + "\" ] && echo YES || echo NO").trim().equals("YES");
        }
        File f = new File(path);
        return f.exists() && f.isDirectory();
    }

    private boolean pathIsFileNonEmpty(String path) {
        if (hasPrivShell()) {
            return runPrivCmd("[ -s \"" + path + "\" ] && echo YES || echo NO").trim().equals("YES");
        }
        File f = new File(path);
        return f.exists() && f.isFile() && f.length() > 0;
    }

    private String getInstalledGameVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(TARGET_PKG, 0);
            return pi.versionName + " (code " + pi.versionCode + ")";
        } catch (Exception e) {
            return null;
        }
    }

    private void refreshStatus() {
        String ver = getInstalledGameVersion();
        int uid = getTargetAppUid();
        String targetPath = getEffectiveTargetPath();
        String bakPath = getEffectiveBackupPath();
        boolean blocked = isAndroid11Blocked();
        boolean dataExists = !blocked && pathIsDir(targetPath);
        boolean hashesExists = !blocked && pathIsFileNonEmpty(targetPath + "/files/hashes.csv");
        boolean bakExists = !blocked && pathIsDir(bakPath);
        boolean storageOk = hasStoragePermission();
        boolean installOk = Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();

        String channelStr;
        if (hasRoot) {
            channelStr = useDataMediaRoot ? "Root (/data/media/0 底层通道)" : "Root 通道";
        } else if (shizukuGranted) {
            channelStr = "Shizuku 已授权 (UID=" + shizukuUid + ")";
        } else if (shizukuBinderReady) {
            channelStr = "Shizuku 已运行（请点击上方「授权 Shizuku」）";
        } else if (Build.VERSION.SDK_INT >= 30) {
            channelStr = "受限（Android " + Build.VERSION.RELEASE + " 无 Root/Shizuku，已锁定防误删）";
        } else {
            channelStr = storageOk ? "Android 10 直写模式" : "需授予存储权限";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("• 系统：Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("• 游戏安装：").append(ver != null ? ("已安装 " + ver + " [UID=" + uid + "]") : "未安装").append("\n");
        if (blocked) {
            sb.append("• 游戏数据目录：需先激活并授权 Shizuku 方可读写 Android/data\n");
        } else {
            sb.append("• 游戏数据目录：").append(dataExists ? (hashesExists ? "存在（hashes.csv 正常）" : "存在（未检测到 hashes.csv）") : "不存在").append("\n");
            sb.append("• 数据备份目录：").append(bakExists ? "已备份（" + BACKUP_DIR_NAME + "）" : "未备份").append("\n");
        }
        sb.append("• 权限通道：").append(channelStr);
        tvStatus.setText(sb.toString());

        btnShizukuPerm.setText(shizukuGranted ? "Shizuku 已授权" : (shizukuBinderReady ? "授权 Shizuku" : "启动 Shizuku"));
        btnGrantPerm.setText((storageOk && installOk) ? "存储/安装已就绪" : "存储/安装权限");
    }

    private void updateOverlaySourceText() {
        if (customOverlayTreeUri == null) {
            tvOverlaySource.setText("当前来源：内置差异包（16 个文件，无需额外下载）");
            tvOverlaySource.setTextColor(0xFF93E5AB);
        } else {
            tvOverlaySource.setText("当前来源：自定义差异文件夹 [" + customOverlayLabel + "]");
            tvOverlaySource.setTextColor(0xFFFDE68A);
        }
    }

    private void pickCustomOverlayFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK_OVERLAY_DIR);
        } catch (Exception e) {
            appendLog("打开文件夹选择器失败：" + e.getMessage());
        }
    }

    private boolean guardAndroid11Access(String actionName) {
        updateShizukuState();
        if (isAndroid11Blocked()) {
            appendLog("【安全拦截】" + actionName + " 已中止：当前设备为未 Root 的 Android " + Build.VERSION.RELEASE +
                    "，普通存储权限无法读写 Android/data。请先打开 Shizuku（无线调试激活）并点击「授权 Shizuku」，或改用配套电脑端一键 ADB 脚本！");
            Toast.makeText(this, "请先激活并授权 Shizuku！", Toast.LENGTH_LONG).show();
            return false;
        }
        return true;
    }

    private void runStep1Backup() {
        if (busy) return;
        if (!guardAndroid11Access("步骤 1 备份")) return;
        if (!hasPrivShell() && !hasStoragePermission()) {
            requestAllPermissions();
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                String srcPath = getEffectiveTargetPath();
                String bakPath = getEffectiveBackupPath();
                if (pathIsDir(bakPath)) {
                    boolean bakHasHashes = pathIsFileNonEmpty(bakPath + "/files/hashes.csv");
                    appendLog("检测到备份目录已存在（hashes.csv=" + (bakHasHashes ? "存在" : "缺失") + "），可直接进入步骤 2。");
                    return;
                }
                if (!pathIsDir(srcPath)) {
                    appendLog("未找到现有游戏数据目录（" + srcPath + "）。若本机未下载旧数据，可直接跳到步骤 3。");
                    return;
                }
                if (!pathIsFileNonEmpty(srcPath + "/files/hashes.csv")) {
                    appendLog("警告：原目录中未检测到 files/hashes.csv，已暂停自动备份，请先点「生成检测报告」确认数据位置。");
                    return;
                }
                boolean ok;
                if (hasPrivShell()) {
                    String cmd = "mv \"" + srcPath + "\" \"" + bakPath + "\" && [ -s \"" + bakPath + "/files/hashes.csv\" ] && [ ! -d \"" + srcPath + "\" ] && echo OK || echo FAIL";
                    ok = runPrivCmd(cmd).trim().endsWith("OK");
                } else {
                    ok = new File(srcPath).renameTo(new File(bakPath));
                }
                if (ok && pathIsFileNonEmpty(bakPath + "/files/hashes.csv") && !pathIsDir(srcPath)) {
                    appendLog("步骤 1 完成！数据已安全平移至 " + BACKUP_DIR_NAME + "（hashes.csv 已核验），现在可执行步骤 2 卸载旧版。");
                } else {
                    appendLog("步骤 1 失败：无法平移数据目录，请点击「生成检测报告」排查。");
                }
            } catch (Exception e) {
                appendLog("步骤 1 异常：" + e.getMessage());
            } finally {
                setBusy(false);
                runOnUiThread(this::refreshStatus);
            }
        });
    }

    private void runStep2Uninstall() {
        if (busy) return;
        if (!guardAndroid11Access("步骤 2 卸载")) return;
        if (getInstalledGameVersion() == null) {
            appendLog("当前未安装碧蓝航线，可直接进入步骤 3 安装修改版 APK。");
            refreshStatus();
            return;
        }
        String srcPath = getEffectiveTargetPath();
        String bakPath = getEffectiveBackupPath();
        if (pathIsDir(srcPath) && !pathIsDir(bakPath)) {
            appendLog("【安全拦截】检测到游戏数据仍在原目录且尚未备份！请先执行「步骤 1」平移数据，避免卸载时丢失 17GB 数据。");
            Toast.makeText(this, "请先执行步骤 1 备份数据", Toast.LENGTH_LONG).show();
            return;
        }
        appendLog("正在唤起系统卸载旧版碧蓝航线...");
        Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + TARGET_PKG));
        startActivityForResult(i, REQ_UNINSTALL);
    }

    private void pickApkAndInstall() {
        if (busy) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            requestAllPermissions();
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/vnd.android.package-archive", "application/octet-stream", "*/*"
        });
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK_APK);
        } catch (Exception e) {
            appendLog("打开 APK 选择器失败：" + e.getMessage());
        }
    }

    private void launchApkInstaller(Uri uri, String displayName) {
        setBusy(true);
        executor.execute(() -> {
            try {
                boolean directTried = false;
                try {
                    Intent direct = new Intent(Intent.ACTION_VIEW);
                    direct.setDataAndType(uri, "application/vnd.android.package-archive");
                    direct.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(direct);
                    directTried = true;
                    appendLog("已唤起系统安装器安装：" + displayName + "。安装完成后请勿先点打开，直接返回本助手执行步骤 4！");
                } catch (Exception e) {
                    appendLog("直接唤起安装器受限，正在缓存 APK 后调用内置安装通道...");
                }

                if (!directTried) {
                    File cacheDir = getExternalCacheDir();
                    if (cacheDir == null) cacheDir = getCacheDir();
                    File outApk = new File(cacheDir, "selected_install.apk");
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         OutputStream out = new FileOutputStream(outApk)) {
                        if (in == null) throw new Exception("无法读取所选 APK");
                        byte[] buf = new byte[256 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    Uri contentUri = ApkFileProvider.uriForCacheFile(outApk.getName());
                    Intent install = new Intent(Intent.ACTION_VIEW);
                    install.setDataAndType(contentUri, "application/vnd.android.package-archive");
                    install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(install);
                    appendLog("已通过缓存通道唤起安装器，安装完成后请返回本助手执行步骤 4！");
                }
            } catch (Exception e) {
                appendLog("安装唤起失败：" + e.getMessage());
            } finally {
                setBusy(false);
            }
        });
    }

    private String detectTargetGidPriv(String targetPath) {
        String g = runPrivCmd("stat -c '%g' \"" + targetPath + "\" 2>/dev/null").trim();
        if (g.matches("\\d+") && !g.equals("0")) return g;
        String gParent = runPrivCmd("stat -c '%g' \"" + getEffectiveAndroidDataPath() + "\" 2>/dev/null").trim();
        if (gParent.matches("\\d+") && !gParent.equals("0")) return gParent;
        return "1078";
    }

    private boolean fixOwnershipIfRoot(String targetPath) {
        if (!hasRoot && !isShizukuRoot()) return true;
        int uid = getTargetAppUid();
        if (uid <= 0) {
            appendLog("无法获取 " + TARGET_PKG + " 的 UID（请确认已安装游戏）。");
            return false;
        }
        String gid = detectTargetGidPriv(targetPath);
        String cmd = "chown -R " + uid + ":" + gid + " \"" + targetPath + "\" && " +
                "chmod -R u+rwX,g+rwX \"" + targetPath + "\" && " +
                "(command -v restorecon >/dev/null 2>&1 && restorecon -RF \"" + targetPath + "\" || true) && echo OK || echo FAIL";
        String out = runPrivCmd(cmd).trim();
        if (out.endsWith("OK")) {
            appendLog("已修正底层目录属主与权限：" + targetPath + " -> " + uid + ":" + gid);
            return true;
        }
        appendLog("修正目录属主失败（" + uid + ":" + gid + "）：" + out);
        return false;
    }

    private void runFixOwnershipOnly() {
        if (busy) return;
        if (!guardAndroid11Access("修复目录属主/嵌套")) return;
        if (!hasPrivShell()) {
            appendLog("该功能需要 Root 或 Shizuku 权限。");
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                String targetPath = getEffectiveTargetPath();
                String bakPath = getEffectiveBackupPath();
                String nestedBak = targetPath + "/" + BACKUP_DIR_NAME;
                if (pathIsDir(nestedBak) && !pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                    appendLog("检测到嵌套备份目录，正在自动展平修复...");
                    runPrivCmd("cp -af \"" + nestedBak + "/.\" \"" + targetPath + "/\" && rm -rf \"" + nestedBak + "\"");
                }
                if (pathIsDir(bakPath) && !pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                    appendLog("检测到未迁回的备份目录，正在迁回...");
                    runPrivCmd("rm -rf \"" + targetPath + "\" && mv \"" + bakPath + "\" \"" + targetPath + "\"");
                }
                if (hasRoot || isShizukuRoot()) {
                    fixOwnershipIfRoot(targetPath);
                } else {
                    appendLog("当前为 Shizuku shell(UID=2000) 通道，已检查目录结构与嵌套修复完成。");
                }
                verifyRestoredDataLog(targetPath);
            } finally {
                setBusy(false);
                runOnUiThread(this::refreshStatus);
            }
        });
    }

    // No-reinstall loading-freeze repair: writes REQ-1 manifest + loginbg + cpk files only
    private void runFixLoadingOnly() {
        if (busy) return;
        if (!guardAndroid11Access("修复卡 Loading")) return;
        if (!hasPrivShell() && !hasStoragePermission()) {
            requestAllPermissions();
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                String targetPath = getEffectiveTargetPath();
                String destAbPath = targetPath + "/files/AssetBundles";
                if (!pathIsDir(destAbPath)) {
                    appendLog("未找到 " + destAbPath + "，请先确认游戏数据已就位或已执行步骤 4。");
                    return;
                }
                File stageDir = new File(getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir(), "unfreeze_stage");
                deleteRecursive(stageDir);
                stageDir.mkdirs();

                String[] req1Files = new String[]{
                        "dependencies_patched",
                        "dependencies_patched.meta",
                        "effect/loginbgjp_261119",
                        "originsource/cpk/loginmv20261119.cpk",
                        "originsource/cpk/loginloop20261119.cpk"
                };
                byte[] buf = new byte[128 * 1024];
                for (String rel : req1Files) {
                    File outF = new File(stageDir, rel);
                    File parent = outF.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    try (InputStream in = getAssets().open("overlay/" + rel);
                         OutputStream out = new FileOutputStream(outF)) {
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                }

                // Copy staged REQ-1 files into files/AssetBundles without touching original dependencies/hashes.csv
                if (hasPrivShell()) {
                    String cmd = "cp -af \"" + stageDir.getAbsolutePath() + "/.\" \"" + destAbPath + "/\" && echo OK || echo FAIL";
                    String out = runPrivCmd(cmd).trim();
                    if (!out.endsWith("OK")) {
                        appendLog("免重装修复卡 Loading 写入失败：" + out);
                        return;
                    }
                    if (hasRoot || isShizukuRoot()) {
                        fixOwnershipIfRoot(targetPath);
                    }
                } else {
                    copyDirectory(stageDir, new File(destAbPath));
                }
                deleteRecursive(stageDir);

                // Check disk dependencies size vs 6671735
                String depSizeStr = hasPrivShell()
                        ? runPrivCmd("stat -c '%s' \"" + destAbPath + "/dependencies\" 2>/dev/null").trim()
                        : String.valueOf(new File(destAbPath, "dependencies").length());
                appendLog("免重装修复卡 Loading 完成！已补齐 dependencies_patched、loginbgjp_261119 及动态登录视频（未改动原版 dependencies，当前原版 dependencies=" + depSizeStr + " B）。");
                if (!depSizeStr.equals("6671735") && !depSizeStr.isEmpty() && !depSizeStr.equals("0")) {
                    appendLog("提示：检测到官方热更已更新 dependencies 大小（" + depSizeStr + " != 6671735），新版游戏会自动安全回退默认登录图且不会卡 Loading。");
                }
                verifyRestoredDataLog(targetPath);
                runOnUiThread(() -> Toast.makeText(this, "卡 Loading 修复完成，可直接启动游戏！", Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                appendLog("修复卡 Loading 异常：" + e.getMessage());
            } finally {
                setBusy(false);
                runOnUiThread(this::refreshStatus);
            }
        });
    }

    private void runStep4RestoreAndApply(final boolean doRestore) {
        if (busy) return;
        if (!guardAndroid11Access("步骤 4 恢复与写入")) return;
        if (!hasPrivShell() && !hasStoragePermission()) {
            requestAllPermissions();
            return;
        }
        if (getInstalledGameVersion() == null) {
            appendLog("尚未检测到已安装的碧蓝航线，请先完成步骤 3 安装修改版 APK。");
            Toast.makeText(this, "请先安装新版游戏 APK", Toast.LENGTH_LONG).show();
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                String targetPath = getEffectiveTargetPath();
                String bakPath = getEffectiveBackupPath();
                String detectedGid = (hasRoot || isShizukuRoot()) ? detectTargetGidPriv(targetPath) : "1078";

                if (doRestore && pathIsDir(bakPath)) {
                    appendLog("正在将备份数据迁回 " + targetPath + " ...");
                    boolean restored;
                    if (hasPrivShell()) {
                        String cmd = "rm -rf \"" + targetPath + "\" && mv \"" + bakPath + "\" \"" + targetPath + "\" && [ -s \"" + targetPath + "/files/hashes.csv\" ] && echo OK || echo FAIL";
                        restored = runPrivCmd(cmd).trim().endsWith("OK");
                    } else {
                        File target = new File(targetPath);
                        File bak = new File(bakPath);
                        if (target.exists()) deleteRecursive(target);
                        restored = bak.renameTo(target);
                    }
                    if (!restored) {
                        appendLog("迁回备份数据失败！请点「生成检测报告」查看具体原因，切勿删除 " + BACKUP_DIR_NAME + "。");
                        return;
                    }
                    appendLog("数据迁回完成！");
                }

                // Stage overlay files to our app's external cache dir (readable by both Root & Shizuku shell uid=2000!)
                File extCache = getExternalCacheDir();
                if (extCache == null) extCache = getCacheDir();
                File stageDir = new File(extCache, "overlay_stage");
                deleteRecursive(stageDir);
                stageDir.mkdirs();

                int stagedCount = (customOverlayTreeUri == null)
                        ? stageBuiltInOverlay(stageDir)
                        : stageCustomOverlayTree(customOverlayTreeUri, stageDir);

                if (stagedCount <= 0) {
                    appendLog("差异来源中没有可写入的文件，已中止。");
                    return;
                }

                String destAbPath = targetPath + "/files/AssetBundles";
                appendLog("正在写入 " + stagedCount + " 个差异文件至 AssetBundles...");

                if (hasPrivShell()) {
                    StringBuilder cmd = new StringBuilder();
                    cmd.append("mkdir -p \"").append(destAbPath).append("\" && ");
                    cmd.append("cp -af \"").append(stageDir.getAbsolutePath()).append("/.\" \"").append(destAbPath).append("/\"");
                    if (hasRoot || isShizukuRoot()) {
                        int uid = getTargetAppUid();
                        if (uid > 0) {
                            cmd.append(" && chown -R ").append(uid).append(":").append(detectedGid).append(" \"").append(targetPath).append("\"");
                            cmd.append(" && chmod -R u+rwX,g+rwX \"").append(targetPath).append("\"");
                            cmd.append(" && (command -v restorecon >/dev/null 2>&1 && restorecon -RF \"").append(targetPath).append("\" || true)");
                        }
                    }
                    cmd.append(" && echo OK || echo FAIL");
                    String out = runPrivCmd(cmd.toString());
                    if (!out.trim().endsWith("OK")) {
                        appendLog("写入差异文件失败：" + out);
                        return;
                    }
                    appendLog("已通过 " + (hasRoot ? "Root" : "Shizuku") + " 通道写入 " + stagedCount + " 个差异文件！");
                } else {
                    File destAbDir = new File(destAbPath);
                    if (!destAbDir.exists()) destAbDir.mkdirs();
                    int copied = copyDirectory(stageDir, destAbDir);
                    appendLog("已写入 " + copied + " 个差异文件至游戏目录。");
                }

                deleteRecursive(stageDir);
                verifyRestoredDataLog(targetPath);
                appendLog("全部完成！现在可以点击「启动游戏」。");
                runOnUiThread(() -> Toast.makeText(this, "替换完成，可直接启动游戏！", Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                appendLog("步骤 4 异常：" + e.getMessage());
            } finally {
                setBusy(false);
                runOnUiThread(this::refreshStatus);
            }
        });
    }

    private void verifyRestoredDataLog(String targetPath) {
        boolean hasHashes = pathIsFileNonEmpty(targetPath + "/files/hashes.csv");
        boolean hasVer = pathIsFileNonEmpty(targetPath + "/files/version.txt");
        boolean hasDep = pathIsFileNonEmpty(targetPath + "/files/AssetBundles/dependencies");
        boolean hasDepPatched = pathIsFileNonEmpty(targetPath + "/files/AssetBundles/dependencies_patched");
        appendLog("核验结果：hashes.csv=" + (hasHashes ? "OK" : "缺失!") +
                ", version.txt=" + (hasVer ? "OK" : "缺失!") +
                ", dependencies=" + (hasDep ? "OK" : "缺失!") +
                ", dependencies_patched=" + (hasDepPatched ? "OK" : "缺失!"));
    }

    private void runDiagnosticReport() {
        if (busy) return;
        setBusy(true);
        executor.execute(() -> {
            try {
                updateShizukuState();
                StringBuilder r = new StringBuilder();
                String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                r.append("===== 碧蓝航线换包助手诊断报告 (v").append(APP_VERSION).append(") =====\n");
                r.append("时间: ").append(now).append("\n");
                r.append("设备: ").append(Build.BRAND).append(" ").append(Build.MODEL)
                 .append(" | Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
                r.append("ABI: ").append(Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown").append("\n");
                r.append("权限: hasRoot=").append(hasRoot)
                 .append(", useDataMediaRoot=").append(useDataMediaRoot)
                 .append(", shizukuReady=").append(shizukuBinderReady)
                 .append(", shizukuGranted=").append(shizukuGranted)
                 .append(", shizukuUid=").append(shizukuUid)
                 .append(", MANAGE_EXT_STORAGE=").append(hasStoragePermission())
                 .append("\n");

                String ver = getInstalledGameVersion();
                int appUid = getTargetAppUid();
                r.append("游戏包(").append(TARGET_PKG).append("): ").append(ver != null ? ver : "未安装")
                 .append(" | appUid=").append(appUid).append("\n");

                List<String> issues = new ArrayList<>();
                String targetPath = getEffectiveTargetPath();
                String bakPath = getEffectiveBackupPath();

                r.append("\n--- 目录状态 ---\n");
                r.append("有效路径: ").append(targetPath).append("\n");

                if (hasPrivShell()) {
                    String statTarget = runPrivCmd("stat -c '%u:%g %a %n' \"" + targetPath + "\" \"" + targetPath + "/files\" \"" + targetPath + "/files/hashes.csv\" \"" + targetPath + "/files/AssetBundles\" 2>&1").trim();
                    r.append("目录 stat:\n").append(statTarget).append("\n");

                    if (hasRoot || isShizukuRoot()) {
                        String dirUid = runPrivCmd("stat -c '%u' \"" + targetPath + "\" 2>/dev/null").trim();
                        if (appUid > 0 && dirUid.matches("\\d+") && !dirUid.equals(String.valueOf(appUid))) {
                            issues.add("目录属主 UID(" + dirUid + ") 与当前游戏 UID(" + appUid + ") 不一致 -> 点「修复目录属主/嵌套」即可修复！");
                        }
                    }

                    String bakStat = runPrivCmd("[ -d \"" + bakPath + "\" ] && ls -ld \"" + bakPath + "\" || echo NONE").trim();
                    r.append("备份目录: ").append(bakStat).append("\n");
                    if (!bakStat.equals("NONE")) {
                        issues.add("备份目录 " + BACKUP_DIR_NAME + " 仍存在（尚未迁回）！");
                    }

                    String duOut = runPrivCmd("du -sh \"" + targetPath + "\" \"" + targetPath + "/files/AssetBundles\" 2>/dev/null").trim();
                    r.append("目录占用:\n").append(duOut).append("\n");

                    String verTxt = runPrivCmd("cat \"" + targetPath + "/files/version.txt\" 2>/dev/null").trim();
                    r.append("version.txt=[").append(verTxt).append("]\n");
                    if (verTxt.isEmpty()) issues.add("files/version.txt 缺失或为空！");

                    String hashesList = runPrivCmd("ls -la \"" + targetPath + "/files/\"hashes*.csv 2>&1").trim();
                    r.append("\n--- 校验文件 ---\n").append(hashesList).append("\n");
                    if (!pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                        issues.add("files/hashes.csv 缺失或为空（游戏会触发 17GB 完整下载）！");
                    }

                    String abInfo = runPrivCmd(
                            "echo \"AssetBundles子项数=$(ls \"" + targetPath + "/files/AssetBundles\" 2>/dev/null | wc -l)\"; " +
                            "echo \"gallerypic文件数=$(ls \"" + targetPath + "/files/AssetBundles/gallerypic\" 2>/dev/null | wc -l)\"; " +
                            "ls -la \"" + targetPath + "/files/AssetBundles/dependencies\"* \"" + targetPath + "/files/AssetBundles/effect/loginbgjp_261119\" \"" + targetPath + "/files/AssetBundles/clutter/logo\" 2>&1; " +
                            "echo \"meta=[$(cat \"" + targetPath + "/files/AssetBundles/dependencies_patched.meta\" 2>/dev/null)]\""
                    ).trim();
                    r.append("\n--- 关键 AssetBundles ---\n").append(abInfo).append("\n");
                } else {
                    issues.add("当前无 Root 且未授权 Shizuku，Android " + Build.VERSION.RELEASE + " 禁止普通应用访问 Android/data！请先激活并授权 Shizuku 后再点生成检测报告。");
                }

                StringBuilder finalReport = new StringBuilder();
                finalReport.append("【自动诊断结论】\n");
                if (issues.isEmpty()) {
                    finalReport.append("• 目录、权限与关键校验文件状态正常。\n");
                } else {
                    for (String is : issues) finalReport.append("• [异常] ").append(is).append("\n");
                }
                finalReport.append("\n").append(r);
                String reportStr = finalReport.toString();

                String savedPath = null;
                try {
                    File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (dlDir != null) {
                        if (!dlDir.exists()) dlDir.mkdirs();
                        File outF = new File(dlDir, "al_diag_report.txt");
                        try (OutputStream os = new FileOutputStream(outF)) {
                            os.write(reportStr.getBytes("UTF-8"));
                        }
                        savedPath = outF.getAbsolutePath();
                    }
                } catch (Exception ignored) {}

                final String finalSaved = savedPath;
                runOnUiThread(() -> {
                    try {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("al_diag_report", reportStr));
                    } catch (Exception ignored) {}
                    appendLog("\n" + reportStr);
                    if (finalSaved != null) appendLog("诊断报告已复制到剪贴板，并已保存至：" + finalSaved);
                    Toast.makeText(MainActivity.this, "检测报告已复制到剪贴板！", Toast.LENGTH_LONG).show();
                });
            } catch (Exception e) {
                appendLog("生成诊断报告异常：" + e.getMessage());
            } finally {
                setBusy(false);
            }
        });
    }

    private int stageBuiltInOverlay(File stageDir) throws Exception {
        List<String> relPaths = new ArrayList<>();
        try (InputStream is = getAssets().open("overlay_manifest.txt");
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
            try (InputStream in = getAssets().open("overlay/" + rel);
                 OutputStream out = new FileOutputStream(outFile)) {
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            count++;
        }
        appendLog("已准备内置差异包（" + count + " 个文件）。");
        return count;
    }

    private int stageCustomOverlayTree(Uri treeUri, File stageDir) throws Exception {
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        int count = copySafTreeRecursive(treeUri, rootDocId, "", stageDir);
        File maybeAb = new File(stageDir, "AssetBundles");
        if (maybeAb.exists() && maybeAb.isDirectory()) {
            File[] children = stageDir.listFiles();
            if (children != null && children.length == 1) {
                File tmp = new File(stageDir.getParentFile(), "overlay_unwrap_tmp");
                deleteRecursive(tmp);
                maybeAb.renameTo(tmp);
                deleteRecursive(stageDir);
                tmp.renameTo(stageDir);
            }
        }
        appendLog("已从自定义差异文件夹读取 " + count + " 个文件。");
        return count;
    }

    private int copySafTreeRecursive(Uri treeUri, String parentDocId, String relPrefix, File stageDir) throws Exception {
        int count = 0;
        ContentResolver cr = getContentResolver();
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
                if (name == null || name.isEmpty()) continue;
                String rel = relPrefix.isEmpty() ? name : (relPrefix + "/" + name);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    count += copySafTreeRecursive(treeUri, docId, rel, stageDir);
                } else {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    File outFile = new File(stageDir, rel);
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    try (InputStream in = cr.openInputStream(docUri);
                         OutputStream out = new FileOutputStream(outFile)) {
                        if (in != null) {
                            byte[] buf = new byte[128 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                            count++;
                        }
                    }
                }
            }
        }
        return count;
    }

    private int copyDirectory(File src, File dst) throws Exception {
        int count = 0;
        File[] files = src.listFiles();
        if (files == null) return 0;
        byte[] buf = new byte[128 * 1024];
        for (File f : files) {
            File outF = new File(dst, f.getName());
            if (f.isDirectory()) {
                if (!outF.exists()) outF.mkdirs();
                count += copyDirectory(f, outF);
            } else {
                try (InputStream in = new FileInputStream(f);
                     OutputStream out = new FileOutputStream(outF)) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    count++;
                }
            }
        }
        return count;
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] ch = f.listFiles();
            if (ch != null) {
                for (File c : ch) deleteRecursive(c);
            }
        }
        f.delete();
    }

    private int getTargetAppUid() {
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(TARGET_PKG, 0);
            return ai.uid;
        } catch (Exception e) {
            return -1;
        }
    }

    private void launchTargetGame() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(TARGET_PKG);
        if (launch != null) {
            startActivity(launch);
        } else {
            Toast.makeText(this, "未找到已安装的碧蓝航线", Toast.LENGTH_SHORT).show();
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        return last != null ? last : uri.toString();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_OVERLAY_DIR && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            customOverlayTreeUri = uri;
            customOverlayLabel = uri.getLastPathSegment();
            updateOverlaySourceText();
            appendLog("已选择自定义差异文件夹：" + customOverlayLabel);
        } else if (requestCode == REQ_PICK_APK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            selectedApkUri = data.getData();
            selectedApkName = queryDisplayName(selectedApkUri);
            tvSelectedApk.setText("已选 APK：" + selectedApkName);
            launchApkInstaller(selectedApkUri, selectedApkName);
        } else if (requestCode == REQ_UNINSTALL) {
            refreshStatus();
            if (getInstalledGameVersion() == null) {
                appendLog("步骤 2 完成！旧版已卸载，请继续执行步骤 3 选择并安装修改版 APK。");
            } else {
                appendLog("旧版尚未卸载完成，如需继续请重新点击步骤 2。");
            }
        }
    }
}
