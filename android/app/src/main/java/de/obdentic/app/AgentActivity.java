package de.obdentic.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.HashMap;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * #418: the ChatGPT diagnosis in its own full-screen window, styled like a terminal: one line per request and tool call,
 * expandable details, streamed text, budgets. The run lives in {@link AgentRun}; leaving this window does not stop it.
 */
public final class AgentActivity extends Activity implements AgentRun.Listener {
    /** The window in front, for the acceptance checks; null when none is shown. */
    public static volatile AgentActivity resumed;

    private static final int BACKGROUND = 0xff0d1117, TEXT = 0xffc9d1d9, MUTED = 0xff8b949e, OK = 0xff7ee787,
        FAIL = 0xffff7b72, WARN = 0xffe3b341, ACCENT = 0xff79c0ff;
    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final HashMap<Integer, Row> rows = new HashMap<>();
    private AgentRun run;
    private ScrollView scroll;
    private LinearLayout lines;
    private TextView header, outcome;
    private Button cancel;
    private boolean outcomeShown;

    private static final class Row {
        final TextView title, detail;
        RecordingDiagnosis.Step step;
        boolean open;
        Row(TextView title, TextView detail) { this.title = title; this.detail = detail; }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        run = AgentRun.current();
        if (run == null) { finish(); return; }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);
        root.setFitsSystemWindows(true);
        header = text(MUTED, 12);
        header.setPadding(dp(12), dp(10), dp(12), dp(6));
        root.addView(header);
        scroll = new ScrollView(this);
        lines = new LinearLayout(this);
        lines.setOrientation(LinearLayout.VERTICAL);
        lines.setPadding(dp(12), dp(4), dp(12), dp(12));
        scroll.addView(lines);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.END);
        bar.setPadding(dp(8), dp(4), dp(8), dp(8));
        cancel = button("Abbrechen", v -> { v.setEnabled(false); run.cancel(); });
        bar.addView(button("Kopieren", v -> copy()));
        bar.addView(cancel);
        bar.addView(button("Schließen", v -> finish()));
        root.addView(bar);
        setContentView(root);
        TextView banner = text(ACCENT, 13);
        banner.setText("ChatGPT-Diagnose · " + run.source() + (run.live() ? " · nur lesen" : " · ohne Fahrzeugverbindung"));
        lines.addView(banner);
        outcome = text(TEXT, 13);
        lines.addView(outcome);
    }

    @Override protected void onResume() {
        super.onResume();
        if (run == null) return;
        resumed = this;
        run.attach(this);
        for (RecordingDiagnosis.Step step : run.steps()) step(step);
        if (!run.running()) finished();
        tick();
    }

    @Override protected void onPause() {
        if (resumed == this) resumed = null;
        if (run != null) run.detach(this);
        ticker.removeCallbacksAndMessages(null);
        super.onPause();
    }

    /** Abbrechen ends the run; everything else (back, home, screen off) only hides the window (REQ-059.2). */
    public boolean running() { return run != null && run.running(); }
    public void pressCancel() { if (cancel.isEnabled()) cancel.performClick(); }

    @Override public void step(RecordingDiagnosis.Step step) {
        Row row = rows.get(step.id);
        if (row == null) {
            TextView title = text(TEXT, 13), detail = text(MUTED, 12);
            title.setPadding(0, dp(3), 0, dp(1));
            detail.setPadding(dp(18), 0, 0, dp(4));
            detail.setTextIsSelectable(true);
            Row created = new Row(title, detail);
            title.setOnClickListener(v -> {
                if (created.step == null || !created.step.expandable || created.step.detail.isEmpty()) return;
                created.open = !created.open;
                render(created);
            });
            int at = lines.indexOfChild(outcome);
            lines.addView(title, at);
            lines.addView(detail, at + 1);
            rows.put(step.id, created);
            row = created;
        }
        row.step = step;
        render(row);
        updateHeader();
        follow();
    }

    @Override public void finished() {
        ticker.removeCallbacksAndMessages(null);
        for (Row row : rows.values()) render(row);
        updateHeader();
        cancel.setEnabled(false);
        if (outcomeShown) return;
        outcomeShown = true;
        StringBuilder end = new StringBuilder("\n").append(AgentRun.message(run.outcome(), run.live()));
        if (!run.finding().isEmpty()) end.append("\n\nKI-Einschätzung · keine Messung\n").append(run.finding());
        JSONArray evidence = run.evidence();
        if (evidence.length() > 0) end.append(run.live() ? "\n\nBelege in lokalen Aufnahmen" : "\n\nBelege in dieser Aufnahme");
        for (int i = 0; i < evidence.length(); i++) {
            JSONObject item = evidence.optJSONObject(i);
            if (item == null) continue;
            JSONObject capture = item.optJSONObject("capture");
            String location = !run.live() ? "Ereigniszeile " + item.optInt("event_line")
                : capture == null ? "" : capture.optString("recording_ref") + " · Byte " + capture.optLong("offset");
            end.append("\n").append(label(item)).append(" · ").append(location);
        }
        outcome.setText(end);
        outcome.setTextColor("completed".equals(run.outcome()) ? OK : WARN);
        outcome.setTextIsSelectable(true);
        follow();
    }

    private void render(Row row) {
        RecordingDiagnosis.Step step = row.step;
        boolean stopped = !run.running() && RecordingDiagnosis.Step.RUNNING.equals(step.state);
        boolean expandable = step.expandable && !step.detail.isEmpty();
        row.title.setText(headline(step, stopped) + (expandable ? (row.open ? "  ▾" : "  ▸") : ""));
        row.title.setTextColor(stopped ? MUTED : switch (step.state) {
            case RecordingDiagnosis.Step.DONE -> OK;
            case RecordingDiagnosis.Step.FAILED -> FAIL;
            case RecordingDiagnosis.Step.WARNING -> WARN;
            default -> TEXT;
        });
        boolean visible = !step.detail.isEmpty() && (!step.expandable || row.open);
        row.detail.setText(step.detail);
        row.detail.setTextColor(step.expandable ? MUTED : TEXT);
        row.detail.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** "  12,3 s  ✓ Fahrzeuginfos lesen · 22 Standardsignale gemeldet (0,7 s)" */
    static String headline(RecordingDiagnosis.Step step, boolean stopped) {
        String mark = stopped ? "■" : switch (step.state) {
            case RecordingDiagnosis.Step.DONE -> "✓";
            case RecordingDiagnosis.Step.FAILED -> "✗";
            case RecordingDiagnosis.Step.WARNING -> "!";
            default -> "●";
        };
        String took = step.durationMs >= 0 && !RecordingDiagnosis.Step.WARNING.equals(step.state) ? " (" + seconds(step.durationMs) + ")" : "";
        return String.format(Locale.GERMANY, "%7s  %s %s%s", seconds(step.startedMs), mark, step.title, took);
    }

    private void tick() {
        updateHeader();
        if (run.running()) ticker.postDelayed(this::tick, 500);
    }
    /** Elapsed time, the run's own remaining time once its deadline runs, and the used budgets (REQ-058.4). */
    private void updateHeader() {
        RecordingDiagnosis.Step last = null;
        for (Row row : rows.values()) if (last == null || row.step.id > last.id) last = row.step;
        long now = SystemClock.elapsedRealtime(), elapsed = run.elapsedSeconds(), deadline = run.deadlineAt();
        String left = deadline == 0 ? "Zeitlimit ab der ersten Anfrage" : "noch " + format(Math.max(0, deadline - now) / 1000);
        header.setText(String.format(Locale.GERMANY, "Laufzeit %s · %s · Anfragen %d/%d · Werkzeuge %d/%d%s",
            format(elapsed), left, last == null ? 0 : last.requests, RecordingDiagnosis.REQUESTS,
            last == null ? 0 : last.tools, RecordingDiagnosis.PROPOSALS, run.running() ? "" : " · beendet"));
    }

    private void copy() {
        StringBuilder all = new StringBuilder(header.getText()).append('\n');
        for (RecordingDiagnosis.Step step : run.steps()) {
            all.append(headline(step, !run.running() && RecordingDiagnosis.Step.RUNNING.equals(step.state))).append('\n');
            if (!step.detail.isEmpty()) all.append(step.detail).append("\n\n");
        }
        all.append(outcome.getText()).append('\n');
        ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("OBDentic-Diagnose", all.toString()));
        Toast.makeText(this, "Verlauf kopiert", Toast.LENGTH_SHORT).show();
    }

    private void follow() { scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN)); }

    private TextView text(int color, int size) {
        TextView view = new TextView(this);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    private Button button(String label, View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setOnClickListener(action);
        return button;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private static String seconds(long millis) { return String.format(Locale.GERMANY, "%.1f s", millis / 1000.0); }
    private static String format(long seconds) { return seconds >= 60 ? (seconds / 60) + ":" + String.format(Locale.ROOT, "%02d", seconds % 60) + " min" : seconds + " s"; }

    private static String label(JSONObject item) {
        String summary = item.optString("semantic", item.optString("code", item.optString("kind")));
        if (!item.isNull("value")) summary += " · " + item.optString("value") + " " + item.optString("unit");
        String freshness = item.optString("freshness");
        if (!freshness.isEmpty()) summary += " · " + ("stale".equals(freshness) ? "veraltet" : freshness);
        return "#" + item.optInt("number") + " " + summary;
    }
}
