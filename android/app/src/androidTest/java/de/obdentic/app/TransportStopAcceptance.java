package de.obdentic.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.io.File;
import java.util.*;

/**
 * REQ-040.6 stop-all through the real service with fake links (no BLE, no adapter, no vehicle): a link that delivers
 * one stray frame outside any request makes the core stop all traffic and report it as a typed signal; the service
 * closes that link and reconnects through the automatic reconnection (a new core, full initialisation) and reads
 * again through the new link.
 */
final class TransportStopAcceptance {
    private static final String ADDRESS = "AA:BB:CC:00:00:03";

    /** The demo link, but once armed its next {@code tryExchange} returns one buffered stray frame, unsent. */
    private static final class Stray implements ObdService.Link {
        final ObdService.Link inner; volatile boolean armed, closed;
        final List<String> sent = Collections.synchronizedList(new ArrayList<>());
        Stray(ObdService.Link inner) { this.inner = inner; }
        public boolean isOpen() { return !closed && inner.isOpen(); }
        public void close() { closed = true; inner.close(); }
        public String exchange(String command, long timeoutMs) throws Exception { sent.add(command.trim()); return inner.exchange(command, timeoutMs); }
        @Override public String tryExchange(String command, long timeoutMs) throws Exception {
            if (armed) { armed = false; return "U7E9 03 7F 10 11\r>"; }
            return "R" + exchange(command, timeoutMs);
        }
    }

    static void run(ObdService service, Context context) throws Exception {
        SharedPreferences prefs = context.getSharedPreferences("adapter", Context.MODE_PRIVATE);
        VehicleStore savedStore = service.vehicles;
        List<Stray> links = Collections.synchronizedList(new ArrayList<>());
        try {
            prefs.edit().clear().commit();
            service.vehicles = new VehicleStore(new File(context.getCacheDir(), "stop-vehicles-" + System.nanoTime() + ".json"));
            service.connector = address -> { Stray link = new Stray(service.simulatedLink()); links.add(link); return link; };
            service.setAutoConnect(true);
            service.disconnect(); service.connect(ADDRESS); ready(service);
            waitFor(() -> !service.snapshot().optBoolean("busy"), "first connection idle");
            SystemClock.sleep(1000);
            Stray first = links.get(0); int sentBefore = first.sent.size();
            require(links.size() == 1 && sentBefore > 0, "REQ-040.6 the first link is initialised");

            first.armed = true;
            service.runJob("dtc.scan");
            waitFor(() -> first.closed, "REQ-040.6 the service closes the link after the stray frame");
            waitFor(() -> links.size() >= 2, "REQ-040.6 the service reconnects through a new link");
            ready(service);
            require(first.sent.size() == sentBefore, "REQ-040.6 nothing was sent on the stopped link: " + first.sent);

            Stray second = links.get(1);
            boolean reset = false; for (String command : new ArrayList<>(second.sent)) reset |= command.equals("ATZ");
            require(reset, "REQ-040.6 the new link is initialised in full: " + second.sent);
            waitFor(() -> !service.snapshot().optBoolean("busy"), "reconnected session idle");
            int before = second.sent.size();
            service.runJob("dtc.scan");
            waitFor(() -> second.sent.size() > before && !service.snapshot().optBoolean("busy") && service.snapshot().optJSONObject("diagnostics").length() > 0, "REQ-040.6 reads again through the new link");
            require(!second.closed && service.snapshot().optString("phase").equals("ready"), "REQ-040.6 the new session stays ready");
        } finally {
            service.setAutoConnect(false); service.connector = null;
            service.setDemo(); waitFor(() -> service.snapshot().optString("phase").equals("ready") && !service.snapshot().optBoolean("busy") && service.snapshot().optString("recording").isEmpty(), "demo restored after the stop-all check");
            service.vehicles = savedStore;
            prefs.edit().clear().commit();
        }
    }

    private static void ready(ObdService service) throws Exception {
        waitFor(() -> service.snapshot().optString("phase").equals("ready") && service.snapshot().optString("mode").equals("live") && !service.snapshot().optBoolean("busy"), "live connection ready");
    }
    private interface Condition { boolean ready() throws Exception; }
    private static void waitFor(Condition condition, String name) throws Exception {
        long until = SystemClock.elapsedRealtime() + 30000;
        while (SystemClock.elapsedRealtime() < until) { if (condition.ready()) return; SystemClock.sleep(100); }
        throw new AssertionError("Timeout: " + name);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
