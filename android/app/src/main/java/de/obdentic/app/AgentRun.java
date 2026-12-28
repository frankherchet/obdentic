package de.obdentic.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * #418: one ChatGPT diagnosis that lives in the app, not in a window. It keeps every step, so the agent window can be left
 * (home, other app, screen off) and reopened with the full history while the run goes on; only Abbrechen stops it.
 */
public final class AgentRun implements RecordingDiagnosis.View {
    /** The window that currently shows a run; called on the main thread. */
    public interface Listener {
        void step(RecordingDiagnosis.Step step);
        void finished();
    }

    /** REQ-062.1: the longest follow-up message. */
    static final int MESSAGE_LIMIT = 500;
    private static AgentRun current;

    private final Context context;
    private final boolean live;
    private final String source;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Conversation talk = new Conversation();
    private final LinkedHashMap<Integer, RecordingDiagnosis.Step> steps = new LinkedHashMap<>();
    /** The latest run of the conversation. */
    private volatile RecordingDiagnosis run;
    private String outcome, finding = "";
    /** The unsent content of the window's input line, including returned messages (REQ-062.7). */
    private String draft = "";
    private JSONArray evidence = new JSONArray();
    private Listener listener;
    private int requests, tools, number = 1;
    private volatile long startedAt = SystemClock.elapsedRealtime(), deadlineAt, endedAt;

    private AgentRun(Context context, File recording, RecordingDiagnosis.LiveSource liveSource, RecordingModelClient model) {
        this.context = context.getApplicationContext();
        live = liveSource != null;
        source = live ? "aktuelle Live-Verbindung" : recording.getName();
        run = live ? RecordingDiagnosis.live(this.context, liveSource, model, this, talk)
            : RecordingDiagnosis.recording(this.context, recording, model, this, talk);
    }

    /** The diagnosis still running, or the last one, or null. */
    public static synchronized AgentRun current() { return current; }

    /** One diagnosis at a time: while one runs, the request returns that one and starts nothing (REQ-059.3). */
    public static synchronized AgentRun startLive(Context context, RecordingDiagnosis.LiveSource source, RecordingModelClient model) {
        return start(context, null, source, model);
    }

    public static synchronized AgentRun startRecording(Context context, File recording, RecordingModelClient model) {
        return start(context, recording, null, model);
    }

    private static AgentRun start(Context context, File recording, RecordingDiagnosis.LiveSource source, RecordingModelClient model) {
        if (current != null && current.running()) return current;
        AgentRun created = new AgentRun(context, recording, source, model);
        current = created;
        if (source != null) {
            String blocked = source.gate();
            if (blocked != null) { created.finished(blocked, "", new JSONArray()); return created; }
        }
        created.run.start();
        return created;
    }

    /**
     * A follow-up message of the conversation (REQ-062): it waits for the next request of the running run, or starts a
     * further run. Returns null when it is accepted, "" when there is nothing to send, else why it stays in the input line.
     */
    public String send(String text) {
        if (text.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) return "";
        if (text.length() > MESSAGE_LIMIT) return "Höchstens " + MESSAGE_LIMIT + " Zeichen · Nachricht kürzen";
        if (AgentAuditPrivacy.containsSecret(text, ChatGptAccount.get(context).auditSecrets())) // reads storage: before the lock
            return "Die Nachricht enthält Zugangsdaten · nicht gesendet";
        synchronized (talk) { return admit(text); }
    }

    private String admit(String text) {
        boolean ended = outcome != null;
        if (ended) {
            if (run.sourceGone()) return (live ? "Die Live-Verbindung dieser Diagnose ist beendet" : "Die Aufnahme ist nicht mehr verfügbar")
                + " · bitte eine neue Diagnose starten";
            keepAnswer();
        }
        Conversation.Message message = talk.add(text);
        show(line(message, "Du (wartet): " + text, RecordingDiagnosis.Step.RUNNING));
        if (ended) followUp();
        return null;
    }

