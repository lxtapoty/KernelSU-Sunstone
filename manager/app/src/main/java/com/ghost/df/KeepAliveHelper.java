package com.ghost.df;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Standard Android & HyperOS/MIUI background keep-alive helper:
 * - Battery optimization whitelist check & request
 * - Notification keep-alive status & settings jump
 * - OEM Auto-Start & background unrestricted settings jump
 * - AlarmManager doze-exempt periodic wakeup scheduling
 * - Bounded partial WakeLock for watchdog passes
 */
public final class KeepAliveHelper {
    private static final String COMP = "keepalive";
    private static final int ALARM_REQ_CODE = 0xDF10;

    /** HyperOS keeps the auto-start switch in the LBE AuthManager permission DB. */
    public static final int AUTOSTART_ALLOWED = 0;
    public static final int AUTOSTART_DENIED = 1;
    public static final int AUTOSTART_UNKNOWN = 2;
    /** com.miui.permission.PermissionManager.PERM_ID_AUTOSTART */
    private static final long MIUI_AUTOSTART_BIT = 16384L;
    private static final String MIUI_PERM_URI = "content://com.lbe.security.miui.permmgr/active";
    private static final String MIUI_AUTH_PKG = "com.lbe.security.miui";
    private static final Pattern ROW_ACCEPT = Pattern.compile("userAccept\\s*=\\s*(-?\\d+)");
    private static final Pattern ROW_REJECT = Pattern.compile("userReject\\s*=\\s*(-?\\d+)");
    private static volatile int sHyperOs = -1;

    private static final String PREF_FILE = "df_keepalive";
    private static final String PREF_AUTOSTART_AT = "autostart_at";
    private static final long AUTOSTART_RETRY_MS = 10L * 60L * 1000L;

    public static final long ALARM_INTERVAL_MS = 15L * 60L * 1000L;

    private KeepAliveHelper() {
    }

