package org.methings.bootstrap;

import static org.junit.Assert.*;
import org.junit.Test;

public class AnswerTest {
    @Test public void aRefusalInAndroidsScreenIsTheUsersChoice() {
        assertEquals(Answer.CANCELLED, Answer.of("3 INSTALL_FAILED_ABORTED: User rejected permissions"));
        assertEquals(Answer.FAILED, Answer.of("1 INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed"));
        assertEquals(Answer.FAILED, Answer.of("timeout"));
    }
}
