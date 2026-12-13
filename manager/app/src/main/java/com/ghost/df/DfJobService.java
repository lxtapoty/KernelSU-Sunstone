package com.ghost.df;

import android.app.job.JobParameters;
import android.app.job.JobService;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Periodic self-wake watchdog job. Scheduled with setPersisted(true) so HyperOS
 * restores it after a reboot even if BOOT_COMPLETED is delayed or blocked.
 *
 * Performs bounded checks directly on a managed background worker thread without
 * violating Android 12+/14+ background foreground-service start restrictions.
 */
public final class DfJobService extends JobService {
    private static final String COMP = "job";

    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private volatile Thread worker;

    @Override
    public boolean onStartJob(final JobParameters params) {
        stopped.set(false);
        Thread t = new Thread(() -> {
            try {
                DfLog.install(this);
                DfLog.event(COMP, "wake", "job=" + params.getJobId());
                ExploitRunner.deployAssets(this, s -> DfLog.i("assets", s));
                DfLog.syncBootLog(this, ExploitRunner.bootLogFile(this));
                if (stopped.get() || Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (!DfShell.isKsuOnline()
                        && !ExploitRunner.isBreakerTripped(this)
                        && ExploitRunner.isNativeRunnerPresent(this)) {
                    ExploitRunner.ensureRootChannel(this, s -> DfLog.i("loader", s), false);
                    DfLog.syncBootLog(this, ExploitRunner.bootLogFile(this));
                }
            } catch (Throwable err) {
                DfLog.e(COMP, "job worker failed: " + err);
            } finally {
                if (!stopped.get()) {
                    jobFinished(params, false);
                }
            }
        }, "df-watchdog-job");
        worker = t;
        t.start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stopped.set(true);
        Thread t = worker;
        if (t != null) {
            t.interrupt();
        }
        return true;
    }
}
