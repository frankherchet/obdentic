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

/** A bounded diagnosis of either a fixed replay or an existing live session. */
public final class RecordingDiagnosis {
    public static final String QUESTION = "Prüfe mein Auto";
    private static final String TOOL = "recording_inspect";
    private static final int REQUESTS = 4, PROPOSALS = 12, BYTES = 128 * 1024;
    private static final java.util.regex.Pattern EMPTY_OBJECT = java.util.regex.Pattern.compile("[ \\t\\r\\n]*\\{[ \\t\\r\\n]*\\}[ \\t\\r\\n]*");
    private static final java.util.regex.Pattern LIVE_READ_ARGS = java.util.regex.Pattern.compile(
        "[ \\t\\r\\n]*\\{[ \\t\\r\\n]*\"signal\"[ \\t\\r\\n]*:[ \\t\\r\\n]*\"(signal[1-9][0-9]{0,5})\"[ \\t\\r\\n]*\\}[ \\t\\r\\n]*");
    private static final long TIME_MS = 60_000;

    public interface View {
        void progress(String text);
        boolean approve(String exactRequest) throws InterruptedException;
        Set<Integer> reduce(JSONArray evidence) throws InterruptedException;
        void finished(String status, String finding, JSONArray evidence);
    }

    public interface LiveSource {
        String gate();
        JSONObject begin(long deadlineMs) throws Exception;
        AgentAuditSession.ToolResult tool(String name, String args) throws Exception;
        void stop();
        void close();
    }

    private final Context context;
    private final File source;
    private LiveSource live;
    private LiveDiagnosisFacts liveFacts;
    private final java.util.concurrent.atomic.AtomicBoolean notified = new java.util.concurrent.atomic.AtomicBoolean();
    private final RecordingModelClient model;
    private final boolean cloud;
    private final View view;
    private final long timeMs;
    private final int requestBytes;
    private final AtomicReference<String> stop = new AtomicReference<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile long deadline = Long.MAX_VALUE;
    private volatile Thread worker;
    private boolean waitingForInput; // guarded by this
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

    public static RecordingDiagnosis live(Context context, LiveSource source, RecordingModelClient model, boolean cloud, View view) {
        return live(context, source, model, cloud, view, TIME_MS, BYTES);
    }

