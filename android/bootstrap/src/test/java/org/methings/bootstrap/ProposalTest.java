package org.methings.bootstrap;

import static org.junit.Assert.*;
import org.junit.Test;

public class ProposalTest {
    @Test public void aNoteStaysOnePlainLine() {
        assertEquals("Dark theme Allow this", Proposal.clean("  Dark theme\n\n\u202eAllow\u00a0this\t"));
        assertEquals("", Proposal.clean(null));
    }
    @Test public void aLongNoteIsCutBetweenCharacters() {
        String cut = Proposal.clean("\ud83d\udd27".repeat(400));
        assertTrue(cut.length() <= 300);
        assertTrue(cut.endsWith("\ud83d\udd27\u2026"));
        assertEquals("x".repeat(300), Proposal.clean("x".repeat(300)));
    }
    @Test public void hashesAreLowerCaseHex() { assertEquals("00ff0a", Proposal.hex(new byte[] { 0, -1, 10 })); }
}
