package org.methings.bootstrap;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class FaceTest {
    @Test public void workComesFirst() { assertEquals(Face.WORKING, Face.of(true, true, true, true, true, true)); }
    @Test public void nothingInstalledIgnoresOldState() { assertEquals(Face.NONE, Face.of(false, false, true, true, true, false)); }
    @Test public void aBrokenBodyOffersTheRepair() { assertEquals(Face.BROKEN, Face.of(false, true, true, true, true, false)); }
    @Test public void aBuildWaitsForTheUser() { assertEquals(Face.PROPOSED, Face.of(false, true, false, true, false, true)); }
    @Test public void aSleepingBodyIsNotStopped() { assertEquals(Face.ASLEEP, Face.of(false, true, false, false, true, false)); }
    @Test public void onlyTheLifelineTellsRunningFromStopped() {
        assertEquals(Face.RUNNING, Face.of(false, true, false, false, false, true));
        assertEquals(Face.STOPPED, Face.of(false, true, false, false, false, false));
    }
}
