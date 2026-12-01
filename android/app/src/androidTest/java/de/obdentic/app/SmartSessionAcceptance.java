package de.obdentic.app;

import android.content.Context;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * #396 REQ-040.1/.7/.8/.9/.10/.12 at the phone seam: the real service, the real Rust scheduler, a simulated engine ECU that models its own
 * session (synthetic data only, no BLE, no vehicle). Smart may hold extended sessions only inside a user-started live run; the Live Smart
 * card shows one line per ECU; the recording carries the per-target events and replays offline.
 *
 * <p>Entry points of the Smart run on Android and their acceptance checks (the pull request carries the same table):
 * <pre>
 * app start, connect, discovery, reconnect  appStartAndConnectActivateNothing, reconnectAfterLinkLoss
 * start (user, live)                        startActivatesNothingBeforeTheFirstPass, sessionsRunDisplayRecordAndMaintain
 * step loop (poll)                          sessionsRunDisplayRecordAndMaintain, transientRefusalRetriesWithBackoff, definitiveRefusal
 * user stop                                 sessionsRunDisplayRecordAndMaintain (stop section)
 * disconnect                                disconnectReturnsTheSessions
 * conflicting work                          transientRefusalRetriesWithBackoff (job), manualSessionAndSmartExcludeEachOther
 * transport stop (transport_uncertain)      transportStopSendsNothingMore
 * recording loss (named recording)          recordingLossEndsTheSessions
 * replay open                               replayShowsAndDecodesOffline, demoAndReplayNeverStartSessions
 * recording rotation and resume             rotationResumesTheSessionsInTheNewFile
 * demo                                      demoAndReplayNeverStartSessions
 * display and wording                       displayText
 * </pre>
 */
final class SmartSessionAcceptance {
    private static final String ADAPTER = "AA:BB:CC:00:00:96";
    private static final Set<String> SESSION_DIDS = new HashSet<>(Arrays.asList("1628", "10F3", "11F6", "178C", "12CB", "1044", "1314", "105E", "105C", "113D", "100C", "163C", "163B", "167D", "123F", "123C", "11C4", "11C5"));
    private static final String[] CLAIMS = {"repar", "Regeneration bestätigt", "Diagnose abgeschlossen", "erledigt", "fertig", "geheilt"};
    private static final long WAIT = 90000;
    /** `-e hold <ms>` of the focused runner: keeps the live card and the replay card on screen for a local look (screenshots are never published). */
    static volatile long holdMs;
    private static void hold() { if (holdMs > 0) SystemClock.sleep(holdMs); }

    /** Answers like the demo adapter, plus an engine ECU (7E0) that holds its own session: session DIDs answer only while it is extended. */
    private static final class Link implements ObdService.Link {
        final ObdService.Link delegate; final ObdService service; final Method wire;
        final List<String> commands = Collections.synchronizedList(new ArrayList<>()); final List<Long> times = Collections.synchronizedList(new ArrayList<>());
        volatile String target = ""; volatile boolean open = true, extended, stray, closed, rotateAfterActivation, resetRotation; volatile int activationNrc = -1; volatile int closedAt = -1;
        Link(ObdService service, ObdService.Link delegate) throws Exception {
            this.service = service; this.delegate = delegate;
            wire = ObdService.class.getDeclaredMethod("wire", String.class, String.class); wire.setAccessible(true);
        }
        public boolean isOpen() { return open && !closed && delegate.isOpen(); }
        public void close() { closed = true; closedAt = commands.size(); delegate.close(); }
        void drop() { open = false; }
        @Override public String tryExchange(String command, long timeoutMs) throws Exception {
            if (stray && open) { stray = false; return "U7E9 03 7F 10 11\r>"; }
            return "R" + exchange(command, timeoutMs);
        }
        public String exchange(String command, long timeoutMs) throws Exception {
            String compact = command.trim().replace(" ", "").toUpperCase(Locale.ROOT);
            if (!open || closed) throw new IOException("simulated link lost");
            if (resetRotation) { resetRotation = false; service.rotateMs = 60L * 60 * 1000; }
            if (compact.startsWith("ATSH")) target = compact.substring(4);
            commands.add(target + ":" + compact); times.add(SystemClock.elapsedRealtime());
            String own = own(compact);
            if (own == null) return delegate.exchange(command, timeoutMs);
            try { wire.invoke(service, "TX", command); wire.invoke(service, "RX", own); } catch (Exception e) { throw new IOException(e); }
            if (rotateAfterActivation && compact.equals("1003")) { rotateAfterActivation = false; resetRotation = true; service.rotateMs = 1000; } // the file is older than 1 s, so exactly one write rotates (the step's own record); the new file is younger, so no rotation recurses; the next request undoes it
            return own;
        }
        private String own(String c) {
            if (c.equals("1003")) return !target.equals("7E0") ? "NO DATA\r>" : activationNrc >= 0 ? String.format(Locale.ROOT, "7E8 03 7F 10 %02X\r>", activationNrc) : accept();
            if (c.equals("1001")) { if (!target.equals("7E0")) return "NO DATA\r>"; extended = false; return "7E8 02 50 01\r>"; }
            if (c.equals("3E80")) return "NO DATA\r>";
            if (c.startsWith("22") && c.length() == 6) {
                if (!target.equals("7E0")) return "NO DATA\r>";
                String did = c.substring(2);
                if (SESSION_DIDS.contains(did)) return !extended ? "7E8 03 7F 22 7F\r>" : "7E8 05 62 " + did.substring(0, 2) + " " + did.substring(2) + " 0B 54\r>";
                if (did.equals("F187")) return "7E8 06 62 F1 87 31 32 33\r>";
                int number = Integer.parseInt(did, 16);
                int length = number == 0x1156 || number == 0x1164 || number == 0x115E ? 4 : number == 0x11C1 || number == 0x115C ? 1 : 2;
                StringBuilder response = new StringBuilder(String.format(Locale.ROOT, "7E8 %02X 62 %02X %02X", 3 + length, number >> 8, number & 0xff));
                for (int i = 0; i < length; i++) response.append(" 00");
                return response.append("\r>").toString();
            }
            return null;
        }
        private String accept() { extended = true; return "7E8 06 50 03 00 32 01 F4\r>"; }
    }

