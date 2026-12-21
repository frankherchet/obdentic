package de.obdentic.app;

import java.util.HashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Closed wire projection; all original results and capture references stay local. */
final class LiveDiagnosisFacts {
    private static final java.util.List<String> OUTCOMES = java.util.Arrays.asList("refused", "unavailable", "failed", "busy", "disconnected",
        "cancelled", "budget_exhausted");
    private static final java.util.List<String> REASONS = java.util.Arrays.asList("unknown_signal", "expired_signal", "ambiguous_signal",
        "session_change", "no_longer_available", "unavailable", "unsupported", "rejected", "not_answered",
        "budget", "cancelled", "timeout", "malformed_arguments");
    private static final java.util.regex.Pattern NATIVE_ID = java.util.regex.Pattern.compile("s[0-9]+\\.[0-9]+");
    private static final java.util.regex.Pattern DTC = java.util.regex.Pattern.compile("[PCBU][0-3][0-9A-F]{3}");
    /** REQ-061.2: the numbers of a recorded signal; seconds count from the start of the recording. */
    private static final String[] RECORDED = {"min", "min_at_s", "max", "max_at_s", "mean", "first", "last", "trend_per_min"};
    private final JSONArray facts = new JSONArray(), outcomes = new JSONArray();
    final JSONArray evidence = new JSONArray();
    private JSONArray signals = new JSONArray();
    private final java.util.ArrayList<Long> observedAt = new java.util.ArrayList<>();
    final HashMap<String, String> ids = new HashMap<>();
    private final HashMap<String, String> aliases = new HashMap<>();
    private final JSONObject vehicle = new JSONObject();

