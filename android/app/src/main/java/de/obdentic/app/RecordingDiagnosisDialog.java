package de.obdentic.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** #413: the diagnosis shows each step as it happens, one line per request or tool call, expandable for details. */
final class RecordingDiagnosisDialog implements RecordingDiagnosis.View {
    private final Activity activity;
    private final RecordingDiagnosis run;
    private final RecordingDiagnosis.LiveSource live;
    private final ScrollView scroll;
    private final TextView budget, status;
    private final LinearLayout content, steps;
    private final AlertDialog dialog;
    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<Integer, Row> rows = new LinkedHashMap<>();
    private long shownAt, deadlineAt;
    private int requests, tools;
    private boolean done;

    private static final class Row {
        final TextView title, detail;
        RecordingDiagnosis.Step step;
        boolean open;
        Row(TextView title, TextView detail) { this.title = title; this.detail = detail; }
    }

    RecordingDiagnosisDialog(Activity activity, File source) {
        this(activity, source, null);
    }

    RecordingDiagnosisDialog(Activity activity, RecordingDiagnosis.LiveSource live) {
        this(activity, null, live);
    }

    private RecordingDiagnosisDialog(Activity activity, File source, RecordingDiagnosis.LiveSource live) {
        this.activity = activity;
        this.live = live;
        RecordingModelClient model = new ChatGptRecordingModel(ChatGptAccount.get(activity));
        run = live == null ? new RecordingDiagnosis(activity, source, model, true, this)
            : RecordingDiagnosis.live(activity, live, model, true, this);
        scroll = new ScrollView(activity);
        content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int inset = dp(24);
        content.setPadding(inset, inset / 2, inset, inset / 2);
        scroll.addView(content);
        line(live == null ? "Aufnahme: " + source.getName() : "Quelle: aktuelle Live-Verbindung");
        line(live == null ? "Keine Fahrzeugverbindung. Die Fakten aus der Aufnahme gehen an ChatGPT."
            : "Schreibgeschützt. Die gelesenen Fakten gehen an ChatGPT.");
        budget = line("");
        budget.setTypeface(Typeface.MONOSPACE);
        steps = new LinearLayout(activity);
        steps.setOrientation(LinearLayout.VERTICAL);
        content.addView(steps);
        status = line("");
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        dialog = new AlertDialog.Builder(activity).setTitle(live == null ? "Aufnahme analysieren" : "Live-Diagnose")
            .setView(scroll)
            .setNeutralButton("Verlauf kopieren", null)
            .setNegativeButton("Abbrechen", null).create();
        dialog.setOnDismissListener(ignored -> {
            ticker.removeCallbacksAndMessages(null);
            if (!done) run.cancel();
        });
    }

