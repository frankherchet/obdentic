package de.obdentic.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

public class MeasurementGapIdleTest {
    private static final String RPM = "engine.rpm";

    /** A gap that opened at 10.5 s (the first miss at 0.5 s plus the 10 s window). */
    private static MeasurementGap openGap() {
        MeasurementGap g = new MeasurementGap(); g.select(Arrays.asList(RPM));
        g.observe(RPM, true, 0, 100, 1000);
        for (long t = 500; t < 10_500; t += 500) g.observe(RPM, false, t, t + 100, 1000);
        assertEquals(MeasurementGap.Change.START, g.observe(RPM, false, 10_400, 10_500, 1000));
        return g;
    }

    @Test public void req037_4_theLimitCountsFromTheGapStart() {
        MeasurementGap g = openGap();
        long limit = MeasurementGap.idleLimitMs;
        assertEquals(600_000L, limit);
        assertFalse(g.idleExpired(10_500 + limit - 1));
        assertTrue(g.idleExpired(10_500 + limit));
    }

    @Test public void req037_4_probesDoNotPostponeTheLimit() {
        MeasurementGap g = openGap();
        for (long t = 15_500; t < 600_000; t += 5_000) { g.nextProbe(t); g.observe(RPM, false, t, t + 100, 1000); }
        assertTrue(g.idleExpired(610_500));
    }

    @Test public void req037_4_aRecoveredOrStoppedGapNeverExpires() {
        MeasurementGap g = openGap();
        assertEquals(MeasurementGap.Change.RECOVERED, g.observe(RPM, true, 20_000, 20_100, 1000));
        assertFalse(g.idleExpired(10_000_000));
        g = openGap(); g.stop();
        assertFalse(g.idleExpired(10_000_000));
        assertFalse("no gap at all", new MeasurementGap().idleExpired(10_000_000));
    }

    @Test public void req037_4_aLaterGapCountsFromItsOwnStart() {
        MeasurementGap g = openGap();
        g.observe(RPM, true, 500_000, 500_100, 1000);
        for (long t = 500_500; t < 510_500; t += 500) g.observe(RPM, false, t, t + 100, 1000);
        assertEquals(MeasurementGap.Change.START, g.observe(RPM, false, 510_400, 510_500, 1000));
        assertFalse(g.idleExpired(610_500));
        assertTrue(g.idleExpired(510_500 + MeasurementGap.idleLimitMs));
    }

    @Test public void req037_4_reconnectAfterIdleWaitsTheLongPause() {
        ReconnectPolicy policy = new ReconnectPolicy(true);
        assertEquals(300_000L, policy.idle());
        assertEquals(ReconnectPolicy.State.WAITING, policy.state());
        assertTrue(policy.attemptDue());
        assertEquals("a failed retry keeps the long pause", 300_000L, policy.failed());
        assertEquals("switched off: no attempt", -1L, new ReconnectPolicy(false).idle());
    }
}
