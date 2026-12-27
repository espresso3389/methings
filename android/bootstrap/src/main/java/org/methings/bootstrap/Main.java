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
    private static final int NOTIFICATIONS = 1, CHOOSE = 2, NOTICES = 3;
    static volatile Main current;
    static volatile boolean resumed;
    private TextView status, log;
    private Button repair, pair, official, file, open;
    private Switch auto;
    private AlertDialog question, goBack;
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
        repair = button(v, R.string.repair_button, () -> { if (mayInstall()) Rescue.repair(getApplicationContext(), true); });
        pair = button(v, R.string.pair_button, this::startPairing);
        official = button(v, R.string.official_button, this::installOfficial);
        file = button(v, R.string.file_button, () -> { if (mayInstall()) startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), CHOOSE); });
        open = button(v, R.string.open_button, () -> {
            Intent i = getPackageManager().getLaunchIntentForPackage(Rescue.BODY);
            if (i != null) startActivity(i);
        });
        auto = new Switch(this);
        auto.setText(R.string.auto_switch);
        auto.setPadding(0, pad, 0, pad);
        auto.setOnClickListener(w -> Rescue.allowAutoRepair(this, auto.isChecked()));
        v.addView(auto);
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
        boolean busy = Rescue.busy(), paired = Adb.paired(this), beside = Rescue.officialInstalled(this);
        StringBuilder s = new StringBuilder();
        // While working, "not connected" would only look like an error.
        if (!busy) s.append(getString(body == 0 ? R.string.status_none : Rescue.asleep(this) ? R.string.status_asleep : Guard.tied() ? R.string.status_running : R.string.status_stopped));
        else s.append(percent >= 0 ? getString(R.string.downloading, percent)
            : getString(Rescue.recovering ? R.string.recovering : R.string.working));
        if (beside && body == 0 && !busy) s.append("\n\n").append(getString(R.string.official_present));
        boolean broken = body != 0 && !busy && Rescue.broken(this);
        if (broken) s.append("\n\n").append(getString(R.string.repair_text));
        if (!paired) s.append("\n\n").append(getString(R.string.pair_guide));
        status.setText(s);
        repair.setVisibility(broken ? Button.VISIBLE : Button.GONE);
        auto.setVisibility(paired ? Button.VISIBLE : Button.GONE);
        auto.setChecked(Boolean.TRUE.equals(Rescue.autoRepair(this)));
        pair.setVisibility(paired ? Button.GONE : Button.VISIBLE);
        official.setEnabled(!busy);
        file.setEnabled(!busy);
        open.setEnabled(!busy && body != 0);
        long lv = Rescue.logVersion;
        if (shownLog != lv) {
            shownLog = lv;
            try { log.setText(new String(Files.readAllBytes(new File(getFilesDir(), "log.txt").toPath()), java.nio.charset.StandardCharsets.UTF_8)); }
            catch (IOException e) { log.setText(""); }
        }
    }

    private boolean mayInstall() {
        // Repairs may need the user while another app is in front.
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTICES);
        if (getPackageManager().canRequestPackageInstalls()) return true;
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
        if (request != NOTIFICATIONS) return;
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

    @Override protected void onResume() { super.onResume(); current = this; resumed = true; refresh();
        Intent confirm = Result.takeWaiting();
        if (confirm != null) startActivity(confirm);
        else if (Rescue.goBack != null) askToGoBack();
        else askAboutRepairs();
    }

    /** Closing the dialog in any way means later. The repair button stays. */
    void askToGoBack() {
        java.util.concurrent.CompletableFuture<Boolean> answer = Rescue.goBack;
        if (answer == null || !resumed || isFinishing() || goBack != null && goBack.isShowing()) return;
        goBack = new AlertDialog.Builder(this).setTitle(R.string.back_title).setMessage(R.string.back_message)
            .setNegativeButton(R.string.back_later, (d, w) -> answer.complete(false))
            .setPositiveButton(R.string.back_now, (d, w) -> answer.complete(true))
            .setOnCancelListener(d -> answer.complete(false)).show();
    }
    void closeGoBack() { if (goBack != null) { goBack.dismiss(); goBack = null; } }

    /** Asked once, after pairing. The switch changes it later. */
    private void askAboutRepairs() {
        if (!Adb.paired(this) || Rescue.autoRepair(this) != null || Rescue.busy() || question != null && question.isShowing()) return;
        question = new AlertDialog.Builder(this).setTitle(R.string.auto_title).setMessage(R.string.auto_message)
            .setNegativeButton(R.string.auto_no, (d, w) -> { Rescue.allowAutoRepair(this, false); refresh(); })
            .setPositiveButton(R.string.auto_yes, (d, w) -> { Rescue.allowAutoRepair(this, true); refresh(); }).show();
    }
    @Override protected void onPause() { resumed = false; super.onPause(); }
    @Override protected void onDestroy() { if (current == this) current = null; closeGoBack(); super.onDestroy(); }
}
