package org.methings.bootstrap;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.List;
import java.io.*;
import java.nio.file.*;

/** Says how me.things is doing and offers the one thing to do next. Everything else is under "Details". */
public class Main extends Activity {
    private static final int PAIRING = 1, CHOOSE = 2, INSTALLING = 3;
    private enum Page { HOME, DETAILS, CONSENT, PAIR, READY, ASK }

    /** A question on a page of its own, where other apps would open a dialog. */
    private static final class Question {
        final String title, text;
        final int yes, no;
        final Runnable onYes, onNo;
        final Page from;
        /** What the user can fill in, or null. */
        View input;
        Question(String title, String text, int yes, Runnable onYes, int no, Runnable onNo, Page from) {
            this.title = title; this.text = text; this.yes = yes; this.onYes = onYes; this.no = no; this.onNo = onNo; this.from = from;
        }
    }

    static volatile Main current;
    static volatile boolean resumed;
    /** What went wrong last, as a text for the user. 0 if nothing did. */
    static volatile int notice;
    private static volatile int percent = -1;
    private static volatile boolean checking;

    private Page page = Page.HOME;
    private LinearLayout column;
    private ScrollView scroll;
    private TextView message, log;
    private String shown;
    private long shownLog;
    /** The installation that waits for the user to give the permissions it needs. */
    private Runnable next;
    private boolean inSettings;
    private Question question;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        if (state != null) page = Page.valueOf(state.getString("page", Page.HOME.name()));
        // What the answer would do cannot be saved.
        if (page == Page.ASK) page = Page.HOME;
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(column);
        scroll.setOnApplyWindowInsetsListener((w, in) -> {
            Insets b = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            // On a wide screen, such as an unfolded phone, long lines and buttons are hard to use.
            int side = Math.max(dp(24), (getResources().getDisplayMetrics().widthPixels - dp(520)) / 2);
            w.setPadding(side + b.left, dp(24) + b.top, side + b.right, dp(24) + b.bottom);
            return in;
        });
        setContentView(scroll);
        Patrol.schedule(this);
    }
    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); out.putString("page", page.name()); }

    static void redraw() {
        Main m = current;
        if (m != null) m.runOnUiThread(m::refresh);
    }
    private void show(Page p) { page = p; refresh(); scroll.scrollTo(0, 0); }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (page == Page.HOME) super.onBackPressed();
        else if (page == Page.PAIR) stopSetup();
        else if (page == Page.ASK) answer(question.onNo);
        else show(Page.HOME);
    }

    // ---- What to show ----

    private void refresh() {
        if (page == Page.PAIR && Pairing.state == Pairing.State.DONE)
            page = Boolean.TRUE.equals(Rescue.autoRepair(this)) ? Page.READY : Page.HOME;
        Proposal proposal = Proposal.get(this);
        Face face = Face.of(Rescue.busy(), Rescue.bodyCode(this) != 0, Rescue.broken(this), proposal != null, Rescue.asleep(this), Guard.tied());
        boolean paired = Adb.paired(this), auto = paired && Boolean.TRUE.equals(Rescue.autoRepair(this));
        // Every log line ends up here. Rebuild only if something changed, so that buttons do not vanish under a finger.
        String key = page + " " + face + " " + paired + auto + checking + notice + Pairing.state + Rescue.recovering + Rescue.updating + Rescue.step
            + (Rescue.busy() || History.all(this).isEmpty() ? "" : History.all(this).get(0).line())
            + (percent >= 0) + Rescue.officialInstalled(this) + Rescue.bodyName(this)
            + (proposal == null ? "" : proposal.id + proposal.note);
        // Nothing on this page depends on the rest, and rebuilding it would interrupt typing.
        if (page == Page.ASK) key = "ask " + System.identityHashCode(question);
        if (!key.equals(shown)) {
            shown = key;
            column.removeAllViews();
            message = log = null;
            header();
            switch (page) {
                case HOME: home(face, auto, proposal); break;
                case DETAILS: details(face, paired); break;
                case CONSENT: consent(paired); break;
                case PAIR: pair(); break;
                case READY: ready(); break;
                case ASK: question(); break;
            }
        }
        if (face == Face.WORKING && page == Page.HOME && percent >= 0) message.setText(getString(R.string.downloading, percent));
        if (log != null && shownLog != Rescue.logVersion) showLog();
    }

    private void home(Face face, boolean auto, Proposal proposal) {
        switch (face) {
            case WORKING:
                ProgressBar p = new ProgressBar(this);
                p.setIndeterminateTintList(ColorStateList.valueOf(getColor(R.color.accent)));
                add(p, dp(60), dp(60), dp(40));
                title(Rescue.workTitle());
                text(getString(Rescue.workText(this)));
                message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                if (Rescue.step != null) steps(Rescue.step);
                return;
            case NONE:
                badge("+", R.color.accent);
                title(R.string.none_title);
                text(getString(R.string.none_text) + (Rescue.officialInstalled(this) ? "\n\n" + getString(R.string.none_beside) : ""));
                warn();
                main(checking ? R.string.checking : R.string.none_button, R.color.accent, this::installOfficial).setEnabled(!checking);
                break;
            case BROKEN:
                body("!", R.color.warning);
                title(R.string.broken_title);
                text(getString(R.string.broken_text));
                warn();
                main(R.string.broken_button, R.color.warning, () -> prepare(() -> Rescue.repair(getApplicationContext(), true)));
                break;
            case PROPOSED:
                body("\u2191", R.color.accent);
                title(R.string.proposed_title);
                text(getString(R.string.proposed_text, proposal.version));
                if (!proposal.note.isEmpty()) quote(proposal.note);
                warn();
                main(R.string.install, R.color.accent, () -> prepare(() -> install("build handed over by me.things", proposal,
                    to -> Proposal.take(getApplicationContext(), proposal.id, to))));
                plain(R.string.proposed_no, () -> decline(proposal));
                return;
            case ASLEEP:
                body("…", R.color.accent);
                title(R.string.asleep_title);
                text(getString(R.string.asleep_text));
                warn();
                main(R.string.asleep_button, R.color.accent, this::openBody);
                break;
            case RUNNING:
                body("✓", R.color.good);
                title(R.string.running_title);
                text("me.things " + Rescue.bodyName(this));
                warn();
                main(R.string.open_button, R.color.accent, this::openBody);
                break;
            case STOPPED:
                body("–", R.color.muted);
                title(R.string.stopped_title);
                text(getString(R.string.stopped_text));
                warn();
                main(R.string.open_button, R.color.accent, this::openBody);
                break;
        }
        if (face != Face.NONE) { autoRow(auto); history(); }
        link(R.string.details, () -> show(Page.DETAILS));
    }

    private void steps(Step now) {
        LinearLayout box = card();
        int number = 0;
        for (Step s : Step.values()) {
            if (Rescue.recovering && s.ordinal() < Step.SIGN.ordinal()) continue;
            int d = s.compareTo(now);
            number++;
            TextView t = words(s.text, 16, d == 0 ? R.color.accent : d < 0 ? R.color.text : R.color.muted);
            if (d == 0) t.setTypeface(Typeface.DEFAULT_BOLD);
            box.addView(marked(d < 0 ? "\u2713" : "" + number, d < 0 ? R.color.good : d == 0 ? R.color.accent : 0, t));
        }
        add(box, -1, -2, dp(24));
    }

    /** What went on while nobody was looking. */
    private void history() {
        List<History.Entry> all = History.all(this);
        if (all.isEmpty()) return;
        LinearLayout box = card();
        box.addView(words(R.string.history, 13, R.color.muted));
        for (History.Entry e : all.subList(0, Math.min(4, all.size()))) {
            TextView t = words(R.string.history, 15, R.color.text);
            t.setText(android.text.format.DateUtils.formatDateTime(this, e.time, android.text.format.DateUtils.FORMAT_SHOW_DATE
                | android.text.format.DateUtils.FORMAT_SHOW_TIME | android.text.format.DateUtils.FORMAT_ABBREV_ALL) + "\n" + e.words(this));
            boolean bad = e.kind == History.Kind.KEPT || e.kind == History.Kind.REVERTED;
            box.addView(marked(bad ? "!" : "\u2713", bad ? R.color.warning : R.color.good, t));
        }
        add(box, -1, -2, dp(12));
    }

    /** A line of a list behind a round mark. Without a colour, the mark is only an outline. */
    private LinearLayout marked(String mark, int color, TextView line) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(5), 0, dp(5));
        TextView m = new TextView(this);
        m.setText(mark);
        m.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13);
        m.setTypeface(Typeface.DEFAULT_BOLD);
        m.setGravity(Gravity.CENTER);
        m.setIncludeFontPadding(false);
        m.setTextColor(getColor(color == 0 ? R.color.muted : R.color.on_color));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        if (color == 0) circle.setStroke(dp(1), getColor(R.color.muted)); else circle.setColor(getColor(color));
        m.setBackground(circle);
        row.addView(m, new LinearLayout.LayoutParams(dp(24), dp(24)));
        line.setPadding(dp(12), 0, 0, 0);
        row.addView(line, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    private LinearLayout card() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.setBackground(shape(R.color.card, 14));
        return box;
    }

    private void autoRow(boolean on) {
        LinearLayout row = new LinearLayout(this), words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(words(R.string.auto_row, 16, R.color.text));
        words.addView(words(R.string.auto_row_text, 14, R.color.muted));
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        TextView state = words(on ? R.string.auto_on : R.string.auto_set_up, 15, on ? R.color.good : R.color.accent);
        state.setPadding(dp(12), 0, 0, 0);
        row.addView(state);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setBackground(ripple(R.color.card, 14));
        row.setOnClickListener(w -> show(on ? Page.READY : Page.CONSENT));
        add(row, -1, -2, dp(20));
    }

    private void details(Face face, boolean paired) {
        boolean idle = face != Face.WORKING && !checking;
        link(R.string.back, () -> show(Page.HOME));
        title(R.string.details);
        warn();
        plain(R.string.official_button, this::installOfficial).setEnabled(idle);
        plain(R.string.file_button, () -> prepare(() -> startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), CHOOSE))).setEnabled(idle);
        if (paired) plain(R.string.pair_again, () -> { Pairing.state = Pairing.State.IDLE; show(Page.PAIR); });
        TextView h = words(R.string.log, 16, R.color.text);
        h.setAccessibilityHeading(true);
        add(h, -1, -2, dp(24));
        log = new TextView(this);
        log.setTextIsSelectable(true);
        log.setTextSize(12);
        log.setTextColor(getColor(R.color.muted));
        add(log, -1, -2, dp(8));
        showLog();
    }

    private void showLog() {
        shownLog = Rescue.logVersion;
        try { log.setText(new String(Files.readAllBytes(new File(getFilesDir(), "log.txt").toPath()), java.nio.charset.StandardCharsets.UTF_8)); }
        catch (IOException e) { log.setText(""); }
    }

    // ---- Automatic repair: agree, pair, done ----

    private void consent(boolean paired) {
        title(R.string.auto_title);
        text(getString(R.string.auto_text) + (paired ? "" : "\n\n" + getString(R.string.auto_needs_pairing)));
        main(R.string.auto_yes, R.color.accent, () -> {
            Rescue.allowAutoRepair(this, true);
            Pairing.state = Pairing.State.IDLE;
            show(Adb.paired(this) ? Page.READY : Page.PAIR);
        });
        link(R.string.auto_no, () -> { Rescue.allowAutoRepair(this, false); show(Page.HOME); });
    }

    private void pair() {
        title(R.string.pair_page_title);
        text(getString(R.string.pair_page_text));
        message.setGravity(Gravity.START);
        TextView hint = words(R.string.pair_page_hint, 14, R.color.text);
        hint.setPadding(dp(16), dp(12), dp(16), dp(12));
        hint.setBackground(shape(R.color.card, 14));
        add(hint, -1, -2, dp(16));
        if (Pairing.state == Pairing.State.TIMED_OUT) notice(R.string.pair_timed_out);
        else warn();
        main(R.string.pair_button, R.color.accent, this::startPairing);
        link(R.string.pair_cancel, this::stopSetup);
    }

    /** Without a pairing the consent would have no effect now, and a surprising one later. */
    private void stopSetup() {
        Pairing.stop();
        Pairing.state = Pairing.State.IDLE;
        if (!Adb.paired(this)) Rescue.allowAutoRepair(this, false);
        notice = 0;
        show(Page.HOME);
    }

    private void ready() {
        badge("✓", R.color.good);
        title(R.string.ready_title);
        text(getString(R.string.ready_text));
        main(R.string.ready_button, R.color.accent, () -> show(Page.HOME));
        link(R.string.auto_off, () -> { Rescue.allowAutoRepair(this, false); show(Page.HOME); });
    }

    // ---- Questions ----

    private Question ask(String title, String text, int yes, Runnable onYes) { return ask(title, text, yes, onYes, android.R.string.cancel, () -> { }); }
    private Question ask(String title, String text, int yes, Runnable onYes, int no, Runnable onNo) {
        return new Question(title, text, yes, onYes, no, onNo, page == Page.ASK ? question.from : page);
    }
    private void show(Question q) { question = q; show(Page.ASK); }

    private void question() {
        badge("?", R.color.accent);
        title(question.title);
        text(question.text);
        if (question.input != null) add(question.input, -1, -2, dp(20));
        main(question.yes, R.color.accent, () -> answer(question.onYes));
        link(question.no, () -> answer(question.onNo));
    }
    /** Goes back to where the question came up, then does what was chosen. */
    private void answer(Runnable chosen) {
        Page from = question.from;
        question = null;
        getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        show(from);
        chosen.run();
    }

    // ---- What the buttons do ----

    private void openBody() {
        Intent i = getPackageManager().getLaunchIntentForPackage(Rescue.BODY);
        if (i != null) startActivity(i);
    }

    /** Gets the permissions an installation needs, one at a time, and then goes on with [then]. */
    private void prepare(Runnable then) {
        notice = 0;
        next = then;
        // Repairs may need the user while another app is in front.
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, INSTALLING);
        else goOn();
    }
    private void goOn() {
        Runnable r = next;
        if (r == null) return;
        if (getPackageManager().canRequestPackageInstalls()) { next = null; r.run(); return; }
        show(ask(getString(R.string.sources_title), getString(R.string.sources_text), R.string.sources_button, () -> {
            inSettings = true;
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
        }, android.R.string.cancel, () -> next = null));
    }

    private void installOfficial() { prepare(this::findOfficial); }
    private void findOfficial() {
        Context app = getApplicationContext();
        checking = true;
        refresh();
        new Thread(() -> {
            try {
                Official.Release r = Official.latest();
                boolean same = r.name.equals(Rescue.bodyName(app));
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    show(ask(getString(R.string.official_title, r.name),
                        getString(same ? R.string.official_same : R.string.official_message, r.size >> 20),
                        R.string.install, () -> install("official release " + r.name, to -> {
                            try { Official.download(app, r, to, n -> { percent = n; redraw(); }); } finally { percent = -1; }
                        })));
                });
            } catch (Exception e) { notice = R.string.failed_latest; Rescue.log(app, "cannot read the latest release: " + e); }
            finally { checking = false; redraw(); }
        }, "latest").start();
    }
    /** Asks why, so that the agent can do better. The answer may stay empty. */
    private void decline(Proposal proposal) {
        EditText why = new EditText(this);
        why.setHint(R.string.decline_hint);
        why.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        why.setFilters(new android.text.InputFilter[] { new android.text.InputFilter.LengthFilter(Proposal.MAX_NOTE) });
        why.setTextSize(16);
        why.setTextColor(getColor(R.color.text));
        why.setHintTextColor(getColor(R.color.muted));
        why.setMinLines(3);
        why.setGravity(Gravity.TOP | Gravity.START);
        why.setPadding(dp(16), dp(12), dp(16), dp(12));
        why.setBackground(shape(R.color.card, 14));
        Question q = ask(getString(R.string.decline_title), getString(R.string.decline_text), R.string.proposed_no,
            () -> { Proposal.decline(getApplicationContext(), proposal, why.getText().toString()); refresh(); }, R.string.back, () -> { });
        q.input = why;
        show(q);
    }
    private void install(String what, Rescue.Source source) { install(what, null, source); }
    private void install(String what, Proposal asked, Rescue.Source source) {
        Rescue.update(getApplicationContext(), what, asked, source);
        show(Page.HOME);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri u = data == null ? null : data.getData();
        if (request != CHOOSE || result != RESULT_OK || u == null) return;
        ContentResolver r = getApplicationContext().getContentResolver();
        show(ask(getString(R.string.file_title), getString(R.string.file_message), R.string.install,
            () -> install("APK chosen by the user", to -> {
                try (InputStream i = r.openInputStream(u)) { Files.copy(i, to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            })));
    }

    private void startPairing() {
        notice = 0;
        if (android.os.Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) openPairing();
        else requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, PAIRING);
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        // An installation also works without notifications.
        if (request == INSTALLING) { goOn(); return; }
        if (request != PAIRING) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) openPairing();
        else { notice = R.string.pair_needs_notifications; refresh(); }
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

    @Override protected void onResume() {
        super.onResume();
        current = this;
        resumed = true;
        // The notification brought the user here to repair, or to confirm.
        if (Rescue.broken(this) && page != Page.PAIR && page != Page.ASK) page = Page.HOME;
        getSystemService(android.app.NotificationManager.class).cancel(8);
        refresh();
        Intent confirm = Result.takeWaiting();
        if (confirm != null) startActivity(confirm);
        else if (inSettings) {
            inSettings = false;
            if (getPackageManager().canRequestPackageInstalls()) goOn(); else next = null;
        }
    }
    @Override protected void onPause() { resumed = false; super.onPause(); }
    @Override protected void onDestroy() { if (current == this) current = null; super.onDestroy(); }

    // ---- Building blocks ----

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private void add(View v, int width, int height, int above) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(width, height);
        p.topMargin = above;
        p.gravity = Gravity.CENTER_HORIZONTAL;
        column.addView(v, p);
    }
    private TextView words(int text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(getColor(color));
        return t;
    }
    private GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(getColor(color));
        d.setCornerRadius(dp(radius));
        return d;
    }
    private Drawable ripple(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(getColor(R.color.ripple)), shape(color, radius), shape(color, radius));
    }
    private ImageView icon(Drawable d) {
        ImageView i = new ImageView(this);
        i.setImageDrawable(d);
        i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return i;
    }
    /** Says which app this is: the icon of me.things further down is not the one of this app. */
    private void header() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(icon(getApplicationInfo().loadIcon(getPackageManager())), dp(28), dp(28));
        TextView t = words(R.string.app_name, 14, R.color.muted);
        t.setPadding(dp(8), 0, 0, 0);
        row.addView(t);
        add(row, -1, -2, 0);
    }
    /** The me.things that is looked after, by its icon on the home screen, and how it is doing. */
    private void body(String sign, int color) {
        Drawable d;
        try { d = getPackageManager().getApplicationIcon(Rescue.BODY); }
        catch (PackageManager.NameNotFoundException e) { badge(sign, color); return; }
        FrameLayout box = new FrameLayout(this);
        box.addView(icon(d), new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER));
        box.addView(sign(sign, color, 30), new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.BOTTOM | Gravity.END));
        add(box, dp(88), dp(84), dp(28));
    }
    private void badge(String sign, int color) { add(sign(sign, color, 64), dp(64), dp(64), dp(40)); }
    private TextView sign(String sign, int color, int size) {
        TextView t = new TextView(this);
        t.setText(sign);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, size / 2);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(getColor(R.color.on_color));
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setBackground(shape(color, size / 2));
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return t;
    }
    private void title(int text) { title(getString(text)); }
    private void title(String s) {
        TextView t = words(R.string.details, 22, R.color.text);
        t.setText(s);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setAccessibilityHeading(true);
        add(t, -1, -2, dp(20));
    }
    private void text(String s) {
        message = words(R.string.details, 16, R.color.muted);
        message.setText(s);
        message.setGravity(Gravity.CENTER);
        message.setLineSpacing(0, 1.2f);
        add(message, -1, -2, dp(12));
    }
    /** Words that are not ours. */
    private void quote(String s) {
        LinearLayout box = card();
        box.addView(words(R.string.proposed_note, 13, R.color.muted));
        TextView t = words(R.string.proposed_note, 16, R.color.text);
        t.setText(s);
        box.addView(t);
        add(box, -1, -2, dp(16));
    }
    private void warn() { if (notice != 0) notice(notice); }
    private void notice(int text) {
        TextView t = words(text, 15, R.color.warning);
        t.setGravity(Gravity.CENTER);
        t.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(t, -1, -2, dp(16));
    }
    private Button button(int label, int color, int background, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setTextColor(new ColorStateList(new int[][] { { -android.R.attr.state_enabled }, {} }, new int[] { getColor(R.color.muted), getColor(color) }));
        b.setMinHeight(dp(52));
        b.setStateListAnimator(null);
        b.setBackground(ripple(background, 26));
        b.setOnClickListener(w -> action.run());
        return b;
    }
    /** The one thing to do on this screen. */
    private Button main(int label, int color, Runnable action) {
        Button b = button(label, R.color.on_color, color, action);
        add(b, -1, -2, dp(28));
        return b;
    }
    private Button plain(int label, Runnable action) {
        Button b = button(label, R.color.accent, R.color.card, action);
        add(b, -1, -2, dp(12));
        return b;
    }
    private void link(int label, Runnable action) {
        Button b = button(label, R.color.accent, android.R.color.transparent, action);
        b.setTextSize(15);
        add(b, -2, -2, dp(12));
    }
}
