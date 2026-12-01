package de.obdentic.app;

import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

/** Direct ChatGPT-plan Responses transport; one instance belongs to one diagnosis. */
public final class ChatGptRecordingModel implements RecordingModelClient {
    private static final String ENDPOINT = "https://api.openai.com/v1/responses";
    private static final String MODEL = "gpt-6.1-sol"; // ADR 0005 and direct-flow example
    private static final int MAX_EVENT = 2 * 1024 * 1024;
    private final ChatGptAccount account;
    private volatile boolean cancelled;
    private volatile HttpsURLConnection connection;

    public ChatGptRecordingModel(ChatGptAccount account) { this.account = account; }
    @Override public String model() { return MODEL; }
    @Override public boolean eligible() {
        ChatGptAccount.Snapshot snapshot = account.snapshot();
        return snapshot.status == ChatGptAccount.Status.CONNECTED && snapshot.phase != ChatGptAccount.Phase.DISCONNECTING;
    }
    @Override public void cancel() {
        cancelled = true;
        HttpsURLConnection active = connection;
        if (active != null) new Thread(active::disconnect, "cancel-recording-model").start();
    }

    private void check(long deadlineMs) {
        if (cancelled) throw failure("cancelled");
        if (SystemClock.elapsedRealtime() >= deadlineMs) throw failure("timeout");
    }
    private static AgentAuditSession.ModelFailure failure(String outcome) { return new AgentAuditSession.ModelFailure(outcome); }

    @Override public void stream(String exactJson, long deadlineMs, Runnable dispatched, Consumer<JSONObject> event) {
        check(deadlineMs);
        if (!eligible()) throw failure("account_unavailable");
        // This may refresh the account token; never acquire it during eligibility or preview.
        ChatGptAccount.Token token = account.accessToken();
        check(deadlineMs);
        if (token.value == null) throw failure(token.failure == ChatGptAccount.Failure.UNREACHABLE ? "network_error" : "account_unavailable");
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        HttpsURLConnection active = null;
        try {
            active = (HttpsURLConnection) new URL(ENDPOINT).openConnection();
            active.setInstanceFollowRedirects(false);
            active.setRequestMethod("POST");
            active.setDoOutput(true);
            active.setRequestProperty("Authorization", "Bearer " + token.value);
            active.setRequestProperty("Content-Type", "application/json");
            active.setRequestProperty("Accept", "text/event-stream");
            byte[] body = exactJson.getBytes(StandardCharsets.UTF_8);
            active.setFixedLengthStreamingMode(body.length);
            int remaining = (int) Math.min(Integer.MAX_VALUE, Math.max(1, deadlineMs - SystemClock.elapsedRealtime()));
            active.setConnectTimeout(remaining);
            active.setReadTimeout(remaining);
            final HttpsURLConnection request = active;
            connection = active;
            check(deadlineMs);
            timer.schedule(request::disconnect, remaining, TimeUnit.MILLISECONDS);
            OutputStream output = active.getOutputStream();
            try (OutputStream out = output) {
                check(deadlineMs);
                out.write(body);
                out.flush();
                dispatched.run();
            }
            check(deadlineMs);
            int status = active.getResponseCode();
            check(deadlineMs);
            if (status != HttpURLConnection.HTTP_OK) {
                JSONObject payload = errorPayload(active.getErrorStream());
                event.accept(new JSONObject().put("type", "http_error").put("status", status).put("body", payload));
                JSONObject error = payload.optJSONObject("error");
                String code = error == null ? "" : error.optString("code");
                check(deadlineMs);
                throw failure(isUsageLimit(code) || status == 429 ? "usage_limit" : "provider_error");
            }
            try (InputStream in = active.getInputStream()) {
                parse(in, deadlineMs, event, () -> check(deadlineMs));
            }
            check(deadlineMs);
        } catch (SocketTimeoutException e) {
            check(deadlineMs);
            throw failure("timeout");
        } catch (IOException e) {
            check(deadlineMs);
            throw failure("network_error");
        } catch (JSONException e) {
            throw failure("provider_error");
        } finally {
            timer.shutdownNow();
            connection = null;
            if (active != null) active.disconnect();
        }
    }

    private static boolean isUsageLimit(String code) {
        return "subscription_sharing_usage_limit_exceeded".equals(code)
            || "subscription_sharing_usage_unavailable".equals(code)
            || "rate_limit_exceeded".equals(code) || "insufficient_quota".equals(code);
    }
    private static JSONObject errorPayload(InputStream in) throws IOException, JSONException {
        if (in == null) return new JSONObject();
        try (InputStream input = in) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1;) {
                if (bytes.size() + n > MAX_EVENT) throw failure("incomplete");
                bytes.write(buffer, 0, n);
            }
            if (bytes.size() == 0) return new JSONObject();
            return new JSONObject(bytes.toString(StandardCharsets.UTF_8.name()));
        }
    }

    /** Socket-independent SSE decoding, also usable by synthetic clients and instrumentation. */
    public static void parseSse(InputStream in, long deadlineMs, Consumer<JSONObject> event) {
        try { parse(in, deadlineMs, event, () -> {
            if (SystemClock.elapsedRealtime() >= deadlineMs) throw failure("timeout");
        }); } catch (IOException e) { throw failure("network_error"); }
    }
    private static void parse(InputStream in, long deadlineMs, Consumer<JSONObject> event, Runnable check) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder data = new StringBuilder();
        String line;
        while (true) {
            check.run();
            line = reader.readLine();
            check.run();
            if (line == null) throw failure("incomplete");
            if (line.isEmpty()) {
                if (data.length() == 0) continue;
                String payload = data.toString();
                data.setLength(0);
                if ("[DONE]".equals(payload)) throw failure("incomplete");
                JSONObject item;
                try { item = new JSONObject(payload); }
                catch (JSONException e) { throw failure("incomplete"); }
                check.run();
                event.accept(item);
                check.run();
                String type = item.optString("type", "");
                if ("response.completed".equals(type)) return;
                if ("response.incomplete".equals(type)) throw failure("incomplete");
                if ("response.failed".equals(type) || "error".equals(type)) {
                    JSONObject response = item.optJSONObject("response");
                    JSONObject error = response == null ? item.optJSONObject("error") : response.optJSONObject("error");
                    String code = error == null ? item.optString("code", "") : error.optString("code", "");
                    throw failure(isUsageLimit(code) ? "usage_limit" : "provider_error");
                }
            } else if (line.startsWith("data:")) {
                String value = line.substring(5);
                if (value.startsWith(" ")) value = value.substring(1);
                if (data.length() > 0) data.append('\n');
                if (data.length() + value.length() > MAX_EVENT) throw failure("incomplete");
                data.append(value);
            }
        }
    }
}
