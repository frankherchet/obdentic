package de.obdentic.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TransitionWindowTest {
    @Test public void req060_1_aSessionThatStartsWithFailedReadsStartsWithATransition() {
        TransitionWindow w = new TransitionWindow();
        w.observe(false, false, 0);
        for (long t = 1_000; t <= 16_000; t += 1_000) assertTrue("t=" + t, w.observe(false, true, t));
        assertFalse("15 s after the first value the window is over", w.observe(false, true, 16_001));
    }

    @Test public void req060_1_aSessionThatAnswersAtOnceHasNoTransition() {
        TransitionWindow w = new TransitionWindow();
        assertFalse(w.observe(false, true, 1_000));
        assertFalse(w.observe(false, true, 2_000));
    }

    @Test public void req060_1_aSlowSelectionWithoutFailuresIsNoPause() {
        TransitionWindow w = new TransitionWindow();
        w.observe(false, true, 0);
        for (long t = 20_000; t < 200_000; t += 20_000) assertFalse("t=" + t, w.observe(false, true, t));
    }

    /** The real pattern at an engine stop: NRC 0x22 answers, then the oil temperature's 79.3 °C, then silence. */
    @Test public void req060_1_valuesAfterConditionsNotCorrectAreTransitional() {
        TransitionWindow w = new TransitionWindow();
        for (long t = 0; t <= 30_000; t += 1_000) w.observe(false, true, t);
        assertFalse(w.observe(false, true, 30_500));
        assertFalse("the NRC answer itself is no value", w.observe(true, false, 31_000));
        assertTrue(w.observe(false, true, 31_700));
        w.observe(true, false, 40_000);
        assertTrue("a later NRC answer extends the window", w.observe(false, true, 41_000));
        for (long t = 42_000; t <= 55_000; t += 1_000) w.observe(false, true, t);
        assertFalse(w.observe(false, true, 55_100));
    }

    /** The real pattern at an engine start: the first value after a pause of at least 10 s opens the window (~12 s of 79.3 °C seen). */
    @Test public void req060_1_theFirstValueAfterAPauseOpensTheWindow() {
        TransitionWindow w = new TransitionWindow();
        for (long t = 0; t <= 20_000; t += 1_000) w.observe(false, true, t);
        for (long t = 21_000; t < 300_000; t += 5_000) assertFalse("failed probes are no values", w.observe(false, false, t));
        assertTrue(w.observe(false, true, 300_000));
        assertTrue(w.observe(false, true, 311_800));
        assertFalse(w.observe(false, true, 315_001));
    }

    @Test public void req060_1_aShortHiccupIsNoTransitionAndResetForgetsTheSession() {
        TransitionWindow w = new TransitionWindow();
        for (long t = 0; t <= 20_000; t += 1_000) w.observe(false, true, t);
        w.observe(false, false, 25_000);
        assertFalse("9.999 s without a value is no pause", w.observe(false, true, 29_999));
        w.reset();
        assertFalse("a new session that answers at once has no transition", w.observe(false, true, 40_000));
    }
}
