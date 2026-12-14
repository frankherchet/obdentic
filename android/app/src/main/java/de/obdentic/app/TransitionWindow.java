package de.obdentic.app;

/**
 * REQ-060 (#424): readings right after an observed transition are transitional: shown, never counted. A transition is a
 * Mode 01 answer "conditions not correct" (NRC 0x22), or the first value after failed reads that follow the last value by at
 * least {@link #QUIET_MS} or that started the session (a slow selection without failures is no pause, and a session that answers
 * at once has no transition). Only observed answers decide; no ignition or engine state is inferred. Pure decisions
 * on caller-supplied wallclock milliseconds, so live reads and replayed recordings give the same result.
 */
public final class TransitionWindow {
    public static final long QUIET_MS = 10_000L, WINDOW_MS = 15_000L;
    private long lastTransition = -1, lastValue = -1;
    private boolean failedSinceValue;

    public synchronized void reset() { lastTransition = lastValue = -1; failedSinceValue = false; }

    /**
     * One read in time order.
     * @param conditionsNotCorrect the read was answered with Mode 01 NRC 0x22
     * @param value the read produced a finite value
     * @return true when this value is transitional; always false without a value
     */
    public synchronized boolean observe(boolean conditionsNotCorrect, boolean value, long at) {
        if (conditionsNotCorrect) lastTransition = at;
        if (!value) { failedSinceValue = true; return false; }
        if (failedSinceValue && (lastValue < 0 || at - lastValue >= QUIET_MS)) lastTransition = at;
        lastValue = at; failedSinceValue = false;
        return lastTransition >= 0 && at - lastTransition <= WINDOW_MS;
    }
}
