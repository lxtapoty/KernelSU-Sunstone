package com.ghost.df;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/**
 * Schedules a persisted periodic watchdog job and an optional one-off immediate
 * fallback job when background FGS launches are restricted.
 */
public final class BootScheduler {
    private static final String TAG = ExploitRunner.TAG;
    private static final int JOB_ID = 0xDF03;
    private static final int IMMEDIATE_JOB_ID = 0xDF04;
    private static final long PERIOD_MS = 15 * 60 * 1000L;
    private static final long FLEX_MS = 5 * 60 * 1000L;

    private BootScheduler() {
    }

    public static void schedule(Context context) {
        try {
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            if (scheduler == null) {
                Log.w(TAG, "JobScheduler unavailable");
                return;
            }
            if (scheduler.getPendingJob(JOB_ID) != null) {
                return;
            }
            JobInfo job = new JobInfo.Builder(
                    JOB_ID, new ComponentName(context, DfJobService.class))
                    .setPersisted(true)
                    .setPeriodic(PERIOD_MS, FLEX_MS)
                    .build();
            int result = scheduler.schedule(job);
            Log.i(TAG, "watchdog schedule result=" + result);
        } catch (Throwable t) {
            Log.w(TAG, "watchdog schedule failed: " + t);
        }
    }

    public static void scheduleImmediate(Context context) {
        try {
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            if (scheduler == null) {
                return;
            }
            JobInfo job = new JobInfo.Builder(
                    IMMEDIATE_JOB_ID, new ComponentName(context, DfJobService.class))
                    .setMinimumLatency(0L)
                    .setOverrideDeadline(5000L)
                    .build();
            int result = scheduler.schedule(job);
            Log.i(TAG, "immediate watchdog job schedule result=" + result);
        } catch (Throwable t) {
            Log.w(TAG, "immediate watchdog job schedule failed: " + t);
        }
    }
}
