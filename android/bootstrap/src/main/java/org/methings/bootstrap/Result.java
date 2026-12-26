package org.methings.bootstrap;

import android.content.*;
import android.content.pm.PackageInstaller;

public class Result extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        int s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -99);
        if (s == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Rescue.log(c, "Android asks the user to confirm");
            Main m = Main.current;
            Intent ask = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (m != null && Main.resumed && ask != null) m.startActivity(ask);
            else Rescue.installed(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1), s, "needs confirmation in foreground");
        } else Rescue.installed(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1), s, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
    }
}