    static void run(ObdService service, Context context) throws Exception {
        File dir = new File(context.getFilesDir(), "recordings"); Set<String> before = names(dir); ObdServiceDir.dir = dir;
        VehicleStore savedStore = service.vehicles; ObdService.Connector savedConnector = service.connector;
        Boolean savedPermission = service.permissionOverride, savedBluetooth = service.bluetoothOverride;
        boolean savedAutoRecord = ObdService.autoRecordEnabled(context);
        Link[] link = new Link[1]; List<Link> links = Collections.synchronizedList(new ArrayList<>());
        try {
            displayText();
            service.permissionOverride = Boolean.TRUE; service.bluetoothOverride = Boolean.TRUE;
            service.vehicles = new VehicleStore(new File(context.getCacheDir(), "smart-session-" + System.nanoTime() + ".json"));
            service.connector = address -> { link[0] = new Link(service, service.simulatedLink()); links.add(link[0]); return link[0]; };
            service.setAutoConnect(false); service.setAutoRecord(true);
            service.disconnect(); connect(service); discover(service);
            appStartAndConnectActivateNothing(service, link[0]);
            demoAndReplayNeverStartSessions(service, link, dir);
            startActivatesNothingBeforeTheFirstPass(service, link[0]);
            sessionsRunDisplayRecordAndMaintain(service, link, dir);
            rotationResumesTheSessionsInTheNewFile(service, link, dir);
            rotationDuringAStepResumesWithItsState(service, link, dir);
            transientRefusalRetriesWithBackoff(service, link);
            definitiveRefusal(service, link, dir);
            manualSessionAndSmartExcludeEachOther(service, link);
            recordingLossEndsTheSessions(service, link);
            disconnectReturnsTheSessions(service, link, dir);
            reconnectAfterLinkLoss(service, link);
            transportStopSendsNothingMore(service, link, dir);
        } finally {
            service.rotateMs = 30L * 60 * 1000;
            service.disconnect(); service.connector = savedConnector; service.vehicles = savedStore; service.permissionOverride = savedPermission; service.bluetoothOverride = savedBluetooth;
            service.setAutoRecord(savedAutoRecord);
            service.setDemo(); waitFor(() -> service.snapshot().optString("mode").equals("demo") && service.snapshot().optString("phase").equals("ready") && !service.snapshot().optBoolean("busy"), "demo ready");
            service.setAutoConnect(true);
            Set<String> created = names(dir); created.removeAll(before);
            for (String n : created) new File(dir, n).delete();
        }
    }

    // ---- display and wording (REQ-040.9, REQ-040.10) -----------------------------------------------------------------------------------

    private static void displayText() throws Exception {
        JSONObject state = new JSONObject().put("mode", "live").put("smartSession", new JSONObject().put("running", true).put("count", 2).put("lines", new JSONArray()
            .put(new JSONObject().put("request", "7E0").put("responder", "7E8").put("observed", "extended").put("observed_age_ms", 800).put("assumed", "extended").put("standing", "active"))
            .put(new JSONObject().put("request", "7E1").put("responder", "7E9").put("observed", "default").put("assumed", "unconfirmed"))
            .put(new JSONObject().put("request", "7E2").put("responder", "7EA").put("observed", "extended").put("assumed", "extended").put("isolation", "return_unconfirmed"))
            .put(new JSONObject().put("request", "7E3").put("responder", "7EB").put("observed", "refused").put("nrc", 17).put("assumed", "default").put("standing", "refused").put("refused_code", 17))
            .put(new JSONObject().put("request", "7E4").put("responder", "7EC").put("observed", "never").put("assumed", "default").put("capacity_limited", true).put("standing", "idle"))
            .put(new JSONObject().put("request", "7E5").put("responder", "7ED").put("observed", "never").put("assumed", "default").put("standing", "retry").put("wait_ms", 2000))));
        String text = MainActivity.smartSessionText(state);
        String[] expected = {"2 von der App angenommen", "Steuergerät 7E0→7E8 · beobachtet: erweiterte Sitzung (vor 0,8 s", "App nimmt an: erweitert", "Steuergerät 7E1→7E9 · beobachtet: Standard-Sitzung", "App nimmt an: unbestätigt · unsicher",
            "Steuergerät 7E2→7EA", "isoliert: Rückkehr zur Standard-Sitzung nicht bestätigt, keine Messung", "beobachtet: abgelehnt (NRC 0x11)", "in diesem Lauf abgelehnt (NRC 0x11), keine weitere Anforderung",
            "Steuergerät 7E4→7EC · beobachtet: noch nichts · App nimmt an: Standard-Sitzung · wartet: höchstens 3 Sitzungen gleichzeitig", "neuer Versuch in 2,0 s", "Beobachtet = Antwort des Steuergeräts; angenommen = Annahme der App"};
        for (String part : expected) require(text.contains(part), "REQ-040.10 one line per ECU shows observed state, assumption, uncertainty, refusal and isolation: missing '" + part + "' in\n" + text);
        require(text.split("\n• Steuergerät").length == 7 && text.split("\n").length == 8, "REQ-040.10 exactly one line per ECU: " + text);
        for (String claim : CLAIMS) require(!text.contains(claim), "REQ-040.9 no diagnostic completion, repair or regeneration claim: " + claim);
        require(!text.contains("7E4→7EC · beobachtet: erweiterte") && !text.contains("7E5→7ED · beobachtet: erweiterte"), "REQ-040.10 an ECU that was not observed is never shown as observed");
        require(MainActivity.smartSessionsAssumed(state) == 2, "REQ-040.10 the indicator counts the app-assumed sessions");
        JSONObject replay = new JSONObject(state.toString()).put("mode", "replay"); replay.getJSONObject("smartSession").put("replay", true).put("decoded", 3).put("undecoded", 1);
        require(MainActivity.smartSessionsAssumed(replay) == 0, "REQ-040.10 a recording never shows live assumed sessions");
        String recorded = MainActivity.smartSessionText(replay);
        require(recorded.startsWith("Erweiterte Sitzungen laut Aufnahme") && recorded.contains("Offline neu dekodiert: 3 Messwerte mit Wert, 1 ohne Wert") && !recorded.contains("(vor "), "REQ-040.8 the replay says it shows the recording: " + recorded);
        JSONObject ended = new JSONObject().put("smartSession", new JSONObject().put("running", false).put("count", 0).put("reason", "disconnect").put("lines", new JSONArray()
            .put(new JSONObject().put("request", "7E0").put("responder", "7E8").put("observed", "extended").put("assumed", "unconfirmed").put("close_confirmed", false))));
        String after = MainActivity.smartSessionText(ended);
        require(after.contains("beendet: Verbindung getrennt") && after.contains("Rückkehr nicht bestätigt") && MainActivity.smartSessionsAssumed(ended) == 0, "REQ-040.7 an unconfirmed return is shown as unconfirmed: " + after);
        String refused = MainActivity.smartSessionText(new JSONObject().put("smartSession", new JSONObject().put("running", false).put("refusal", "a manual extended session is active; Smart sessions refused")));
        require(refused.startsWith("Erweiterte Sitzungen: nicht angefordert"), "REQ-040.12 a refused start is visible: " + refused);
    }

