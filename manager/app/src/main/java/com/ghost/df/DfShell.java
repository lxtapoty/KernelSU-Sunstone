package com.ghost.df;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Command channel backed by standard KernelSU {@code su -c}.
 *
 * Concurrency: each call spawns its own {@code su} process with no static
 * global lock around command execution, so long-running commands never block
 * watchdog probes or UI status checks.
 */
public final class DfShell {
    static final String DONE_MARK = "__DF_DONE__";
    static final String KSUD_PATH = "/data/adb/ksud";

    private static final int MAX_OUTPUT_BYTES = 512 * 1024;
    /** Last exec failure ("Cannot run program ..."), for watchdog diagnostics. */
    private static volatile String sLastError;
    /** Debug-only root channel socket created by ksu_boot.sh (dfdoas). */
    private static final String CHANNEL_NAME = ".dfchan";
    private static final String CHANNEL_DONE = "__DF_DONE__";
    private static volatile File sFilesDir;
    /** `ksud -V` prints e.g. "ksud 3.3.2 (uapi: 7)". */
    private static final Pattern KSUD_VERSION = Pattern.compile("ksud\\s+v?(\\d+(?:\\.\\d+)+)");
    private static final Pattern VALID_VERSION = Pattern.compile(
            "^(?:(?:KernelSU\\s+)?v?)?[1-9]\\d*(?:\\.\\d+){0,3}(?:[-+][A-Za-z0-9._-]+)?$");

    private DfShell() {
    }

    /**
     * Lightweight KernelSU online probe for the watchdog and UI.
     */
    /**
     * True when KernelSU's own kernel module is loaded.
     *
     * <p>On a debug build the dfdoas channel can hand out uid 0 while only the
     * bootstrap module is up (ksu_boot.sh still waits out its escape window),
     * so "root works" must not be mistaken for "KernelSU is installed".
     */
    public static boolean isKsuModuleLoaded() {
        try {
            if (new File("/sys/module/kernelsu").exists()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        String out = exec("test -d /sys/module/kernelsu && echo __ksu_yes", 5000);
        return out != null && out.contains("__ksu_yes");
    }

    public static boolean isKsuOnline() {
        if (!isKsuModuleLoaded()) {
            return false;
        }
        if (queryKsudVersion() != null) {
            return true;
        }
        return isRootUid();
    }

    /** True when the root channel answers as uid 0 (su / ksud both usable). */
    private static boolean isRootUid() {
        String out = exec("id", 4000);
        return out != null && out.contains("uid=0");
    }

    /** Human-readable KernelSU status summary for notifications and UI. */
    public static String ksuSummary() {
        if (!isKsuModuleLoaded()) {
            return "未就绪";
        }
        String ver = queryKsudVersion();
        if (ver != null) {
            return "在线 (" + ver + ")";
        }
        if (isRootUid()) {
            return "在线 (su uid=0)";
        }
        return "未就绪";
    }

    /**
     * KernelSU userspace version, or null when the channel is down.
     *
     * <p>{@code /data/adb/ksud} is 0700 root, so the manager process cannot
     * exec it directly; the version is normally read through the root channel.
     * {@code ksud debug version} only prints the kernel uapi number, so ask
     * {@code -V} for the real userspace version.
     */
    private static String queryKsudVersion() {
        String ver = queryKsudVersionDirect();
        if (ver != null) {
            return ver;
        }
        return parseKsudVersion(exec(KSUD_PATH + " -V 2>/dev/null", 4000));
    }

    private static String parseKsudVersion(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        java.util.regex.Matcher m = KSUD_VERSION.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith(DONE_MARK)) {
                continue;
            }
            if (isValidKsuVersion(line)) {
                return line;
            }
        }
        return null;
    }