    public static RecordingDiagnosis live(Context context, LiveSource source, RecordingModelClient model, boolean cloud, View view, long timeMs, int requestBytes) {
        if (source == null) throw new IllegalArgumentException("live source required");
        RecordingDiagnosis diagnosis = new RecordingDiagnosis(context, null, model, cloud, view, timeMs, requestBytes);
        diagnosis.live = source;
        diagnosis.liveFacts = new LiveDiagnosisFacts();
        return diagnosis;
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
            if (live != null) live.stop();
            Thread running = worker;
            synchronized (this) {
                if (running != null && running != Thread.currentThread() && (live == null || waitingForInput))
                    running.interrupt();
            }
            model.cancel();
            if (live != null && notified.compareAndSet(false, true)) view.finished(status, "", new JSONArray());
        }
    }

    @FunctionalInterface
    private interface UserInput<T> { T await() throws InterruptedException; }

    private <T> T input(UserInput<T> action) throws InterruptedException {
        if (live == null) return action.await();
        synchronized (this) { check(); waitingForInput = true; }
        try { return action.await(); }
        finally {
            synchronized (this) {
                waitingForInput = false;
                Thread.interrupted(); // Never carry a consent cancellation into an audit write.
            }
        }
    }

    private void check() {
        String status = stop.get();
        if (status != null) throw failure(status);
        if (SystemClock.elapsedRealtime() >= deadline) {
            if (live != null) stop("timeout");
            throw failure("timeout");
        }
        if (live != null) {
            String gate = live.gate();
            if (gate != null) { stop(gate); throw failure(gate); }
        } else if (source == null || !source.isFile()) throw failure("recording_unavailable");
    }

    private void run() {
        AgentAuditSession audit = null;
        long core = 0;
        String outcome;
        try {
            check();
            if (!model.eligible()) throw failure("account_unavailable");
            if (live != null) {
                deadline = SystemClock.elapsedRealtime() + timeMs;
                timer.schedule(() -> stop("timeout"), timeMs, TimeUnit.MILLISECONDS);
                timer.scheduleAtFixedRate(() -> {
                    if (stop.get() != null) return;
                    String gate = live.gate();
                    if (gate != null) stop(gate);
                }, 0, 100, TimeUnit.MILLISECONDS);
                view.progress("Live-Sitzung prüfen …");
                check();
                JSONObject metadata = live.begin(deadline);
                check();
                audit = AgentAuditSession.begin(context, new JSONObject()
                    .put("runtime_version", "live-diagnosis-v1")
                    .put("build_version", context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName)
                    .put("model_version", model.model()).put("knowledge_pin", metadata.optString("knowledge_pin", "unavailable"))
                    .put("vehicle_ref", JSONObject.NULL).put("configuration", new JSONObject().put("cloud", cloud).put("live", true))
                    .put("budgets", new JSONObject().put("requests", REQUESTS).put("proposals", PROPOSALS)
                        .put("deadline_ms", timeMs).put("request_bytes", requestBytes)));
                outcome = diagnose(audit, null, null);
            } else {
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
            }
        } catch (AgentAuditSession.ModelFailure e) { outcome = e.outcome; }
        catch (InterruptedException e) { outcome = stop.get() == null ? "cancelled" : stop.get(); }
        catch (IOException e) {
            outcome = audit != null && !audit.failed() && live == null && (source == null || !source.isFile())
                ? "recording_unavailable" : "audit_failed";
        }
        catch (JSONException | IllegalArgumentException | IllegalStateException | android.content.pm.PackageManager.NameNotFoundException e) {
            outcome = "invalid_recording_or_response";
        }
        catch (Exception e) { outcome = "capture_unavailable"; }
        finally {
            timer.shutdownNow();
            if (core != 0) NativeCore.destroy(core);
            if (live != null) live.close();
        }
        // Clear cancellation interrupt before the final synchronous storage write.
        Thread.interrupted();
        String stopped = stop.getAndSet("finished");
        if (stopped != null && (audit == null || !audit.failed())) outcome = stopped;
        if (audit != null) {
            try { audit.finish(outcome); }
            catch (IOException e) { outcome = "audit_failed"; }
        }
        if (notified.compareAndSet(false, true))
            view.finished(outcome, "completed".equals(outcome) ? finding : "", live != null ? liveFacts.evidence : facts == null ? new JSONArray() : facts.evidence);
    }

    private String diagnose(AgentAuditSession audit, JSONObject raw, JSONObject reference) throws IOException, JSONException, InterruptedException {
        boolean hasFacts = false;
        JSONObject sharing = live == null ? facts.wire : liveFacts.wire(null);
        int proposals = 0;
        boolean disclosed = false;
        for (int attempt = 1; attempt <= REQUESTS; attempt++) {
            check();
            Set<Integer> selected = null;
            JSONObject request;
            for (;;) {
                if (live != null) sharing = liveFacts.wire(selected);
                request = request(hasFacts, sharing);
                while (size(request) > requestBytes) {
                    view.progress("Anfrage zu groß · Belege auswählen (max. 128 KiB) …");
                    if (!hasFacts) return "size_limit";
                    selected = input(() -> view.reduce(live == null ? facts.evidence : liveFacts.evidence));
                    check();
                    if (selected == null) return "size_limit";
                    sharing = live == null ? facts.subset(selected) : liveFacts.wire(selected);
                    request = request(true, sharing);
                }
                if (cloud) {
                    String preview = request.toString();
                    boolean approved = input(() -> view.approve(preview));
                    check();
                    audit.disclosure(approved);
                    if (!approved) return "disclosure_denied";
                } else if (!disclosed) {
                    audit.disclosure(true);
                    disclosed = true;
                }
                check();
                view.progress("Modellantwort · Anfrage " + attempt + " von " + REQUESTS + " …");
                check();
                if (live == null || !hasFacts || request.toString().equals(request(true, liveFacts.wire(selected)).toString())) break;
            }
            final Set<Integer> approvedSelection = selected;
            final String approvedRequest = request.toString();
            final boolean approvedHasFacts = hasFacts;
            if (attempt == 1 && live == null) {
                deadline = SystemClock.elapsedRealtime() + timeMs;
                timer.schedule(() -> stop("timeout"), timeMs, TimeUnit.MILLISECONDS);
            }
            String requestId = "request" + attempt;
            Reply reply = new Reply();
            AtomicReference<String> failure = new AtomicReference<>();
            try {
                audit.runStreamingModelRequest(request, "turn1", requestId, (json, sent) -> {
                    try {
                        check();
                        model.stream(json, deadline, () -> {
                            check();
                            if (live != null && !liveRequestStillCurrent(approvedRequest, approvedHasFacts, approvedSelection))
                                throw failure("evidence_changed");
                        }, sent, event -> {
                            try {
                                String type = event.optString("type");
                                audit.recordModelEvent(requestId, type.endsWith(".delta") ? "response_delta" : "response_item", event);
                                check();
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
                    boolean allowed = live == null
                        ? "recording".equals(namespace) && TOOL.equals(name)
                            && item.opt("arguments") instanceof String && EMPTY_OBJECT.matcher(args).matches()
                        : "live".equals(namespace) && item.opt("arguments") instanceof String && validLiveCall(name, args);
                    final AgentAuditSession.ToolResult[] result = new AgentAuditSession.ToolResult[1];
                    final AtomicReference<String> toolFailure = new AtomicReference<>();
                    try {
                        audit.runTool("turn1", requestId, "proposal" + proposals, name, args, allowed,
                            allowed ? (live == null ? "recording_only" : "live_read_only") : "tool_refused", () -> {
                                try {
                                    check();
                                    if (live == null) return new AgentAuditSession.ToolResult(raw, null, reference);
                                    view.progress("Live-Daten lesen …");
                                    check();
                                    String nativeArgs = args;
                                    if ("signal_read".equals(name)) {
                                        String id = liveFacts.ids.get(new JSONObject(args).getString("signal"));
                                        if (id == null) {
                                            result[0] = new AgentAuditSession.ToolResult(new JSONObject().put("tool", name)
                                                .put("outcome", "refused").put("reason", "unknown_signal"), null, null);
                                            return result[0];
                                        }
                                        nativeArgs = new JSONObject().put("signal", id).toString();
                                    }
                                    result[0] = live.tool(name, nativeArgs);
                                    return result[0];
                                } catch (AgentAuditSession.ModelFailure e) {
                                    toolFailure.set(e.outcome);
                                    throw e;
                                }
                            });
                    } catch (IOException e) {
                        if (toolFailure.get() != null && !audit.failed()) throw failure(toolFailure.get());
                        throw e;
                    }
                    if (!allowed) return "tool_refused";
                    check();
                    if (live != null) {
                        JSONObject interrupted = result[0].local.optJSONObject("interrupted");
                        if (interrupted != null) {
                            String status = interrupted.optString("status");
                            if (!java.util.Arrays.asList("cancelled", "timeout", "stationary_required", "session_changed", "capture_unavailable", "busy").contains(status))
                                status = "capture_unavailable";
                            throw failure(status);
                        }
                        liveFacts.add(name, result[0]);
                    }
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
        if (live != null) return liveRequest(hasFacts, sharing);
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

    private boolean validLiveCall(String name, String args) {
        if ("vehicle_info".equals(name) || "signal_list".equals(name) || "dtc_scan".equals(name))
            return EMPTY_OBJECT.matcher(args).matches();
        if (!"signal_read".equals(name)) return false;
        return LIVE_READ_ARGS.matcher(args).matches();
    }

    private boolean liveRequestStillCurrent(String approved, boolean hasFacts, Set<Integer> selected) {
        try {
            return approved.equals(request(hasFacts, liveFacts.wire(selected)).toString());
        } catch (JSONException e) {
            return false;
        }
    }

    private JSONObject liveRequest(boolean hasFacts, JSONObject sharing) throws JSONException {
        JSONArray tools = new JSONArray();
        for (String name : new String[]{"vehicle_info", "signal_list", "signal_read", "dtc_scan"}) {
            boolean read = "signal_read".equals(name);
            JSONObject properties = new JSONObject();
            JSONArray required = new JSONArray();
            if (read) {
                properties.put("signal", new JSONObject().put("type", "string").put("description", "Opaque id from signal_list"));
                required.put("signal");
            }
            tools.put(new JSONObject().put("type", "function").put("name", name).put("strict", true)
                .put("description", "Read only current session semantic information.")
                .put("parameters", new JSONObject().put("type", "object").put("properties", properties)
                    .put("required", required).put("additionalProperties", false)));
        }
        JSONArray input = new JSONArray().put(new JSONObject().put("role", "user").put("content", QUESTION));
        if (hasFacts) input.put(new JSONObject().put("role", "user").put("content", sharing.toString()));
        return new JSONObject().put("model", model.model()).put("store", false).put("stream", true)
            .put("parallel_tool_calls", false).put("tool_choice", hasFacts ? "auto" : "required")
            .put("tools", new JSONArray().put(new JSONObject().put("type", "namespace").put("name", "live")
                .put("description", "Read the current session without mutation.").put("tools", tools)))
            .put("input", input).put("instructions", "Antworte auf Deutsch. Nutze nur die angezeigten Fakten. Gib ein JSON-Objekt mit findings, uncertainty und missing_evidence (Text) und evidence (Liste der Belegnummern) zurück. Unterscheide Messung und Schlussfolgerung; unbekannte oder alte Werte beweisen keinen gesunden Zustand. Erfinde keine Belege.");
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