    // ---- entry points -------------------------------------------------------------------------------------------------------------------

    /** REQ-040.1: connecting, identifying the ECU and everything else before the user starts Smart sends no 10 03. */
    private static void appStartAndConnectActivateNothing(ObdService service, Link l) throws Exception {
        SystemClock.sleep(1500);
        require(count(l, "1003") == 0 && count(l, "1001") == 0 && count(l, "3E80") == 0, "REQ-040.1 connect and discovery send no session request: " + l.commands);
        require(!smart(service).optBoolean("active") && service.snapshot().optJSONObject("smartSession").length() == 0, "REQ-040.1 no Smart run, no session view before the user starts one");
    }

    /** REQ-040.1: demo and replay cannot start Smart sessions and show no sessions; a recording replays without adapter traffic. */
    private static void demoAndReplayNeverStartSessions(ObdService service, Link[] link, File dir) throws Exception {
        service.setDemo(); waitFor(() -> "demo".equals(service.snapshot().optString("mode")) && "ready".equals(service.snapshot().optString("phase")) && !service.snapshot().optBoolean("busy"), "demo");
        long base = seq(service); service.startSmart(); String refusedInDemo = awaitMessage(service, base);
        require(refusedInDemo.contains("nicht gestartet") && !smart(service).optBoolean("active"), "REQ-040.1 Smart does not start in demo: " + refusedInDemo);
        require(service.snapshot().optJSONObject("smartSession").length() == 0 && MainActivity.smartSessionsAssumed(service.snapshot()) == 0, "REQ-040.1 demo shows no sessions");
        service.disconnect(); waitFor(() -> service.snapshot().optString("phase").equals("disconnected") && !service.snapshot().optBoolean("busy"), "disconnected");
        connect(service); discover(service);
    }

    /** REQ-040.5: starting Smart sends no session request; the activation waits for the first pass of the standard signals. */
    private static void startActivatesNothingBeforeTheFirstPass(ObdService service, Link l) throws Exception {
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        JSONObject view = service.snapshot().optJSONObject("smartSession");
        require(view != null && view.optBoolean("running") && view.optInt("count") == 0, "REQ-040.1 the run holds the session scheduler: " + view);
        require(count(l, "1003") == 0, "REQ-040.5 starting Smart activates nothing: " + l.commands);
        String text = MainActivity.smartSessionText(service.snapshot());
        require(text.contains("0 von der App angenommen") && !text.contains("beobachtet: erweiterte") && !text.contains("App nimmt an: erweitert"), "REQ-040.10 the card shows no session before one is requested and claims no observed state: " + text);
        require(MainActivity.smartSessionsAssumed(service.snapshot()) == 0, "REQ-040.10 no assumed session, no count");
        // keeps running into the next section
    }