    private static String queryKsudVersionDirect() {
        File ksud = new File(KSUD_PATH);
        if (!ksud.exists() || !ksud.canExecute()) {
            return null;
        }
        Process process = null;
        try {
            process = new ProcessBuilder(KSUD_PATH, "-V")
                    .redirectErrorStream(true)
                    .start();
            closeQuietly(process.getOutputStream());
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            AtomicBoolean markerSeen = new AtomicBoolean(false);
            Thread reader = startDrainThread(process.getInputStream(), buf, 4096, null, markerSeen);
            boolean finished = process.waitFor(3000, TimeUnit.MILLISECONDS);
            if (!finished) {
                reapProcess(process);
                reader.join(500);
                return null;
            }
            reader.join(500);
            if (process.exitValue() != 0) {
                return null;
            }
            String text;
            synchronized (buf) {
                text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            return parseKsudVersion(text);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            reapProcess(process);
        }
    }

    private static boolean isValidKsuVersion(String text) {
        if (text == null) {
            return false;
        }
        String s = text.trim();
        if (s.isEmpty() || "0".equals(s)) {
            return false;
        }
        return VALID_VERSION.matcher(s).matches();
    }

    /** Human readable reason of the last failed {@link #exec} call. */
    public static String lastError() {
        return sLastError;
    }

    /** Called by DfService so the debug root channel can be located. */
    static void setFilesDir(File dir) {
        sFilesDir = dir;
    }

    /**
     * Debug-only root channel (dfdoas). Returns null when the channel is not
     * running so callers fall back to su.
     */
    private static String execViaChannel(String script, int timeoutMs) {
        File dir = sFilesDir;
        if (dir == null) {
            return null;
        }
        File sock = new File(dir, CHANNEL_NAME);
        if (!sock.exists()) {
            return null;
        }
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(sock.getAbsolutePath(),
                    LocalSocketAddress.Namespace.FILESYSTEM));
            s.setSoTimeout(Math.max(1000, timeoutMs));
            OutputStream os = s.getOutputStream();
            os.write(script.getBytes(StandardCharsets.UTF_8));
            os.flush();
            s.shutdownOutput();

            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            InputStream is = s.getInputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = is.read(chunk)) != -1) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_OUTPUT_BYTES) {
                    break;
                }
            }
            String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            int idx = text.lastIndexOf(CHANNEL_DONE);
            if (idx < 0) {
                return null;
            }
            return text.substring(0, idx);
        } catch (Throwable t) {
            sLastError = "channel: " + t.getMessage();
            return null;
        } finally {
            closeQuietly(s);
        }
    }

    public static String exec(String script, int timeoutMs) {
        if (script == null) {
            return null;
        }
        int effective = timeoutMs > 0 ? timeoutMs : 15000;
        String viaChannel = execViaChannel(script, effective);
        if (viaChannel != null) {
            return viaChannel;
        }
        // "su" lives in /system/bin; a process that was forked before the module
        // finished loading may not see it through PATH, so retry the absolute path.
        // The *first* failure is the meaningful one: sucompat reports EACCES for
        // "su" when it rejects the caller, while the absolute path just reports
        // ENOENT because the file is absent from this mount namespace.
        sLastError = null;
        String out = execWith("su", script, timeoutMs);
        if (out == null) {
            out = execWith("/system/bin/su", script, timeoutMs);
        }
        return out;
    }

    private static String execWith(String suBin, String script, int timeoutMs) {
        int effectiveTimeout = timeoutMs > 0 ? timeoutMs : 15000;
        Process process = null;
        try {
            process = new ProcessBuilder(suBin, "-c", "/system/bin/sh")
                    .redirectErrorStream(true)
                    .start();

            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            AtomicBoolean doneSeen = new AtomicBoolean(false);
            Thread reader = startDrainThread(
                    process.getInputStream(), buf, MAX_OUTPUT_BYTES, DONE_MARK, doneSeen);

            String payload = "trap '__df_rc=$?; printf \"\\n" + DONE_MARK
                    + " rc=%s\\n\" \"$__df_rc\"' EXIT\n"
                    + script + "\n";
            OutputStream os = process.getOutputStream();
            try {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(os);
            }

            boolean finished = process.waitFor(effectiveTimeout, TimeUnit.MILLISECONDS);
            if (!finished) {
                reapProcess(process);
                reader.join(500);
                return null;
            }
            reader.join(1000);
            String output;
            synchronized (buf) {
                output = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            if (!doneSeen.get() && process.exitValue() != 0) {
                return null;
            }
            return stripDoneMark(output);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            if (sLastError == null) {
                sLastError = String.valueOf(t.getMessage());
            }
            Log.w(DfLog.TAG, "DfShell.exec failed (" + suBin + "): " + t.getMessage());
            return null;
        } finally {
            reapProcess(process);
        }
    }

    private static String stripDoneMark(String output) {
        int idx = output.lastIndexOf(DONE_MARK);
        if (idx < 0) {
            return output;
        }
        return output.substring(0, idx);
    }

    private static Thread startDrainThread(final InputStream is,
                                           final ByteArrayOutputStream buf,
                                           final int maxBytes,
                                           final String marker,
                                           final AtomicBoolean markerSeen) {
        Thread thread = new Thread(() -> {
            byte[] chunk = new byte[8192];
            StringBuilder rollingTail = marker != null ? new StringBuilder(128) : null;
            try {
                int n;
                while ((n = is.read(chunk)) != -1) {
                    synchronized (buf) {
                        if (buf.size() < maxBytes) {
                            int allow = Math.min(n, maxBytes - buf.size());
                            buf.write(chunk, 0, allow);
                        }
                    }
                    if (rollingTail != null && !markerSeen.get()) {
                        String piece = new String(chunk, 0, n, StandardCharsets.UTF_8);
                        rollingTail.append(piece);
                        if (rollingTail.indexOf(marker) >= 0) {
                            markerSeen.set(true);
                        } else if (rollingTail.length() > 256) {
                            rollingTail.delete(0, rollingTail.length() - 128);
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(is);
            }
        }, "df-su-drain");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void reapProcess(Process process) {
        if (process == null) {
            return;
        }
        try {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(500, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            closeQuietly(process.getOutputStream());
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
