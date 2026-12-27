package org.methings.bootstrap;

import android.app.*;
import android.content.*;
import android.os.Handler;
import android.os.Looper;
import io.github.muntashirakon.adb.android.AdbMdns;

/** The user opens Android's own pairing dialog and types its code into our notification. */
public class Pairing extends BroadcastReceiver {
    private static final long SEARCH_TIMEOUT_MS = 5 * 60_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    enum State { IDLE, SEARCHING, TIMED_OUT, DONE }
    static volatile State state = State.IDLE;
    private static AdbMdns mdns;
    private static Runnable timeout;

    static synchronized void begin(Context app) {
        stop();
        mdns = new AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING, (host, port) -> {
            if (host != null && port > 0) ask(app, host.getHostAddress(), port);
        });
        mdns.start();
        timeout = () -> {
            stop();
            state = State.TIMED_OUT;
            Rescue.log(app, "pairing search timed out");
        };
        MAIN.postDelayed(timeout, SEARCH_TIMEOUT_MS);
        state = State.SEARCHING;
        Rescue.log(app, "looking for the pairing dialog");
    }

    static synchronized void stop() {
        if (timeout != null) { MAIN.removeCallbacks(timeout); timeout = null; }
        if (mdns != null) { mdns.stop(); mdns = null; }
    }
    private static Notification.Builder note(Context c) {
        c.getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel("pair", c.getString(R.string.channel_pairing), NotificationManager.IMPORTANCE_HIGH));
        return new Notification.Builder(c, "pair").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth);
    }
    private static volatile String lastHost;
    private static volatile int lastPort;

    private static void ask(Context c, String host, int port) {
        lastHost = host; lastPort = port;
        askAgain(c, R.string.pair_enter);
        Rescue.log(c, "pairing dialog found, waiting for the code");
    }
    /** Shows the input field, also after a failure, so a mistyped code can simply be typed again. */
    private static void askAgain(Context c, int message) {
        String text = c.getString(message);
        PendingIntent p = PendingIntent.getBroadcast(c, 7, new Intent(c, Pairing.class),
            PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        c.getSystemService(NotificationManager.class).notify(7, note(c)
            .setContentTitle(c.getString(R.string.pair_title)).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
            .addAction(new Notification.Action.Builder(null, c.getString(R.string.pair_action), p)
                .addRemoteInput(new RemoteInput.Builder("code").setLabel(c.getString(R.string.pair_label)).build()).build()).build());
    }
    @Override public void onReceive(Context c, Intent i) {
        android.os.Bundle in = RemoteInput.getResultsFromIntent(i);
        if (in == null) return;
        PendingResult r = goAsync();
        submit(c.getApplicationContext(), String.valueOf(in.getCharSequence("code")), r::finish);
    }
    static void submit(Context app, String typed, Runnable done) {
        String code = java.text.Normalizer.normalize(typed, java.text.Normalizer.Form.NFKC).replaceAll("[^0-9]", "");
        new Thread(() -> {
            try {
                if (code.length() != 6) { askAgain(app, R.string.pair_six_digits); return; }
                try { Adb.pair(app, lastHost, lastPort, code); }
                catch (Exception e) {
                    Rescue.log(app, "pairing failed: " + e);
                    boolean closed = e instanceof java.net.ConnectException || lastPort == 0;
                    askAgain(app, closed ? R.string.pair_closed : R.string.pair_wrong);
                    return;
                }
                stop();
                state = State.DONE;
                String msg;
                try {
                    boolean ready = Adb.ready(app);
                    msg = app.getString(ready ? R.string.pair_done : R.string.pair_not_connected);
                    if (ready) Adb.exec(app, "cmd statusbar collapse; am start -n " + app.getPackageName() + "/" + Main.class.getName(), null);
                } catch (Exception e) { Rescue.log(app, "paired, but not connected: " + e); msg = app.getString(R.string.pair_not_connected); }
                Rescue.log(app, "paired");
                app.getSystemService(NotificationManager.class).notify(7, note(app).setContentTitle(msg).setAutoCancel(true).build());
            } finally { done.run(); }
        }, "pair").start();
    }
}
