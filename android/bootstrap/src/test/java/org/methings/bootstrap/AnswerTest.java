package org.methings.bootstrap;

import static org.junit.Assert.*;
import org.junit.Test;

public class AnswerTest {
    @Test public void aRefusalInAndroidsScreenIsTheUsersChoice() {
        assertEquals(Answer.CANCELLED, Answer.of("3 INSTALL_FAILED_ABORTED: User rejected permissions"));
        assertEquals(Answer.FAILED, Answer.of("1 INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed"));
        assertEquals(Answer.FAILED, Answer.of("timeout"));
    }
    @Test public void aReportKeepsItsLinesButIsBounded() {
        assertEquals("A: b\n at  c", Answer.report("A: b\n\tat\u202e c\n"));
        assertEquals("", Answer.report(null));
        assertEquals(2000, Answer.report("x".repeat(5000)).length());
        assertEquals(1999, Answer.report("x".repeat(1999) + "\ud83d\udd27").length());
    }
}
