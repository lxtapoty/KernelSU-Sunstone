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
                    } else {
                        // onRootReady() only runs on the offline->online edge.
                        // When it ran while ksu_boot.sh was still in its 30s
                        // survival check, applyModuleStagesOnce() deferred and
                        // was never retried. Re-check the handoff verdict on
                        // every pass while root stays online.
                        try {
                            applyModuleStagesOnce();
                        } catch (Throwable t) {
                            DfLog.w(COMP, "module stage retry failed: " + t);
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
        // NOTE: no Vector/system_server sequencing here anymore. Relaunch
        // experiments (54/55) proved the Vector bridge never responds in a
        // rearmed system_server, and vectord itself restarts system_server
        // on bridge failure - sequencing only caused restart churn.
    }

    /** Boot-scoped stage verdict, written atomically by ksu_boot.sh. */
    private static final String STAGES_FILE = ".ksu_stages";
    /** Marks a successful in-process late-load for one boot. */
    private static final String LATELOAD_FLAG = ".lateload_";
    /** Marks a failed in-process late-load for one boot: "<attempts> <uptime>". */
    private static final String LATELOAD_FAIL = ".lateload_fail_";
    private static final long LATELOAD_COOLDOWN_MS = 180_000L;
    private static final long LATELOAD_BUSY_MS = 240_000L;
    private static final int LATELOAD_MAX_FALLBACKS = 2;

    private final Object stagesPassLock = new Object();
    private volatile long stagesPassBusyUntil;

    /**
     * Apply the KernelSU module stages exactly once per boot.
     *
     * <p><b>Single entry point.</b> {@code ksu_boot.sh} already runs
     * {@code ksud late-load} right after insmod; this method exists only as a
     * fallback for the case where the module was already up when this build
     * was installed (so no handoff ran in this boot). Running both in the same
     * boot is not survivable: {@code ksud late-load} has no interlock with
     * itself, so two runs loop-mount the same {@code modules.img} with two
     * loop devices, stack a second overlay on {@code /system} inside init's
     * mount namespace, execute every module stage script twice and
     * non-atomically replace {@code /data/adb/ksud}.
     *
     * <p><b>Works without modules.</b> No metamodule / no {@code modules.img}
     * simply means "nothing to mount". That is a valid, final outcome and is
     * recorded by the handoff as {@code mount=none, rc=0}; it must never be
     * mistaken for "not applied yet", which is how the old
     * {@code grep meta-overlayfs/mnt /proc/1/mounts} probe retried forever.
     * (The metamodule contract tags every mount it makes with {@code source=KSU},
     * so a line starting with {@code KSU } in {@code /proc/1/mounts} is the
     * authoritative "applied" signal. The bare {@code /data/adb/modules} path
     * token is deliberately NOT matched: loop images mounted under that
     * directory would false-positive.)
     */
    private void applyModuleStagesOnce() {
        String bootId = readBootId();
        if (bootId.isEmpty()) {
            // su is not usable from this process yet (pre-crown / blind).
            return;
        }
        synchronized (stagesPassLock) {
            long now = SystemClock.elapsedRealtime();
            if (now < stagesPassBusyUntil) {
                DfLog.i(COMP, "module stages: previous pass still running, skipping");
                return;
            }
            stagesPassBusyUntil = now + LATELOAD_BUSY_MS;
        }
        try {
            runModuleStagesPass(bootId);
        } finally {
            synchronized (stagesPassLock) {
                stagesPassBusyUntil = 0L;
            }
        }
    }

    private void runModuleStagesPass(String bootId) {
        // 1) The init-domain handoff owns the pipeline while it is running.
        //    Defer instead of racing it; the next watchdog pass re-checks.
        if (ExploitRunner.isBootHandoffActive(this)) {
            DfLog.i(COMP, "module stages: ksu_boot.sh handoff active, deferring");
            return;
        }

        // 2) A handoff verdict for this boot always wins, whatever it says.
        File done = new File(getFilesDir(), LATELOAD_FLAG + bootId);
        String verdict = readStagesVerdict(bootId);
        if (verdict != null) {
            if (!verdict.startsWith("rc=0")) {
                // The handoff finished and failed. Do not run a second
                // late-load on top of a half-applied one; the next boot
                // starts from a clean state.
                DfLog.w(COMP, "module stages: handoff verdict " + verdict
                        + "; not repeating late-load this boot");
                return;
            }
            if (done.exists()) {
                // Already accounted for (and fixups are idempotent but not
                // free): nothing to do on later watchdog passes.
                return;
            }
            DfLog.i(COMP, "module stages: handoff verdict " + verdict
                    + " (this boot, no second late-load)");
            markLateloadDone(bootId);
            applyLateLoadFixups();
            return;
        }

        // 3) No verdict: the module was already up when this build landed, so
        //    no handoff ran this boot. Fall back to one late-load, bounded and
        //    spaced out so a failure cannot turn into a restart loop (the
        //    late-load itself force-stops this app at the end).
        if (done.exists()) {
            return;
        }
        int attempts = readLateloadFailures(bootId);
        if (attempts >= LATELOAD_MAX_FALLBACKS) {
            DfLog.w(COMP, "module stages: " + attempts + " fallback attempts this boot failed;"
                    + " leaving module stages to the next boot");
            return;
        }
        if (attempts > 0 && lateloadCoolingDown(bootId)) {
            DfLog.i(COMP, "module stages: fallback cooling down after attempt " + attempts);
            return;
        }
        if (!DfShell.isKsuOnline()) {
            return;
        }
        // Positive-only probe: if module roots are already stacked, an earlier
        // build's handoff did the work (it predates the verdict file). The
        // *absence* of the overlay proves nothing - with no modules at all
        // there is nothing to mount - so it is only ever used to skip, never
        // as a reason to retry.
        String applied = DfShell.exec(
                "awk '$1==\"KSU\"{n++} END{print n+0}' /proc/1/mounts 2>/dev/null", 8000);
        applied = applied == null ? "" : applied.trim();
        if (!applied.isEmpty() && !"0".equals(applied) && applied.matches("\\d+")) {
            DfLog.i(COMP, "module stages: overlay already applied by an earlier build;"
                    + " treating this boot as done");
            markLateloadDone(bootId);
            applyLateLoadFixups();
            return;
        }
        DfLog.i(COMP, "module stages: no handoff verdict, running ksud late-load"
                + " (ksu domain, attempt " + (attempts + 1) + ")");
        String out = DfShell.exec("/data/adb/ksud late-load --package-name " + getPackageName()
                + " </dev/null 2>&1; echo __df_lateload_rc=$?", 120_000);
        out = out == null ? "" : out.trim();
        boolean completed = out.contains("__df_lateload_rc=");
        boolean ok = out.contains("__df_lateload_rc=0");
        if (out.length() > 400) {
            out = out.substring(out.length() - 400);
        }
        DfLog.i(COMP, "late-load result: " + out);
        if (!completed) {
            // Timed out: DfShell only kills the wrapper, the uid-0 ksud may
            // still be mounting. Do not touch sepolicy now, and do not call it
            // a success - the next pass retries after the cooldown.
            recordLateloadFailure(bootId, attempts + 1);
            return;
        }
        if (!ok) {
            recordLateloadFailure(bootId, attempts + 1);
            return;
        }
        markLateloadDone(bootId);
        applyLateLoadFixups();
    }

    private String readBootId() {
        String bootId = DfShell.exec("cat /proc/sys/kernel/random/boot_id 2>/dev/null", 4000);
        bootId = bootId == null ? "" : bootId.trim().replaceAll("[^0-9a-zA-Z-]", "");
        return bootId;
    }

    /** Returns "rc=<n> mount=<overlay|none>" when the verdict belongs to bootId. */
    private String readStagesVerdict(String bootId) {
        File f = new File(getFilesDir(), STAGES_FILE);
        if (!f.isFile()) {
            return null;
        }
        String txt = DfLog.readText(f, 4096);
        if (txt == null) {
            return null;
        }
        String id = null;
        String rc = null;
        String mount = null;
        for (String line : txt.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = line.substring(0, eq).trim();
            String v = line.substring(eq + 1).trim();
            if ("boot_id".equals(k)) {
                id = v;
            } else if ("rc".equals(k)) {
                rc = v;
            } else if ("mount".equals(k)) {
                mount = v;
            }
        }
        if (id == null || !id.equals(bootId) || rc == null || rc.isEmpty()) {
            return null;
        }
        return "rc=" + rc + " mount=" + (mount == null || mount.isEmpty() ? "?" : mount);
    }

    private void markLateloadDone(String bootId) {
        // Stale per-boot markers are useless; keep the directory tidy.
        File[] old = getFilesDir().listFiles((dir, name) ->
                name.startsWith(LATELOAD_FLAG) || name.startsWith(LATELOAD_FAIL));
        if (old != null) {
            for (File f : old) {
                if (!f.getName().endsWith(bootId)) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            new File(getFilesDir(), LATELOAD_FLAG + bootId).createNewFile();
        } catch (Throwable ignored) {
        }
    }

    private int readLateloadFailures(String bootId) {
        String txt = DfLog.readText(new File(getFilesDir(), LATELOAD_FAIL + bootId), 128);
        if (txt == null) {
            return 0;
        }
        String[] parts = txt.trim().split("\\s+");
        try {
            return parts.length > 0 ? Integer.parseInt(parts[0].trim()) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** True while the last failed fallback is still inside its cooldown. */
    private boolean lateloadCoolingDown(String bootId) {
        String txt = DfLog.readText(new File(getFilesDir(), LATELOAD_FAIL + bootId), 128);
        if (txt == null) {
            return false;
        }
        String[] parts = txt.trim().split("\\s+");
        if (parts.length < 2) {
            return false;
        }
        long failUptime;
        try {
            failUptime = Long.parseLong(parts[1].trim());
        } catch (Throwable t) {
            return false;
        }
        long now = readUptimeSeconds();
        if (failUptime <= 0 || now <= 0) {
            return false;
        }
        return now - failUptime < LATELOAD_COOLDOWN_MS / 1000L;
    }

    private void recordLateloadFailure(String bootId, int attempts) {
        long uptime = readUptimeSeconds();
        String text = attempts + " " + uptime + "\n";
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    new File(getFilesDir(), LATELOAD_FAIL + bootId), false);
            fos.write(text.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            DfLog.w(COMP, "could not record late-load failure: " + t);
        }
        DfLog.w(COMP, "module stages: fallback attempt " + attempts + " failed for boot " + bootId);
    }

    private long readUptimeSeconds() {
        String raw = DfLog.readText(new File("/proc/uptime"), 64);
        if (raw == null) {
            return 0L;
        }
        int sp = raw.indexOf(' ');
        String sec = sp > 0 ? raw.substring(0, sp) : raw.trim();
        int dot = sec.indexOf('.');
        if (dot > 0) {
            sec = sec.substring(0, dot);
        }
        try {
            return Long.parseLong(sec.trim());
        } catch (Throwable t) {
            return 0L;
        }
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
        // Never inject sepolicy while the handoff's own late-load is still
        // loading rules (load_sepolicy_rule + apply_sepolies): two writers to
        // the same policy blob is exactly the state we are trying to avoid.
        if (ExploitRunner.isBootHandoffActive(this)) {
            DfLog.i(COMP, "late-load fixups: handoff active, deferring");
            return;
        }
        // Three separate exec() calls on purpose: chaining them with ';' in
        // one script silently dropped everything after the first command
        // when run from the app (only the sepolicy patch took effect).
        // </dev/null keeps ksud from consuming the script feed either way.
        // All three are optional: with no modules (or an older ksud missing a
        // feature) each one simply reports an error and we carry on.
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
