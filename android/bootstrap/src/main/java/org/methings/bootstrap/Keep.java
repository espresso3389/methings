package org.methings.bootstrap;

import android.app.*;
import android.content.Intent;
import android.os.IBinder;

/** Keeps the rescuer running while the body is in front. */
public class Keep extends Service {
    static volatile Keep running;
    private static volatile boolean refused;
    @Override public int onStartCommand(Intent i, int f, int id) {
        channel(this);
        // Android may allow the start of the service and still refuse this, for example right after a restart of the phone.
        try { startForeground(1, notification(this)); }
        catch (IllegalStateException e) {
            Rescue.log(this, "bootstrap stays in background: " + e.getMessage());
            refused = true;
            stopSelf();
            return START_NOT_STICKY;
        }
        running = this;
        return START_NOT_STICKY;
    }
    @Override public void onTimeout(int id) { stopSelf(); }
    @Override public void onDestroy() { running = null; super.onDestroy(); }

    static void channel(android.content.Context c) {
        c.getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel("rescue", c.getString(R.string.channel_rescue), NotificationManager.IMPORTANCE_LOW));
    }

    private static Notification notification(android.content.Context c) {
        Step s = Rescue.step;
        Notification.Builder b = new Notification.Builder(c, "rescue").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(c.getString(Rescue.workTitle())).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(c, 1, new Intent(c, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE));
        if (s != null) b.setContentText(c.getString(s.text)).setProgress(Step.values().length, s.ordinal(), false);
        if (android.os.Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    /** Shows the current step. */
    static void refresh() {
        Keep k = running;
        if (k != null) k.getSystemService(NotificationManager.class).notify(1, notification(k));
    }

    /** Waits until the service is really in the foreground; stopping it earlier crashes the app. */
    static void begin(android.content.Context c) throws InterruptedException {
        refused = false;
        try { c.startForegroundService(new Intent(c, Keep.class)); }
        catch (IllegalStateException e) { Rescue.log(c, "bootstrap stays in background: " + e.getClass().getSimpleName()); return; }
        for (int i = 0; i < 100 && running == null && !refused; i++) Thread.sleep(50);
    }
    static void end() { Keep k = running; if (k != null) k.stopSelf(); }
    @Override public IBinder onBind(Intent i) { return null; }
}
