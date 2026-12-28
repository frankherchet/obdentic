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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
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
    private volatile AccountHttp.Cancellation tokenCancellation;
    private volatile FutureTask<ChatGptAccount.Token> tokenTask;

    public ChatGptRecordingModel(ChatGptAccount account) { this.account = account; }
    @Override public RecordingModelClient next() { return new ChatGptRecordingModel(account); }
    @Override public String model() { return MODEL; }
    @Override public boolean eligible() {
        ChatGptAccount.Snapshot snapshot = account.snapshot();
        return (snapshot.status == ChatGptAccount.Status.CONNECTED || snapshot.status == ChatGptAccount.Status.UNREACHABLE)
            && snapshot.phase != ChatGptAccount.Phase.DISCONNECTING;
    }
    @Override public void cancel() {
        cancelled = true;
        AccountHttp.Cancellation cancellation = tokenCancellation;
        if (cancellation != null) cancellation.cancel();
        FutureTask<ChatGptAccount.Token> acquisition = tokenTask;
        if (acquisition != null) acquisition.cancel(true);
        HttpsURLConnection active = connection;
        if (active != null) new Thread(active::disconnect, "cancel-recording-model").start();
    }

    private void check(long deadlineMs) {
        if (cancelled) throw failure("cancelled");
        if (SystemClock.elapsedRealtime() >= deadlineMs) throw failure("timeout");
    }
    private static AgentAuditSession.ModelFailure failure(String outcome) { return new AgentAuditSession.ModelFailure(outcome); }

    @Override public void stream(String exactJson, long deadlineMs, Runnable beforeSend, LongSupplier dispatched, Consumer<JSONObject> event) {
        check(deadlineMs);
        if (!eligible()) throw failure("account_unavailable");
        // This may refresh the account token; never acquire it during eligibility or preview.
        ChatGptAccount.Token token = token(deadlineMs);
        check(deadlineMs);
        if (token.value == null) throw failure(token.failure == ChatGptAccount.Failure.UNREACHABLE ? "network_error" : "account_unavailable");
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        HttpsURLConnection active = null;
        long limit = deadlineMs; // the response's own deadline once dispatched
        try {
            active = (HttpsURLConnection) new URL(ENDPOINT).openConnection();
            active.setInstanceFollowRedirects(false);
            active.setRequestMethod("POST");
            active.setDoOutput(true);
            active.setRequestProperty("Authorization", "Bearer " + token.value);
            active.setRequestProperty("Content-Type", "application/json");
            active.setRequestProperty("Accept", "text/event-stream");
            active.setRequestProperty("User-Agent", "OBDentic");
            byte[] body = exactJson.getBytes(StandardCharsets.UTF_8);
            active.setFixedLengthStreamingMode(body.length);
            int remaining = (int) Math.min(Integer.MAX_VALUE, Math.max(1, deadlineMs - SystemClock.elapsedRealtime()));
            active.setConnectTimeout(remaining);
            active.setReadTimeout(remaining);
            final HttpsURLConnection request = active;
            connection = active;
            check(deadlineMs);
            ScheduledFuture<?> cut = timer.schedule(request::disconnect, remaining, TimeUnit.MILLISECONDS);
            beforeSend.run();
            OutputStream output = active.getOutputStream();
            try (OutputStream out = output) {
                check(deadlineMs);
                beforeSend.run();
                out.write(body);
                out.flush();
                limit = dispatched.getAsLong();
            }
            final long until = limit;
            if (until != deadlineMs) {
                cut.cancel(false);
                timer.schedule(request::disconnect, Math.max(1, until - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
            }
            check(until);
            int status = active.getResponseCode();
            check(until);
            if (status != HttpURLConnection.HTTP_OK) {
                AgentAuditSession.ModelFailure error = httpFailure(status, active.getErrorStream(), event);
                check(until);
                throw error;
            }
            try (InputStream in = active.getInputStream()) {
                parse(in, until, event, () -> check(until));
            }
            check(until);
        } catch (SocketTimeoutException e) {
            check(limit);
            throw failure("timeout");
        } catch (IOException e) {
            check(limit);
            throw failure("network_error");
        } catch (JSONException e) {
            throw failure("provider_error");
        } finally {
            timer.shutdownNow();
            connection = null;
            if (active != null) active.disconnect();
        }
    }

    private ChatGptAccount.Token token(long deadlineMs) {
        AccountHttp.Cancellation cancellation = new AccountHttp.Cancellation();
        tokenCancellation = cancellation;
        FutureTask<ChatGptAccount.Token> acquisition = new FutureTask<>(() -> {
            check(deadlineMs);
            int remaining = (int) Math.min(Integer.MAX_VALUE, Math.max(1, deadlineMs - SystemClock.elapsedRealtime()));
            return account.accessToken(cancellation, remaining);
        });
        tokenTask = acquisition;
        if (cancelled) { cancellation.cancel(); acquisition.cancel(true); }
        new Thread(acquisition, "recording-model-account").start();
        try {
            return acquisition.get(Math.max(1, deadlineMs - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("cancelled");
        } catch (java.util.concurrent.CancellationException e) {
            check(deadlineMs);
            throw failure("cancelled");
        } catch (TimeoutException e) {
            throw failure("timeout");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof AgentAuditSession.ModelFailure) throw (AgentAuditSession.ModelFailure) e.getCause();
            throw failure("account_unavailable");
        } finally {
            cancellation.cancel();
            acquisition.cancel(true);
            tokenTask = null;
            tokenCancellation = null;
        }
    }

    private static boolean isUsageLimit(String code) {
        return "subscription_sharing_usage_limit_exceeded".equals(code)
            || "subscription_sharing_usage_unavailable".equals(code)
            || "rate_limit_exceeded".equals(code) || "insufficient_quota".equals(code);
    }
    public static AgentAuditSession.ModelFailure httpFailure(int status, InputStream in, Consumer<JSONObject> event) throws IOException, JSONException {
        event.accept(new JSONObject().put("type", "http_status").put("status", status));
        String body;
        try {
            body = errorPayload(in);
        } catch (IOException | AgentAuditSession.ModelFailure unreadable) {
            String outcome = errorOutcome(status, "");
            if (!"provider_error".equals(outcome)) return failure(outcome);
            throw unreadable;
        }
        JSONObject payload;
        try { payload = new JSONObject(body); } catch (JSONException e) { payload = null; }
        event.accept(new JSONObject().put("type", "http_error").put("status", status).put("body", body));
        JSONObject error = payload == null ? null : payload.optJSONObject("error");
        String code = error == null ? "" : error.optString("code");
        return failure(errorOutcome(status, code));
    }

    private static String errorOutcome(int status, String code) {
        if (status == 401 || status == 403 || "invalid_api_key".equals(code)
                || "invalid_token".equals(code) || "token_revoked".equals(code)) return "account_unavailable";
        return status == 429 || isUsageLimit(code) ? "usage_limit" : "provider_error";
    }

    private static String errorPayload(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream input = in) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1;) {
                if (bytes.size() + n > MAX_EVENT) throw failure("incomplete");
                bytes.write(buffer, 0, n);
            }
            return bytes.toString(StandardCharsets.UTF_8.name());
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
                    throw failure(errorOutcome(0, code));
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
