package org.methings.bootstrap;

/** The parts of an update, in order. A repair begins with SIGN. */
enum Step {
    FETCH(R.string.step_fetch), COPY(R.string.step_copy), SIGN(R.string.step_sign), INSTALL(R.string.step_install), START(R.string.step_start);

    final int text;
    Step(int text) { this.text = text; }
}
