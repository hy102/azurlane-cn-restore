package com.al.swaphelper;

import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

public final class PrivShell {
    public static final String ROOT_ANDROID_DATA = "/data/media/0/Android/data";
    private static final long DEFAULT_TIMEOUT_SEC = 45;

    private volatile boolean hasRoot = false;
    private volatile boolean useDataMediaRoot = false;
    private volatile boolean shizukuBinderReady = false;
    private volatile boolean shizukuGranted = false;
    private volatile int shizukuUid = -1;

    public void updateShizukuState() {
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

    public void probeChannelsBlocking() {
        updateShizukuState();
        boolean r = runDirectSu("id", 8).contains("uid=0");
        boolean dm = false;
        if (r) {
            dm = runDirectSu("[ -d " + IoUtils.shQuote(ROOT_ANDROID_DATA) + " ] && echo YES || echo NO", 8).trim().equals("YES");
        } else if (isShizukuRoot()) {
            dm = runShizukuCmd("[ -d " + IoUtils.shQuote(ROOT_ANDROID_DATA) + " ] && echo YES || echo NO", 8).trim().equals("YES");
        }
        hasRoot = r;
        useDataMediaRoot = dm;
    }

    public boolean hasRoot() { return hasRoot; }
    public boolean useDataMediaRoot() { return useDataMediaRoot; }
    public boolean isShizukuBinderReady() { return shizukuBinderReady; }
    public boolean isShizukuGranted() { return shizukuGranted; }
    public int getShizukuUid() { return shizukuUid; }
    public boolean isShizukuRoot() { return shizukuGranted && shizukuUid == 0; }
    public boolean hasPrivShell() { return hasRoot || shizukuGranted; }
    public boolean isAndroid11Blocked() { return Build.VERSION.SDK_INT >= 30 && !hasPrivShell(); }

    public String getEffectiveAndroidDataPath() {
        if ((hasRoot || isShizukuRoot()) && useDataMediaRoot) {
            return ROOT_ANDROID_DATA;
        }
        return new File(Environment.getExternalStorageDirectory(), "Android/data").getAbsolutePath();
    }

    public String runPrivCmd(String cmd) {
        return runPrivCmd(cmd, DEFAULT_TIMEOUT_SEC);
    }

    public String runPrivCmd(String cmd, long timeoutSec) {
        if (hasRoot) return runDirectSu(cmd, timeoutSec);
        if (shizukuGranted) return runShizukuCmd(cmd, timeoutSec);
        return "";
    }

    private String runDirectSu(String cmd, long timeoutSec) {
        StringBuilder sb = new StringBuilder();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process proc = p;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append("\n");
                } catch (Exception ignored) {}
            });
            reader.start();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                sb.append("TIMEOUT\n");
            }
            reader.join(2000);
        } catch (Exception ignored) {
            if (p != null) p.destroyForcibly();
        }
        return sb.toString();
    }

    private String runShizukuCmd(String cmd, long timeoutSec) {
        StringBuilder sb = new StringBuilder();
        Process p = null;
        try {
            Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            p = (Process) m.invoke(null, new String[]{"sh", "-c", cmd + " 2>&1"}, null, null);
            if (p != null) {
                final Process proc = p;
                Thread reader = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line).append("\n");
                    } catch (Exception ignored) {}
                });
                reader.start();
                // ShizukuRemoteProcess overrides waitFor() but NOT waitFor(long, TimeUnit)
                // (calling Process.waitFor(long, TimeUnit) invokes exitValue() which throws
                // IllegalStateException("process hasn't exited") on Shizuku 13.1.5).
                Thread waiter = new Thread(() -> {
                    try { proc.waitFor(); } catch (Throwable ignored) {}
                });
                waiter.start();
                waiter.join(timeoutSec * 1000L);
                if (waiter.isAlive()) {
                    proc.destroy();
                    waiter.interrupt();
                    sb.append("TIMEOUT\n");
                }
                reader.join(2000);
            }
        } catch (Throwable e) {
            sb.append("SHIZUKU_ERR: ").append(e.getMessage());
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
        return sb.toString();
    }

    public boolean pathIsDir(String path) {
        if (hasPrivShell()) {
            return runPrivCmd("[ -d " + IoUtils.shQuote(path) + " ] && echo YES || echo NO", 10).trim().equals("YES");
        }
        File f = new File(path);
        return f.exists() && f.isDirectory();
    }

    public boolean pathIsFileNonEmpty(String path) {
        if (hasPrivShell()) {
            return runPrivCmd("[ -s " + IoUtils.shQuote(path) + " ] && echo YES || echo NO", 10).trim().equals("YES");
        }
        File f = new File(path);
        return f.exists() && f.isFile() && f.length() > 0;
    }

    public String detectTargetGid(String targetPath) {
        String g = runPrivCmd("stat -c '%g' " + IoUtils.shQuote(targetPath) + " 2>/dev/null", 10).trim();
        if (g.matches("\\d+") && !g.equals("0")) return g;
        String gParent = runPrivCmd("stat -c '%g' " + IoUtils.shQuote(getEffectiveAndroidDataPath()) + " 2>/dev/null", 10).trim();
        if (gParent.matches("\\d+") && !gParent.equals("0")) return gParent;
        return "1078";
    }
}
