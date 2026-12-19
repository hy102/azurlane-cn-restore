package com.al.swaphelper;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {

    private static final String APP_VERSION = "2.0.5";
    private static final String PREFS_NAME = "al_swap_helper_prefs";
    private static final String KEY_MIRROR = "custom_mirror";
    private static final String KEY_JMBQ_UNLOCKED = "jmbq_unlocked";
    private static final String UNLOCK_PWD_SHA256 = "b7ab30a912521ac36e433a5cfc8b5c1037884487af45ae5311ced235ee77faef";

    private static final int REQ_STORAGE_PERM = 1001;
    private static final int REQ_PICK_APK_INSTALL = 1002;
    private static final int REQ_PICK_OVERLAY_DIR = 1003;
    private static final int REQ_UNINSTALL = 1004;
    private static final int REQ_SHIZUKU_PERM = 1005;
    private static final int REQ_PICK_APK_REPACK = 1006;
    private static final int REQ_PICK_JMBQ_ZIP = 1007;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final List<View> busyControls = new ArrayList<>();
    private final StringBuilder logBuf = new StringBuilder();

    private PrivShell shell;
    private GameDataManager dataMgr;
    private RepoManager repoMgr;
    private ApkRepacker repacker;
    private SharedPreferences prefs;

    private volatile boolean busy = false;

    // UI views
    private TextView tvStatus;
    private TextView tvOverlaySource;
    private TextView tvRepackSource;
    private TextView tvRepackProgress;
    private ProgressBar pbRepack;
    private TextView tvSelectedApk;
    private TextView tvLog;
    private ScrollView logScroll;
    private Button btnShizukuPerm;
    private Button btnGrantPerm;

    // Hidden JMBQ section
    private LinearLayout jmbqPanel;
    private CheckBox cbIncludeJmbq;
    private TextView tvJmbqSource;
    private int versionTapCount = 0;
    private long lastVersionTapMs = 0;

    // Overlay / Patch state
    private final List<RepoManager.PackInfo> remotePacks = new ArrayList<>();
    private RepoManager.PackInfo selectedRemotePack = null;
    private RepoManager.HelperReleaseInfo latestHelperRelease = null;
    private boolean updatePromptShown = false;
    private Uri customOverlayTreeUri = null;
    private String customOverlayLabel = null;
    private int builtInOverlayCount = 14;

    // Local repack source state: true = use installed base.apk, false = use repackSrcUri
    private boolean useInstalledBaseApk = true;
    private Uri repackSrcUri = null;
    private String repackSrcName = null;
    private File lastBuiltApk = null;

    // Optional local JMBQ zip override
    private Uri localJmbqZipUri = null;
    private String localJmbqZipName = null;

    private final Shizuku.OnBinderReceivedListener shizukuBinderListener = () ->
            executor.execute(() -> {
                shell.updateShizukuState();
                refreshStatusAsync();
            });

    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener = (requestCode, grantResult) -> {
        if (requestCode == REQ_SHIZUKU_PERM) {
            executor.execute(() -> {
                shell.probeChannelsBlocking();
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    appendLog("Shizuku 授权成功（UID=" + shell.getShizukuUid() + "），Android/data 读写通道已就绪！");
                } else {
                    appendLog("Shizuku 授权被拒绝，请重新点击授权。");
                }
                refreshStatusAsync();
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        shell = new PrivShell();
        dataMgr = new GameDataManager(this, shell);
        repoMgr = new RepoManager(this);
        repoMgr.setCustomMirrorPrefix(prefs.getString(KEY_MIRROR, ""));
        repacker = new ApkRepacker(this);
        builtInOverlayCount = dataMgr.countBuiltInOverlayFiles();

        buildUi();
        try {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener);
            Shizuku.addRequestPermissionResultListener(shizukuPermListener);
        } catch (Throwable ignored) {}

        executor.execute(() -> {
            shell.probeChannelsBlocking();
            refreshStatusAsync();
        });
        fetchRemoteIndexAsync(true);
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
        refreshStatusAsync();
    }

    private <T extends View> T trackBusy(T v) {
        busyControls.add(v);
        return v;
    }

    private void buildUi() {
        UiKit ui = new UiKit(this);
        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setBackgroundColor(0xFF0F1622);
        rootScroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(ui.dp(14), ui.dp(18), ui.dp(14), ui.dp(24));
        rootScroll.addView(root);

        // Header + clickable version text (30 taps to unlock hidden option)
        TextView header = new TextView(this);
        header.setText("碧蓝航线 · 免重下换包与本地打包助手");
        header.setTextColor(Color.WHITE);
        header.setTextSize(18);
        header.setTypeface(null, Typeface.BOLD);
        header.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(header);

        TextView tvVersion = new TextView(this);
        tvVersion.setText("v" + APP_VERSION);
        tvVersion.setTextColor(0xFF94A3B8);
        tvVersion.setTextSize(12);
        tvVersion.setGravity(Gravity.CENTER_HORIZONTAL);
        tvVersion.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(10));
        tvVersion.setOnClickListener(v -> onVersionTapped());
        root.addView(tvVersion);

        // Card 1: Status & Permission
        LinearLayout statusCard = ui.makeCard(root, "一、当前状态与权限通道（Root / Shizuku）");
        tvStatus = new TextView(this);
        tvStatus.setTextColor(0xFFDDE7F5);
        tvStatus.setTextSize(13);
        tvStatus.setLineSpacing(ui.dp(3), 1.0f);
        tvStatus.setText("正在检测设备通道与游戏状态...");
        statusCard.addView(tvStatus);

        btnShizukuPerm = ui.makeBtn("授权 Shizuku", 0xFF0284C7, v -> requestShizukuPermission());
        btnGrantPerm = ui.makeBtn("存储/安装权限", 0xFF2D6CDF, v -> requestAllPermissions());
        Button btnRefresh = ui.makeBtn("刷新", 0xFF334155, v -> executor.execute(() -> {
            shell.probeChannelsBlocking();
            refreshStatusAsync();
        }));
        ui.makeRow(statusCard, 8, new View[]{btnShizukuPerm, btnGrantPerm, btnRefresh}, new float[]{1f, 1f, 0.55f});

        // Card 2: Versioned Overlay & Patch Source (GitHub Release + Mirror + Built-in fallback)
        LinearLayout ovCard = ui.makeCard(root, "二、仓库版本与差异文件来源（内置镜像加速）");
        tvOverlaySource = new TextView(this);
        tvOverlaySource.setTextColor(0xFF93E5AB);
        tvOverlaySource.setTextSize(13);
        ovCard.addView(tvOverlaySource);
        updateOverlaySourceText();

        Button btnFetchIdx = trackBusy(ui.makeBtn("检查仓库更新", 0xFF0284C7, v -> fetchRemoteIndexAsync(false)));
        Button btnPickVer = trackBusy(ui.makeBtn("选择仓库版本", 0xFF2563EB, v -> showPackPickerDialog()));
        Button btnMirror = trackBusy(ui.makeBtn("镜像设置", 0xFF334155, v -> showMirrorDialog()));
        ui.makeRow(ovCard, 8, new View[]{btnFetchIdx, btnPickVer, btnMirror}, new float[]{1f, 1f, 0.8f});

        Button btnPickDir = trackBusy(ui.makeBtn("选择自定义差异文件夹", 0xFF475569, v -> pickCustomOverlayFolder()));
        Button btnResetOv = trackBusy(ui.makeBtn("切回离线内置包", 0xFF334155, v -> {
            customOverlayTreeUri = null;
            customOverlayLabel = null;
            selectedRemotePack = null;
            updateOverlaySourceText();
            appendLog("已切回离线内置差异包（" + builtInOverlayCount + " 个文件）。");
        }));
        ui.makeRow(ovCard, 6, new View[]{btnPickDir, btnResetOv}, new float[]{1.15f, 0.85f});

        // Card 3: On-device APK Repack & Sign
        LinearLayout repackCard = ui.makeCard(root, "三、本地打包修改版 APK（无需重下 2 GB 安装包）");
        tvRepackSource = new TextView(this);
        tvRepackSource.setTextColor(0xFFCBD5E1);
        tvRepackSource.setTextSize(12);
        tvRepackSource.setText("源 APK：自动读取本机已装游戏 base.apk（支持官方原版与已装修改版）");
        repackCard.addView(tvRepackSource);

        Button btnUseInstalled = trackBusy(ui.makeBtn("用本机已装 APK", 0xFF0E7490, v -> {
            useInstalledBaseApk = true;
            repackSrcUri = null;
            repackSrcName = null;
            updateRepackSourceText();
            appendLog("已切换为读取本机已装碧蓝航线 base.apk 作为打包基底。");
        }));
        Button btnPickRepackApk = trackBusy(ui.makeBtn("手动选择本地 APK", 0xFF1D4ED8, v -> pickApkForAction(REQ_PICK_APK_REPACK)));
        ui.makeRow(repackCard, 8, new View[]{btnUseInstalled, btnPickRepackApk}, new float[]{1f, 1f});

        // Hidden JMBQ 3.4.0 panel (invisible until unlocked via 30 taps + password)
        jmbqPanel = new LinearLayout(this);
        jmbqPanel.setOrientation(LinearLayout.VERTICAL);
        jmbqPanel.setBackground(ui.roundBg(0xFF271E38, 8));
        jmbqPanel.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        jlp.topMargin = ui.dp(8);
        jmbqPanel.setLayoutParams(jlp);

        cbIncludeJmbq = new CheckBox(this);
        cbIncludeJmbq.setText("附加打包 JMBQ 3.4.0（从 JMBQ01/azurlan 拉取原版包并汇编）");
        cbIncludeJmbq.setTextColor(0xFFE9D5FF);
        cbIncludeJmbq.setTextSize(12);
        jmbqPanel.addView(cbIncludeJmbq);

        tvJmbqSource = new TextView(this);
        tvJmbqSource.setTextColor(0xFFC4B5FD);
        tvJmbqSource.setTextSize(11);
        tvJmbqSource.setText("JMBQ 来源：在线拉取 JMBQ01/azurlan (MOD_MENU_3.4.0.zip)");
        jmbqPanel.addView(tvJmbqSource);

        Button btnPickJmbq = trackBusy(ui.makeBtn("自选本地 JMBQ 包", 0xFF6D28D9, v -> pickApkForAction(REQ_PICK_JMBQ_ZIP)));
        Button btnHideJmbq = trackBusy(ui.makeBtn("重新隐藏", 0xFF475569, v -> {
            prefs.edit().putBoolean(KEY_JMBQ_UNLOCKED, false).apply();
            cbIncludeJmbq.setChecked(false);
            localJmbqZipUri = null;
            localJmbqZipName = null;
            jmbqPanel.setVisibility(View.GONE);
            appendLog("已重新隐藏 JMBQ 附加打包选项。");
        }));
        ui.makeRow(jmbqPanel, 6, new View[]{btnPickJmbq, btnHideJmbq}, new float[]{1.2f, 0.8f});
        jmbqPanel.setVisibility(prefs.getBoolean(KEY_JMBQ_UNLOCKED, false) ? View.VISIBLE : View.GONE);
        repackCard.addView(jmbqPanel);

        pbRepack = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pbRepack.setMax(100);
        pbRepack.setProgress(0);
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(14));
        pblp.topMargin = ui.dp(8);
        pbRepack.setLayoutParams(pblp);
        repackCard.addView(pbRepack);

        tvRepackProgress = new TextView(this);
        tvRepackProgress.setTextColor(0xFF94A3B8);
        tvRepackProgress.setTextSize(11);
        tvRepackProgress.setText("就绪：等待开始打包");
        repackCard.addView(tvRepackProgress);

        Button btnStartRepack = trackBusy(ui.makeBtn("开始本地打包并签名（保留原调试证书可覆盖更新）", 0xFF15803D, v -> runLocalRepack(false)));
        repackCard.addView(btnStartRepack);

        Button btnRepackInstall = trackBusy(ui.makeBtn("打包完成后直接安装", 0xFF047857, v -> runLocalRepack(true)));
        Button btnInstallBuilt = trackBusy(ui.makeBtn("安装上次打包产物", 0xFF334155, v -> installLastBuiltApk()));
        ui.makeRow(repackCard, 6, new View[]{btnRepackInstall, btnInstallBuilt}, new float[]{1.1f, 0.9f});

        // Card 4: 4-Step Swap Wizard
        LinearLayout stepCard = ui.makeCard(root, "四、免重下保数据换包步骤（首次从官方版换包必用）");
        stepCard.addView(trackBusy(ui.makeBtn("步骤 1 · 备份现有游戏数据（瞬时平移，不占空间）", 0xFF0E7490, v -> runStep1Backup())));
        stepCard.addView(trackBusy(ui.makeBtn("步骤 2 · 卸载当前旧版游戏（未备份自动拦截）", 0xFFB45309, v -> runStep2Uninstall())));

        tvSelectedApk = new TextView(this);
        tvSelectedApk.setTextColor(0xFFCBD5E1);
        tvSelectedApk.setTextSize(12);
        tvSelectedApk.setText("若已用上方本地打包或已有现成 APK，可直接点击步骤 3 安装");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = ui.dp(6);
        tvSelectedApk.setLayoutParams(slp);
        stepCard.addView(tvSelectedApk);

        stepCard.addView(trackBusy(ui.makeBtn("步骤 3 · 选择修改版 APK 文件并安装", 0xFF1D4ED8, v -> pickApkForAction(REQ_PICK_APK_INSTALL))));
        stepCard.addView(trackBusy(ui.makeBtn("步骤 4 · 恢复数据、修正权限并写入差异文件", 0xFF15803D, v -> runStep4RestoreAndApply(true))));

        Button btnOnlyOv = trackBusy(ui.makeBtn("仅写入差异文件", 0xFF334155, v -> runStep4RestoreAndApply(false)));
        Button btnLaunch = trackBusy(ui.makeBtn("启动游戏", 0xFF0F766E, v -> launchTargetGame()));
        ui.makeRow(stepCard, 8, new View[]{btnOnlyOv, btnLaunch}, new float[]{1.15f, 0.85f});

        // Card 5: Repair & Diagnostics
        LinearLayout diagCard = ui.makeCard(root, "五、权限修复与问题诊断");
        Button btnFixPerm = trackBusy(ui.makeBtn("修复目录属主/嵌套", 0xFF6D28D9, v -> runFixOwnershipOnly()));
        Button btnDiag = trackBusy(ui.makeBtn("生成检测报告并复制", 0xFF0284C7, v -> runDiagnosticReport()));
        ui.makeRow(diagCard, 0, new View[]{btnFixPerm, btnDiag}, new float[]{0.9f, 1.1f});

        // Card 6: Log
        LinearLayout logCard = ui.makeCard(root, "六、执行日志");
        logScroll = new ScrollView(this);
        logScroll.setBackground(ui.roundBg(0xFF0B101A, 8));
        logScroll.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        logScroll.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(200)));

        tvLog = new TextView(this);
        tvLog.setTextColor(0xFFB8C7DC);
        tvLog.setTextSize(12);
        tvLog.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(tvLog);
        logCard.addView(logScroll);

        setContentView(rootScroll);
        appendLog("助手 v" + APP_VERSION + " 已就绪：支持仓库版本更新、本地流式打包签名、以及 Root/Shizuku 免重下换包。");
    }

    // -------------------------------------------------------------------------
    // Hidden JMBQ unlock: 30 taps on version text -> password dialog
    // -------------------------------------------------------------------------
    private void onVersionTapped() {
        long now = System.currentTimeMillis();
        if (now - lastVersionTapMs > 3000) {
            versionTapCount = 0;
        }
        lastVersionTapMs = now;
        versionTapCount++;
        if (versionTapCount >= 30) {
            versionTapCount = 0;
            showUnlockPasswordDialog();
        }
    }

    private void showUnlockPasswordDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("请输入口令");
        new AlertDialog.Builder(this)
                .setTitle("高级选项验证")
                .setView(input)
                .setPositiveButton("确认", (d, w) -> {
                    String pwd = input.getText().toString().trim();
                    if (UNLOCK_PWD_SHA256.equalsIgnoreCase(IoUtils.sha256String(pwd))) {
                        prefs.edit().putBoolean(KEY_JMBQ_UNLOCKED, true).apply();
                        jmbqPanel.setVisibility(View.VISIBLE);
                        appendLog("已解锁隐藏选项：附加打包 JMBQ 3.4.0（拉取自 JMBQ01/azurlan）。");
                        Toast.makeText(this, "已解锁隐藏打包选项", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "口令错误", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // -------------------------------------------------------------------------
    // Remote repo index & mirror config
    // -------------------------------------------------------------------------
    private int getSelfVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private void fetchRemoteIndexAsync(boolean silent) {
        if (!silent && busy) return;
        executor.execute(() -> {
            try {
                if (!silent) appendLog("正在从公开仓库拉取差异/补丁与助手版本索引...");
                RepoManager.IndexResult res = repoMgr.fetchIndex();
                List<RepoManager.PackInfo> list = res.packs;
                synchronized (remotePacks) {
                    remotePacks.clear();
                    remotePacks.addAll(list);
                    if (!list.isEmpty() && selectedRemotePack == null && customOverlayTreeUri == null) {
                        selectedRemotePack = list.get(0);
                    }
                }
                latestHelperRelease = res.helper;
                runOnUiThread(this::updateOverlaySourceText);
                appendLog("仓库索引同步成功：共 " + list.size() + " 个补丁版本，最新为 " + (list.isEmpty() ? "无" : list.get(0).tag));

                if (res.helper != null && res.helper.versionCode > getSelfVersionCode()) {
                    appendLog("发现换包助手新版本 v" + res.helper.version + "（当前 v" + APP_VERSION + "）！");
                    if (!silent || !updatePromptShown) {
                        updatePromptShown = true;
                        runOnUiThread(() -> showHelperUpdateDialog(res.helper));
                    }
                } else if (!silent && res.helper != null) {
                    appendLog("当前换包助手已是最新版本（v" + APP_VERSION + "）。");
                }
            } catch (Exception e) {
                if (!silent) appendLog("拉取仓库索引失败：" + e.getMessage());
            }
        });
    }

    private void showHelperUpdateDialog(final RepoManager.HelperReleaseInfo info) {
        String msg = "当前版本：v" + APP_VERSION + "\n"
                + "最新版本：v" + info.version + " (" + info.date + ")\n"
                + "安装包大小：" + (info.apk.size > 0 ? IoUtils.formatBytes(info.apk.size) : "未知") + "\n\n"
                + "更新内容：\n" + info.notes + "\n\n"
                + "是否立即下载并更新换包助手？";
        new AlertDialog.Builder(this)
                .setTitle("发现换包助手新版本 v" + info.version)
                .setMessage(msg)
                .setPositiveButton("立即更新", (d, w) -> runHelperSelfUpdate(info))
                .setNegativeButton("稍后再说", null)
                .show();
    }

    private void runHelperSelfUpdate(final RepoManager.HelperReleaseInfo info) {
        if (busy) return;
        if (Build.VERSION.SDK_INT >= 26 && !shell.hasPrivShell() && !getPackageManager().canRequestPackageInstalls()) {
            appendLog("自动更新需要「安装未知应用」权限，请先授权后再重试。");
            requestAllPermissions();
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                appendLog("开始下载换包助手 v" + info.version + " ...");
                updateRepackProgress(5, "正在下载换包助手 v" + info.version + " ...");
                File apkFile = repoMgr.ensureHelperApkDownloaded(info, (done, tot, st) -> {
                    int pct = (tot > 0) ? (int) (5 + (done * 85L) / tot) : 50;
                    updateRepackProgress(pct, "助手更新 · " + st);
                });
                updateRepackProgress(95, "校验通过，正在安装换包助手 v" + info.version + " ...");
                appendLog("换包助手 v" + info.version + " 下载并 SHA-256 校验通过，正在启动安装...");
                ApkInstaller.installApkFile(MainActivity.this, shell, apkFile, new ApkInstaller.InstallCallback() {
                    @Override public void onLog(String msg) { appendLog(msg); }
                    @Override public void onDone(boolean success, String message) {
                        appendLog(message);
                        updateRepackProgress(success ? 100 : 0, success ? "助手更新完成！" : "助手更新未完成");
                        setBusy(false);
                    }
                });
            } catch (Exception e) {
                appendLog("助手自动更新失败：" + e.getMessage());
                updateRepackProgress(0, "助手更新失败：" + e.getMessage());
                setBusy(false);
            }
        });
    }

    private void showPackPickerDialog() {
        final List<RepoManager.PackInfo> snapshot;
        synchronized (remotePacks) {
            snapshot = new ArrayList<>(remotePacks);
        }
        if (snapshot.isEmpty()) {
            Toast.makeText(this, "尚未拉取到仓库版本，请先点击「检查仓库更新」", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[snapshot.size()];
        for (int i = 0; i < snapshot.size(); i++) {
            RepoManager.PackInfo p = snapshot.get(i);
            labels[i] = p.tag + " (" + p.date + ")\n" + p.notes;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择仓库差异与补丁版本")
                .setItems(labels, (d, which) -> {
                    selectedRemotePack = snapshot.get(which);
                    customOverlayTreeUri = null;
                    customOverlayLabel = null;
                    updateOverlaySourceText();
                    appendLog("已切换至仓库版本：" + selectedRemotePack.tag + "（" + selectedRemotePack.notes + "）");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showMirrorDialog() {
        EditText input = new EditText(this);
        input.setText(repoMgr.getCustomMirrorPrefix());
        input.setHint("留空使用内置镜像轮询，例如 https://ghfast.top/");
        new AlertDialog.Builder(this)
                .setTitle("自定义 GitHub 镜像前缀")
                .setMessage("已内置 ghfast.top / gh-proxy.com / mirror.ghproxy.com 自动轮询；如需指定其它镜像可填写前缀：")
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    String val = input.getText().toString().trim();
                    prefs.edit().putString(KEY_MIRROR, val).apply();
                    repoMgr.setCustomMirrorPrefix(val);
                    appendLog(val.isEmpty() ? "已恢复内置镜像自动轮询。" : ("已设置自定义镜像前缀：" + val));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // -------------------------------------------------------------------------
    // Local APK Repack & Sign
    // -------------------------------------------------------------------------
    private void runLocalRepack(final boolean autoInstall) {
        if (busy) return;
        final RepoManager.PackInfo pack = selectedRemotePack;
        if (pack == null || pack.patchAsset == null) {
            appendLog("尚未选定包含 APK 补丁载荷的仓库版本，请先点击「检查仓库更新」。");
            Toast.makeText(this, "请先拉取仓库版本索引", Toast.LENGTH_LONG).show();
            return;
        }
        final boolean includeJmbq = (jmbqPanel.getVisibility() == View.VISIBLE && cbIncludeJmbq.isChecked());

        setBusy(true);
        executor.execute(() -> {
            try {
                // 1. Resolve source APK (installed base.apk or SAF Uri)
                File srcFile = null;
                Uri srcUri = null;
                if (useInstalledBaseApk) {
                    srcFile = dataMgr.getInstalledBaseApk();
                    if (srcFile == null) {
                        appendLog("未读取到本机已装游戏的 base.apk，请先安装游戏或点击「手动选择本地 APK」。");
                        return;
                    }
                    boolean isMod = dataMgr.isInstalledModifiedEdition();
                    appendLog("已定位本机已装 APK：" + srcFile.getAbsolutePath() + " (" + IoUtils.formatBytes(srcFile.length())
                            + "，" + (isMod ? "当前为修改版，将就地更新" : "当前为官方原版") + ")");
                } else {
                    if (repackSrcUri == null) {
                        appendLog("请先选择本地源 APK 文件。");
                        return;
                    }
                    srcUri = repackSrcUri;
                    appendLog("使用用户所选源 APK：" + repackSrcName);
                }

                // 2. Download & verify patch.zip from public repo
                updateRepackProgress(2, "准备功能还原补丁载荷 (" + pack.tag + ")...");
                File patchZip = repoMgr.ensureAssetDownloaded(pack.tag, "patch.zip", pack.patchAsset, (done, tot, st) -> {
                    int pct = (tot > 0) ? (int) (2 + (done * 10L) / tot) : 5;
                    updateRepackProgress(pct, st);
                });

                // 3. Optional JMBQ 3.4.0 archive
                File jmbqZip = null;
                if (includeJmbq) {
                    if (localJmbqZipUri != null) {
                        jmbqZip = new File(getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir(), "local_jmbq.zip");
                        try (InputStream in = getContentResolver().openInputStream(localJmbqZipUri);
                             OutputStream out = new FileOutputStream(jmbqZip)) {
                            if (in == null) throw new IllegalStateException("无法读取所选本地 JMBQ 包");
                            IoUtils.copyStream(in, out, new byte[128 * 1024]);
                        }
                        appendLog("已加载本地 JMBQ 包：" + localJmbqZipName);
                    } else {
                        updateRepackProgress(10, "正在从 JMBQ01/azurlan 拉取 MOD_MENU_3.4.0.zip...");
                        jmbqZip = repoMgr.ensureJmbq340Downloaded((done, tot, st) ->
                                updateRepackProgress(11, "JMBQ " + st));
                    }
                }

                // 4. Repack & sign
                File outDir = getExternalFilesDir("built_apks");
                if (outDir == null) outDir = new File(getFilesDir(), "built_apks");
                String outName = "AzurLane_" + pack.tag + (includeJmbq ? "_JMBQ3.4.0" : "_Restore") + "_signed.apk";
                File outApk = new File(outDir, outName);

                repacker.repackAndSign(srcFile, srcUri, patchZip, jmbqZip, outApk, new ApkRepacker.Callback() {
                    @Override public void onLog(String msg) { appendLog(msg); }
                    @Override public void onProgress(int pct, String stage) { updateRepackProgress(pct, stage); }
                });
                lastBuiltApk = outApk;
                runOnUiThread(() -> tvSelectedApk.setText("最新本地打包产物：" + outApk.getName()));

                if (autoInstall) {
                    appendLog("开始安装刚打包的 APK...");
                    ApkInstaller.installApkFile(MainActivity.this, shell, outApk, new ApkInstaller.InstallCallback() {
                        @Override public void onLog(String msg) { appendLog(msg); }
                        @Override public void onDone(boolean success, String message) {
                            appendLog(message);
                            if (success) {
                                appendLog("提示：若是首次从官方版换包，请继续点击步骤 4 恢复数据并写入差异文件；若是修改版就地升级，可直接点「仅写入差异文件」或启动游戏！");
                            }
                            refreshStatusAsync();
                        }
                    });
                } else {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "本地打包成功！可点击安装", Toast.LENGTH_LONG).show());
                }
            } catch (Exception e) {
                appendLog("本地打包失败：" + e.getMessage());
                updateRepackProgress(0, "打包失败：" + e.getMessage());
            } finally {
                setBusy(false);
            }
        });
    }

    private void installLastBuiltApk() {
        if (busy) return;
        if (lastBuiltApk == null || !lastBuiltApk.exists()) {
            Toast.makeText(this, "尚无本地打包产物，请先点击开始本地打包", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !shell.hasPrivShell() && !getPackageManager().canRequestPackageInstalls()) {
            requestAllPermissions();
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            ApkInstaller.installApkFile(this, shell, lastBuiltApk, new ApkInstaller.InstallCallback() {
                @Override public void onLog(String msg) { appendLog(msg); }
                @Override public void onDone(boolean success, String message) {
                    appendLog(message);
                    setBusy(false);
                    refreshStatusAsync();
                }
            });
        });
    }

    // -------------------------------------------------------------------------
    // Status, permissions & swap steps (all shell I/O off the main thread!)
    // -------------------------------------------------------------------------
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
            for (View v : busyControls) v.setEnabled(!b);
        });
    }

    private void updateRepackProgress(final int pct, final String stage) {
        runOnUiThread(() -> {
            pbRepack.setProgress(Math.max(0, Math.min(100, pct)));
            tvRepackProgress.setText(pct + "% · " + stage);
        });
    }

    private void updateOverlaySourceText() {
        if (customOverlayTreeUri != null) {
            tvOverlaySource.setText("当前来源：自定义差异文件夹 [" + customOverlayLabel + "]");
            tvOverlaySource.setTextColor(0xFFFDE68A);
        } else if (selectedRemotePack != null) {
            tvOverlaySource.setText("当前版本：" + selectedRemotePack.tag + " (" + selectedRemotePack.date + ")\n" + selectedRemotePack.notes);
            tvOverlaySource.setTextColor(0xFF93E5AB);
        } else {
            tvOverlaySource.setText("当前来源：离线内置差异包（" + builtInOverlayCount + " 个文件）");
            tvOverlaySource.setTextColor(0xFF93E5AB);
        }
    }

    private void updateRepackSourceText() {
        if (useInstalledBaseApk) {
            tvRepackSource.setText("源 APK：自动读取本机已装游戏 base.apk（官方版/修改版均可）");
        } else {
            tvRepackSource.setText("源 APK：已选文件 [" + repackSrcName + "]");
        }
    }

    private void refreshStatusAsync() {
        executor.execute(() -> {
            shell.updateShizukuState();
            String ver = dataMgr.getInstalledVersion();
            int uid = dataMgr.getTargetAppUid();
            boolean isMod = ver != null && dataMgr.isInstalledModifiedEdition();
            String targetPath = dataMgr.getTargetPath();
            String bakPath = dataMgr.getBackupPath();
            boolean blocked = shell.isAndroid11Blocked();
            boolean dataExists = !blocked && shell.pathIsDir(targetPath);
            boolean hashesExists = !blocked && shell.pathIsFileNonEmpty(targetPath + "/files/hashes.csv");
            boolean bakExists = !blocked && shell.pathIsDir(bakPath);
            boolean storageOk = hasStoragePermission();
            boolean installOk = Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();

            String channelStr;
            if (shell.hasRoot()) {
                channelStr = shell.useDataMediaRoot() ? "Root (/data/media/0 底层通道)" : "Root 通道";
            } else if (shell.isShizukuGranted()) {
                channelStr = "Shizuku 已授权 (UID=" + shell.getShizukuUid() + ")";
            } else if (shell.isShizukuBinderReady()) {
                channelStr = "Shizuku 已运行（请点击上方「授权 Shizuku」）";
            } else if (Build.VERSION.SDK_INT >= 30) {
                channelStr = "受限（Android " + Build.VERSION.RELEASE + " 无 Root/Shizuku，已锁定防误删）";
            } else {
                channelStr = storageOk ? "Android 10 直写模式" : "需授予存储权限";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("• 系统：Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            sb.append("• 游戏安装：").append(ver != null
                    ? ("已安装 " + ver + " [" + (isMod ? "修改版·可覆盖更新" : "官方原版") + ", UID=" + uid + "]")
                    : "未安装").append("\n");
            if (blocked) {
                sb.append("• 游戏数据目录：需先激活并授权 Shizuku 方可读写 Android/data\n");
            } else {
                sb.append("• 游戏数据目录：").append(dataExists ? (hashesExists ? "存在（hashes.csv 正常）" : "存在（未检测到 hashes.csv）") : "不存在").append("\n");
                sb.append("• 数据备份目录：").append(bakExists ? "已备份（" + GameDataManager.BACKUP_DIR_NAME + "）" : "未备份").append("\n");
            }
            sb.append("• 权限通道：").append(channelStr);

            final String text = sb.toString();
            final String shizukuLabel = shell.isShizukuGranted() ? "Shizuku 已授权" : (shell.isShizukuBinderReady() ? "授权 Shizuku" : "启动 Shizuku");
            final String permLabel = (storageOk && installOk) ? "存储/安装已就绪" : "存储/安装权限";
            runOnUiThread(() -> {
                tvStatus.setText(text);
                btnShizukuPerm.setText(shizukuLabel);
                btnGrantPerm.setText(permLabel);
            });
        });
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestShizukuPermission() {
        shell.updateShizukuState();
        if (!shell.isShizukuBinderReady()) {
            appendLog("未检测到运行中的 Shizuku 服务。请先安装并打开 Shizuku（无线调试激活）后再授权。");
            Toast.makeText(this, "请先打开并激活 Shizuku", Toast.LENGTH_LONG).show();
            try {
                Intent launch = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
                if (launch != null) startActivity(launch);
            } catch (Exception ignored) {}
            return;
        }
        if (shell.isShizukuGranted()) {
            Toast.makeText(this, "Shizuku 已授权 (UID=" + shell.getShizukuUid() + ")", Toast.LENGTH_SHORT).show();
            refreshStatusAsync();
            return;
        }
        try { Shizuku.requestPermission(REQ_SHIZUKU_PERM); } catch (Throwable e) {
            appendLog("请求 Shizuku 授权失败：" + e.getMessage());
        }
    }

    private void requestAllPermissions() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
                appendLog("请在系统页面开启「所有文件访问权限」后返回。");
                return;
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); return; } catch (Exception ignored) {}
            }
        } else if (Build.VERSION.SDK_INT < 30 && !hasStoragePermission()) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE_PERM);
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            appendLog("请在系统页面允许「安装未知应用」后返回。");
            return;
        }
        Toast.makeText(this, "存储与安装权限已就绪", Toast.LENGTH_SHORT).show();
        refreshStatusAsync();
    }

    private boolean guardAndroid11Access(String actionName) {
        shell.updateShizukuState();
        if (shell.isAndroid11Blocked()) {
            appendLog("【安全拦截】" + actionName + " 已中止：未 Root 的 Android " + Build.VERSION.RELEASE + " 请先激活并授权 Shizuku！");
            runOnUiThread(() -> Toast.makeText(this, "请先激活并授权 Shizuku！", Toast.LENGTH_LONG).show());
            return false;
        }
        return true;
    }

    private void runStep1Backup() {
        if (busy) return;
        if (!shell.hasPrivShell() && !hasStoragePermission()) { requestAllPermissions(); return; }
        setBusy(true);
        executor.execute(() -> {
            try {
                if (!guardAndroid11Access("步骤 1 备份")) return;
                String srcPath = dataMgr.getTargetPath();
                String bakPath = dataMgr.getBackupPath();
                if (shell.pathIsDir(bakPath)) {
                    boolean bakHasHashes = shell.pathIsFileNonEmpty(bakPath + "/files/hashes.csv");
                    appendLog("检测到备份目录已存在（hashes.csv=" + (bakHasHashes ? "存在" : "缺失") + "），可直接进入步骤 2。");
                    return;
                }
                if (!shell.pathIsDir(srcPath)) {
                    appendLog("未找到现有游戏数据目录，若本机未下载旧数据可直接跳到步骤 3。");
                    return;
                }
                if (!shell.pathIsFileNonEmpty(srcPath + "/files/hashes.csv")) {
                    appendLog("警告：原目录未检测到 files/hashes.csv，已暂停自动备份，请先点「生成检测报告」。");
                    return;
                }
                boolean ok;
                if (shell.hasPrivShell()) {
                    String cmd = "mv " + IoUtils.shQuote(srcPath) + " " + IoUtils.shQuote(bakPath)
                            + " && [ -s " + IoUtils.shQuote(bakPath + "/files/hashes.csv") + " ] && [ ! -d " + IoUtils.shQuote(srcPath) + " ] && echo OK || echo FAIL";
                    ok = shell.runPrivCmd(cmd, 30).trim().endsWith("OK");
                } else {
                    ok = new File(srcPath).renameTo(new File(bakPath));
                }
                if (ok) appendLog("步骤 1 完成！数据已平移至 " + GameDataManager.BACKUP_DIR_NAME + "，现在可执行步骤 2 卸载旧版。");
                else appendLog("步骤 1 失败：无法平移数据目录。");
            } catch (Exception e) {
                appendLog("步骤 1 异常：" + e.getMessage());
            } finally {
                setBusy(false);
                refreshStatusAsync();
            }
        });
    }

    private void runStep2Uninstall() {
        if (busy) return;
        setBusy(true);
        executor.execute(() -> {
            try {
                if (!guardAndroid11Access("步骤 2 卸载")) return;
                if (dataMgr.getInstalledVersion() == null) {
                    appendLog("当前未安装碧蓝航线，可直接进入步骤 3。");
                    return;
                }
                if (shell.pathIsDir(dataMgr.getTargetPath()) && !shell.pathIsDir(dataMgr.getBackupPath())) {
                    appendLog("【安全拦截】游戏数据仍在原目录且未备份！请先执行步骤 1。");
                    runOnUiThread(() -> Toast.makeText(this, "请先执行步骤 1 备份数据", Toast.LENGTH_LONG).show());
                    return;
                }
                appendLog("正在唤起系统卸载旧版碧蓝航线...");
                runOnUiThread(() -> startActivityForResult(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + GameDataManager.TARGET_PKG)), REQ_UNINSTALL));
            } finally {
                setBusy(false);
            }
        });
    }

    private void runStep4RestoreAndApply(final boolean doRestore) {
        if (busy) return;
        if (!shell.hasPrivShell() && !hasStoragePermission()) { requestAllPermissions(); return; }
        if (dataMgr.getInstalledVersion() == null) {
            appendLog("尚未检测到已安装的碧蓝航线，请先安装修改版 APK。");
            return;
        }
        setBusy(true);
        executor.execute(() -> {
            try {
                if (!guardAndroid11Access("步骤 4 恢复与写入")) return;
                String targetPath = dataMgr.getTargetPath();
                String bakPath = dataMgr.getBackupPath();
                String detectedGid = (shell.hasRoot() || shell.isShizukuRoot()) ? shell.detectTargetGid(targetPath) : "1078";

                if (doRestore && shell.pathIsDir(bakPath)) {
                    appendLog("正在迁回备份数据至 " + targetPath + " ...");
                    boolean restored;
                    if (shell.hasPrivShell()) {
                        String cmd = "rm -rf " + IoUtils.shQuote(targetPath) + " && mv " + IoUtils.shQuote(bakPath) + " " + IoUtils.shQuote(targetPath)
                                + " && [ -s " + IoUtils.shQuote(targetPath + "/files/hashes.csv") + " ] && echo OK || echo FAIL";
                        restored = shell.runPrivCmd(cmd, 30).trim().endsWith("OK");
                    } else {
                        File t = new File(targetPath);
                        if (t.exists()) IoUtils.deleteRecursive(t);
                        restored = new File(bakPath).renameTo(t);
                    }
                    if (!restored) {
                        appendLog("迁回备份数据失败！请勿删除 " + GameDataManager.BACKUP_DIR_NAME + "。");
                        return;
                    }
                    appendLog("数据迁回完成！");
                }

                File extCache = getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir();
                File stageDir = new File(extCache, "overlay_stage");
                File stageLoc = new File(extCache, "localization_stage.txt");
                IoUtils.deleteRecursive(stageDir);
                if (stageLoc.exists()) stageLoc.delete();
                stageDir.mkdirs();

                int stagedCount;
                boolean hasStagedLoc = false;
                if (customOverlayTreeUri != null) {
                    stagedCount = dataMgr.stageCustomOverlayTree(customOverlayTreeUri, stageDir);
                    File customLoc = new File(stageDir, "localization.txt");
                    if (customLoc.exists()) {
                        hasStagedLoc = customLoc.renameTo(stageLoc);
                    }
                    appendLog("已从自定义文件夹读取 " + stagedCount + " 个差异文件。");
                } else if (selectedRemotePack != null && selectedRemotePack.overlayAsset != null) {
                    appendLog("正在准备仓库差异包 " + selectedRemotePack.tag + " ...");
                    File ovZip = repoMgr.ensureAssetDownloaded(selectedRemotePack.tag, "overlay.zip", selectedRemotePack.overlayAsset, (d, t, st) -> {});
                    stagedCount = dataMgr.stageZipOverlay(ovZip, stageDir, stageLoc);
                    hasStagedLoc = stageLoc.exists() && stageLoc.length() > 0;
                    if (!hasStagedLoc) hasStagedLoc = dataMgr.stageBuiltInLocalization(stageLoc);
                    appendLog("已从仓库差异包 " + selectedRemotePack.tag + " 解压 " + stagedCount + " 个文件。");
                } else {
                    stagedCount = dataMgr.stageBuiltInOverlay(stageDir);
                    hasStagedLoc = dataMgr.stageBuiltInLocalization(stageLoc);
                    appendLog("已准备离线内置差异包（" + stagedCount + " 个文件）。");
                }

                if (stagedCount <= 0) {
                    appendLog("差异来源中没有可写入的文件，已中止。");
                    return;
                }

                String destAbPath = targetPath + "/files/AssetBundles";
                // Guard: on non-Root Shizuku (uid=2000), creating AssetBundles before the game does
                // makes AssetBundles owned by shell:ext_data_rw (0770), causing Android 14-16 EACCES on download!
                if (shell.isShizukuGranted() && !shell.hasRoot() && !shell.isShizukuRoot()) {
                    if (!shell.pathIsDir(destAbPath)) {
                        appendLog("【安全拦截】检测到游戏尚未创建 AssetBundles 目录！未 Root 设备若由 Shizuku 预先创建会导致目录属主为 shell，游戏将无权下载资源。请先点击「启动游戏」让游戏自行创建目录并开始下载，再返回写入差异文件！");
                        runOnUiThread(() -> Toast.makeText(this, "请先启动一次游戏创建目录，再写入差异文件！", Toast.LENGTH_LONG).show());
                        return;
                    }
                    String abUid = shell.runPrivCmd("stat -c '%u' " + IoUtils.shQuote(destAbPath) + " 2>/dev/null", 10).trim();
                    if ("2000".equals(abUid)) {
                        appendLog("【安全拦截】检测到 files/AssetBundles 属主为 shell(2000)，Android 14–16 下游戏无权写入下载！请先点击「修复目录属主/嵌套」清理异常目录并启动一次游戏。");
                        runOnUiThread(() -> Toast.makeText(this, "AssetBundles 属主异常(shell)，请先点「修复目录属主/嵌套」", Toast.LENGTH_LONG).show());
                        return;
                    }
                }
                if (shell.hasPrivShell()) {
                    StringBuilder cmd = new StringBuilder();
                    String qDestAb = IoUtils.shQuote(destAbPath);
                    String qLoc = IoUtils.shQuote(targetPath + "/files/localization.txt");
                    cmd.append("mkdir -p ").append(qDestAb).append(" && ");
                    cmd.append("cp -rf ").append(IoUtils.shQuote(stageDir.getAbsolutePath() + "/.")).append(" ").append(IoUtils.shQuote(destAbPath + "/"));
                    if (hasStagedLoc) {
                        cmd.append(" && cp -f ").append(IoUtils.shQuote(stageLoc.getAbsolutePath())).append(" ").append(qLoc);
                    }
                    if (shell.hasRoot() || shell.isShizukuRoot()) {
                        int uid = dataMgr.getTargetAppUid();
                        if (uid > 0) {
                            String qt = IoUtils.shQuote(targetPath);
                            cmd.append(" && chown -R ").append(uid).append(":").append(detectedGid).append(" ").append(qt);
                            cmd.append(" && chmod -R u+rwX,g+rwX ").append(qt);
                            cmd.append(" && (command -v restorecon >/dev/null 2>&1 && restorecon -RF ").append(qt).append(" || true)");
                        }
                    } else {
                        // Android 14-16 non-Root Shizuku (uid=2000): newly created files are owned by shell:ext_data_rw 0660,
                        // which the game UID (not in ext_data_rw) cannot open (EACCES -> Unity "Unable to open archive file").
                        // Grant world read/write on shell-owned files/dirs so the game can always open newly added bundles.
                        cmd.append(" && (find ").append(qDestAb).append(" -user 2000 -type d -exec chmod 777 {} + 2>/dev/null || true)");
                        cmd.append(" && (find ").append(qDestAb).append(" -user 2000 -type f -exec chmod 666 {} + 2>/dev/null || true)");
                        if (hasStagedLoc) {
                            cmd.append(" && (chmod 666 ").append(qLoc).append(" 2>/dev/null || true)");
                        }
                    }
                    cmd.append(" && echo OK || echo FAIL");
                    String out = shell.runPrivCmd(cmd.toString(), 60).trim();
                    if (!out.endsWith("OK")) {
                        appendLog("写入差异文件失败：" + out);
                        return;
                    }
                    appendLog("已通过 " + (shell.hasRoot() ? "Root" : "Shizuku") + " 写入 " + stagedCount + " 个差异文件" + (hasStagedLoc ? "并自动写入 files/localization.txt（已开启反和谐）" : "") + "！");
                } else {
                    int copied = IoUtils.copyDirectory(stageDir, new File(destAbPath), null);
                    if (hasStagedLoc) {
                        try (InputStream in = new java.io.FileInputStream(stageLoc);
                             OutputStream out = new FileOutputStream(new File(targetPath + "/files/localization.txt"))) {
                            IoUtils.copyStream(in, out, new byte[4096]);
                        }
                    }
                    appendLog("已写入 " + copied + " 个差异文件至游戏目录" + (hasStagedLoc ? "并自动开启反和谐（localization.txt）" : "") + "。");
                }

                IoUtils.deleteRecursive(stageDir);
                if (stageLoc.exists()) stageLoc.delete();
                appendLog(dataMgr.verifyRestoredSummary(targetPath));
                appendLog("全部完成！现在可以直接启动游戏。");
                runOnUiThread(() -> Toast.makeText(this, "替换完成，可直接启动游戏！", Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                appendLog("步骤 4 异常：" + e.getMessage());
            } finally {
                setBusy(false);
                refreshStatusAsync();
            }
        });
    }

    private void runFixOwnershipOnly() {
        if (busy) return;
        setBusy(true);
        executor.execute(() -> {
            try {
                if (!guardAndroid11Access("修复目录属主/嵌套")) return;
                String targetPath = dataMgr.getTargetPath();
                String bakPath = dataMgr.getBackupPath();
                String nestedBak = targetPath + "/" + GameDataManager.BACKUP_DIR_NAME;
                if (shell.pathIsDir(nestedBak) && !shell.pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                    appendLog("检测到嵌套备份目录，正在展平修复...");
                    shell.runPrivCmd("cp -af " + IoUtils.shQuote(nestedBak + "/.") + " " + IoUtils.shQuote(targetPath + "/") + " && rm -rf " + IoUtils.shQuote(nestedBak), 45);
                }
                if (shell.pathIsDir(bakPath) && !shell.pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                    appendLog("检测到未迁回的备份目录，正在迁回...");
                    shell.runPrivCmd("rm -rf " + IoUtils.shQuote(targetPath) + " && mv " + IoUtils.shQuote(bakPath) + " " + IoUtils.shQuote(targetPath), 30);
                }
                if (!shell.hasRoot() && !shell.isShizukuRoot() && shell.isShizukuGranted()) {
                    String abPath = targetPath + "/files/AssetBundles";
                    String qAb = IoUtils.shQuote(abPath);
                    String abUid = shell.runPrivCmd("stat -c '%u' " + qAb + " 2>/dev/null", 10).trim();
                    if ("2000".equals(abUid) && !shell.pathIsFileNonEmpty(targetPath + "/files/hashes.csv")) {
                        appendLog("检测到未下载主数据的 shell(2000) 属主 AssetBundles 目录，正在清理以便游戏以自身权限重建...");
                        shell.runPrivCmd("rm -rf " + qAb, 20);
                        appendLog("已清理异常 AssetBundles 目录！请先点击「启动游戏」让游戏自行创建目录并下载资源，下载完成后再写入差异文件。");
                    } else if (shell.pathIsDir(abPath)) {
                        shell.runPrivCmd("(find " + qAb + " -user 2000 -type d -exec chmod 777 {} + 2>/dev/null || true) && " +
                                "(find " + qAb + " -user 2000 -type f -exec chmod 666 {} + 2>/dev/null || true) && " +
                                "(chmod 666 " + IoUtils.shQuote(targetPath + "/files/localization.txt") + " 2>/dev/null || true)", 30);
                        appendLog("已为 Shizuku(shell) 写入的差异文件补全可读权限（0666），避免 Android 14–16 下出现白块或加载失败。");
                    }
                }
                dataMgr.fixOwnershipIfRoot(targetPath, this::appendLog);
                appendLog(dataMgr.verifyRestoredSummary(targetPath));
            } finally {
                setBusy(false);
                refreshStatusAsync();
            }
        });
    }

    private void runDiagnosticReport() {
        if (busy) return;
        setBusy(true);
        executor.execute(() -> {
            try {
                String reportStr = dataMgr.buildDiagnosticReport(APP_VERSION, hasStoragePermission(), logBuf.toString());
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

    private void pickCustomOverlayFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(i, REQ_PICK_OVERLAY_DIR); } catch (Exception e) { appendLog("打开文件夹选择器失败：" + e.getMessage()); }
    }

    private void pickApkForAction(int reqCode) {
        if (busy) return;
        if (reqCode == REQ_PICK_APK_INSTALL && Build.VERSION.SDK_INT >= 26 && !shell.hasPrivShell() && !getPackageManager().canRequestPackageInstalls()) {
            requestAllPermissions();
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(i, reqCode); } catch (Exception e) { appendLog("打开文件选择器失败：" + e.getMessage()); }
    }

    private void launchTargetGame() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(GameDataManager.TARGET_PKG);
        if (launch != null) startActivity(launch);
        else Toast.makeText(this, "未找到已安装的碧蓝航线", Toast.LENGTH_SHORT).show();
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
            try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
            customOverlayTreeUri = uri;
            customOverlayLabel = uri.getLastPathSegment();
            updateOverlaySourceText();
            appendLog("已选择自定义差异文件夹：" + customOverlayLabel);
        } else if (requestCode == REQ_PICK_APK_INSTALL && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            String name = queryDisplayName(uri);
            tvSelectedApk.setText("已选 APK：" + name);
            setBusy(true);
            executor.execute(() -> ApkInstaller.installApkUri(this, uri, name, new ApkInstaller.InstallCallback() {
                @Override public void onLog(String msg) { appendLog(msg); }
                @Override public void onDone(boolean success, String message) {
                    appendLog(message);
                    setBusy(false);
                    refreshStatusAsync();
                }
            }));
        } else if (requestCode == REQ_PICK_APK_REPACK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            repackSrcUri = data.getData();
            repackSrcName = queryDisplayName(repackSrcUri);
            useInstalledBaseApk = false;
            updateRepackSourceText();
            appendLog("已选定本地打包源 APK：" + repackSrcName);
        } else if (requestCode == REQ_PICK_JMBQ_ZIP && resultCode == RESULT_OK && data != null && data.getData() != null) {
            localJmbqZipUri = data.getData();
            localJmbqZipName = queryDisplayName(localJmbqZipUri);
            tvJmbqSource.setText("JMBQ 来源：本地包 [" + localJmbqZipName + "]");
            cbIncludeJmbq.setChecked(true);
            appendLog("已选定本地 JMBQ 包：" + localJmbqZipName);
        } else if (requestCode == REQ_UNINSTALL) {
            refreshStatusAsync();
            if (dataMgr.getInstalledVersion() == null) {
                appendLog("步骤 2 完成！旧版已卸载，请继续执行步骤 3 安装修改版 APK。");
            }
        }
    }
}
