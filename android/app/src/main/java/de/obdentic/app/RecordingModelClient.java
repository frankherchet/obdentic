package de.obdentic.app;

import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.json.JSONObject;

/** One diagnosis-scoped Responses stream. Deadlines use SystemClock.elapsedRealtime(). */
public interface RecordingModelClient {
    /**
     * Check {@code beforeSend} immediately before writing the body; {@code dispatched} follows the flush and returns the
     * deadline of the response, which a follow-up message renews at that moment. {@code deadlineMs} applies up to there.
     */
    void stream(String exactJson, long deadlineMs, Runnable beforeSend, LongSupplier dispatched, Consumer<JSONObject> event) throws AgentAuditSession.ModelFailure;
    void cancel();
    boolean eligible();
    String model();
    /** The client for a further run of the same conversation; a cancelled client is not reused. */
    default RecordingModelClient next() { return this; }
}