    /** #410: opening is starting; the tap that opened the dialog is the consent to send the facts. */
    void show() {
        dialog.show();
        shownAt = SystemClock.elapsedRealtime();
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            if (done) { dialog.dismiss(); return; }
            v.setEnabled(false);
            status.setText("Diagnose wird abgebrochen …");
            run.cancel();
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> copy());
        tick();
        if (live != null) {
            String blocked = live.gate();
            if (blocked != null) { finished(blocked, "", new JSONArray()); return; }
        }
        run.start();
    }

    void close() { dialog.dismiss(); }

    @Override public void step(RecordingDiagnosis.Step step) {
        activity.runOnUiThread(() -> {
            if (!dialog.isShowing()) return;
            requests = step.requests; tools = step.tools;
            if (step.remainingMs >= 0) deadlineAt = SystemClock.elapsedRealtime() + step.remainingMs;
            Row row = rows.get(step.id);
            if (row == null) {
                TextView title = new TextView(activity), detail = new TextView(activity);
                title.setPadding(0, dp(6), 0, dp(2));
                detail.setTypeface(Typeface.MONOSPACE);
                detail.setTextSize(12);
                detail.setTextIsSelectable(true);
                detail.setPadding(dp(16), 0, 0, dp(6));
                Row created = new Row(title, detail);
                title.setOnClickListener(v -> {
                    if (created.step == null || !created.step.expandable || created.step.detail.isEmpty()) return;
                    created.open = !created.open;
                    render(created);
                });
                steps.addView(title);
                steps.addView(detail);
                rows.put(step.id, created);
                row = created;
            }
            row.step = step;
            render(row);
            updateBudget();
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    @Override public void finished(String outcome, String finding, JSONArray evidence) {
        activity.runOnUiThread(() -> {
            done = true;
            ticker.removeCallbacksAndMessages(null);
            if (!dialog.isShowing()) return;
            for (Row row : rows.values()) render(row); // still running steps now read as stopped
            updateBudget();
            status.setText(message(outcome, live != null));
            if (!finding.isEmpty()) {
                line("KI-Einschätzung · keine Messung");
                line(finding).setTextIsSelectable(true);
            }
            if (evidence.length() > 0) {
                line(live == null ? "Belege in dieser Aufnahme" : "Belege in lokalen Aufnahmen");
                for (int i = 0; i < evidence.length(); i++) {
                    JSONObject item = evidence.optJSONObject(i);
                    if (item == null) continue;
                    JSONObject capture = item.optJSONObject("capture");
                    String location = live == null ? "Ereigniszeile " + item.optInt("event_line")
                        : capture.optString("recording_ref") + " · Byte " + capture.optLong("offset");
                    line(label(item) + " · " + location).setTextIsSelectable(true);
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText("Schließen");
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void render(Row row) {
        RecordingDiagnosis.Step step = row.step;
        boolean stopped = done && RecordingDiagnosis.Step.RUNNING.equals(step.state);
        boolean expandable = step.expandable && !step.detail.isEmpty();
        row.title.setText(headline(step, stopped) + (expandable ? (row.open ? "  ▾" : "  ▸") : ""));
        row.title.setTextColor(color(step.state, stopped));
        boolean visible = !step.detail.isEmpty() && (!step.expandable || row.open);
        row.detail.setText(step.detail);
        row.detail.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** "12,3 s  ✓ Fahrzeuginfos lesen · 22 Standardsignale gemeldet (0,7 s)" */
    static String headline(RecordingDiagnosis.Step step, boolean stopped) {
        String mark = stopped ? "■" : switch (step.state) {
            case RecordingDiagnosis.Step.DONE -> "✓";
            case RecordingDiagnosis.Step.FAILED -> "✗";
            case RecordingDiagnosis.Step.WARNING -> "!";
            default -> "…";
        };
        String took = step.durationMs >= 0 && !RecordingDiagnosis.Step.WARNING.equals(step.state) ? " (" + seconds(step.durationMs) + ")" : "";
        return String.format(Locale.GERMANY, "%6s  %s %s%s", seconds(step.startedMs), mark, step.title, took);
    }

    private int color(String state, boolean stopped) {
        if (stopped) return 0xff9aa4b2;
        return switch (state) {
            case RecordingDiagnosis.Step.FAILED -> 0xffff8a80;
            case RecordingDiagnosis.Step.WARNING -> 0xffffca75;
            default -> status.getCurrentTextColor();
        };
    }

    private void tick() {
        updateBudget();
        if (!done) ticker.postDelayed(this::tick, 500);
    }

    /** Elapsed time since the start, the diagnosis's own remaining time once its deadline runs, and the used budgets. */
    private void updateBudget() {
        long now = SystemClock.elapsedRealtime(), elapsed = shownAt == 0 ? 0 : (now - shownAt) / 1000;
        String left = deadlineAt == 0 ? "Zeitlimit ab der ersten Anfrage" : "noch " + Math.max(0, (deadlineAt - now + 999) / 1000) + " s";
        budget.setText(String.format(Locale.GERMANY, "Laufzeit %d s · %s · Anfragen %d / %d · Werkzeuge %d / %d",
            elapsed, left, requests, RecordingDiagnosis.REQUESTS, tools, RecordingDiagnosis.PROPOSALS) + (done ? " · beendet" : ""));
    }

    private void copy() {
        StringBuilder all = new StringBuilder(budget.getText()).append('\n');
        for (Row row : rows.values()) {
            all.append(headline(row.step, done && RecordingDiagnosis.Step.RUNNING.equals(row.step.state))).append('\n');
            if (!row.step.detail.isEmpty()) all.append(row.step.detail).append("\n\n");
        }
        if (status.getText().length() > 0) all.append(status.getText()).append('\n');
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("OBDentic-Diagnose", all.toString()));
        Toast.makeText(activity, "Verlauf kopiert", Toast.LENGTH_SHORT).show();
    }

    private TextView line(String message) {
        TextView text = new TextView(activity);
        text.setText(message);
        text.setPadding(0, dp(8), 0, dp(8));
        content.addView(text);
        return text;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    private static String seconds(long millis) { return String.format(Locale.GERMANY, "%.1f s", millis / 1000.0); }

    private static String label(JSONObject item) {
        String summary = item.optString("semantic", item.optString("code", item.optString("kind")));
        if (!item.isNull("value")) summary += " · " + item.optString("value") + " " + item.optString("unit");
        String freshness = item.optString("freshness");
        if (!freshness.isEmpty()) summary += " · " + ("stale".equals(freshness) ? "veraltet" : freshness);
        return "#" + item.optInt("number") + " " + summary;
    }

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