    /** True on MIUI/HyperOS, where auto-start is managed by com.lbe.security.miui. */
    public static boolean isHyperOs(Context context) {
        int cached = sHyperOs;
        if (cached >= 0) {
            return cached == 1;
        }
        boolean hyper = false;
        if (context != null) {
            try {
                context.getPackageManager().getPackageInfo(MIUI_AUTH_PKG, 0);
                hyper = true;
            } catch (Throwable ignored) {
            }
        }
        if (!hyper) {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                Object name = sp.getMethod("get", String.class).invoke(null, "ro.miui.ui.version.name");
                hyper = name instanceof String && !((String) name).isEmpty();
            } catch (Throwable ignored) {
            }
        }
        sHyperOs = hyper ? 1 : 0;
        return hyper;
    }

    /** Returns AUTOSTART_ALLOWED / AUTOSTART_DENIED / AUTOSTART_UNKNOWN for this app. */
    public static int queryAutoStart(Context context) {
        long[] row = readAutoStartRow(context);
        if (row == null) {
            return AUTOSTART_UNKNOWN;
        }
        if ((row[0] & MIUI_AUTOSTART_BIT) != 0) {
            return AUTOSTART_ALLOWED;
        }
        return AUTOSTART_DENIED;
    }

    /**
     * Flips the HyperOS auto-start switch for this app through the AuthManager
     * provider (root required: the provider is protected by a MIUI signature
     * permission). Returns true when the new state is verified on read-back.
     */
    public static boolean setAutoStart(Context context, boolean allow) {
        if (context == null) {
            return false;
        }
        String pkg = context.getPackageName();
        long[] row = readAutoStartRow(context);
        if (row == null) {
            DfLog.w(COMP, "autostart row unavailable for " + pkg);
            return false;
        }
        long accept = row[0];
        long reject = row[1];
        if (allow) {
            accept |= MIUI_AUTOSTART_BIT;
            reject &= ~MIUI_AUTOSTART_BIT;
        } else {
            accept &= ~MIUI_AUTOSTART_BIT;
            reject |= MIUI_AUTOSTART_BIT;
        }
        String cmd = "content update --uri " + MIUI_PERM_URI
                + " --where \"pkgName = '" + pkg + "' AND userId = 0\""
                + " --bind userAccept:l:" + accept
                + " --bind userReject:l:" + reject
                + " --bind lastConfigured:l:$(date +%s)000";
        String out = DfShell.exec(cmd, 20000);
        applyAutoStartAppOp(context, allow);
        int state = queryAutoStart(context);
        boolean ok = allow ? state == AUTOSTART_ALLOWED : state == AUTOSTART_DENIED;
        DfLog.i(COMP, "autostart " + (allow ? "enable" : "disable") + " " + pkg
                + " -> " + state + (ok ? " ok" : " failed")
                + (out == null || out.trim().isEmpty() ? "" : " [" + out.trim() + "]"));
        return ok;
    }

    /**
     * MIUI's BroadcastQueueInjector gates BOOT_COMPLETED/USER_PRESENT launches
     * on AppOps op 10008 (AUTO_START), NOT on the lbe userAccept bit that
     * queryAutoStart() reads. Without this the app reports "autostart ok" yet
     * HyperOS still logs "process is not permitted to auto start" on boot.
     */
    private static boolean applyAutoStartAppOp(Context context, boolean allow) {
        if (context == null) {
            return false;
        }
        String pkg = context.getPackageName();
        String mode = allow ? "allow" : "ignore";
        DfShell.exec("/system/bin/cmd appops set " + pkg
                + " 10008 " + mode + " 2>&1", 15000);
        String out = DfShell.exec("/system/bin/cmd appops get " + pkg
                + " 10008 2>&1", 15000);
        String s = out == null ? "" : out.toLowerCase();
        boolean ok = s.contains("10008") && s.contains(mode);
        DfLog.i(COMP, "autostart appop(10008) " + pkg + " -> "
                + (out == null ? "exec failed" : out.trim()) + (ok ? " ok" : " failed"));
        return ok;
    }

    /**
     * Adds this app to the Doze whitelist through the root channel. HyperOS
     * otherwise freezes the watchdog once the screen is off.
     */
    public static void ensureDozeWhitelist(Context context) {
        if (context == null) {
            return;
        }
        String pkg = context.getPackageName();
        // DfShell already runs in the ksu domain, where Binder/cmd works
        // directly; runcon shell from ksu fails with "exec /system/bin/cmd:
        // Permission denied" (seen in keepalive logs).
        String out = DfShell.exec("/system/bin/cmd deviceidle whitelist +"
                + pkg + " 2>&1", 15000);
        DfLog.i(COMP, "doze whitelist " + pkg + ": "
                + (out == null ? "exec failed" : out.trim()));
        DfShell.exec("/system/bin/cmd appops set " + pkg
                + " RUN_ANY_IN_BACKGROUND allow 2>&1", 15000);
    }

    /** Re-asserts the auto-start switch (throttled) after the root channel is up. */
    public static void ensureAutoStart(Context context) {
        if (context == null || !isHyperOs(context)) {
            return;
        }
        // Always re-assert the AppOp MIUI actually enforces (op 10008) on every
        // root-ready, independent of the 10-minute lbe-switch throttle.
        applyAutoStartAppOp(context, true);
        try {
            SharedPreferences sp = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            if (now - sp.getLong(PREF_AUTOSTART_AT, 0L) < AUTOSTART_RETRY_MS) {
                return;
            }
            sp.edit().putLong(PREF_AUTOSTART_AT, now).apply();
        } catch (Throwable ignored) {
        }
        if (queryAutoStart(context) == AUTOSTART_ALLOWED) {
            return;
        }
        if (!setAutoStart(context, true)) {
            DfLog.w(COMP, "auto-start still disabled after write attempt");
        }
    }

    private static long[] readAutoStartRow(Context context) {
        if (context == null || !isHyperOs(context)) {
            return null;
        }
        String pkg = context.getPackageName();
        String out = DfShell.exec("content query --uri " + MIUI_PERM_URI + "/" + pkg
                + " --projection userAccept:userReject", 20000);
        if (out == null || out.isEmpty()) {
            return null;
        }
        Matcher acc = ROW_ACCEPT.matcher(out);
        Matcher rej = ROW_REJECT.matcher(out);
        if (!acc.find() || !rej.find()) {
            return null;
        }
        try {
            return new long[]{Long.parseLong(acc.group(1)), Long.parseLong(rej.group(1))};
        } catch (NumberFormatException nfe) {
            return null;
        }
    }

    public static boolean isIgnoringBatteryOptimizations(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean areNotificationsEnabled(Context context) {
        if (context == null) {
            return false;
        }
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                return nm.areNotificationsEnabled();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean requestIgnoreBatteryOptimizations(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return false;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + context.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            DfLog.w(COMP, "direct battery optimization request failed, opening list: " + t);
            return startActivitySafe(context, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    public static boolean openNotificationSettings(Context context) {
        if (context == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
            if (startActivitySafe(context, intent)) {
                return true;
            }
        }
        return openAppDetails(context);
    }

    /**
     * Opens Xiaomi/HyperOS Auto-Start or PowerKeeper unrestricted background settings,
     * falling back gracefully to standard App Details on other ROMs.
     */
    public static boolean openAutoStartSettings(Context context) {
        if (context == null) {
            return false;
        }
        Intent miuiAutoStart = new Intent();
        miuiAutoStart.setComponent(new ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"));
        if (startActivitySafe(context, miuiAutoStart)) {
            return true;
        }

        Intent miuiBattery = new Intent();
        miuiBattery.setComponent(new ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"));
        miuiBattery.putExtra("package_name", context.getPackageName());
        miuiBattery.putExtra("package_label", "KernelSU");
        if (startActivitySafe(context, miuiBattery)) {
            return true;
        }

        return openAppDetails(context);
    }

    public static boolean openAppDetails(Context context) {
        if (context == null) {
            return false;
        }
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return startActivitySafe(context, intent);
    }

    private static boolean startActivitySafe(Context context, Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Schedules a doze-aware wakeup alarm to complement JobScheduler. */
    public static void scheduleKeepAliveAlarm(Context context, long delayMs) {
        if (context == null) {
            return;
        }
        try {
            AlarmManager am = context.getSystemService(AlarmManager.class);
            if (am == null) {
                return;
            }
            Intent intent = new Intent(context, KeepAliveReceiver.class);
            intent.setAction(KeepAliveReceiver.ACTION_KEEP_ALIVE_ALARM);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(context, ALARM_REQ_CODE, intent, flags);
            long triggerAt = SystemClock.elapsedRealtime() + Math.max(3000L, delayMs);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (Throwable t) {
            DfLog.w(COMP, "scheduleKeepAliveAlarm failed: " + t);
        }
    }

    static PowerManager.WakeLock acquireShortWakeLock(Context context, String suffix, long timeoutMs) {
        if (context == null) {
            return null;
        }
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            if (pm == null) {
                return null;
            }
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    context.getPackageName() + ":df-" + suffix);
            wl.setReferenceCounted(false);
            wl.acquire(Math.min(Math.max(1000L, timeoutMs), 20_000L));
            return wl;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void releaseWakeLock(PowerManager.WakeLock wl) {
        if (wl != null) {
            try {
                if (wl.isHeld()) {
                    wl.release();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