    /** REQ-040.1/.2/.7/.8/.9/.10: the run activates the engine ECU after the first pass, reads and maintains, shows and records every step; the user's stop returns it. */
    private static void sessionsRunDisplayRecordAndMaintain(ObdService service, Link[] link, File dir) throws Exception {
        Link l = link[0];
        waitFor(() -> count(l, "1003") > 0, "the session is activated after the first pass");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the card shows the assumed session");
        JSONObject line = sessionLine(service);
        require("7E0".equals(line.optString("request")) && "7E8".equals(line.optString("responder")) && "extended".equals(line.optString("observed")), "REQ-040.10 observed and assumed state of the engine ECU: " + line);
        String text = MainActivity.smartSessionText(service.snapshot());
        require(text.contains("Steuergerät 7E0→7E8 · beobachtet: erweiterte Sitzung") && text.contains("App nimmt an: erweitert") && text.contains("1 von der App angenommen"), "REQ-040.10 the Live Smart card shows the line: " + text);
        for (String claim : CLAIMS) require(!text.contains(claim), "REQ-040.9 no completion claim: " + text);
        require(MainActivity.smartSessionsAssumed(service.snapshot()) == 1, "REQ-040.10 the indicator counts one assumed session");
        hold();
        waitFor(() -> count(l, "3E80") >= 2 && countReads(l) >= 3, "maintenance and session reads");
        // REQ-040.2: tester present never earlier than 2 s after the previous activation or tester present of that target
        long last = -1;
        synchronized (l.commands) { for (int i = 0; i < l.commands.size(); i++) { String c = l.commands.get(i); if (c.equals("7E0:1003") || c.equals("7E0:3E80")) { if (c.endsWith("3E80") && last >= 0) require(l.times.get(i) - last >= 1900, "REQ-040.2 tester present is not sent earlier than 2 s after the last activation or maintenance: " + (l.times.get(i) - last)); last = l.times.get(i); } } }
        require(count(l, "1003") <= 2, "REQ-040.2 the session is held, not re-activated again and again: " + count(l, "1003"));
        for (String c : new ArrayList<>(l.commands)) require(c.matches("[0-9A-F]*:(AT.*|1003|1001|3E80|22[0-9A-F]{4}|01[0-9A-F]{2}|03|07|0902)"), "REQ-040.3 only the closed vocabulary: " + c);
        // the recording: raw TX/RX as wire events next to the per-target events, and the decoded read with its states
        File file = new File(dir, service.snapshot().optString("autoRecording"));
        waitFor(() -> sessionEvent(read(file), "read") != null, "a recorded session read");
        List<JSONObject> events = read(file);
        require(wire(events, "1003") && wire(events, "3E80") && wire(events, "TX"), "REQ-040.8 raw TX of the session requests is recorded as wire events");
        JSONObject activation = sessionEvent(events, "activate");
        require(activation != null && activation.optBoolean("requested") && "7E0".equals(activation.optJSONObject("target").optString("request")), "REQ-040.8 the session requested by Smart names its target: " + activation);
        JSONObject maintenance = sessionEvent(events, "maintain");
        require(maintenance != null && "7E0".equals(maintenance.optJSONObject("target").optString("request")), "REQ-040.8 maintenance is recorded with its target");
        JSONObject read = sessionEvent(events, "read");
        JSONObject states = read.optJSONObject("read").optJSONObject("smart_session");
        require("7E0".equals(states.optString("target")) && "7E8".equals(states.optString("responder")) && "extended".equals(states.optString("observed")) && "extended".equals(states.optString("assumed")) && read.optJSONObject("read").optJSONArray("observations").length() > 0,
            "REQ-040.8/.9 the read records the target, the observed and the assumed state and its raw answer: " + read);
        JSONObject fact = null;
        for (JSONObject e : events) { JSONObject d = resultData(e); if ("coverage.fact".equals(e.optString("action")) && d != null && "extended".equals(d.optString("session")) && "decoded".equals(d.optString("outcome"))) fact = d; }
        require(fact != null && !fact.isNull("ecu_target") && fact.optString("signal_key").contains("@"), "REQ-040.9 a session measurement counts as a decoded read of the owning ECU with the extended session state: " + fact);
        // the user's stop returns the session (REQ-040.7)
        int before = l.commands.size();
        service.stopSmart(); waitFor(() -> !smart(service).optBoolean("active") && !service.snapshot().optJSONObject("smartSession").optBoolean("running"), "Smart stopped");
        waitFor(() -> count(l, "1001") >= 1, "10 01 after the stop");
        require(!l.extended, "REQ-040.7 the modelled ECU is back in the default session");
        JSONObject ended = service.snapshot().optJSONObject("smartSession");
        require("user".equals(ended.optString("reason")) && ended.optJSONArray("lines").optJSONObject(0).optBoolean("close_confirmed") && "default".equals(ended.optJSONArray("lines").optJSONObject(0).optString("assumed")) && "default".equals(ended.optJSONArray("lines").optJSONObject(0).optString("observed")),
            "REQ-040.7 the return is shown as observed, not assumed: " + ended);
        require(MainActivity.smartSessionsAssumed(service.snapshot()) == 0, "REQ-040.10 no assumed session after the stop");
        int after = l.commands.size(); SystemClock.sleep(2500);
        require(sessionTrafficSince(l, after).isEmpty() && after > before, "REQ-040.7 no session traffic after the stop (no tester present, no session read): " + sessionTrafficSince(l, after));
        waitFor(() -> stopEvent(read(file), "user"), "the stop event is recorded");
        require(stopEvent(read(file), "user"), "REQ-040.8 the stop is recorded with its reason");
    }

