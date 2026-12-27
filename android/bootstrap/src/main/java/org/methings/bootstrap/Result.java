package org.methings.bootstrap;

import android.content.*;
import android.content.pm.PackageInstaller;

public class Result extends BroadcastReceiver {
    /** Android's confirmation screen, until our own screen is in front to open it. */
    private static volatile Intent waiting;

    static Intent takeWaiting() { Intent i = waiting; waiting = null; return i; }

    @Override public void onReceive(Context c, Intent i) {
        int s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -99);
        if (s == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Rescue.log(c, "Android asks the user to confirm");
            Main m = Main.current;
            Intent ask = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (ask == null) Rescue.installed(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1), s, "no confirmation screen");
            else if (m != null && Main.resumed) m.startActivity(ask);
            else { waiting = ask; Rescue.callUser(c, R.string.confirm_text); }
        } else Rescue.installed(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1), s, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
    }
}
