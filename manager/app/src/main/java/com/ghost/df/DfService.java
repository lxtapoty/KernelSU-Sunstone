package com.ghost.df;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Persistent foreground watchdog for Sunstone KernelSU status monitoring.
 *
 * Implements notification keep-alive (auto-repost on dismissal), dual-engine
 * wakeup (JobScheduler + AlarmManager), onTaskRemoved self-revival, and
 * bounded WakeLock protection during check passes.
 */
public final class DfService extends Service {
    private static final String COMP = "service";
    private static final String CHANNEL_ID = "df-root";
    private static final int NOTIFICATION_ID = 0xDF01;
    private static final int DISMISS_REQ_CODE = 0xDF11;
    private static final long WATCH_INTERVAL_MS = 60 * 1000L;

    /** UI / manual action: clear strike counter and trigger immediate activation (--now). */
    public static final String ACTION_RESET_AND_ACTIVATE = "me.weishu.kernelsu.action.RESET_AND_ACTIVATE";

    /** UI action: module is online but this process is JNI-blind; restart once if so. */
    public static final String ACTION_RESTART_IF_BLIND = "me.weishu.kernelsu.action.RESTART_IF_BLIND";

    private static final AtomicReference<Thread> ACTIVE_WATCHDOG = new AtomicReference<>(null);

    public static boolean isRunning() {
        Thread t = ACTIVE_WATCHDOG.get();
        return t != null && t.isAlive();
    }

    public static boolean startWatchdog(Context context) {
        return sendAction(context, null);
    }

