package com.ghost.df;

import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Packages diagnostic logs and runtime status into a ZIP archive and saves it
 * into the device's default Download directory (MediaStore.Downloads on API 29+,
 * with graceful fallback on older APIs), posting a completion notification.
 */
public final class DfLogExporter {
    private static final String COMP = "log-export";
    private static final String EXPORT_CHANNEL_ID = "df-log-export";
    private static final int EXPORT_NOTIFICATION_ID = 0xDF02;

    public static final class ExportResult {
        public final boolean success;
        public final String fileName;
        public final String displayPath;
        public final long sizeBytes;
        public final Uri contentUri;
        public final String error;

        private ExportResult(boolean success, String fileName, String displayPath,
                             long sizeBytes, Uri contentUri, String error) {
            this.success = success;
            this.fileName = fileName;
            this.displayPath = displayPath;
            this.sizeBytes = sizeBytes;
            this.contentUri = contentUri;
            this.error = error;
        }

        static ExportResult ok(String fileName, String displayPath, long sizeBytes, Uri uri) {
            return new ExportResult(true, fileName, displayPath, sizeBytes, uri, null);
        }

        static ExportResult fail(String error) {
            return new ExportResult(false, "", "", 0L, null, error);
        }
    }

    private DfLogExporter() {
    }

    public static ExportResult exportLogsToDownloads(Context context) {
        if (context == null) {
            return ExportResult.fail("context is null");
        }
        Context app = context.getApplicationContext();
        DfLog.install(app);
        DfLog.syncBootLog(app, ExploitRunner.bootLogFile(app));
        DfLog.flush(2000L);

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "sunstone_logs_" + stamp + ".zip";

        File workDir = new File(app.getCacheDir(), "df_log_export_" + stamp);
        File tempZip = new File(app.getCacheDir(), fileName);
        try {
            //noinspection ResultOfMethodCallIgnored
            workDir.mkdirs();
            buildZipArchive(app, workDir, tempZip);
            long zipSize = tempZip.length();

            ExportResult saved = saveToDownloads(app, tempZip, fileName, zipSize);
            if (saved.success) {
                DfLog.i(COMP, "exported logs -> " + saved.displayPath + " (" + zipSize + " bytes)");
                postExportNotification(app, saved);
            } else {
                DfLog.e(COMP, "export failed: " + saved.error);
            }
            return saved;
        } catch (Throwable t) {
            String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
            DfLog.e(COMP, "export exception: " + msg);
            return ExportResult.fail(msg);
        } finally {
            deleteRecursive(workDir);
            //noinspection ResultOfMethodCallIgnored
            tempZip.delete();
        }
    }

