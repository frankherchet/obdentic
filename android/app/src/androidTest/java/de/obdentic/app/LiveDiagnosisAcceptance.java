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
        @Override public void stream(String json, long deadline, Runnable beforeSend, java.util.function.LongSupplier dispatched, Consumer<JSONObject> events) {
            beforeSend.run();
            requests.add(json);
            dispatched.getAsLong();
            try { script.send(new JSONObject(json), requests.size(), events); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new AssertionError(e); }
        }
    }

    private static final class Result implements RecordingDiagnosis.View {
        final CountDownLatch finished = new CountDownLatch(1);
        final List<RecordingDiagnosis.Step> steps = Collections.synchronizedList(new ArrayList<>());
        String outcome, finding;
        JSONArray evidence;
        Result() {}
        @Override public void step(RecordingDiagnosis.Step step) { steps.add(step); }
        @Override public void finished(String outcome, String finding, JSONArray evidence) {
            this.outcome = outcome; this.finding = finding; this.evidence = evidence;
            finished.countDown();
        }
        void expect(String expected) throws InterruptedException {
            // A phone writes the local audit slower than the emulator; the cap tests run 50 requests or 100 calls.
            require(finished.await(180, TimeUnit.SECONDS), "no terminal status: " + expected);
            require(expected.equals(outcome), "expected " + expected + ", got " + outcome);
        }
    }

    static void run(Instrumentation inst, RecordingDiagnosisAcceptance.AuditLog audit, FollowUpAcceptance.Sessions sessions) throws Exception {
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
            SharedFixtureLink link = connect(inst, service, 22);
            ui(inst, link);
            agentWindow(inst, context, service);
            normal(context, service, link, audit);
            rejectsAmbiguousArguments(context, service, link);
            records(context, service, link);
            delayedSummaryIsStale();
            recordsAfterBusyRead(context, service, link);
            limits(context, service, link);
            busy(context, service, link);
            busyDuringDiagnosis(context, service, link);
            stopDuringRead(context, service, link, audit, false);
            stopDuringRead(context, service, link, audit, true);
            recordingRefusedOrStopped(context, service, link); // after the checks that look up the only 'cancelled' audit
            providerFailures(context, service, link, audit);
            reconnect(inst, service, context, link);
            FollowUpAcceptance.run(inst, service, connect(inst, service, 22), sessions);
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
        await(() -> service.liveDiagnosisSource().gate() == null, "session available");
        return link;
    }

    // #410/#418, REQ-059.1: one tap opens the full-screen agent window; the start needs no typed question.
    private static void ui(Instrumentation inst, SharedFixtureLink link) throws Exception {
        inst.runOnMainSync(() -> {
            MainActivity activity = MainActivity.resumed;
            require(activity != null, "resumed workbench");
            android.view.View root = activity.getWindow().getDecorView();
            android.view.View tab = findText(root, "Diagnose", true);
            require(tab != null && tab.performClick(), "open Diagnose tab");
            android.view.View launch = findText(root, "Live-Diagnose starten", true);
            require(launch != null && launch.performClick(), "open live diagnosis");
        });
        await(() -> {
            java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
            inst.runOnMainSync(() -> {
                AgentActivity window = AgentActivity.resumed;
                if (window == null) return;
                android.view.View root = window.getWindow().getDecorView();
                require(typedNothing(root), "REQ-059.1 the start needs no text input; the follow-up line stays empty");
                // REQ-059.1 / #413: a full-screen window with the budget line and its first step, or the outcome without an eligible test account
                started.set(root.getWidth() > 0 && containsText(root, "Laufzeit ") && containsText(root, "Werkzeuge ")
                    && (containsText(root, "Live-Sitzung") || containsText(root, "Kein berechtigtes ChatGPT-Konto")));
            });
            return started.get();
        }, "REQ-059.1 one tap opens the agent window and starts the diagnosis");
        inst.runOnMainSync(() -> { AgentActivity.resumed.pressCancel(); AgentActivity.resumed.finish(); });
        await(() -> !AgentRun.current().running() && ObdService.current.liveDiagnosisSource().gate() == null, "cancelling releases the live source");
        await(() -> MainActivity.resumed != null, "back at the workbench");
    }

    // REQ-059.2/.3/.4: the run outlives its window; reopening shows the whole history; a second start reopens the same run.
    private static void agentWindow(Instrumentation inst, Context context, ObdService service) throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) { complete(events, call("vehicle_info", "{}")); return; }
            // Plain text, not the JSON contract: the run ends "incomplete", an outcome no live audit lookup below uses.
            require(answer.await(30, TimeUnit.SECONDS), "test released the answer");
            complete(events, message("Fenster wieder geöffnet"));
        });
        AgentRun run = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        inst.startActivitySync(new android.content.Intent(context, AgentActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        await(() -> run.steps().stream().anyMatch(s -> s.title.startsWith("Fahrzeuginfos lesen") && RecordingDiagnosis.Step.DONE.equals(s.state)), "first call done");
        inst.runOnMainSync(() -> AgentActivity.resumed.finish());
        await(() -> AgentActivity.resumed == null, "window closed");
        await(() -> model.requests.size() == 2, "second request waits for the answer");
        require(run.running() && AgentRun.startLive(context, service.liveDiagnosisSource(), model) == run && model.requests.size() == 2,
            "REQ-059.2/.3 the run continues without its window and a second start returns the same run");
        inst.startActivitySync(new android.content.Intent(context, AgentActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        java.util.concurrent.atomic.AtomicBoolean history = new java.util.concurrent.atomic.AtomicBoolean();
        inst.runOnMainSync(() -> history.set(containsText(AgentActivity.resumed.getWindow().getDecorView(), "Fahrzeuginfos lesen")));
        require(history.get(), "REQ-059.2 the reopened window shows the earlier steps");
        answer.countDown();
        await(() -> !run.running(), "run finished");
        java.util.concurrent.atomic.AtomicBoolean shown = new java.util.concurrent.atomic.AtomicBoolean();
        await(() -> {
            inst.runOnMainSync(() -> shown.set(AgentActivity.resumed != null && containsText(AgentActivity.resumed.getWindow().getDecorView(), "Fenster wieder geöffnet")
                && containsText(AgentActivity.resumed.getWindow().getDecorView(), AgentRun.message("incomplete", true))));
            return shown.get();
        }, "REQ-059.4 the answer and the outcome appear in the open window");
        require("incomplete".equals(run.outcome()), "the reopened run ended with its own outcome");
        inst.runOnMainSync(() -> AgentActivity.resumed.finish());
        await(() -> service.liveDiagnosisSource().gate() == null, "live source released");
    }

    private static boolean typedNothing(android.view.View view) {
        if (view instanceof android.widget.EditText) return ((android.widget.EditText) view).getText().length() == 0;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (!typedNothing(group.getChildAt(i))) return false;
        }
        return true;
    }

    private static boolean containsText(android.view.View view, String part) {
        if (!view.isShown()) return false;
        if (view instanceof android.widget.TextView && ((android.widget.TextView) view).getText().toString().contains(part)) return true;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), part)) return true;
        }
        return false;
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
        require(model.requests.size() == 3, "#410 diagnosis completes with nonzero simulated speed");
        JSONArray transcript = audit.read("completed");
        RecordingDiagnosisAcceptance.assertDisclosure(transcript, model.requests.size());
        require(transcript.toString().contains("unknown_signal"), "typed missing signal remains in local audit");
        require(view.evidence.length() > 0, "live evidence exposed");
        // REQ-058.1/.3: one line per request and per tool call, with plain-language result and full detail
        require(lastDone(view, "Signalliste lesen").title.contains("Signale verfügbar"), "REQ-058.1 signal list line with a one-line result");
        RecordingDiagnosis.Step read = lastDone(view, "Signal lesen · signal");
        require(read.title.contains("engine.maf = 10") && read.expandable && read.detail.contains("\"outcome\""), "REQ-058.1 signal read line names the value; detail holds the result");
        require(view.steps.stream().anyMatch(s -> s.title.startsWith("Signal lesen · signal999") && RecordingDiagnosis.Step.FAILED.equals(s.state)), "REQ-058.1 an unknown signal is a failed line, not hidden");
        RecordingDiagnosis.Step last = view.steps.get(view.steps.size() - 1);
        require(view.steps.stream().anyMatch(s -> s.title.startsWith("Anfrage 3 von " + RecordingDiagnosis.REQUESTS)) && last.requests == 3 && last.tools == 3, "REQ-058.4 requests and tool calls are counted");
        for (int i = 0; i < view.evidence.length(); i++) {
            JSONObject evidence = view.evidence.getJSONObject(i).getJSONObject("capture");
            try (RandomAccessFile capture = new RandomAccessFile(new File(context.getFilesDir(), "recordings/" + evidence.getString("recording_ref")), "r")) {
                capture.seek(evidence.getLong("offset"));
                JSONObject row = new JSONObject(new String(capture.readLine().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
                require("assistant.tool".equals(row.optString("action")), "exact evidence points to the live tool capture event");
            }
        }
    }

    private static RecordingDiagnosis.Step lastDone(Result view, String prefix) {
        RecordingDiagnosis.Step found = null;
        synchronized (view.steps) {
            for (RecordingDiagnosis.Step s : view.steps) if (s.title.startsWith(prefix) && RecordingDiagnosis.Step.DONE.equals(s.state)) found = s;
        }
        if (found == null) throw new AssertionError("no finished step " + prefix);
        return found;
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

    // REQ-061.1/.2/.4/.5/.8: unselected signals are read by the normal polling for the chosen time, another job in between does no harm.
    private static void records(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        service.setSignals(new JSONArray().put("vehicle.speed"));
        await(() -> service.snapshot().getJSONArray("selected").length() == 1, "only speed selected");
        SystemClock.sleep(500);
        JSONObject[] after = new JSONObject[1]; int[] before = new int[1];
        long[] released = new long[1], resumed = new long[1];
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) { complete(events, call("signal_list", "{}")); return; }
            if (attempt == 2) {
                before[0] = count(link, "0110");
                SharedFixtureLink.Hold poll = new SharedFixtureLink.Hold("010D");
                link.hold = poll;
                require(poll.entered.await(4, TimeUnit.SECONDS), "a normal poll is already running");
                new Thread(() -> {
                    SystemClock.sleep(1_500);
                    released[0] = SystemClock.elapsedRealtime();
                    poll.release.countDown();
                    SystemClock.sleep(3_000);
                    service.runJob("dtc.scan");
                }).start();
                complete(events, call("signal_record", "{\"signals\":[\"" + signalId(request, "engine.maf") + "\",\"" + signalId(request, "vehicle.speed") + "\"],\"seconds\":1}"));
                return;
            }
            after[0] = request;
            resumed[0] = SystemClock.elapsedRealtime();
            complete(events, message(new JSONObject().put("findings", "Verlauf gelesen").put("uncertainty", "Synthetisch")
                .put("missing_evidence", "Keine").put("evidence", new JSONArray().put(1)).toString()));
        });
        Result view = new Result();
        int scans = count(link, "03");
        start(context, service, model, view, false, 120_000, DEFAULT_BYTES);
        view.expect("completed");
        JSONArray facts = lastOutput(after[0]).getJSONArray("facts");
        JSONObject maf = facts.getJSONObject(0);
        require(facts.length() == 2 && model.requests.size() == 3, "REQ-061.2 one fact per signal in one tool result: " + facts);
        require(released[0] > 0 && resumed[0] - released[0] >= 10_000, "REQ-061.3 an in-flight poll does not consume any recording time");
        require("signal_record".equals(maf.optString("kind")) && "engine.maf".equals(maf.optString("semantic")) && maf.optInt("seconds") == 10,
            "REQ-061.3 a too short duration becomes 10 s: " + maf);
        require(maf.getInt("samples") >= 5 && maf.getDouble("min") == 10 && maf.getDouble("max") == 10 && maf.getDouble("mean") == 10
            && maf.getDouble("trend_per_min") == 0 && facts.getJSONObject(1).getInt("samples") >= 5, "REQ-061.2 summary of the polled values: " + facts);
        require(!after[0].toString().contains("\"key\"") && !after[0].toString().contains("recording_ref")
            && !after[0].toString().contains("last_elapsed_ms"), "REQ-061.5 keys, clock times and references stay local");
        require(count(link, "03") > scans, "REQ-061.8 another job ran during the recording");
        require(count(link, "0110") - before[0] >= maf.getInt("samples"), "REQ-061.1 the values come from adapter reads");
        require(view.steps.stream().anyMatch(s -> s.title.startsWith("Signale aufzeichnen · 2 Signale · 0:0") && s.title.contains(" von 0:10 min") && RecordingDiagnosis.Step.RUNNING.equals(s.state))
            && lastDone(view, "Signale aufzeichnen").title.contains("2 Signale · 0:10 min"), "REQ-061.4 progress and result line");
        JSONObject evidence = view.evidence.getJSONObject(0).getJSONObject("capture");
        try (RandomAccessFile capture = new RandomAccessFile(new File(context.getFilesDir(), "recordings/" + evidence.getString("recording_ref")), "r")) {
            capture.seek(evidence.getLong("offset"));
            JSONObject row = new JSONObject(new String(capture.readLine().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));
            JSONObject summary = row.getJSONObject("result").getJSONObject("data");
            require("signal_record".equals(summary.optString("tool")) && summary.getJSONArray("signals").getJSONObject(0).getInt("samples") == maf.getInt("samples"), "REQ-061.5 the reference resolves to the summary");
        }
        noMoreMaf(service, link);
    }

    // REQ-061.8 / REQ-050.15: when another job delays the result, freshness still reflects the last sample.
    private static void delayedSummaryIsStale() throws Exception {
        LiveDiagnosisFacts facts = new LiveDiagnosisFacts();
        JSONObject sampled = new JSONObject().put("semantic", "engine.maf").put("unit", "g/s")
            .put("samples", 1).put("failed_reads", 0).put("transitional", 0).put("last", 10)
            .put("last_elapsed_ms", SystemClock.elapsedRealtime() - 11_000);
        JSONObject summary = new JSONObject().put("outcome", "ok").put("seconds", 10)
            .put("signals", new JSONArray().put(sampled));
        facts.add("signal_record", new AgentAuditSession.ToolResult(summary, null, new JSONObject().put("offset", 1)));
        JSONObject wire = facts.wire().getJSONArray("facts").getJSONObject(0);
        require("stale".equals(wire.getString("freshness")) && !wire.has("last_elapsed_ms"),
            "an older sample does not become fresh at delivery and its local clock stays private");
    }

    // REQ-061.8/#416: a read that met another job in the middle of its exchange must not leave later recordings "busy".
    private static void recordsAfterBusyRead(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        service.setSignals(new JSONArray()); // without polling the held command is certainly the diagnosis' own
        await(() -> service.snapshot().getJSONArray("selected").length() == 0, "nothing selected");
        SystemClock.sleep(500);
        SharedFixtureLink.Hold setup = new SharedFixtureLink.Hold("ATSH 7E0");
        JSONObject[] afterBusy = new JSONObject[1], afterRecord = new JSONObject[1];
        java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean();
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) { complete(events, call("signal_list", "{}"), call("dtc_scan", "{}")); return; } // the scan leaves the functional header, so the read sets its own
            if (attempt == 2) {
                link.hold = setup;
                new Thread(() -> {
                    try { held.set(setup.entered.await(4, TimeUnit.SECONDS)); } catch (InterruptedException ignored) { }
                    service.runJob("dtc.scan"); // the owner turns busy between the header setup and the diagnostic request
                    setup.release.countDown();
                }).start();
                complete(events, read(signalId(request, "engine.maf")));
                return;
            }
            if (attempt == 3) {
                afterBusy[0] = request;
                await(() -> service.liveDiagnosisSource().gate() == null || !service.snapshot().optBoolean("busy"), "job done");
                complete(events, call("signal_record", "{\"signals\":[\"" + signalId(request, "engine.maf") + "\"],\"seconds\":10}"));
                return;
            }
            afterRecord[0] = request;
            complete(events, message("kein JSON"));
        });
        Result view = new Result();
        start(context, service, model, view, false, 120_000, DEFAULT_BYTES);
        view.expect("incomplete");
        link.hold = null;
        require(held.get() && lastOutput(afterBusy[0]).getJSONArray("outcomes").toString().contains("\"busy\""), "the read met another job: held=" + held.get() + " " + lastOutput(afterBusy[0]) + " sent " + tail(link));
        require(lastOutput(afterRecord[0]).getJSONArray("facts").length() == 1, "REQ-061.8 a recording after a busy read works: " + lastOutput(afterRecord[0]));
        service.setSignals(new JSONArray().put("vehicle.speed"));
        await(() -> service.snapshot().getJSONArray("selected").length() == 1, "selection restored");
    }

    // REQ-061.3/.6/.7: typed answers without traffic, and a cancelled recording reads nothing more.
    private static void recordingRefusedOrStopped(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        int before = count(link, "0110");
        JSONObject[] refused = new JSONObject[1];
        Model wrong = new Model((request, attempt, events) -> {
            if (attempt == 1) { complete(events, call("signal_list", "{}")); return; }
            if (attempt == 2) {
                String maf = signalId(request, "engine.maf");
                String oversized = new JSONObject().put("signals", new JSONArray(Collections.nCopies(101, "signal999998"))).put("seconds", 30).toString();
                complete(events, call("signal_record", "{\"seconds\":30,\"signals\":[\"signal999\"]}"),
                    call("signal_record", "{\"signals\":[\"" + maf + "\",\"" + maf + "\"],\"seconds\":30}"),
                    call("signal_record", oversized));
                return;
            }
            refused[0] = request;
            complete(events, message("kein JSON"));
        });
        Result answers = new Result();
        start(context, service, wrong, answers, false, 120_000, DEFAULT_BYTES);
        answers.expect("incomplete");
        JSONArray outcomes = projection(refused[0]).getJSONArray("outcomes");
        require(outcomes.length() == 3 && "unknown_signal".equals(outcomes.getJSONObject(0).optString("reason"))
            && "malformed_arguments".equals(outcomes.getJSONObject(1).optString("reason"))
            && "malformed_arguments".equals(outcomes.getJSONObject(2).optString("reason"))
            && !refused[0].toString().contains("signal999998") && count(link, "0110") == before, "REQ-061.6 typed refusals without traffic or echoed arguments: " + outcomes);

        JSONObject[] late = new JSONObject[1];
        Model noTime = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else if (attempt == 2) complete(events, call("signal_record", "{\"signals\":[\"" + signalId(request, "engine.maf") + "\"],\"seconds\":60}"));
            else { late[0] = request; complete(events, message("kein JSON")); }
        });
        Result short60 = new Result();
        start(context, service, noTime, short60, false, 60_000, DEFAULT_BYTES);
        short60.expect("incomplete");
        require(projection(late[0]).getJSONArray("outcomes").toString().contains("budget_exhausted") && count(link, "0110") == before, "REQ-061.3 no recording without time for the answer");

        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else complete(events, call("signal_record", "{\"signals\":[\"" + signalId(request, "engine.maf") + "\"],\"seconds\":600}"));
        });
        Result view = new Result();
        RecordingDiagnosis run = start(context, service, model, view, false, 1_800_000, DEFAULT_BYTES);
        await(() -> count(link, "0110") > before + 1, "recording runs");
        run.cancel();
        view.expect("cancelled");
        await(() -> service.liveDiagnosisSource().gate() == null, "source released");
        require(model.requests.size() == 2, "REQ-061.7 no request after the cancelled recording");
        noMoreMaf(service, link);
    }

    private static void noMoreMaf(ObdService service, SharedFixtureLink link) throws Exception {
        SystemClock.sleep(1_000);
        int settled = count(link, "0110"), speed = count(link, "010D");
        SystemClock.sleep(2_000);
        require(count(link, "0110") == settled && count(link, "010D") > speed, "REQ-061.7 the additional signal is no longer read, the selection is");
        require(service.snapshot().getJSONArray("selected").length() == 1, "REQ-061.1 the selection is unchanged");
    }

    // REQ-051.2: reject an oversized request and stop at the request cap or the tool-call cap, whichever comes first.
    private static void limits(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        Model small = never();
        Result size = new Result();
        start(context, service, small, size, true, DEFAULT_MS, 128);
        size.expect("size_limit");
        require(small.requests.isEmpty(), "#410 over-budget request is never dispatched");
        Model repeated = new Model((request, attempt, events) -> complete(events, call("signal_list", "{}")));
        Result attempts = new Result();
        start(context, service, repeated, attempts, false, DEFAULT_MS, DEFAULT_BYTES);
        attempts.expect("request_limit");
        require(repeated.requests.size() == RecordingDiagnosis.REQUESTS, "request cap");
        Model flood = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else {
                String id = signalId(request, "engine.maf");
                JSONObject[] proposals = new JSONObject[RecordingDiagnosis.PROPOSALS];
                for (int i = 0; i < proposals.length; i++) proposals[i] = read(id);
                complete(events, proposals);
            }
        });
        int before = count(link, "0110");
        Result proposals = new Result();
        start(context, service, flood, proposals, false, 180_000, DEFAULT_BYTES);
        proposals.expect("tool_limit");
        // Automatic recording keeps polling MAF in the background, so the adapter log is only a lower bound here.
        long executed = proposals.steps.stream().filter(s -> s.title.startsWith("Signal lesen") && RecordingDiagnosis.Step.DONE.equals(s.state)).count();
        require(flood.requests.size() == 2 && executed == RecordingDiagnosis.PROPOSALS - 1 && count(link, "0110") >= before + executed
            && proposals.steps.stream().anyMatch(s -> s.title.contains("Werkzeuglimit")), "no diagnostic proposal beyond the cap executed: " + executed);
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
            require(model.requests.isEmpty(), "busy returns before model");
        } finally { job.release.countDown(); }
        await(() -> service.liveDiagnosisSource().gate() == null, "job ends normally");
    }

    // #416: a job that starts while the diagnosis runs makes the next read a "busy" result for the model; the diagnosis
    // waits for the adapter, the next read succeeds again, and the diagnosis completes.
    private static void busyDuringDiagnosis(Context context, ObdService service, SharedFixtureLink link) throws Exception {
        SharedFixtureLink.Hold job = new SharedFixtureLink.Hold("03");
        JSONObject[] afterBusy = new JSONObject[1], afterRetry = new JSONObject[1];
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) { complete(events, call("signal_list", "{}")); return; }
            if (attempt == 2) {
                link.hold = job;
                service.runJob("dtc.scan");
                require(job.entered.await(4, TimeUnit.SECONDS), "job started during the diagnosis");
                complete(events, read(signalId(request, "engine.maf")));
                new Thread(() -> { SystemClock.sleep(500); job.release.countDown(); }).start();
                return;
            }
            if (attempt == 3) { afterBusy[0] = request; complete(events, read(signalId(request, "engine.maf"))); return; }
            afterRetry[0] = request;
            complete(events, message(new JSONObject().put("findings", "MAF nach belegtem Adapter gelesen").put("uncertainty", "Synthetisch")
                .put("missing_evidence", "Keine").put("evidence", new JSONArray()).toString()));
        });
        Result view = new Result();
        try {
            start(context, service, model, view, false, DEFAULT_MS, DEFAULT_BYTES);
            view.expect("completed");
        } finally { job.release.countDown(); }
        require(lastOutput(afterBusy[0]).getJSONArray("outcomes").toString().contains("\"busy\"")
            && lastOutput(afterRetry[0]).getJSONArray("facts").length() == 1 && model.requests.size() == 4,
            "#416 the busy read reaches the model as a result, the next read works again and the diagnosis completes");
        await(() -> service.liveDiagnosisSource().gate() == null, "job ends normally");
    }

    private static JSONObject lastOutput(JSONObject request) throws Exception {
        JSONArray input = request.getJSONArray("input");
        for (int i = input.length() - 1; i >= 0; i--)
            if ("function_call_output".equals(input.getJSONObject(i).optString("type"))) return new JSONObject(input.getJSONObject(i).getString("output"));
        throw new AssertionError("no tool result in request");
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
        require(run.start(), "start live diagnosis");
        return run;
    }
    private static Model never() { return new Model((r, i, e) -> { throw new AssertionError("unapproved provider request"); }); }
    private static String tail(SharedFixtureLink link) { synchronized (link.commands) { return link.commands.subList(Math.max(0, link.commands.size() - 12), link.commands.size()).toString(); } }
    private static int count(SharedFixtureLink link, String command) { synchronized (link.commands) { return Collections.frequency(link.commands, command); } }
    private static ArrayList<JSONObject> events(JSONArray rows, String type) throws Exception {
        ArrayList<JSONObject> selected = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (type.equals(row.optString("type"))) selected.add(row.getJSONObject("data"));
        }
        return selected;
    }
    /** The current facts: the last user message of the conversation (REQ-050.15). */
    private static JSONObject projection(JSONObject request) throws Exception {
        JSONArray input = request.getJSONArray("input");
        for (int i = input.length() - 1; i >= 0; i--) {
            JSONObject item = input.getJSONObject(i);
            if ("user".equals(item.optString("role")) && item.optString("content").startsWith("{")) return new JSONObject(item.getString("content"));
        }
        throw new AssertionError("no facts in request");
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
