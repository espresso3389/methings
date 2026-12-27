package org.methings.bootstrap;

import android.app.*;
import android.content.Intent;
import android.os.IBinder;

/** Keeps the rescuer running while the body is in front. */
public class Keep extends Service {
    static volatile Keep running;
    @Override public int onStartCommand(Intent i, int f, int id) {
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel("rescue", getString(R.string.channel_rescue), NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "rescue").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.working_title)).build());
        running = this;
        return START_NOT_STICKY;
    }
    @Override public void onTimeout(int id) { stopSelf(); }
    @Override public void onDestroy() { running = null; super.onDestroy(); }

    /** Waits until the service is really in the foreground; stopping it earlier crashes the app. */
    static void begin(android.content.Context c) throws InterruptedException {
        try { c.startForegroundService(new Intent(c, Keep.class)); }
        catch (IllegalStateException e) { Rescue.log(c, "bootstrap stays in background: " + e.getClass().getSimpleName()); return; }
        for (int i = 0; i < 100 && running == null; i++) Thread.sleep(50);
    }
    static void end() { Keep k = running; if (k != null) k.stopSelf(); }
    @Override public IBinder onBind(Intent i) { return null; }
}
