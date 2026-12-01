package de.obdentic.app;

import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A single diagnosis of a fixed replay, with no route to the live service or its adapter. */
public final class RecordingDiagnosis {
    public static final String QUESTION = "Prüfe mein Auto";
    private static final String TOOL = "recording_inspect";
    private static final int REQUESTS = 4, PROPOSALS = 12, BYTES = 128 * 1024;
    private static final java.util.regex.Pattern EMPTY_OBJECT = java.util.regex.Pattern.compile("\\s*\\{\\s*\\}\\s*");
    private static final long TIME_MS = 60_000;

    public interface View {
        void progress(String text);
        boolean approve(String exactRequest) throws InterruptedException;
        Set<Integer> reduce(JSONArray evidence) throws InterruptedException;
        void finished(String status, String finding, JSONArray evidence);
    }

    private final Context context;
    private final File source;
    private final RecordingModelClient model;
    private final boolean cloud;
    private final View view;
    private final long timeMs;
    private final int requestBytes;
    private final AtomicReference<String> stop = new AtomicReference<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile long deadline = Long.MAX_VALUE;
    private volatile Thread worker;
    private RecordingDiagnosisFacts facts;
    private String finding = "";

    public RecordingDiagnosis(Context context, File source, RecordingModelClient model, boolean cloud, View view) {
        this(context, source, model, cloud, view, TIME_MS, BYTES);
    }

    public RecordingDiagnosis(Context context, File source, RecordingModelClient model, boolean cloud, View view, long timeMs, int requestBytes) {
        this.context = context.getApplicationContext(); this.source = source; this.model = model; this.cloud = cloud; this.view = view;
        this.timeMs = timeMs;
        this.requestBytes = requestBytes;
    }

    public synchronized boolean start(String question) {
        if (!QUESTION.equals(question) || worker != null) return false;
        worker = new Thread(this::run, "recording-diagnosis");
        worker.start();
        return true;
    }

    public void cancel() { stop("cancelled"); }

    private void stop(String status) {
        if (stop.compareAndSet(null, status)) {
            Thread running = worker;
            if (running != null) running.interrupt();
            model.cancel();
        }
    }

    private void check() {
        String status = stop.get();
        if (status != null) throw failure(status);
        if (SystemClock.elapsedRealtime() >= deadline) throw failure("timeout");
        if (source == null || !source.isFile()) throw failure("recording_unavailable");
    }

    private void run() {
        AgentAuditSession audit = null;
        long core = 0;
        String outcome;
        try {
            check();
            if (!model.eligible()) throw failure("account_unavailable");
            view.progress("Aufnahme prüfen …");
            core = NativeCore.create((command, wait) -> { throw new IOException("No transport in recording diagnosis"); });
            JSONObject catalog = nativeCall(core, "catalog", "").getJSONObject("data");
            String pin = catalog.optString("knowledge_revision", "unavailable");
            audit = AgentAuditSession.begin(context, new JSONObject()
                .put("runtime_version", "recording-diagnosis-v1")
                .put("build_version", context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName)
                .put("model_version", model.model()).put("knowledge_pin", pin).put("vehicle_ref", JSONObject.NULL)
                .put("configuration", new JSONObject().put("cloud", cloud).put("recording", source.getName()))
                .put("budgets", new JSONObject().put("requests", REQUESTS).put("proposals", PROPOSALS)
                    .put("deadline_ms", timeMs).put("request_bytes", requestBytes)));
            check();
            if (!nativeCall(core, "assistant.recording.select", source.getPath()).optBoolean("ok")) throw failure("recording_unavailable");
            if (!nativeCall(core, "assistant.begin", "").optBoolean("ok")) throw failure("recording_unavailable");
            final long handle = core;
            JSONObject[] inspected = new JSONObject[1];
            JSONObject reference = new JSONObject().put("recording_ref", source.getName());
            audit.runTool("turn1", null, "preflight", TOOL, "{}", true, "recording_preflight", () -> {
                check();
                inspected[0] = nativeCall(handle, "assistant.tool", "{\"tool\":\"recording_inspect\"}").getJSONObject("data");
                JSONObject result = inspected[0];
                if ("ok".equals(result.optString("outcome"))) {
                    facts = RecordingDiagnosisFacts.from(result);
                    reference.put("source_sha256", result.getJSONObject("recording").getString("source_sha256"));
                    JSONArray locations = new JSONArray();
                    for (int i = 0; i < facts.evidence.length(); i++) {
                        JSONObject evidence = facts.evidence.getJSONObject(i);
                        locations.put(new JSONObject().put("number", evidence.getInt("number"))
                            .put("event_line", evidence.getInt("event_line"))
                            .put("offset_us", evidence.optLong("offset_us", -1) < 0 ? JSONObject.NULL : evidence.opt("offset_us"))
                            .put("recorded_at", evidence.has("recorded_at") ? evidence.opt("recorded_at") : JSONObject.NULL));
                    }
                    reference.put("evidence", locations);
                }
                return new AgentAuditSession.ToolResult(result, null, facts == null ? null : reference);
            });
            JSONObject raw = inspected[0];
            if (!"ok".equals(raw.optString("outcome"))) {
                throw failure("knowledge_pin_mismatch".equals(raw.optString("reason")) ? "knowledge_pin_mismatch" : "recording_unavailable");
            }
            outcome = diagnose(audit, raw, reference);
        } catch (AgentAuditSession.ModelFailure e) { outcome = e.outcome; }
        catch (InterruptedException e) { outcome = stop.get() == null ? "cancelled" : stop.get(); }
        catch (IOException e) {
            outcome = audit != null && !audit.failed() && (source == null || !source.isFile())
                ? "recording_unavailable" : "audit_failed";
        }
        catch (JSONException | IllegalArgumentException | IllegalStateException | android.content.pm.PackageManager.NameNotFoundException e) {
            outcome = "invalid_recording_or_response";
        }
        finally {
            timer.shutdownNow();
            if (core != 0) NativeCore.destroy(core);
        }
        // Clear cancellation interrupt before the final synchronous storage write.
        Thread.interrupted();
        String stopped = stop.getAndSet("finished");
        if (stopped != null && (audit == null || !audit.failed())) outcome = stopped;
        if (audit != null) {
            try { audit.finish(outcome); }
            catch (IOException e) { outcome = "audit_failed"; }
        }
        view.finished(outcome, "completed".equals(outcome) ? finding : "", facts == null ? new JSONArray() : facts.evidence);
    }