    public boolean live() { return live; }
    public String source() { return source; }
    public long startedAt() { return startedAt; }
    public boolean running() { synchronized (talk) { return outcome == null; } }
    /** Counts the runs of the conversation, from 1. */
    int number() { synchronized (talk) { return number; } }
    public String outcome() { synchronized (talk) { return outcome; } }
    public String finding() { synchronized (talk) { return finding; } }
    public JSONArray evidence() { synchronized (talk) { return evidence; } }
    public List<RecordingDiagnosis.Step> steps() { synchronized (talk) { return new ArrayList<>(steps.values()); } }
    /** Model requests and tool proposals counted against the current limits (REQ-058.4, REQ-062.4). */
    int requests() { synchronized (talk) { return requests; } }
    int tools() { synchronized (talk) { return tools; } }
    /** When the run's own deadline ends (elapsedRealtime), or 0 before it runs (recording: until the first request). */
    public long deadlineAt() { return deadlineAt; }
    /** Seconds the run has taken so far, frozen at its end. */
    public long elapsedSeconds() { long end = endedAt; return ((end == 0 ? SystemClock.elapsedRealtime() : end) - startedAt) / 1000; }
    /** Abbrechen. While a run only writes its end, it takes the waiting messages back; its finished answer stays. */
    public void cancel() {
        for (;;) {
            RecordingDiagnosis target;
            synchronized (talk) {
                if (outcome != null) return;
                if (talk.closing) {
                    giveBack();
                    announce();
                    return;
                }
                target = run;
            }
            if (target.cancel()) return; // else it decided to end meanwhile
        }
    }

    /** The window leaves: what was typed stays with the conversation. */
    void keepDraft(String typed) { synchronized (talk) { draft = join(draft, typed); } }
    /** The window takes over the input line, including returned messages. */
    String takeDraft() { synchronized (talk) { String taken = draft; draft = ""; return taken; } }

    /** Attach a window; it first draws {@link #steps()} and then receives every later change on the main thread. */
    public void attach(Listener window) { synchronized (talk) { listener = window; } }
    public void detach(Listener window) { synchronized (talk) { if (listener == window) listener = null; } }

    @Override public void step(RecordingDiagnosis.Step step) {
        synchronized (talk) { requests = step.requests; tools = step.tools; }
        if (step.remainingMs >= 0) deadlineAt = SystemClock.elapsedRealtime() + step.remainingMs;
        show(step);
    }

    @Override public void finished(String status, String result, JSONArray found) {
        synchronized (talk) { end(status, result, found); }
    }

    private void end(String status, String result, JSONArray found) {
        if (outcome != null) return;
        outcome = status; finding = result; evidence = found;
        talk.closing = false;
        endedAt = SystemClock.elapsedRealtime();
        if ("completed".equals(status) && talk.waiting()) { // REQ-062.2: sent while the run wrote its end
            keepAnswer();
            followUp();
            return;
        }
        giveBack();
        announce();
    }

    /** Messages without a reply go back to the input line (REQ-062.7). */
    private void giveBack() {
        String returned = "";
        for (Conversation.Message message : talk.undelivered()) {
            returned = join(returned, message.text);
            show(line(message, "Du: " + message.text + " · nicht gesendet", RecordingDiagnosis.Step.FAILED));
        }
        draft = join(returned, draft);
    }

    private void announce() {
        main.post(() -> { Listener window; synchronized (talk) { window = listener; } if (window != null) window.finished(); });
    }

    private void followUp() {
        number++;
        outcome = null; finding = ""; evidence = new JSONArray();
        startedAt = SystemClock.elapsedRealtime(); endedAt = 0; deadlineAt = 0; requests = tools = 0;
        run = run.followUp(this);
        run.start();
    }

    /** The end of the run before a follow-up becomes a line of the conversation, so it stays in view and in the copy. */
    private void keepAnswer() {
        boolean completed = "completed".equals(outcome);
        show(new RecordingDiagnosis.Step(talk.stepIds.incrementAndGet(), talk.elapsed(), -1, message(outcome, live), report(),
            completed ? RecordingDiagnosis.Step.DONE : RecordingDiagnosis.Step.WARNING, false, requests, tools, -1));
    }

