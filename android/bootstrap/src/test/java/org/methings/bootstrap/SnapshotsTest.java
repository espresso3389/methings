package org.methings.bootstrap;

import static org.junit.Assert.*;

import java.util.*;
import org.junit.Test;

public class SnapshotsTest {
    private static final long HOUR = 3600_000L, DAY = 24 * HOUR, NOON = 20_000 * DAY + 12 * HOUR;

    @Test public void keepsFiveAndOnePerDayForAWeek() {
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < 8; i++) times.add(NOON - i * HOUR);          // eight today
        for (int d = 1; d <= 10; d++) times.add(NOON - d * DAY);          // one on each earlier day
        List<Integer> gone = Snapshots.expired(times);
        assertEquals(Arrays.asList(5, 6, 7, 14, 15, 16, 17), gone);
        assertTrue(Snapshots.expired(times.subList(0, 5)).isEmpty());
    }

    @Test public void oldOnesStayWhenThereIsNothingNewer() {
        assertTrue(Snapshots.expired(Arrays.asList(NOON - 100 * DAY, NOON - 200 * DAY)).isEmpty());
    }

    @Test public void afterAMoveOnlyNewerDataIsUsed() {
        java.util.List<java.io.File> all = java.util.Arrays.asList(new java.io.File("1798303367743-4000-movedin.zip"),
            new java.io.File("1798300299250-4002-update.zip"));
        org.junit.Assert.assertEquals(all, Snapshots.since(all, 0));
        org.junit.Assert.assertEquals(all.subList(0, 1), Snapshots.since(all, 1798300299251L));
        org.junit.Assert.assertTrue(Snapshots.since(all, 1798303367744L).isEmpty());
    }
}
