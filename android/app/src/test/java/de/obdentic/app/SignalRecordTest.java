package de.obdentic.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SignalRecordTest {
    @Test public void req061_2_summaryCountsOnlyFiniteNonTransitionalValues() {
        SignalRecord record = new SignalRecord(1_000, 71_000);
        record.signal("oil", "engine.oil_temperature", "°C");
        record.observe("oil", 79.3, true, 1_000);
        record.observe("oil", Double.NaN, false, 2_000);
        record.observe("oil", 20, false, 11_000);
        record.observe("oil", 30, false, 41_000);
        record.observe("oil", 25, false, 71_000);
        record.observe("speed", 255, false, 71_000);
        record.observe("oil", 90, false, 71_001); // REQ-061.8: after the end
        assertEquals(1, record.series().size());
        SignalRecord.Series oil = record.series().get(0);
        assertEquals(3, oil.samples);
        assertEquals(1, oil.failed);
        assertEquals(1, oil.transitional);
        assertEquals(20, oil.min, 0); assertEquals(10, oil.minAt, 0);
        assertEquals(30, oil.max, 0); assertEquals(40, oil.maxAt, 0);
        assertEquals(20, oil.first, 0); assertEquals(25, oil.last, 0); assertEquals(70, oil.lastAt, 0);
        assertEquals(25, oil.mean(), 1e-9);
        assertEquals("5 K in 60 s", 5, oil.trendPerMinute(), 1e-9);
    }

    @Test public void req061_2_noTrendWithoutATimeSpan() {
        SignalRecord record = new SignalRecord(0, 10_000);
        record.signal("a", "a", "");
        assertEquals(0, record.series().get(0).samples);
        record.observe("a", 1, false, 5_000);
        assertTrue(Double.isNaN(record.series().get(0).trendPerMinute()));
        record.observe("a", 2, false, 5_000);
        assertTrue(Double.isNaN(record.series().get(0).trendPerMinute()));
    }
}