    private RecordingDiagnosis.Step line(Conversation.Message message, String title, String state) {
        return new RecordingDiagnosis.Step(message.id, message.at, -1, title, "", state, false, requests, tools, -1);
    }

    private void show(RecordingDiagnosis.Step step) {
        synchronized (talk) { steps.put(step.id, step); }
        main.post(() -> { Listener window; synchronized (talk) { window = listener; } if (window != null) window.step(step); });
    }

    private static String join(String first, String second) {
        return first.isEmpty() ? second : second.isEmpty() ? first : first + " " + second;
    }

    /** The finding of the last run and its evidence, as the window shows them; empty without either. */
    String report() {
        synchronized (talk) { return describe(); }
    }

    private String describe() {
        StringBuilder report = new StringBuilder();
        if (!finding.isEmpty()) report.append("KI-Einschätzung · keine Messung\n").append(finding);
        if (evidence.length() > 0) report.append(report.length() == 0 ? "" : "\n\n").append(live ? "Belege in lokalen Aufnahmen" : "Belege in dieser Aufnahme");
        for (int i = 0; i < evidence.length(); i++) {
            JSONObject item = evidence.optJSONObject(i);
            if (item == null) continue;
            JSONObject capture = item.optJSONObject("capture");
            String location = !live ? "Ereigniszeile " + item.optInt("event_line")
                : capture == null ? "" : capture.optString("recording_ref") + " · Byte " + capture.optLong("offset");
            report.append("\n").append(label(item)).append(" · ").append(location);
        }
        return report.toString();
    }

    private static String label(JSONObject item) {
        String summary = item.optString("semantic", item.optString("code", item.optString("kind")));
        if (!item.isNull("value")) summary += " · " + item.optString("value") + " " + item.optString("unit");
        String freshness = item.optString("freshness");
        if (!freshness.isEmpty()) summary += " · " + ("stale".equals(freshness) ? "veraltet" : freshness);
        return "#" + item.optInt("number") + " " + summary;
    }

    /** The outcome as the user reads it. */
    static String message(String outcome, boolean live) {
        return switch (outcome) {
            case "completed" -> "Diagnose abgeschlossen";
            case "cancelled" -> "Diagnose abgebrochen";
            case "timeout" -> "Zeitlimit erreicht · keine vollständige Diagnose";
            case "request_limit", "tool_limit" -> "Anfrage- oder Werkzeuglimit erreicht · keine vollständige Diagnose";
            case "evidence_changed" -> "Belege sind nicht mehr aktuell · Diagnose bei Bedarf neu starten";
            case "size_limit" -> "Gespräch voll: Anfrage über 128 KiB nicht gesendet · bitte eine neue Diagnose starten";
            case "account_unavailable" -> "Kein berechtigtes ChatGPT-Konto verbunden · " + (live ? "Fahrzeugfunktionen bleiben verfügbar" : "lokales Replay bleibt verfügbar");
            case "network_error" -> "Verbindung zu ChatGPT unterbrochen · erneut versuchen";
            case "usage_limit" -> "ChatGPT-Nutzungslimit erreicht · später erneut versuchen";
            case "incomplete" -> "ChatGPT-Antwort unvollständig · erneut versuchen";
            case "knowledge_pin_mismatch" -> "Die Wissensrevision der Aufnahme stimmt nicht überein · Diagnose nicht gestartet";
            case "recording_unavailable" -> "Die gewählte Aufnahme ist nicht verfügbar · Aufnahme erneut wählen";
            case "tool_refused" -> "Werkzeuganfrage abgelehnt · Diagnose beendet";
            case "session_changed" -> "Live-Verbindung geändert · Diagnose bei Bedarf neu starten";
            case "busy" -> "Verbindung belegt · später erneut versuchen";
            case "capture_unavailable" -> "Keine Belegaufnahme verfügbar · Diagnose gestoppt";
            case "audit_failed" -> "Diagnoseprotokoll nicht verfügbar oder unvollständig · Protokollordner prüfen";
            default -> "ChatGPT-Diagnose fehlgeschlagen · keine vollständige Diagnose";
        };
    }
}
