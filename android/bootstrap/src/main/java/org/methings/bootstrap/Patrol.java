package org.methings.bootstrap;

import android.app.job.*;
import android.content.*;

/** Last resort when body and bootstrap are both gone: checks every 15 minutes, after boot and after an update. */
public class Patrol extends JobService {
    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js.getPendingJob(1) == null) js.schedule(new JobInfo.Builder(1, new ComponentName(c, Patrol.class))
            .setPeriodic(15 * 60_000).setPersisted(true).build());
    }
    static void check(Context c, String why) {
        Guard.snapshotIfDue(c);
        if (Guard.tied() || Rescue.bodyCode(c) == 0 || Rescue.asleep(c)) return;
        Rescue.log(c, "no lifeline at " + why);
        Rescue.bodyDied(c);
    }
    @Override public boolean onStartJob(JobParameters p) { check(getApplicationContext(), "patrol"); return false; }
    @Override public boolean onStopJob(JobParameters p) { return false; }

    public static class Wake extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            schedule(c);
            Context app = c.getApplicationContext();
            // A living body re-ties by itself within a second or two.
            PendingResult r = goAsync();
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                check(app, String.valueOf(i.getAction())); r.finish(); }, 4000);
        }
    }
}
