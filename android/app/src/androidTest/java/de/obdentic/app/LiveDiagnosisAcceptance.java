package de.obdentic.app;

import android.app.Instrumentation;
import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Synthetic link, real ObdService owner/JNI, scripted model, real local JSONL audit. */
final class LiveDiagnosisAcceptance {
    private static final long DEFAULT_MS = 60_000;
    private static final int DEFAULT_BYTES = 128 * 1024;
    private interface Script { void send(JSONObject request, int attempt, Consumer<JSONObject> events) throws Exception; }
    private interface Ready { boolean get() throws Exception; }

    private static final class Model implements RecordingModelClient {
        final ArrayList<String> requests = new ArrayList<>();
        final Script script;
        Model(Script script) { this.script = script; }
        @Override public String model() { return "synthetic-live-diagnosis"; }
        @Override public boolean eligible() { return true; }
        @Override public void cancel() {}
        @Override public void stream(String json, long deadline, Runnable beforeSend, Runnable dispatched, Consumer<JSONObject> events) {
            beforeSend.run();
            requests.add(json);
            dispatched.run();
            try { script.send(new JSONObject(json), requests.size(), events); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new AssertionError(e); }
        }
    }

    private static final class Result implements RecordingDiagnosis.View {
        final CountDownLatch finished = new CountDownLatch(1), previewed = new CountDownLatch(1);
        final CountDownLatch holdPreview;
        final List<String> previews = Collections.synchronizedList(new ArrayList<>());
        final List<String> progress = Collections.synchronizedList(new ArrayList<>());
        String outcome, finding;
        JSONArray evidence;
        Result() { this(false); }
        Result(boolean hold) { holdPreview = hold ? new CountDownLatch(1) : null; }
        @Override public void progress(String text) { progress.add(text); }
        @Override public boolean approve(String exact) throws InterruptedException {
            previews.add(exact);
            previewed.countDown();
            if (holdPreview != null) holdPreview.await();
            return true;
        }
        @Override public Set<Integer> reduce(JSONArray evidence) { return null; }
        @Override public void finished(String outcome, String finding, JSONArray evidence) {
            this.outcome = outcome; this.finding = finding; this.evidence = evidence;
            finished.countDown();
        }
        void expect(String expected) throws InterruptedException {
            // A phone writes the local audit slower than the emulator; the diagnosis itself stops at 60 s.
            require(finished.await(70, TimeUnit.SECONDS), "no terminal status: " + expected);
            require(expected.equals(outcome), "expected " + expected + ", got " + outcome);
        }
    }

    static void run(Instrumentation inst, RecordingDiagnosisAcceptance.AuditLog audit) throws Exception {
        Context context = inst.getTargetContext();
        ObdService service = ObdService.current;
        ObdService.Connector connector = service.connector;
        VehicleStore vehicles = service.vehicles;
        Boolean permission = service.permissionOverride, bluetooth = service.bluetoothOverride;
        boolean autoRecord = ObdService.autoRecordEnabled(context);
        try {
            service.permissionOverride = service.bluetoothOverride = true;
            service.vehicles = new VehicleStore(new File(context.getCacheDir(), "live-diagnosis-" + System.nanoTime() + ".json"));
            service.setAutoRecord(true);
            SharedFixtureLink link = connect(inst, service, (Integer) null);
            gates(context, service, link);
            await(() -> service.liveDiagnosisSource().gate() == null, "stationary sample");
            ui(inst, link);
            normal(context, service, link, audit);
            rejectsAmbiguousArguments(context, service, link);
            limits(context, service, link);
            busy(context, service, link);
            stopDuringRead(context, service, link, audit, false);
            stopDuringRead(context, service, link, audit, true);
            providerFailures(context, service, link, audit);
            reconnect(inst, service, context, link);
        } finally {
            service.disconnect();
            service.connector = connector; service.vehicles = vehicles;
            service.permissionOverride = permission; service.bluetoothOverride = bluetooth;
            service.setAutoRecord(autoRecord); service.setDemo();
        }
    }

