package com.ghost.df;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;

/**
 * Internal receiver (not exported) that handles AlarmManager keep-alive wakes
 * and re-posts the ongoing foreground notification if dismissed on Android 14+.
 */
public final class KeepAliveReceiver extends BroadcastReceiver {
    private static final String COMP = "keepalive-rx";

    public static final String ACTION_KEEP_ALIVE_ALARM = "me.weishu.kernelsu.action.KEEP_ALIVE_ALARM";
    public static final String ACTION_NOTIFICATION_DISMISSED = "me.weishu.kernelsu.action.NOTIFICATION_DISMISSED";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!ACTION_KEEP_ALIVE_ALARM.equals(action) && !ACTION_NOTIFICATION_DISMISSED.equals(action)) {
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
                if (ACTION_NOTIFICATION_DISMISSED.equals(action)) {
                    if (DfService.isRunning()) {
                        DfLog.i(COMP, "notification dismissed; re-posting ongoing watchdog notification");
                        DfService.refreshNotification(app, "看门狗运行中 · KernelSU 状态监控");
                    }
                    return;
                }

                DfLog.event(COMP, "alarm-wake", "running=" + DfService.isRunning());
                BootScheduler.schedule(app);
                KeepAliveHelper.scheduleKeepAliveAlarm(app, KeepAliveHelper.ALARM_INTERVAL_MS);
                if (!DfService.isRunning()) {
                    if (!DfService.startWatchdog(app)) {
                        BootScheduler.scheduleImmediate(app);
                    }
                } else {
                    DfLog.syncBootLog(app, ExploitRunner.bootLogFile(app));
                }
            } catch (Throwable err) {
                DfLog.w(COMP, "keepalive receiver failed: " + err);
            } finally {
                pending.finish();
            }
        }, "df-keepalive-rx");
        t.start();
    }
}
