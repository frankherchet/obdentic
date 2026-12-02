package de.obdentic.app;

import java.util.function.Consumer;
import org.json.JSONObject;

/** One diagnosis-scoped Responses stream. Deadlines use SystemClock.elapsedRealtime(). */
public interface RecordingModelClient {
    /** Check {@code beforeSend} immediately before writing the body; {@code dispatched} follows the flush. */
    void stream(String exactJson, long deadlineMs, Runnable beforeSend, Runnable dispatched, Consumer<JSONObject> event) throws AgentAuditSession.ModelFailure;
    void cancel();
    boolean eligible();
    String model();
}
