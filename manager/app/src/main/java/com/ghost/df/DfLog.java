package com.ghost.df;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Central log hub for Sunstone watchdog.
 *
 * One ordered stream feeds three sinks:
 *   1. logcat, tag {@code DFL}         (adb logcat -s DFL)
 *   2. an in-memory ring buffer        (shown in SunstoneCard / log export)
 *   3. files/df.log, rotated at 512 KB (written asynchronously on a dedicated worker)
 *
 * Line format: {@code MM-dd HH:mm:ss.SSS L component: message}
 * Levels: I info, W warning, E error, R root-boot relay.
 */
public final class DfLog {
    static final String TAG = "DFL";
    static final String CORE = "core";
    static final String ROOT = "root";

    private static final int RING_MAX = 800;
    private static final long FILE_MAX = 512L * 1024L;
    private static final String PREFS_NAME = "df_log_state";
    private static final String KEY_BOOT_OFFSET = "boot_log_offset";
    private static final String KEY_BOOT_MTIME = "boot_log_mtime";

    private static final Object LOCK = new Object();
    private static final Object BOOT_SYNC_LOCK = new Object();
    private static final ArrayDeque<String> RING = new ArrayDeque<>();
    private static final SimpleDateFormat STAMP =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "df-log-writer");
        t.setDaemon(true);
        return t;
    });

    private static volatile File logFile;
    private static volatile Context appContext;
    private static long bootLogOffset = -1L;
    private static long bootLogMtime = -1L;
    private static boolean installed;

    private DfLog() {
    }

    /** Called once from DfService/BootReceiver/UI. Safe to call repeatedly. */
    public static void install(final Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        appContext = app;
        synchronized (LOCK) {
            if (logFile == null) {
                logFile = new File(app.getFilesDir(), "df.log");
            }
        }
        synchronized (DfLog.class) {
            if (installed) {
                return;
            }
            installed = true;
        }
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                e(CORE, "uncaught in " + thread.getName() + ": " + Log.getStackTraceString(error));
                flush(1000L);
            } catch (Throwable ignored) {
                // never block default crash handler
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
            }
        });
        i(CORE, "session start pid=" + android.os.Process.myPid()
                + " uid=" + android.os.Process.myUid()
                + " sdk=" + android.os.Build.VERSION.SDK_INT
                + " build=" + versionName(app));
    }

    private static String versionName(Context app) {
        try {
            return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    public static void i(String component, String message) {
        write("I", component, message);
    }

    public static void w(String component, String message) {
        write("W", component, message);
    }

    public static void e(String component, String message) {
        write("E", component, message);
    }

    /** Structured event line used by the watchdog state machine. */
    public static void event(String component, String name, String detail) {
        write("I", component, "event=" + name + (detail == null ? "" : " " + detail));
    }

    private static void write(String level, String component, String message) {
        if (message == null) {
            message = "null";
        }
        final String line;
        synchronized (LOCK) {
            line = STAMP.format(new Date()) + " " + level + " " + component + ": " + message;
            RING.addLast(line);
            while (RING.size() > RING_MAX) {
                RING.removeFirst();
            }
        }
        WRITER.execute(() -> appendSingleOnWriter(line));
        switch (level) {
            case "E":
                Log.e(TAG, component + ": " + message);
                break;
            case "W":
                Log.w(TAG, component + ": " + message);
                break;
            default:
                Log.i(TAG, component + ": " + message);
                break;
        }
    }

    private static void writeBatch(List<String> formattedLines) {
        if (formattedLines == null || formattedLines.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            for (String line : formattedLines) {
                RING.addLast(line);
                while (RING.size() > RING_MAX) {
                    RING.removeFirst();
                }
            }
        }
        final List<String> copy = new ArrayList<>(formattedLines);
        WRITER.execute(() -> appendBatchOnWriter(copy));
    }

    private static void appendSingleOnWriter(String line) {
        List<String> one = new ArrayList<>(1);
        one.add(line);
        appendBatchOnWriter(one);
    }

    private static void appendBatchOnWriter(List<String> lines) {
        File target = logFile;
        if (target == null || lines.isEmpty()) {
            return;
        }
        try {
            if (target.exists() && target.length() > FILE_MAX) {
                rotateOnWriter(target);
            }
            try (FileOutputStream out = new FileOutputStream(target, true)) {
                StringBuilder sb = new StringBuilder(lines.size() * 64);
                for (String line : lines) {
                    sb.append(line).append('\n');
                }
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "df.log append failed: " + t);
        }
    }

    private static void rotateOnWriter(File target) {
        File old = new File(target.getParentFile(), "df.log.1");
        if (old.exists() && !old.delete()) {
            Log.w(TAG, "failed to delete old df.log.1");
        }
        if (target.renameTo(old)) {
            return;
        }
        // Fallback: copy to df.log.1 then truncate df.log
        try {
            copyFile(target, old);
            try (FileOutputStream trunc = new FileOutputStream(target, false)) {
                trunc.getChannel().truncate(0);
            }
        } catch (Throwable t) {
            Log.w(TAG, "df.log rotate fallback failed: " + t);
        }
    }

    /** Waits for pending async log writes to hit disk. */
    public static void flush(long timeoutMs) {
        try {
            Future<?> f = WRITER.submit(() -> {});
            f.get(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Safely snapshots df.log and df.log.1 on the writer thread so callers never
     * race against rotation.
     */
    public static List<File> snapshotLogFiles(Context context, File destDir) {
        if (context != null) {
            install(context);
        }
        final List<File> result = new ArrayList<>();
        if (destDir == null) {
            return result;
        }
        try {
            Future<?> f = WRITER.submit(() -> {
                File current = logFile;
                if (current == null && context != null) {
                    current = new File(context.getFilesDir(), "df.log");
                }
                if (current == null) {
                    return;
                }
                File rotated = new File(current.getParentFile(), "df.log.1");
                if (rotated.exists() && rotated.length() > 0) {
                    File dst = new File(destDir, "df.log.1");
                    if (copyFileSafe(rotated, dst)) {
                        result.add(dst);
                    }
                }
                if (current.exists() && current.length() > 0) {
                    File dst = new File(destDir, "df.log");
                    if (copyFileSafe(current, dst)) {
                        result.add(dst);
                    }
                }
            });
            f.get(5000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            Log.w(TAG, "snapshotLogFiles failed: " + t);
        }
        return result;
    }

    /** Newest-last buffer copy, safe to call from UI/background. */
    public static List<String> tail(int count) {
        synchronized (LOCK) {
            List<String> all = new ArrayList<>(RING);
            int from = Math.max(0, all.size() - Math.max(0, count));
            return new ArrayList<>(all.subList(from, all.size()));
        }
    }

    /** Reads the app log file tail (survives process restarts, UTF-8 line-aligned). */
    public static String tailFile(Context context, int maxBytes) {
        if (context != null) {
            install(context);
        }
        flush(1000L);
        File file = logFile;
        if (file == null && context != null) {
            file = new File(context.getFilesDir(), "df.log");
        }
        if (file == null || !file.exists()) {
            return "";
        }
        final File target = file;
        final String[] holder = new String[]{""};
        try {
            Future<?> f = WRITER.submit(() -> holder[0] = readTailAligned(target, maxBytes));
            f.get(3000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
        return holder[0];
    }

    private static String readTailAligned(File file, int maxBytes) {
        if (file == null || !file.exists() || maxBytes <= 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            if (len <= 0) {
                return "";
            }
            long start = Math.max(0L, len - maxBytes);
            raf.seek(start);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int remaining = (int) Math.min(maxBytes, len - start);
            while (remaining > 0) {
                int n = raf.read(buf, 0, Math.min(buf.length, remaining));
                if (n == -1) {
                    break;
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
            byte[] bytes = out.toByteArray();
            int offset = 0;
            if (start > 0) {
                // Advance past partial first line / UTF-8 sequence.
                for (int i = 0; i < bytes.length; i++) {
                    if (bytes[i] == '\n') {
                        offset = i + 1;
                        break;
                    }
                }
            }
            if (offset >= bytes.length) {
                return "";
            }
            return new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Copies new lines from {@code ksu_boot.sh}'s log into the unified app log. */
    public static void syncBootLog(File bootLog) {
        syncBootLog(appContext, bootLog);
    }

    /** Copies new lines from {@code ksu_boot.sh}'s log, persisting offset across restarts. */
    public static void syncBootLog(Context context, File bootLog) {
        if (bootLog == null || !bootLog.exists()) {
            return;
        }
        synchronized (BOOT_SYNC_LOCK) {
            Context ctx = context != null ? context.getApplicationContext() : appContext;
            if (bootLogOffset < 0 && ctx != null) {
                try {
                    SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    bootLogOffset = prefs.getLong(KEY_BOOT_OFFSET, 0L);
                    bootLogMtime = prefs.getLong(KEY_BOOT_MTIME, 0L);
                } catch (Throwable ignored) {
                    bootLogOffset = 0L;
                }
            }
            if (bootLogOffset < 0) {
                bootLogOffset = 0L;
            }
            try (RandomAccessFile raf = new RandomAccessFile(bootLog, "r")) {
                long len = raf.length();
                long mtime = bootLog.lastModified();
                long offset = bootLogOffset;
                if (len < offset) {
                    offset = 0L;
                }
                if (len == offset && mtime == bootLogMtime) {
                    return;
                }
                long start = Math.max(offset, len - 128L * 1024L);
                raf.seek(start);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = raf.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                long endPointer = raf.getFilePointer();
                bootLogOffset = endPointer;
                bootLogMtime = mtime;
                if (ctx != null) {
                    try {
                        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putLong(KEY_BOOT_OFFSET, endPointer)
                                .putLong(KEY_BOOT_MTIME, mtime)
                                .apply();
                    } catch (Throwable ignored) {
                    }
                }
                byte[] raw = out.toByteArray();
                int trimStart = 0;
                if (start > offset && raw.length > 0) {
                    for (int i = 0; i < raw.length; i++) {
                        if (raw[i] == '\n') {
                            trimStart = i + 1;
                            break;
                        }
                    }
                }
                if (trimStart >= raw.length) {
                    return;
                }
                String text = new String(raw, trimStart, raw.length - trimStart, StandardCharsets.UTF_8);
                List<String> formatted = new ArrayList<>();
                String stamp;
                synchronized (LOCK) {
                    stamp = STAMP.format(new Date());
                }
                for (String line : text.split("\n")) {
                    line = line.trim();
                    if (!line.isEmpty()) {
                        formatted.add(stamp + " R ksu_boot: " + line);
                        Log.i(TAG, "ksu_boot: " + line);
                    }
                }
                writeBatch(formatted);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Cheap file reader used for status and config files (strictly bounded by maxBytes). */
    static String readText(File file, int maxBytes) {
        if (file == null || !file.exists() || maxBytes <= 0) {
            return "";
        }
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            while (total < maxBytes) {
                int toRead = Math.min(buf.length, maxBytes - total);
                int n = in.read(buf, 0, toRead);
                if (n == -1) {
                    break;
                }
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean copyFileSafe(File src, File dst) {
        try {
            copyFile(src, dst);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "copyFileSafe failed (" + src.getName() + "): " + t);
            return false;
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }
}
