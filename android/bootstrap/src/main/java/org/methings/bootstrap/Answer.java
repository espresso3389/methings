package org.methings.bootstrap;

import android.content.*;
import android.os.Bundle;
import java.util.UUID;

/** What became of a build that me.things handed over. It waits here until me.things has passed it on to the agent. */
final class Answer {
    /** Detail of a version that was installed without asking. */
    static final String AUTO = "auto";
    static final String INSTALLED = "installed", DECLINED = "declined", CANCELLED = "cancelled", FAILED = "failed", BROKEN = "broken";
    private static final int MAX_REPORT = 2000;
    private Answer() { }

    private static SharedPreferences state(Context c) { return c.getSharedPreferences("answer", Context.MODE_PRIVATE); }

    /** A newer answer replaces one that was not fetched. */
    static synchronized void give(Context c, Proposal p, String result, String detail) {
        if (p.tag.isEmpty()) return;  // From a version that does not ask for answers.
        state(c).edit().putString("id", UUID.randomUUID().toString()).putString("tag", p.tag).putString("version", p.version)
            .putString("result", result).putString("detail", result.equals(BROKEN) ? report(detail) : Proposal.clean(detail)).commit();
        Guard.news();
    }

    static synchronized Bundle get(Context c) {
        Bundle b = new Bundle();
        SharedPreferences s = state(c);
        for (String k : new String[] { "id", "tag", "version", "result", "detail" }) b.putString(k, s.getString(k, null));
        return b;
    }

    /** me.things has passed on the answer [id]. */
    static synchronized void done(Context c, String id) {
        if (id.equals(state(c).getString("id", null))) state(c).edit().clear().commit();
    }

    /** Keeps the lines of an error report, but bounds it and drops characters that could disguise text. */
    static String report(String s) {
        String t = s == null ? "" : s.replaceAll("[\\p{C}&&[^\n]]+", " ").trim();
        return t.length() <= MAX_REPORT ? t : t.substring(0, Character.isHighSurrogate(t.charAt(MAX_REPORT - 1)) ? MAX_REPORT - 1 : MAX_REPORT);
    }

    /** [install] is what Android's installer said. */
    static String of(String install) { return install.contains("INSTALL_FAILED_ABORTED") ? CANCELLED : FAILED; }
}
