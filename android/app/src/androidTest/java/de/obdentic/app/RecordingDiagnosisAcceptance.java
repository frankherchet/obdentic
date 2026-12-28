package de.obdentic.app;

import android.content.Context;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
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
        @Override public void stream(String json, long deadline, Runnable beforeSend, java.util.function.LongSupplier dispatch, Consumer<JSONObject> events) {
            beforeSend.run();
            requests.add(json);
            dispatch.getAsLong(); sent.countDown();
            try { script.send(json, requests.size(), events); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new AgentAuditSession.ModelFailure("script_failed"); }
        }
    }

    private static final class Result implements RecordingDiagnosis.View {
        final CountDownLatch finished = new CountDownLatch(1);
        final List<RecordingDiagnosis.Step> steps = java.util.Collections.synchronizedList(new ArrayList<>());
        String status, finding;
        JSONArray evidence;
        Result(int ignored) {}
        @Override public void step(RecordingDiagnosis.Step step) { steps.add(step); }
        RecordingDiagnosis.Step done(String prefix) {
            RecordingDiagnosis.Step found = null;
            synchronized (steps) { for (RecordingDiagnosis.Step s : steps) if (s.title.startsWith(prefix) && RecordingDiagnosis.Step.DONE.equals(s.state)) found = s; }
            if (found == null) throw new AssertionError("no finished step " + prefix);
            return found;
        }
        @Override public void finished(String status, String finding, JSONArray evidence) {
            this.status = status; this.finding = finding; this.evidence = evidence; finished.countDown();
        }
        void expect(String expected) throws InterruptedException {
            require(finished.await(120, TimeUnit.SECONDS), "diagnosis did not finish: " + expected); // the cap tests run 50 requests or 101 calls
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
        require(run.start(), "#410 diagnosis starts without a typed question");
        replay.expect("completed");
        require(offline.requests.size() == 2 && replay.finding.contains("EGR-Position unbekannt"), "offline result and explicit unknown");
        List<String> lines = Files.readAllLines(source.toPath(), StandardCharsets.UTF_8);
        for (int i = 0; i < replay.evidence.length(); i++) {
            JSONObject evidence = replay.evidence.getJSONObject(i);
            int line = evidence.getInt("event_line");
            require(line > 1 && line <= lines.size() && "action".equals(new JSONObject(lines.get(line - 1)).optString("type")), "local evidence refers to a recording action");
        }

        // REQ-050.15: the follow-up carries the validated earlier call and its closed result, never the model's text.
        JSONArray followUp = new JSONObject(offline.requests.get(1)).getJSONArray("input");
        JSONObject earlierCall = null, earlierResult = null;
        for (int i = 0; i < followUp.length(); i++) {
            JSONObject item = followUp.getJSONObject(i);
            if ("function_call".equals(item.optString("type"))) earlierCall = item;
            if ("function_call_output".equals(item.optString("type"))) earlierResult = item;
        }
        require(earlierCall != null && "recording_inspect".equals(earlierCall.getString("name")) && earlierResult != null
            && earlierCall.getString("call_id").equals(earlierResult.getString("call_id"))
            && new JSONObject(earlierResult.getString("output")).has("facts") && !offline.requests.get(1).contains(FOREIGN),
            "REQ-050.15 the conversation holds the earlier call and its result, without model text");

        JSONArray transcript = audit.read("completed");
        assertDisclosure(transcript, offline.requests.size());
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

        // REQ-058.1/.2/.4: the completed run shows each request and tool call as one line with expandable detail.
        RecordingDiagnosis.Step firstRequest = replay.done("Anfrage 1 von " + RecordingDiagnosis.REQUESTS + " an ChatGPT");
        require(firstRequest.expandable && firstRequest.detail.contains("\"recording_inspect\"") && firstRequest.detail.contains("\"synthetic-recording-diagnosis\""),
            "REQ-058.1 a request line holds the exact request that was sent");
        RecordingDiagnosis.Step preflightLine = replay.steps.stream().filter(s -> s.title.startsWith("Aufnahme auslesen")
            && RecordingDiagnosis.Step.DONE.equals(s.state)).findFirst().orElseThrow(() -> new AssertionError("no preflight line"));
        require(preflightLine.remainingMs == -1 && firstRequest.remainingMs > 0 && firstRequest.remainingMs <= 30 * 60_000,
            "REQ-058.4 the remaining time starts with the first request, not with the dialog");
        RecordingDiagnosis.Step inspect = replay.done("Aufnahme auslesen");
        require(inspect.title.contains("Aufnahme gelesen") && inspect.expandable && inspect.detail.contains("\"outcome\""), "REQ-058.1 tool line with one-line result and full detail");
        require(replay.done("ChatGPT").detail.contains("EGR-Position unbekannt"), "REQ-058.2 the model's answer text is shown");
        RecordingDiagnosis.Step lastStep = replay.steps.get(replay.steps.size() - 1);
        require(lastStep.requests == 2 && lastStep.tools == 1, "REQ-058.4 requests and tool calls are counted");

        // REQ-058.2: streamed text appears while it is written, before the diagnosis ends, and updates one line in place.
        // (Outcomes here are ones no later audit read looks up, so the transcript lookups below stay unambiguous.)
        String[] answer = new String[1];
        Model streaming = new Model((body, index, events) -> {
            if (index == 1) { complete(events, call("recording_inspect", "{}")); return; }
            JSONArray facts = requestFacts(body);
            answer[0] = new JSONObject().put("findings", "Gestreamter Befund.").put("uncertainty", "Synthetisch.")
                .put("missing_evidence", "Keine.").put("evidence", new JSONArray().put(facts.getJSONObject(0).getInt("number"))).toString();
            events.accept(new JSONObject().put("type", "response.output_text.delta").put("delta", answer[0].substring(0, 12)));
            events.accept(new JSONObject().put("type", "response.output_text.delta").put("delta", answer[0].substring(12)));
            complete(events, message(answer[0]));
        });
        Result streamed = execute(context, source, streaming, false, new Result(0));
        streamed.expect("completed");
        RecordingDiagnosis.Step partialText = null, finalText = null;
        synchronized (streamed.steps) {
            for (RecordingDiagnosis.Step s : streamed.steps) {
                if (partialText == null && RecordingDiagnosis.Step.RUNNING.equals(s.state) && answer[0].substring(0, 12).equals(s.detail)) partialText = s;
                if (s.title.equals("ChatGPT") && RecordingDiagnosis.Step.DONE.equals(s.state)) finalText = s;
            }
        }
        require(partialText != null && !partialText.expandable && finalText != null && finalText.id == partialText.id
            && finalText.detail.equals(answer[0]), "REQ-058.2 streamed text is shown live and completed in the same line");

        // REQ-058.3: a slow audit write is shown as its own warning line instead of silent waiting.
        AgentAuditSession.Sync previousSync = AgentAuditSession.sync;
        try {
            // The start event is written before the diagnosis observes its audit, so the second write is the slow one.
            java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
            AgentAuditSession.sync = fd -> {
                fd.sync();
                if (writes.incrementAndGet() == 2) {
                    try { Thread.sleep(RecordingDiagnosis.SLOW_AUDIT_MS + 100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            };
            Result slow = execute(context, source, new Model((body, index, events) -> complete(events, call("dtc_scan", "{}"))), false, new Result(0));
            slow.expect("tool_refused");
            require(slow.steps.stream().anyMatch(s -> RecordingDiagnosis.Step.WARNING.equals(s.state) && s.title.startsWith("Protokoll schreiben dauerte")),
                "REQ-058.3 a slow audit write is visible");
        } finally { AgentAuditSession.sync = previousSync; }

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
        int cap = RecordingDiagnosis.REQUESTS;
        require(repeated.requests.size() == cap && capped.steps.stream().anyMatch(s -> s.title.startsWith("Anfrage " + cap + " von " + cap)) && capped.finding.isEmpty(), "REQ-050.3 request cap and no fabricated result");
        Model tooMany = new Model((body, index, events) -> {
            JSONObject[] items = new JSONObject[RecordingDiagnosis.PROPOSALS + 1];
            for (int i = 0; i < items.length; i++) items[i] = call("recording_inspect", "{}");
            complete(events, items);
        });
        Result capTools = execute(context, source, tooMany, false, new Result(0));
        capTools.expect("tool_limit");
        require(tooMany.requests.size() == 1, "tool cap prevents a follow-up request");
        require(capTools.steps.stream().anyMatch(s -> RecordingDiagnosis.Step.FAILED.equals(s.state) && s.title.contains("Werkzeuglimit")),
            "REQ-058.1 the call beyond the tool cap is a failed line, not hidden");
        for (boolean time : new boolean[] {false, true}) {
            Model stalled = new Model((body, index, events) -> {
                try { Thread.sleep(8000); }
                catch (InterruptedException stopped) { throw new AgentAuditSession.ModelFailure("cancelled"); }
                complete(events, message("late"));
            });
            Result interrupted = new Result(0);
            RecordingDiagnosis pending = new RecordingDiagnosis(context, source, stalled, false, interrupted, time ? 1500 : 60000, 128 * 1024);
            pending.start();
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

        Model oversized = new Model(RecordingDiagnosisAcceptance::tool);
        Result limited = new Result(0);
        new RecordingDiagnosis(context, source, oversized, true, limited, 60000, 128).start();
        limited.expect("size_limit");
        require(oversized.requests.isEmpty(), "#410 oversized recording request dispatches nothing");
    }

    private static Result execute(Context context, File source, Model model, boolean cloud, Result result) {
        new RecordingDiagnosis(context, source, model, cloud, result).start();
        return result;
    }

    static void assertDisclosure(JSONArray transcript, int requests) throws Exception {
        int disclosure = 0, dispatched = 0, firstRequest = transcript.length(), disclosureIndex = -1;
        for (int i = 0; i < transcript.length(); i++) {
            JSONObject row = transcript.getJSONObject(i);
            String type = row.optString("type");
            if ("disclosure".equals(type)) {
                disclosure++;
                disclosureIndex = i;
                require(row.getJSONObject("data").optBoolean("approved"), "#410 disclosure is approved");
            }
            if ("request_intent".equals(type)) firstRequest = Math.min(firstRequest, i);
            if ("request_dispatched".equals(type)) dispatched++;
        }
        require(disclosure == 1 && disclosureIndex < firstRequest && dispatched == requests && requests > 0,
            "#410 one approved disclosure precedes every audited dispatched request");
    }

    private static void tool(String body, int index, Consumer<JSONObject> events) throws Exception {
        complete(events, call("recording_inspect", "{}"));
    }
    /** The current facts: the last user message of the conversation (REQ-050.15). */
    private static JSONArray requestFacts(String body) throws Exception {
        JSONArray input = new JSONObject(body).getJSONArray("input");
        for (int i = input.length() - 1; i >= 0; i--) {
            JSONObject item = input.getJSONObject(i);
            if ("user".equals(item.optString("role")) && item.optString("content").startsWith("{")) return new JSONObject(item.getString("content")).getJSONArray("facts");
        }
        throw new AssertionError("no facts in request");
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
