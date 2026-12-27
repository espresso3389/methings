package org.methings.bootstrap;

import android.app.Service;
import android.content.*;
import android.os.*;

/** Holds the other end of the body's lifeline, so its death is noticed at once. */
public class Guard extends Service {
    /** Must stay referenced: a collected proxy never delivers its death notice. */
    private static IBinder life;

    private static synchronized void cut(Context app, IBinder which) {
        if (life == null || life != which) return;
        life = null;
        Rescue.bodyDied(app);
    }

    static synchronized boolean tied() { return life != null && life.isBinderAlive(); }

    /** Asks the living body for a copy of its data. Never call on the main thread. */
    static String snapshot(String reason) {
        IBinder b;
        synchronized (Guard.class) { b = life; }
        if (b == null) return "body not running";
        java.util.concurrent.CompletableFuture<String> f = new java.util.concurrent.CompletableFuture<>();
        new Thread(() -> {
            Parcel i = Parcel.obtain(), o = Parcel.obtain();
            try {
                i.writeString(reason);
                if (!b.transact(2, i, o, 0)) { f.complete("body is too old for snapshots"); return; }
                o.readException(); f.complete(o.readString());
            } catch (Exception e) { f.complete(e.toString()); } finally { i.recycle(); o.recycle(); }
        }, "snapshot").start();
        try { return f.get(30, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception e) { return "timeout"; }
    }
    /** Tells the living body that an answer waits for it. Otherwise it asks when it starts. */
    static void news() {
        IBinder b;
        synchronized (Guard.class) { b = life; }
        if (b == null) return;
        Parcel i = Parcel.obtain();
        try { b.transact(3, i, null, IBinder.FLAG_ONEWAY); } catch (RemoteException ignored) { } finally { i.recycle(); }
    }
    static void snapshotIfDue(Context app) {
        if (tied() && Snapshots.due(app)) new Thread(() -> {
            String r = snapshot("daily");
            if (!"OK".equals(r)) Rescue.log(app, "daily snapshot: " + r);
        }, "daily-snapshot").start();
    }

    private final Binder binder = new Binder() {
        @Override protected boolean onTransact(int code, Parcel in, Parcel out, int flags) throws RemoteException {
            if (code != 1) return super.onTransact(code, in, out, flags);
            Rescue.requireBody(Guard.this, getPackageManager().getNameForUid(Binder.getCallingUid()));
            IBinder b = in.readStrongBinder();
            Context app = getApplicationContext();
            synchronized (Guard.class) { life = b; }
            b.linkToDeath(() -> cut(app, b), 0);
            Rescue.log(Guard.this, "lifeline attached");
            new Handler(Looper.getMainLooper()).postDelayed(() -> snapshotIfDue(app), 5000);
            out.writeNoException();
            return true;
        }
    };
    @Override public IBinder onBind(Intent i) { return binder; }
    // Second signal, in case the death notice is lost.
    @Override public boolean onUnbind(Intent i) { cut(getApplicationContext(), life); return false; }
}