    /** REQ-040.8: a rotation inside a running Smart run continues the sessions in the next file; that file replays on its own. */
    /** REQ-040.8: a rotation inside the activation step resumes with the state that step produced, not the one before it. */
    private static void rotationDuringAStepResumesWithItsState(ObdService service, Link[] link, File dir) throws Exception {
        Link l = link[0]; Set<String> known = names(dir);
        l.rotateAfterActivation = true; // the link makes the next write rotate right after the activation answer: that write is the activation step's own record
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started for the step rotation");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        service.rotateMs = 60L * 60 * 1000; SystemClock.sleep(500);
        service.stopSmart(); waitFor(() -> !smart(service).optBoolean("active"), "Smart stopped");
        List<String> files = new ArrayList<>(names(dir)); files.removeIf(n -> !n.endsWith("-auto.jsonl")); Collections.sort(files);
        int activated = -1; // the latest file with an activation is this run's (earlier runs' files sort before it)
        for (int i = 0; i < files.size(); i++) if (sessionEvent(read(new File(dir, files.get(i))), "activate") != null) activated = i;
        require(activated >= 0 && activated + 1 < files.size(), "the activation step is in a file that rotated: " + files);
        JSONObject resume = null;
        for (JSONObject e : read(new File(dir, files.get(activated + 1)))) if ("smart.session.resume".equals(e.optString("action"))) { resume = resultData(e); break; }
        require(resume != null && resume.optJSONArray("lines").length() == 1 && "extended".equals(resume.optJSONArray("lines").optJSONObject(0).optString("assumed")), "REQ-040.8 the file after the activation step resumes with the activated session: " + resume);
    }
    private static String endRecordedBeforeSessionEnd(List<JSONObject> events) {
        int end = -1; for (int i = 0; i < events.size(); i++) if ("session_end".equals(events.get(i).optString("type"))) end = i;
        if (end < 0) return null;
        for (int i = end - 1; i >= 0; i--) { JSONObject e = events.get(i); if ("smart.session.stop".equals(e.optString("action"))) return resultData(e).optString("reason"); }
        return null;
    }
    private static final class ObdServiceDir { static File dir; }
    private static void rotationResumesTheSessionsInTheNewFile(ObdService service, Link[] link, File dir) throws Exception {
        Link l = link[0];
        l.activationNrc = -1; service.rotateMs = 60L * 60 * 1000;
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started for the rotation");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        waitFor(() -> countReads(l) >= 2 && sessionEvent(read(new File(dir, service.snapshot().optString("autoRecording"))), "read") != null, "the first file holds a session read");
        String first = service.snapshot().optString("autoRecording");
        service.rotateMs = 1; // the next write rotates the automatic file
        waitFor(() -> !first.equals(service.snapshot().optString("autoRecording")) && !service.snapshot().optString("autoRecording").isEmpty(), "the file rotated while the session ran");
        service.rotateMs = 60L * 60 * 1000; SystemClock.sleep(400);
        String second = service.snapshot().optString("autoRecording");
        waitFor(() -> sessionEvent(read(new File(dir, second)), "read") != null, "the session continues in the new file");
        List<JSONObject> events = read(new File(dir, second));
        JSONObject resume = null;
        for (JSONObject e : events) if ("smart.session.resume".equals(e.optString("action"))) { resume = resultData(e); break; }
        require(resume != null && resume.optJSONArray("lines").length() == 1 && "7E0".equals(resume.optJSONArray("lines").optJSONObject(0).optString("request")), "REQ-040.8 the new file starts with the sessions it continues: " + events.subList(0, Math.min(6, events.size())));
        int resumeAt = -1, firstStep = -1; for (int i = 0; i < events.size(); i++) { if ("smart.session.resume".equals(events.get(i).optString("action")) && resumeAt < 0) resumeAt = i; if ("smart.session.step".equals(events.get(i).optString("action")) && firstStep < 0) firstStep = i; }
        require(resumeAt >= 0 && (firstStep < 0 || resumeAt < firstStep), "REQ-040.8 the resume record precedes the file's own session events");
        service.stopSmart(); waitFor(() -> !smart(service).optBoolean("active"), "Smart stopped after the rotation");
        waitFor(() -> !service.snapshot().optJSONObject("smartSession").optBoolean("running"), "sessions ended");
        replayShowsAndDecodesOffline(service, link, dir, first, second);
    }

    /** REQ-040.8: a recording shows the sessions and re-decodes the reads offline with no adapter traffic. */
    private static void replayShowsAndDecodesOffline(ObdService service, Link[] link, File dir, String first, String second) throws Exception {
        waitFor(() -> new File(dir, first).isFile() && stopEvent(read(new File(dir, second)), "user"), "both files closed");
        long wires = service.wireEventCount(); int sent = link[0].commands.size();
        service.openRecording(second);
        waitFor(() -> "replay".equals(service.snapshot().optString("mode")) && second.equals(service.snapshot().optString("replayFile")) && !service.snapshot().optBoolean("busy"), "replay of the second file");
        JSONObject view = service.snapshot().optJSONObject("smartSession");
        require(view != null && view.optBoolean("replay") && view.optInt("decoded") > 0 && view.optJSONArray("lines").length() == 1, "REQ-040.8 the second file replays on its own with the session line and re-decoded reads: " + view);
        String text = MainActivity.smartSessionText(service.snapshot());
        require(text.startsWith("Erweiterte Sitzungen laut Aufnahme") && text.contains("Offline neu dekodiert: ") && text.contains("beendet: vom Nutzer gestoppt"), "REQ-040.8 the card states that it shows the recording: " + text);
        hold();
        require(MainActivity.smartSessionsAssumed(service.snapshot()) == 0, "REQ-040.10 a recording shows no assumed live session");
        service.openRecording(first);
        waitFor(() -> first.equals(service.snapshot().optString("replayFile")) && !service.snapshot().optBoolean("busy"), "replay of the first file");
        require(service.snapshot().optJSONObject("smartSession").optInt("decoded") > 0, "REQ-040.8 the first file re-decodes too");
        require(service.wireEventCount() == wires && link[0].commands.size() == sent, "REQ-040.8 replay uses no adapter: wire events " + wires + "→" + service.wireEventCount());
        long base = seq(service); service.startSmart(); String refused = awaitMessage(service, base);
        require(!smart(service).optBoolean("active") && refused.contains("nicht gestartet") && service.wireEventCount() == wires, "REQ-040.1 Smart does not start in a replay: " + refused);
        connect(service); discover(service);
    }