    private String diagnose(AgentAuditSession audit, JSONObject raw, JSONObject reference) throws IOException, JSONException, InterruptedException {
        boolean hasFacts = false;
        JSONObject sharing = facts.wire;
        int proposals = 0;
        boolean disclosed = false;
        for (int attempt = 1; attempt <= REQUESTS; attempt++) {
            check();
            JSONObject request = request(hasFacts, sharing);
            while (size(request) > requestBytes) {
                view.progress("Anfrage zu groß · Belege auswählen (max. 128 KiB) …");
                if (!hasFacts) return "size_limit";
                Set<Integer> keep = view.reduce(facts.evidence);
                check();
                if (keep == null) return "size_limit";
                sharing = facts.subset(keep);
                request = request(true, sharing);
                // A smaller selection is itself new diagnostic content; preview the exact new request below.
            }
            // Every cloud payload is inspectable; reject rather than infer consent for changed context.
            if (cloud) {
                boolean approved = view.approve(request.toString());
                check();
                audit.disclosure(approved);
                if (!approved) return "disclosure_denied";
            } else if (!disclosed) {
                audit.disclosure(true);
                disclosed = true;
            }
            check();
            if (attempt == 1) {
                deadline = SystemClock.elapsedRealtime() + timeMs;
                timer.schedule(() -> stop("timeout"), timeMs, TimeUnit.MILLISECONDS);
            }
            view.progress("Modellantwort · Anfrage " + attempt + " von " + REQUESTS + " …");
            String requestId = "request" + attempt;
            Reply reply = new Reply();
            AtomicReference<String> failure = new AtomicReference<>();
            try {
                audit.runStreamingModelRequest(request, "turn1", requestId, (json, sent) -> {
                    try {
                        check();
                        model.stream(json, deadline, sent, event -> {
                            check();
                            try {
                                String type = event.optString("type");
                                audit.recordModelEvent(requestId, type.endsWith(".delta") ? "response_delta" : "response_item", event);
                                reply.receive(event);
                            } catch (IOException e) { throw new UncheckedIOException(e); }
                        });
                        check();
                        if (reply.response == null) throw failure("incomplete");
                    } catch (AgentAuditSession.ModelFailure e) {
                        String outcome = stop.get();
                        if (outcome == null) outcome = SystemClock.elapsedRealtime() >= deadline ? "timeout" : e.outcome;
                        failure.set(outcome);
                        throw outcome.equals(e.outcome) ? e : failure(outcome);
                    }
                });
            } catch (IOException e) {
                if (failure.get() == null || audit.failed()) throw e;
                return failure.get();
            }
            JSONArray output = reply.response.optJSONArray("output");
            if (output == null) return "incomplete";
            boolean called = false;
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < output.length(); i++) {
                check();
                JSONObject item = output.getJSONObject(i);
                if ("function_call".equals(item.optString("type"))) {
                    if (proposals == PROPOSALS) return "tool_limit";
                    proposals++;
                    String name = item.optString("name"), args = item.optString("arguments");
                    String namespace = item.optString("namespace");
                    boolean allowed = "recording".equals(namespace) && TOOL.equals(name)
                        && item.opt("arguments") instanceof String && EMPTY_OBJECT.matcher(args).matches();
                    audit.runTool("turn1", requestId, "proposal" + proposals, name, args, allowed,
                        allowed ? "recording_only" : "recording_tool_refused", () -> {
                            check();
                            return new AgentAuditSession.ToolResult(raw, null, reference);
                        });
                    if (!allowed) return "tool_refused";
                    called = true;
                } else if ("message".equals(item.optString("type"))) {
                    JSONArray parts = item.optJSONArray("content");
                    for (int j = 0; parts != null && j < parts.length(); j++) {
                        JSONObject part = parts.getJSONObject(j);
                        if ("output_text".equals(part.optString("type"))) text.append(part.optString("text"));
                    }
                }
            }
            if (!called) {
                check();
                if (!hasFacts || text.length() == 0) return "incomplete";
                finding = formatFinding(text.toString(), sharing);
                if (finding.isEmpty()) return "incomplete";
                return "completed";
            }
            hasFacts = true;
        }
        return "request_limit";
    }

    private JSONObject request(boolean hasFacts, JSONObject sharing) throws JSONException {
        JSONArray input = new JSONArray().put(new JSONObject().put("role", "user").put("content", QUESTION));
        // A fresh stateless request avoids sending provider-supplied strings, reasoning items or hidden context.
        if (hasFacts) input.put(new JSONObject().put("role", "user").put("content", sharing.toString()));
        JSONObject toolSchema = new JSONObject().put("type", "object").put("properties", new JSONObject())
            .put("required", new JSONArray()).put("additionalProperties", false);
        JSONObject tool = new JSONObject().put("type", "function").put("name", TOOL).put("strict", true)
            .put("description", "Inspect the fixed saved recording, without any vehicle connection.").put("parameters", toolSchema);
        JSONObject namespace = new JSONObject().put("type", "namespace").put("name", "recording")
            .put("description", "Read the selected saved recording.").put("tools", new JSONArray().put(tool));
        return new JSONObject().put("model", model.model()).put("store", false).put("stream", true)
            .put("parallel_tool_calls", false).put("tool_choice", hasFacts ? "auto" : "required")
            .put("tools", new JSONArray().put(namespace)).put("input", input)
            .put("instructions", "Antworte auf Deutsch. Rufe recording_inspect auf, wenn keine strukturierten Aufnahmefakten vorliegen. Verwende nur diese Fakten. Antworte danach mit einem JSON-Objekt mit findings, uncertainty und missing_evidence (Text) und evidence (Liste referenzierter Belegnummern). Unterscheide Messung und Schlussfolgerung. Unbekannte Werte sind keine Nullmessung und kein Beweis für einen gesunden Zustand. Kennzeichne alte Werte. Erfinde keine Messungen oder Belegnummern.");
    }

    private static String formatFinding(String text, JSONObject shared) {
        try {
            JSONObject result = new JSONObject(text);
            String findings = result.getString("findings").trim(), uncertainty = result.getString("uncertainty").trim();
            String missing = result.getString("missing_evidence").trim();
            if (findings.isEmpty() || uncertainty.isEmpty() || missing.isEmpty()) return "";
            JSONArray references = result.getJSONArray("evidence"), sharedFacts = shared.getJSONArray("facts");
            java.util.HashSet<Integer> valid = new java.util.HashSet<>();
            for (int i = 0; i < sharedFacts.length(); i++) valid.add(sharedFacts.getJSONObject(i).getInt("number"));
            StringBuilder output = new StringBuilder("Befunde\n").append(findings)
                .append("\n\nUnsicherheit\n").append(uncertainty).append("\n\nFehlende Belege\n").append(missing);
            for (int i = 0; i < references.length(); i++) {
                Object number = references.get(i);
                if (!(number instanceof Integer) || !valid.remove((Integer) number)) return "";
                output.append(i == 0 ? "\n\nBelege: #" : ", #").append(number);
            }
            return output.toString();
        } catch (JSONException invalid) { return ""; }
    }

    private static int size(JSONObject json) { return json.toString().getBytes(StandardCharsets.UTF_8).length; }
    private static JSONObject nativeCall(long handle, String action, String argument) throws JSONException {
        return new JSONObject(NativeCore.execute(handle, action, argument));
    }
    private static AgentAuditSession.ModelFailure failure(String reason) { return new AgentAuditSession.ModelFailure(reason); }
    private static final class Reply {
        JSONObject response;
        void receive(JSONObject event) {
            if ("response.completed".equals(event.optString("type"))) response = event.optJSONObject("response");
        }
    }
}