    public static boolean sendAction(Context context, String action) {
        if (context == null) {
            return false;
        }
        Intent service = new Intent(context, DfService.class);
        if (action != null) {
            service.setAction(action);
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
            return true;
        } catch (Throwable t) {
            DfLog.w(COMP, "startForegroundService failed (" + action + "), trying fallback: " + t);
            try {
                context.startService(service);
                return true;
            } catch (Throwable t2) {
                DfLog.e(COMP, "startService fallback failed (" + action + "): " + t2);
                return false;
            }
        }
    }

    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean manualInFlight = new AtomicBoolean(false);
    private ExecutorService actionExecutor;
    private volatile Thread instanceWatchdog;
    private BroadcastReceiver screenUnlockReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        actionExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "df-service-action");
            t.setDaemon(true);
            return t;
        });
        try {
            ensureChannel(this);
        } catch (Throwable t) {
            android.util.Log.w("DFL", "DfService.onCreate ensureChannel failed: " + t);
        }
        DfShell.setFilesDir(getFilesDir());
        rotateTimeline();
        timeline(this, "service-start");
        publishDebugChannel();
        registerUserPresentReceiver();
        actionExecutor.execute(() -> {
            try {
                DfLog.install(this);
                BootScheduler.schedule(this);
                KeepAliveHelper.scheduleKeepAliveAlarm(this, KeepAliveHelper.ALARM_INTERVAL_MS);
                ExploitRunner.deployAssets(this, s -> DfLog.i("assets", s));
            } catch (Throwable t) {
                android.util.Log.w("DFL", "DfService async init failed: " + t);
            }
        });
    }

    /** Rotates .timeline at boot so the last three boots survive a reboot. */
    private void rotateTimeline() {
        try {
            File cur = new File(getFilesDir(), ".timeline");
            if (!cur.exists()) {
                return;
            }
            String text = DfLog.readText(cur, 256);
            String boot = DfLog.readText(new File("/proc/sys/kernel/random/boot_id"), 64).trim();
            if (text != null && !boot.isEmpty() && text.startsWith("#boot=" + boot)) {
                return;
            }
            File one = new File(getFilesDir(), ".timeline.1");
            File two = new File(getFilesDir(), ".timeline.2");
            if (two.exists()) {
                //noinspection ResultOfMethodCallIgnored
                two.delete();
            }
            if (one.exists()) {
                //noinspection ResultOfMethodCallIgnored
                one.renameTo(two);
            }
            //noinspection ResultOfMethodCallIgnored
            cur.renameTo(one);
        } catch (Throwable t) {
            DfLog.w(COMP, "timeline rotate failed: " + t);
        }
    }

    /** Appends one boot-timeline line; cheap and safe to call from any thread. */
    static void timeline(Context context, String event) {
        if (context == null) {
            return;
        }
        try {
            File f = new File(context.getFilesDir(), ".timeline");
            boolean fresh = !f.exists() || f.length() == 0;
            String stamp = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date());
            StringBuilder sb = new StringBuilder();
            if (fresh) {
                String boot = DfLog.readText(new File("/proc/sys/kernel/random/boot_id"), 64).trim();
                sb.append("#boot=").append(boot).append('\n');
            }
            sb.append(stamp).append(' ').append(event).append('\n');
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, true)) {
                out.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Debug builds expose a root command channel: ksu_boot.sh starts dfdoas
     * when this file points at the packaged binary. Release builds remove it.
     */
    private void publishDebugChannel() {
        try {
            boolean debuggable =
                    (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            File marker = new File(getFilesDir(), ".dfdoas_path");
            if (!debuggable) {
                if (marker.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    marker.delete();
                }
                return;
            }
            File bin = new File(getApplicationInfo().nativeLibraryDir, "libdfdoas.so");
            if (!bin.exists()) {
                DfLog.w(COMP, "debug channel binary missing: " + bin.getAbsolutePath());
                return;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(marker, false);
            try {
                out.write((bin.getAbsolutePath() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            DfLog.i(COMP, "debug root channel requested: " + bin.getAbsolutePath());
        } catch (Throwable t) {
            DfLog.w(COMP, "publishDebugChannel failed: " + t);
        }
    }

    private void registerUserPresentReceiver() {
        try {
            BroadcastReceiver rx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (Intent.ACTION_USER_PRESENT.equals(intent != null ? intent.getAction() : null)) {
                        submitAction(() -> {
                            DfLog.syncBootLog(DfService.this, ExploitRunner.bootLogFile(DfService.this));
                            KeepAliveHelper.scheduleKeepAliveAlarm(
                                    DfService.this, KeepAliveHelper.ALARM_INTERVAL_MS);
                        });
                    }
                }
            };
            IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(rx, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(rx, filter);
            }
            screenUnlockReceiver = rx;
        } catch (Throwable t) {
            DfLog.w(COMP, "registerUserPresentReceiver failed: " + t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        boolean fgOk = false;
        try {
            ensureChannel(this);
            Notification n = buildNotification(this, "看门狗运行中 · KernelSU 状态监控");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            fgOk = true;
        } catch (Throwable t) {
            DfLog.e(COMP, "startForeground failed on API " + Build.VERSION.SDK_INT
                    + " (action=" + action + "): " + t);
        }

        if (!fgOk) {
            if (ACTION_RESET_AND_ACTIVATE.equals(action)) {
                final boolean alreadyRunning = isRunning();
                submitAction(() -> {
                    try {
                        DfLog.install(this);
                        resetAndActivateOnce();
                    } finally {
                        if (!alreadyRunning) {
                            stopSelf(startId);
                        }
                    }
                });
                return alreadyRunning ? START_STICKY : START_NOT_STICKY;
            }
            if (ACTION_RESTART_IF_BLIND.equals(action) && isRunning()) {
                submitAction(() -> restartIfBlind("ui poll", true));
                return START_STICKY;
            }
            if (!isRunning()) {
                BootScheduler.scheduleImmediate(this);
                KeepAliveHelper.scheduleKeepAliveAlarm(this, 60_000L);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }

        if (isRunning()) {
            DfLog.i(COMP, "watchdog already running, action=" + action);
            // ksu_boot.sh starts this service on every boot; startForeground()
            // re-posts the placeholder text, which used to overwrite the real
            // "KernelSU 在线" status. Re-assert it off the main thread.
            submitAction(() -> {
                try {
                    refreshNotification(this, "KernelSU " + DfShell.ksuSummary());
                } catch (Throwable t) {
                    DfLog.w(COMP, "status refresh after start failed: " + t);
                }
            });
            if (ACTION_RESET_AND_ACTIVATE.equals(action)) {
                submitManualReset();
            } else if (ACTION_RESTART_IF_BLIND.equals(action)) {
                submitAction(() -> restartIfBlind("ui poll", true));
            } else if (action != null) {
                submitAction(this::recoverOnce);
            }
            return START_STICKY;
        }

        stopped.set(false);
        final boolean immediateReset = ACTION_RESET_AND_ACTIVATE.equals(action);
        Thread candidate = new Thread(() -> watchdog(immediateReset), "df-watchdog");
        Thread prev = ACTIVE_WATCHDOG.get();
        if ((prev == null || !prev.isAlive()) && ACTIVE_WATCHDOG.compareAndSet(prev, candidate)) {
            instanceWatchdog = candidate;
            candidate.start();
        } else if (immediateReset) {
            submitManualReset();
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        DfLog.w(COMP, "task removed from recents; scheduling immediate keep-alive revival");
        KeepAliveHelper.scheduleKeepAliveAlarm(this, 3000L);
        BootScheduler.scheduleImmediate(this);
        super.onTaskRemoved(rootIntent);
    }

    private void submitAction(Runnable task) {
        ExecutorService exec = actionExecutor;
        if (exec != null && !exec.isShutdown()) {
            exec.execute(task);
        }
    }

    private void submitManualReset() {
        if (!manualInFlight.compareAndSet(false, true)) {
            DfLog.i(COMP, "manual reset & activate already in flight; skipping duplicate trigger");
            return;
        }
        submitAction(() -> {
            try {
                resetAndActivateOnce();
            } finally {
                manualInFlight.set(false);
            }
        });
    }

    private void watchdog(boolean immediateReset) {
        final Thread self = Thread.currentThread();
        try {
            DfLog.install(this);
            ExploitRunner.deployAssets(this, s -> DfLog.i("assets", s));
            if (immediateReset) {
                ExploitRunner.resetBreaker(this);
            }
            PowerManager.WakeLock initWl = KeepAliveHelper.acquireShortWakeLock(this, "init", 15_000L);
            boolean ready;
            try {
                ready = ensureRootWithRetries(immediateReset);
                DfLog.syncBootLog(this, ExploitRunner.bootLogFile(this));
            } finally {
                KeepAliveHelper.releaseWakeLock(initWl);
            }
            DfLog.event(COMP, ready ? "root-ready" : "root-pending",
                    ready ? DfShell.ksuSummary() : ExploitRunner.breakerReason(this));

            if (ready) {
                onRootReady();
            } else if (ExploitRunner.isBreakerTripped(this)) {
                refreshNotification(this, "防砖熔断已触发，已暂停自动加载");
            } else {
                // The crown may have completed while ensure kept failing in
                // this blind process (release: no su). Restart right away
                // instead of waiting ~60s for the first watchdog pass, and
                // replace the placeholder notification with the real state.
                restartIfBlind("initial ensure", false);
                refreshNotification(this, "KernelSU 未就绪 · 等待引导");
            }

            while (!stopped.get() && !self.isInterrupted()) {
                try {
                    Thread.sleep(WATCH_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (stopped.get()) {
                    break;
                }
                PowerManager.WakeLock passWl = KeepAliveHelper.acquireShortWakeLock(this, "pass", 15_000L);
                try {
                    DfLog.syncBootLog(this, ExploitRunner.bootLogFile(this));
                    if (!DfShell.isKsuOnline()) {
                        String reason = ExploitRunner.breakerReason(this);
                        if (reason != null) {
                            refreshNotification(this, "防砖熔断已触发，已暂停自动加载");
                            DfLog.w(COMP, "watchdog paused: " + reason);
                            continue;
                        }
                        if (!ExploitRunner.isNativeRunnerPresent(this)) {
                            continue;
                        }
                        // Sysfs-loaded but JNI-blind (forked before the crown):
                        // restart at the first pass after insmod instead of
                        // waiting for ksu_boot.sh's survival marker below.
                        // No-ops when the module is offline or this process
                        // is healthy; the once-per-boot marker bounds loops.
                        restartIfBlind("watchdog pass", false);
                        // A watchdog process that was started before the module
                        // finished loading is denied exec("su") for the rest of its
                        // life, even though the kernel is up and crowning succeeded
                        // (sucompat rejects it). Re-forking the app once per boot
                        // fixes it (verified on device). Gate on ksu_boot.sh's
                        // per-boot marker: the exec error alone cannot distinguish
                        // "module loaded, stale process" from "no module yet".
                        if (ExploitRunner.isKsuLoadedThisBoot(this)
                                && !ExploitRunner.isBootHandoffActive(this)
                                && markSelfRestart()) {
                            String execError = DfShell.lastError();
                            selfRestart("module loaded but su unavailable for this process"
                                    + (execError == null ? "" : ": " + execError));
                            return;
                        }
                        DfLog.w(COMP, "KernelSU offline, attempting recovery");
                        if (ensureRootWithRetries(false)) {
                            onRootReady();
                        } else {
                            DfLog.e(COMP, "KernelSU recovery failed, will retry");
                        }
                    }
                } catch (Throwable t) {
                    DfLog.e(COMP, "watchdog pass failed: " + t);
                } finally {
                    KeepAliveHelper.releaseWakeLock(passWl);
                }
            }
        } catch (Throwable t) {
            DfLog.e(COMP, "watchdog crashed: " + android.util.Log.getStackTraceString(t));
        } finally {
            ACTIVE_WATCHDOG.compareAndSet(self, null);
        }
    }

    private boolean ensureRootWithRetries(boolean immediate) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (stopped.get() || Thread.currentThread().isInterrupted()) {
                return false;
            }
            String reason = ExploitRunner.breakerReason(this);
            if (reason != null && !DfShell.isKsuOnline()) {
                DfLog.e(COMP, "circuit breaker tripped, aborting retry loop: " + reason);
                refreshNotification(this, "防砖熔断已触发，已暂停自动加载");
                return false;
            }
            if (!DfShell.isKsuOnline() && !ExploitRunner.isNativeRunnerPresent(this)) {
                DfLog.w(COMP, "native runner not present; aborting retry loop");
                return false;
            }
            DfLog.i(COMP, "ensure KernelSU " + attempt + "/3 (immediate=" + immediate + ")");
            if (ExploitRunner.ensureRootChannel(this, s -> DfLog.i("loader", s), immediate)
                    || DfShell.isKsuOnline()) {
                return true;
            }
            if (ExploitRunner.isBreakerTripped(this)) {
                return false;
            }
            if (ExploitRunner.isBootHandoffActive(this)) {
                DfLog.i(COMP, "ksu_boot.sh handoff still active; skipping immediate retry");
                return false;
            }
            if (attempt < 3) {
                // Back off instead of hammering: the first failure is usually
                // boot-time memory pressure evicting the vendor page cache.
                long delay = attempt == 1 ? 3000L : 10000L;
                DfLog.i(COMP, "retry in " + (delay / 1000L) + "s (stage="
                        + ExploitRunner.lastStage(this) + ")");
                timeline(this, "retry-in-" + (delay / 1000L) + "s");
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** True at most once per boot; used to guard the one-shot self restart. */
    private boolean markSelfRestart() {
        try {
            String bootId = DfLog.readText(new File("/proc/sys/kernel/random/boot_id"), 64).trim();
            if (bootId.isEmpty()) {
                return false;
            }
            SharedPreferences sp = getSharedPreferences("df_self", MODE_PRIVATE);
            if (bootId.equals(sp.getString("restart_boot_id", ""))) {
                return false;
            }
            sp.edit().putString("restart_boot_id", bootId).apply();
            return true;
        } catch (Throwable t) {
            DfLog.w(COMP, "self-restart bookkeeping failed: " + t);
            return false;
        }
    }

    private void selfRestart(String why) {
        selfRestart(why, false);
    }

    private void selfRestart(String why, boolean relaunchUi) {
        DfLog.w(COMP, "self-restart to refresh KernelSU handles: " + why);
        timeline(this, "self-restart");
        try {
            KeepAliveHelper.scheduleKeepAliveAlarm(this, 4000L);
            BootScheduler.scheduleImmediate(this);
        } catch (Throwable t) {
            DfLog.w(COMP, "self-restart scheduling failed: " + t);
        }
        if (relaunchUi) {
            // The UI asked for this restart: bring MainActivity back in the
            // fresh process so the user lands on the now-working home page
            // instead of a dead task.
            try {
                Intent ui = new Intent(this, me.weishu.kernelsu.ui.MainActivity.class);
                ui.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    flags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent pi = PendingIntent.getActivity(this, 0xDF12, ui, flags);
                AlarmManager am = getSystemService(AlarmManager.class);
                long at = SystemClock.elapsedRealtime() + 2500L;
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                    }
                }
            } catch (Throwable t) {
                DfLog.w(COMP, "self-restart UI relaunch scheduling failed: " + t);
            }
        }
        final int pid = android.os.Process.myPid();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1200L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            DfLog.i(COMP, "self-restart now (pid " + pid + ")");
            android.os.Process.killProcess(pid);
        }, "df-self-restart");
        t.setDaemon(true);
        t.start();
    }

    /**
     * The kernel install the manager driver fd only in the setresuid hook when
     * zygote forks a process, and only if this APK is already crowned then. A
     * process forked before the late-load insmod therefore stays JNI-blind for
     * its whole life (isManager never turns true), even though the module is
     * online and the notification/card say so. Detect that state and restart
     * into a fresh process exactly once per boot; the once-per-boot marker
     * also caps the damage when crowning genuinely fails (bad signature):
     * one restart, then the unsupported page is the truthful answer.
     */
    private void restartIfBlind(String why, boolean relaunchUi) {
        try {
            // Gate on the raw sysfs probe, NOT isKsuOnline(): the latter also
            // requires a working root channel, which is exactly what a blind
            // release process lacks (su exec fails, ksud is 0700 root), so it
            // would never fire outside debug builds.
            if (!DfShell.isKsuModuleLoaded()) {
                return;
            }
            // Small grace for the throne scan to settle after insmod before
            // declaring this process blind.
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!DfShell.isKsuModuleLoaded() || me.weishu.kernelsu.Natives.isManagerNow()) {
                return;
            }
            if (!markSelfRestart()) {
                DfLog.i(COMP, "JNI-blind process detected (" + why
                        + ") but the once-per-boot restart is already spent");
                return;
            }
            DfLog.w(COMP, "process forked before crown has no KernelSU driver fd ("
                    + why + "); restarting into a fresh process");
            selfRestart("blind JNI in pre-crown process: " + why, relaunchUi);
        } catch (Throwable t) {
            DfLog.w(COMP, "restartIfBlind failed: " + t);
        }
    }

    private void onRootReady() {
        timeline(this, "root-ready");
        String summary = DfShell.ksuSummary();
        if (summary.startsWith("在线")) {
            // Success is success: clear any strike ksu_boot.sh left behind when
            // its survival check was cut short, so the next boot starts clean.
            ExploitRunner.resetBreaker(this);
            // Boot-autostarted process forked before the crown is JNI-blind
            // forever; restart it into a fresh process once (no UI relaunch:
            // the user may not even have the app open yet).
            restartIfBlind("root-ready", false);
        }
        DfLog.event(COMP, "root-ready", summary);
        DfLog.syncBootLog(this, ExploitRunner.bootLogFile(this));
        refreshNotification(this, "KernelSU " + summary);
        try {
            // HyperOS blocks BOOT_COMPLETED for apps whose auto-start switch is
            // off, which silently kills the watchdog after a reboot. Re-assert
            // it once the root channel is up (throttled inside the helper).
            KeepAliveHelper.ensureAutoStart(this);
            KeepAliveHelper.ensureDozeWhitelist(this);
        } catch (Throwable t) {
            DfLog.w(COMP, "keepalive auto-start hook failed: " + t);
        }
        try {
            applyModuleStagesOnce();
        } catch (Throwable t) {
            DfLog.w(COMP, "module stage hook failed: " + t);
        }
        try {
            // Independent of the late-load flag above: ksud late-load
            // force-stops this process mid-sequence (it restarts the
            // manager at the end of its stages), which kills any thread
            // started from applyModuleStagesOnce before it can act. The
            // restarted process lands here again and retries; the
            // sequence's own per-boot flag keeps it to once per boot.
            startVectorSequence();
        } catch (Throwable t) {
            DfLog.w(COMP, "vector sequence start failed: " + t);
        }
    }

    /**
     * Apply the KernelSU module stages (late-load: metamodule image + OverlayFS
     * mounts, post-mount, service, boot-completed) once per boot from this
     * process, which runs in the ksu domain.
     *
     * <p>The init-domain handoff cannot loop-mount the metamodule image:
     * SELinux denies init the loop_device ioctl and the KernelSU driver
     * refuses to grant init a root shell, while the same official ksud
     * command works from a ksu-domain shell. Guarded by a per-boot flag file
     * because late-load restarts the manager - the restarted instance must
     * not trigger it again.
     */
    private void applyModuleStagesOnce() {
        String bootId = DfShell.exec("cat /proc/sys/kernel/random/boot_id 2>/dev/null", 4000);
        bootId = bootId == null ? "" : bootId.trim().replaceAll("[^0-9a-zA-Z-]", "");
        if (bootId.isEmpty()) {
            return;
        }
        File flag = new File(getFilesDir(), ".lateload_" + bootId);
        if (flag.exists()) {
            return;
        }
        // Stale flags from previous boots are useless now; keep the dir tidy.
        File[] old = getFilesDir().listFiles((dir, name) -> name.startsWith(".lateload_"));
        if (old != null) {
            for (File f : old) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        String mounted = DfShell.exec(
                "grep -q 'meta-overlayfs/mnt' /proc/1/mounts && echo __df_mounted", 8000);
        if (mounted != null && mounted.contains("__df_mounted")) {
            try {
                //noinspection ResultOfMethodCallIgnored
                flag.createNewFile();
            } catch (Throwable ignored) {
            }
            DfLog.i(COMP, "module stages already applied this boot");
            applyLateLoadFixups();
            return;
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            flag.createNewFile();
        } catch (Throwable ignored) {
        }
        DfLog.i(COMP, "applying module stages via ksud late-load (ksu domain)");
        String out = DfShell.exec("/data/adb/ksud late-load --package-name " + getPackageName()
                + " 2>&1; echo __df_lateload_rc=$?", 60000);
        out = out == null ? "" : out.trim();
        if (out.length() > 400) {
            out = out.substring(out.length() - 400);
        }
        DfLog.i(COMP, "late-load result: " + out);
        applyLateLoadFixups();
    }

    /**
     * Post-late-load fixups for daemons that end up in the init domain in
     * late-load mode (verified on device with NyaZygisk):
     *
     * <ul>
     *   <li>The Zygisk daemon runs as u:r:init:s0 and SELinux denies its
     *       accept() on the companion socket (zygote peer), making it spin at
     *       ~100% CPU logging {@code Permission denied}. Granting
     *       {@code allow init zygote unix_stream_socket accept} stops it
     *       immediately. (The module's own sepolicy.rule lacks this rule
     *       because on a normal boot the daemon runs in the ksu domain.)</li>
     *   <li>sulogd likewise cannot write its log from init domain and retries
     *       every 3s forever; the feature is only an audit log, so disable
     *       and save it (it otherwise reverts on reboot).</li>
     * </ul>
     */
    private void applyLateLoadFixups() {
        // Three separate exec() calls on purpose: chaining them with ';' in
        // one script silently dropped everything after the first command
        // when run from the app (only the sepolicy patch took effect).
        // </dev/null keeps ksud from consuming the script feed either way.
        String[] cmds = {
                "/data/adb/ksud sepolicy patch 'allow init zygote unix_stream_socket accept' </dev/null 2>&1",
                "/data/adb/ksud feature set sulog 0 </dev/null 2>&1",
                "/data/adb/ksud feature save </dev/null 2>&1",
        };
        StringBuilder sb = new StringBuilder();
        for (String cmd : cmds) {
            try {
                String out = DfShell.exec(cmd, 20000);
                if (out != null) {
                    sb.append(out.trim()).append(" | ");
                }
            } catch (Throwable t) {
                DfLog.w(COMP, "late-load fixup failed: " + t);
            }
        }
        String combined = sb.toString().trim();
        if (combined.length() > 400) {
            combined = combined.substring(combined.length() - 400);
        }
        DfLog.i(COMP, "late-load fixups: " + combined);
    }

    /**
     * Vector (Xposed) activation sequencing for late-load, once per boot.
     *
     * <p>Verified on device: the Zygisk provider rearms the already-running
     * system_server during late-load, before Vector's {@code vectord} daemon
     * has started. Vector's native lib then polls for the {@code serial_vector}
     * binder for only ~10 s, misses it, and aborts framework activation for
     * that system_server instance (vectord itself comes up fine a minute
     * later). Restarting system_server once vectord is already running lets
     * the freshly forked system_server's lib find the binder on its first
     * poll. Strictly guarded: requires the zygisk_vector module enabled and
     * a live vectord, writes the per-boot flag before any kill, and never
     * kills twice.
     */
    private static final AtomicBoolean sVectorSeqStarted = new AtomicBoolean(false);

    private void startVectorSequence() {
        if (!sVectorSeqStarted.compareAndSet(false, true)) {
            return;
        }
        final Context ctx = getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                String bootId = DfShell.exec(
                        "cat /proc/sys/kernel/random/boot_id 2>/dev/null", 4000);
                bootId = bootId == null ? ""
                        : bootId.trim().replaceAll("[^0-9a-zA-Z-]", "");
                if (bootId.isEmpty()) {
                    sVectorSeqStarted.set(false);
                    return;
                }
                vectorSequence(ctx, bootId);
            } catch (Throwable err) {
                DfLog.w(COMP, "vector sequence failed: " + err);
            }
        }, "df-vector-seq");
        t.start();
    }

    private void vectorSequence(Context ctx, String bootId) {
        File flag = new File(ctx.getFilesDir(), ".vectorseq_" + bootId);
        if (flag.exists()) {
            return;
        }
        DfLog.i(COMP, "vector seq: start boot=" + bootId);
        String enabled = DfShell.exec(
                "test -f /data/adb/modules/zygisk_vector/module.prop"
                        + " && ! test -e /data/adb/modules/zygisk_vector/disable"
                        + " && echo __df_vector_on", 8000);
        if (enabled == null || !enabled.contains("__df_vector_on")) {
            DfLog.i(COMP, "vector seq: zygisk_vector module absent/disabled, skipping");
            return;
        }
        // Wait for vectord (service stage started it during late-load; allow
        // generous time for its Java daemon to come up).
        int vectordPid = 0;
        for (int i = 0; i < 12; i++) {
            vectordPid = pidof("vectord");
            if (vectordPid > 0) {
                break;
            }
            sleepQuiet(10000);
        }
        if (vectordPid <= 0) {
            DfLog.i(COMP, "vector seq: vectord not running, skipping system_server restart");
            return;
        }
        int ssPid = pidof("system_server");
        if (ssPid <= 0) {
            DfLog.w(COMP, "vector seq: no system_server pid, skipping");
            return;
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            flag.createNewFile();
        } catch (Throwable ignored) {
        }
        File[] old = getFilesDir().listFiles((dir, name) -> name.startsWith(".vectorseq_")
                && !name.equals(flag.getName()));
        if (old != null) {
            for (File f : old) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        DfLog.i(COMP, "vector seq: vectord=" + vectordPid + " system_server=" + ssPid
                + "; restarting system_server once");
        DfShell.exec("kill " + ssPid + " </dev/null 2>&1", 8000);
        int newSs = 0;
        for (int i = 0; i < 12; i++) {
            sleepQuiet(5000);
            int p = pidof("system_server");
            if (p > 0 && p != ssPid) {
                newSs = p;
                break;
            }
        }
        DfLog.i(COMP, "vector seq: system_server restarted old=" + ssPid + " new=" + newSs);
        if (newSs > 0 && pidof("vectord") <= 0) {
            DfLog.i(COMP, "vector seq: vectord died with old system_server; relaunching");
            DfShell.exec("cd /data/adb/modules/zygisk_vector"
                    + " && /data/adb/ksu/bin/busybox unshare --propagation slave -m"
                    + " /data/adb/modules/zygisk_vector/daemon --system-server-max-retry=3"
                    + " >/data/local/tmp/vectord.out 2>&1 </dev/null &", 10000);
            sleepQuiet(5000);
            DfLog.i(COMP, "vector seq: vectord after relaunch=" + pidof("vectord"));
        }
    }

    private int pidof(String name) {
        String out = DfShell.exec("pidof " + name + " 2>/dev/null", 5000);
        if (out == null) {
            return 0;
        }
        out = out.trim().split("\\s+")[0];
        try {
            return Integer.parseInt(out);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void recoverOnce() {
        if (ensureRootWithRetries(false)) {
            onRootReady();
        }
    }

    private void resetAndActivateOnce() {
        DfLog.i(COMP, "manual reset breaker & activate KSU (--now)");
        ExploitRunner.resetBreaker(this);
        if (ensureRootWithRetries(true)) {
            onRootReady();
            return;
        }
        // The user asked for activation: if the module is already up but this
        // process is stale, re-fork right away instead of waiting for the next
        // watchdog pass (which would only repeat the same skip).
        if (ExploitRunner.isKsuLoadedThisBoot(this) && !ExploitRunner.isBootHandoffActive(this)) {
            refreshNotification(this, "正在重启应用以刷新 KernelSU 通道…");
            selfRestart("manual activation needs a fresh process");
        }
    }

    @Override
    public void onDestroy() {
        stopped.set(true);
        BroadcastReceiver rx = screenUnlockReceiver;
        if (rx != null) {
            try {
                unregisterReceiver(rx);
            } catch (Throwable ignored) {
            }
            screenUnlockReceiver = null;
        }
        Thread w = instanceWatchdog;
        if (w != null) {
            w.interrupt();
            ACTIVE_WATCHDOG.compareAndSet(w, null);
        }
        if (actionExecutor != null) {
            actionExecutor.shutdownNow();
        }
        // Schedule wakeup revival in case the OEM kills the service unexpectedly.
        KeepAliveHelper.scheduleKeepAliveAlarm(this, 60_000L);
        BootScheduler.schedule(this);
        DfLog.w(COMP, "watchdog service destroyed; scheduled keep-alive revival");
        super.onDestroy();
    }

    private static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Sunstone 常驻保活", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("保持 Sunstone 看门狗后台常驻并监控 KernelSU 状态");
            channel.setShowBadge(false);
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private static Notification buildNotification(Context context, String text) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(context, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(context);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            builder.setContentIntent(PendingIntent.getActivity(context, 0, launch, piFlags));
        }
        // Re-post automatically if the ongoing notification is swiped away on Android 14+.
        Intent dismissIntent = new Intent(context, KeepAliveReceiver.class);
        dismissIntent.setAction(KeepAliveReceiver.ACTION_NOTIFICATION_DISMISSED);
        builder.setDeleteIntent(PendingIntent.getBroadcast(context, DISMISS_REQ_CODE, dismissIntent, piFlags));

        return builder
                .setContentTitle("KernelSU · Sunstone 常驻守护")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .build();
    }

    /** Refresh the foreground notification with the latest status. */
    static void refreshNotification(Context context, String summary) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !manager.areNotificationsEnabled()) {
                return;
            }
            ensureChannel(context);
            manager.notify(NOTIFICATION_ID, buildNotification(context, summary));
        } catch (Throwable t) {
            DfLog.w(COMP, "notification refresh failed: " + t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
