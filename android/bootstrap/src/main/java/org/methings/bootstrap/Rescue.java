package org.methings.bootstrap;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Installs a body, waits for its heartbeat, and otherwise goes back to the last one that worked. */
final class Rescue {
    static final String BODY = BuildConfig.BODY;
    private static final String BODY_SERVICE = "jp.espresso3389.methings.body.BodyService";
    private static final String BODY_SCREEN = "jp.espresso3389.methings.ui.MainActivity";
    private static final String MOVE_PROVIDER = "jp.espresso3389.methings.move.MoveProvider";
    private static final long WAIT_S = 15;
    /** Short enough for the time Android gives our own foreground service. */
    private static final long OPEN_WAIT_S = 120;
    private static final ConcurrentHashMap<Integer, CompletableFuture<String>> results = new ConcurrentHashMap<>();
    private static volatile CountDownLatch beat = new CountDownLatch(1);
    private static volatile long expected;
    private static volatile boolean busy;
    private static final int MAX_LOG_BYTES = 64 * 1024;
    private static final Object LOG_LOCK = new Object();
    static volatile long logVersion;
    /** Going back to the last working version, which the user should be told. */
    static volatile boolean recovering;
    /** A new version is being put in place, as opposed to starting the installed one again. */
    static volatile boolean updating;
    /** Android did not let the body start in the background. Nothing is wrong with it: it starts when the user opens it. */
    private static volatile boolean refused;
    /** Where an update or repair is. Null when the body is only started again. */
    static volatile Step step;
    private static void step(Step s) { step = s; Keep.refresh(); Main.redraw(); }
    static int workTitle() { return recovering ? R.string.recovering_title : updating ? R.string.working_title : R.string.reviving_title; }
    /** Only speaks of Android's confirmation when one is to be expected. */
    static int workText(Context c) {
        if (recovering) return mayRepairNow(c) ? R.string.recovering_text_auto : R.string.recovering_text;
        if (updating) return mayInstallNow(c) ? R.string.working_text_auto : R.string.working_text;
        return R.string.reviving_text;
    }
    /** Why the versions tried in this update did not start, by version code. */
    private static final ConcurrentHashMap<Long, String> troubles = new ConcurrentHashMap<>();
    /** What Android's installer said last. */
    private static volatile String lastInstall = "";

    static void log(Context c, String m) {
        String line = String.format(Locale.US, "%tT %s\n", new Date(), m);
        android.util.Log.i("bootstrap", m);
        synchronized (LOG_LOCK) {
            File f = new File(c.getFilesDir(), "log.txt");
            try (OutputStream o = new FileOutputStream(f, true)) {
                o.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException ignored) { }
            trimLog(f);
            logVersion++;
        }
        Main.redraw();
    }

    static void trimLog(File f) {
        if (f.length() <= MAX_LOG_BYTES) return;
        try {
            byte[] all = Files.readAllBytes(f.toPath());
            if (all.length <= MAX_LOG_BYTES) return;
            int from = all.length - MAX_LOG_BYTES / 2;
            while (from < all.length && all[from] != '\n') from++;
            if (from < all.length) from++;
            File tmp = new File(f.getParentFile(), "log.tmp");
            try (OutputStream o = new FileOutputStream(tmp)) { o.write(all, from, all.length - from); }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) { }
    }

