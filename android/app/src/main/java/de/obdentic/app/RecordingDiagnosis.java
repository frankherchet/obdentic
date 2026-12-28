package de.obdentic.app;

import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A bounded diagnosis of either a fixed replay or an existing live session. */
public final class RecordingDiagnosis {
    /** The fixed task sent to the model; the user starts it with one tap (#410). */
    public static final String QUESTION = "Prüfe mein Auto";
    private static final String TOOL = "recording_inspect";
    /** #416: an agent conversation needs room for several steps; owner decision 2026-12-04 (30 min, 50 requests, 100 tool calls). */
    static final int REQUESTS = 50, PROPOSALS = 100;
    private static final int BYTES = 128 * 1024;
    /** Provider correlation ids are echoed only in this closed shape (REQ-050.14). */
    private static final java.util.regex.Pattern CALL_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final java.util.regex.Pattern EMPTY_OBJECT = java.util.regex.Pattern.compile("[ \\t\\r\\n]*\\{[ \\t\\r\\n]*\\}[ \\t\\r\\n]*");
    private static final java.util.regex.Pattern LIVE_READ_ARGS = java.util.regex.Pattern.compile(
        "[ \\t\\r\\n]*\\{[ \\t\\r\\n]*\"signal\"[ \\t\\r\\n]*:[ \\t\\r\\n]*\"(signal[1-9][0-9]{0,5})\"[ \\t\\r\\n]*\\}[ \\t\\r\\n]*");
    /** REQ-061: syntactically closed; the number of signals and the duration are judged after this, with a typed answer. */
    private static final String RECORD_IDS = "\"signals\"[ \\t\\r\\n]*:[ \\t\\r\\n]*\\[[ \\t\\r\\n]*(?:\"signal[1-9][0-9]{0,5}\"(?:[ \\t\\r\\n]*,[ \\t\\r\\n]*\"signal[1-9][0-9]{0,5}\")*+)?[ \\t\\r\\n]*\\]",
        RECORD_SECONDS = "\"seconds\"[ \\t\\r\\n]*:[ \\t\\r\\n]*(?:0|[1-9][0-9]{0,5})", COMMA = "[ \\t\\r\\n]*,[ \\t\\r\\n]*";
    private static final java.util.regex.Pattern LIVE_RECORD_ARGS = java.util.regex.Pattern.compile(
        "[ \\t\\r\\n]*\\{[ \\t\\r\\n]*(?:" + RECORD_IDS + COMMA + RECORD_SECONDS + "|" + RECORD_SECONDS + COMMA + RECORD_IDS + ")[ \\t\\r\\n]*\\}[ \\t\\r\\n]*");
    /** REQ-061.3: shortest and longest recording, and the diagnosis time kept for the answer. */
    static final long RECORD_MIN_S = 10, RECORD_MAX_S = 600, ANSWER_RESERVE_MS = 60_000;
    private static final long TIME_MS = 30 * 60_000;

    /** #413: an audit append at least this slow is shown as its own warning line. */
    static final long SLOW_AUDIT_MS = 1_000;
    /** Large enough for the whole request (128 KiB) and ordinary tool results; only pathological details are cut. */
    private static final int DETAIL_LIMIT = 256 * 1024;

    /** #413: one line of the visible activity; a later step with the same id replaces that line (streamed text, tool result). */
    public static final class Step {
        public static final String RUNNING = "running", DONE = "done", FAILED = "failed", WARNING = "warning";
        public final int id;
        /** Milliseconds since the conversation started; the duration is -1 while the step runs. */
        public final long startedMs, durationMs;
        public final String title, detail, state;
        /** Expandable details stay collapsed until tapped; streamed model text is always shown. */
        public final boolean expandable;
        /** Model requests and tool proposals used since the start or the last delivered message, out of {@link #REQUESTS} and {@link #PROPOSALS}. */
        public final int requests, tools;
        /** Milliseconds left of the diagnosis deadline, or -1 before the deadline has started (recording: first request). */
        public final long remainingMs;
        Step(int id, long startedMs, long durationMs, String title, String detail, String state, boolean expandable, int requests, int tools, long remainingMs) {
            this.id = id; this.startedMs = startedMs; this.durationMs = durationMs; this.title = title; this.detail = detail;
            this.state = state; this.expandable = expandable; this.requests = requests; this.tools = tools; this.remainingMs = remainingMs;
        }
    }

    public interface View {
        void step(Step step);
        void finished(String status, String finding, JSONArray evidence);
    }

    public interface RecordProgress {
        void update(long elapsedSeconds, long durationSeconds);
    }

    public interface LiveSource {
        String gate();
        JSONObject begin(long deadlineMs) throws Exception;
        /** @param progress seconds a signal recording has run so far, called on the calling thread (REQ-061.4) */
        AgentAuditSession.ToolResult tool(String name, String args, RecordProgress progress) throws Exception;
        /** REQ-062.4: a new time limit, effective at once. */
        void extend(long deadlineMs);
        /** REQ-062.4: the live budget starts anew. */
        void renew() throws Exception;
        /** A source for a further run of the same conversation, pinned to the same session (REQ-062.8). */
        LiveSource followUp();
        void stop();
        void close();
    }

