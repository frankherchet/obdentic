package de.obdentic.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * REQ-061: the values one signal recording of the assistant collects from the normal live polling, summarised per signal.
 * No Android dependencies; times are caller-supplied monotonic milliseconds.
 */
final class SignalRecord {
    /** One signal; offsets are seconds since the start of the recording. */
    static final class Series {
        final String semantic, unit;
        int samples, failed, transitional;
        double first, last, min, max, minAt, maxAt, lastAt;
        private double sum, sumT, sumTT, sumTV;
        Series(String semantic, String unit) { this.semantic = semantic; this.unit = unit; }

        private void add(double value, double at) {
            if (samples == 0) { first = min = max = value; minAt = maxAt = at; }
            if (value < min) { min = value; minAt = at; }
            if (value > max) { max = value; maxAt = at; }
            last = value; lastAt = at; samples++;
            sum += value; sumT += at; sumTT += at * at; sumTV += at * value;
        }
        double mean() { return sum / samples; }
        /** Least-squares slope per minute, or NaN when the samples do not span any time. */
        double trendPerMinute() {
            double spread = samples * sumTT - sumT * sumT;
            return samples < 2 || spread <= 0 ? Double.NaN : (samples * sumTV - sumT * sum) / spread * 60;
        }
    }

    private final long startedAt, endsAt;
    private final LinkedHashMap<String, Series> series = new LinkedHashMap<>();

    SignalRecord(long startedAt, long endsAt) { this.startedAt = startedAt; this.endsAt = endsAt; }

    boolean over(long now) { return now >= endsAt; }

    void signal(String key, String semantic, String unit) { series.put(key, new Series(semantic, unit)); }
    List<String> keys() { return new ArrayList<>(series.keySet()); }
    List<Series> series() { return new ArrayList<>(series.values()); }

    /** One finished read; ignored after the end and for a signal that is not recorded. A read without a finite value is a failed one. */
    void observe(String key, double value, boolean transitional, long at) {
        Series one = series.get(key);
        if (one == null || at > endsAt) return;
        if (!Double.isFinite(value)) one.failed++;
        else if (transitional) one.transitional++; // REQ-060: shown elsewhere, never counted
        else one.add(value, (at - startedAt) / 1000.0);
    }
}
