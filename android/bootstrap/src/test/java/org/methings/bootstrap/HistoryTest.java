package org.methings.bootstrap;

import static org.junit.Assert.*;
import java.util.List;
import org.junit.Test;

public class HistoryTest {
    private static History.Entry entry(long t) { return new History.Entry(t, History.Kind.UPDATED, "2.0 beta " + t); }

    @Test public void newestComesFirstAndSurvivesStorage() {
        List<History.Entry> all = History.parse(History.add(History.add("", entry(1)), entry(2)));
        assertEquals(2, all.size());
        assertEquals(2, all.get(0).time);
        assertEquals("2.0 beta 2", all.get(0).version);
        assertEquals(History.Kind.UPDATED, all.get(0).kind);
    }
    @Test public void keepsOnlyTheLatest() {
        String s = "";
        for (int i = 0; i < 50; i++) s = History.add(s, entry(i));
        List<History.Entry> all = History.parse(s);
        assertEquals(20, all.size());
        assertEquals(49, all.get(0).time);
    }
    @Test public void skipsWhatItDoesNotUnderstand() {
        assertEquals(1, History.parse("\nx y\n5 LATER_KIND z\n7 RESTARTED ").size());
    }
}
