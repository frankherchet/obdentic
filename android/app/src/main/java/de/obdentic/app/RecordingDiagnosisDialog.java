package de.obdentic.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.json.JSONArray;
import org.json.JSONObject;

final class RecordingDiagnosisDialog implements RecordingDiagnosis.View {
    private final Activity activity;
    private final RecordingDiagnosis run;
    private final RecordingDiagnosis.LiveSource live;
    private final TextView status;
    private final EditText question;
    private final LinearLayout content;
    private final AlertDialog dialog;
    private final java.util.ArrayList<String> previews = new java.util.ArrayList<>();
    private AlertDialog choice;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable checkStationary = this::checkStationary;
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
        status = line(live == null ? "Keine Fahrzeugverbindung. ChatGPT erhält erst nach deiner Freigabe Daten."
            : "Schreibgeschützte Diagnose im Stand. ChatGPT erhält erst nach deiner Freigabe Daten.");
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        question = new EditText(activity);
        question.setSingleLine(true);
        question.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        question.setHint(RecordingDiagnosis.QUESTION);
        content.addView(question);
        dialog = new AlertDialog.Builder(activity).setTitle(live == null ? "Aufnahme analysieren" : "Live-Diagnose")
            .setView(scroll)
            .setPositiveButton("Diagnose starten", null).setNegativeButton("Abbrechen", null).create();
        dialog.setOnDismissListener(ignored -> {
            handler.removeCallbacks(checkStationary);
            if (!done) run.cancel();
            if (choice != null) choice.dismiss();
        });
    }

    void show() {
        dialog.show();
        if (live != null) dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (live != null) {
                String blocked = live.gate();
                if (blocked != null) { finished(blocked, "", new JSONArray()); return; }
            }
            if (!run.start(question.getText().toString().trim())) {
                question.setError("Tippe „" + RecordingDiagnosis.QUESTION + "“.");
                return;
            }
            question.setEnabled(false);
            v.setVisibility(View.GONE);
            hideKeyboard();
        });
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            if (done || question.isEnabled()) { dialog.dismiss(); return; }
            v.setEnabled(false);
            status.setText("Diagnose wird abgebrochen …");
            run.cancel();
        });
        if (live != null) checkStationary();
    }

    private void checkStationary() {
        if (!dialog.isShowing() || done || !question.isEnabled()) return;
        String blocked = live.gate();
        if (blocked != null) {
            run.cancel();
            finished(blocked, "", new JSONArray());
        } else handler.postDelayed(checkStationary, 200);
    }

    private void hideKeyboard() {
        android.view.inputmethod.InputMethodManager keyboard = activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
        keyboard.hideSoftInputFromWindow(question.getWindowToken(), 0);
    }

    void close() { dialog.dismiss(); }

    @Override public void progress(String text) {
        activity.runOnUiThread(() -> { if (dialog.isShowing() && !done) status.setText(text); });
    }

    @Override public boolean approve(String exactRequest) throws InterruptedException {
        CompletableFuture<Boolean> answer = new CompletableFuture<>();
        activity.runOnUiThread(() -> {
            if (!dialog.isShowing() || done || (live != null && live.gate() != null)) { answer.complete(false); return; }
            previews.add(exactRequest);
            choice = preview("Daten an ChatGPT senden?", exactRequest)
                .setPositiveButton("Diese Anfrage senden", (d, w) -> answer.complete(true))
                .setNegativeButton("Nicht senden", (d, w) -> answer.complete(false)).create();
            choice.setOnDismissListener(d -> answer.complete(false));
            choice.show();
        });
        return await(answer);
    }

    private AlertDialog.Builder preview(String title, String exactRequest) {
        TextView text = new TextView(activity);
        text.setTextIsSelectable(true);
        try { text.setText(new JSONObject(exactRequest).toString(2)); }
        catch (org.json.JSONException invalid) { text.setText(exactRequest); }
        ScrollView scroll = new ScrollView(activity);
        int padding = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        scroll.setPadding(padding, 0, padding, 0);
        scroll.addView(text);
        return new AlertDialog.Builder(activity).setTitle(title).setView(scroll);
    }

    @Override public Set<Integer> reduce(JSONArray evidence) throws InterruptedException {
        CompletableFuture<Set<Integer>> answer = new CompletableFuture<>();
        activity.runOnUiThread(() -> {
            if (!dialog.isShowing() || done || (live != null && live.gate() != null)) { answer.complete(null); return; }
            CharSequence[] labels = new CharSequence[evidence.length()];
            for (int i = 0; i < labels.length; i++) labels[i] = label(evidence.optJSONObject(i));
            Set<Integer> selected = new HashSet<>();
            choice = new AlertDialog.Builder(activity).setTitle("Anfrage zu groß · weniger Belege wählen")
                .setMultiChoiceItems(labels, null, (d, i, checked) -> {
                    int number = evidence.optJSONObject(i).optInt("number");
                    if (checked) selected.add(number); else selected.remove(number);
                }).setPositiveButton("Neue Vorschau", (d, w) -> answer.complete(selected))
                .setNegativeButton("Abbrechen", (d, w) -> answer.complete(null)).create();
            choice.setOnDismissListener(d -> answer.complete(null));
            choice.show();
        });
        return await(answer);
    }

    private static <T> T await(CompletableFuture<T> value) throws InterruptedException {
        try { return value.get(); }
        catch (ExecutionException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override public void finished(String outcome, String finding, JSONArray evidence) {
        activity.runOnUiThread(() -> {
            done = true;
            if (choice != null) choice.dismiss();
            if (!dialog.isShowing()) return;
            status.setText(message(outcome, live != null));
            hideKeyboard();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setVisibility(View.GONE);
            question.setVisibility(View.GONE);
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
            if (!previews.isEmpty()) {
                line("Anfragevorschauen");
                for (int i = 0; i < previews.size(); i++) {
                    int index = i;
                    android.widget.Button button = new android.widget.Button(activity);
                    button.setText("Anfrage " + (i + 1) + " ansehen");
                    button.setOnClickListener(v -> {
                        choice = preview("Anfrage " + (index + 1), previews.get(index)).setPositiveButton("Schließen", null).create();
                        choice.show();
                    });
                    content.addView(button);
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
            case "size_limit" -> "Anfrage überschreitet 128 KiB · wähle beim nächsten Versuch weniger Belege";
            case "account_unavailable" -> "Kein berechtigtes ChatGPT-Konto verbunden · " + (live ? "Fahrzeugfunktionen bleiben verfügbar" : "lokales Replay bleibt verfügbar");
            case "disclosure_denied" -> "Keine weiteren Daten gesendet · " + (live ? "Fahrzeugfunktionen bleiben verfügbar" : "lokales Replay bleibt verfügbar");
            case "network_error" -> "Verbindung zu ChatGPT unterbrochen · erneut versuchen";
            case "usage_limit" -> "ChatGPT-Nutzungslimit erreicht · später erneut versuchen";
            case "incomplete" -> "ChatGPT-Antwort unvollständig · erneut versuchen";
            case "knowledge_pin_mismatch" -> "Die Wissensrevision der Aufnahme stimmt nicht überein · Diagnose nicht gestartet";
            case "recording_unavailable" -> "Die gewählte Aufnahme ist nicht verfügbar · Aufnahme erneut wählen";
            case "tool_refused" -> "Werkzeuganfrage abgelehnt · Diagnose beendet";
            case "stationary_required" -> "Diagnose gestoppt · aktuelle Messung von 0 km/h erforderlich";
            case "session_changed" -> "Live-Verbindung geändert · Diagnose bei Bedarf neu starten";
            case "busy" -> "Verbindung belegt · später erneut versuchen";
            case "capture_unavailable" -> "Keine Belegaufnahme verfügbar · Diagnose gestoppt";
            case "audit_failed" -> "Diagnoseprotokoll nicht verfügbar oder unvollständig · Protokollordner prüfen";
            default -> "ChatGPT-Diagnose fehlgeschlagen · keine vollständige Diagnose";
        };
    }
}