    static long bodyCode(Context c) {
        try { return c.getPackageManager().getPackageInfo(BODY, 0).getLongVersionCode(); }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    static String bodyName(Context c) {
        try { return c.getPackageManager().getPackageInfo(BODY, 0).versionName; }
        catch (PackageManager.NameNotFoundException e) { return null; }
    }

    static void requireBody(Context c, String who) {
        try {
            if (BODY.equals(who) && c.getPackageManager()
                .hasSigningCertificate(who, Keys.certSha256(), PackageManager.CERT_INPUT_SHA256)) return;
        } catch (Exception e) { throw new SecurityException(e); }
        throw new SecurityException("not this device's body");
    }

    private static SharedPreferences state(Context c) { return c.getSharedPreferences("body", Context.MODE_PRIVATE); }

    /** The body waits for the user to move in, or gave its data back. It may stop at any time. */
    static boolean asleep(Context c) { return state(c).getBoolean("asleep", false); }

    /** The body is about to start for real, with data it has just received. */
    static void waking(Context c) {
        state(c).edit().putBoolean("asleep", false).putLong("woke", System.currentTimeMillis()).commit();
        log(c, "body is waking up");
        Patrol.soon(c, (WAIT_S + 10) * 1000);
    }

    /** The user's answer: may a repair install the last working version without asking? Null until they were asked. */
    static Boolean autoRepair(Context c) {
        SharedPreferences s = state(c);
        return s.contains("auto_repair") ? s.getBoolean("auto_repair", false) : null;
    }
    static void allowAutoRepair(Context c, boolean yes) {
        state(c).edit().putBoolean("auto_repair", yes).putBoolean("auto_install", yes).commit();
        log(c, "automatic updates and repairs " + (yes ? "allowed" : "not allowed") + " by the user");
    }
    /** Whoever agreed to repairs only, before new versions were part of it, is still asked about those. */
    static boolean mayInstallNow(Context c) { return state(c).getBoolean("auto_install", false) && mayRepairNow(c); }

    /** Easy Setup in me.things covers us too: one pairing, and no more questions. A "no" given here stays. */
    static void easySetup(Context c, byte[] key, byte[] cert) throws Exception {
        if (Boolean.FALSE.equals(autoRepair(c))) return;
        Adb.share(c, key, cert);
        if (state(c).getBoolean("auto_install", false)) return;
        state(c).edit().putBoolean("auto_repair", true).putBoolean("auto_install", true).commit();
        log(c, "automatic updates and repairs are on, from Easy Setup in me.things");
    }
    private static boolean mayRepairNow(Context c) { return Boolean.TRUE.equals(autoRepair(c)) && Adb.ready(c); }

    /** A repair did not succeed, usually because nobody was there to confirm it. */
    static boolean broken(Context c) { return state(c).getBoolean("broken", false); }

    /** [fresh]: it broke during an update, so the newest snapshot is the data to go back to, also later. */
    private static void setBroken(Context c, boolean b, boolean fresh) {
        state(c).edit().putBoolean("broken", b).putBoolean("broken_fresh", b && fresh).commit();
        if (!b) c.getSystemService(NotificationManager.class).cancel(8);
    }

    /** Brings the user to our screen, which then opens Android's confirmation or offers the repair. */
    static void callUser(Context c, int text) { callUser(c, R.string.confirm_title, text, new Intent(c, Main.class)); }

    /** Asks the user to open the body itself. */
    private static void callUserToOpen(Context c) {
        callUser(c, R.string.stopped_title, R.string.stopped_text, new Intent().setClassName(BODY, BODY_SCREEN));
    }

    private static void callUser(Context c, int title, int text, Intent to) {
        NotificationManager n = c.getSystemService(NotificationManager.class);
        n.createNotificationChannel(new NotificationChannel("ask", c.getString(R.string.channel_ask), NotificationManager.IMPORTANCE_HIGH));
        n.notify(8, new Notification.Builder(c, "ask").setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(c.getString(title)).setContentText(c.getString(text)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(c, 8, to.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
    }

    static boolean officialInstalled(Context c) {
        try { c.getPackageManager().getPackageInfo(BuildConfig.OFFICIAL, 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    /** Lifeline cut. During an update this is expected and handled there. */
    static void bodyDied(Context app) { repair(app, false); }

    /** [asked] is true when the user pressed the repair button. */
    static void repair(Context app, boolean asked) {
        if (asleep(app)) { log(app, "the sleeping body ended"); return; }
        log(app, (asked ? "repair started by the user" : "LIFELINE CUT") + (busy ? " (update in progress)" : ""));
        synchronized (Rescue.class) { if (busy) return; busy = true; }
        new Thread(() -> {
            long t0 = System.currentTimeMillis();
            boolean ok = false;
            try {
                Keep.begin(app);
                expected = bodyCode(app);
                boolean fresh = broken(app) && state(app).getBoolean("broken_fresh", false);
                // A version that never started will not start now either.
                for (int i = 1; i <= 2 && !ok && !(i > 1 && refused) && !(asked && (fresh || i > 1)); i++) { ok = start(app); log(app, "revive attempt " + i + ": " + ok); }
                if (ok) {
                    log(app, "REVIVED in background (" + (System.currentTimeMillis() - t0) + " ms)");
                    History.add(app, History.Kind.RESTARTED, "");
                }
                else if (bodyCode(app) == 0) log(app, "the body was uninstalled");  // By the user, so leave it at that.
                else if (refused && !asked) waitForUser(app);
                else rollback(app, t0, fresh, asked);
            } catch (Exception e) { log(app, "ERROR " + e); }
            finally { busy = false; recovering = false; step = null; Keep.end(); Main.redraw(); }
            // It may have died again while we were busy and not listening.
            if (ok && !Guard.tied() && !asleep(app)) bodyDied(app);
        }, "revive").start();
    }

    /** Going back to another version would not help. The patrol goes on trying, but the user hears of it only once. */
    private static void waitForUser(Context app) {
        log(app, "Android does not let the body start in the background, waiting for the user to open it");
        if (broken(app) || state(app).getBoolean("told_stopped", false)) return;
        state(app).edit().putBoolean("told_stopped", true).commit();
        callUserToOpen(app);
    }

    /** Starts the body with no screen. If Android refuses that, lifts the battery restriction when we may and tries again. */
    private static boolean start(Context app) throws InterruptedException {
        if (revive(app)) return true;
        if (!refused || !mayRepairNow(app)) return false;
        try { Adb.exec(app, "cmd deviceidle whitelist +" + BODY, null); }
        catch (Exception e) { log(app, "battery restriction not lifted: " + e); return false; }
        log(app, "battery restriction lifted, trying again");
        return revive(app);
    }

    /** Starts the body with no screen, by binding to its service. */
    private static boolean revive(Context app) throws InterruptedException {
        beat = new CountDownLatch(1);
        refused = false;
        CountDownLatch over = new CountDownLatch(1);
        ServiceConnection c = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, android.os.IBinder b) { }
            @Override public void onServiceDisconnected(ComponentName n) { over.countDown(); }
        };
        boolean bound = app.bindService(new Intent().setClassName(BODY, BODY_SERVICE),
            c, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        if (!bound) log(app, "bind refused");
        // A body that was alive all along sends no new heartbeat, but it does re-tie its lifeline.
        boolean ok = false;
        for (int i = 0; bound && !ok && !refused && i < WAIT_S * 4; i++) ok = beat.await(250, TimeUnit.MILLISECONDS) || Guard.tied();
        if (ok) Thread.sleep(1500);  // let the body attach its own lifeline before letting go
        app.unbindService(c);
        return ok;
    }

    /**
     * With a snapshot taken just before the failed update nothing is lost by restoring it first.
     * Otherwise the current data may be newer than any snapshot, so try to keep it first.
     */
    private static void rollback(Context app, long t0, boolean fresh, boolean asked) throws Exception {
        File good = new File(app.getFilesDir(), "good.apk");
        if (!good.exists()) { log(app, "FAILED and there is no fallback body"); return; }
        // Asked once already. Do not send the user a new request with every patrol.
        if (!asked && broken(app) && !mayRepairNow(app)) { log(app, "still waiting for the user to start the repair"); return; }
        boolean quiet = mayRepairNow(app);
        if (!asked && !quiet) {
            // Android's confirmation looks the same for a new version and for the way back, so our screen says first what it is about.
            log(app, "NO HEARTBEAT, the repair waits for the user");
            setBroken(app, true, fresh);
            if (!Main.resumed) callUser(app, R.string.repair_text);
            return;
        }
        log(app, "NO HEARTBEAT, going back to the last working version");
        recovering = true;
        Main.redraw();
        // Older data than what has moved in would silently take chats back in time. The other app has the newest.
        List<File> tries = Snapshots.since(Snapshots.all(app), state(app).getLong("woke", 0));
        if (tries.size() > 3) tries = new ArrayList<>(tries.subList(0, 3));
        if (!fresh || tries.isEmpty()) tries.add(0, null);
        long before = bodyCode(app);
        boolean ok = tryBody(app, good, tries.get(0), quiet);
        if (!ok && bodyCode(app) == before) {
            Snapshots.give(app, null, 0);
            setBroken(app, true, fresh);
            Main.notice = R.string.failed_repair;
            if (!Main.resumed) callUser(app, R.string.repair_text);
            log(app, "RECOVERY FAILED: could not install fallback body (" + (System.currentTimeMillis() - t0) / 1000 + "s)");
            return;
        }
        for (int i = 1; !ok && i < tries.size(); i++) {
            log(app, "still down, going back to older data");
            expected = bodyCode(app);
            Snapshots.give(app, tries.get(i), expected);
            ok = revive(app);
        }
        if (!ok) { setBroken(app, true, false); Main.notice = R.string.failed_repair; }
        if (ok) History.add(app, updating ? History.Kind.REVERTED : History.Kind.REPAIRED, bodyName(app));
        log(app, (ok ? "RECOVERED" : "RECOVERY FAILED") + " (" + (System.currentTimeMillis() - t0) / 1000 + "s)");
    }

    static void heartbeat(Context c, long code, String state, boolean asleep) {
        log(c, "heartbeat from body " + code + " " + state);
        state(c).edit().putBoolean("asleep", asleep).remove("told_stopped").commit();
        setBroken(c, false, false);
        if (Main.notice == R.string.failed_repair) Main.notice = 0;
        if (code == expected) beat.countDown();
    }

    static void refused(Context c) {
        log(c, "body reports: Android refused its start in the background");
        refused = true;
    }

    /** The body [code] tells why it cannot start. The first report counts: later ones are often only consequences. */
    static void trouble(Context c, long code, String report) {
        if (!updating || troubles.putIfAbsent(code, Answer.report(report)) != null) return;
        log(c, "body " + code + " reports: " + Proposal.clean(report));
    }

    static void installed(int session, int status, String msg) {
        CompletableFuture<String> f = results.get(session);
        if (f != null) f.complete(status == 0 ? "OK" : status + " " + msg);
    }

    interface Source { void fetch(File to) throws Exception; }

    static boolean busy() { return busy; }

    /** Gets an APK from [source], signs it as this device's body and puts it in place. */
    static void update(Context app, String what, Source source) { update(app, what, null, source); }

    /** [asked] is the build me.things handed over, if this is one. */
    static void update(Context app, String what, Proposal asked, Source source) {
        synchronized (Rescue.class) { if (busy) return; busy = true; }
        updating = true;
        step(Step.FETCH);
        Main.notice = 0;
        new Thread(() -> {
            long t0 = System.currentTimeMillis();
            String result = null, detail = "";
            long failed = 0;
            troubles.clear();
            File incoming = new File(app.getCacheDir(), "incoming.apk"), good = new File(app.getFilesDir(), "good.apk");
            try {
                log(app, "--- " + what);
                source.fetch(incoming);
                Keep.begin(app);
                boolean quiet = mayInstallNow(app);
                if (quiet) showProgress(app);
                step(Step.COPY);
                long before = bodyCode(app);
                String snap = before == 0 ? "no body yet" : Guard.snapshot("update");
                boolean fresh = "OK".equals(snap);
                if (!fresh) log(app, "no snapshot before this update: " + snap);
                if (tryBody(app, incoming, null, quiet)) {
                    Files.move(incoming.toPath(), good.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    result = Answer.INSTALLED;
                    if (quiet) detail = Answer.AUTO;
                    History.add(app, History.Kind.UPDATED, bodyName(app));
                    log(app, "HEALTHY, kept as fallback (" + (System.currentTimeMillis() - t0) / 1000 + "s)");
                } else if (bodyCode(app) == before) {
                    // Nothing was replaced, so the current body and its data are still good.
                    expected = before;
                    detail = lastInstall;
                    result = Answer.of(detail);
                    Main.notice = R.string.failed_install;
                    if (before != 0) History.add(app, History.Kind.KEPT, bodyName(app));
                    log(app, "NOT INSTALLED" + (before == 0 ? "" : ", current body kept, alive: " + revive(app)));
                } else {
                    result = Answer.BROKEN;
                    failed = expected;
                    setBroken(app, false, false);  // A new case, even if an earlier one was still open.
                    rollback(app, t0, fresh, false);
                }
            } catch (Exception e) {
                Main.notice = R.string.failed_install;
                log(app, "ERROR " + e);
                if (result == null) { result = Answer.FAILED; detail = String.valueOf(e.getMessage()); }
            } finally {
                // Read only now: a server that never answers is reported after the wait here is over.
                if (Answer.BROKEN.equals(result)) detail = troubles.getOrDefault(failed, "");
                if (asked != null && result != null) Answer.give(app, asked, result, detail);
                incoming.delete(); busy = false; updating = false; recovering = false; step = null; Keep.end(); Main.redraw();
            }
        }, "rescue").start();
    }

    /** me.things disappears while it is replaced. Whoever is looking at it sees our screen until it is back. */
    private static void showProgress(Context app) throws InterruptedException {
        try {
            if (Main.resumed || !Adb.exec(app, "dumpsys activity activities | grep -m1 topResumedActivity", null).contains(BODY + "/")) return;
            Adb.exec(app, "am start -n " + app.getPackageName() + "/" + Main.class.getName(), null);
        } catch (InterruptedException e) { throw e; } catch (Exception e) { log(app, "progress not shown: " + e); return; }
        for (int i = 0; i < 12 && !Main.resumed; i++) Thread.sleep(250);
    }

    /** What [apk] is, or an exception that says why it cannot become the body. */
    static PackageInfo readBuild(Context app, File apk) throws IOException {
        PackageInfo info = app.getPackageManager().getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SERVICES | PackageManager.GET_PROVIDERS);
        if (info == null || !info.packageName.startsWith("jp.espresso3389.methings.")) throw new IOException("not a me.things APK");
        boolean linked = false;
        if (info.services != null) for (ServiceInfo s : info.services) linked |= BODY_SERVICE.equals(s.name);
        if (!linked) throw new IOException("this version of me.things does not work with a bootstrap yet");
        boolean moves = false;
        if (info.providers != null) for (ProviderInfo p : info.providers) moves |= MOVE_PROVIDER.equals(p.name);
        // Both would use the same port and Linux environment. Only a version that can sleep may be put beside it.
        if (!moves && officialInstalled(app)) throw new IOException("this version of me.things cannot be installed beside the official app yet");
        return info;
    }

    /** Installs through Android's confirmation screen. Only what the user has allowed before may be [quiet]. */
    private static boolean tryBody(Context app, File apk, File data, boolean quiet) throws Exception {
        PackageInfo info = readBuild(app, apk);
        int code = (int) Math.max(info.getLongVersionCode(), bodyCode(app) + 1);
        File a = new File(app.getCacheDir(), "patched.apk"), b = new File(app.getCacheDir(), "signed.apk");
        String r;
        try {
            step(Step.SIGN);
            long t = System.currentTimeMillis();
            ApkPatch.run(apk, a, info.packageName, BODY, code, app.getString(R.string.body_name));
            Keys.sign(a, b);
            a.delete();
            log(app, "signed on device as version " + code + " in " + (System.currentTimeMillis() - t) + " ms");
            expected = code; beat = new CountDownLatch(1);
            Snapshots.give(app, data, code);
            step(Step.INSTALL);
            if (quiet) {
                t = System.currentTimeMillis();
                r = Adb.install(app, b, code);
                log(app, "via ADB in " + (System.currentTimeMillis() - t) + " ms");
            } else r = viaInstaller(app, b);
        } finally {
            a.delete();
            b.delete();
        }
        lastInstall = r;
        log(app, "install: " + r);
        if (!"OK".equals(r)) return false;
        step(Step.START);
        for (int i = 0; i < 8 && !Main.resumed; i++) Thread.sleep(250);
        if (!Main.resumed) {
            log(app, "starting body in background");
            if (start(app)) return true;
            if (!refused) return false;
            // This says nothing about the new version, so give the user time to open it before going back.
            callUserToOpen(app);
            return beat.await(OPEN_WAIT_S, TimeUnit.SECONDS);
        }
        Main m = Main.current;
        Intent go = new Intent().setClassName(BODY, BODY_SCREEN)
            // Own task: a crashing body must not take the bootstrap screen down with it.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        log(app, "launching body, bootstrap in front: " + Main.resumed + ", screen alive: " + (m != null));
        if (m != null) m.runOnUiThread(() -> m.startActivity(go));
        return beat.await(WAIT_S, TimeUnit.SECONDS);
    }

    private static String viaInstaller(Context app, File b) throws Exception {
        PackageInstaller pi = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(BODY);
        p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        int id = pi.createSession(p);
        CompletableFuture<String> done = new CompletableFuture<>();
        results.put(id, done);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (OutputStream o = s.openWrite("body", 0, b.length())) { Files.copy(b.toPath(), o); s.fsync(o); }
            s.commit(PendingIntent.getBroadcast(app, id, new Intent(app, Result.class),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT).getIntentSender());
        } catch (Exception e) {
            abandon(pi, id);
            results.remove(id);
            throw e;
        }
        try {
            String res = done.get(150, TimeUnit.SECONDS);
            if (!"OK".equals(res)) abandon(pi, id);
            return res;
        } catch (TimeoutException e) {
            abandon(pi, id);
            return "timeout";
        } finally { results.remove(id); Result.takeWaiting(); }
    }

    private static void abandon(PackageInstaller pi, int id) {
        try { pi.abandonSession(id); } catch (SecurityException ignored) { }
    }
}