    private final Context context;
    private final File source;
    private LiveSource live;
    private LiveDiagnosisFacts liveFacts;
    private final Conversation talk;
    /** The run this one continues; it must have ended before this one touches the conversation or the session. */
    private RecordingDiagnosis previous;
    private final java.util.concurrent.atomic.AtomicBoolean notified = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean concluded;
    private final RecordingModelClient model;
    private final boolean cloud;
    private final View view;
    private final long timeMs;
    private final int requestBytes;
    private final AtomicReference<String> stop = new AtomicReference<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile long deadline = Long.MAX_VALUE;
    private java.util.concurrent.ScheduledFuture<?> timeLimit;
    private volatile Thread worker;
    private String finding = "";
    private volatile int usedRequests, usedTools;
    private final java.util.concurrent.ConcurrentHashMap<Integer, Long> stepStarts = new java.util.concurrent.ConcurrentHashMap<>();

    public RecordingDiagnosis(Context context, File source, RecordingModelClient model, boolean cloud, View view) {
        this(context, source, model, cloud, view, TIME_MS, BYTES);
    }

    public RecordingDiagnosis(Context context, File source, RecordingModelClient model, boolean cloud, View view, long timeMs, int requestBytes) {
        this(context, source, model, cloud, view, timeMs, requestBytes, new Conversation());
    }

    private RecordingDiagnosis(Context context, File source, RecordingModelClient model, boolean cloud, View view, long timeMs, int requestBytes, Conversation talk) {
        this.context = context.getApplicationContext(); this.source = source; this.model = model; this.cloud = cloud; this.view = view;
        this.timeMs = timeMs;
        this.requestBytes = requestBytes;
        this.talk = talk;
    }

    /** The first run of a conversation that {@link AgentRun} keeps for follow-ups. */
    static RecordingDiagnosis recording(Context context, File source, RecordingModelClient model, View view, Conversation talk) {
        return new RecordingDiagnosis(context, source, model, true, view, TIME_MS, BYTES, talk);
    }

    static RecordingDiagnosis live(Context context, LiveSource source, RecordingModelClient model, View view, Conversation talk) {
        return new RecordingDiagnosis(context, null, model, true, view, TIME_MS, BYTES, talk).bind(source);
    }

    /** REQ-062.3: a further run of the same conversation, with fresh limits and its own audit session. */
    RecordingDiagnosis followUp(View view) {
        RecordingDiagnosis next = new RecordingDiagnosis(context, source, model.next(), cloud, view, timeMs, requestBytes, talk);
        if (live != null) next.bind(live.followUp());
        next.previous = this;
        return next;
    }

    /** REQ-062.8: the live session of the conversation is gone, or its recording is; then nothing may be sent. */
    boolean sourceGone() {
        return live == null ? source == null || !source.isFile() : "session_changed".equals(live.followUp().gate());
    }

    private RecordingDiagnosis bind(LiveSource session) {
        live = session;
        liveFacts = talk.liveFacts;
        return this;
    }

    public static RecordingDiagnosis live(Context context, LiveSource source, RecordingModelClient model, boolean cloud, View view) {
        return live(context, source, model, cloud, view, TIME_MS, BYTES);
    }

    public static RecordingDiagnosis live(Context context, LiveSource source, RecordingModelClient model, boolean cloud, View view, long timeMs, int requestBytes) {
        if (source == null) throw new IllegalArgumentException("live source required");
        return new RecordingDiagnosis(context, null, model, cloud, view, timeMs, requestBytes).bind(source);
    }

    /** Starting is the user's consent to send the diagnostic facts to ChatGPT (#410); the audit records it. */
    public synchronized boolean start() {
        if (worker != null) return false;
        worker = new Thread(this::run, "recording-diagnosis");
        worker.start();
        return true;
    }

    /** False when the run has already decided its end, which then stays as it is. */
    public boolean cancel() { return stop("cancelled"); }

    private boolean stop(String status) {
        synchronized (talk) { // decides against a run's own end, and reports before anything else touches the conversation
            if (!stop.compareAndSet(null, status)) return !"finished".equals(stop.get());
            if (live != null) {
                live.stop(); // a flag and the core's cancel handle, no I/O
                if (notified.compareAndSet(false, true)) view.finished(status, "", new JSONArray());
            }
        }
        Thread running = worker;
        synchronized (this) {
            if (running != null && running != Thread.currentThread() && live == null)
                running.interrupt();
        }
        model.cancel();
        return true;
    }

    private void check() {
        String status = stop.get();
        if (status != null) throw failure(status);
        if (SystemClock.elapsedRealtime() >= deadline) {
            if (live != null) stop("timeout");
            throw failure("timeout");
        }
        if (live != null) {
            String gate = liveGate();
            if (gate != null) { stop(gate); throw failure(gate); }
        } else if (source == null || !source.isFile()) throw failure("recording_unavailable");
    }

    /** #416: once the diagnosis owns the session, another job running is a tool result ("busy"), not the end of the diagnosis. */
    private volatile boolean liveBegun;
    private String liveGate() {
        String gate = live.gate();
        return liveBegun && "busy".equals(gate) ? null : gate;
    }

