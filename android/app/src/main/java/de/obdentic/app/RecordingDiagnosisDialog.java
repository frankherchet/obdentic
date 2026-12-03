package de.obdentic.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import org.json.JSONArray;
import org.json.JSONObject;

final class RecordingDiagnosisDialog implements RecordingDiagnosis.View {
    private final Activity activity;
    private final RecordingDiagnosis run;
    private final RecordingDiagnosis.LiveSource live;
    private final TextView status;
    private final LinearLayout content;
    private final AlertDialog dialog;
    private boolean done;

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
        ScrollView scroll = new ScrollView(activity);
        content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int inset = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        content.setPadding(inset, inset / 2, inset, inset / 2);
        scroll.addView(content);
        line(live == null ? "Aufnahme: " + source.getName() : "Quelle: aktuelle Live-Verbindung");
        status = line(live == null ? "Keine Fahrzeugverbindung. Die Fakten aus der Aufnahme gehen an ChatGPT."
            : "Schreibgeschützt. Die gelesenen Fakten gehen an ChatGPT.");
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        dialog = new AlertDialog.Builder(activity).setTitle(live == null ? "Aufnahme analysieren" : "Live-Diagnose")
            .setView(scroll)
            .setNegativeButton("Abbrechen", null).create();
        dialog.setOnDismissListener(ignored -> {
            if (!done) run.cancel();
        });
    }

    /** #410: opening is starting; the tap that opened the dialog is the consent to send the facts. */
    void show() {
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            if (done) { dialog.dismiss(); return; }
            v.setEnabled(false);
            status.setText("Diagnose wird abgebrochen …");
            run.cancel();
        });
        if (live != null) {
            String blocked = live.gate();
            if (blocked != null) { finished(blocked, "", new JSONArray()); return; }
        }
        run.start();
    }

    void close() { dialog.dismiss(); }

    @Override public void progress(String text) {
        activity.runOnUiThread(() -> { if (dialog.isShowing() && !done) status.setText(text); });
    }

    @Override public void finished(String outcome, String finding, JSONArray evidence) {
        activity.runOnUiThread(() -> {
            done = true;
            if (!dialog.isShowing()) return;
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
        });
    }

    private TextView line(String message) {
        TextView text = new TextView(activity);
        text.setText(message);
        int gap = Math.round(8 * activity.getResources().getDisplayMetrics().density);
        text.setPadding(0, gap, 0, gap);
        content.addView(text);
        return text;
    }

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
