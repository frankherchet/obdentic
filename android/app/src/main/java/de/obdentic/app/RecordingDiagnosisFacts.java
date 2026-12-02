package de.obdentic.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** A closed, recording-local projection; source strings are never copied to the wire. */
public final class RecordingDiagnosisFacts {
    static final Set<String> SEMANTICS = java.util.Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "engine.rpm", "engine.coolant_temperature", "vehicle.speed", "engine.maf", "engine.load",
        "engine.intake_manifold_pressure", "engine.intake_air_temperature", "engine.egr.commanded",
        "engine.egr.error", "engine.runtime", "engine.relative_throttle", "engine.barometric_pressure",
        "engine.control_module_voltage", "engine.throttle_position", "engine.oil_temperature",
        "engine.short_term_fuel_trim_bank1", "engine.long_term_fuel_trim_bank1",
        "engine.short_term_fuel_trim_bank2", "engine.long_term_fuel_trim_bank2",
        "engine.absolute_load", "engine.fuel_rate", "vehicle.ambient_air_temperature",
        "egr.valve_duty", "egr.low_pressure_closing", "engine.boost_pressure_actual",
        "engine.boost_pressure_commanded")));
    static final Set<String> UNITS = java.util.Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "rpm", "°C", "km/h", "g/s", "%", "kPa", "bar", "mbar", "V", "s", "l/h", "mg/stroke")));
    private static final Set<String> AVAILABILITY = new HashSet<>(Arrays.asList(
        "answered", "not_answered", "rejected", "unsupported", "available", "unavailable", "failed", "unknown"));

    public final JSONObject wire;
    public final JSONArray evidence;

    private RecordingDiagnosisFacts(JSONObject wire, JSONArray evidence) {
        this.wire = wire;
        this.evidence = evidence;
    }

    /** Input is the direct successful recording_inspect tool result. */
    public static RecordingDiagnosisFacts from(JSONObject local) throws JSONException {
        if (local == null || !"ok".equals(local.optString("outcome")))
            throw new IllegalArgumentException("recording inspection did not succeed");
        JSONArray facts = new JSONArray(), evidence = new JSONArray();
        JSONArray signals = local.optJSONArray("signals");
        for (int i = 0; signals != null && i < signals.length(); i++) {
            JSONObject signal = signals.optJSONObject(i);
            if (signal == null) continue;
            String semantic = signal.optString("semantic", "");
            JSONObject provenance = signal.optJSONObject("provenance");
            JSONObject capture = provenance == null ? null : provenance.optJSONObject("capture");
            if (!SEMANTICS.contains(semantic) || provenance == null || capture == null
                    || !"recording".equals(provenance.optString("source"))
                    || !"decoded".equals(provenance.optString("evidence")) || !hasLine(capture)) continue;
            String freshness = freshness(provenance.optString("freshness"));
            JSONObject fact = new JSONObject().put("kind", "signal").put("semantic", semantic)
                .put("freshness", freshness);
            Object value = signal.opt("value");
            String unit = signal.optString("unit", "");
            if (value instanceof Number && Double.isFinite(((Number) value).doubleValue()) && UNITS.contains(unit)) {
                fact.put("value", value).put("unit", unit);
            }
            JSONObject record = copyFact(fact);
            Object age = provenance.opt("age_ms");
            if (age instanceof Number && ((Number) age).longValue() >= 0) record.put("age_ms", age);
            add(facts, evidence, fact, record, capture);
        }
        JSONObject scan = local.optJSONObject("dtc_scan");
        if (scan != null && hasLine(scan)) {
            for (String category : new String[]{"stored", "pending"}) {
                JSONArray observations = scan.optJSONArray(category);
                for (int i = 0; observations != null && i < observations.length(); i++) {
                    JSONObject observation = observations.optJSONObject(i);
                    JSONArray codes = observation == null ? null : observation.optJSONArray("codes");
                    for (int j = 0; codes != null && j < codes.length(); j++) {
                        Object code = codes.opt(j);
                        if (!(code instanceof String) || !((String) code).matches("[PCBU][0-3][0-9A-F]{3}")) continue;
                        JSONObject fact = new JSONObject().put("kind", "dtc").put("category", category)
                            .put("code", code).put("freshness", "unknown");
                        add(facts, evidence, fact, copyFact(fact), scan);
                    }
                }
            }
        }
        JSONObject availability = local.optJSONObject("availability");
        if (availability != null && hasLine(availability)) {
            JSONArray entries = availability.optJSONArray("entries");
            for (int i = 0; entries != null && i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                String key = entry.optString("key", "");
                int at = key.indexOf('@');
                String semantic = at < 0 ? key : key.substring(0, at);
                if (!SEMANTICS.contains(semantic)) continue;
                String status = entry.optString("status", "");
                if (!AVAILABILITY.contains(status)) status = "unknown";
                JSONObject fact = new JSONObject().put("kind", "availability").put("semantic", semantic)
                    .put("status", status).put("freshness", "unknown");
                add(facts, evidence, fact, copyFact(fact), availability);
            }
        }
        return new RecordingDiagnosisFacts(new JSONObject().put("facts", facts), evidence);
    }

    /** Explicitly retain only the selected evidence numbers, without renumbering. */
    public JSONObject subset(Set<Integer> numbers) throws JSONException {
        if (numbers == null) throw new IllegalArgumentException("numbers required");
        JSONArray selected = new JSONArray(), facts = wire.getJSONArray("facts");
        Set<Integer> remaining = new HashSet<>(numbers);
        for (int i = 0; i < facts.length(); i++) {
            JSONObject fact = facts.getJSONObject(i);
            if (remaining.remove(fact.getInt("number"))) selected.put(copyFact(fact));
        }
        if (!remaining.isEmpty()) throw new IllegalArgumentException("unknown evidence number");
        return new JSONObject().put("facts", selected);
    }

    private static boolean hasLine(JSONObject location) {
        Object line = location.opt("event_line");
        return line instanceof Number && ((Number) line).longValue() > 0;
    }
    static String freshness(String value) {
        return value.equals("fresh") || value.equals("stale") ? value : "unknown";
    }
    private static JSONObject copyFact(JSONObject fact) throws JSONException {
        return new JSONObject(fact.toString());
    }
    private static void add(JSONArray facts, JSONArray evidence, JSONObject fact, JSONObject record,
                            JSONObject location) throws JSONException {
        int number = facts.length() + 1;
        fact.put("number", number);
        record.put("number", number).put("event_line", location.get("event_line"));
        Object offset = location.opt("offset_us");
        if (offset instanceof Number && ((Number) offset).longValue() >= 0) record.put("offset_us", offset);
        Object at = location.opt("recorded_at");
        if (at instanceof String || at instanceof Number) record.put("recorded_at", at);
        facts.put(fact);
        evidence.put(record);
    }
}