    private static SharedFixtureLink connect(Instrumentation inst, ObdService service, Integer speed) throws Exception {
        service.disconnect();
        SharedFixtureLink link = new SharedFixtureLink(inst.getContext(), service, true);
        link.speed = speed;
        service.connector = ignored -> link;
        service.connect("AA:BB:CC:00:00:28");
        await(() -> "ready".equals(service.snapshot().optString("phase")) && !service.snapshot().optBoolean("busy"), "session ready");
        service.setSignals(new JSONArray().put("vehicle.speed"));
        if (speed != null && speed == 0) await(() -> service.liveDiagnosisSource().gate() == null, "zero speed");
        return link;
    }

    // REQ-051.1/.4: no prompt for unknown speed; measured zero exposes the actual typed live composer.
    private static void ui(Instrumentation inst, SharedFixtureLink link) throws Exception {
        inst.runOnMainSync(() -> {
            MainActivity activity = MainActivity.resumed;
            require(activity != null, "resumed workbench");
            android.view.View root = activity.getWindow().getDecorView();
            android.view.View tab = findText(root, "Diagnose", true);
            require(tab != null && tab.performClick(), "open Diagnose tab");
            android.view.View launch = findText(root, "Live-Diagnose öffnen", true);
            require(launch != null && launch.performClick(), "open live diagnosis");
        });
        java.lang.reflect.Field composer = MainActivity.class.getDeclaredField("recordingDiagnosis");
        composer.setAccessible(true);
        java.util.concurrent.atomic.AtomicReference<android.app.AlertDialog> displayed = new java.util.concurrent.atomic.AtomicReference<>();
        await(() -> {
            inst.runOnMainSync(() -> {
                try {
                    Object controller = composer.get(MainActivity.resumed);
                    if (controller == null) return;
                    java.lang.reflect.Field window = controller.getClass().getDeclaredField("dialog");
                    window.setAccessible(true);
                    android.app.AlertDialog dialog = (android.app.AlertDialog) window.get(controller);
                    if (dialog.isShowing() && findText(dialog.getWindow().getDecorView(), "Quelle: aktuelle Live-Verbindung", false) != null) displayed.set(dialog);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            });
            return displayed.get() != null;
        }, "live dialog with source label");
        android.app.AlertDialog dialog = displayed.get();
        inst.runOnMainSync(() -> require(findText(dialog.getWindow().getDecorView(), RecordingDiagnosis.QUESTION, false) != null, "typed question shown"));
        link.speed = 22;
        await(() -> {
            java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();
            inst.runOnMainSync(() -> stopped.set(findText(dialog.getWindow().getDecorView(),
                "Diagnose gestoppt · aktuelle Messung von 0 km/h erforderlich", false) != null
                && dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).getVisibility() == android.view.View.GONE));
            return stopped.get();
        }, "composer stopped when moving and offers no start prompt");
        inst.runOnMainSync(() -> dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick());
        link.speed = 0;
        await(() -> ObdService.current.liveDiagnosisSource().gate() == null, "stationary after composer stop");
    }

