package org.methings.bootstrap;

import android.app.*;
import android.content.*;
import java.util.*;

/** What happened to me.things lately, in words for the user. The log has the technical side. */
final class History {
    enum Kind {
        UPDATED(R.string.did_update), KEPT(R.string.did_keep), REVERTED(R.string.did_revert), REPAIRED(R.string.did_repair),
        RESTARTED(R.string.did_restart), PERMITTED(R.string.did_permit);

        final int text;
        Kind(int text) { this.text = text; }
    }

    static final class Entry {
        final long time;
        final Kind kind;
        final String version;
        Entry(long time, Kind kind, String version) { this.time = time; this.kind = kind; this.version = version; }

        String line() { return time + " " + kind + " " + version; }
        /** Null for a line that this version does not understand. */
        static Entry of(String line) {
            String[] p = line.split(" ", 3);
            try { return new Entry(Long.parseLong(p[0]), Kind.valueOf(p[1]), p.length > 2 ? p[2] : ""); }
            catch (RuntimeException e) { return null; }
        }
        String words(Context c) { return c.getString(kind.text, version).trim(); }
    }

    private static final int MAX = 20;
    private History() { }
    private static SharedPreferences state(Context c) { return c.getSharedPreferences("history", Context.MODE_PRIVATE); }

    /** Newest first. */
    static List<Entry> parse(String lines) {
        List<Entry> all = new ArrayList<>();
        for (String l : lines.split("\n")) { Entry e = Entry.of(l); if (e != null) all.add(e); }
        return all;
    }
    static List<Entry> all(Context c) { return parse(state(c).getString("lines", "")); }

    static String add(String lines, Entry e) {
        StringBuilder s = new StringBuilder(e.line());
        List<Entry> old = parse(lines);
        for (Entry o : old.subList(0, Math.min(old.size(), MAX - 1))) s.append('\n').append(o.line());
        return s.toString();
    }

    /** Remembers it, and shows a silent notification for everything but a mere restart. */
    static synchronized void add(Context c, Kind kind, String version) {
        Entry e = new Entry(System.currentTimeMillis(), kind, Proposal.clean(version));
        state(c).edit().putString("lines", add(state(c).getString("lines", ""), e)).commit();
        if (kind == Kind.UPDATED || kind == Kind.KEPT || kind == Kind.REVERTED || kind == Kind.REPAIRED) {
            Keep.channel(c);
            c.getSystemService(NotificationManager.class).notify(2, new Notification.Builder(c, "rescue")
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(e.words(c)).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(c, 2, new Intent(c, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
                .build());
        }
        Main.redraw();
    }
}
