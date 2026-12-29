package org.methings.bootstrap;

import android.content.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;

/** A build of me.things that me.things itself handed over. It waits here until the user decides. */
final class Proposal {
    static final int MAX_NOTE = 300;
    /** SHA-256 of the APK. The user agrees to exactly this one, whatever arrives in the meantime. */
    final String id;
    final String version, note;
    /** Returned with the answer. It tells me.things which chat the build came from. */
    final String tag;
    private Proposal(String id, String version, String note, String tag) { this.id = id; this.version = version; this.note = note; this.tag = tag; }

    private static SharedPreferences state(Context c) { return c.getSharedPreferences("proposal", Context.MODE_PRIVATE); }
    private static File file(Context c) { return new File(c.getFilesDir(), "proposal.apk"); }

    static synchronized Proposal get(Context c) {
        SharedPreferences s = state(c);
        String id = s.getString("id", null);
        return id == null || !file(c).exists() ? null : new Proposal(id, s.getString("version", ""), s.getString("note", ""), s.getString("tag", ""));
    }

    /** Takes the APK deposited as [name]. A newer proposal replaces an older one. True if it is installed without asking. */
    static boolean accept(Context c, String name, byte[] sha, String note, String tag) throws Exception {
        File in = Snapshots.incoming(c, name);
        try {
            if (Rescue.busy()) throw new IOException("the bootstrap is busy, try again later");
            String id = sha256(in);
            if (sha == null || !id.equals(hex(sha))) throw new IOException("the APK was damaged on the way");
            String version = Rescue.readBuild(c, in).versionName;
            synchronized (Proposal.class) {
                Files.move(in.toPath(), file(c).toPath(), StandardCopyOption.REPLACE_EXISTING);
                state(c).edit().putString("id", id).putString("version", clean(version)).putString("note", clean(note)).putString("tag", clean(tag)).commit();
            }
            Rescue.log(c, "me.things handed over a build: " + clean(version) + " " + id.substring(0, 12));
            if (Rescue.mayInstallNow(c)) {
                Proposal p = get(c);
                Rescue.update(c, "installing it without asking, as set up", p, to -> take(c, p.id, to));
                return true;
            }
            if (!Main.resumed) Rescue.callUser(c, R.string.proposed_notice);
            return false;
        } finally { in.delete(); }
    }

    /** Moves the APK the user agreed to into [to]. */
    static synchronized void take(Context c, String id, File to) throws Exception {
        if (!id.equals(state(c).getString("id", null))) throw new IOException("another build arrived in the meantime");
        Files.move(file(c).toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        state(c).edit().clear().commit();
        if (!id.equals(sha256(to))) throw new IOException("the APK was damaged while it waited");
    }

    /** The user does not want [p]. A build that arrived in the meantime stays. */
    static synchronized void decline(Context c, Proposal p, String reason) {
        if (!p.id.equals(state(c).getString("id", null))) return;
        file(c).delete();
        state(c).edit().clear().commit();
        Rescue.log(c, "the user declined the build");
        Answer.give(c, p, Answer.DECLINED, reason);
    }

    /** Keeps text from outside one short, plain line, so that the agent's note cannot imitate our own text. */
    static String clean(String s) {
        String t = s == null ? "" : s.replaceAll("[\\p{C}\\p{Z}]+", " ").trim();
        return t.length() <= MAX_NOTE ? t : t.substring(0, t.offsetByCodePoints(0, t.codePointCount(0, MAX_NOTE) - 1)) + "\u2026";
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }
    private static String sha256(File f) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        try (InputStream i = new FileInputStream(f)) {
            byte[] b = new byte[65536];
            for (int n; (n = i.read(b)) > 0; ) d.update(b, 0, n);
        }
        return hex(d.digest());
    }
}
