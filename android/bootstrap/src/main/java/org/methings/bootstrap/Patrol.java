package org.methings.bootstrap;

import android.app.job.*;
import android.content.*;

/** Last resort when body and bootstrap are both gone: checks every 15 minutes, after boot, after an update and after a move. */
public class Patrol extends JobService {
    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js.getPendingJob(1) == null) js.schedule(new JobInfo.Builder(1, new ComponentName(c, Patrol.class))
            .setPeriodic(15 * 60_000).setPersisted(true).build());
    }
    /** A timer of our own would not do: Android freezes this process soon after the body has called it. */
    static void soon(Context c, long ms) {
        c.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(2, new ComponentName(c, Patrol.class))
            .setMinimumLatency(ms).setOverrideDeadline(ms + 5000).build());
    }
    /** A phone that has just started is slow, and me.things starts by itself then. */
    private static final long AFTER_BOOT_MS = 45_000;

    static void check(Context c, String why) {
        Guard.snapshotIfDue(c);
        if (Guard.tied() || Rescue.bodyCode(c) == 0 || Rescue.asleep(c)) return;
        Rescue.log(c, "no lifeline at " + why);
        Rescue.bodyDied(c);
    }
    @Override public boolean onStartJob(JobParameters p) {
        check(getApplicationContext(), p.getJobId() == 2 ? "wake-up check" : "patrol");
        if (!Rescue.busy()) return false;
        // The job keeps this process from being frozen in the middle of a rescue.
        new Thread(() -> {
            try { while (Rescue.busy()) Thread.sleep(500); } catch (InterruptedException ignored) { }
            jobFinished(p, false);
        }, "patrol").start();
        return true;
    }
    @Override public boolean onStopJob(JobParameters p) { return false; }

    public static class Wake extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            schedule(c);
            Context app = c.getApplicationContext();
            // Not from here: Android refuses our kind of foreground service to a receiver of this broadcast.
            if (Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) { soon(app, AFTER_BOOT_MS); return; }
            // A living body re-ties by itself within a second or two.
            PendingResult r = goAsync();
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                check(app, String.valueOf(i.getAction())); r.finish(); }, 4000);
        }
    }
}
