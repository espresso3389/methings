package org.methings.bootstrap;

/** What the main screen is about. Each has one title, one short text and at most one main button. */
enum Face {
    WORKING, NONE, BROKEN, PROPOSED, ASLEEP, RUNNING, STOPPED;

    static Face of(boolean busy, boolean installed, boolean broken, boolean proposed, boolean asleep, boolean tied) {
        if (busy) return WORKING;
        if (!installed) return NONE;
        if (broken) return BROKEN;
        if (proposed) return PROPOSED;
        if (asleep) return ASLEEP;
        return tied ? RUNNING : STOPPED;
    }
}