    private static void buildZipArchive(Context app, File workDir, File outZip) throws Exception {
        File filesDir = app.getFilesDir();
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(outZip)))) {
            // 1. Runtime diagnostic summary
            addBytesEntry(zos, "status.txt", buildStatusReport(app).getBytes(StandardCharsets.UTF_8));

            // 2. Unified app logs (safe writer-thread snapshot)
            List<File> snapshots = DfLog.snapshotLogFiles(app, workDir);
            for (File snap : snapshots) {
                addFileEntry(zos, snap.getName(), snap);
            }

            // 3. Boot handoff logs from ksu_boot.sh
            File bootLog = new File(filesDir, ExploitRunner.BOOT_LOG_NAME);
            if (bootLog.exists() && bootLog.length() > 0) {
                addFileEntry(zos, "ksuboot.log", bootLog);
            }
            File bootLogOld = new File(filesDir, ExploitRunner.BOOT_LOG_NAME + ".1");
            if (bootLogOld.exists() && bootLogOld.length() > 0) {
                addFileEntry(zos, "ksuboot.log.1", bootLogOld);
            }

            // 3b. Structured exploit / insmod / dmesg / boot-timeline evidence
            for (String name : new String[]{".exploit.log", ".insmod.log", ".dmesg.log",
                    ".timeline", ".timeline.1", ".timeline.2", ".dfchan.tok"}) {
                File extra = new File(filesDir, name);
                if (extra.exists() && extra.length() > 0) {
                    addFileEntry(zos, name.substring(1), extra);
                }
            }

            // 4. Circuit breaker counter file
            File attemptFile = new File(filesDir, ExploitRunner.ATTEMPT_FILE_NAME);
            if (attemptFile.exists()) {
                addFileEntry(zos, "ksu_attempt.txt", attemptFile);
            }

            // 5. Best-effort logcat tail for DFL tag
            byte[] logcat = captureDflLogcat();
            if (logcat.length > 0) {
                addBytesEntry(zos, "logcat_dfl.txt", logcat);
            }
        }
    }

    private static String buildStatusReport(Context app) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("=== Sunstone Watchdog Diagnostic Report ===\n");
        sb.append("Timestamp: ").append(
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date())).append('\n');
        sb.append("Package: ").append(app.getPackageName()).append('\n');
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            sb.append("App Version: ").append(pi.versionName).append('\n');
        } catch (Throwable ignored) {
        }
        sb.append("Device: ").append(Build.BRAND).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        sb.append("Android SDK: ").append(Build.VERSION.SDK_INT)
                .append(" (").append(Build.VERSION.RELEASE).append(")\n");
        sb.append("ABIs: ").append(String.join(", ", Build.SUPPORTED_ABIS)).append('\n');
        sb.append('\n');

        boolean online = DfShell.isKsuOnline();
        sb.append("KernelSU Online: ").append(online).append('\n');
        sb.append("KernelSU Summary: ").append(DfShell.ksuSummary()).append('\n');
        sb.append("Attempt Count: ").append(ExploitRunner.readAttemptCount(app))
                .append('/').append(ExploitRunner.MAX_ATTEMPTS).append('\n');
        String reason = ExploitRunner.breakerReason(app);
        sb.append("Breaker Tripped: ").append(reason != null)
                .append(reason != null ? " (" + reason + ")" : "").append('\n');
        sb.append("Boot Handoff Active: ").append(ExploitRunner.isBootHandoffActive(app)).append('\n');
        sb.append("Disable Flag Present: ").append(ExploitRunner.isDisableFlagPresent()).append('\n');
        sb.append("Watchdog Service Running: ").append(DfService.isRunning()).append('\n');
        sb.append('\n');

        File filesDir = app.getFilesDir();
        File ko = new File(filesDir, ExploitRunner.KSU_KO_ASSET);
        File bootSh = new File(filesDir, ExploitRunner.KSU_BOOT_ASSET);
        File dfLib = new File(app.getApplicationInfo().nativeLibraryDir, "libdfroot.so");
        File ksudLib = new File(app.getApplicationInfo().nativeLibraryDir, "libksud.so");
        sb.append("files/kernelsu.ko: exists=").append(ko.exists()).append(" size=").append(ko.length()).append('\n');
        sb.append("files/ksu_boot.sh: exists=").append(bootSh.exists()).append(" size=").append(bootSh.length()).append('\n');
        sb.append("nativeLib/libksud.so: exists=").append(ksudLib.exists()).append(" size=").append(ksudLib.length()).append('\n');
        sb.append("nativeLib/libdfroot.so: exists=").append(dfLib.exists()).append(" size=").append(dfLib.length()).append('\n');
        sb.append('\n');

        sb.append("=== In-Memory Ring Tail (last 200 lines) ===\n");
        for (String line : DfLog.tail(200)) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static byte[] captureDflLogcat() {
        Process process = null;
        try {
            process = new ProcessBuilder("logcat", "-d", "-t", "500", "-s", "DFL:V")
                    .redirectErrorStream(true)
                    .start();
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            final Process proc = process;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread drain = new Thread(() -> {
                byte[] buf = new byte[4096];
                try (InputStream is = proc.getInputStream()) {
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        if (out.size() < 256 * 1024) {
                            out.write(buf, 0, Math.min(n, 256 * 1024 - out.size()));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "df-logcat-drain");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(2000L, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
            drain.join(500L);
            return out.toByteArray();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new byte[0];
        } catch (Throwable ignored) {
            return new byte[0];
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static ExportResult saveToDownloads(Context app, File srcZip,
                                                String fileName, long zipSize) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = app.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);

            Uri uri = null;
            try {
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IllegalStateException("MediaStore insert returned null");
                }
                try (OutputStream os = resolver.openOutputStream(uri);
                     InputStream is = new BufferedInputStream(new FileInputStream(srcZip))) {
                    if (os == null) {
                        throw new IllegalStateException("openOutputStream returned null");
                    }
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        os.write(buf, 0, n);
                    }
                    os.flush();
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Downloads.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
                return ExportResult.ok(fileName, "Download/" + fileName, zipSize, uri);
            } catch (Throwable t) {
                Log.w(DfLog.TAG, "MediaStore.Downloads write failed, trying fallback: " + t);
                if (uri != null) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        // Fallback for API < 29 or restricted MediaStore
        try {
            File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) {
                dir = app.getFilesDir();
            }
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File dst = new File(dir, fileName);
            try (InputStream is = new BufferedInputStream(new FileInputStream(srcZip));
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(dst))) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    os.write(buf, 0, n);
                }
            }
            return ExportResult.ok(fileName, dst.getAbsolutePath(), zipSize, null);
        } catch (Throwable t) {
            return ExportResult.fail("保存失败: " + t.getMessage());
        }
    }

    private static void postExportNotification(Context app, ExportResult result) {
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !manager.areNotificationsEnabled()) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        EXPORT_CHANNEL_ID, "日志导出提醒", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("Sunstone 日志打包导出完成通知");
                manager.createNotificationChannel(ch);
            }

            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(app, EXPORT_CHANNEL_ID)
                    : new Notification.Builder(app);

            Intent viewIntent;
            if (result.contentUri != null) {
                viewIntent = new Intent(Intent.ACTION_VIEW);
                viewIntent.setDataAndType(result.contentUri, "application/zip");
                viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            } else {
                viewIntent = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS);
                viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(app, EXPORT_NOTIFICATION_ID, viewIntent, piFlags);

            String sizeKb = String.format(Locale.US, "%.1f KB", Math.max(0.1, result.sizeBytes / 1024.0));
            Notification n = builder
                    .setContentTitle("日志已打包保存至下载目录")
                    .setContentText(result.displayPath + " (" + sizeKb + ")")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build();
            manager.notify(EXPORT_NOTIFICATION_ID, n);
        } catch (Throwable t) {
            DfLog.w(COMP, "export notification failed: " + t);
        }
    }

    private static void addFileEntry(ZipOutputStream zos, String entryName, File file) throws Exception {
        zos.putNextEntry(new ZipEntry(entryName));
        try (InputStream is = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                zos.write(buf, 0, n);
            }
        }
        zos.closeEntry();
    }

    private static void addBytesEntry(ZipOutputStream zos, String entryName, byte[] data) throws Exception {
        zos.putNextEntry(new ZipEntry(entryName));
        zos.write(data);
        zos.closeEntry();
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
