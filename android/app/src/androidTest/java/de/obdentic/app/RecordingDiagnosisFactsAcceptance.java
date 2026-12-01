package de.obdentic.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Collections;

/** Synthetic, offline acceptance checks for REQ-050.11 and REQ-050.13. */
public final class RecordingDiagnosisFactsAcceptance {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void run() throws Exception {
        JSONObject location = new JSONObject().put("event_line", 2).put("offset_us", 123)
            .put("recorded_at", "2026-01-01T00:00:00Z");
        JSONObject provenance = new JSONObject().put("source", "recording").put("evidence", "decoded")
            .put("freshness", "stale").put("age_ms", 40000).put("responder", "SECRET_RESPONDER")
            .put("capture", location);
        JSONObject rpm = new JSONObject().put("semantic", "engine.rpm").put("value", 1726)
            .put("unit", "rpm").put("provenance", provenance).put("reason", "SECRET_NOTE");
        JSONObject unknown = new JSONObject().put("semantic", "engine.maf").put("value", JSONObject.NULL)
            .put("unit", "g/s").put("provenance", provenance);
        JSONObject privateSignal = new JSONObject().put("semantic", "vehicle.odometer").put("value", 90000)
            .put("unit", "km/h").put("provenance", provenance);
        JSONObject unattributed = new JSONObject().put("semantic", "engine.load").put("value", 42)
            .put("unit", "%").put("provenance", new JSONObject().put("source", "live"));
        JSONObject scan = new JSONObject().put("event_line", 3).put("offset_us", 456)
            .put("recorded_at", 1_767_225_600_000L)
            .put("stored", new JSONArray().put(new JSONObject().put("responder", "SECRET_RESPONDER")
                .put("codes", new JSONArray().put("P010C").put("SECRET_CODE"))));
        JSONObject availability = new JSONObject().put("event_line", 4).put("offset_us", 789)
            .put("entries", new JSONArray().put(new JSONObject().put("key", "engine.maf@SECRET_TARGET")
                .put("status", "not_answered").put("detail", "SECRET_DETAIL")));
        JSONObject input = new JSONObject().put("outcome", "ok").put("path", "SECRET_PATH")
            .put("signals", new JSONArray().put(rpm).put(unknown).put(privateSignal).put(unattributed))
            .put("dtc_scan", scan).put("availability", availability);
        RecordingDiagnosisFacts projection = RecordingDiagnosisFacts.from(input);
        JSONArray facts = projection.wire.getJSONArray("facts");
        require(facts.length() == 4, "only attributable, reviewed facts are projected");
        require(facts.getJSONObject(0).getDouble("value") == 1726 &&
            facts.getJSONObject(0).getString("freshness").equals("stale"), "stale reading stays stale");
        require(!facts.getJSONObject(1).has("value"), "unknown is not zero");
        require(facts.getJSONObject(2).getString("code").equals("P010C"), "known DTC is included");
        require(facts.getJSONObject(3).getString("status").equals("not_answered"), "availability retained");
        String wire = projection.wire.toString();
        require(!wire.contains("SECRET") && !wire.contains("2026-") && !wire.contains("1767225600000") && !wire.contains("90000"),
            "private fields never leave");
        require(projection.evidence.getJSONObject(0).getInt("event_line") == 2 &&
            projection.evidence.getJSONObject(2).getInt("event_line") == 3 &&
            projection.evidence.getJSONObject(2).getLong("offset_us") == 456 &&
            projection.evidence.getJSONObject(2).getLong("recorded_at") == 1_767_225_600_000L, "references identify exact events");
        JSONArray subset = projection.subset(Collections.singleton(3)).getJSONArray("facts");
        require(subset.length() == 1 && subset.getJSONObject(0).getInt("number") == 3, "explicit subset keeps stable number");
        boolean rejected = false;
        try { projection.subset(Collections.singleton(99)); } catch (IllegalArgumentException expected) { rejected = true; }
        require(rejected, "unknown subset numbers are refused");
        rejected = false;
        try { RecordingDiagnosisFacts.from(new JSONObject().put("outcome", "failed")); }
        catch (IllegalArgumentException expected) { rejected = true; }
        require(rejected, "failed inspection cannot become evidence");
    }
}
