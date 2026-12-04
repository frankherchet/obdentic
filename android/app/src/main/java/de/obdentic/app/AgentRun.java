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

    private static AgentRun current;

    private final RecordingDiagnosis run;
    private final boolean live;
    private final String source;
    private final long startedAt = SystemClock.elapsedRealtime();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<Integer, RecordingDiagnosis.Step> steps = new LinkedHashMap<>();
    private String outcome, finding = "";
    private JSONArray evidence = new JSONArray();
    private Listener listener;
    private volatile long deadlineAt, endedAt;

    private AgentRun(Context context, File recording, RecordingDiagnosis.LiveSource liveSource, RecordingModelClient model) {
        Context app = context.getApplicationContext();
        live = liveSource != null;
        source = live ? "aktuelle Live-Verbindung" : recording.getName();
        run = live ? RecordingDiagnosis.live(app, liveSource, model, true, this) : new RecordingDiagnosis(app, recording, model, true, this);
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

    public boolean live() { return live; }
    public String source() { return source; }
    public long startedAt() { return startedAt; }
    public synchronized boolean running() { return outcome == null; }
    public synchronized String outcome() { return outcome; }
    public synchronized String finding() { return finding; }
    public synchronized JSONArray evidence() { return evidence; }
    public synchronized List<RecordingDiagnosis.Step> steps() { return new ArrayList<>(steps.values()); }
    /** When the run's own deadline ends (elapsedRealtime), or 0 before it runs (recording: until the first request). */
    public long deadlineAt() { return deadlineAt; }
    /** Seconds the run has taken so far, frozen at its end. */
    public long elapsedSeconds() { long end = endedAt; return ((end == 0 ? SystemClock.elapsedRealtime() : end) - startedAt) / 1000; }
    public void cancel() { run.cancel(); }

    /** Attach a window; it first draws {@link #steps()} and then receives every later change on the main thread. */
    public synchronized void attach(Listener window) { listener = window; }
    public synchronized void detach(Listener window) { if (listener == window) listener = null; }

    @Override public void step(RecordingDiagnosis.Step step) {
        synchronized (this) { steps.put(step.id, step); }
        if (step.remainingMs >= 0) deadlineAt = SystemClock.elapsedRealtime() + step.remainingMs;
        main.post(() -> { Listener window; synchronized (this) { window = listener; } if (window != null) window.step(step); });
    }

    @Override public void finished(String status, String result, JSONArray found) {
        synchronized (this) {
            if (outcome != null) return;
            outcome = status; finding = result; evidence = found;
            endedAt = SystemClock.elapsedRealtime();
        }
        main.post(() -> { Listener window; synchronized (this) { window = listener; } if (window != null) window.finished(); });
    }

    /** The outcome as the user reads it. */
    static String message(String outcome, boolean live) {
        return switch (outcome) {
            case "completed" -> "Diagnose abgeschlossen";
            case "cancelled" -> "Diagnose abgebrochen";
            case "timeout" -> "Zeitlimit erreicht · keine vollständige Diagnose";
            case "request_limit", "tool_limit" -> "Anfrage- oder Werkzeuglimit erreicht · keine vollständige Diagnose";
            case "evidence_changed" -> "Belege sind nicht mehr aktuell · Diagnose bei Bedarf neu starten";
            case "size_limit" -> "Anfrage überschreitet 128 KiB · Diagnose beendet";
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
