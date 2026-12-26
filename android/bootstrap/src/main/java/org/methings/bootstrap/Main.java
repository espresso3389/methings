package org.methings.bootstrap;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.WindowInsets;
import android.widget.*;
import java.io.*;
import java.nio.file.*;

/** Installs and looks after the body: pairing, updates and the log. */
public class Main extends Activity {
    private static final int NOTIFICATIONS = 1, CHOOSE = 2;
    static volatile Main current;
    static volatile boolean resumed;
    private TextView status, log;
    private Button pair, official, file, open;
    private long shownLog = -1;
    private static volatile int percent = -1;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        status = new TextView(this);
        status.setTextSize(17);
        status.setPadding(0, 0, 0, pad);
        v.addView(status);
        pair = button(v, R.string.pair_button, this::startPairing);
        official = button(v, R.string.official_button, this::installOfficial);
        file = button(v, R.string.file_button, () -> { if (mayInstall()) startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), CHOOSE); });
        open = button(v, R.string.open_button, () -> {
            Intent i = getPackageManager().getLaunchIntentForPackage(Rescue.BODY);
            if (i != null) startActivity(i);
        });
        log = new TextView(this);
        log.setTextIsSelectable(true);
        log.setTextSize(12);
        log.setPadding(0, pad, 0, 0);
        v.addView(log);
        ScrollView s = new ScrollView(this);
        s.addView(v);
        s.setOnApplyWindowInsetsListener((w, in) -> {
            Insets b = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            w.setPadding(pad + b.left, pad + b.top, pad + b.right, pad + b.bottom);
            return in;
        });
        setContentView(s);
        Patrol.schedule(this);
    }

    private Button button(LinearLayout v, int label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(w -> action.run());
        v.addView(b);
        return b;
    }

    static void redraw() {
        Main m = current;
        if (m != null) m.runOnUiThread(m::refresh);
    }

    private void refresh() {
        long body = Rescue.bodyCode(this);
        boolean busy = Rescue.busy(), paired = Adb.paired(this), blocked = officialInstalled();
        StringBuilder s = new StringBuilder();
        // While working, "not connected" would only look like an error.
        if (!busy) s.append(getString(body == 0 ? R.string.status_none : Guard.tied() ? R.string.status_running : R.string.status_stopped));
        else s.append(percent >= 0 ? getString(R.string.downloading, percent)
            : getString(Rescue.recovering ? R.string.recovering : R.string.working));
        if (blocked && !busy) s.append("\n\n").append(getString(R.string.official_present));
        if (!paired) s.append("\n\n").append(getString(R.string.pair_guide));
        status.setText(s);
        pair.setVisibility(paired ? Button.GONE : Button.VISIBLE);
        official.setEnabled(!busy && !blocked);
        // Development builds may try an isolated body beside the official app.
        file.setEnabled(!busy && (!blocked || BuildConfig.DEBUG));
        open.setEnabled(!busy && body != 0);
        long lv = Rescue.logVersion;
        if (shownLog != lv) {
            shownLog = lv;
            try { log.setText(new String(Files.readAllBytes(new File(getFilesDir(), "log.txt").toPath()), java.nio.charset.StandardCharsets.UTF_8)); }
            catch (IOException e) { log.setText(""); }
        }
    }

    /** Both would use the same port and Linux environment, so only one may be installed until data can be moved. */
    private boolean officialInstalled() {
        try { getPackageManager().getPackageInfo(BuildConfig.OFFICIAL, 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private boolean mayInstall() {
        if (Adb.paired(this) || getPackageManager().canRequestPackageInstalls()) return true;
        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
        return false;
    }

    private void installOfficial() {
        if (!mayInstall()) return;
        Context app = getApplicationContext();
        new Thread(() -> {
            try {
                Official.Release r = Official.latest();
                boolean same = r.name.equals(Rescue.bodyName(app));
                runOnUiThread(() -> { if (!isFinishing()) new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.official_title, r.name))
                    .setMessage(getString(same ? R.string.official_same : R.string.official_message, r.size >> 20))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.install, (d, w) -> Rescue.update(app, "official release " + r.name, to -> {
                        try { Official.download(app, r, to, n -> { percent = n; redraw(); }); } finally { percent = -1; }
                    })).show(); });
            } catch (Exception e) { Rescue.log(app, "cannot read the latest release: " + e); }
        }, "latest").start();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri u = data == null ? null : data.getData();
        if (request != CHOOSE || result != RESULT_OK || u == null) return;
        ContentResolver r = getApplicationContext().getContentResolver();
        new AlertDialog.Builder(this).setTitle(R.string.file_title).setMessage(R.string.file_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.install, (d, w) -> Rescue.update(getApplicationContext(), "APK chosen by the user", to -> {
                try (InputStream i = r.openInputStream(u)) { Files.copy(i, to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            })).show();
    }

    private void startPairing() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED || android.os.Build.VERSION.SDK_INT < 33) openPairing();
        else requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTIFICATIONS);
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) openPairing();
        else status.setText(R.string.pair_needs_notifications);
    }

    /** Opens the Wireless debugging screen itself, or its row in developer options if this phone has no such door. */
    private void openPairing() {
        Pairing.begin(getApplicationContext());
        Intent i = new Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES").setPackage("com.android.settings")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, new ComponentName("com.android.settings",
                "com.android.settings.development.qstile.AdbWirelessDebuggingDevelopmentTile"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); }
        catch (RuntimeException e) {
            Bundle a = new Bundle();
            a.putString(":settings:fragment_args_key", "toggle_adb_wireless");
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless").putExtra(":settings:show_fragment_args", a)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    @Override protected void onResume() { super.onResume(); current = this; resumed = true; refresh(); }
    @Override protected void onPause() { resumed = false; super.onPause(); }
    @Override protected void onDestroy() { if (current == this) current = null; super.onDestroy(); }
}