    private void run() {
        AgentAuditSession audit = null;
        long core = 0;
        String outcome;
        try {
            if (previous != null) {
                if (previous.worker != null) previous.worker.join();
                previous = null;
            }
            check();
            if (!model.eligible()) throw failure("account_unavailable");
            if (live != null) {
                limitTime(SystemClock.elapsedRealtime() + timeMs);
                timer.scheduleAtFixedRate(() -> {
                    if (stop.get() != null) return;
                    String gate = liveGate();
                    if (gate != null) stop(gate);
                }, 0, 100, TimeUnit.MILLISECONDS);
                int session = open("Live-Sitzung prüfen", "", false);
                check();
                JSONObject metadata = live.begin(deadline);
                liveBegun = true;
                check();
                audit = AgentAuditSession.begin(context, new JSONObject()
                    .put("runtime_version", "live-diagnosis-v1")
                    .put("build_version", context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName)
                    .put("model_version", model.model()).put("knowledge_pin", metadata.optString("knowledge_pin", "unavailable"))
                    .put("vehicle_ref", JSONObject.NULL).put("configuration", new JSONObject().put("cloud", cloud).put("live", true))
                    .put("budgets", new JSONObject().put("requests", REQUESTS).put("proposals", PROPOSALS)
                        .put("deadline_ms", timeMs).put("request_bytes", requestBytes)));
                audit.observe(this::auditTiming);
                carryEvidence(audit);
                emit(session, Step.DONE, "Live-Sitzung bereit · Protokoll angelegt", "", false);
                outcome = diagnose(audit, null, null);
            } else {
            int recording = open("Aufnahme prüfen", source.getName(), false);
            String pin = talk.knowledgePin;
            if (talk.recording == null) {
                core = NativeCore.create((command, wait) -> { throw new IOException("No transport in recording diagnosis"); });
                pin = nativeCall(core, "catalog", "").getJSONObject("data").optString("knowledge_revision", "unavailable");
            }
            audit = AgentAuditSession.begin(context, new JSONObject()
                .put("runtime_version", "recording-diagnosis-v1")
                .put("build_version", context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName)
                .put("model_version", model.model()).put("knowledge_pin", pin).put("vehicle_ref", JSONObject.NULL)
                .put("configuration", new JSONObject().put("cloud", cloud).put("recording", source.getName()))
                .put("budgets", new JSONObject().put("requests", REQUESTS).put("proposals", PROPOSALS)
                    .put("deadline_ms", timeMs).put("request_bytes", requestBytes)));
            audit.observe(this::auditTiming);
            carryEvidence(audit);
            check();
            if (talk.recording == null) preflight(audit, core, pin);
            emit(recording, Step.DONE, "Aufnahme bereit · Protokoll angelegt", source.getName(), false);
            outcome = diagnose(audit, talk.recording, talk.reference);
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
        if (!concluded) report(audit, decide(audit, outcome));
    }

    /** The run ends now: from here on no message is taken and no cancellation changes the outcome. */
    private String decide(AgentAuditSession audit, String outcome) {
        synchronized (talk) {
            concluded = true;
            String stopped = stop.getAndSet("finished");
            if (!notified.get()) talk.closing = true;
            return stopped != null && (audit == null || !audit.failed()) ? stopped : outcome;
        }
    }

    /** End the audit without the conversation lock (the storage may stall), then keep a shown answer and report. */
    private void report(AgentAuditSession audit, String outcome) {
        // Clear cancellation interrupt before the final synchronous storage write.
        Thread.interrupted();
        if (audit != null) {
            try { audit.finish(outcome); }
            catch (IOException e) { outcome = "audit_failed"; }
        }
        synchronized (talk) {
            if ("completed".equals(outcome)) {
                try { talk.answer(finding); }
                catch (JSONException e) { outcome = "invalid_recording_or_response"; }
            }
            if (notified.compareAndSet(false, true))
                view.finished(outcome, "completed".equals(outcome) ? finding : "", live != null ? liveFacts.evidence : talk.facts == null ? new JSONArray() : talk.facts.evidence);
        }
    }

    /** REQ-045: a follow-up may cite earlier facts without a tool call, so its audit links their local evidence too. */
    private void carryEvidence(AgentAuditSession audit) throws IOException, JSONException {
        java.util.LinkedHashMap<String, JSONObject> references = new java.util.LinkedHashMap<>();
        if (live == null) {
            if (talk.reference != null) references.put("", talk.reference);
        } else for (int i = 0; i < liveFacts.evidence.length(); i++) {
            JSONObject capture = liveFacts.evidence.getJSONObject(i).getJSONObject("capture");
            references.put(capture.toString(), capture);
        }
        for (JSONObject reference : references.values())
            audit.append("conversation_evidence", new JSONObject().put("evidence_ref", reference), "turn1", null, null);
    }

    /** Read the fixed recording once; only a successful result enters the conversation. */
    private void preflight(AgentAuditSession audit, long core, String pin) throws Exception {
        if (!nativeCall(core, "assistant.recording.select", source.getPath()).optBoolean("ok")) throw failure("recording_unavailable");
        if (!nativeCall(core, "assistant.begin", "").optBoolean("ok")) throw failure("recording_unavailable");
        JSONObject[] inspected = new JSONObject[1];
        JSONObject reference = new JSONObject().put("recording_ref", source.getName());
        int step = open(toolTitle(TOOL, "{}"), "", true);
        try {
            audit.runTool("turn1", null, "preflight", TOOL, "{}", true, "recording_preflight", () -> {
                check();
                inspected[0] = nativeCall(core, "assistant.tool", "{\"tool\":\"recording_inspect\"}").getJSONObject("data");
                JSONObject result = inspected[0];
                if ("ok".equals(result.optString("outcome"))) {
                    talk.facts = RecordingDiagnosisFacts.from(result);
                    reference.put("source_sha256", result.getJSONObject("recording").getString("source_sha256"));
                    JSONArray locations = new JSONArray();
                    for (int i = 0; i < talk.facts.evidence.length(); i++) {
                        JSONObject evidence = talk.facts.evidence.getJSONObject(i);
                        locations.put(new JSONObject().put("number", evidence.getInt("number"))
                            .put("event_line", evidence.getInt("event_line"))
                            .put("offset_us", evidence.optLong("offset_us", -1) < 0 ? JSONObject.NULL : evidence.opt("offset_us"))
                            .put("recorded_at", evidence.has("recorded_at") ? evidence.opt("recorded_at") : JSONObject.NULL));
                    }
                    reference.put("evidence", locations);
                }
                return new AgentAuditSession.ToolResult(result, null, talk.facts == null ? null : reference);
            });
        } catch (IOException | RuntimeException e) {
            emit(step, Step.FAILED, toolTitle(TOOL, "{}") + " · fehlgeschlagen", "", true);
            throw e;
        }
        JSONObject raw = inspected[0];
        emit(step, "ok".equals(raw.optString("outcome")) ? Step.DONE : Step.FAILED,
            toolTitle(TOOL, "{}") + " · " + toolSummary(TOOL, raw), pretty(raw), true);
        if (!"ok".equals(raw.optString("outcome")))
            throw failure("knowledge_pin_mismatch".equals(raw.optString("reason")) ? "knowledge_pin_mismatch" : "recording_unavailable");
        talk.recording = raw;
        talk.reference = reference;
        talk.knowledgePin = pin;
    }

    private void limitTime(long until) {
        if (timeLimit != null) timeLimit.cancel(false);
        deadline = until;
        timeLimit = timer.schedule(() -> stop("timeout"), until - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS);
    }

    private String diagnose(AgentAuditSession audit, JSONObject raw, JSONObject reference) throws Exception {
        JSONObject sharing = live == null ? talk.facts.wire : liveFacts.wire();
        // attempt and proposals count against the limits and start anew with a delivered message; requested and proposed name audit entries
        int attempt = 0, proposals = 0, requested = 0, proposed = 0;
        boolean disclosed = false;
        int busyRounds = 0;
        for (;;) {
            java.util.List<Conversation.Message> messages;
            synchronized (talk) { // a cancellation cannot mark a line unsent and then see it marked sent again
                check();
                messages = talk.deliver();
                for (Conversation.Message message : messages) delivering(message);
            }
            // REQ-062.4: the request that carries a message is the first of the new limits; they start when it is dispatched
            // (a run's first request has fresh limits anyway)
            boolean renews = !messages.isEmpty() && requested > 0;
            if (!renews) {
                if (attempt == REQUESTS) return "request_limit";
                attempt++;
            }
            int number = renews ? 1 : attempt;
            if (live != null) sharing = liveFacts.wire();
            JSONObject request = request(talk.hasFacts, sharing);
            String requestTitle = "Anfrage " + number + " von " + REQUESTS + " an ChatGPT · " + kib(size(request));
            if (size(request) > requestBytes) {
                emit(open(requestTitle, "", false), Step.FAILED, requestTitle + " · größer als " + kib(requestBytes) + ", nicht gesendet", "", false);
                return "size_limit";
            }
            if (!disclosed) { // #410: the start tap is the consent; recorded once per diagnosis
                audit.disclosure(true);
                disclosed = true;
            }
            check();
            if (!renews) usedRequests = attempt;
            final int requestStep = open(requestTitle, pretty(request), true);
            final int[] textStep = {0};
            final StringBuilder streamed = new StringBuilder();
            final String approvedRequest = request.toString();
            final boolean approvedHasFacts = talk.hasFacts;
            if (deadline == Long.MAX_VALUE) limitTime(SystemClock.elapsedRealtime() + timeMs); // recording: from the first request
            String requestId = "request" + ++requested;
            final long until = renews ? SystemClock.elapsedRealtime() + timeMs : deadline;
            Reply reply = new Reply();
            AtomicReference<String> failure = new AtomicReference<>();
            try {
                audit.runStreamingModelRequest(request, "turn1", requestId, (json, sent) -> {
                    try {
                        check();
                        model.stream(json, until, () -> {
                            check();
                            if (live != null && !liveRequestStillCurrent(approvedRequest, approvedHasFacts))
                                throw failure("evidence_changed");
                        }, () -> {
                            if (renews) startAnew(requestStep, requestTitle, pretty(request)); // before anything that can block
                            long response = deadline;
                            sent.run();
                            if (renews) renewBudget();
                            return response;
                        }, event -> {
                            try {
                                String type = event.optString("type");
                                audit.recordModelEvent(requestId, type.endsWith(".delta") ? "response_delta" : "response_item", event);
                                check();
                                reply.receive(event);
                                if ("response.output_text.delta".equals(type)) { // #413: the answer appears while it is written
                                    streamed.append(event.optString("delta"));
                                    if (textStep[0] == 0) textStep[0] = open("ChatGPT schreibt …", streamed.toString(), false);
                                    else emit(textStep[0], Step.RUNNING, "ChatGPT schreibt …", streamed.toString(), false);
                                }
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
                emit(requestStep, Step.FAILED, requestTitle + " · " + (failure.get() == null ? "Protokoll fehlgeschlagen" : failure.get()), pretty(request), true);
                if (textStep[0] != 0) emit(textStep[0], Step.FAILED, "ChatGPT · Antwort unvollständig", streamed.toString(), false);
                if (failure.get() == null || audit.failed()) throw e;
                return failure.get();
            }
            talk.delivered();
            if (renews) {
                attempt = 1;
                proposals = busyRounds = 0;
            }
            emit(requestStep, Step.DONE, requestTitle + " · Antwort erhalten", pretty(request), true);
            JSONArray output = reply.response.optJSONArray("output");
            if (output == null) return "incomplete";
            boolean called = false;
            int calls = 0, busyCalls = 0;
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < output.length(); i++) {
                JSONObject item = output.optJSONObject(i);
                JSONArray parts = item == null || !"message".equals(item.optString("type")) ? null : item.optJSONArray("content");
                for (int j = 0; parts != null && j < parts.length(); j++) {
                    JSONObject part = parts.optJSONObject(j);
                    if (part != null && "output_text".equals(part.optString("type"))) text.append(part.optString("text"));
                }
            }
            String answered = text.length() > 0 ? text.toString() : streamed.toString();
            if (textStep[0] != 0) emit(textStep[0], Step.DONE, "ChatGPT", answered, false);
            else if (!answered.isEmpty()) emit(open("ChatGPT", answered, false), Step.DONE, "ChatGPT", answered, false);
            text.setLength(0);
            for (int i = 0; i < output.length(); i++) {
                check();
                JSONObject item = output.getJSONObject(i);
                if ("function_call".equals(item.optString("type"))) {
                    if (proposals == PROPOSALS) {
                        String title = toolTitle(item.optString("name"), item.optString("arguments"));
                        emit(open(title, "", false), Step.FAILED, title + " · Werkzeuglimit (" + PROPOSALS + ") erreicht, nicht ausgeführt", "", false);
                        return "tool_limit";
                    }
                    proposals++;
                    proposed++;
                    usedTools = proposals;
                    String name = item.optString("name"), args = item.optString("arguments");
                    String namespace = item.optString("namespace");
                    boolean allowed = live == null
                        ? "recording".equals(namespace) && TOOL.equals(name)
                            && item.opt("arguments") instanceof String && EMPTY_OBJECT.matcher(args).matches()
                        : "live".equals(namespace) && item.opt("arguments") instanceof String && validLiveCall(name, args);
                    final AgentAuditSession.ToolResult[] result = new AgentAuditSession.ToolResult[1];
                    final AtomicReference<String> toolFailure = new AtomicReference<>();
                    final int toolStep = open(toolTitle(name, args), "Argumente: " + args, true);
                    final int factsBefore = live == null ? 0 : liveFacts.factCount(), outcomesBefore = live == null ? 0 : liveFacts.outcomeCount();
                    try {
                        audit.runTool("turn1", requestId, "proposal" + proposed, name, args, allowed,
                            allowed ? (live == null ? "recording_only" : "live_read_only") : "tool_refused", () -> {
                                try {
                                    check();
                                    if (live == null) return new AgentAuditSession.ToolResult(raw, null, reference);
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
                                    if ("signal_record".equals(name)) {
                                        JSONObject asked = recordRequest(args);
                                        if (asked.has("outcome")) {
                                            result[0] = new AgentAuditSession.ToolResult(asked, null, null);
                                            return result[0];
                                        }
                                        nativeArgs = asked.toString();
                                        String running = toolTitle(name, args) + " · " + asked.getJSONArray("signals").length() + " Signale · ";
                                        result[0] = live.tool(name, nativeArgs, (seconds, total) -> emit(toolStep, Step.RUNNING,
                                            running + clock(seconds) + " von " + clock(total), "Argumente: " + args, true));
                                        return result[0];
                                    }
                                    result[0] = live.tool(name, nativeArgs, (seconds, total) -> { });
                                    return result[0];
                                } catch (AgentAuditSession.ModelFailure e) {
                                    toolFailure.set(e.outcome);
                                    throw e;
                                }
                            });
                    } catch (IOException e) {
                        if (live != null && "busy".equals(toolFailure.get()) && !audit.failed()) {
                            // #416: another job holds the adapter; the model learns it and may wait or read later
                            result[0] = busyResult(name);
                        } else {
                            emit(toolStep, Step.FAILED, toolTitle(name, args) + " · " + (toolFailure.get() == null ? "fehlgeschlagen" : toolFailure.get()), "Argumente: " + args, true);
                            if (toolFailure.get() != null && !audit.failed()) throw failure(toolFailure.get());
                            throw e;
                        }
                    }
                    if (!allowed) {
                        emit(toolStep, Step.FAILED, toolTitle(name, args) + " · abgelehnt, nicht erlaubt", "Argumente: " + args, true);
                        return "tool_refused";
                    }
                    if (live != null) {
                        JSONObject interrupted = result[0].local.optJSONObject("interrupted");
                        if (interrupted != null && "busy".equals(interrupted.optString("status"))) result[0] = busyResult(name);
                    }
                    JSONObject produced = live == null ? raw : result[0].local;
                    emit(toolStep, "ok".equals(produced.optString("outcome")) ? Step.DONE : Step.FAILED,
                        toolTitle(name, args) + " · " + toolSummary(name, produced), "Argumente: " + args + "\n\n" + pretty(produced), true);
                    check();
                    if (live != null) {
                        JSONObject interrupted = result[0].local.optJSONObject("interrupted");
                        if (interrupted != null) {
                            String status = interrupted.optString("status");
                            if (!java.util.Arrays.asList("cancelled", "timeout", "session_changed", "capture_unavailable", "busy").contains(status))
                                status = "capture_unavailable";
                            throw failure(status);
                        }
                        liveFacts.add(name, result[0]);
                    }
                    // A refused call is visible as a typed outcome in sharing, not as echoed arguments (REQ-062.5).
                    if (!"refused".equals(produced.optString("outcome"))) {
                        String callId = item.optString("call_id");
                        if (!CALL_ID.matcher(callId).matches()) callId = "call" + ++talk.assignedCallIds;
                        talk.history.put(new JSONObject().put("type", "function_call").put("call_id", callId).put("namespace", namespace)
                            .put("name", name).put("arguments", args));
                        talk.history.put(new JSONObject().put("type", "function_call_output").put("call_id", callId)
                            .put("output", (live == null ? talk.facts.wire : liveFacts.result(name, factsBefore, outcomesBefore)).toString()));
                    }
                    called = true;
                    calls++;
                    if (live != null && "busy".equals(result[0].local.optString("outcome"))) busyCalls++;
                } else if ("message".equals(item.optString("type"))) {
                    JSONArray parts = item.optJSONArray("content");
                    for (int j = 0; parts != null && j < parts.length(); j++) {
                        JSONObject part = parts.getJSONObject(j);
                        if ("output_text".equals(part.optString("type"))) text.append(part.optString("text"));
                    }
                }
            }
            if (!called) {
                String ending = null;
                synchronized (talk) { // no message and no cancellation between this look and what follows from it
                    check();
                    if (!talk.hasFacts || text.length() == 0) return "incomplete";
                    finding = formatFinding(text.toString(), sharing);
                    if (finding.isEmpty()) return "incomplete";
                    if (talk.waiting()) {
                        talk.answer(finding); // REQ-062.2: shown now; the waiting messages follow in a further request
                        emit(open("Antwort", "", false), Step.DONE, "Antwort", "KI-Einschätzung · keine Messung\n" + finding, false);
                    } else ending = decide(audit, "completed");
                }
                if (ending == null) continue;
                if (live != null) live.close(); // the session is free once the outcome is reported
                report(audit, ending);
                return ending;
            }
            talk.hasFacts = true;
            if (calls > 0 && busyCalls == calls) {
                // #416: every call met another job; wait for the adapter instead of spending requests, and give up after a few rounds
                if (++busyRounds >= BUSY_ROUNDS) return "busy";
                waitWhileBusy();
            } else busyRounds = 0;
        }
    }

    /** REQ-062.4: at the dispatch of a follow-up request the time limit and the counters start anew and are shown. */
    private void startAnew(int requestStep, String title, String detail) {
        long until = SystemClock.elapsedRealtime() + timeMs;
        limitTime(until);
        if (live != null) live.extend(until);
        usedRequests = 1;
        usedTools = 0;
        emit(requestStep, Step.RUNNING, title, detail, true);
    }

    /** REQ-062.4: the live budget of the core starts anew too. */
    private void renewBudget() {
        if (live == null) return;
        try { live.renew(); }
        catch (AgentAuditSession.ModelFailure e) { throw e; }
        catch (Exception e) { throw failure("capture_unavailable"); }
    }

    /** The waiting line of a message becomes a sent one; {@link AgentRun} marks it again when no reply arrives. */
    private void delivering(Conversation.Message message) {
        long end = deadline, left = end == Long.MAX_VALUE ? -1 : Math.max(0, end - SystemClock.elapsedRealtime());
        view.step(new Step(message.id, message.at, -1, "Du: " + message.text, "", Step.DONE, false, usedRequests, usedTools, left));
    }

    private JSONObject request(boolean hasFacts, JSONObject sharing) throws JSONException {
        if (live != null) return liveRequest(hasFacts, sharing);
        JSONArray input = conversation(hasFacts, sharing);
        JSONObject toolSchema = new JSONObject().put("type", "object").put("properties", new JSONObject())
            .put("required", new JSONArray()).put("additionalProperties", false);
        JSONObject tool = new JSONObject().put("type", "function").put("name", TOOL).put("strict", true)
            .put("description", "Inspect the fixed saved recording, without any vehicle connection.").put("parameters", toolSchema);
        JSONObject namespace = new JSONObject().put("type", "namespace").put("name", "recording")
            .put("description", "Read the selected saved recording.").put("tools", new JSONArray().put(tool));
        return new JSONObject().put("model", model.model()).put("store", false).put("stream", true)
            .put("parallel_tool_calls", true).put("tool_choice", hasFacts ? "auto" : "required")
            .put("tools", new JSONArray().put(namespace)).put("input", input)
            .put("instructions", "Antworte auf Deutsch. Rufe recording_inspect einmal auf, wenn noch keine Aufnahmefakten vorliegen; frühere Aufrufe und ihre Ergebnisse stehen im Verlauf. Verwende nur diese Fakten. Antworte danach mit einem JSON-Objekt mit findings, uncertainty und missing_evidence (Text) und evidence (Liste referenzierter Belegnummern). Unterscheide Messung und Schlussfolgerung. Unbekannte Werte sind keine Nullmessung und kein Beweis für einen gesunden Zustand. Kennzeichne alte Werte. Erfinde keine Messungen oder Belegnummern.");
    }

    /**
     * The fixed task, then the conversation in order (validated calls with their closed results, shown answers, delivered
     * messages), then the current facts with their freshness. Other provider text, reasoning and invalid arguments never
     * enter a later request (REQ-050.14, REQ-062.5).
     */
    private JSONArray conversation(boolean hasFacts, JSONObject sharing) throws JSONException {
        JSONArray input = new JSONArray().put(new JSONObject().put("role", "user").put("content", QUESTION));
        talk.appendTo(input);
        if (hasFacts) input.put(new JSONObject().put("role", "user").put("content", sharing.toString()));
        return input;
    }

    private boolean validLiveCall(String name, String args) {
        if ("vehicle_info".equals(name) || "signal_list".equals(name) || "dtc_scan".equals(name))
            return EMPTY_OBJECT.matcher(args).matches();
        if ("signal_record".equals(name)) return LIVE_RECORD_ARGS.matcher(args).matches();
        if (!"signal_read".equals(name)) return false;
        return LIVE_READ_ARGS.matcher(args).matches();
    }

    /** REQ-061.3/.6: the request for the core with its own ids and the limited duration, or the typed answer why nothing is recorded. */
    private JSONObject recordRequest(String args) throws JSONException {
        JSONObject asked = new JSONObject(args), refused = new JSONObject().put("tool", "signal_record").put("outcome", "refused");
        JSONArray ids = new JSONArray(), aliases = asked.getJSONArray("signals");
        if (aliases.length() < 1 || aliases.length() > 8) return refused.put("reason", "malformed_arguments");
        for (int i = 0; i < aliases.length(); i++) {
            String id = liveFacts.ids.get(aliases.getString(i));
            if (id == null) return refused.put("reason", "unknown_signal");
            ids.put(id);
        }
        long seconds = Math.max(RECORD_MIN_S, Math.min(RECORD_MAX_S, asked.getLong("seconds")));
        return new JSONObject().put("signals", ids).put("seconds", seconds);
    }

    private boolean liveRequestStillCurrent(String approved, boolean hasFacts) {
        try {
            return approved.equals(request(hasFacts, liveFacts.wire()).toString());
        } catch (JSONException e) {
            return false;
        }
    }

    private JSONObject liveRequest(boolean hasFacts, JSONObject sharing) throws JSONException {
        JSONArray tools = new JSONArray();
        for (String name : new String[]{"vehicle_info", "signal_list", "signal_read", "signal_record", "dtc_scan"}) {
            boolean read = "signal_read".equals(name);
            JSONObject properties = new JSONObject();
            JSONArray required = new JSONArray();
            if (read) {
                properties.put("signal", new JSONObject().put("type", "string").put("description", "Opaque id from signal_list"));
                required.put("signal");
            }
            boolean record = "signal_record".equals(name);
            if (record) {
                properties.put("signals", new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string"))
                    .put("description", "1 to 8 different opaque ids from signal_list"));
                properties.put("seconds", new JSONObject().put("type", "integer").put("description", "Duration, 10 to 600 seconds"));
                required.put("signals").put("seconds");
            }
            tools.put(new JSONObject().put("type", "function").put("name", name).put("strict", true)
                .put("description", record
                    ? "Record chosen signals of the current session for a while and return one summary per signal (min, max, mean, first, last, trend). Blocks until the time is over."
                    : "Read only current session semantic information.")
                .put("parameters", new JSONObject().put("type", "object").put("properties", properties)
                    .put("required", required).put("additionalProperties", false)));
        }
        JSONArray input = conversation(hasFacts, sharing);
        return new JSONObject().put("model", model.model()).put("store", false).put("stream", true)
            .put("parallel_tool_calls", true).put("tool_choice", hasFacts ? "auto" : "required")
            .put("tools", new JSONArray().put(new JSONObject().put("type", "namespace").put("name", "live")
                .put("description", "Read the current session without mutation.").put("tools", tools)))
            .put("input", input).put("instructions", "Antworte auf Deutsch. Du arbeitest in mehreren Schritten; deine früheren Aufrufe und ihre Ergebnisse stehen im Verlauf, rufe ein Werkzeug nicht erneut auf, dessen Ergebnis schon vorliegt. Üblich: vehicle_info und signal_list je einmal, dann gezielt mehrere signal_read in einer Antwort, dann dtc_scan einmal. Wenn ein Verlauf nötig ist (Warmlauf, Autobahn, Leerlauf), zeichne mit signal_record bis zu 8 Signale für eine selbst gewählte Dauer von 10 bis 600 Sekunden auf; du bekommst je Signal eine Zusammenfassung, Sekundenangaben zählen ab Aufnahmestart. Liefert ein Werkzeug busy, war der Adapter belegt; lies später erneut. Nutze nur die Fakten aus dem Verlauf; ob ein Wert aktuell ist, sagt die letzte Faktenmeldung (freshness). Gib zum Schluss ein JSON-Objekt mit findings, uncertainty und missing_evidence (Text) und evidence (Liste der Belegnummern) zurück. Unterscheide Messung und Schlussfolgerung; unbekannte oder alte Werte beweisen keinen gesunden Zustand. Erfinde keine Belege.");
    }

    private static String formatFinding(String text, JSONObject shared) {
        try {
            JSONObject result = new JSONObject(text);
            // getString would turn an object into text and carry it into later requests (REQ-050.14)
            Object first = result.get("findings"), second = result.get("uncertainty"), third = result.get("missing_evidence");
            if (!(first instanceof String && second instanceof String && third instanceof String)) return "";
            String findings = ((String) first).trim(), uncertainty = ((String) second).trim(), missing = ((String) third).trim();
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

    // ------------------------------------------------------------------ #413 visible activity

    private long elapsed() { return talk.elapsed(); }

    private int open(String title, String detail, boolean expandable) {
        int id = talk.stepIds.incrementAndGet();
        stepStarts.put(id, elapsed());
        emit(id, Step.RUNNING, title, detail, expandable);
        return id;
    }

    /** Display only: a failing view never changes the diagnosis outcome or the audit. */
    private void emit(int id, String state, String title, String detail, boolean expandable) {
        long begun = stepStarts.getOrDefault(id, elapsed());
        String shown = detail.length() > DETAIL_LIMIT ? detail.substring(0, DETAIL_LIMIT) + "\n… gekürzt" : detail;
        long end = deadline, left = end == Long.MAX_VALUE ? -1 : Math.max(0, end - SystemClock.elapsedRealtime());
        try {
            view.step(new Step(id, begun, Step.RUNNING.equals(state) ? -1 : elapsed() - begun, title, shown, state, expandable, usedRequests, usedTools, left));
        } catch (RuntimeException ignored) { /* the activity list is not part of the diagnosis */ }
    }

    /** A slow audit write costs diagnosis time; it is shown instead of looking like a silent model. */
    private void auditTiming(String type, long millis) {
        if (millis < SLOW_AUDIT_MS) return;
        String title = "Protokoll schreiben dauerte " + seconds(millis) + " · " + type;
        emit(open(title, "", false), Step.WARNING, title,
            "Das lokale Diagnoseprotokoll wird vor jedem Schritt dauerhaft gespeichert. Ein langsamer Protokollordner verbraucht Zeit der Diagnose.", false);
    }

    static String toolTitle(String name, String args) {
        switch (name) {
            case "vehicle_info": return "Fahrzeuginfos lesen";
            case "signal_list": return "Signalliste lesen";
            case "dtc_scan": return "Fehlerspeicher lesen";
            case "signal_record": return "Signale aufzeichnen";
            case TOOL: return "Aufnahme auslesen";
            case "signal_read":
                java.util.regex.Matcher read = LIVE_READ_ARGS.matcher(args);
                return read.matches() ? "Signal lesen · " + read.group(1) : "Signal lesen";
            default: return "Werkzeug " + name;
        }
    }

    /** One line saying what a tool produced; the full result is in the expandable detail. */
    static String toolSummary(String name, JSONObject local) {
        String outcome = local.optString("outcome");
        if (!"ok".equals(outcome)) {
            String reason = local.optString("reason");
            return "nicht verfügbar (" + (outcome.isEmpty() ? "unbekannt" : outcome) + (reason.isEmpty() ? "" : ", " + reason) + ")";
        }
        switch (name) {
            case "vehicle_info": {
                JSONObject advertised = local.optJSONObject("advertised_standard_signals");
                return advertised != null && advertised.opt("value") instanceof Number
                    ? advertised.optInt("value") + " Standardsignale gemeldet" : "gelesen";
            }
            case "signal_list": {
                JSONArray signals = local.optJSONArray("signals");
                return (signals == null ? 0 : signals.length()) + " Signale verfügbar";
            }
            case "signal_read": {
                JSONObject signal = local.optJSONObject("signal");
                String semantic = signal == null ? "Signal" : signal.optString("semantic", "Signal");
                Object value = local.opt("value");
                return value instanceof Number ? semantic + " = " + value + " " + local.optString("unit") : semantic + " ohne Wert";
            }
            case "signal_record": {
                JSONArray signals = local.optJSONArray("signals");
                int samples = 0;
                for (int i = 0; signals != null && i < signals.length(); i++) samples += signals.optJSONObject(i).optInt("samples");
                return (signals == null ? 0 : signals.length()) + " Signale · " + clock(local.optLong("seconds")) + " · " + samples + " Messwerte";
            }
            case "dtc_scan": {
                int codes = 0;
                for (String category : new String[]{"stored", "pending"}) {
                    JSONObject section = local.optJSONObject(category);
                    JSONArray observations = section == null ? null : section.optJSONArray("observations");
                    for (int i = 0; observations != null && i < observations.length(); i++) {
                        JSONObject observation = observations.optJSONObject(i);
                        JSONArray found = observation == null ? null : observation.optJSONArray("codes");
                        codes += found == null ? 0 : found.length();
                    }
                }
                return codes == 0 ? "keine Fehlercodes" : codes + " Fehlercodes";
            }
            case TOOL: return "Aufnahme gelesen";
            default: return "fertig";
        }
    }

    private static String pretty(JSONObject json) {
        try { return json.toString(2); } catch (JSONException e) { return json.toString(); }
    }
    private static String kib(int bytes) { return bytes < 1024 ? bytes + " B" : String.format(java.util.Locale.GERMANY, "%.1f KiB", bytes / 1024.0); }
    private static String clock(long seconds) { return seconds / 60 + ":" + String.format(java.util.Locale.ROOT, "%02d", seconds % 60) + " min"; }
    private static String seconds(long millis) { return String.format(java.util.Locale.GERMANY, "%.1f s", millis / 1000.0); }

    /** #416: responses whose every call met another job before the diagnosis ends with "busy", and the wait between them. */
    private static final int BUSY_ROUNDS = 3;
    private static final long BUSY_WAIT_MS = 10_000;

    private static AgentAuditSession.ToolResult busyResult(String tool) throws JSONException {
        return new AgentAuditSession.ToolResult(new JSONObject().put("tool", tool).put("outcome", "busy"), null, null);
    }

    /** Wait, at most {@link #BUSY_WAIT_MS}, until no other job holds the adapter; cancellation and deadline still apply. */
    private void waitWhileBusy() throws InterruptedException {
        long until = SystemClock.elapsedRealtime() + BUSY_WAIT_MS;
        while ("busy".equals(live.gate()) && SystemClock.elapsedRealtime() < until) {
            check();
            Thread.sleep(200);
        }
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
