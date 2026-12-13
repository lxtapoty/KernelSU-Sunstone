package com.ghost.df;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;

/**
 * Starts the watchdog schedule after device boot or package update (post-unlock only).
 */
public final class BootReceiver extends BroadcastReceiver {
    private static final String COMP = "boot";
    /** Sent by ksu_boot.sh once the root channel is up (the service is not exported). */
    public static final String ACTION_WAKE = "com.ghost.df.action.WAKE";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        boolean boot = ACTION_WAKE.equals(action)
                || Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                // Unlock is a second chance if HyperOS swallowed BOOT_COMPLETED.
                || Intent.ACTION_USER_PRESENT.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action);
        if (!boot) {
            return;
        }

        UserManager um = context.getSystemService(UserManager.class);
        if (um != null && !um.isUserUnlocked()) {
            return;
        }

        final Context app = context.getApplicationContext();
        final PendingResult pending = goAsync();
        Thread t = new Thread(() -> {
            try {
                DfLog.install(app);
                DfLog.event(COMP, "broadcast", "action=" + action);
                BootScheduler.schedule(app);
                KeepAliveHelper.scheduleKeepAliveAlarm(app, KeepAliveHelper.ALARM_INTERVAL_MS);
                if (!DfService.startWatchdog(app)) {
                    BootScheduler.scheduleImmediate(app);
                }
            } catch (Throwable err) {
                DfLog.e(COMP, "boot handler failed: " + err);
                BootScheduler.scheduleImmediate(app);
            } finally {
                pending.finish();
            }
        }, "df-boot-receiver");
        t.start();
    }
}
