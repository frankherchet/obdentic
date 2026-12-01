package de.obdentic.app;

import android.os.SystemClock;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import org.json.JSONObject;

/** Synthetic Responses streams only: no account, network or vehicle. */
public final class ChatGptRecordingModelAcceptance {
    private ChatGptRecordingModelAcceptance() {}

    public static void run() {
        ArrayList<JSONObject> received = new ArrayList<>();
        parse(": keepalive\n\nevent: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n"
            + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n", received);
        require(received.size() == 2 && "hi".equals(received.get(0).optString("delta")), "streamed event missing");
        received.clear();
        expect("usage_limit", "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"subscription_sharing_usage_limit_exceeded\"}}}\n\n", received);
        require(received.size() == 1, "failure event not delivered");
        received.clear();
        expect("incomplete", "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n", received);
        require(received.size() == 1, "partial evidence not delivered");
        expect("incomplete", "data: {\"type\":\"response.incomplete\"}\n\n", new ArrayList<>());
        try {
            ChatGptRecordingModel.parseSse(new InputStream() {
                @Override public int read() throws IOException { throw new IOException("synthetic disconnect"); }
            }, SystemClock.elapsedRealtime() + 10000, ignored -> {});
            throw new AssertionError("network failure accepted");
        } catch (AgentAuditSession.ModelFailure failure) {
            require("network_error".equals(failure.outcome), "wrong network outcome");
        }
        try {
            received.clear();
            AgentAuditSession.ModelFailure limited = ChatGptRecordingModel.httpFailure(429,
                new ByteArrayInputStream("Too many requests".getBytes(StandardCharsets.UTF_8)), received::add);
            require("usage_limit".equals(limited.outcome), "non-JSON 429 not classified");
            require(received.size() == 2 && received.get(0).optInt("status") == 429
                && "Too many requests".equals(received.get(1).optString("body")), "HTTP status precedes the audited body");
            received.clear();
            AgentAuditSession.ModelFailure interrupted = ChatGptRecordingModel.httpFailure(429, new InputStream() {
                @Override public int read() throws IOException { throw new IOException("incomplete error body"); }
            }, received::add);
            require("usage_limit".equals(interrupted.outcome) && received.size() == 1
                && received.get(0).optInt("status") == 429, "REQ-050.10 known 429 survives a lost error body");
            require("account_unavailable".equals(ChatGptRecordingModel.httpFailure(401,
                new ByteArrayInputStream(new byte[0]), ignored -> {}).outcome), "unauthorized not classified");
        } catch (Exception e) { throw new AssertionError(e); }
        expect("account_unavailable", "data: {\"type\":\"error\",\"error\":{\"code\":\"token_revoked\"}}\n\n", new ArrayList<>());
    }
    private static void parse(String s, ArrayList<JSONObject> received) {
        ChatGptRecordingModel.parseSse(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)),
            SystemClock.elapsedRealtime() + 10000, received::add);
    }
    private static void expect(String outcome, String s, ArrayList<JSONObject> received) {
        try { parse(s, received); throw new AssertionError("expected " + outcome); }
        catch (AgentAuditSession.ModelFailure failure) { require(outcome.equals(failure.outcome), "wrong outcome: " + failure.outcome); }
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