    /** REQ-040.5: a transient refusal backs off 2 s; another job (REQ-036.1) ends Smart and returns the session first. */
    private static void transientRefusalRetriesWithBackoff(ObdService service, Link[] link) throws Exception {
        Link l = link[0]; l.activationNrc = 0x22;
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> count(l, "1003") >= 1, "the refused activation");
        waitFor(() -> sessionLine(service) != null && "refused".equals(sessionLine(service).optString("observed")), "the refusal is shown");
        String text = MainActivity.smartSessionText(service.snapshot());
        require(text.contains("beobachtet: abgelehnt (NRC 0x22)") && text.contains("App nimmt an: Standard-Sitzung") && (text.contains("neuer Versuch in") || count(l, "1003") >= 2), "REQ-040.10 the refusal and the retry wait are shown: " + text);
        waitFor(() -> count(l, "1003") >= 2, "the retry");
        long first = firstTime(l, "7E0:1003"), second = nthTime(l, "7E0:1003", 1);
        require(second - first >= 1800, "REQ-040.5 the retry waits for the 2 s backoff: " + (second - first));
        l.activationNrc = -1;
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the activation succeeds after the refusal");
        int sent = l.commands.size();
        service.runJob("dtc.scan");
        waitFor(() -> !smart(service).optBoolean("active"), "conflicting work ends Smart");
        waitFor(() -> !service.snapshot().optBoolean("busy"), "the job ends");
        JSONObject ended = service.snapshot().optJSONObject("smartSession");
        require("conflicting_work".equals(ended.optString("reason")), "REQ-040.7/REQ-036.1 another job ends the sessions with its reason: " + ended);
        int back = indexAfter(l, sent, "7E0:1001"), job = indexAfter(l, sent, ":03");
        require(back >= 0 && job >= 0 && back < job && !l.extended, "REQ-040.7 the session returns before the job's own traffic: " + l.commands.subList(sent, l.commands.size()));
    }

    /** REQ-040.5/.8, REQ-038.5: a definitive refusal ends activation for the run and leaves the signals session-restricted in the ledger. */
    private static void definitiveRefusal(ObdService service, Link[] link, File dir) throws Exception {
        Link l = link[0]; l.activationNrc = 0x11; int base = count(l, "1003");
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> count(l, "1003") > base, "the refused activation");
        waitFor(() -> sessionLine(service) != null && sessionLine(service).has("refused_code"), "the refusal is shown");
        String text = MainActivity.smartSessionText(service.snapshot());
        require(text.contains("in diesem Lauf abgelehnt (NRC 0x11), keine weitere Anforderung"), "REQ-040.10 the refusal is shown: " + text);
        int n = count(l, "1003"); SystemClock.sleep(5000);
        require(count(l, "1003") == n, "REQ-040.5 a definitive refusal ends activation for the run");
        File file = new File(dir, service.snapshot().optString("autoRecording"));
        List<JSONObject> events = read(file); JSONObject refused = null;
        for (JSONObject e : events) { JSONObject d = "smart.session.step".equals(e.optString("action")) ? resultData(e) : null; if (d != null && d.optJSONArray("session_restricted") != null && d.optJSONArray("session_restricted").length() > 0) { refused = d; break; } }
        require(refused != null && refused.optJSONArray("session_restricted").optJSONObject(0).optInt("response_code") == 0x11, "REQ-040.8 the refusal is recorded with its response code");
        boolean ledger = false;
        for (JSONObject e : events) { JSONObject d = "coverage.fact".equals(e.optString("action")) ? resultData(e) : null; if (d != null && "session_restricted".equals(d.optString("outcome")) && "extended".equals(d.optString("session")) == false && d.optString("signal_key").contains("@")) ledger = true; }
        require(ledger, "REQ-038.5/REQ-040.8 the signals are session-restricted in the ledger facts");
        service.stopSmart(); waitFor(() -> !smart(service).optBoolean("active"), "Smart stopped");
        l.activationNrc = -1;
    }

    /** REQ-040.12: Smart and the manual session never run together. */
    private static void manualSessionAndSmartExcludeEachOther(ObdService service, Link[] link) throws Exception {
        Link l = link[0];
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        int sent = l.commands.size();
        service.runJob("uds.enable");
        waitFor(() -> !smart(service).optBoolean("active"), "the manual session ends Smart");
        waitFor(() -> !service.snapshot().optBoolean("busy"), "the job ends");
        require("conflicting_work".equals(service.snapshot().optJSONObject("smartSession").optString("reason")), "REQ-040.12 the manual session ends Smart's sessions first: " + service.snapshot().optJSONObject("smartSession"));
        int back = indexAfter(l, sent, "7E0:1001"), manual = indexAfter(l, sent, "7E0:1003");
        require(back >= 0 && manual > back, "REQ-040.12 the Smart session returns before the manual activation: " + l.commands.subList(sent, l.commands.size()));
        waitFor(() -> service.snapshot().optJSONObject("uds").optBoolean("active"), "the manual session is active");
        int activations = count(l, "1003");
        long base = seq(service); service.startSmart(); String refused = awaitMessage(service, base);
        require(!smart(service).optBoolean("active") && refused.contains("Erweiterte Sitzung aktiv") && count(l, "1003") == activations, "REQ-040.12 Smart does not start while the manual session runs: " + refused);
        service.runJob("uds.disable"); waitFor(() -> !service.snapshot().optJSONObject("uds").optBoolean("active") && !service.snapshot().optBoolean("busy"), "the manual session ended");
    }

    /** REQ-040.7: a loss of the recording (a named recording) ends Smart and returns the sessions. */
    private static void recordingLossEndsTheSessions(ObdService service, Link[] link) throws Exception {
        Link l = link[0];
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        String lostName = service.snapshot().optString("autoRecording");
        service.stopRecording();
        waitFor(() -> !smart(service).optBoolean("active"), "the loss of the recording ends Smart");
        waitFor(() -> !service.snapshot().optJSONObject("smartSession").optBoolean("running"), "sessions ended");
        waitFor(() -> !l.extended, "the session returned");
        String reason = service.snapshot().optJSONObject("smartSession").optString("reason");
        require(reason.equals("recording_lost") && MainActivity.smartSessionText(service.snapshot()).contains("Aufzeichnung verloren"), "REQ-040.7 the loss of the recording keeps its own reason and text: " + reason);
        require("recording_lost".equals(endRecordedBeforeSessionEnd(read(new File(ObdServiceDir.dir, lostName)))), "REQ-040.8 the recorded stop is recording_lost");
        int after = l.commands.size(); SystemClock.sleep(2500);
        require(sessionTrafficSince(l, after).isEmpty(), "REQ-040.7 no session traffic after the end: " + sessionTrafficSince(l, after));
    }

    /** REQ-040.7: a disconnect returns the sessions while the link is still open, then sends nothing. */
    private static void disconnectReturnsTheSessions(ObdService service, Link[] link, File dir) throws Exception {
        Link l = link[0];
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        String name = service.snapshot().optString("autoRecording"); int sent = l.commands.size();
        service.disconnect(); waitFor(() -> l.closed && service.snapshot().optString("phase").equals("disconnected") && !service.snapshot().optBoolean("busy") && !smart(service).optBoolean("active"), "disconnected, Smart ended");
        int back = indexAfter(l, sent, "7E0:1001");
        require(back >= 0 && back < l.closedAt && !l.extended, "REQ-040.7 10 01 went out before the link was closed: " + l.commands.subList(sent, l.commands.size()) + " closedAt " + l.closedAt);
        require(l.commands.size() == l.closedAt, "REQ-040.7 nothing was sent after the link closed");
        JSONObject ended = service.snapshot().optJSONObject("smartSession");
        require("disconnect".equals(ended.optString("reason")) && !smart(service).optBoolean("active"), "REQ-040.7 the sessions end with the disconnect: " + ended);
        waitFor(() -> stopEvent(read(new File(dir, name)), "disconnect"), "the stop is recorded with its reason");
        List<JSONObject> events = read(new File(dir, name)); int stop = -1, end = -1;
        for (int i = 0; i < events.size(); i++) { if ("smart.session.stop".equals(events.get(i).optString("action"))) stop = i; if ("session_end".equals(events.get(i).optString("type"))) end = i; }
        require(stop > 0 && end > stop, "REQ-040.8 the stop event precedes the end of the recording");
        connect(service); discover(service);
    }

    /** REQ-040.1: a lost link and the reconnection start no session; the user starts Smart again. */
    private static void reconnectAfterLinkLoss(ObdService service, Link[] link) throws Exception {
        Link l = link[0];
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        String lost = service.snapshot().optString("autoRecording");
        l.drop();
        waitFor(() -> endRecordedBeforeSessionEnd(read(new File(ObdServiceDir.dir, lost))) != null, "REQ-040.8 a lost link records the end of the sessions before session_end");
        waitFor(() -> !smart(service).optBoolean("active") && "error".equals(service.snapshot().optString("phase")), "the lost link ends Smart");
        require(!service.snapshot().optJSONObject("smartSession").optBoolean("running") && MainActivity.smartSessionsAssumed(service.snapshot()) == 0, "REQ-040.7 no assumed session on a lost link");
        JSONObject lines = service.snapshot().optJSONObject("smartSession");
        require(lines.optJSONArray("lines").length() == 0 || !"extended".equals(lines.optJSONArray("lines").optJSONObject(0).optString("assumed")), "REQ-040.6 a lost link leaves no session assumed: " + lines);
        connect(service); Link fresh = link[0];
        SystemClock.sleep(4000);
        require(fresh != l && count(fresh, "1003") == 0 && !smart(service).optBoolean("active"), "REQ-040.1 the reconnection starts no session and no Smart run: " + fresh.commands);
        discover(service);
    }

    /** REQ-040.6: an unassociated frame stops all traffic, closes the link and reconnects with full initialisation; nothing is sent on the stopped link. */
    private static void transportStopSendsNothingMore(ObdService service, Link[] link, File dir) throws Exception {
        Link l = link[0];
        service.startSmart(); waitFor(() -> smart(service).optBoolean("active"), "Smart started");
        waitFor(() -> sessionLine(service) != null && "extended".equals(sessionLine(service).optString("assumed")), "the session is held");
        String name = service.snapshot().optString("autoRecording");
        l.stray = true;
        waitFor(() -> l.closed || !smart(service).optBoolean("active"), "the stray frame ends Smart");
        waitFor(() -> l.closed, "the link is closed");
        int sent = l.commands.size(); SystemClock.sleep(2500);
        require(l.commands.size() == sent && !smart(service).optBoolean("active"), "REQ-040.6 no traffic on the stopped link, not even 10 01: " + l.commands.subList(Math.max(0, sent - 3), sent));
        JSONObject ended = service.snapshot().optJSONObject("smartSession");
        require(!ended.optBoolean("running") && MainActivity.smartSessionsAssumed(service.snapshot()) == 0 && "transport_uncertain".equals(ended.optString("reason")), "REQ-040.6 no assumed session after the stop-all, and the reason is shown: " + ended);
        JSONArray shown = ended.optJSONArray("lines");
        for (int i = 0; shown != null && i < shown.length(); i++) require(!"extended".equals(shown.optJSONObject(i).optString("assumed")), "REQ-040.6 every assumption is unconfirmed: " + shown);
        waitFor(() -> new File(dir, name).isFile() && transportEvent(read(new File(dir, name))), "the stop-all is recorded");
        waitFor(() -> endRecordedBeforeSessionEnd(read(new File(dir, name))) != null, "REQ-040.8 the end of the sessions is recorded before session_end");
        require("transport_uncertain".equals(endRecordedBeforeSessionEnd(read(new File(dir, name)))), "REQ-040.6 the recorded end names the transport stop: " + endRecordedBeforeSessionEnd(read(new File(dir, name))));
        connect(service); Link fresh = link[0];
        SystemClock.sleep(3000);
        require(fresh != l && count(fresh, "1003") == 0 && !smart(service).optBoolean("active"), "REQ-040.6 the reconnection is clean and starts no session: " + fresh.commands);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------------------------

    private static JSONObject sessionLine(ObdService service) {
        JSONObject view = service.snapshot().optJSONObject("smartSession"); JSONArray lines = view == null ? null : view.optJSONArray("lines");
        return lines == null || lines.length() == 0 ? null : lines.optJSONObject(0);
    }
    private static JSONObject resultData(JSONObject event) { JSONObject result = event.optJSONObject("result"); return result == null ? null : result.optJSONObject("data"); }
    /** The data of the first recorded scheduler step with this action (read: also carries the read). */
    private static JSONObject sessionEvent(List<JSONObject> events, String action) {
        for (JSONObject e : events) { JSONObject d = "smart.session.step".equals(e.optString("action")) ? resultData(e) : null; if (d != null && action.equals(d.optString("action"))) return d; }
        return null;
    }
    private static boolean stopEvent(List<JSONObject> events, String reason) {
        for (JSONObject e : events) { JSONObject d = "smart.session.stop".equals(e.optString("action")) ? resultData(e) : null; if (d != null && reason.equals(d.optString("reason"))) return true; }
        return false;
    }
    private static boolean transportEvent(List<JSONObject> events) {
        for (JSONObject e : events) if ("action".equals(e.optString("type")) && e.optJSONObject("result") != null && e.optJSONObject("result").optBoolean("transport_uncertain")) return true;
        return false;
    }
    private static boolean wire(List<JSONObject> events, String text) {
        for (JSONObject e : events) if ("wire".equals(e.optString("type")) && (e.optString("text").trim().equals(text) || e.optString("direction").equals(text))) return true;
        return false;
    }
    private static int count(Link l, String command) { int n = 0; synchronized (l.commands) { for (String c : l.commands) if (c.endsWith(":" + command)) n++; } return n; }
    private static int countReads(Link l) { int n = 0; synchronized (l.commands) { for (String c : l.commands) if (isSessionRead(c)) n++; } return n; }
    private static boolean isSessionRead(String c) { return c.matches("7E0:22(1628|10F3|11F6|178C|12CB|1044|1314|105E|105C|113D|100C|163C|163B|167D|123F|123C|11C4|11C5)"); }
    /** Session requests (10 03, 10 01, 3E 80, session DID reads) sent since index {@code from}: after Smart ended only the user's own default-session reads may follow. */
    private static List<String> sessionTrafficSince(Link l, int from) {
        List<String> found = new ArrayList<>();
        synchronized (l.commands) { for (int i = from; i < l.commands.size(); i++) { String c = l.commands.get(i); if (c.endsWith(":1003") || c.endsWith(":1001") || c.endsWith(":3E80") || isSessionRead(c)) found.add(c); } }
        return found;
    }
    private static long firstTime(Link l, String command) { return nthTime(l, command, 0); }
    private static long nthTime(Link l, String command, int n) { synchronized (l.commands) { int seen = 0; for (int i = 0; i < l.commands.size(); i++) if (l.commands.get(i).equals(command) && seen++ == n) return l.times.get(i); } throw new AssertionError("command " + n + " of " + command + " not sent"); }
    private static int indexAfter(Link l, int from, String suffix) { synchronized (l.commands) { for (int i = from; i < l.commands.size(); i++) if (l.commands.get(i).endsWith(suffix)) return i; } return -1; }
    private static void connect(ObdService service) throws Exception {
        service.connect(ADAPTER); waitFor(() -> service.snapshot().optString("phase").equals("ready") && service.snapshot().optString("mode").equals("live") && !service.snapshot().optBoolean("busy"), "ready");
    }
    private static void discover(ObdService service) throws Exception {
        service.runJob("inventory"); waitFor(() -> !service.snapshot().optBoolean("busy") && service.snapshot().optJSONObject("vehicle").optBoolean("engine_target_validated"), "engine target validated");
        service.runJob("ecu.discover");
        waitFor(() -> !service.snapshot().optBoolean("busy") && service.snapshot().optInt("udsCandidates") > 0 && service.snapshot().optJSONArray("sessionCandidates").length() > 0, "engine identified, session candidates listed");
        waitFor(() -> !service.snapshot().optString("autoRecording").isEmpty() || !service.snapshot().optBoolean("autoRecord"), "recording follows the link");
    }
    private static String awaitMessage(ObdService service, long base) throws Exception { waitFor(() -> seq(service) > base, "service message"); return service.snapshot().optString("message"); }
    private static long seq(ObdService service) { return service.snapshot().optLong("messageSeq"); }
    private static JSONObject smart(ObdService service) { return service.snapshot().optJSONObject("smart"); }
    private static List<JSONObject> read(File file) throws Exception {
        List<JSONObject> events = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) { String line; while ((line = in.readLine()) != null) { try { events.add(new JSONObject(line)); } catch (Exception partial) { /* the line being written */ } } }
        return events;
    }
    private static Set<String> names(File dir) { String[] list = dir.list(); return list == null ? new HashSet<>() : new HashSet<>(Arrays.asList(list)); }
    private interface Condition { boolean ready() throws Exception; }
    private static void waitFor(Condition condition, String name) throws Exception {
        long until = SystemClock.elapsedRealtime() + WAIT;
        while (SystemClock.elapsedRealtime() < until) { if (condition.ready()) return; SystemClock.sleep(100); }
        JSONObject now = ObdService.current == null ? new JSONObject() : ObdService.current.snapshot();
        throw new AssertionError("Timeout: " + name + " · smartSession " + now.optJSONObject("smartSession") + " · smart " + now.optJSONObject("smart") + " · phase " + now.optString("phase") + " · message " + now.optString("message"));
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
