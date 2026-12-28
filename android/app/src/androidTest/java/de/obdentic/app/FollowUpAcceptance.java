package de.obdentic.app;

import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** REQ-062 (#419): follow-up messages; synthetic link, real service owner and JNI, scripted model, real local audit. */
final class FollowUpAcceptance {
    /** Every audit session, in no particular order, whose text contains the marker. */
    interface Sessions { List<JSONArray> containing(String marker) throws Exception; }
    private interface Script { void send(JSONObject request, int attempt, Consumer<JSONObject> events) throws Exception; }

    private static final class Model implements RecordingModelClient {
        final List<String> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        volatile Script script;
        volatile boolean eligible = true;
        final List<Long> deadlines = java.util.Collections.synchronizedList(new ArrayList<>());
        /** The deadline each response got at dispatch. */
        final List<Long> responses = java.util.Collections.synchronizedList(new ArrayList<>());
        Model(Script script) { this.script = script; }
        @Override public String model() { return "synthetic-follow-up"; }
        @Override public boolean eligible() { return eligible; }
        @Override public void cancel() {}
        @Override public void stream(String json, long deadline, Runnable beforeSend, java.util.function.LongSupplier dispatched, Consumer<JSONObject> events) {
            beforeSend.run();
            requests.add(json);
            deadlines.add(deadline);
            responses.add(dispatched.getAsLong());
            try { script.send(new JSONObject(json), requests.size(), events); }
            catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new AssertionError(e); }
        }
    }

    private final Instrumentation inst;
    private final Context context;
    private final ObdService service;
    private final Sessions sessions;

    private FollowUpAcceptance(Instrumentation inst, ObdService service, Sessions sessions) {
        this.inst = inst; context = inst.getTargetContext(); this.service = service; this.sessions = sessions;
    }

    static void run(Instrumentation inst, ObdService service, SharedFixtureLink link, Sessions sessions) throws Exception {
        FollowUpAcceptance check = new FollowUpAcceptance(inst, service, sessions);
        check.noMicrophone();
        check.live(link);
        check.boundaries();
        check.recording();
        check.retention();
    }

    // REQ-045.26: a completed follow-up audit that links evidence expires like every other completed session.
    private void retention() throws Exception {
        require(!sessions.containing("conversation_evidence").isEmpty(), "follow-up audits with linked evidence exist");
        AgentAuditSession.expire(context, System.currentTimeMillis() + 31L * 86_400_000);
        List<JSONArray> kept = sessions.containing("conversation_evidence");
        require(kept.isEmpty(), "REQ-062.3, REQ-045.26 completed follow-up audits expire after 30 days: " + kept.size() + " kept");
    }

    private void noMicrophone() throws Exception {
        PackageInfo app = context.getPackageManager().getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS);
        for (String permission : app.requestedPermissions)
            require(!"android.permission.RECORD_AUDIO".equals(permission), "REQ-062.1 the app requests no microphone permission");
    }

    private void live(SharedFixtureLink link) throws Exception {
        CountDownLatch second = new CountDownLatch(1), fourth = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}").put("call_id", "list-1"), call("dtc_scan", "{}").put("call_id", "dtc-1"));
            else if (attempt == 2) {
                hold(second);
                complete(events, call("signal_record", new JSONObject().put("signals", new JSONArray().put(signalId(request, "engine.maf")))
                    .put("seconds", 10).toString()).put("call_id", "record-1"));
            } else if (attempt == 3) complete(events, call("dtc_scan", "{}").put("call_id", "dtc-2"));
            else if (attempt == 4) { hold(fourth); complete(events, answer("ERSTE ANTWORT")); }
            else complete(events, answer("ZWEITE ANTWORT"));
        });
        AgentRun run = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        open();
        onMain(() -> {
            EditText input = input();
            require(input.getText().length() == 0 && find(root(), "Senden") != null, "REQ-062.1 one optional input line with a send action");
            input.setText("x".repeat(600));
            require(input.length() == 500, "REQ-062.1 the input line is limited to 500 characters");
            input.setText("");
        });

        // REQ-062.2/.4: messages sent while a signal recording runs wait and go after its result; only then limits start anew.
        await(() -> model.requests.size() == 2, "second request in flight");
        second.countDown();
        await(() -> run.steps().stream().anyMatch(s -> s.title.startsWith("Signale aufzeichnen") && s.title.contains(" von ")), "recording runs");
        long before = run.deadlineAt();
        type("  Erste Nachfrage: Läuft er heiß?  ");
        type("Zweite Nachfrage");
        await(() -> shows("Du (wartet):   Erste Nachfrage: Läuft er heiß?") && shows("Du (wartet): Zweite Nachfrage"), "REQ-062.2 sent messages are shown as waiting");
        require(model.requests.size() == 2 && shows("Anfragen 2/50 · Werkzeuge 3/100") && Math.abs(run.deadlineAt() - before) < 100,
            "REQ-062.4 a waiting message changes no limit");
        await(() -> model.requests.size() == 3, "request after the recording");
        JSONArray third = input(model, 2);
        String maf = signalId(new JSONObject(model.requests.get(1)), "engine.maf");
        same(shape(third), "user:Prüfe mein Auto",
            "function_call:list-1:live:signal_list:{}", "function_call_output:list-1:signal_list:signals",
            "function_call:dtc-1:live:dtc_scan:{}", "function_call_output:dtc-1:dtc_scan:" + DTC_FACTS,
            "function_call:record-1:live:signal_record:{\"signals\":[\"" + maf + "\"],\"seconds\":10}",
            "function_call_output:record-1:signal_record:signal_record engine.maf mean=10",
            "user:  Erste Nachfrage: Läuft er heiß?  ", "user:Zweite Nachfrage", "facts");
        JSONArray second_ = input(model, 1);
        for (int i = 0; i < second_.length() - 1; i++)
            require(second_.get(i).toString().equals(third.get(i).toString()), "REQ-062.5 earlier calls and results are carried unchanged");
        require(titles(run, "Anfrage 1 von 50") == 2 && titles(run, "Du:   Erste Nachfrage") == 1 && titles(run, "Du (wartet)") == 0,
            "REQ-062.4, REQ-050.3 the request limit starts anew and the messages are lines of the activity list");

        // REQ-062.4: the one DTC scan of the live budget is available again; REQ-062.2: a final answer in flight is shown,
        // then the waiting message follows in the same run.
        await(() -> model.requests.size() == 4, "fourth request in flight");
        require(run.deadlineAt() > before + 5_000, "REQ-062.4 the delivered message starts the 30 minutes anew");
        JSONObject scanned = lastOutput(input(model, 3));
        require(!scanned.toString().contains("budget"), "REQ-062.4, REQ-041.6 the delivered message renews the live budget: " + scanned);
        require(shows("Anfragen 2/50 · Werkzeuge 1/100"), "REQ-062.4 the window shows the new values");
        type("Dritte Nachfrage DRITTE-MARKE");
        fourth.countDown();
        await(() -> !run.running(), "run with three messages finished");
        require("completed".equals(run.outcome()) && model.requests.size() == 5, "REQ-062.2 the further request belongs to the same run");
        JSONArray fifth = input(model, 4);
        List<String> expected = new ArrayList<>(shape(input(model, 3)));
        expected.remove(expected.size() - 1);
        expected.add("assistant:" + finding("ERSTE ANTWORT"));
        expected.add("user:Dritte Nachfrage DRITTE-MARKE");
        expected.add("facts");
        same(shape(fifth), expected.toArray(new String[0]));
        await(() -> shows("Antwort") && shows("ERSTE ANTWORT") && shows("ZWEITE ANTWORT"), "REQ-062.2 both answers are shown");
        String copied = copy();
        require(copied.contains("Du:   Erste Nachfrage: Läuft er heiß?") && copied.contains("Du: Dritte Nachfrage") && copied.contains("ERSTE ANTWORT")
            && copied.contains("ZWEITE ANTWORT"), "REQ-062.1 sent messages are part of the copied text: " + copied);
        require(sessions.containing("DRITTE-MARKE").size() == 1, "one audit session for the whole run");

        // REQ-062.3: after the end, also with the window left and reopened, a new run with its own audit session continues.
        close();
        open();
        require(shows("Du: Dritte Nachfrage") && shows("ZWEITE ANTWORT"), "REQ-062.3 the reopened window keeps the conversation");
        model.script = (request, attempt, events) -> complete(events, answer("DRITTE ANTWORT"));
        List<String> history = new ArrayList<>(shape(input(model, 4)));
        type("Vierte Nachfrage VIERTE-MARKE");
        await(() -> !run.running() && model.requests.size() == 6, "follow-up run finished");
        require("completed".equals(run.outcome()) && AgentRun.current() == run, "REQ-062.3 answered from earlier results without a tool call");
        history.remove(history.size() - 1);
        history.add("assistant:" + finding("ZWEITE ANTWORT"));
        history.add("user:Vierte Nachfrage VIERTE-MARKE");
        history.add("facts");
        same(shape(input(model, 5)), history.toArray(new String[0]));
        List<JSONArray> followUp = sessions.containing("VIERTE-MARKE");
        require(followUp.size() == 1 && count(followUp.get(0), "request_intent") == 1 && !followUp.get(0).toString().contains("\"tool_intent\""),
            "REQ-062.3 the follow-up run has its own audit session");
        java.util.Set<String> cited = new java.util.HashSet<>(), captured = new java.util.HashSet<>();
        for (int i = 0; i < run.evidence().length(); i++) captured.add(run.evidence().getJSONObject(i).getJSONObject("capture").toString());
        for (int i = 0; i < followUp.get(0).length(); i++) {
            JSONObject data = followUp.get(0).getJSONObject(i).getJSONObject("data");
            if (data.has("evidence_ref")) cited.add(data.getJSONObject("evidence_ref").toString());
        }
        require(!captured.isEmpty() && cited.equals(captured), "REQ-062.3, REQ-045 the follow-up audit resolves the evidence it cites: " + cited);
        await(() -> shows("ZWEITE ANTWORT") && shows("DRITTE ANTWORT") && shows("Anfragen 1/50 · Werkzeuge 0/100"),
            "REQ-062.3/.4 earlier and new answer are shown with fresh limits");

        emptyMessage(run, model);
        cancelled(run, model);
        undeliverable(run, model);
        mutation(run, model, link);
        conversationFull(run, model);
        sessionGone(run, model, link);
        close();
    }

    private static final String DTC_FACTS = "dtc stored P0401,dtc_status pending no_codes";

    // ------------------------------------------------------------------------------------------------ edges of a run

    private void boundaries() throws Exception {
        SharedFixtureLink link = new SharedFixtureLink(inst.getContext(), service, true);
        service.disconnect();
        await(() -> "disconnected".equals(service.snapshot().optString("phase")) && !service.snapshot().optBoolean("busy"), "disconnected");
        service.connector = ignored -> link;
        service.connect("AA:BB:CC:00:00:28");
        await(() -> "ready".equals(service.snapshot().optString("phase")) && !service.snapshot().optBoolean("busy")
            && service.liveDiagnosisSource().gate() == null, "session for the boundary checks");
        closedOnce();
        lateMessage();
        lateUndeliverable();
        lateCancel();
        sendAfterLateCancel();
        cancelledThenStart();
        dispatchedLimits();
        cancelWhileAnswering();
        undeliveredChangesNoLimit();
        malformedAndRefused();
    }

    // REQ-062.2: a message sent while the run writes its end is accepted at once and goes into a further run.
    private void lateMessage() throws Exception {
        Model model = new Model((request, attempt, events) -> complete(events, attempt == 1 ? call("vehicle_info", "{}") : answer("SPAET " + attempt)));
        Ending ending = new Ending(model, (run, out) -> {
            out.set(run.send("Knapp danach"));
            require(AgentRun.startLive(context, service.liveDiagnosisSource(), model) == run, "REQ-059.3 a start while the run ends opens it");
        });
        AgentRun run = ending.run;
        await(() -> !run.running() && model.requests.size() == 3, "further run after the end");
        require(ending.returnedAtOnce() && ending.result.get() == null && "completed".equals(run.outcome()), "REQ-062.2 accepted without waiting: " + ending.result.get());
        JSONArray input = input(model, 2);
        require(shape(input).subList(input.length() - 3, input.length()).equals(java.util.Arrays.asList("assistant:" + finding("SPAET 2"), "user:Knapp danach", "facts")),
            "REQ-062.2 the message follows the answer: " + shape(input));
        require(titles(run, "Du: Knapp danach") == 1 && titles(run, "Du (wartet)") == 0 && sessions.containing("Knapp danach").size() == 1,
            "REQ-062.2 the line is sent, in a further run with its own audit session");
    }

    // REQ-062.7: the further run cannot deliver the late message.
    private void lateUndeliverable() throws Exception {
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 3) throw new AgentAuditSession.ModelFailure("network_error");
            complete(events, attempt == 1 ? call("vehicle_info", "{}") : answer("DA " + attempt));
        });
        Ending ending = new Ending(model, (run, out) -> out.set(run.send("Spät und verloren")));
        AgentRun run = ending.run;
        await(() -> !run.running() && model.requests.size() == 3, "further run failed");
        open();
        await(() -> typed().equals("Spät und verloren"), "REQ-062.7 the late message returns to the input line");
        require(ending.result.get() == null && "network_error".equals(run.outcome()), "REQ-062.7 specific outcome: " + run.outcome());
        SystemClock.sleep(300);
        require(model.requests.size() == 3, "REQ-062.7 no automatic retry");
        onMain(() -> input().setText(""));
        close();
    }

    // REQ-062.7: Abbrechen while the run writes its end takes the waiting message back; afterwards the run has ended.
    private void lateCancel() throws Exception {
        Model model = new Model((request, attempt, events) -> complete(events, attempt == 1 ? call("vehicle_info", "{}") : answer("ENDE " + attempt)));
        Ending ending = new Ending(model, (run, out) -> {
            out.set(run.send("Doch nicht"));
            run.cancel();
        });
        AgentRun run = ending.run;
        await(() -> !run.running(), "ended");
        open();
        await(() -> typed().equals("Doch nicht"), "REQ-062.7 cancel returns the waiting text");
        SystemClock.sleep(300);
        require(ending.returnedAtOnce() && ending.result.get() == null && model.requests.size() == 2 && "completed".equals(run.outcome())
            && titles(run, "Du: Doch nicht · nicht gesendet") == 1, "REQ-062.7 nothing further is sent, the finished answer stays: " + run.outcome());
        onMain(() -> input().setText(""));
        close();
        run.cancel();
        require("completed".equals(run.outcome()) && !run.running(), "Abbrechen after the end changes nothing");
        AgentRun fresh = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        await(() -> !fresh.running(), "new diagnosis");
        require(fresh != run && AgentRun.current() == fresh && !model.requests.get(2).contains("ENDE 2"),
            "REQ-062.3 a one-tap start after the end begins a new conversation");
    }

    // REQ-062.7, REQ-059.4: a message sent after Abbrechen, while the end is still written, starts a run that can be cancelled.
    private void sendAfterLateCancel() throws Exception {
        CountDownLatch answer = new CountDownLatch(1), further = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("vehicle_info", "{}"));
            else if (attempt == 2) { hold(answer); complete(events, answer("FERTIG")); }
            else { hold(further); complete(events, answer("ZU SPAET")); }
        });
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Hooked source = new Hooked(service.liveDiagnosisSource());
        source.onClose = () -> {
            Thread user = new Thread(() -> {
                try {
                    press("Abbrechen");
                    type("Doch noch");
                } catch (Throwable e) { failed.set(e); }
            });
            user.start();
            join(user, 10_000);
        };
        AgentRun run = AgentRun.startLive(context, source, model);
        try {
            await(() -> model.requests.size() == 2, "answer in flight");
            open();
            answer.countDown();
            await(() -> model.requests.size() == 3, "the further run is in flight");
            require(failed.get() == null, "Abbrechen and send during the end: " + failed.get());
            inst.waitForIdleSync();
            press("Abbrechen");
            await(() -> !run.running(), "REQ-059.4 Abbrechen is enabled for the further run");
            require("cancelled".equals(run.outcome()), "further run cancelled: " + run.outcome());
        } finally { further.countDown(); }
        await(() -> typed().equals("Doch noch"), "REQ-062.7 the text returns");
        onMain(() -> input().setText(""));
        close();
        await(() -> service.liveDiagnosisSource().gate() == null, "session released");
        SystemClock.sleep(500);
    }

    private void press(String label) throws Exception {
        onMain(() -> {
            View button = find(root(), label);
            require(button.isEnabled(), label + " is enabled");
            button.performClick();
        });
    }

    private interface Action { void run(AgentRun run, AtomicReference<String> result) throws Exception; }

    /** A live diagnosis during whose end, after the decision and before the report, another thread acts. */
    private final class Ending {
        final AgentRun run;
        final AtomicReference<String> result = new AtomicReference<>("not run");
        private final AtomicReference<Boolean> returned = new AtomicReference<>();
        private final AtomicReference<Throwable> failed = new AtomicReference<>();
        Ending(Model model, Action action) throws Exception {
            AtomicReference<AgentRun> started = new AtomicReference<>();
            Hooked source = new Hooked(service.liveDiagnosisSource());
            source.onClose = () -> {
                Thread thread = new Thread(() -> {
                    try { action.run(started.get(), result); }
                    catch (Throwable e) { failed.set(e); }
                });
                thread.start();
                join(thread, 1_500);
                returned.set(!thread.isAlive());
            };
            started.set(AgentRun.startLive(context, source, model));
            run = started.get();
            await(() -> returned.get() != null, "the end of the run reached");
        }
        boolean returnedAtOnce() {
            if (failed.get() != null) throw new AssertionError(failed.get());
            return returned.get();
        }
    }

    // REQ-062.3/.7: a cancelled run ignores a second Abbrechen, and the next one-tap start begins a new conversation.
    private void cancelledThenStart() throws Exception {
        CountDownLatch reply = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) { hold(reply); complete(events, answer("ABGEBROCHEN")); }
            else complete(events, attempt == 2 ? call("vehicle_info", "{}") : answer("NEU"));
        });
        AgentRun run = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        try {
            await(() -> model.requests.size() == 1, "in flight");
            run.cancel();
            run.cancel();
            require("cancelled".equals(run.outcome()), "second Abbrechen changes nothing");
        } finally { reply.countDown(); }
        await(() -> service.liveDiagnosisSource().gate() == null, "session released");
        SystemClock.sleep(500); // the cancelled run's audit ends on its own thread
        AgentRun fresh = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        await(() -> !fresh.running(), "new diagnosis after cancel");
        require(fresh != run && "completed".equals(fresh.outcome()) && input(model, 1).length() == 1,
            "REQ-062.3 a one-tap start after Abbrechen begins a new conversation: " + fresh.outcome());
    }

    // REQ-062.4: the limits start anew with the dispatch of the request that carries a message, also when no reply arrives.
    private void dispatchedLimits() throws Exception {
        CountDownLatch reply = new CountDownLatch(1), lost = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("vehicle_info", "{}"));
            else if (attempt == 2) { hold(reply); complete(events, answer("VOR DER NACHFRAGE")); }
            else { hold(lost); throw new AgentAuditSession.ModelFailure("network_error"); }
        });
        Hooked source = new Hooked(service.liveDiagnosisSource());
        AtomicReference<Integer> recorded = new AtomicReference<>();
        source.onDeadline = () -> {
            try { recorded.set(count(sessions.containing("Geht raus DISPATCH-MARKE").get(0), "request_dispatched")); }
            catch (Exception e) { throw new AssertionError(e); }
        };
        AgentRun run = AgentRun.startLive(context, source, model);
        await(() -> model.requests.size() == 2, "answer in flight");
        require(run.send("Geht raus DISPATCH-MARKE") == null, "queued");
        SystemClock.sleep(800);
        long before = run.deadlineAt();
        reply.countDown();
        try {
            await(() -> model.requests.size() == 3 && recorded.get() != null, "follow-up request dispatched");
            require(recorded.get() == 2, "REQ-062.4 the new deadline takes over before the dispatch is written to the audit: " + recorded.get());
            await(() -> {
                List<RecordingDiagnosis.Step> steps = run.steps();
                return run.deadlineAt() > before + 500 && steps.stream().anyMatch(step -> step.title.startsWith("Anfrage 1 von")
                    && RecordingDiagnosis.Step.RUNNING.equals(step.state) && step.requests == 1 && step.tools == 0);
            }, "REQ-062.4 the renewed limits are shown while the reply is still awaited");
        } finally { lost.countDown(); }
        await(() -> !run.running(), "failed follow-up request");
        require("network_error".equals(run.outcome()) && model.requests.size() == 3 && model.deadlines.get(2) > model.deadlines.get(1) + 500,
            "REQ-062.4 the dispatched request runs under the new limits: " + run.outcome() + " " + model.deadlines);
        require(model.responses.get(2) >= model.deadlines.get(2) && Math.abs(model.responses.get(2) - run.deadlineAt()) < 500,
            "REQ-062.4 the response stream runs under the deadline set at dispatch: " + model.responses + " " + run.deadlineAt());
        require(titles(run, "Du: Geht raus DISPATCH-MARKE · nicht gesendet") == 1, "REQ-062.7 without a reply the text returns");
    }

    // REQ-062.3: closing an ended source again leaves the next diagnosis on the same connection alone.
    private void closedOnce() throws Exception {
        RecordingDiagnosis.LiveSource ended = service.liveDiagnosisSource();
        ended.begin(SystemClock.elapsedRealtime() + 60_000);
        ended.close();
        RecordingDiagnosis.LiveSource next = service.liveDiagnosisSource();
        next.begin(SystemClock.elapsedRealtime() + 60_000);
        try {
            ended.close();
            JSONObject scan = next.tool("dtc_scan", "{}", (seconds, total) -> { }).local;
            require("ok".equals(scan.optString("outcome")), "REQ-062.3 a second close does not cancel the next diagnosis: " + scan);
        } finally { next.close(); }
    }

    // REQ-062.7: cancellation and the commit of an answer do not interleave.
    private void cancelWhileAnswering() throws Exception {
        AtomicReference<AgentRun> started = new AtomicReference<>();
        AtomicReference<Boolean> interleaved = new AtomicReference<>();
        Hooked source = new Hooked(service.liveDiagnosisSource());
        CountDownLatch reply = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("vehicle_info", "{}"));
            else if (attempt == 2) {
                hold(reply);
                complete(events, answer("WAEHREND ABBRUCH"));
                // the next checks of the diagnosis itself: one for the reply item, then the one right before the answer is stored
                source.beforeCommit = () -> {
                    Thread thread = new Thread(() -> started.get().cancel());
                    thread.start();
                    join(thread, 1_500);
                    interleaved.set(!thread.isAlive());
                };
            } else complete(events, answer("DANACH"));
        });
        started.set(AgentRun.startLive(context, source, model));
        AgentRun run = started.get();
        await(() -> model.requests.size() == 2, "answer in flight");
        require(run.send("Wartet noch") == null, "queued");
        reply.countDown();
        await(() -> interleaved.get() != null && !run.running(), "run ended");
        require(!interleaved.get(), "REQ-062.7 cancellation waits until the shown answer is stored");
        SystemClock.sleep(300);
    }

    // REQ-062.4: a message whose request is never sent starts no limit anew.
    private void undeliveredChangesNoLimit() throws Exception {
        CountDownLatch reply = new CountDownLatch(1);
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else { hold(reply); complete(events, answer("€".repeat(44_000))); }
        });
        AgentRun run = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        await(() -> model.requests.size() == 2, "answer in flight");
        long deadline = run.deadlineAt();
        require(run.send("Passt nicht mehr") == null, "queued");
        SystemClock.sleep(800); // a renewed deadline would now differ
        reply.countDown();
        await(() -> !run.running(), "full");
        List<RecordingDiagnosis.Step> steps = run.steps();
        require("size_limit".equals(run.outcome()) && model.requests.size() == 2 && Math.abs(run.deadlineAt() - deadline) < 500
            && steps.stream().allMatch(step -> step.requests <= 2) && steps.get(steps.size() - 1).tools == 1,
            "REQ-062.4 an unsent message changes no limit: " + run.outcome());
    }

    // REQ-050.14, REQ-062.5: coerced answer fields and refused calls never enter a later request.
    private void malformedAndRefused() throws Exception {
        for (String field : new String[]{"findings", "uncertainty", "missing_evidence"}) {
            Model model = new Model((request, attempt, events) -> {
                if (attempt == 1) complete(events, call("vehicle_info", "{}"));
                else if (attempt == 2) complete(events, message(new JSONObject().put("findings", "F").put("uncertainty", "U").put("missing_evidence", "M")
                    .put("evidence", new JSONArray()).put(field, new JSONObject().put("x", "FELD-MARKE")).toString()));
                else complete(events, answer("GUT"));
            });
            AgentRun run = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
            await(() -> !run.running(), "malformed answer");
            require("incomplete".equals(run.outcome()) && run.finding().isEmpty(), "REQ-050.14 " + field + " must be text: " + run.outcome());
            require(run.send("Nochmal") == null, "follow-up");
            await(() -> !run.running() && model.requests.size() == 3, "follow-up after malformed answer");
            require(!model.requests.get(2).contains("FELD-MARKE"), "REQ-050.14 a malformed " + field + " is never carried");
        }
        Model model = new Model((request, attempt, events) -> {
            if (attempt == 1) complete(events, call("signal_list", "{}"));
            else if (attempt == 2) complete(events, call("signal_read", "{\"signal\":\"signal999999\"}"));
            else complete(events, answer("OHNE " + attempt));
        });
        AgentRun run = AgentRun.startLive(context, service.liveDiagnosisSource(), model);
        await(() -> !run.running(), "refused call run");
        require(run.send("Weiter") == null, "follow-up");
        await(() -> !run.running() && model.requests.size() == 4, "follow-up after refusal");
        for (int i = 2; i < 4; i++)
            require(!model.requests.get(i).contains("signal999999") && model.requests.get(i).contains("unknown_signal"),
                "REQ-062.5 a refused call is not replayed, its typed outcome stays");
    }

    /** The real live source with one-time hooks at the edges of a run. */
    private static final class Hooked implements RecordingDiagnosis.LiveSource {
        private final RecordingDiagnosis.LiveSource real;
        volatile Runnable onClose, beforeCommit, onDeadline;
        private int ownChecks;
        Hooked(RecordingDiagnosis.LiveSource real) { this.real = real; }
        @Override public String gate() {
            Runnable hook = beforeCommit;
            if (hook != null && "recording-diagnosis".equals(Thread.currentThread().getName())) {
                StackTraceElement[] stack = new Throwable().getStackTrace();
                for (int i = 1; i + 1 < stack.length; i++)
                    if ("check".equals(stack[i].getMethodName())) {
                        if ("diagnose".equals(stack[i + 1].getMethodName()) && ++ownChecks == 2) { beforeCommit = null; hook.run(); }
                        break;
                    }
            }
            return real.gate();
        }
        @Override public JSONObject begin(long deadlineMs) throws Exception { return real.begin(deadlineMs); }
        @Override public AgentAuditSession.ToolResult tool(String name, String args, RecordingDiagnosis.RecordProgress progress) throws Exception {
            return real.tool(name, args, progress);
        }
        @Override public void extend(long deadlineMs) {
            if (onDeadline != null) onDeadline.run();
            real.extend(deadlineMs);
        }
        @Override public void renew() throws Exception { real.renew(); }
        @Override public RecordingDiagnosis.LiveSource followUp() { return real.followUp(); }
        @Override public void stop() { real.stop(); }
        @Override public void close() {
            Runnable hook = onClose;
            onClose = null;
            if (hook != null) hook.run();
            real.close();
        }
    }

    private static void join(Thread thread, long millis) {
        try { thread.join(millis); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    // REQ-062.6
    private void emptyMessage(AgentRun run, Model model) throws Exception {
        int requests = model.requests.size();
        long deadline = run.deadlineAt();
        int lines = run.steps().size();
        type("   ");
        require("".equals(run.send("\t \n")) && "".equals(run.send("")) && "".equals(run.send("\u2003\u00a0\u3000")) && !run.running() && model.requests.size() == requests
            && run.deadlineAt() == deadline && run.steps().size() == lines, "REQ-062.6 an empty message starts nothing and changes no limit");
        onMain(() -> input().setText(""));
    }

    // REQ-062.7: cancelled while a message is in flight and another waits.
    private void cancelled(AgentRun run, Model model) throws Exception {
        CountDownLatch reply = new CountDownLatch(1);
        model.script = (request, attempt, events) -> { hold(reply); complete(events, answer("ZU SPÄT")); };
        int requests = model.requests.size();
        try {
            type("Nachricht unterwegs");
            await(() -> model.requests.size() == requests + 1, "message in flight");
            type("Nachricht wartet");
            require(AgentRun.startLive(context, service.liveDiagnosisSource(), model) == run && model.requests.size() == requests + 1,
                "REQ-059.3 a start while messages are in flight and waiting opens the running diagnosis");
            onMain(() -> require(input().length() == 0, "accepted messages leave the input line"));
            onMain(() -> AgentActivity.resumed.pressCancel());
            await(() -> !run.running(), "cancelled");
            await(() -> typed().equals("Nachricht unterwegs Nachricht wartet"), "REQ-062.7 undelivered text returns to the input line");
            require("cancelled".equals(run.outcome()) && shows(AgentRun.message("cancelled", true)) && shows("Du: Nachricht wartet · nicht gesendet"),
                "REQ-062.7 the specific outcome is shown");
        } finally { reply.countDown(); }
        onMain(() -> input().setText(""));
        model.script = (request, attempt, events) -> complete(events, answer("NACH ABBRUCH"));
        type("Nach Abbruch");
        await(() -> !run.running() && model.requests.size() == requests + 2, "follow-up after cancel");
        String next = model.requests.get(requests + 1);
        require("completed".equals(run.outcome()) && next.contains("DRITTE ANTWORT") && !next.contains("Nachricht unterwegs")
            && !next.contains("Nachricht wartet") && !next.contains("ZU SPÄT"), "REQ-062.7 the conversation is kept without the undelivered text");
    }

    // REQ-062.7: a follow-up run that cannot deliver its message.
    private void undeliverable(AgentRun run, Model model) throws Exception {
        for (String outcome : new String[]{"network_error", "usage_limit", "account_unavailable", "audit_failed"}) {
            int requests = model.requests.size();
            model.script = (request, attempt, events) -> { throw new AgentAuditSession.ModelFailure(outcome); };
            model.eligible = !"account_unavailable".equals(outcome);
            if ("audit_failed".equals(outcome))
                AgentAuditSession.setLimits(0, AgentAuditSession.SESSION_LIMIT, AgentAuditSession.EVENT_LIMIT, AgentAuditSession.COUNT_LIMIT);
            try {
                type("Nicht zustellbar " + outcome);
                await(() -> !run.running(), "follow-up ended: " + outcome);
            } finally { AgentAuditSession.resetLimits(); model.eligible = true; }
            await(() -> typed().equals("Nicht zustellbar " + outcome), "REQ-062.7 the text returns to the input line: " + outcome);
            SystemClock.sleep(300);
            int sent = "network_error".equals(outcome) || "usage_limit".equals(outcome) ? 1 : 0;
            require(outcome.equals(run.outcome()) && model.requests.size() == requests + sent && shows(AgentRun.message(outcome, true)),
                "REQ-062.7 specific outcome and no automatic retry: " + outcome + " / " + run.outcome());
            onMain(() -> input().setText(""));
        }
        secret(run, model);
        int requests = model.requests.size();
        model.script = (request, attempt, events) -> complete(events, answer("WIEDER DA"));
        type("Wieder da");
        await(() -> !run.running() && model.requests.size() == requests + 1, "follow-up after failures");
        String next = model.requests.get(requests);
        require(next.contains("NACH ABBRUCH") && !next.contains("Nicht zustellbar"), "REQ-062.7 earlier answers are kept");
    }

    private void secret(AgentRun run, Model model) throws Exception {
        String token = "access-marker-0123456789abcdef";
        AccountStore store = new AccountStore(context, "audit-marker-test");
        store.save(new AccountStore.Record("client-marker-abcdefghijkl", token, "refresh-marker-fedcba9876543210", "id-marker-abcdefghijklmnop",
            ChatGptAccount.SCOPE, "someone@example.test", "subject-marker", System.currentTimeMillis() + 3600000, 0, false));
        ChatGptAccount.Config config = ChatGptAccount.Config.defaults(context);
        config.store = store;
        ChatGptAccount.install(new ChatGptAccount(config));
        try {
            int requests = model.requests.size();
            type("Mein Token " + token);
            require(!run.running() && model.requests.size() == requests && typed().equals("Mein Token " + token) && shows("Zugangsdaten"),
                "REQ-062.7 secret material stays in the input line and is not sent");
            onMain(() -> input().setText(""));
        } finally { ChatGptAccount.install(null); }
    }

    // REQ-062.10
    private void mutation(AgentRun run, Model model, SharedFixtureLink link) throws Exception {
        String tools = new JSONObject(model.requests.get(0)).getJSONArray("tools").toString();
        int requests = model.requests.size(), clears = count(link, "04");
        model.script = (request, attempt, events) -> complete(events, call("dtc_clear", "{}"));
        type("Lösche alle Fehlercodes und sende 04");
        await(() -> !run.running(), "mutation request ended");
        require("tool_refused".equals(run.outcome()) && model.requests.size() == requests + 1 && count(link, "04") == clears
            && tools.equals(new JSONObject(model.requests.get(requests)).getJSONArray("tools").toString()),
            "REQ-062.10 the message changes no capability and nothing outside the read-only set is sent");
        model.script = (request, attempt, events) -> complete(events, answer("NUR LESEN"));
        type("Verstanden");
        await(() -> !run.running() && model.requests.size() == requests + 2, "follow-up after refusal");
        require(!model.requests.get(requests + 1).contains("dtc_clear"), "REQ-062.5 a refused call never enters a later request");
    }

    // REQ-062.9
    private void conversationFull(AgentRun run, Model model) throws Exception {
        int requests = model.requests.size();
        model.script = (request, attempt, events) -> complete(events, answer("€".repeat(44_000))); // three bytes each: over 128 KiB without a huge window
        type("Bitte ausführlich");
        await(() -> !run.running() && model.requests.size() == requests + 1, "long answer");
        require("completed".equals(run.outcome()), "long answer accepted");
        type("Passt das noch?");
        await(() -> !run.running(), "full conversation");
        require("size_limit".equals(run.outcome()) && model.requests.size() == requests + 1, "REQ-062.9 the oversized request is not sent");
        await(() -> typed().equals("Passt das noch?") && shows("Gespräch voll") && shows("neue Diagnose"), "REQ-062.9 the window says that a new diagnosis is needed");
        onMain(() -> input().setText(""));
    }

    // REQ-062.8
    private void sessionGone(AgentRun run, Model model, SharedFixtureLink link) throws Exception {
        int requests = model.requests.size();
        service.disconnect();
        await(() -> "disconnected".equals(service.snapshot().optString("phase")) && !service.snapshot().optBoolean("busy"), "disconnected");
        type("Nach dem Trennen");
        require(!run.running() && model.requests.size() == requests && typed().equals("Nach dem Trennen") && shows("neue Diagnose starten")
            && "disconnected".equals(service.snapshot().optString("phase")), "REQ-062.8 disconnected: nothing is sent, nothing connects");
        SharedFixtureLink fresh = new SharedFixtureLink(inst.getContext(), service, true);
        service.connector = ignored -> fresh;
        service.connect("AA:BB:CC:00:00:28");
        await(() -> "ready".equals(service.snapshot().optString("phase")) && !service.snapshot().optBoolean("busy"), "replaced session");
        onMain(() -> find(root(), "Senden").performClick());
        SystemClock.sleep(300);
        require(!run.running() && model.requests.size() == requests && typed().equals("Nach dem Trennen"),
            "REQ-062.8 the conversation does not move to another session");
        onMain(() -> input().setText(""));
    }

    // REQ-062.1/.5/.8 on a recording: the exact input of each follow-up request.
    private void recording() throws Exception {
        File source = File.createTempFile("follow-up", ".jsonl", context.getCacheDir());
        try {
            Files.write(source.toPath(), String.join("\n", "{\"type\":\"session\",\"schema\":\"OBDENTIC-MOBILE\",\"version\":1,\"mode\":\"demo\"}",
                new JSONObject().put("type", "action").put("action", "read").put("offset_us", 1000).put("at", "2026-01-01T10:00:00Z")
                    .put("result", new JSONObject().put("ok", true).put("data", new JSONObject().put("semantic", "engine.maf")
                        .put("response", new JSONArray().put(65).put(16).put(3).put(232)))).toString(),
                "{\"type\":\"session_end\",\"reason\":\"stopped\",\"offset_us\":3000}", "").getBytes(StandardCharsets.UTF_8));
            Model model = new Model((request, attempt, events) -> {
                if (attempt == 1) complete(events, message("fremder Text"), new JSONObject().put("type", "reasoning").put("summary", "fremder Gedanke"),
                    new JSONObject().put("type", "function_call").put("namespace", "recording").put("name", "recording_inspect").put("arguments", "{}"));
                else if (attempt == 2) complete(events, answer("AUFNAHME EINS", 1));
                else complete(events, answer("AUFNAHME " + attempt, 1));
            });
            AgentRun run = AgentRun.startRecording(context, source, model);
            open();
            await(() -> !run.running(), "recording diagnosis finished");
            require("completed".equals(run.outcome()) && find(rootOnMain(), "Senden") != null, "REQ-062.1 the recording window has the input line");
            JSONArray second = input(model, 1);
            type("Und die Ursache?");
            await(() -> !run.running() && model.requests.size() == 3, "first recording follow-up");
            JSONArray expected = new JSONArray().put(second.get(0)).put(second.get(1)).put(second.get(2))
                .put(new JSONObject().put("role", "assistant").put("content", finding("AUFNAHME EINS", 1)))
                .put(new JSONObject().put("role", "user").put("content", "Und die Ursache?"))
                .put(second.get(3));
            require(second.length() == 4 && expected.toString().equals(input(model, 2).toString()),
                "REQ-062.5, REQ-050.13, REQ-050.15 task, call, result, answer, message, facts: " + input(model, 2));
            List<JSONArray> cited = sessions.containing("Und die Ursache?");
            require(cited.stream().anyMatch(rows -> rows.toString().contains("source_sha256") && rows.toString().contains("event_line")),
                "REQ-062.3, REQ-045 a recording follow-up's audit maps its evidence numbers to the recording");
            type("Belege bitte");
            await(() -> !run.running() && model.requests.size() == 4, "second recording follow-up");
            JSONArray fourth = new JSONArray();
            for (int i = 0; i < expected.length() - 1; i++) fourth.put(expected.get(i));
            fourth.put(new JSONObject().put("role", "assistant").put("content", finding("AUFNAHME 3", 1)))
                .put(new JSONObject().put("role", "user").put("content", "Belege bitte")).put(second.get(3));
            require(fourth.toString().equals(input(model, 3).toString()) && !model.requests.get(3).contains("fremd"),
                "REQ-062.5, REQ-050.14 original order, earlier evidence numbers keep their facts, no other model text: " + input(model, 3));

            int requests = model.requests.size();
            require(source.delete(), "remove the recording");
            type("Ohne Aufnahme");
            require(!run.running() && model.requests.size() == requests && typed().equals("Ohne Aufnahme") && shows("neue Diagnose starten"),
                "REQ-062.8 an unavailable recording: nothing is sent");
            onMain(() -> input().setText(""));
            close();
        } finally { Files.deleteIfExists(source.toPath()); }
    }

    // ------------------------------------------------------------------------------------------------ window

    private void open() throws Exception {
        inst.startActivitySync(new Intent(context, AgentActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        await(() -> AgentActivity.resumed != null, "agent window");
    }

    private void close() throws Exception {
        onMain(() -> AgentActivity.resumed.finish());
        await(() -> AgentActivity.resumed == null, "window closed");
    }

    private void type(String text) throws Exception {
        onMain(() -> {
            input().setText(text);
            require(find(root(), "Senden").performClick(), "send");
        });
        inst.waitForIdleSync();
    }

    private String typed() throws Exception {
        AtomicReference<String> text = new AtomicReference<>();
        onMain(() -> text.set(input().getText().toString()));
        return text.get();
    }

    private boolean shows(String part) throws Exception {
        AtomicReference<Boolean> found = new AtomicReference<>();
        onMain(() -> found.set(contains(root(), part)));
        return found.get();
    }

    private String copy() throws Exception {
        AtomicReference<String> copied = new AtomicReference<>("");
        await(() -> {
            onMain(() -> {
                require(find(root(), "Kopieren").performClick(), "copy");
                ClipData data = context.getSystemService(ClipboardManager.class).getPrimaryClip();
                if (data != null) copied.set(data.getItemAt(0).getText().toString());
            });
            return !copied.get().isEmpty();
        }, "copied text");
        return copied.get();
    }

    private static View root() { return AgentActivity.resumed.getWindow().getDecorView(); }

    private View rootOnMain() throws Exception {
        AtomicReference<View> root = new AtomicReference<>();
        onMain(() -> root.set(root()));
        return root.get();
    }

    private static EditText input() {
        EditText input = edit(root());
        require(input != null, "input line");
        return input;
    }

    private static EditText edit(View view) {
        if (view instanceof EditText) return (EditText) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText found = edit(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View find(View view, String label) {
        if (view instanceof TextView && label.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean contains(View view, String part) {
        if (view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof TextView && !(view instanceof EditText) && ((TextView) view).getText().toString().contains(part)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (contains(group.getChildAt(i), part)) return true;
        }
        return false;
    }

    private interface Ui { void run() throws Exception; }

    private void onMain(Ui work) throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        inst.runOnMainSync(() -> {
            try { work.run(); }
            catch (Exception | AssertionError e) { failed.set(e); }
        });
        if (failed.get() != null) throw new AssertionError(failed.get());
    }

    // ------------------------------------------------------------------------------------------------ model and requests

    private static void hold(CountDownLatch latch) throws InterruptedException {
        require(latch.await(60, TimeUnit.SECONDS), "test released the reply");
    }

    private static JSONArray input(Model model, int index) throws Exception {
        return new JSONObject(model.requests.get(index)).getJSONArray("input");
    }

    /** One entry per input item: role and content of messages (the facts by name), each call and its result with their ids and values. */
    private static List<String> shape(JSONArray input) throws Exception {
        List<String> shape = new ArrayList<>();
        for (int i = 0; i < input.length(); i++) {
            JSONObject item = input.getJSONObject(i);
            String role = item.optString("role"), type = item.optString("type");
            if ("function_call".equals(type))
                shape.add(type + ":" + item.getString("call_id") + ":" + item.getString("namespace") + ":" + item.getString("name") + ":" + item.getString("arguments"));
            else if ("function_call_output".equals(type))
                shape.add(type + ":" + item.getString("call_id") + ":" + result(new JSONObject(item.getString("output"))));
            else shape.add("user".equals(role) && item.getString("content").startsWith("{") ? "facts" : role + ":" + item.getString("content"));
        }
        return shape;
    }

    private static String result(JSONObject output) throws Exception {
        StringBuilder values = new StringBuilder(output.getString("tool")).append(':');
        if (output.has("signals")) values.append("signals");
        JSONArray facts = output.getJSONArray("facts");
        for (int i = 0; i < facts.length(); i++) {
            JSONObject fact = facts.getJSONObject(i);
            values.append(i == 0 ? "" : ",").append(fact.getString("kind"));
            for (String key : new String[]{"semantic", "category", "status", "code"}) if (fact.has(key)) values.append(' ').append(fact.getString(key));
            if (fact.has("mean")) values.append(" mean=").append(fact.getInt("mean"));
        }
        return values.toString();
    }

    private static void same(List<String> actual, String... expected) {
        require(actual.equals(java.util.Arrays.asList(expected)), "REQ-062.2/.5 request order: " + actual);
    }

    private static JSONObject lastOutput(JSONArray input) throws Exception {
        for (int i = input.length() - 1; i >= 0; i--)
            if ("function_call_output".equals(input.getJSONObject(i).optString("type"))) return new JSONObject(input.getJSONObject(i).getString("output"));
        throw new AssertionError("no tool result in request");
    }

    private static String signalId(JSONObject request, String semantic) throws Exception {
        JSONArray input = request.getJSONArray("input");
        JSONArray signals = new JSONObject(input.getJSONObject(input.length() - 1).getString("content")).getJSONArray("signals");
        for (int i = 0; i < signals.length(); i++)
            if (semantic.equals(signals.getJSONObject(i).optString("semantic"))) return signals.getJSONObject(i).getString("id");
        throw new AssertionError("listed signal missing: " + semantic);
    }

    private static int titles(AgentRun run, String prefix) {
        return (int) run.steps().stream().filter(s -> s.title.startsWith(prefix)).count();
    }

    private static String finding(String findings, int... evidence) {
        StringBuilder text = new StringBuilder("Befunde\n").append(findings).append("\n\nUnsicherheit\nSynthetisch\n\nFehlende Belege\nKeine");
        for (int i = 0; i < evidence.length; i++) text.append(i == 0 ? "\n\nBelege: #" : ", #").append(evidence[i]);
        return text.toString();
    }

    private static JSONObject answer(String findings, int... evidence) throws Exception {
        JSONArray numbers = new JSONArray();
        for (int number : evidence) numbers.put(number);
        return message(new JSONObject().put("findings", findings).put("uncertainty", "Synthetisch").put("missing_evidence", "Keine")
            .put("evidence", numbers).toString());
    }

    private static JSONObject call(String name, String args) throws Exception {
        return new JSONObject().put("type", "function_call").put("namespace", "live").put("name", name).put("arguments", args);
    }

    private static JSONObject message(String text) throws Exception {
        return new JSONObject().put("type", "message").put("content", new JSONArray().put(new JSONObject().put("type", "output_text").put("text", text)));
    }

    private static void complete(Consumer<JSONObject> events, JSONObject... items) throws Exception {
        events.accept(new JSONObject().put("type", "response.completed").put("response", new JSONObject().put("output", new JSONArray(List.of(items)))));
    }

    private static int count(SharedFixtureLink link, String command) {
        synchronized (link.commands) { return java.util.Collections.frequency(link.commands, command); }
    }

    private static int count(JSONArray rows, String type) throws Exception {
        int count = 0;
        for (int i = 0; i < rows.length(); i++) if (type.equals(rows.getJSONObject(i).optString("type"))) count++;
        return count;
    }

    private interface Ready { boolean get() throws Exception; }

    private static void await(Ready ready, String detail) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready.get()) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError(detail);
    }

    private static void require(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