    void add(String tool, AgentAuditSession.ToolResult result) throws JSONException {
        JSONObject local = result.local;
        String outcome = local.optString("outcome");
        if (!"ok".equals(outcome)) {
            if (!OUTCOMES.contains(outcome)) outcome = "unknown";
            String reason = local.optString("reason");
            if (!REASONS.contains(reason)) reason = "unknown";
            outcomes.put(new JSONObject().put("tool", tool).put("outcome", outcome).put("reason", reason));
            return;
        }
        if ("vehicle_info".equals(tool)) {
            JSONObject validated = local.optJSONObject("engine_target_validated");
            if (validated != null && validated.opt("value") instanceof Boolean)
                vehicle.put("engine_target_validated", validated.optBoolean("value"));
            JSONObject advertised = local.optJSONObject("advertised_standard_signals");
            if (advertised != null && advertised.opt("value") instanceof Number) {
                int count = advertised.optInt("value", -1);
                if (count >= 0 && count <= 1000) vehicle.put("advertised_standard_signals", count);
            }
        } else if ("signal_list".equals(tool)) {
            signals = new JSONArray();
            JSONArray list = local.optJSONArray("signals");
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null || !RecordingDiagnosisFacts.SEMANTICS.contains(item.optString("semantic"))) continue;
                String nativeId = item.optString("id");
                if (!NATIVE_ID.matcher(nativeId).matches()) continue;
                String id = aliases.computeIfAbsent(nativeId, key -> {
                    String alias = "signal" + (ids.size() + 1);
                    ids.put(alias, key);
                    return alias;
                });
                JSONObject signal = new JSONObject().put("id", id).put("semantic", item.optString("semantic"));
                if (RecordingDiagnosisFacts.UNITS.contains(item.optString("unit"))) signal.put("unit", item.optString("unit"));
                signals.put(signal);
            }
        } else if ("signal_read".equals(tool)) {
            JSONObject signal = local.optJSONObject("signal"), provenance = local.optJSONObject("provenance");
            if (signal == null || !RecordingDiagnosisFacts.SEMANTICS.contains(signal.optString("semantic"))) return;
            JSONObject fact = new JSONObject().put("kind", "signal").put("semantic", signal.optString("semantic"));
            Object value = local.opt("value"); String unit = local.optString("unit");
            if (value instanceof Number && Double.isFinite(((Number) value).doubleValue()) && RecordingDiagnosisFacts.UNITS.contains(unit))
                fact.put("value", value).put("unit", unit);
            String freshness = provenance == null ? "unknown" : provenance.optString("freshness");
            fact.put("freshness", RecordingDiagnosisFacts.freshness(freshness));
            addFact(fact, result.evidenceRef);
        } else if ("signal_record".equals(tool)) {
            JSONArray recorded = local.getJSONArray("signals");
            for (int i = 0; i < recorded.length(); i++) {
                JSONObject row = recorded.getJSONObject(i);
                if (!RecordingDiagnosisFacts.SEMANTICS.contains(row.optString("semantic"))) continue;
                JSONObject fact = new JSONObject().put("kind", "signal_record").put("semantic", row.optString("semantic"))
                    .put("seconds", local.getInt("seconds"));
                for (String count : new String[]{"samples", "failed_reads", "transitional"}) fact.put(count, row.getInt(count));
                if (row.getInt("samples") > 0 && RecordingDiagnosisFacts.UNITS.contains(row.optString("unit"))) {
                    fact.put("unit", row.optString("unit"));
                    for (String number : RECORDED) if (row.has(number)) fact.put(number, row.getDouble(number));
                }
                long sampledAt = row.optLong("last_elapsed_ms", -1);
                String freshness = sampledAt < 0 ? "unknown" : android.os.SystemClock.elapsedRealtime() - sampledAt >= 10_000 ? "stale" : "fresh";
                addFact(fact.put("freshness", freshness), result.evidenceRef, sampledAt);
            }
        } else if ("dtc_scan".equals(tool)) {
            for (String category : new String[]{"stored", "pending"}) {
                JSONObject section = local.optJSONObject(category);
                if (section == null) {
                    dtcStatus(category, "unanswered", result.evidenceRef);
                    continue;
                }
                if (section.has("skipped")) {
                    dtcStatus(category, "skipped", result.evidenceRef);
                    continue;
                }
                if (section.has("error")) {
                    dtcStatus(category, "failed", result.evidenceRef);
                    continue;
                }
                JSONArray observations = section.optJSONArray("observations");
                JSONArray errors = section.optJSONArray("errors");
                if (errors != null && errors.length() > 0) dtcStatus(category, "failed", result.evidenceRef);
                if ((observations == null || observations.length() == 0) && (errors == null || errors.length() == 0))
                    dtcStatus(category, "unanswered", result.evidenceRef);
                for (int i = 0; observations != null && i < observations.length(); i++) {
                    JSONObject observation = observations.optJSONObject(i);
                    if (observation == null || observation.has("error")) {
                        dtcStatus(category, "failed", result.evidenceRef);
                        continue;
                    }
                    if (observation.optBoolean("no_dtcs", false))
                        dtcStatus(category, "no_codes", result.evidenceRef);
                    JSONArray codes = observation.optJSONArray("codes");
                    for (int j = 0; codes != null && j < codes.length(); j++) {
                        Object code = codes.opt(j);
                        if (code instanceof String && DTC.matcher((String) code).matches())
                            addFact(new JSONObject().put("kind", "dtc").put("category", category).put("code", code).put("freshness", "unknown"), result.evidenceRef);
                    }
                }
            }
        }
    }
    private void dtcStatus(String category, String status, JSONObject reference) throws JSONException {
        JSONObject fact = new JSONObject().put("kind", "dtc_status").put("category", category)
            .put("status", status).put("freshness", "unknown");
        if (reference != null) addFact(fact, reference);
        else outcomes.put(new JSONObject().put("tool", "dtc_scan").put("category", category).put("outcome", status));
    }
    private void addFact(JSONObject fact, JSONObject reference) throws JSONException {
        addFact(fact, reference, android.os.SystemClock.elapsedRealtime());
    }
    private void addFact(JSONObject fact, JSONObject reference, long sampledAt) throws JSONException {
        if (reference == null) return;
        int number = facts.length() + 1;
        fact.put("number", number); facts.put(fact);
        observedAt.add(sampledAt);
        evidence.put(new JSONObject(fact.toString()).put("capture", reference));
    }
    int factCount() { return facts.length(); }
    int outcomeCount() { return outcomes.length(); }

    /**
     * #416: what one call added, in the same closed projection as {@link #wire()}: the new facts and outcomes, and for the
     * listing tools the vehicle summary or the signal list. It is the call's result in the conversation. Freshness is left out:
     * it changes over the run, and the current facts message at the end of each request is the one that states it.
     */
    JSONObject result(String tool, int factsBefore, int outcomesBefore) throws JSONException {
        JSONArray added = new JSONArray(), failed = new JSONArray();
        for (int i = factsBefore; i < facts.length(); i++) {
            JSONObject fact = new JSONObject(facts.getJSONObject(i).toString());
            fact.remove("freshness");
            added.put(fact);
        }
        for (int i = outcomesBefore; i < outcomes.length(); i++) failed.put(outcomes.getJSONObject(i));
        JSONObject result = new JSONObject().put("tool", tool).put("facts", added).put("outcomes", failed);
        if ("vehicle_info".equals(tool)) result.put("vehicle", vehicle);
        if ("signal_list".equals(tool)) result.put("signals", signals);
        return result;
    }

    JSONObject wire() throws JSONException {
        JSONArray chosen = new JSONArray();
        long now = android.os.SystemClock.elapsedRealtime();
        for (int i = 0; i < facts.length(); i++) {
            JSONObject fact = facts.getJSONObject(i);
            if ("fresh".equals(fact.optString("freshness")) && now - observedAt.get(i) >= 10_000) {
                fact = new JSONObject(fact.toString()).put("freshness", "stale");
            }
            chosen.put(fact);
        }
        return new JSONObject().put("facts", chosen).put("signals", signals).put("outcomes", outcomes).put("vehicle", vehicle);
    }
}
