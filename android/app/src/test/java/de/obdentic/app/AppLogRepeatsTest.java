package de.obdentic.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AppLogRepeatsTest {
    @Test public void req029_9_onlyTheFirstFailureOfAReasonCarriesTheTrace() {
        AppLog.Repeats repeats = new AppLog.Repeats();
        assertTrue(repeats.first("BLE connection timed out"));
        assertFalse(repeats.first("BLE connection timed out"));
        assertFalse(repeats.first("BLE connection timed out"));
    }

    @Test public void req029_9_aNewReasonOrAnEstablishedSessionStartsOver() {
        AppLog.Repeats repeats = new AppLog.Repeats();
        repeats.first("BLE connection timed out");
        assertTrue("a different reason keeps its trace", repeats.first("BLE disconnected (133)"));
        assertTrue("switching back is a new reason again", repeats.first("BLE connection timed out"));
        repeats.clear();
        assertTrue("after an established session the first failure is traced", repeats.first("BLE connection timed out"));
    }
}