    private static android.view.View findText(android.view.View view, String text, boolean clickable) {
        if (!view.isShown()) return null;
        if (view instanceof android.widget.TextView && (!clickable || view.isClickable())) {
            android.widget.TextView label = (android.widget.TextView) view;
            if (text.contentEquals(label.getText()) || (label.getHint() != null && text.contentEquals(label.getHint()))) return view;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                android.view.View match = findText(group.getChildAt(i), text, clickable);
                if (match != null) return match;
            }
        }
        return null;
    }

    // REQ-051.4: missing speed denies diagnosis; movement during consent sends nothing and never resumes.
    private static void gates(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        require("stationary_required".equals(service.liveDiagnosisSource().gate()), "unknown speed is not stationary");
        link.speed = 0;
        await(() -> service.liveDiagnosisSource().gate() == null, "initial speed observation");
        Result view = new Result(true);
        Model model = never();
        start(context, service, model, view, true, DEFAULT_MS, DEFAULT_BYTES);
        require(view.previewed.await(5, TimeUnit.SECONDS), "initial cloud preview");
        link.speed = 16;
        try { view.expect("stationary_required"); }
        finally { view.holdPreview.countDown(); }
        require(model.requests.isEmpty(), "no model send after motion");
        link.speed = 0;
        await(() -> service.liveDiagnosisSource().gate() == null, "speed recovered after refusal");
        service.setSignals(new JSONArray());
        await(() -> "stationary_required".equals(service.liveDiagnosisSource().gate()), "zero observation becomes stale");
        int samples = count(link, "010D");
        Result stale = new Result();
        start(context, service, never(), stale, true, DEFAULT_MS, DEFAULT_BYTES);
        stale.expect("stationary_required");
        require(count(link, "010D") == samples, "diagnosis does not probe for a fresh speed sample");
        service.setSignals(new JSONArray().put("vehicle.speed"));
        await(() -> service.liveDiagnosisSource().gate() == null, "normal polling restores a fresh sample");
    }

    // REQ-051.1/.2/.6: list, read one supported signal, preserve an unavailable result, cite actual local capture.
    private static void normal(Context context, ObdService service, SharedFixtureLink link,
                               RecordingDiagnosisAcceptance.AuditLog audit) throws Exception {
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else if (attempt == 2) complete(events, read(signalId(request, "engine.maf")), read("signal999"));
            else {
                JSONArray facts = projection(request).getJSONArray("facts");
                int maf = 0;
                for (int i = 0; i < facts.length(); i++) {
                    JSONObject f = facts.getJSONObject(i);
                    if ("engine.maf".equals(f.optString("semantic")) && f.optDouble("value") == 10) maf = f.getInt("number");
                }
                require(maf > 0, "MAF must be decoded from the adapter");
                require(!request.toString().contains("7E8") && !request.toString().contains("recording_ref"), "no responder or capture reference on the wire");
                complete(events, message(new JSONObject().put("findings", "MAF 10 g/s").put("uncertainty", "Ursache unbekannt").put("missing_evidence", "EGR nicht belegt").put("evidence", new JSONArray().put(maf)).toString()));
            }
        });
        Result view = new Result();
        int before = count(link, "0110");
        start(context, service, model, view, true, DEFAULT_MS, DEFAULT_BYTES);
        view.expect("completed");
        require(count(link, "0110") == before + 1, "only one MAF read, no forced EGR read");
        require(view.finding.contains("Ursache unbekannt") && view.finding.contains("EGR nicht belegt"), "uncertainty and missing evidence visible");
        require(view.previews.equals(model.requests) && model.requests.size() == 3, "every exact dispatched payload approved");
        JSONArray transcript = audit.read("completed");
        require(events(transcript, "request_dispatched").size() == 3, "every actual send audited");
        require(transcript.toString().contains("unknown_signal"), "typed missing signal remains in local audit");
        require(view.evidence.length() > 0 && !view.progress.isEmpty(), "live evidence and progress exposed");
        for (int i = 0; i < view.evidence.length(); i++) {
            JSONObject evidence = view.evidence.getJSONObject(i).getJSONObject("capture");
            try (RandomAccessFile capture = new RandomAccessFile(new File(context.getFilesDir(), "recordings/" + evidence.getString("recording_ref")), "r")) {
                capture.seek(evidence.getLong("offset"));
                JSONObject row = new JSONObject(new String(capture.readLine().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
                require("assistant.tool".equals(row.optString("action")), "exact evidence points to the live tool capture event");
            }
        }
    }

    // REQ-051.2/.6: malformed provider JSON cannot be normalized into a permitted adapter request.
    private static void rejectsAmbiguousArguments(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else {
                String alias = signalId(request, "engine.maf");
                complete(events, call("signal_read", "{\"signal\":\"signal999\",\"signal\":\"" + alias + "\"}"));
            }
        });
        Result view = new Result();
        int before = count(link, "0110");
        start(context, service, model, view, false, DEFAULT_MS, DEFAULT_BYTES);
        view.expect("tool_refused");
        require(count(link, "0110") == before && model.requests.size() == 2, "duplicate signal properties produce no vehicle read");

        int scans = count(link, "03");
        Model malformed = new Model((request, attempt, events) -> complete(events, call("dtc_scan", "{}\f")));
        Result noScan = new Result();
        start(context, service, malformed, noScan, false, DEFAULT_MS, DEFAULT_BYTES);
        noScan.expect("tool_refused");
        require(count(link, "03") == scans, "non-JSON whitespace does not admit a DTC scan");
    }

    // REQ-051.2: reject oversized preview and stop after four requests or twelve proposals, whichever comes first.
    private static void limits(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        Model small = never();
        Result size = new Result();
        start(context, service, small, size, true, DEFAULT_MS, 128);
        size.expect("size_limit");
        require(small.requests.isEmpty() && size.previews.isEmpty(), "over-budget request neither sent nor previewed");
        Model repeated = new Model((request, attempt, events) -> complete(events, call("signal_list", "{}")));
        Result attempts = new Result();
        start(context, service, repeated, attempts, false, DEFAULT_MS, DEFAULT_BYTES);
        attempts.expect("request_limit");
        require(repeated.requests.size() == 4, "request cap");
        Model flood = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else {
                String id = signalId(request, "engine.maf");
                JSONObject[] proposals = new JSONObject[12];
                for (int i = 0; i < proposals.length; i++) proposals[i] = read(id);
                complete(events, proposals);
            }
        });
        int before = count(link, "0110");
        Result proposals = new Result();
        start(context, service, flood, proposals, false, DEFAULT_MS, DEFAULT_BYTES);
        proposals.expect("tool_limit");
        require(flood.requests.size() == 2 && count(link, "0110") == before + 11, "no thirteenth diagnostic proposal executed");
    }

    // REQ-051.3: an in-flight job keeps the owner; diagnosis neither queues nor preempts.
    private static void busy(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        SharedFixtureLink.Hold job = new SharedFixtureLink.Hold("03");
        link.hold = job;
        service.runJob("dtc.scan");
        try {
            require(job.entered.await(4, TimeUnit.SECONDS), "fixture job started");
            Model model = never();
            Result view = new Result();
            start(context, service, model, view, true, DEFAULT_MS, DEFAULT_BYTES);
            view.expect("busy");
            require(model.requests.isEmpty() && view.previews.isEmpty(), "busy returns before prompt or model");
        } finally { job.release.countDown(); }
        await(() -> service.liveDiagnosisSource().gate() == null, "job ends normally");
    }

    // REQ-051.7: cancel or expire during the stored-code exchange; no pending-code or later request starts.
    private static void stopDuringRead(Context context, ObdService service, SharedFixtureLink link,
                                       RecordingDiagnosisAcceptance.AuditLog audit, boolean deadline) throws Exception {
        SharedFixtureLink.Hold read = new SharedFixtureLink.Hold("03");
        link.hold = read;
        int pending = count(link, "07");
        Model model = new Model((request, attempt, events) -> complete(events, call("dtc_scan", "{}")));
        Result view = new Result();
        RecordingDiagnosis run = start(context, service, model, view, false, deadline ? 4_000 : DEFAULT_MS, DEFAULT_BYTES);
        String outcome = deadline ? "timeout" : "cancelled";
        try {
            require(read.entered.await(4, TimeUnit.SECONDS), "held live exchange started");
            if (deadline) SystemClock.sleep(4_100); else run.cancel();
            view.expect(outcome);
        } finally { read.release.countDown(); }
        require(model.requests.size() == 1 && count(link, "07") == pending && view.finding.isEmpty(), "no pending exchange, follow-up, or late finding");
        java.util.concurrent.atomic.AtomicReference<ArrayList<JSONObject>> toolEnds = new java.util.concurrent.atomic.AtomicReference<>();
        await(() -> {
            try { toolEnds.set(events(audit.read(outcome), "tool_end")); return true; }
            catch (AssertionError notFinished) { return false; }
        }, "terminal audit persisted: " + outcome);
        ArrayList<JSONObject> ends = toolEnds.get();
        require(ends.size() == 1, "one audited exchange: " + ends);
        JSONObject end = ends.get(0);
        require(outcome.equals(end.optString("status")) && "partial".equals(end.optString("exchange"))
                && end.optInt("completed_exchanges") == 1 && end.has("evidence_ref"), "interrupted scan retained one finished exchange: " + end);
    }

    // REQ-051.8: failures mid-stream preserve actual partial output; no follow-up or autonomous reading.
    private static void providerFailures(Context context, ObdService service, SharedFixtureLink link,
                                         RecordingDiagnosisAcceptance.AuditLog audit) throws Exception {
        for (String outcome : List.of("account_unavailable", "usage_limit", "network_error")) {
            Model model = new Model((request, attempt, events) -> {
                events.accept(new JSONObject().put("type", "response.output_text.delta").put("delta", "synthetic partial"));
                throw new AgentAuditSession.ModelFailure(outcome);
            });
            int before = count(link, "0110");
            Result view = new Result();
            start(context, service, model, view, false, DEFAULT_MS, DEFAULT_BYTES);
            view.expect(outcome);
            require(model.requests.size() == 1 && count(link, "0110") == before, "no automatic retry or subsequent live read");
            JSONArray transcript = audit.read(outcome);
            require(transcript.toString().contains("synthetic partial") && events(transcript, "request_dispatched").size() == 1, "partial actual stream and dispatch preserved: " + outcome);
            require("ready".equals(service.snapshot().optString("phase")), "local vehicle functions stay available");
        }
    }

    // REQ-051.5: disconnect during a live exchange; a fresh connection does not resurrect it.
    private static void reconnect(Instrumentation inst, ObdService service, Context context, SharedFixtureLink link) throws Exception {
        Result view = new Result();
        Model model = new Model((request, attempt, events) -> complete(events, call("dtc_scan", "{}")));
        SharedFixtureLink.Hold read = new SharedFixtureLink.Hold("03");
        link.hold = read;
        int pending = count(link, "07");
        start(context, service, model, view, false, DEFAULT_MS, DEFAULT_BYTES);
        try {
            require(read.entered.await(4, TimeUnit.SECONDS), "stored DTC exchange before disconnect");
            service.disconnect();
            view.expect("session_changed");
        } finally { read.release.countDown(); }
        connect(inst, service, 0);
        require(model.requests.size() == 1 && count(link, "07") == pending && view.evidence.length() == 0,
            "late old-session reply is not disclosed or presented as new evidence");
        Model fresh = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("vehicle_info", "{}"));
            else complete(events, message(new JSONObject().put("findings", "Neue Live-Verbindung")
                .put("uncertainty", "Keine Fehlerbewertung").put("missing_evidence", "Keine Messdaten").put("evidence", new JSONArray()).toString()));
        });
        Result next = new Result();
        start(context, service, fresh, next, false, DEFAULT_MS, DEFAULT_BYTES);
        next.expect("completed");
        require(fresh.requests.size() == 2 && next.finding.contains("Neue Live-Verbindung"), "fresh user-started diagnosis works after reconnect");
    }

    private static RecordingDiagnosis start(Context context, ObdService service, Model model, Result view,
                                            boolean cloud, long time, int bytes) {
        RecordingDiagnosis run = RecordingDiagnosis.live(context, service.liveDiagnosisSource(), model, cloud, view, time, bytes);
        require(run.start(RecordingDiagnosis.QUESTION), "start typed live diagnosis");
        return run;
    }
    private static Model never() { return new Model((r, i, e) -> { throw new AssertionError("unapproved provider request"); }); }
    private static int count(SharedFixtureLink link, String command) { synchronized (link.commands) { return Collections.frequency(link.commands, command); } }
    private static ArrayList<JSONObject> events(JSONArray rows, String type) throws Exception {
        ArrayList<JSONObject> selected = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (type.equals(row.optString("type"))) selected.add(row.getJSONObject("data"));
        }
        return selected;
    }
    private static JSONObject projection(JSONObject request) throws Exception {
        return new JSONObject(request.getJSONArray("input").getJSONObject(1).getString("content"));
    }
    private static String signalId(JSONObject request, String semantic) throws Exception {
        JSONArray signals = projection(request).getJSONArray("signals");
        for (int i = 0; i < signals.length(); i++) {
            JSONObject row = signals.getJSONObject(i);
            if (semantic.equals(row.optString("semantic"))) return row.getString("id");
        }
        throw new AssertionError("listed signal missing: " + semantic);
    }
    private static JSONObject read(String id) throws Exception { return call("signal_read", new JSONObject().put("signal", id).toString()); }
    private static JSONObject call(String name, String args) throws Exception {
        return new JSONObject().put("type", "function_call").put("namespace", "live").put("name", name).put("arguments", args);
    }
    private static JSONObject message(String text) throws Exception {
        return new JSONObject().put("type", "message").put("content", new JSONArray().put(new JSONObject().put("type", "output_text").put("text", text)));
    }
    private static void complete(Consumer<JSONObject> events, JSONObject... items) throws Exception {
        events.accept(new JSONObject().put("type", "response.completed").put("response", new JSONObject().put("output", new JSONArray(List.of(items)))));
    }
    private static void await(Ready ready, String detail) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 12_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready.get()) return;
            SystemClock.sleep(30);
        }
        throw new AssertionError(detail);
    }
    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
