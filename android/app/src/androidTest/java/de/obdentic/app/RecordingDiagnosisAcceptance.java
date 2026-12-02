package de.obdentic.app;

import android.content.Context;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class RecordingDiagnosisAcceptance {
    private static final String FOREIGN = "foreign-identifier-marker";
    private interface Script { void send(String body, int index, Consumer<JSONObject> events) throws Exception; }
    interface AuditLog { JSONArray read(String outcome) throws Exception; }
    private static final class Model implements RecordingModelClient {
        final ArrayList<String> requests = new ArrayList<>();
        final CountDownLatch sent = new CountDownLatch(1), cancelled = new CountDownLatch(1);
        final Script script;
        boolean eligible = true;
        Model(Script script) { this.script = script; }
        @Override public String model() { return "synthetic-recording-diagnosis"; }
        @Override public boolean eligible() { return eligible; }
        @Override public void cancel() { cancelled.countDown(); }
        @Override public void stream(String json, long deadline, Runnable beforeSend, Runnable dispatch, Consumer<JSONObject> events) {
            beforeSend.run();
            requests.add(json);
            dispatch.run(); sent.countDown();
            try { script.send(json, requests.size(), events); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new AgentAuditSession.ModelFailure("script_failed"); }
        }
    }

    private static final class Result implements RecordingDiagnosis.View {
        final CountDownLatch finished = new CountDownLatch(1);
        final ArrayList<String> previews = new ArrayList<>(), progress = new ArrayList<>();
        final int approved;
        Set<Integer> reduced;
        String status, finding;
        JSONArray evidence;
        Result(int approved) { this.approved = approved; }
        @Override public void progress(String text) { progress.add(text); }
        @Override public boolean approve(String request) { previews.add(request); return previews.size() <= approved; }
        @Override public Set<Integer> reduce(JSONArray items) { return reduced; }
        @Override public void finished(String status, String finding, JSONArray evidence) {
            this.status = status; this.finding = finding; this.evidence = evidence; finished.countDown();
        }
        void expect(String expected) throws InterruptedException {
            require(finished.await(25, TimeUnit.SECONDS), "diagnosis did not finish: " + expected);
            require(expected.equals(status), "expected " + expected + ", got " + status);
        }
    }

    static void run(Context context, AuditLog audit) throws Exception {
        File source = File.createTempFile("recording-diagnosis", ".jsonl", context.getCacheDir());
        try {
            write(source, List.of(
                "{\"type\":\"session\",\"schema\":\"OBDENTIC-MOBILE\",\"version\":1,\"mode\":\"demo\"}",
                action("read", 1_000, new JSONObject("{\"semantic\":\"engine.maf\",\"response\":[65,16,3,232]}")),
                action("dtc.scan", 2_000, new JSONObject().put("raw_response", "7E8 03 43 04 01\r>")),
                "{\"type\":\"session_end\",\"reason\":\"stopped\",\"offset_us\":3000}"));
            replay(context, source, audit);
        } finally { Files.deleteIfExists(source.toPath()); }
    }

    private static void write(File file, List<String> lines) throws Exception {
        Files.write(file.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String action(String action, long offset, JSONObject data) throws Exception {
        return new JSONObject().put("type", "action").put("action", action).put("offset_us", offset)
            .put("at", "2026-01-01T10:00:00Z").put("result", new JSONObject().put("ok", true).put("data", data)).toString();
    }

    private static void replay(Context context, File source, AuditLog audit) throws Exception {
        RecordingDiagnosisFactsAcceptance.run();
        ChatGptRecordingModelAcceptance.run();
        // REQ-050.1/.4/.11/.14: real native recording and audit with a scripted offline EGR/MAF model.
        Model offline = new Model((body, index, events) -> {
            JSONObject request = new JSONObject(body);
            JSONObject namespace = request.getJSONArray("tools").getJSONObject(0);
            require(!request.optBoolean("store", true) && request.optBoolean("stream") && !request.has("max_output_tokens")
                && "namespace".equals(namespace.getString("type")) && "recording".equals(namespace.getString("name"))
                && "recording_inspect".equals(namespace.getJSONArray("tools").getJSONObject(0).getString("name")),
                "REQ-050.4 request obeys the ChatGPT-plan Responses route contract");
            if (index == 1) complete(events, call("recording_inspect", "{}"), message(FOREIGN));
            else {
                JSONArray facts = requestFacts(body);
                int maf = 0;
                boolean code = false;
                for (int i = 0; i < facts.length(); i++) {
                    JSONObject f = facts.getJSONObject(i);
                    if ("engine.maf".equals(f.optString("semantic")) && f.optDouble("value") == 10) maf = f.getInt("number");
                    if ("P0401".equals(f.optString("code"))) code = true;
                }
                require(maf > 0 && code && !body.contains(FOREIGN), "only approved MAF and DTC facts carried forward");
                complete(events, message(new JSONObject().put("findings", "P0401 und MAF 10 g/s dokumentiert.")
                    .put("uncertainty", "Ursache nicht bestätigt.").put("missing_evidence", "EGR-Position unbekannt.")
                    .put("evidence", new JSONArray().put(maf)).toString()));
            }
        });
        Result replay = new Result(0);
        RecordingDiagnosis run = new RecordingDiagnosis(context, source, offline, false, replay);
        require(!run.start("Andere Frage"), "REQ-050.1 arbitrary questions cannot start diagnosis");
        require(run.start(RecordingDiagnosis.QUESTION), "fixed question starts diagnosis");
        replay.expect("completed");
        require(offline.requests.size() == 2 && replay.previews.isEmpty() && replay.finding.contains("EGR-Position unbekannt"), "offline result and explicit unknown");
        List<String> lines = Files.readAllLines(source.toPath(), StandardCharsets.UTF_8);
        for (int i = 0; i < replay.evidence.length(); i++) {
            JSONObject evidence = replay.evidence.getJSONObject(i);
            int line = evidence.getInt("event_line");
            require(line > 1 && line <= lines.size() && "action".equals(new JSONObject(lines.get(line - 1)).optString("type")), "local evidence refers to a recording action");
        }

        JSONArray transcript = audit.read("completed");
        ArrayList<String> auditedRequests = new ArrayList<>();
        JSONObject sourceReference = null;
        int dispatched = 0;
        for (int i = 0; i < transcript.length(); i++) {
            JSONObject event = transcript.getJSONObject(i);
            JSONObject data = event.getJSONObject("data");
            if ("request_intent".equals(event.optString("type"))) auditedRequests.add(data.getJSONObject("request").toString());
            if ("request_dispatched".equals(event.optString("type"))) dispatched++;
            if ("tool_end".equals(event.optString("type")) && "preflight".equals(event.optString("tool_call_id")))
                sourceReference = data.getJSONObject("evidence_ref");
        }
        require(auditedRequests.equals(offline.requests) && dispatched == 2, "REQ-050.4 audit reconstructs exact dispatched requests");
        require(sourceReference != null && source.getName().equals(sourceReference.getString("recording_ref"))
            && sourceReference.getString("source_sha256").matches("[a-f0-9]{64}"), "audit binds the source file to its exact digest");
        JSONArray referenceLocations = sourceReference.getJSONArray("evidence");
        require(referenceLocations.length() == replay.evidence.length(), "audit preserves each evidence number");
        for (int i = 0; i < referenceLocations.length(); i++) {
            JSONObject location = referenceLocations.getJSONObject(i);
            JSONObject event = new JSONObject(lines.get(location.getInt("event_line") - 1));
            require(location.getInt("number") == replay.evidence.getJSONObject(i).getInt("number")
                && location.getLong("offset_us") == event.getLong("offset_us")
                && location.get("recorded_at").equals(event.get("at")), "audit numbers resolve to exact event lines");
        }

        // REQ-050.2/.7: initial denial and renewed denial dispatch no unapproved request.
        Model denied = new Model(RecordingDiagnosisAcceptance::tool);
        Result noConsent = execute(context, source, denied, true, new Result(0));
        noConsent.expect("disclosure_denied");
        require(denied.requests.isEmpty() && noConsent.previews.size() == 1, "initial denial sends nothing");
        Result renewed = execute(context, source, denied, true, new Result(1));
        renewed.expect("disclosure_denied");
        require(renewed.previews.size() == 2 && denied.requests.equals(renewed.previews.subList(0, 1))
            && requestFacts(renewed.previews.get(1)).length() > 0, "first preview equals sent payload, new facts are held until approval");
        Model account = new Model(RecordingDiagnosisAcceptance::tool); account.eligible = false;
        execute(context, source, account, true, new Result(1)).expect("account_unavailable");
        require(account.requests.isEmpty(), "ineligible account sends nothing");

        // REQ-050.5/.6: missing and pin-mismatched recording do not start a model request.
        Model noSource = new Model(RecordingDiagnosisAcceptance::tool);
        execute(context, null, noSource, false, new Result(0)).expect("recording_unavailable");
        File changed = File.createTempFile("wrong-pin", ".jsonl", context.getCacheDir());
        try {
            write(changed, List.of(lines.get(0),
                action("knowledge.availability", 1_000, new JSONObject()
                    .put("knowledge_repository", "example/other").put("knowledge_revision", "0000000")
                    .put("entries", new JSONArray())),
                lines.get(lines.size() - 1)));
            execute(context, changed, noSource, false, new Result(0)).expect("knowledge_pin_mismatch");
        } finally { Files.deleteIfExists(changed.toPath()); }
        require(noSource.requests.isEmpty(), "no source fallback or mismatched-pin inference");

        // REQ-050.8/.14: recording arguments cannot name a different capture or inject later context.
        Model invalid = new Model((body, index, events) -> complete(events, call("recording_inspect", "{\"path\":\"" + FOREIGN + "\"}")));
        execute(context, source, invalid, false, new Result(0)).expect("tool_refused");
        require(invalid.requests.size() == 1, "no follow-up carrying illegal arguments");
        Model live = new Model((body, index, events) -> complete(events, call("dtc_scan", "{}")));
        execute(context, source, live, false, new Result(0)).expect("tool_refused");
        require(live.requests.size() == 1, "live operation is never dispatched");

        // REQ-050.3/.9: cap attempts and tool proposals; terminate in-flight work on deadline or cancellation.
        Model repeated = new Model(RecordingDiagnosisAcceptance::tool);
        Result capped = execute(context, source, repeated, false, new Result(0));
        capped.expect("request_limit");
        require(repeated.requests.size() == 4 && capped.progress.stream().anyMatch(s -> s.contains("4 von 4")) && capped.finding.isEmpty(), "four attempts and no fabricated result");
        Model tooMany = new Model((body, index, events) -> {
            JSONObject[] items = new JSONObject[13];
            for (int i = 0; i < items.length; i++) items[i] = call("recording_inspect", "{}");
            complete(events, items);
        });
        execute(context, source, tooMany, false, new Result(0)).expect("tool_limit");
        require(tooMany.requests.size() == 1, "tool cap prevents a follow-up request");
        for (boolean time : new boolean[] {false, true}) {
            Model stalled = new Model((body, index, events) -> {
                try { Thread.sleep(8000); }
                catch (InterruptedException stopped) { throw new AgentAuditSession.ModelFailure("cancelled"); }
                complete(events, message("late"));
            });
            Result interrupted = new Result(0);
            RecordingDiagnosis pending = new RecordingDiagnosis(context, source, stalled, false, interrupted, time ? 1500 : 60000, 128 * 1024);
            pending.start(RecordingDiagnosis.QUESTION);
            require(stalled.sent.await(5, TimeUnit.SECONDS), "test reached in-flight response");
            if (!time) pending.cancel();
            String reason = time ? "timeout" : "cancelled";
            interrupted.expect(reason);
            require(stalled.cancelled.getCount() == 0 && stalled.requests.size() == 1 && interrupted.finding.isEmpty(), "in-flight response cancelled");
            JSONArray trace = audit.read(reason);
            boolean matched = false;
            for (int i = 0; i < trace.length(); i++) {
                JSONObject event = trace.getJSONObject(i);
                matched |= "request_end".equals(event.optString("type")) && reason.equals(event.getJSONObject("data").optString("status"));
            }
            require(matched, "REQ-050.9 the in-flight request and session report the same stop reason");
        }

        // REQ-050.10: failure after a received stream item preserves evidence and starts no automatic retry.
        for (String kind : new String[] {"network_error", "usage_limit", "incomplete"}) {
            Model fails = new Model((body, index, events) -> {
                events.accept(new JSONObject().put("type", "response.output_text.delta").put("delta", "partial"));
                throw new AgentAuditSession.ModelFailure(kind);
            });
            Result partial = execute(context, source, fails, false, new Result(0));
            partial.expect(kind);
            require(fails.requests.size() == 1 && partial.evidence.length() > 0 && partial.finding.isEmpty(), "partial result remains separate from diagnosis");
            JSONArray trace = audit.read(kind);
            boolean retained = false;
            for (int i = 0; i < trace.length(); i++) {
                JSONObject event = trace.getJSONObject(i);
                retained |= "response_delta".equals(event.optString("type")) && "partial".equals(event.getJSONObject("data").optString("delta"));
            }
            require(retained, "REQ-050.10 partial provider evidence preserved in the offline audit");
        }

        // REQ-050.12: a reduced request is approved anew; never dispatch the too-large payload.
        Model smaller = new Model(RecordingDiagnosisAcceptance::tool);
        Result reduced = new Result(1); reduced.reduced = Set.of();
        int first = denied.requests.get(0).getBytes(StandardCharsets.UTF_8).length;
        RecordingDiagnosis reduction = new RecordingDiagnosis(context, source, smaller, true, reduced, 60000, first + 100);
        reduction.start(RecordingDiagnosis.QUESTION);
        reduced.expect("disclosure_denied");
        require(reduced.progress.stream().anyMatch(s -> s.contains("zu groß")) && smaller.requests.size() == 1
            && requestFacts(reduced.previews.get(1)).length() == 0, "only the explicitly reduced payload is previewed before renewed consent");
    }

    private static Result execute(Context context, File source, Model model, boolean cloud, Result result) {
        new RecordingDiagnosis(context, source, model, cloud, result).start(RecordingDiagnosis.QUESTION);
        return result;
    }

    private static void tool(String body, int index, Consumer<JSONObject> events) throws Exception {
        complete(events, call("recording_inspect", "{}"));
    }
    private static JSONArray requestFacts(String body) throws Exception {
        return new JSONObject(new JSONObject(body).getJSONArray("input").getJSONObject(1).getString("content")).getJSONArray("facts");
    }
    private static JSONObject call(String name, String args) throws Exception {
        return new JSONObject().put("type", "function_call").put("namespace", "recording").put("name", name).put("arguments", args);
    }
    private static JSONObject message(String text) throws Exception {
        return new JSONObject().put("type", "message").put("content", new JSONArray()
            .put(new JSONObject().put("type", "output_text").put("text", text)));
    }
    private static void complete(Consumer<JSONObject> events, JSONObject... items) throws Exception {
        events.accept(new JSONObject().put("type", "response.completed").put("response", new JSONObject().put("output", new JSONArray(List.of(items)))));
    }
    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
