package de.obdentic.app;

import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * #419: what the runs of one diagnosis share (REQ-062.3): the closed history, the facts with their evidence numbers and the
 * follow-up messages that are not delivered yet. It lives until the next one-tap start or the end of the process.
 *
 * <p>Its monitor is the one lock of the conversation, shared with {@link AgentRun} and taken on the main thread, so it is
 * never held across storage I/O. A run that decides to end says so under it ({@link #closing}); from then until its
 * outcome is reported no message is taken and a cancellation changes nothing.
 */
final class Conversation {
    static final class Message {
        /** Line of the activity list, and when it was sent, counted like every step from the start of the conversation. */
        final int id;
        final long at;
        final String text;
        Message(int id, long at, String text) { this.id = id; this.at = at; this.text = text; }
    }

    /** In order: validated calls with their closed results, shown answers and delivered messages; never other model text. */
    final JSONArray history = new JSONArray();
    final AtomicInteger stepIds = new AtomicInteger();
    final long startedAt = SystemClock.elapsedRealtime();
    final LiveDiagnosisFacts liveFacts = new LiveDiagnosisFacts();
    /** Recording diagnosis: kept after the first successful preflight, so a follow-up reads nothing again. */
    RecordingDiagnosisFacts facts;
    JSONObject recording, reference;
    String knowledgePin;
    boolean hasFacts;
    /** The running run has decided to end and is writing its audit; guarded by this. */
    boolean closing;
    /** Correlation ids the app assigns when the provider's is not echoable (REQ-050.14). */
    int assignedCallIds;
    private final ArrayList<Message> waiting = new ArrayList<>(), carried = new ArrayList<>();

    long elapsed() { return SystemClock.elapsedRealtime() - startedAt; }

    synchronized Message add(String text) {
        Message message = new Message(stepIds.incrementAndGet(), elapsed(), text);
        waiting.add(message);
        return message;
    }

    synchronized boolean waiting() { return !waiting.isEmpty(); }

    /** Appends the waiting messages to the history for the next request; {@link #delivered} or {@link #undelivered} ends that. */
    synchronized List<Message> deliver() throws JSONException {
        if (waiting.isEmpty()) return java.util.Collections.emptyList();
        List<Message> sending = new ArrayList<>(waiting);
        waiting.clear();
        for (Message message : sending) history.put(new JSONObject().put("role", "user").put("content", message.text));
        carried.addAll(sending);
        return sending;
    }

    /** A reply to the request arrived: what it carried stays in the conversation. */
    synchronized void delivered() { carried.clear(); }

    /** The run ended: the messages without a reply leave the history again and go back to the user (REQ-062.7). */
    synchronized List<Message> undelivered() {
        List<Message> returned = new ArrayList<>(carried);
        for (int i = 0; i < carried.size(); i++) history.remove(history.length() - 1);
        returned.addAll(waiting);
        carried.clear();
        waiting.clear();
        return returned;
    }

    /** An answer as the user saw it (REQ-062.5). */
    synchronized void answer(String finding) throws JSONException {
        history.put(new JSONObject().put("role", "assistant").put("content", finding));
    }

    /** The history in order, appended to the request input. */
    synchronized void appendTo(JSONArray input) throws JSONException {
        for (int i = 0; i < history.length(); i++) input.put(history.get(i));
    }
}
