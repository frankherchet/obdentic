package de.obdentic.app;

import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;

/** Owns adapter lifetime, the serialized Rust session and private evidence files. */
public final class ObdService extends Service {
    public static volatile ObdService current;
    public interface Listener { void changed(); }
    private volatile Listener listener;
    private final Object stateLock = new Object(), recordLock = new Object();
    private final JSONObject state = new JSONObject();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService exporter = Executors.newSingleThreadExecutor(); // REQ-018.9: copying files never holds up the adapter thread
    private volatile int generation;
    private volatile long diagnosisEpoch;
    private final Object diagnosisLock = new Object();
    private LiveDiagnosisSource diagnosisOwner;
    private boolean diagnosisQueued; // guarded by diagnosisLock
    private final java.util.concurrent.atomic.AtomicInteger pendingSmart = new java.util.concurrent.atomic.AtomicInteger();
    private BufferedWriter diagnosisCapture;
    private String diagnosisCaptureRef;
    private long diagnosisCaptureBytes;
    private boolean diagnosisCapturing, diagnosisCaptureFailed;
    private volatile LiveDiagnosisSource diagnosisExchange;
    private JSONObject lastEvidence;
    private volatile Link transport;
    /** The live adapter link: BLE in the app, a fake in acceptance tests (REQ-020). */
    public interface Link extends NativeCore.Exchange { boolean isOpen(); void close(); }
    public interface Connector { Link open(String address) throws Exception; }
    /** Test seams (REQ-020): replace BLE as the live link and the Bluetooth/permission state. All null in the app. */
    public volatile Connector connector;
    public volatile Boolean permissionOverride, bluetoothOverride;
    private static final String PREFS = "adapter", KNOWN = "known_address", AUTO = "auto", AUTO_REC = "auto_recording", AUTO_DTC = "auto_dtc";
    /** REQ-028: header profile of the automatic session recording, and the point where its file rotates. Fields are test seams. */
    static final String AUTO_PROFILE = "session-auto";
    public volatile long rotateBytes = 10L * 1024 * 1024, rotateMs = 30L * 60 * 1000;
    /** Test seam (REQ-036.5): the next smart.set record whose data.change equals this value makes the recording rotate inside that very write; reset after use. */
    public volatile String rotateAfterSmart = "";
    /** Test seam (REQ-038.9): the next raw read record is preceded by a rotation of the automatic file, as a write of another thread (a wire line) may cause; reset after use. */
    public volatile boolean rotateBeforeRead;
    private long recordingBytes, recordingStartedAt;
    private ReconnectPolicy policy = new ReconnectPolicy(true);
    private final AppLog.Repeats attemptFailures = new AppLog.Repeats(); // REQ-029.9
    private volatile String sessionAddress = "", pendingProfile = "", retryNote = "";
    private volatile long nextAttemptAt;
    private final Runnable retryTick = this::retryTick;
    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        public void onReceive(Context context, Intent intent) { if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) resumeIfBlocked(); }
    };
    private volatile boolean busy;
    private volatile boolean knowledgeJob;
    /** REQ-030.4: jobs queued behind the running one (ECU identification, then the availability check). Test seam: runners switch the automatic survey off. */
    public static volatile boolean autoSurvey = true;
    /** Test seam like autoSurvey: the automatic fault-code scan (REQ-034); the user setting is separate. */
    public static volatile boolean autoScan = true;
    private final ConnectionPlan plan=new ConnectionPlan(); // REQ-057: the automatic work after a connection or a manual inventory; this service only executes its commands
    private volatile boolean udsJob;
    private long core;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private volatile String mode = "live";
    private volatile String replayFilename = "";
    private BufferedWriter writer;
    private boolean chained; // worker thread only: a back-to-back poll task is already queued (#231)
    private long lastWakeRefresh, recordingOriginNanos;
    private int scanGeneration;
    private android.os.PowerManager.WakeLock wakeLock;
    private volatile String recordingProfile = "";
    private final Map<String, Long> due = new HashMap<>(), intervals = new HashMap<>();
    private final Map<String, JSONObject> values = new LinkedHashMap<>();
    /** REQ-037: live-reading gap. The tracker is thread-safe; the fields below are the published face of it (the writer thread reads gapOpen when a file rotates). */
    private final MeasurementGap gap=new MeasurementGap();
    private volatile boolean gapOpen;
    private boolean fileGap; // guarded by recordLock: the open recording file holds a gap that has no end yet (separate from the live gap, which outlives files)
    /** REQ-038.9: coverage facts of a running Smart run (all guarded by recordLock). Part 1 is the file the run started in; each rotation continues it as the next part. */
    private String coverageRun, coverageRevision=""; // run id (null: no run is on) and the Knowledge revision its start record carried
    private int coverageGoalDefinition;
    private int coveragePart, coverageRecords, fileSerial; // part number of the open file; coverage.* records written into it; files begun so far
    private long coverageOriginNanos, coverageLastOffset; // the run clock: monotonic since the Smart start, never reset by a rotation
    /** #340 (REQ-038.6/.8/.10): the live coverage ledger of the running Smart run is fed from the records written into the recording. The queue is guarded by recordLock; every core call runs on the worker. */
    private final ArrayDeque<JSONObject> coverageQueue=new ArrayDeque<>();
    private volatile boolean coverageLedgerOn; private boolean coverageInvalid, coverageSaveFailed; private String coverageSaveError="";
    private String coverageVin="", coverageProblem=""; // vehicle whose stored ledger this run credits ("" = run ledger only); why the vehicle ledger is unavailable
    private long coverageSavedAt, coveragePublishedAt;
    private volatile long gapSince;
    private volatile int gapProbes;
    private volatile String gapOutcome="";
    private static final int GAP_CHANGES=20;
    private final ArrayList<JSONObject> gapChanges=new ArrayList<>(); // guarded by stateLock
    public volatile VehicleStore vehicles;
    public void onCreate() {
        super.onCreate(); current = this; AppLog.init(this); AppLog.i("service","create");
        policy = new ReconnectPolicy(autoConnectEnabled(this));
        IntentFilter bluetoothState = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(bluetoothReceiver, bluetoothState, Context.RECEIVER_NOT_EXPORTED); else registerReceiver(bluetoothReceiver, bluetoothState);
        vehicles = new VehicleStore(new File(getFilesDir(), "vehicles.json"));
        synchronized (stateLock) {
            put(state,"phase","idle"); put(state,"mode","live"); put(state,"busy",false);
            put(state,"message","Carly verbinden oder Demo starten");
            for (String key : new String[]{"devices","signals","profiles","values","selected","records"}) put(state,key,new JSONArray());
            put(state,"recording",""); put(state,"autoRecording",""); put(state,"vehicle",new JSONObject()); put(state,"diagnostics",new JSONObject());
            put(state,"smart",idleSmart()); put(state,"component",new JSONObject()); put(state,"sessionCandidates",new JSONArray()); put(state,"knowledge",new JSONObject()); put(state,"smartSession",new JSONObject());
            put(state,"gap",idleGap());
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("connection", "OBD-Verbindung", NotificationManager.IMPORTANCE_LOW));
        worker.scheduleWithFixedDelay(() -> { if(!chained) poll(); }, 500, 500, TimeUnit.MILLISECONDS);
        worker.execute(() -> { try { long temporary = NativeCore.create((c,t) -> { throw new IOException("Not connected"); });
            try { applyCatalog(new JSONObject(NativeCore.execute(temporary,"catalog",""))); } finally { NativeCore.destroy(temporary); }
            restoreSelection(selectedVin()); // REQ-013.6/REQ-014.1: after the catalog, so unknown semantics are filtered
        } catch (Throwable e) { message("Rust-Kern: " + e.getMessage()); } });
        autoStart(); // REQ-020.2
    }
    public int onStartCommand(Intent intent, int flags, int startId) { return START_NOT_STICKY; }
    public IBinder onBind(Intent intent) { return null; }
    public void setListener(Listener value) { listener = value; }
    public void clearListener(Listener value) { if (listener == value) listener = null; }
    private void changed() { Listener value = listener; if(value != null) main.post(() -> { if(listener == value) value.changed(); }); }
    private static void put(JSONObject object, String key, Object value) { try { object.put(key,value); } catch (JSONException e) { throw new IllegalArgumentException(e); } }
    /** REQ-060.1: live reads and replayed reads each in their own time order. */
    private final TransitionWindow transitions=new TransitionWindow(), replayTransitions=new TransitionWindow();
    /** REQ-060.1: marks data.transitional on a read result; every consumer (display, coverage, Smart) sees the same flag. */
    static void markTransitional(TransitionWindow window,JSONObject result,long at) {
        JSONObject negative=result.optJSONObject("negative_response"), data=result.optJSONObject("data");
        boolean conditionsNotCorrect=negative!=null && negative.optInt("service")==1 && negative.optInt("nrc")==0x22;
        if(window.observe(conditionsNotCorrect,MeasurementGap.finite(result),at) && data!=null) put(data,"transitional",true);
    }
    private void set(String key,Object value) { synchronized(stateLock) { put(state,key,value); } changed(); }
    private String phase() { synchronized(stateLock) { return state.optString("phase"); } }
    /** REQ-021: counts messages, so a button can tell that a (possibly identical) message for its action arrived. */
    private void message(String value) { message(value,true); }
    private void message(String value,boolean log) { if(log) AppLog.i("msg",value); synchronized(stateLock) { put(state,"messageSeq",state.optLong("messageSeq")+1); put(state,"message",value); } changed(); }
    /** REQ-021: pending buttons live here, not in the Activity, so they survive its recreation. */
    public final PendingActions pending = new PendingActions();
    public JSONObject snapshot() {
        synchronized(stateLock) { put(state,"busy",busy); put(state,"records",listRecords()); put(state,"vehicles",vehicles.snapshot());
            put(state,"autoExport",RecordingExporter.auto(this)); put(state,"autoRecord",autoRecordEnabled(this)); put(state,"autoDtc",autoDtcEnabled(this)); put(state,"autoConnect",policy.enabled()); put(state,"autoPending",policy.pending()); put(state,"knownAdapter",maskedAdapter());
            try { return new JSONObject(state.toString()); } catch(JSONException e) { return new JSONObject(); } }
    }
    private boolean permitted() {
        Boolean forced = permissionOverride; if (forced != null) return forced;
        return Build.VERSION.SDK_INT < 31 || (checkSelfPermission("android.permission.BLUETOOTH_SCAN") == PackageManager.PERMISSION_GRANTED
            && checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED);
    }
    private BluetoothAdapter adapter() { BluetoothManager m = getSystemService(BluetoothManager.class); return m == null ? null : m.getAdapter(); }
    public void scan() {
        stopScan();
        if (!permitted()) { message("Bluetooth-Berechtigungen fehlen"); return; }
        BluetoothAdapter adapter = adapter();
        if (adapter == null || !adapter.isEnabled()) { message("Bitte Bluetooth einschalten"); return; }
        if (busy || phase().equals("ready")) { message("Vor der Suche Verbindung trennen"); return; }
        try {
            scanner = adapter.getBluetoothLeScanner(); if(scanner == null) { message("BLE-Suche nicht verfügbar"); return; }
            resetSessionData(); mode="live"; set("mode",mode);
            set("devices",new JSONArray()); set("phase","scanning"); message("Suche Carly-Adapter …");
            int scanToken = ++scanGeneration; scanCallback=scanCallback(scanToken);
            scanner.startScan(null,new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scanCallback);
            main.postDelayed(() -> { if(scanToken == scanGeneration && phase().equals("scanning")) { stopScan(); set("phase","idle"); message("Suche beendet"); } },12000);
        } catch(SecurityException | IllegalStateException e) { set("phase","error"); message(e.getMessage()); }
    }
    private ScanCallback scanCallback(int token) { return new ScanCallback() {
        public void onScanResult(int type, ScanResult result) {
            if(token!=scanGeneration || !phase().equals("scanning")) return;
            ScanRecord record = result.getScanRecord(); String name = record == null ? null : record.getDeviceName();
            boolean service = record != null && record.getServiceUuids() != null && record.getServiceUuids().contains(new ParcelUuid(BleTransport.SERVICE));
            if (!service && (name == null || !name.toLowerCase(Locale.ROOT).contains("carly"))) return;
            synchronized(stateLock) {
                JSONArray devices = state.optJSONArray("devices"); String address = result.getDevice().getAddress();
                JSONObject row = null; for(int i=0;i<devices.length();i++) if(address.equals(devices.optJSONObject(i).optString("address"))) row=devices.optJSONObject(i);
                if(row == null) { row = new JSONObject(); devices.put(row); }
                put(row,"address",address); put(row,"name",name == null ? "Carly FFE0" : name); put(row,"rssi",result.getRssi());
            } changed();
        }
        public void onScanFailed(int code) { if(token!=scanGeneration || !phase().equals("scanning")) return; set("phase","error"); message("BLE-Suche fehlgeschlagen: " + code); }
    }; }
    private void stopScan() { ++scanGeneration; if(scanner != null) { try { scanner.stopScan(scanCallback); } catch(SecurityException | IllegalStateException ignored) {} scanner=null; } }
    private boolean foreground() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            PendingIntent pending = PendingIntent.getActivity(this,0,launch,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
            Notification notification = new Notification.Builder(this,"connection").setContentTitle(policy.pending() ? "OBDentic verbindet automatisch" : "OBDentic verbunden")
                .setContentText(policy.pending() ? "Wartet auf den bekannten Adapter" : "Diagnose und lokale Aufzeichnung laufen").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pending).setOngoing(true).build();
            if(Build.VERSION.SDK_INT >= 29) startForeground(1,notification,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(1,notification);
            if(wakeLock == null) wakeLock = getSystemService(android.os.PowerManager.class).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "obdentic:connection");
            wakeLock.setReferenceCounted(false); wakeLock.acquire(10*60*1000L); lastWakeRefresh=SystemClock.elapsedRealtime();
            return true;
        } catch(RuntimeException e) { message("Hintergrundverbindung: " + e.getMessage()); return false; }
    }
    public void connect(String address) {
        String blocked=connectBlocker(); if(blocked!=null) { message(blocked); return; }
        main.removeCallbacks(retryTick); policy.userConnect(); pendingProfile=""; // REQ-020.4/.8: a manual connection is the user's own
        connectNow(address);
    }
    static final String BLUETOOTH_OFF = "Bitte Bluetooth einschalten";
    /** The German reason why nothing may connect now (REQ-020.9), or null. */
    String environmentBlocker() {
        if (!permitted()) return "Bluetooth-Berechtigungen fehlen";
        Boolean forced=bluetoothOverride; BluetoothAdapter adapter=adapter();
        return (forced != null ? forced : adapter != null && adapter.isEnabled()) ? null : BLUETOOTH_OFF;
    }
    private String connectBlocker() {
        String blocked=environmentBlocker();
        return blocked == null && (busy || phase().equals("ready")) ? "Zuerst aktuelle Verbindung trennen" : blocked;
    }
    /** Starts the live connection (guards already checked); false when the foreground service could not start. */
    private boolean connectNow(String address) {
        AppLog.i("conn","attempt "+(connector!=null?"simulated ":"ble ")+address);
        stopScan(); resetSessionData(); sessionAddress=""; int token=++generation; plan.open(token,true); busy=true; mode="live"; set("mode",mode); set("phase","connecting");
        if(!foreground()) { busy=false; set("phase","error"); return false; }
        worker.execute(() -> {
            try {
                linked=false; destroyCore(); Link next;
                if(connector != null) { next=connector.open(address); if(token != generation) { next.close(); return; } transport=next; }
                else {
                    BleTransport ble=new BleTransport(this::wire); transport=ble;
                    if(token != generation) { ble.close(); return; }
                    BluetoothAdapter adapter=adapter(); if(adapter == null) throw new IOException("Bluetooth nicht verfügbar");
                    ble.connect(this,adapter.getRemoteDevice(address)); next=ble; // direct GATT connect to the exact address, no scan needed
                }
                if(token != generation) return;
                linked=true; startAutoRecording(); // REQ-028.1: before the first adapter byte; REQ-028.12: only once the link is up
                core=NativeCore.create(guardedLink(next)); initialize(token);
                if(token == generation && phase().equals("ready")) connected(address);
            } catch(Throwable e) { fail(token,e); } finally { if(token==generation) { busy=false; changed(); } }
        });
        return true;
    }
    /** REQ-020.1: worker thread, right after initialize and inventory. Remembers the adapter. */
    private void connected(String address) {
        AppLog.i("conn","ready "+address);
        sessionAddress=address; attemptFailures.clear(); getSharedPreferences(PREFS,MODE_PRIVATE).edit().putString(KNOWN,address).commit();
        policy.success();
        foreground(); worker.execute(this::coverageStoredRefresh);
    }
    /** REQ-028.5: "Dauer-Aufzeichnung", on by default. */
    public static boolean autoRecordEnabled(Context context) { return context.getSharedPreferences(PREFS,MODE_PRIVATE).getBoolean(AUTO_REC,true); }
    public void setAutoRecord(boolean on) {
        getSharedPreferences(PREFS,MODE_PRIVATE).edit().putBoolean(AUTO_REC,on).commit();
        message(on ? "Dauer-Aufzeichnung an" : smartOn ? "Dauer-Aufzeichnung aus · läuft bis zum Ende der Smart-Analyse weiter" : "Dauer-Aufzeichnung aus");
        if(!on && !worker.isShutdown()) worker.execute(() -> { if(recordingProfile.equals(AUTO_PROFILE) && !smartOn) closeRecording("stopped","",false); });
    }
    /** REQ-034.1: "Fehlerspeicher beim Verbinden lesen", on by default. */
    public static boolean autoDtcEnabled(Context context) { return context.getSharedPreferences(PREFS,MODE_PRIVATE).getBoolean(AUTO_DTC,true); }
    public void setAutoDtc(boolean on) {
        getSharedPreferences(PREFS,MODE_PRIVATE).edit().putBoolean(AUTO_DTC,on).commit();
        message(on ? "Fehlerspeicher beim Verbinden lesen: an" : "Fehlerspeicher beim Verbinden lesen: aus");
    }
    public static boolean autoConnectEnabled(Context context) { return context.getSharedPreferences(PREFS,MODE_PRIVATE).getBoolean(AUTO,true); }
    /** The last successfully connected adapter's address, or "". App-private; never exported or shown in full. */
    public String knownAdapter() { return getSharedPreferences(PREFS,MODE_PRIVATE).getString(KNOWN,""); }
    private String maskedAdapter() { String address=knownAdapter(); return address.length() <= 5 ? address : "…"+address.substring(address.length()-5); }
    /** REQ-020.6 */
    public void setAutoConnect(boolean on) {
        getSharedPreferences(PREFS,MODE_PRIVATE).edit().putBoolean(AUTO,on).commit();
        boolean pending=policy.pending(); policy.setEnabled(on);
        if(!on && pending) disconnect();
        message(on ? "Automatische Verbindung an" : "Automatische Verbindung aus");
        String p=phase();
        if(on && !pending && !busy && mode.equals("live") && (p.equals("idle") || p.equals("error") || p.equals("disconnected"))) autoStart();
    }
    /** REQ-020.4: the stop button; ends pending or running automatic attempts. */
    public void stopAutoConnect() { if(policy.pending()) { disconnect(); message("Automatische Verbindung gestoppt"); } }
    /** REQ-020.2: app start (and switching on). Connects the known adapter when allowed; otherwise says why. */
    public void autoStart() {
        main.post(() -> { main.removeCallbacks(retryTick); if(!knownAdapter().isEmpty() && mode.equals("live") && policy.startup()) attempt(); });
    }
    /** REQ-020.9: Bluetooth turned on, or the app came back to the foreground (permission may have been granted). */
    public void resumeIfBlocked() {
        main.post(() -> {
            if(policy.state() == ReconnectPolicy.State.BLOCKED && environmentBlocker() == null && policy.unblock()) attempt();
            else if(policy.wake()) { main.removeCallbacks(retryTick); attempt(); } // REQ-020.10
        });
    }
    /** Main thread; the policy is CONNECTING. Only ever connects the exact known address (REQ-020.5). */
    private void attempt() {
        String blocked=environmentBlocker();
        if(blocked != null) { policy.block(); message(blocked+" · Automatische Verbindung wartet"); return; }
        String known=knownAdapter(), p=phase();
        if(known.isEmpty() || !mode.equals("live") || p.equals("ready")) { policy.success(); return; } // demo, replay or already connected
        if(busy || p.equals("scanning") || p.equals("connecting")) { long delay=policy.failed(); if(delay >= 0) schedule(delay,"Adapter-Suche läuft"); return; }
        message("Automatische Verbindung zum bekannten Adapter …");
        if(!connectNow(known)) { long delay=policy.failed(); if(delay >= 0) schedule(delay,"Adapter nicht erreichbar"); }
    }
    private void schedule(long delayMs,String note) {
        AppLog.i("reconnect",note+" · next attempt in "+delayMs/1000+" s");
        nextAttemptAt=SystemClock.elapsedRealtime()+delayMs; retryNote=note; main.removeCallbacks(retryTick); main.post(retryTick);
    }
    /** REQ-020.3: once a second until the pause is over; shows when the next attempt follows. */
    private void retryTick() {
        if(policy.state()!=ReconnectPolicy.State.WAITING) return; // a queued timer is obsolete after stop, switch-off, blocking or a new connection
        long left=nextAttemptAt-SystemClock.elapsedRealtime();
        if(left > 0) {
            if(phase().equals("error")) message(retryNote+" · neuer Versuch in "+(left+999)/1000+" s"+(pendingProfile.isEmpty() ? "" : " · Aufnahme wird fortgesetzt"),false); // REQ-029.7: the countdown is not logged
            main.postDelayed(retryTick,Math.min(1000,left));
        } else if(policy.attemptDue()) attempt();
    }
    /** Test seam: a working link answering like the demo, but in live mode. */
    public Link simulatedLink() { return new Demo("live"); }
    public void setDemo() {
        disconnect(); resetSessionData(); int token=++generation; plan.open(token,false); busy=true; mode="demo"; set("mode",mode); set("phase","connecting");
        if(permitted()) foreground();
        worker.execute(() -> { try { destroyCore(); core=NativeCore.create(new Demo("demo")); initialize(token); }
            catch(Throwable e) { fail(token,e); } finally { if(token==generation) { busy=false; changed(); } } });
    }
    private void resetSessionData() {
        replayFilename="";
        synchronized(stateLock) { values.clear(); put(state,"values",new JSONArray());
            put(state,"uds",new JSONObject()); put(state,"udsCandidates",0);
            put(state,"replayFile","");
            put(state,"coverage",JSONObject.NULL); put(state,"coverageLive",JSONObject.NULL); put(state,"coverageStored",JSONObject.NULL);
            put(state,"vehicle",new JSONObject()); put(state,"diagnostics",new JSONObject()); put(state,"jobResult",new JSONObject()); put(state,"throughput",new JSONObject()); put(state,"ecuDiscovery",new JSONObject()); put(state,"knowledgeLearning",new JSONObject()); put(state,"availability",new JSONObject()); put(state,"replayPartial",false); put(state,"replayLegacySmart",false);
            JSONArray signals=state.optJSONArray("signals"); for(int i=0;i<signals.length();i++) signals.optJSONObject(i).remove("status");
        }
        synchronized(due) { due.clear(); }
        synchronized(stateLock) { put(state,"smart",idleSmart()); put(state,"component",new JSONObject()); put(state,"sessionCandidates",new JSONArray()); put(state,"smartSession",new JSONObject()); gapChanges.clear(); put(state,"gap",idleGap()); }
        smartSessionView=null; replaySessionDecoded=0; replaySessionUndecoded=0;
        gap.reset(); gapOpen=false; gapOutcome=""; gapProbes=0; // REQ-037.2: a fresh initialization starts without a gap and without a history of successful signals
        transitions.reset(); // REQ-060.1: the first value of the session is a transition
    }
    private void initialize(int token) throws Exception {
        resetSessionData();
        JSONObject result=execute("initialize","");
        if(token!=generation) return;
        if(!result.optBoolean("ok")) throw new IOException(result.optString("error","Initialisierung fehlgeschlagen"));
        applyCatalog(execute("catalog",""));
        JSONObject support=result.optJSONObject("data"); if(support != null) { set("vehicle",support); applySupport(support); }
        JSONObject inventory=execute("inventory","");
        if(token!=generation) return;
        String outcome=observeVehicle(inventory.optJSONObject("data")), notice=vehicleNotice(outcome,inventory.optJSONObject("data"));
        boolean knowledge=inventory.optJSONObject("data")!=null && !inventory.optJSONObject("data").isNull("knowledge_manufacturer");
        // REQ-030.7: ECU identification on every connection (Knowledge signals live in the session); REQ-030.4: availability for a new vehicle only; REQ-034.1: scan after a successful inventory
        dispatch(token,plan.connected(token,inventory.optBoolean("ok"),knowledge,outcome.equals("created"),autoSurvey,autoScanWanted(),pendingProfile));
        readOdometer(inventory.optJSONObject("data"),outcome);
        if(inventory.optJSONObject("data")!=null) set("vehicle",inventory.optJSONObject("data"));
        set("phase","ready");
        boolean tracked=outcome.equals("created") || outcome.equals("updated") || outcome.equals("switched");
        String vin=tracked ? inventory.optJSONObject("data").optString("vin") : "";
        boolean stored=tracked && restoreSelection(vin); // REQ-014.1: stored selection wins over defaults
        // REQ-014.4: a record without a stored selection (also one created while another was selected) gets the defaults below
        if(tracked && !stored) set("selected",new JSONArray());
        JSONArray defaults=stored ? new JSONArray() : defaultSelection();
        if(defaults.length()>0) { selectSignals(defaults); if(tracked) storeSelection(); }
        message((mode.equals("demo") ? "Demo · synthetische Fahrzeugdaten" : "Carly bereit") + notice);
    }
    /** Existing default selection: the supported ones of rpm, speed, coolant and MAF, only while nothing is selected. Uses current-session status only. */
    private JSONArray defaultSelection() {
        JSONArray defaults=new JSONArray(); synchronized(stateLock) { JSONArray selected=state.optJSONArray("selected");
            if(selected.length()==0) defaults=defaultSelection(state.optJSONArray("signals"));
        } return defaults;
    }
    public static JSONArray defaultSelection(JSONArray signals) {
        JSONArray defaults=new JSONArray();
        for(String semantic:new String[]{"engine.rpm","vehicle.speed","engine.coolant_temperature","engine.maf"})
            for(int i=0;i<signals.length();i++) if(semantic.equals(signals.optJSONObject(i).optString("semantic")) && signals.optJSONObject(i).optString("status").equals("supported")) defaults.put(semantic);
        return defaults;
    }
    private String selectedVin() { return vehicles.selected(); }
    /** REQ-014.1: applies the record's stored selection (catalog-filtered, no adapter traffic); false when it has none. Live mode only (REQ-013.4). */
    private boolean restoreSelection(String vin) {
        JSONArray stored=mode.equals("live") && !vin.isEmpty() ? vehicles.selection(vin) : null;
        if(stored==null) return false;
        selectSignals(stored); clearComponent(); return true;
    }
    /** REQ-014.1: stores the current selection for the selected record; a write failure only sets the message, the selection stays applied. */
    private void storeSelection() {
        String vin=selectedVin(); if(!mode.equals("live") || vin.isEmpty()) return;
        JSONArray selected; synchronized(stateLock) { selected=state.optJSONArray("selected"); }
        String error=vehicles.setSelection(vin,selected); if(error!=null) message(error);
    }
    /** Live sessions only: records the VIN-keyed vehicle and returns the store outcome (or ""). Never touches the adapter. */
    private String observeVehicle(JSONObject inventory) {
        return !mode.equals("live") || inventory==null ? "" : vehicles.observe(inventory,System.currentTimeMillis());
    }
    /** " · notice" (or "") for the status line. */
    private String vehicleNotice(String outcome,JSONObject inventory) {
        switch(outcome) {
            case "unreadable_vin": return " · Fahrzeug nicht gespeichert · FIN nicht lesbar";
            case "store_unreadable": return " · "+VehicleStore.UNREADABLE;
            case "write_failed": return " · "+VehicleStore.WRITE_FAILED;
            case "switched": return " · Anderes Fahrzeug erkannt: "+vehicles.name(inventory.optString("vin"));
            default: return "";
        }
    }
    /** Live sessions, stored vehicle, PID A6 advertised only (REQ-015): one Mode 01 A6 read; success or failure goes to the vehicle record. */
    private void readOdometer(JSONObject inventory,String outcome) throws Exception {
        if(!mode.equals("live") || inventory==null || !(outcome.equals("created") || outcome.equals("updated") || outcome.equals("switched")) || !"supported".equals(signalStatus("vehicle.odometer"))) return;
        String vin=inventory.optString("vin"); JSONObject result=execute("read","vehicle.odometer"); JSONObject data=result.optJSONObject("data");
        long now=System.currentTimeMillis();
        if(result.optBoolean("ok") && data!=null) vehicles.odometer(vin,data.optDouble("value"),now);
        else vehicles.odometerFailure(vin,result.optString("error","Unbekannter Fehler"),now);
    }
    private String signalStatus(String semantic) {
        synchronized(stateLock) { JSONArray signals=state.optJSONArray("signals");
            for(int i=0;i<signals.length();i++) if(semantic.equals(signals.optJSONObject(i).optString("semantic"))) return signals.optJSONObject(i).optString("status"); }
        return "";
    }
    public void selectVehicle(String vin) { vehicleAction(() -> { String error=vehicles.select(vin);
        boolean noRecording; synchronized(stateLock) { noRecording=state.optString("recording").isEmpty(); }
        if(error==null && noRecording && !smartOn) restoreSelection(vin); // REQ-014.1; a running smart analysis keeps its own selection
        coverageStoredRefresh(); return error==null?"Fahrzeug gewählt: "+vehicles.name(vin):error; }); }
    public void renameVehicle(String vin,String name) { vehicleAction(() -> { String error=vehicles.rename(vin,name); return error==null?"Fahrzeug umbenannt: "+vehicles.name(vin):error; }); }
    public void deleteVehicle(String vin) { vehicleAction(() -> { String name=vehicles.name(vin), error=vehicles.delete(vin); if(error==null && vin.equals(coverageVin)) coverageDetach(); coverageStoredRefresh(); return error==null?"Fahrzeug gelöscht: "+name:error; }); }
    public void resetVehicleStore() { vehicleAction(() -> { String error=vehicles.reset(); if(error==null) { coverageDetach(); coverageStoredRefresh(); } return error==null?"Fahrzeugspeicher zurückgesetzt":error; }); }
    /** Worker. The record the run credited is gone (REQ-038.6): the core drops its vehicle ledger, nothing is stored for it, the card shows the run only. */
    private void coverageDetach() {
        if(coverageVin.isEmpty()) return;
        coverageVin=""; coverageSaveFailed=false; coverageSaveError="";
        if(!coverageLedgerOn) return;
        coverageCore("coverage.live.detach_vehicle",new JSONObject());
        publishCoverage(coverageCore("coverage.live.snapshot",new JSONObject()));
    }
    private void vehicleAction(java.util.function.Supplier<String> action) { if(!worker.isShutdown()) worker.execute(() -> message(action.get())); }
    private void applySupport(JSONObject support) {
        JSONArray statuses = support.optJSONArray("signals"); if(statuses == null) return;
        synchronized(stateLock) { JSONArray catalog = state.optJSONArray("signals");
            for(int i=0;i<catalog.length();i++) { JSONObject signal=catalog.optJSONObject(i);
                for(int j=0;j<statuses.length();j++) { JSONObject status=statuses.optJSONObject(j);
                    if(signal.optString("semantic").equals(status.optString("semantic"))) put(signal,"status",status.optString("status"));
                }
            }
        }
    }
    private static String wireCommand(String command) {
        return command.replace(" ","").trim().toUpperCase(Locale.ROOT);
    }

    private static boolean diagnosticCommand(String command) {
        return !command.startsWith("AT") && !command.equals("1001");
    }

    /** Recheck each diagnostic exchange; adapter setup and default-session cleanup remain available. */
    private NativeCore.Exchange guardedLink(Link link) {
        return new NativeCore.Exchange() {
            private LiveDiagnosisSource admit(String command) throws IOException {
                LiveDiagnosisSource source=diagnosisExchange;
                if(source==null) return null;
                String normalized=wireCommand(command);
                if(!diagnosticCommand(normalized)) return null;
                String reason=source.blockedExchange;
                synchronized(recordLock) {
                    if(diagnosisCapture==null || diagnosisCaptureFailed) reason="capture_unavailable";
                }
                if(reason==null) reason=source.gate();
                if(reason!=null) {
                    source.blockedExchange=reason;
                    throw new IOException("Live diagnosis stopped: "+reason);
                }
                // A support page queried while restoring the functional link is not a DTC or signal result.
                return normalized.equals("0100") ? null : source;
            }
            public String exchange(String command,long timeout) throws Exception {
                LiveDiagnosisSource source=admit(command);
                if(source!=null) source.exchangeStarted=true;
                String result=link.exchange(command,timeout);
                if(source!=null) source.exchangeCompleted++;
                return result;
            }
            public String tryExchange(String command,long timeout) throws Exception {
                LiveDiagnosisSource source=admit(command);
                try {
                    String result=link.tryExchange(command,timeout);
                    if(source!=null && result.startsWith("R")) { source.exchangeStarted=true; source.exchangeCompleted++; }
                    return result;
                } catch(Exception e) {
                    if(source!=null) source.exchangeStarted=true;
                    throw e;
                }
            }
        };
    }

    /** A source is pinned at creation; reconnecting requires a new source and new consent. */
    public RecordingDiagnosis.LiveSource liveDiagnosisSource() {
        return new LiveDiagnosisSource(generation, transport);
    }

    private final class LiveDiagnosisSource implements RecordingDiagnosis.LiveSource {
        private final int token;
        private final long epoch;
        private final Link link;
        private volatile boolean stopped;
        private volatile String blockedExchange;
        private volatile boolean exchangeStarted;
        private int exchangeCompleted;
        private volatile long handle;
        private volatile long deadline = Long.MAX_VALUE;
        private boolean begun;

        LiveDiagnosisSource(int token, Link link) { this(token,link,diagnosisEpoch); }
        private LiveDiagnosisSource(int token, Link link, long epoch) { this.token=token; this.link=link; this.epoch=epoch; }
        /** REQ-062.8: a further run of the conversation stays bound to this session; after a reconnect its gate refuses it. */
        public RecordingDiagnosis.LiveSource followUp() { return new LiveDiagnosisSource(token,link,epoch); }

        /** REQ-062.4: the new time limit of a follow-up request, effective at once. */
        public void extend(long deadlineMs) { deadline=deadlineMs; }

        /** REQ-062.4: the live budget starts anew; no vehicle traffic. */
        public void renew() throws Exception {
            await(worker.submit(() -> {
                if(token!=generation || !execute("assistant.begin","").optBoolean("ok")) throw new AgentAuditSession.ModelFailure("session_changed");
                if(stopped) NativeCore.cancel(handle);
                return null;
            }));
        }

        public String gate() {
            if(SystemClock.elapsedRealtime()>=deadline) return "timeout";
            if(stopped) return "cancelled";
            if(token!=generation || epoch!=diagnosisEpoch || link==null || link!=transport || !link.isOpen()
                || !mode.equals("live") || !phase().equals("ready")) return "session_changed";
            synchronized(diagnosisLock) {
                if((diagnosisOwner!=null && diagnosisOwner!=this) || busy || smartOn || pendingSmart.get()!=0
                    || plan.pending(token)) return "busy";
            }
            return null;
        }

        private void check() {
            if(blockedExchange!=null) throw new AgentAuditSession.ModelFailure(blockedExchange);
            String reason=gate();
            if(reason!=null) throw new AgentAuditSession.ModelFailure(reason);
        }

        private <T> T onWorker(Callable<T> work) throws Exception {
            Future<T> future;
            synchronized(diagnosisLock) {
                check();
                if(diagnosisQueued) throw new AgentAuditSession.ModelFailure("busy");
                diagnosisQueued=true;
                try {
                    future=worker.submit(() -> {
                        synchronized(diagnosisLock) { diagnosisQueued=false; }
                        check(); return work.call();
                    });
                } catch(RuntimeException e) { diagnosisQueued=false; throw e; }
            }
            return await(future);
        }

        private <T> T await(Future<T> future) throws Exception {
            for(;;) {
                try { return future.get(); }
                catch(InterruptedException e) { stop(); }
                catch(ExecutionException e) {
                    Throwable cause=e.getCause();
                    if(cause instanceof Exception) throw (Exception)cause;
                    throw new RuntimeException(cause);
                }
            }
        }

        public JSONObject begin(long deadlineMs) throws Exception {
            deadline=deadlineMs;
            synchronized(diagnosisLock) {
                check();
                if(diagnosisOwner!=null) throw new AgentAuditSession.ModelFailure("busy");
                diagnosisOwner=this;
            }
            return onWorker(() -> {
                handle=core;
                JSONObject result=execute("assistant.begin","");
                if(!result.optBoolean("ok")) throw new AgentAuditSession.ModelFailure("session_changed");
                begun=true;
                if(stopped) { NativeCore.cancel(handle); throw new AgentAuditSession.ModelFailure("cancelled"); }
                check();
                JSONObject catalog=execute("catalog","").optJSONObject("data");
                JSONObject metadata=new JSONObject();
                put(metadata,"knowledge_pin",catalog==null ? "unavailable" : catalog.optString("knowledge_revision","unavailable"));
                return metadata;
            });
        }

        public AgentAuditSession.ToolResult tool(String name,String args,RecordingDiagnosis.RecordProgress progress) throws Exception {
            if("signal_record".equals(name)) return recordSignals(args,progress);
            // #416: "busy" refuses one call only; a later call runs once the other job is done
            synchronized(diagnosisLock) { if("busy".equals(blockedExchange)) blockedExchange=null; }
            return onWorker(() -> {
                if(!begun) throw new AgentAuditSession.ModelFailure("session_changed");
                JSONObject request=new JSONObject(); put(request,"tool",name);
                try { put(request,"arguments",new JSONObject(args)); }
                catch(JSONException invalid) { put(request,"arguments",args); }
                boolean traffic="signal_read".equals(name) || "dtc_scan".equals(name);
                if(traffic) prepareDiagnosisCapture();
                check();
                JSONObject envelope;
                try {
                    synchronized(recordLock) { diagnosisCapturing=traffic && diagnosisCapture!=null; diagnosisCaptureFailed=false; lastEvidence=null; }
                    exchangeStarted=false;
                    exchangeCompleted=0;
                    diagnosisExchange=this;
                    envelope=execute("assistant.tool",request.toString());
                } finally { diagnosisExchange=null; synchronized(recordLock) { diagnosisCapturing=false; } }
                if(blockedExchange!=null && !exchangeStarted) throw new AgentAuditSession.ModelFailure(blockedExchange);
                if(traffic && stopped && !exchangeStarted) throw new AgentAuditSession.ModelFailure("cancelled");
                if(!envelope.optBoolean("ok")) throw new AgentAuditSession.ModelFailure("session_changed");
                JSONObject result=envelope.getJSONObject("data");
                JSONObject evidence=traffic ? lastEvidence : null;
                if(traffic && (diagnosisCaptureFailed || evidence==null)) throw new AgentAuditSession.ModelFailure("capture_unavailable");
                String interrupted=blockedExchange;
                if(envelope.optBoolean("transport_uncertain") && token==generation) {
                    fail(token,new IOException("Unzugeordnete Adapterantwort; Verbindung wird neu aufgebaut"));
                    interrupted="session_changed";
                } else if(token!=generation || link!=transport || !link.isOpen()) interrupted="session_changed";
                if(interrupted==null && SystemClock.elapsedRealtime()>=deadline) interrupted="timeout";
                if(interrupted==null && stopped) interrupted="cancelled";
                JSONObject pending=result.optJSONObject("pending");
                if(interrupted==null && pending!=null && pending.has("skipped")) interrupted=pending.optString("skipped");
                if(traffic && exchangeStarted && interrupted!=null) {
                    boolean completed=exchangeCompleted>=("dtc_scan".equals(name) ? 2 : 1);
                    JSONObject detail=new JSONObject(); put(detail,"status",interrupted); put(detail,"exchange",completed ? "completed" : "partial");
                    put(detail,"completed_exchanges",exchangeCompleted); put(result,"interrupted",detail);
                }
                return new AgentAuditSession.ToolResult(result,null,evidence);
            });
        }

        /** REQ-061: the core admits the signals, the normal polling reads them, and the calling thread waits for the end. */
        private AgentAuditSession.ToolResult recordSignals(String args,RecordingDiagnosis.RecordProgress progress) throws Exception {
            JSONObject request=new JSONObject(); put(request,"tool","signal_record"); put(request,"arguments",new JSONObject(args));
            synchronized(diagnosisLock) { if("busy".equals(blockedExchange)) blockedExchange=null; } // #416, as in tool()
            SignalRecord[] active=new SignalRecord[1];
            try {
                JSONObject admitted=onWorker(() -> {
                    JSONObject envelope=execute("assistant.tool",request.toString());
                    if(!envelope.optBoolean("ok")) throw new AgentAuditSession.ModelFailure("session_changed");
                    JSONObject data=envelope.getJSONObject("data");
                    if(!"ok".equals(data.optString("outcome"))) return data;
                    prepareDiagnosisCapture();
                    check();
                    long started=SystemClock.elapsedRealtime();
                    long seconds=Math.min(data.getLong("seconds"),(deadline-started-RecordingDiagnosis.ANSWER_RESERVE_MS)/1000);
                    if(seconds<RecordingDiagnosis.RECORD_MIN_S) {
                        return new JSONObject().put("tool","signal_record").put("outcome","budget_exhausted").put("reason","budget");
                    }
                    SignalRecord job=new SignalRecord(started,started+seconds*1000);
                    JSONArray signals=data.getJSONArray("signals");
                    for(int i=0;i<signals.length();i++) { JSONObject signal=signals.getJSONObject(i); job.signal(signal.getString("key"),signal.optString("semantic"),signal.optString("unit")); }
                    synchronized(recordLock) { diagnosisCapturing=true; diagnosisCaptureFailed=false; } // the whole TX/RX of the recording, REQ-061.5
                    active[0]=signalRecord=job;
                    return data;
                });
                SignalRecord job=active[0];
                if(job==null) return new AgentAuditSession.ToolResult(admitted,null,null); // refused before any traffic
                long started=job.startedAt, end=job.endsAt, duration=(end-started)/1000, reported=-1;
                for(long now;(now=SystemClock.elapsedRealtime())<end;) {
                    recordingAlive();
                    long elapsed=(now-started)/1000;
                    if(elapsed!=reported) { progress.update(elapsed,duration); reported=elapsed; }
                    Thread.sleep(Math.min(250,end-now));
                }
                for(;;) { // another job may still hold the adapter (REQ-061.8)
                    recordingAlive();
                    if(gate()==null) try { return onWorker(() -> recordSummary(request,job,(int)duration)); }
                    catch(AgentAuditSession.ModelFailure e) { if(!"busy".equals(e.outcome)) throw e; }
                    Thread.sleep(100);
                }
            } finally { if(active[0]!=null && !worker.isShutdown()) worker.execute(() -> endSignalRecord(active[0])); }
        }
        /** Everything but another job ends the recording at once (REQ-061.7). */
        private void recordingAlive() {
            synchronized(recordLock) { if(diagnosisCaptureFailed) throw new AgentAuditSession.ModelFailure("capture_unavailable"); }
            String reason=gate();
            if(reason!=null && !"busy".equals(reason)) throw new AgentAuditSession.ModelFailure(reason);
        }
        /** Worker thread: the summary is itself a capture event, so its evidence reference resolves to it. */
        private AgentAuditSession.ToolResult recordSummary(JSONObject request,SignalRecord job,int seconds) {
            JSONArray signals=new JSONArray();
            for(SignalRecord.Series one:job.series()) {
                JSONObject row=new JSONObject(); put(row,"semantic",one.semantic); put(row,"unit",one.unit); put(row,"samples",one.samples); put(row,"failed_reads",one.failed); put(row,"transitional",one.transitional);
                if(one.samples>0) {
                    put(row,"min",rounded(one.min)); put(row,"min_at_s",Math.round(one.minAt)); put(row,"max",rounded(one.max)); put(row,"max_at_s",Math.round(one.maxAt));
                    put(row,"mean",rounded(one.mean())); put(row,"first",rounded(one.first)); put(row,"last",rounded(one.last));
                    put(row,"last_elapsed_ms",job.startedAt+Math.round(one.lastAt*1000)); // local only; freshness is relative to the actual sample
                    if(Double.isFinite(one.trendPerMinute())) put(row,"trend_per_min",rounded(one.trendPerMinute()));
                }
                signals.put(row);
            }
            JSONObject data=new JSONObject(); put(data,"tool","signal_record"); put(data,"outcome","ok"); put(data,"seconds",seconds); put(data,"signals",signals);
            JSONObject result=new JSONObject(); put(result,"ok",true); put(result,"data",data);
            JSONObject event=new JSONObject(); put(event,"type","action"); put(event,"action","assistant.tool"); put(event,"argument",request.toString()); put(event,"result",result);
            JSONObject evidence;
            synchronized(recordLock) {
                lastEvidence=null; diagnosisExchange=this;
                try { record(event); } finally { diagnosisExchange=null; }
                evidence=diagnosisCaptureFailed ? null : lastEvidence;
            }
            if(evidence==null) throw new AgentAuditSession.ModelFailure("capture_unavailable");
            return new AgentAuditSession.ToolResult(data,null,evidence);
        }

        public void stop() {
            stopped=true;
            long active=handle;
            if(active!=0) NativeCore.cancel(active);
        }

        /** Only the owner has anything to end: a second close must not cancel a later diagnosis on the same core. */
        public void close() {
            // The session is free at once, so a follow-up can start right away (REQ-062.3). The capture closes on the worker,
            // queued under the lock and therefore before any work of the next diagnosis.
            synchronized(diagnosisLock) {
                if(diagnosisOwner!=this) return;
                stop();
                if(!worker.isShutdown()) worker.execute(() -> {
                    synchronized(recordLock) {
                        if(diagnosisCapture!=null) {
                            try { diagnosisCapture.close(); } catch(IOException ignored) { }
                            diagnosisCapture=null; diagnosisCaptureRef=null;
                        }
                    }
                });
                diagnosisOwner=null;
            }
        }
    }

    /** REQ-061: read by the normal polling in addition to the selection; worker thread only writes it. */
    private volatile SignalRecord signalRecord;
    private void endSignalRecord(SignalRecord job) {
        if(signalRecord!=job) return;
        signalRecord=null; synchronized(recordLock) { diagnosisCapturing=false; }
    }
    private static double rounded(double value) { return Math.round(value*1000)/1000.0; }

    /** A diagnosis-only stream never changes the user's active recording or export settings. */
    private void prepareDiagnosisCapture() {
        synchronized(recordLock) {
            if(diagnosisCapture!=null) return;
            try {
                File directory=new File(getFilesDir(),"diagnosis-captures");
                if(!directory.isDirectory() && !directory.mkdirs()) throw new IOException("capture directory");
                File file=File.createTempFile("live-", ".jsonl", directory);
                diagnosisCapture=new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file),StandardCharsets.UTF_8));
                diagnosisCaptureRef=file.getName(); diagnosisCaptureBytes=0;
                JSONObject header=new JSONObject(); put(header,"type","session"); put(header,"schema","OBDENTIC-MOBILE"); put(header,"version",1); put(header,"mode","live"); put(header,"profile","live-diagnosis");
                String line=header.toString()+"\n"; diagnosisCapture.write(line); diagnosisCapture.flush();
                diagnosisCaptureBytes=line.getBytes(StandardCharsets.UTF_8).length;
            } catch(IOException e) {
                if(diagnosisCapture!=null) try { diagnosisCapture.close(); } catch(IOException ignored) { }
                diagnosisCapture=null;
                throw new AgentAuditSession.ModelFailure("capture_unavailable");
            }
        }
    }
    private void releaseWakeLock() { if(wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
    private void destroyCore() { if(core!=0) { NativeCore.destroy(core); core=0; } set("uds",new JSONObject()); }
    public void disconnect() {
        AppLog.i("conn","disconnect requested (mode "+mode+")");
        policy.stop(); main.removeCallbacks(retryTick); pendingProfile=""; sessionAddress=""; // REQ-020.4
        ++generation; plan.close(); stopScan(); Link active=transport; transport=null;
        boolean leave, manual, smartSessions=smartSessionOn;
        synchronized(stateLock) { JSONObject uds=state.optJSONObject("uds"); manual=!knowledgeJob && (udsJob || (uds!=null && uds.optBoolean("active"))); leave=manual || (!knowledgeJob && smartSessions); }
        if(!leave && active!=null) active.close();
        if(leave) worker.execute(() -> {
            try { if(core!=0) { smartSessionStop("disconnect"); /* REQ-040.7: 10 01 to every assumed session while the link is still open */ if(manual) execute("uds.disable",""); } } catch(Exception ignored) { /* a lost link stops tester present */ }
            finally { if(active!=null) active.close(); }
        });
        busy=false; worker.execute(() -> { closeRecording("disconnected","Verbindung getrennt"); gapReset(); }); set("phase","disconnected"); message("Getrennt"); stopForeground(STOP_FOREGROUND_REMOVE); releaseWakeLock();
        worker.execute(this::destroyCore);
    }
    private void fail(int token,Throwable error) {
        if(token!=generation) return;
        String text=error.getMessage()==null ? error.toString():error.getMessage();
        if(!sessionAddress.isEmpty()) AppLog.e("conn","session lost: "+text,error);
        else if(attemptFailures.first(text)) AppLog.e("conn","attempt failed: "+text,error);
        else AppLog.e("conn","attempt failed: "+text+" (repeated, stack trace omitted)"); // REQ-029.9
        endSession(text,false);
    }
    /** REQ-037.4: a gap open for MeasurementGap.idleLimitMs ends the session; the text states only what was observed. */
    private void idle(int token) {
        if(token!=generation) return;
        AppLog.i("conn","no values for "+MeasurementGap.idleLimitMs/1000+" s, disconnecting");
        endSession(idleNote()+" · Verbindung getrennt",true);
    }
    /** The observed condition only; no ignition or vehicle state is claimed. */
    static String idleNote() { long ms=MeasurementGap.idleLimitMs; return "Keine Messwerte seit "+(ms>=60_000 ? ms/60_000+" min" : ms/1000+" s"); }
    private void endSession(String text,boolean idle) {
        plan.close(); // REQ-057.5: nothing the plan still held for the lost connection runs later
        boolean live=mode.equals("live"), established=!sessionAddress.isEmpty(); sessionAddress="";
        String resume=established && !recordingProfile.equals(AUTO_PROFILE) ? ReconnectPolicy.resumeProfile(recordingProfile) : ""; // REQ-020.8: before the recording closes
        coverageLedgerFinish(); // #340: the core goes away next; store what the run credited
        Link active=transport; transport=null; if(active!=null) active.close(); destroyCore();
        String notice=coverageSaveNotice(); set("phase","error"); message(text+notice); closeRecording(idle ? "idle" : "error",text); if(!notice.isEmpty()) message(text+notice); /* closing the recording says its own message; a ledger that was not stored must stay readable */ gapReset(); // the session ended: no gap carries over (a failed job leaves the session ready and keeps it)
        long delay=!live ? -1 : idle ? policy.idle() : established ? policy.lost() : policy.failed(); // REQ-020.3: a lost session, or a failed automatic attempt; REQ-037.4: after a long gap at the long pause
        if(delay < 0) { pendingProfile=""; stopForeground(STOP_FOREGROUND_REMOVE); releaseWakeLock(); return; }
        if(established && !resume.isEmpty()) pendingProfile=resume; // a loss before the resume started keeps the pending profile
        String note=idle ? idleNote() : established ? "Verbindung verloren" : "Adapter nicht erreichbar", blocked=environmentBlocker();
        foreground(); // stays a foreground service while waiting, so the retry may start in the background
        if(blocked != null) { policy.block(); message(note+" · "+blocked+" · Automatische Verbindung wartet"); releaseWakeLock(); return; } // REQ-020.9
        schedule(delay,note);
    }
    /** REQ-029.2: every job (not the per-second reads) is logged with its duration. */
    private JSONObject execute(String action,String argument) throws Exception {
        if(action.equals("read") || action.equals("smart.session.step")) return executeNow(action,argument);
        if(action.equals("uds.tick")) { // REQ-029.8: every ~2 s in an extended session; only a problem is worth a line
            JSONObject result=executeNow(action,argument); JSONObject uds=result.optJSONObject("uds"); String problem=result.optString("error","");
            if(problem.isEmpty() && uds!=null && !uds.isNull("error")) problem=uds.optString("error");
            if(!result.optBoolean("ok",true) || !problem.isEmpty()) AppLog.w("job","uds.tick problem: "+problem);
            return result;
        }
        long start=SystemClock.elapsedRealtime(); AppLog.i("job",action+" start");
        try { JSONObject result=executeNow(action,argument); AppLog.i("job",action+" end ok="+result.optBoolean("ok")+" "+(SystemClock.elapsedRealtime()-start)+" ms"); return result; }
        catch(Exception e) { AppLog.e("job",action+" failed after "+(SystemClock.elapsedRealtime()-start)+" ms",e); throw e; }
    }
    private JSONObject executeNow(String action,String argument) throws Exception {
        if(action.equals("initialize") || action.equals("inventory") || action.equals("ecu.discover")
            || action.equals("uds.enable") || action.equals("uds.disable") || action.equals("knowledge.availability")) diagnosisEpoch++;
        JSONObject result=new JSONObject(NativeCore.execute(core,action,argument));
        if(action.equals("read") && mode.equals("live")) markTransitional(transitions,result,System.currentTimeMillis()); // REQ-060.1: before the raw record and the coverage fact; the demo vehicle has no transitions
        JSONObject uds=result.optJSONObject("uds");
        if(uds!=null) {
            boolean wasActive; synchronized(stateLock) { JSONObject old=state.optJSONObject("uds"); wasActive=old!=null && old.optBoolean("active"); }
            set("uds",uds);
            if(wasActive!=uds.optBoolean("active")) {
                diagnosisEpoch++;
                applyCatalog(new JSONObject(NativeCore.execute(core,"catalog","")));
                JSONArray selected; synchronized(stateLock) { selected=state.optJSONArray("selected"); }
                selectSignals(selected);
                componentSessionEnded(uds); // REQ-035.4: entries that needed the session are unavailable with the reason
            }
        }
        JSONObject event=new JSONObject(); put(event,"type","action"); put(event,"action",action); put(event,"argument",argument); put(event,"result",result);
        if(rotateBeforeRead && action.equals("read")) { rotateBeforeRead=false; synchronized(recordLock) { if(writer!=null && recordingProfile.equals(AUTO_PROFILE)) try { rotate(); } catch(IOException e) { AppLog.e("rec","rotate failed",e); } } } // acceptance seam: another thread's write rotated the file right before this raw record
        JSONObject stepData=action.equals("smart.session.step") ? result.optJSONObject("data") : null;
        boolean idle=stepData!=null && result.optBoolean("ok") && "idle".equals(stepData.optString("action")); // an idle scheduler step is no event: nothing was sent
        if(action.equals("smart.session.step") && smartSessionOn && result.optBoolean("ok")) smartSessionView=sessionView(result,""); // before the write: a rotation inside it must resume with the state this very step produced
        int serial=idle ? -1 : record(event); // captured under the same lock as the raw write
        lastRecorded=idle ? null : event; lastSerial=serial;
        if(action.equals("read")) coverageFact(argument,result,event,serial); // REQ-038.9: the fact follows the raw read it classifies
        // The diagnosis must audit the returned envelope and capture before reporting a link loss.
        if(diagnosisExchange!=null && action.equals("assistant.tool")) return result;
        Link active = transport; if(mode.equals("live") && active != null && !active.isOpen()) throw new IOException("BLE-Verbindung beendet; bitte neu verbinden");
        if(result.optBoolean("transport_uncertain")) { // REQ-040.6: stop-all; fail() closes the link, the reconnection creates a new core with full initialisation
            if(smartSessionOn) smartSessionHalted("transport_uncertain",result); // whichever request met the uncertainty: no 10 01, every assumption unconfirmed
            throw new IOException("Unzugeordnete Adapterantwort; Verbindung wird neu aufgebaut");
        }
        return result;
    }
    /** #256: a Knowledge signal can share its semantic with a standard PID (or with another ECU's signal), so its id here is the core's key; the semantic stays as "meaning" for labels. */
    private static JSONObject identify(JSONObject signal) {
        if(signal!=null && signal.has("key") && !signal.has("meaning")) { put(signal,"meaning",signal.optString("semantic")); put(signal,"semantic",signal.optString("key")); }
        return signal;
    }
    private void applyCatalog(JSONObject result) {
        JSONObject data=result.optJSONObject("data"); if(data==null) return;
        JSONArray next=data.optJSONArray("signals") == null ? new JSONArray() : data.optJSONArray("signals");
        for(int i=0;i<next.length();i++) identify(next.optJSONObject(i));
        synchronized(stateLock) {
            JSONArray previous=state.optJSONArray("signals");
            for(int i=0;i<next.length();i++) {
                JSONObject signal=next.optJSONObject(i);
                if(signal.has("status")) continue;
                for(int j=0;j<previous.length();j++) {
                    JSONObject old=previous.optJSONObject(j);
                    if(signal.optString("semantic").equals(old.optString("semantic")) && old.has("status")) put(signal,"status",old.optString("status"));
                }
            }
            Set<String> available=new HashSet<>();
            for(int i=0;i<next.length();i++) available.add(next.optJSONObject(i).optString("semantic"));
            values.keySet().retainAll(available);
            put(state,"values",new JSONArray(values.values()));
        }
        set("signals",next);
        set("udsCandidates",data.optInt("uds_candidates"));
        JSONArray candidates=data.optJSONArray("session_candidates")==null ? new JSONArray() : data.optJSONArray("session_candidates");
        for(int i=0;i<candidates.length();i++) identify(candidates.optJSONObject(i));
        set("sessionCandidates",candidates); // REQ-035.2: metadata only, never selectable before the session is active
        JSONObject knowledgeInfo=new JSONObject(); put(knowledgeInfo,"repository",text(data,"knowledge_repository")); put(knowledgeInfo,"revision",text(data,"knowledge_revision"));
        set("knowledge",knowledgeInfo);
        set("profiles",data.optJSONArray("profiles") == null ? new JSONArray() : data.optJSONArray("profiles"));
        JSONArray selected; synchronized(stateLock) { selected=state.optJSONArray("selected"); }
        selectSignals(selected);
    }
    public void setSignals(JSONArray semantics) {
        if(smartOn) { message("Messwertauswahl während Smart-Analyse gesperrt"); return; }
        synchronized(stateLock) { if(!state.optString("recording").isEmpty()) { message("Messwertauswahl während Aufnahme gesperrt"); return; } }
        selectSignals(semantics); clearComponent();
        storeSelection();
    }
    /** REQ-025.4: presets stay in the selected private vehicle record. */
    public void saveSignalPreset(String name, JSONArray semantics) {
        final String vin=selectedVin();
        final JSONArray draft;
        try { draft=new JSONArray(semantics.toString()); } catch(JSONException e) { message("Ungültige Messwertauswahl"); return; }
        vehicleAction(() -> {
            if(!mode.equals("live") || vin.isEmpty()) return "Zuerst ein Fahrzeug wählen";
            String error=vehicles.savePreset(vin,name,draft);
            return error==null ? "Vorlage gespeichert: "+name : error;
        });
    }
    /** Key prefix of a built-in preset: one of the catalog's former recording profiles (REQ-025.6). */
    public static final String BUILTIN="builtin:";
    public void applySignalPreset(String name) {
        vehicleAction(() -> {
            if(smartOn) return "Messwertauswahl während Smart-Analyse gesperrt";
            boolean builtin=name.startsWith(BUILTIN);
            if(builtin ? mode.equals("replay") : !mode.equals("live") || selectedVin().isEmpty()) return builtin ? "Im Replay nicht verfügbar" : "Zuerst ein Fahrzeug wählen";
            synchronized(stateLock) { if(!state.optString("recording").isEmpty()) return "Messwertauswahl während Aufnahme gesperrt"; }
            JSONArray preset=builtin ? builtinPreset(name.substring(BUILTIN.length())) : vehicles.preset(selectedVin(),name);
            if(preset==null) return "Vorlage nicht gefunden";
            JSONArray available=new JSONArray();
            synchronized(stateLock) {
                JSONArray catalog=state.optJSONArray("signals");
                for(int i=0;i<preset.length();i++) {
                    String wanted=preset.optString(i);
                    for(int j=0;j<catalog.length();j++) {
                        JSONObject signal=catalog.optJSONObject(j);
                        if(wanted.equals(signal.optString("semantic")) && !signal.optString("status").equals("unsupported")) { available.put(wanted); break; }
                    }
                }
            }
            selectSignals(available); clearComponent(); storeSelection();
            return "Vorlage angewendet · "+(preset.length()-available.length())+" nicht verfügbare Messwerte übersprungen";
        });
    }
    private JSONArray builtinPreset(String id) {
        synchronized(stateLock) { JSONArray profiles=state.optJSONArray("profiles");
            for(int i=0;profiles!=null && i<profiles.length();i++) if(id.equals(profiles.optJSONObject(i).optString("id"))) return profiles.optJSONObject(i).optJSONArray("signals"); }
        return null;
    }
    private void selectSignals(JSONArray semantics) {
        JSONArray checked=new JSONArray(); synchronized(stateLock) {
            JSONArray catalog=state.optJSONArray("signals");
            for(int i=0;i<semantics.length();i++) { String wanted=semantics.optString(i); boolean found=false;
                for(int j=0;j<catalog.length();j++) if(wanted.equals(catalog.optJSONObject(j).optString("semantic"))) found=true;
                if(found && checked.length()<32) checked.put(wanted);
            }
        } set("selected",checked);
    }
    public void runJob(String action) { startJob(action); }
    /** False when the job did not start (busy, blocked, unknown); the plan treats that like a failed job (REQ-057.4). */
    private boolean startJob(String action) {
        if(busy || !phase().equals("ready")) { message("Keine freie Verbindung für diesen Auftrag"); return false; }
        boolean knowledge=action.equals("ecu.discover") || action.equals("knowledge.learn") || action.equals(AVAILABILITY);
        boolean uds=action.equals("uds.enable") || action.equals("uds.disable");
        if(!action.equals("inventory") && !action.equals("dtc.scan") && !action.equals(THROUGHPUT) && !knowledge && !uds && !action.startsWith("read:")) { message("Unbekannter Diagnoseauftrag"); return false; }
        if(action.equals(THROUGHPUT) || knowledge) { String blocked=throughputBlocker(); if(blocked!=null) { message(blocked); return false; } }
        if(uds && (!mode.equals("live") || (action.equals("uds.enable") && !snapshot().optString("recording").isEmpty()))) { message("UDS nur mit echtem Adapter; vor dem Einschalten Aufnahme stoppen"); return false; }
        final String diagnosticVin;
        synchronized(stateLock) { JSONObject vehicle=state.optJSONObject("vehicle"); diagnosticVin=vehicle==null?"":vehicle.optString("vin"); }
        if(!plan.tryStart()) { message("Keine freie Verbindung für diesen Auftrag"); return false; } // REQ-057.6: of two simultaneous requests exactly one starts
        busy=true; udsJob=uds; gap.interrupt(); changed(); int token=generation; // REQ-037.1: a job pause restarts the failed-read timer
        final boolean[] succeeded={false};
        worker.execute(() -> { try {
            if(token!=generation) return;
            if(smartRunning) smartEnd("Auftrag gestartet: "+action,"conflicting_work",true); // REQ-036.1
            String argument=action.startsWith("read:") ? action.substring(5) : "";
            if(knowledge) execute("uds.disable","");
            // REQ-028.4/REQ-030.5: Knowledge jobs write into the running automatic recording; the throughput test sequence keeps its own file
            boolean own=action.equals(THROUGHPUT) || (knowledge && !recordingProfile.equals(AUTO_PROFILE));
            if(own) closeRecording("stopped","",false); // REQ-028.4: the automatic recording pauses, with a marker, while the job writes its own
            if(own && !beginRecording(action.equals(THROUGHPUT)?THROUGHPUT_PROFILE:action.replace('.','-'),new JSONArray())) return;
            knowledgeJob=knowledge;
            JSONObject result=execute(argument.isEmpty()?action:"read",argument);
            if(knowledge && result.optBoolean("ok") && result.optJSONObject("data")!=null && !diagnosticVin.isEmpty()) {
                String error=vehicles.setDiagnostic(diagnosticVin,action.equals("ecu.discover")?"ecu_discovery":action.equals(AVAILABILITY)?"availability":"knowledge_learning",result.optJSONObject("data"));
                if(error!=null && token==generation) message(error);
            }
            if(token!=generation) return;
            put(result,"action",action); // the Diagnose view names what was not determined
            if(!own) { String file; synchronized(stateLock) { file=activeRecording(); } if(!file.isEmpty()) put(result,"recording",file); } // the running file holds this job's TX/RX; an own-file job's file has ended
            set("jobResult",result);
            if(own || knowledge) {
                if(result.optBoolean("ok")) {
                    if(action.equals(THROUGHPUT)) set("throughput",result.opt("data"));
                    if(knowledge) {
                        String key=action.equals("ecu.discover")?"ecuDiscovery":action.equals(AVAILABILITY)?"availability":"knowledgeLearning";
                        set(key,result.opt("data"));
                        applyCatalog(execute("catalog",""));
                        if(action.equals("ecu.discover")) restoreSelection(diagnosticVin); // REQ-030.7: a stored Knowledge selection applies once its signals exist
                    }
                }
                JSONObject data=result.optJSONObject("data");
                String reason=!result.optBoolean("ok") || (data!=null && data.optBoolean("stopped")) ? "error"
                    : data!=null && data.optBoolean("truncated") ? "truncated" : "completed";
                if(own) closeRecording(reason,result.optString("error"));
            }
            if(action.equals("inventory")) { set("vehicle",result.opt("data")); if(result.optJSONObject("data") != null) applySupport(result.optJSONObject("data")); }
            if(action.equals("dtc.scan")) set("diagnostics",result.opt("data"));
            if(uds) applyCatalog(execute("catalog",""));
            if(!argument.isEmpty()) updateValue(argument,result);
            String notice=action.equals("inventory") ? vehicleNotice(observeVehicle(result.optJSONObject("data")),result.optJSONObject("data")) : "";
            if(action.equals("inventory") && mode.equals("live")) coverageStoredRefresh(); // the inventory may have switched the selected vehicle (REQ-038.10)
            message(result.optBoolean("ok") ? "Auftrag abgeschlossen: " + action + notice : result.optString("error"));
            succeeded[0]=result.optBoolean("ok");
        } catch(Throwable e) { fail(token,e); } finally { knowledgeJob=false; udsJob=false; if(token==generation) { busy=false; changed(); }
            boolean scan=autoScanWanted(), ok=succeeded[0]; // REQ-034.1/REQ-057.4: a failed survey job does not skip the scan; a failed scan is only its own result
            dispatch(token,action.equals("inventory") ? plan.manualInventoryFinished(token,ok,autoSurvey,scan) : plan.jobFinished(token,ok,scan)); } });
        return true;
    }
    private boolean autoScanWanted() { return autoScan && mode.equals("live") && autoDtcEnabled(this); }
    /** Executes the plan's next command: a job from the closed set, or REQ-020.8, the resume of the interrupted named recording after the automatic jobs of the reconnection. */
    private void dispatch(int token,ConnectionPlan.Command command) {
        String action;
        switch(command.kind) {
            case ECU_DISCOVER: action="ecu.discover"; break;
            case AVAILABILITY: action=AVAILABILITY; break;
            case DTC_SCAN: action="dtc.scan"; break;
            case RESUME_RECORDING: pendingProfile=""; if(!worker.isShutdown()) startRecording(command.profile); return;
            default: return;
        }
        if(!worker.isShutdown()) worker.execute(() -> { if(!startJob(action)) dispatch(token,plan.jobRejected(token,autoScanWanted())); });
    }
    /** REQ-022: action name and recording profile of the adapter throughput job (not a polling profile). */
    public static final String THROUGHPUT="adapter.throughput", THROUGHPUT_PROFILE="adapter-throughput", AVAILABILITY="knowledge.availability";
    /** REQ-022.1: the German reason why the throughput job cannot start now, or null. Live and ready only. */
    public static String throughputBlocker(JSONObject state) {
        String mode=state.optString("mode","live"), phase=state.optString("phase","idle");
        if(mode.equals("replay")) return "Nicht in der Wiedergabe einer Aufnahme";
        if(!phase.equals("ready")) return "Zuerst den Adapter verbinden";
        if(mode.equals("demo")) return "Nur mit echtem Adapter, nicht in der Demo";
        if(!state.optString("recording").isEmpty()) return "Zuerst die laufende Aufzeichnung stoppen";
        if(state.optBoolean("busy")) return "Ein anderer Auftrag läuft";
        return null;
    }
    private String throughputBlocker() { return throughputBlocker(snapshot()); }
    private void poll() {
        if(wakeLock!=null && SystemClock.elapsedRealtime()-lastWakeRefresh>5*60*1000L && (phase().equals("ready") || phase().equals("connecting") || policy.state()==ReconnectPolicy.State.WAITING)) {
            wakeLock.acquire(10*60*1000L); lastWakeRefresh=SystemClock.elapsedRealtime();
        }
        if(busy) gap.interrupt(); // reads are not being attempted: a pending window starts over (an open gap stays open)
        if(busy || !phase().equals("ready") || core==0) return;
        Link active=transport; if(mode.equals("live") && active!=null && !active.isOpen()) { fail(generation,new IOException("BLE-Verbindung beendet")); return; }
        int token=generation;
        synchronized(diagnosisLock) {
            if(diagnosisQueued) return;
        }
        try {
            smartTick(); // REQ-036: evaluates the triggers before the next read; default session only
            // REQ-027.2/.6: the session's tester present is due every poll, before and independent of any read; the core sends it at most every 2 s
            JSONObject uds; synchronized(stateLock) { uds=state.optJSONObject("uds"); }
            if(uds!=null && uds.optBoolean("active")) execute("uds.tick","");
            // Read the selection only now: a tick that ended the session has already removed the UDS signals from it
            JSONArray selected; synchronized(stateLock) { selected=state.optJSONArray("selected"); }
            long now=SystemClock.elapsedRealtime(); String semantic=null; long wait=-1; boolean probe=false, live=mode.equals("live");
            java.util.List<String> eligible=new java.util.ArrayList<>();
            for(int i=0;i<selected.length();i++) { String candidate=selected.optString(i);
                boolean unsupported=false; synchronized(stateLock) { JSONArray catalog=state.optJSONArray("signals");
                    for(int j=0;j<catalog.length();j++) { JSONObject signal=catalog.optJSONObject(j);
                        if(candidate.equals(signal.optString("semantic")) && signal.optString("status").equals("unsupported")) unsupported=true;
                    }
                }
                if(!unsupported) eligible.add(candidate);
            }
            SignalRecord job=live ? signalRecord : null; java.util.Set<String> extra=new java.util.HashSet<>();
            if(job!=null && job.over(now)) job=null; // the time is up, only the summary is still due (REQ-061.8)
            if(job!=null) for(String key:job.keys()) if(!eligible.contains(key)) { eligible.add(key); extra.add(key); } // REQ-061.1
            if(live) { gapApply(gap.select(eligible,smartRunning)); gapApply(gap.tick(now)); } // REQ-037.1: Smart retry waits count toward the gap
            if(live && gap.idleExpired(now)) { idle(token); return; } // REQ-037.4
            if(eligible.isEmpty() && !(live && gap.active())) return;
            if(live && gap.active()) { semantic=gap.nextProbe(now); wait=gap.probeWait(now); probe=semantic!=null; } // REQ-037.2: during a gap only a previously successful selected signal, at most every 5 s
            else synchronized(due) { semantic=PollSchedule.next(eligible,due,now); wait=PollSchedule.waitMs(eligible,due,now); }
            if(semantic!=null) {
                if(probe) { gapProbes++; publishGap(); }
                long started=SystemClock.elapsedRealtime();
                JSONObject result=execute("read",semantic); long ended=SystemClock.elapsedRealtime();
                if(job!=null) { JSONObject data=result.optJSONObject("data"); job.observe(semantic,MeasurementGap.finite(result) ? data.optDouble("value") : Double.NaN,data!=null && data.optBoolean("transitional"),ended); }
                if(token==generation) { if(!extra.contains(semantic)) updateValue(semantic,result); if(live) gapObserve(semantic,result,started,ended,eligible); }
                synchronized(due) { due.put(semantic,SystemClock.elapsedRealtime()+PollSchedule.period(intervals.get(semantic))); }
                wait=live && gap.active() ? gap.probeWait(SystemClock.elapsedRealtime()) : 0; // normal polling resumes right behind the first finite value
            }
            // Next read right behind this one (other queued work runs in between); the 500 ms tick only restarts an idle chain.
            if(wait>=0 && !worker.isShutdown()) { chained=true; worker.schedule(() -> { chained=false; poll(); },Math.min(wait,500),TimeUnit.MILLISECONDS); }
        } catch(Throwable e) { fail(token,e); }
        finally { if(token==generation) changed(); }
    }
    private void updateValue(String semantic,JSONObject result) {
        JSONObject row=new JSONObject(); put(row,"semantic",semantic); put(row,"updatedAt",System.currentTimeMillis());
        Object data=result.opt("data"); if(data instanceof JSONObject) { JSONObject object=(JSONObject)data;
            Iterator<String> keys=object.keys(); while(keys.hasNext()) { String key=keys.next(); put(row,key,object.opt(key)); }
        } else put(row,"value",data);
        if(row.isNull("error")) row.remove("error");
        if(row.isNull("value")) row.remove("value");
        if(row.optString("status").equals("unavailable") && !row.has("error")) put(row,"error","Messwert nicht verfügbar");
        if(!result.optBoolean("ok")) put(row,"error",result.optString("error"));
        synchronized(stateLock) {
            JSONArray catalog=state.optJSONArray("signals"); for(int i=0;i<catalog.length();i++) { JSONObject s=catalog.optJSONObject(i);
                if(semantic.equals(s.optString("semantic"))) { put(row,"title",s.optString("title",semantic)); if(!row.has("unit")) put(row,"unit",s.optString("unit")); if(s.has("meaning")) put(row,"meaning",s.optString("meaning")); } }
            put(row,"semantic",semantic); // the result carries the plain semantic; the row is keyed by the signal id
            JSONArray history = values.containsKey(semantic) ? values.get(semantic).optJSONArray("history") : null;
            if (history == null) history = new JSONArray();
            if (row.has("value") && !row.has("error") && !row.optBoolean("transitional") && Double.isFinite(row.optDouble("value",Double.NaN))) { // REQ-060.1: a transitional value is shown, never part of history, min or max
                JSONObject sample = new JSONObject(); put(sample,"at",row.optLong("timestamp_ms",row.optLong("updatedAt"))); put(sample,"value",row.optDouble("value"));
                history.put(sample); if(history.length()>300) history.remove(0);
            }
            put(row,"history",history);
            values.put(semantic,row); put(state,"values",new JSONArray(values.values()));
        } changed();
    }
    public void startRecording(String profileId) { worker.execute(() -> startRecordingNow(profileId)); }
    private void startRecordingNow(String profileId) {
        if(!phase().equals("ready")) { message("Zum Aufzeichnen zuerst verbinden"); return; }
        if(busy) { message("Zuerst laufenden Auftrag beenden"); return; }
        if(smartRunning) { message("Smart-Analyse läuft · benannte Aufzeichnung erst nach dem Stopp"); return; } // the analysis owns the selection and the recording; never silently ended
        JSONArray signals=null, periods=null; synchronized(stateLock) { JSONArray profiles=state.optJSONArray("profiles");
            for(int i=0;i<profiles.length();i++) if(profileId.equals(profiles.optJSONObject(i).optString("id"))) { signals=profiles.optJSONObject(i).optJSONArray("signals"); periods=profiles.optJSONObject(i).optJSONArray("intervals_ms"); } }
        if(profileId.equals("live-selection")) synchronized(stateLock) {
            try { signals=new JSONArray(state.optJSONArray("selected").toString()); }
            catch(JSONException e) { message("Ungültige Messwertauswahl"); return; }
            if(signals.length()==0) { message("Zuerst Messwerte wählen"); return; }
        }
        if(signals==null) { message("Unbekanntes Aufnahmeprofil"); return; }
        closeRecording("stopped","",false); // REQ-028.4: the automatic recording resumes only after the named one ends
        if(!beginRecording(profileId,signals)) return;
        synchronized(due) { due.clear(); intervals.clear(); for(int i=0;i<signals.length();i++) intervals.put(signals.optString(i),periods==null?PollSchedule.DEFAULT_PERIOD_MS:periods.optLong(i,PollSchedule.DEFAULT_PERIOD_MS)); }
        selectSignals(signals); message("Aufnahme läuft: " + profileId);
    }
    /** Opens a new recording file with its header and makes it the active recording; false (after a message) when that failed. */
    private boolean beginRecording(String profileId,JSONArray signals) {
        try {
            File directory=new File(getFilesDir(),"recordings"); if(!directory.exists() && !directory.mkdirs()) throw new IOException("Aufnahmeordner nicht verfügbar");
            boolean auto=profileId.equals(AUTO_PROFILE);
            String name=new SimpleDateFormat("yyyyMMdd-HHmmss-SSS",Locale.ROOT).format(new Date())+"-"+mode+(auto?"-auto":"")+".jsonl";
            synchronized(recordLock) {
                recordingOriginNanos=SystemClock.elapsedRealtimeNanos();
                fileGap=false; // a new file holds no gap until gapResume or a start says so
                writer=new BufferedWriter(new OutputStreamWriter(new FileOutputStream(new File(directory,name)),StandardCharsets.UTF_8));
                recordingBytes=0; recordingStartedAt=SystemClock.elapsedRealtime();
                int carried=coverageRecords; coverageRecords=0; fileSerial++; // REQ-038.9: the count of the file that ends here is what the next part's resume states
                set(auto?"autoRecording":"recording",name);
                JSONObject header=new JSONObject(); put(header,"type","session"); put(header,"schema","OBDENTIC-MOBILE"); put(header,"version",1); put(header,"mode",mode); put(header,"profile",profileId); put(header,"selected",signals);
                synchronized(stateLock) { put(header,"vehicle",state.opt("vehicle")); put(header,"diagnostics",state.opt("diagnostics")); put(header,"catalog",state.opt("signals")); put(header,"profiles",state.opt("profiles")); put(header,"component",state.opt("component")); } // REQ-035.4: preset provenance even when it was applied before this file existed
                // Notifications must not precede the header in the new evidence stream.
                record(header);
                if(writer==null) return false;
                if(smartOn) smartResume(); // REQ-036.5: every file of a running analysis starts with the set it continues
                smartSessionResume(); // REQ-040.8: and with the sessions it continues
                gapResume(); // REQ-037.3: every file of an open gap starts with it
                coverageResume(carried); // REQ-038.9: every file of a running Smart run starts with the part it continues
            }
            recordingProfile=profileId;
            AppLog.i("rec","start "+name+" profile "+profileId);
            return true;
        } catch(IOException e) { AppLog.e("rec","start failed",e); message(e.getMessage()); return false; }
    }
    public void stopRecording() {
        // A bounded native job owns the worker until it returns; closing its link cancels the pending exchange.
        if(knowledgeJob) { disconnect(); return; }
        if(!worker.isShutdown()) worker.execute(this::stopRecordingNow);
    }
    private void stopRecordingNow() { closeRecording("stopped",""); }
    private void closeRecording(String reason,String detail) { closeRecording(reason,detail,true); }
    private void closeRecording(String reason,String detail,boolean resumeAuto) {
        boolean ended=reason.equals("disconnected") || reason.equals("idle");
        if(ended || reason.equals("error")) coverageBoundary("disconnect"); // REQ-038.9: before the stop event and the end marker
        if(smartRunning) smartEnd("Aufzeichnung beendet: "+reason+(detail.isEmpty()?"":" ("+detail+")"),ended ? "disconnect" : reason.equals("error") ? "error" : "recording_lost",false); // the stop event precedes session_end
        synchronized(recordLock) { for(int i=0;i<2 && fileGap && writer!=null;i++) recordGap("end","stopped"); } // REQ-037.3: this file ends inside the gap; no recovery is claimed (a rotation inside the write continues it, so once more)
        boolean wasAuto=recordingProfile.equals(AUTO_PROFILE);
        recordingProfile=""; synchronized(due) { due.clear(); intervals.clear(); }
        boolean completed=false; String closed; synchronized(stateLock) { closed=activeRecording(); }
        synchronized(recordLock) {
            JSONObject end=new JSONObject(); put(end,"type","session_end"); put(end,"reason",reason); if(!detail.isEmpty()) put(end,"detail",detail); record(end);
            if(writer!=null) { try { writer.close(); completed=true; } catch(IOException e) { message("Aufnahme konnte nicht abgeschlossen werden: "+e.getMessage()); } writer=null; }
        }
        set("recording",""); set("autoRecording","");
        AppLog.i("rec","end "+closed+" reason "+reason+(detail.isEmpty()?"":" ("+detail+")"));
        if(reason.equals("disconnected") || (reason.equals("error") && linked)) AppLog.seal(); // REQ-029.1: one sealed log per connection; REQ-028.12: none per unreachable attempt
        if(completed && !wasAuto) message(reason.equals("stopped")?"Aufzeichnung gespeichert":reason.equals("completed")?"Messung gespeichert":reason.equals("error")?"Aufzeichnung mit Fehler beendet: "+detail:"Aufzeichnung nach Trennen gespeichert");
        if(completed && !closed.isEmpty() && RecordingExporter.auto(this) && (exportTarget!=null || !RecordingExporter.folder(this).isEmpty())) exportLater(closed); // REQ-018.4: any ending reason
        if(resumeAuto && completed && !wasAuto && (reason.equals("stopped") || reason.equals("completed")) && mode.equals("live") && phase().equals("ready")) startAutoRecording(); // REQ-028.4
    }
    /** The file being written, named or automatic, or "". Caller holds stateLock or does not need atomicity. */
    private String activeRecording() { String named=state.optString("recording"); return named.isEmpty() ? state.optString("autoRecording") : named; }
    /** REQ-028.1: worker thread. Live mode only; a failed start is reported and never stops the session. */
    private void startAutoRecording() {
        if(!autoRecordEnabled(this) || !mode.equals("live")) return;
        synchronized(recordLock) { if(writer!=null) return; }
        JSONArray selected; synchronized(stateLock) { selected=state.optJSONArray("selected"); }
        beginRecording(AUTO_PROFILE,selected==null?new JSONArray():selected);
    }
    /** Test seam (REQ-018): when set, replaces the stored folder as export destination. */
    public volatile RecordingExporter.Target exportTarget;
    private volatile boolean linked; // REQ-028.12: the current attempt reached the adapter link
    public void exportAll() { exportLater(null); }
    private void exportLater(String only) { if(!exporter.isShutdown()) exporter.execute(() -> exportNow(only)); }
    /** REQ-018.2/.3/.6: worker thread only. Copies completed recordings (all, or just {@code only}); the recording being written is never a candidate. */
    private void exportNow(String only) {
        RecordingExporter.Target target=exportTarget; String stored=RecordingExporter.folder(this);
        if(target==null) {
            if(stored.isEmpty()) { if(only==null) message("Kein Export-Ordner gewählt"); return; }
            try { target=RecordingExporter.tree(this,stored); } catch(RecordingExporter.Unavailable e) { exportUnavailable(); return; }
        }
        List<File> files=new ArrayList<>();
        synchronized(recordLock) { String active; synchronized(stateLock) { active=activeRecording(); }
            for(String name:RecordingExporter.completed(listRecords(),active)) if(only==null || name.equals(only)) try { files.add(recordingFile(name)); } catch(IOException ignored) { /* not an app-written name */ } }
        RecordingExporter.Result result=RecordingExporter.export(files,target);
        if(!result.unavailable) { RecordingExporter.Result logs=RecordingExporter.export(AppLog.sealed(),target); AppLog.i("export","recordings: "+result.message()+" · logs: "+logs.message()); } // REQ-029.6: sealed logs ride along, reported in the log only
        if(result.unavailable) exportUnavailable(); else message(result.message());
    }
    private void exportUnavailable() { if(exportTarget==null) RecordingExporter.setFolder(this,""); message(RecordingExporter.UNAVAILABLE); }
    private static String evidenceHash(String line) {
        try {
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(line.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex=new StringBuilder(64);
            for(byte b:digest) hex.append(String.format(Locale.ROOT,"%02x",b & 0xff));
            return hex.toString();
        } catch(java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private int record(JSONObject event) {
        put(event,"at",System.currentTimeMillis()); synchronized(recordLock) {
            JSONObject privateRef=null;
            if(diagnosisCapturing && diagnosisCapture!=null) {
                try {
                    long offset=diagnosisCaptureBytes; String line=event.toString();
                    diagnosisCapture.write(line); diagnosisCapture.newLine(); diagnosisCapture.flush(); diagnosisCaptureBytes+=line.getBytes(StandardCharsets.UTF_8).length+1;
                    if("assistant.tool".equals(event.optString("action"))) { privateRef=new JSONObject(); put(privateRef,"recording_ref",diagnosisCaptureRef); put(privateRef,"offset",offset); put(privateRef,"event_sha256",evidenceHash(line)); }
                } catch(IOException e) { diagnosisCaptureFailed=true; }
            }
            if(writer==null) { if("assistant.tool".equals(event.optString("action"))) lastEvidence=privateRef; return -1; }
            int serial=fileSerial; put(event,"offset_us",Math.max(0,(SystemClock.elapsedRealtimeNanos()-recordingOriginNanos)/1000));
            boolean evidence="assistant.tool".equals(event.optString("action")) && diagnosisExchange!=null;
            String name=null; long offset=0;
            if(evidence) {
                synchronized(stateLock) { name=activeRecording(); }
                offset=new File(new File(getFilesDir(),"recordings"),name).length();
            }
            try { String line=event.toString(); writer.write(line); writer.newLine(); writer.flush(); recordingBytes+=line.length()+1; if(event.optString("action").startsWith("coverage.")) coverageRecords++; rotateIfDue();
                if(evidence) { lastEvidence=new JSONObject(); put(lastEvidence,"recording_ref",name); put(lastEvidence,"offset",offset); put(lastEvidence,"event_sha256",evidenceHash(line)); }
                return serial; }
            catch(IOException e) { if(evidence) lastEvidence=privateRef; AppLog.e("rec","write failed",e); try { writer.close(); } catch(IOException ignored) {} writer=null; recordingProfile=""; synchronized(due) { due.clear(); intervals.clear(); } String failed; synchronized(stateLock) { failed=activeRecording(); } set("recording",""); set("autoRecording",""); message("Aufnahmefehler: "+e.getMessage());
                // REQ-018.4: a recording ended by a write error is auto-exported too (after the lock is released).
                if(!failed.isEmpty() && RecordingExporter.auto(this) && (exportTarget!=null || !RecordingExporter.folder(this).isEmpty()) ) exportLater(failed); return -1; }
        }
    }
    /** REQ-028.3: caller holds recordLock. Closes the automatic file as "rotated" and continues in a new one that starts with a fresh header. */
    private void rotateIfDue() throws IOException {
        if(!recordingProfile.equals(AUTO_PROFILE) || (recordingBytes<rotateBytes && SystemClock.elapsedRealtime()-recordingStartedAt<rotateMs)) return;
        String closed=rotate();
        if(!closed.isEmpty() && RecordingExporter.auto(this) && (exportTarget!=null || !RecordingExporter.folder(this).isEmpty()) ) exportLater(closed); // REQ-018.4: any ending reason
    }
    /** Caller holds recordLock and an automatic file is open. Ends it as "rotated" and continues in a new one; returns the closed name. */
    private String rotate() throws IOException {
        String closed; synchronized(stateLock) { closed=state.optString("autoRecording"); }
        JSONObject end=new JSONObject(); put(end,"type","session_end"); put(end,"reason","rotated"); put(end,"at",System.currentTimeMillis());
        put(end,"offset_us",Math.max(0,(SystemClock.elapsedRealtimeNanos()-recordingOriginNanos)/1000));
        writer.write(end.toString()); writer.newLine(); writer.flush(); writer.close(); writer=null; AppLog.i("rec","rotated "+closed);
        JSONArray selected; synchronized(stateLock) { selected=state.optJSONArray("selected"); }
        if(!beginRecording(AUTO_PROFILE,selected==null?new JSONArray():selected)) { recordingProfile=""; set("autoRecording",""); }
        return closed;
    }
    /** REQ-028.11: "Jetzt exportieren" - ends the running automatic file, seals the app log and exports everything completed; recording goes on. */
    public void exportCurrent() { if(!worker.isShutdown()) worker.execute(() -> {
        if(exportTarget==null && RecordingExporter.folder(this).isEmpty()) { message("Kein Export-Ordner gewählt"); return; }
        synchronized(recordLock) { if(writer!=null && recordingProfile.equals(AUTO_PROFILE)) try { rotate(); } catch(IOException e) { AppLog.e("rec","rotate failed",e); } }
        AppLog.seal(); exportLater(null);
    }); }
    /** REQ-028.7: removes completed automatic recordings; the running file, named recordings and a loaded replay stay. */
    public void deleteAutoRecordings() { if(!worker.isShutdown()) worker.execute(() -> {
        int removed=0; long freed=0;
        synchronized(recordLock) { String active; synchronized(stateLock) { active=activeRecording(); }
            File[] files=new File(getFilesDir(),"recordings").listFiles();
            if(files!=null) for(File file:files) { String name=file.getName();
                if(!file.isFile() || !name.endsWith("-auto.jsonl") || name.equals(active) || name.equals(replayFilename)) continue;
                long size=file.length(); if(file.delete()) { removed++; freed+=size; } } }
        message(removed+" automatische Aufnahmen gelöscht · "+freed/1024+" KB frei");
    }); }
    /** Live and demo adapter traffic; counted, and kept only in an active recording (raw TX/RX is for offline analysis, never shown). */
    private void wire(String direction,String text) {
        wireEvents.incrementAndGet();
        JSONObject event=new JSONObject(); put(event,"type","wire"); put(event,"direction",direction); put(event,"text",text); put(event,"at",System.currentTimeMillis()); record(event);
        LiveDiagnosisSource source=diagnosisExchange;
        if(source!=null && direction.equals("TX") && diagnosticCommand(wireCommand(text))) synchronized(recordLock) {
            if(diagnosisCaptureFailed) {
                source.blockedExchange="capture_unavailable";
                throw new IllegalStateException("Live diagnosis capture failed");
            }
        }
    }
    private final java.util.concurrent.atomic.AtomicLong wireEvents=new java.util.concurrent.atomic.AtomicLong();
    /** Monotonic count of live/demo wire events of this process; reading a recording never counts. For the no-traffic acceptance. */
    public long wireEventCount() { return wireEvents.get(); }
    private JSONArray recordsCache=new JSONArray(); private long recordsStamp=-1; private int recordsCount=-1;
    /** REQ-028.13: rebuilt only when the folder changes; snapshot() runs every 500 ms on the main thread. ponytail: the size of the file being written refreshes with the next folder change. */
    public synchronized JSONArray listRecords() {
        File directory=new File(getFilesDir(),"recordings"); String[] names=directory.list(); if(names==null) return new JSONArray();
        long stamp=directory.lastModified(); if(stamp==recordsStamp && names.length==recordsCount) return recordsCache;
        Arrays.sort(names,Collections.reverseOrder()); // names start with the timestamp: newest first
        JSONArray records=new JSONArray();
        for(String name:names) { File file=new File(directory,name); if(name.endsWith(".jsonl") && file.isFile()) { JSONObject row=new JSONObject(); put(row,"name",name); put(row,"bytes",file.length()); put(row,"modified",file.lastModified()); records.put(row); } }
        recordsCache=records; recordsStamp=stamp; recordsCount=names.length; return records;
    }
    public void deleteRecording(String filename) {
        if(!worker.isShutdown()) worker.execute(() -> deleteRecordingNow(filename));
    }
    private File recordingFile(String filename) throws IOException {
        if(filename==null || !filename.matches("[A-Za-z0-9_.-]+\\.jsonl")) throw new IOException("Ungültiger Aufnahmepfad");
        File filesDirectory=getFilesDir().getCanonicalFile();
        File directory=new File(filesDirectory,"recordings").getCanonicalFile();
        if(!filesDirectory.equals(directory.getParentFile())) throw new IOException("Ungültiger Aufnahmepfad");
        File file=new File(directory,filename).getCanonicalFile();
        if(!directory.equals(file.getParentFile()) || !filename.equals(file.getName())) throw new IOException("Ungültiger Aufnahmepfad");
        return file;
    }

    File replayDiagnosisSource(String filename) throws IOException {
        if (!"replay".equals(mode) || busy || !replayFilename.equals(filename))
            throw new IOException("Die gewählte Aufnahme ist noch nicht verfügbar");
        File file = recordingFile(filename);
        if (!file.isFile()) throw new IOException("Die gewählte Aufnahme ist nicht verfügbar");
        return file;
    }

    private void deleteRecordingNow(String filename) {
        File file;
        try { file=recordingFile(filename); }
        catch(IOException e) { message(e.getMessage()); return; }
        synchronized(recordLock) {
            String active;
            synchronized(stateLock) { active=activeRecording(); }
            if(filename.equals(active) && writer!=null) { message("Aufzeichnung vor dem Löschen stoppen"); return; }
            if(filename.equals(replayFilename)) { message("Im Replay geöffnete Aufzeichnung kann nicht gelöscht werden"); return; }
            if(!file.isFile()) { message("Aufnahme nicht gefunden"); return; }
            if(!file.delete()) { message("Aufnahme konnte nicht gelöscht werden"); return; }
        }
        message("Aufnahme endgültig gelöscht: " + filename);
    }
    public void openRecording(String filename) {
        if(filename==null || !filename.matches("[A-Za-z0-9_.-]+\\.jsonl")) { message("Ungültiger Aufnahmepfad"); return; }
        disconnect(); replayFilename=filename; set("replayFile",filename); int token=++generation; plan.open(token,false); busy=true; mode="replay"; set("mode",mode); set("phase","replay");
        worker.execute(() -> { boolean headerAccepted=false, coverageDone=false; JSONArray coverage=new JSONArray(); String coverageEnded=null; try { // REQ-038.9: the raw coverage records of the opened file, handed to the core as one part
            if(token!=generation)return;
            synchronized(stateLock) { values.clear(); } resetSessionData(); replayFilename=filename; set("replayFile",filename);
            destroyCore(); core=NativeCore.create((command,timeout) -> { throw new IOException("Offline replay cannot access an adapter"); });
            File file=recordingFile(filename);
            if(file.length()>64L*1024*1024) throw new IOException("Aufnahme größer als 64 MiB");
            try(BufferedReader input=new BufferedReader(new InputStreamReader(new FileInputStream(file),StandardCharsets.UTF_8))) {
                replayTransitions.reset(); boolean liveRecording=false;
                String line; int count=0; boolean headerFound=false, endFound=false; String outcome="", outcomeDetail=""; while((line=input.readLine())!=null && token==generation) {
                    if(endFound) throw new IOException("Daten nach dem Abschlussmarker");
                    if(line.length()>1048576 || ++count>200000) throw new IOException("Aufnahme überschreitet Leselimit");
                    JSONObject event=new JSONObject(line);
                    if(!headerFound) {
                        if(!event.optString("type").equals("session") || !event.optString("schema").equals("OBDENTIC-MOBILE") || event.optInt("version")!=1) throw new IOException("Unbekanntes Aufnahmeformat oder Version");
                        headerFound=true;
                        headerAccepted=true;
                        liveRecording=event.optString("mode").equals("live");
                    }
                    if(event.optString("action").startsWith("coverage.")) { coverage.put(event); continue; } // validate even when the envelope type is corrupt
                    if(event.optString("type").equals("session_end")) { endFound=true; outcome=event.optString("reason"); outcomeDetail=event.optString("detail"); coverageEnded=outcome; }
                    if(event.optString("type").equals("action")) { String action=event.optString("action"); if(action.equals("smart.set")) { set("replayLegacySmart",true); continue; } JSONObject result=event.optJSONObject("result"); if(result==null) continue;
                        if(action.equals("read")) { JSONObject recorded=result.optJSONObject("data");
                            JSONObject decoded=recorded==null?result:new JSONObject(NativeCore.execute(core,"replay.read",recorded.toString()));
                            if(liveRecording) markTransitional(replayTransitions,decoded,event.optLong("at")); // REQ-060.1: re-derived from the recorded order and times
                            updateValue(event.optString("argument"),decoded); result=decoded;
                        }
                        else if(action.equals("catalog")) { applyCatalog(result); continue; } // REQ-028.10: automatic files start before the handshake
                        else if(action.startsWith("smart.session.")) { replaySmartSession(action,event); continue; } // REQ-040.8: shown and re-decoded from the file, never sent
                        else if(action.equals("smart.plan")) { replaySmart(event); continue; } // REQ-039.8: shown from the file, never sent
                        else if(action.equals("measurement.gap")) { replayGap(event); continue; } // REQ-037.3: shown from the file, never sent
                        else if(action.equals("component.apply")) { JSONObject applied=result.optJSONObject("data"); if(applied!=null) { put(applied,"replay",true); set("component",applied); } continue; }
                        else if(action.equals("initialize")) { JSONObject support=result.optJSONObject("data"); if(support!=null) { restoreVehicle(support); applySupport(support); } continue; }
                        else if(action.equals("inventory")) { restoreVehicle(result.optJSONObject("data")); if(result.optJSONObject("data")!=null) applySupport(result.optJSONObject("data")); }
                        else if(action.equals(AVAILABILITY)) { set("availability",result.opt("data")); } // REQ-030.5: statuses are the job's own summary; raw TX/RX stay in the file
                        else if(action.equals(THROUGHPUT) || action.equals("ecu.discover") || action.equals("knowledge.learn")) {
                            JSONObject recorded=result.optJSONObject("data");
                            JSONObject decoded=recorded==null?result:new JSONObject(NativeCore.execute(core,"replay."+action,recorded.toString()));
                            if(decoded.optBoolean("ok")) set(action.equals(THROUGHPUT)?"throughput":action.equals("ecu.discover")?"ecuDiscovery":"knowledgeLearning",decoded.opt("data"));
                            if(action.equals("ecu.discover") && decoded.optBoolean("ok")) {
                                JSONArray extra=decoded.optJSONObject("data").optJSONArray("signals");
                                if(extra!=null) synchronized(stateLock) {
                                    JSONArray catalog=state.optJSONArray("signals");
                                    for(int i=0;i<extra.length();i++) { JSONObject signal=identify(extra.optJSONObject(i)); boolean found=false;
                                        for(int j=0;j<catalog.length();j++) if(signal.optString("semantic").equals(catalog.optJSONObject(j).optString("semantic"))) found=true;
                                        if(!found) catalog.put(signal);
                                    }
                                }
                            }
                            result=decoded;
                        }
                        else if(action.equals("dtc.scan")) {
                            JSONObject recorded=result.optJSONObject("data");
                            JSONObject decoded=recorded==null?result:new JSONObject(NativeCore.execute(core,"replay."+action,recorded.toString()));
                            set("diagnostics",decoded.opt("data"));
                            result=decoded;
                        }
                        set("jobResult",result);
                    } else if(event.optString("type").equals("session")) {
                        if(event.optJSONArray("catalog")!=null) set("signals",event.optJSONArray("catalog"));
                        if(event.optJSONArray("profiles")!=null) set("profiles",event.optJSONArray("profiles"));
                        selectSignals(event.optJSONArray("selected")==null?new JSONArray():event.optJSONArray("selected"));
                        if(event.optJSONObject("vehicle")!=null) restoreVehicle(event.optJSONObject("vehicle"));
                        if(event.optJSONObject("diagnostics")!=null && event.optJSONObject("diagnostics").has("raw_response")) { JSONObject decoded=new JSONObject(NativeCore.execute(core,"replay.dtc.scan",event.optJSONObject("diagnostics").toString())); set("diagnostics",decoded.opt("data")); }
                        set("replaySourceMode",event.optString("mode","unknown"));
                        if(event.optJSONObject("component")!=null && event.optJSONObject("component").length()>0) { JSONObject applied=new JSONObject(event.optJSONObject("component").toString()); put(applied,"replay",true); set("component",applied); } // the apply happened before this file began
                    }
                }
                if(!headerFound) throw new IOException("Leere Aufnahme");
                if(token==generation) { coverageDone=true; replayCoverage(file,coverage,coverageEnded); } // a Knowledge-pin mismatch of any part stops the replay here
                if(token==generation) { set("replayPartial",!endFound); set("replayOutcome",outcome); message(!endFound?"Teilaufnahme ohne Abschlussmarker: "+filename:outcome.equals("error")?"Aufnahme mit Fehler beendet: "+outcomeDetail:"Offline geöffnet ("+outcome+"): "+filename); }
            }
        } catch(Exception e) { if(token==generation) { if(!headerAccepted){replayFilename="";set("replayFile","");} set("replayPartial",true);
                if(headerAccepted && !coverageDone) { coverageDone=true; try { replayCoverage(recordingFile(filename),coverage,null); } catch(Exception ignored) { /* the first error is the one shown */ } } // facts before an unreadable line are still derived; the part ended interrupted
                message("Teilweise oder ungültige Aufnahme: " + e.getMessage()); } }
        finally { if(token==generation) { busy=false; changed(); } } });
    }
    /** REQ-038.9: derive runs from the opened file and related automatic recordings, identified by run ids anywhere within recording limits. */
    private void replayCoverage(File opened,JSONArray records,String ended) throws Exception {
        if(records.length()==0) return;
        Set<String> runs=coverageRuns(records);
        handCoveragePart(records,ended);
        File[] files=opened.getParentFile().listFiles(); int parts=1;
        if(files!=null) { Arrays.sort(files);
            Set<File> supplied=new HashSet<>(); boolean changed;
            do { changed=false;
                for(File file:files) {
                    if(parts>=65) break;
                    if(!file.isFile() || file.equals(opened) || supplied.contains(file) || !file.getName().endsWith("-auto.jsonl") || !namesRun(file,runs)) continue;
                    JSONArray more=new JSONArray(); String[] end={null};
                    try { readCoveragePart(file,more,end); } catch(IOException unreadable) { continue; }
                    if(more.length()==0) continue;
                    handCoveragePart(more,end[0]); parts++; supplied.add(file); runs.addAll(coverageRuns(more)); changed=true;
                }
            } while(changed && parts<65);
        }
        JSONObject derived=new JSONObject(NativeCore.execute(core,"replay.coverage",""));
        if(!derived.optBoolean("ok")) throw new IOException(derived.optString("error","Abdeckung nicht ableitbar"));
        set("coverage",derived.opt("data"));
    }
    private void handCoveragePart(JSONArray records,String ended) throws Exception {
        JSONObject argument=new JSONObject(); put(argument,"records",records); put(argument,"ended",ended==null ? JSONObject.NULL : ended);
        JSONObject handed=new JSONObject(NativeCore.execute(core,"replay.coverage.part",argument.toString()));
        if(!handed.optBoolean("ok")) throw new IOException(handed.optString("error","Abdeckung nicht lesbar"));
    }
    private static Set<String> coverageRuns(JSONArray records) {
        Set<String> runs=new HashSet<>();
        for(int i=0;i<records.length();i++) { JSONObject event=records.optJSONObject(i), result=event==null ? null : event.optJSONObject("result"); JSONObject data=result==null ? null : result.optJSONObject("data"); if(data!=null && data.opt("run") instanceof String) runs.add(data.optString("run")); }
        return runs;
    }
    /** Read every marker, including later runs, under the same limits as the replay reader. */
    private static boolean namesRun(File file,Set<String> runs) {
        JSONArray records=new JSONArray(); String[] end={null};
        try { readCoveragePart(file,records,end); } catch(IOException unreadable) { return false; }
        for(String run:coverageRuns(records)) if(runs.contains(run)) return true;
        return false;
    }
    /** All raw coverage records of a file in file order and how it ended; reading stops at an unreadable line (the part then ended interrupted), like the main replay. */
    private static void readCoveragePart(File file,JSONArray records,String[] ended) throws IOException {
        if(file.length()>64L*1024*1024) throw new IOException("Aufnahme größer als 64 MiB");
        try(BufferedReader input=new BufferedReader(new InputStreamReader(new FileInputStream(file),StandardCharsets.UTF_8))) {
            String line; int count=0; boolean first=true, endFound=false;
            while((line=input.readLine())!=null) {
                if(line.length()>1048576 || ++count>200000) throw new IOException("Aufnahme überschreitet Leselimit");
                if(endFound) { ended[0]=null; return; } // data after the end marker: invalid recording, the part counts as interrupted
                JSONObject event; try { event=new JSONObject(line); } catch(JSONException unreadable) { ended[0]=null; return; }
                if(first) { first=false; if(!event.optString("type").equals("session") || !event.optString("schema").equals("OBDENTIC-MOBILE") || event.optInt("version")!=1) throw new IOException("Unbekanntes Aufnahmeformat"); continue; }
                if(event.optString("action").startsWith("coverage.")) records.put(event);
                else if(event.optString("type").equals("session_end")) { endFound=true; ended[0]=event.optString("reason"); }
            }
        }
    }
    private void restoreVehicle(JSONObject vehicle) throws Exception {
        if(vehicle==null)return;
        String vin=vehicle.optString("vin","");
        if(!vin.isEmpty()) {
            JSONObject identity=new JSONObject(NativeCore.execute(core,"vin.describe",vin));
            if(identity.optBoolean("ok"))put(vehicle,"vin_identity",identity.optJSONObject("data"));
        }
        set("vehicle",vehicle);
    }
    public void onDestroy() { AppLog.i("service","destroy"); disconnect(); try { unregisterReceiver(bluetoothReceiver); } catch(IllegalArgumentException ignored) {} worker.execute(this::destroyCore); worker.shutdown(); exporter.shutdown(); listener=null; current=null; super.onDestroy(); }
    // ---- #291 / #382 (REQ-035, REQ-039): OBDentic component presets and the user-started Smart planner -----------------
    private static final int SMART_CHANGES=20;
    /** REQ-039.5: a planning step ends when every signal of its selection was attempted, at the latest after this long. */
    private static final long SMART_STEP_MAX_MS=10_000L;
    private volatile boolean smartOn;
    private volatile JSONObject smartLast; // goals and selection of the latest step; immutable once published (read by the writer thread on file rotation)
    private boolean smartRunning; // worker thread only, like the fields below
    private JSONArray smartSaved;
    private volatile JSONObject smartVersions; // the definition versions the run started with (REQ-039.10); null while no planner runs; read by the writer thread on rotation
    private String smartSelection="";
    private long smartStartedWall, smartLastStep;
    private final Set<String> smartAwaiting=new HashSet<>(); // keys of the selection not yet attempted since the last step
    private final Map<String,JSONObject> smartSkipped=new LinkedHashMap<>(); // signal key -> its latest skip with reason
    private final ArrayList<JSONObject> smartChanges=new ArrayList<>();

    private static String text(JSONObject object,String key) { return object==null || object.isNull(key) ? "" : object.optString(key); }
    private static JSONObject idleSmart() {
        JSONObject idle=new JSONObject(); put(idle,"active",false); put(idle,"reason",""); put(idle,"changes",new JSONArray()); put(idle,"goals",new JSONArray()); put(idle,"skipped",new JSONArray());
        return idle;
    }
    private JSONArray copyOf(String stateKey) {
        synchronized(stateLock) { JSONArray array=state.optJSONArray(stateKey); try { return array==null ? new JSONArray() : new JSONArray(array.toString()); } catch(JSONException e) { return new JSONArray(); } }
    }
    private static JSONObject copyOf(JSONObject object) { try { return new JSONObject(object.toString()); } catch(JSONException e) { throw new IllegalStateException(e); } }
    private boolean udsActive() { synchronized(stateLock) { JSONObject uds=state.optJSONObject("uds"); return uds!=null && uds.optBoolean("active"); } }
    private static JSONObject catalogEntry(JSONArray catalog,String key) {
        for(int i=0;i<catalog.length();i++) { JSONObject signal=catalog.optJSONObject(i); if(signal!=null && key.equals(signal.optString("semantic"))) return signal; }
        return null;
    }
    private String componentLabel(String id) {
        JSONArray list=ComponentPresets.list();
        for(int i=0;i<list.length();i++) if(list.optJSONObject(i).optString("id").equals(id)) return list.optJSONObject(i).optString("label");
        return null;
    }
    /** REQ-031.1: the measured availability entry of a Knowledge signal (this session first, else the selected vehicle record), or null. */
    private JSONObject availabilityEntry(String key) {
        JSONObject result; synchronized(stateLock) { result=state.optJSONObject("availability"); }
        if(result==null || result.optJSONArray("entries")==null) {
            result=null; JSONObject store=vehicles.snapshot(); JSONArray rows=store.optJSONArray("vehicles"); String selected=store.optString("selected");
            for(int i=0;rows!=null && i<rows.length();i++) if(selected.equals(rows.optJSONObject(i).optString("vin"))) result=rows.optJSONObject(i).optJSONObject("availability");
        }
        JSONArray entries=result==null ? null : result.optJSONArray("entries");
        for(int i=0;entries!=null && i<entries.length();i++) { JSONObject entry=entries.optJSONObject(i); if(entry!=null && key.equals(entry.optString("key"))) return entry; }
        return null;
    }
    /** REQ-035.2: "rejected" / "not_answered" for a Knowledge signal measured not to deliver (REQ-031), else "". detail[0] receives the NRC text. */
    private String measuredUnavailable(JSONArray catalog,String key,String[] detail) {
        JSONObject signal=catalogEntry(catalog,key); if(signal==null || !signal.has("definition_id")) return "";
        JSONObject entry=availabilityEntry(key); if(entry==null || "answered".equals(entry.optString("status"))) return "";
        if("rejected".equals(entry.optString("status"))) { detail[0]=entry.has("nrc") && !entry.isNull("nrc") ? String.format(Locale.ROOT,"NRC 0x%02X",entry.optInt("nrc")) : ""; return "rejected"; }
        return "not_answered";
    }
    /** One preset against the current catalog: every entry in preset order with its own status; nothing here talks to the adapter. */
    private JSONObject resolveComponent(String id,boolean includeExtended) {
        String label=componentLabel(id); if(label==null) throw new IllegalArgumentException("Unbekanntes Komponenten-Preset: "+id);
        JSONArray catalog=copyOf("signals"), candidates=copyOf("sessionCandidates"), semantics=null, list=ComponentPresets.list();
        for(int i=0;i<list.length();i++) if(list.optJSONObject(i).optString("id").equals(id)) semantics=list.optJSONObject(i).optJSONArray("signals");
        JSONObject resolved=ComponentPresets.resolve(id,catalog,candidates,includeExtended), reasons=resolved.optJSONObject("reasons");
        JSONArray keys=resolved.optJSONArray("selected");
        boolean knowledge=candidates.length()>0; for(int i=0;i<catalog.length();i++) if(catalog.optJSONObject(i).has("definition_id")) knowledge=true;
        JSONArray entries=new JSONArray(), selected=new JSONArray(), unavailable=new JSONArray(); JSONObject why=new JSONObject(); int next=0;
        for(int i=0;i<semantics.length();i++) {
            String semantic=semantics.optString(i), status=reasons==null ? "" : reasons.optString(semantic,""), detail="";
            JSONObject entry=new JSONObject(); put(entry,"semantic",semantic);
            if(status.isEmpty()) {
                String key=next<keys.length() ? keys.optString(next++) : "";
                if(key.isEmpty()) status="missing";
                else {
                    put(entry,"key",key); status="selected";
                    String[] nrc={""}; String measured=measuredUnavailable(catalog,key,nrc); if(!measured.isEmpty()) { status=measured; detail=nrc[0]; }
                    JSONObject signal=catalogEntry(catalog,key); if(signal!=null && signal.optBoolean("extended_session_required")) put(entry,"session",true);
                }
            } else if(status.equals("missing") && !knowledge) status="no_ecu"; // no identified ECU with Knowledge: nothing to match against
            put(entry,"status",status); if(!detail.isEmpty()) put(entry,"detail",detail);
            if(status.equals("selected")) selected.put(entry.optString("key")); else { unavailable.put(semantic); put(why,semantic,status); }
            entries.put(entry);
        }
        JSONObject out=new JSONObject(); put(out,"id",id); put(out,"label",label); put(out,"entries",entries); put(out,"selected",selected); put(out,"unavailable",unavailable); put(out,"reasons",why);
        put(out,"available",selected.length()); put(out,"total",semantics.length()); put(out,"requires_uds",resolved.optBoolean("requires_uds"));
        return out;
    }
    /** Entries that wait for or need the extended session are unavailable with the reason; the apply never sends another 10 03. */
    private static void markSessionUnavailable(JSONObject component,String detail) {
        JSONArray entries=component.optJSONArray("entries"); JSONObject why=component.optJSONObject("reasons");
        for(int i=0;i<entries.length();i++) { JSONObject entry=entries.optJSONObject(i); String status=entry.optString("status");
            if(status.equals("session_excluded") || status.equals("pending_uds")) { put(entry,"status","uds_unavailable"); put(entry,"detail",detail); put(why,entry.optString("semantic"),"uds_unavailable"); } }
    }
    /** REQ-027.1 preconditions of the closed enable path, as far as the service knows them; the core still validates the ECU target. */
    private String udsBlocker() {
        JSONObject now=snapshot(); JSONObject uds=now.optJSONObject("uds");
        if(!now.optString("mode","live").equals("live")) return "Nur im Livebetrieb verfügbar";
        if(!now.optString("phase").equals("ready")) return "Erst eine bereite Live-Verbindung herstellen";
        if(!now.optString("recording").isEmpty()) return "Während einer Aufzeichnung nicht aktivierbar";
        if(uds!=null && "indeterminate".equals(uds.optString("state"))) return "UDS-Sitzungsstatus unklar · Adapter neu verbinden";
        if(now.optBoolean("busy") || knowledgeJob) return "Ein Diagnoseauftrag läuft";
        return null;
    }
    /** REQ-035.3: worker thread; returns the message. Applies like a stored preset; the one explicit apply may activate the existing session once. */
    private String applyComponentNow(String id) {
        String label=componentLabel(id); if(label==null) return "Unbekanntes Komponenten-Preset";
        if(mode.equals("replay")) return "Im Replay nicht verfügbar";
        if(smartOn) return "Messwertauswahl während Smart-Analyse gesperrt";
        synchronized(stateLock) { if(!state.optString("recording").isEmpty()) return "Messwertauswahl während Aufnahme gesperrt"; }
        int token=generation;
        JSONObject uds=new JSONObject(); put(uds,"requested",false); String udsError="";
        if(resolveComponent(id,true).optBoolean("requires_uds") && !udsActive()) {
            String blocker=udsBlocker();
            if(blocker!=null) udsError=blocker;
            else {
                put(uds,"requested",true); busy=true; udsJob=true; changed();
                try {
                    JSONObject enabled=execute("uds.enable","");
                    if(!enabled.optBoolean("ok") || !udsActive()) { udsError=text(enabled,"error"); if(udsError.isEmpty()) udsError=text(enabled.optJSONObject("uds"),"error"); if(udsError.isEmpty()) udsError="UDS-Sitzung nicht aktiviert"; }
                    applyCatalog(execute("catalog",""));
                } catch(Throwable e) { fail(token,e); return e.getMessage()==null ? e.toString() : e.getMessage(); }
                finally { udsJob=false; if(token==generation) { busy=false; changed(); } }
            }
        }
        if(token!=generation) return "Verbindung beendet · Preset nicht angewendet";
        boolean active=udsActive(); put(uds,"active",active);
        JSONObject component=resolveComponent(id,active);
        if(!active) { if(udsError.isEmpty()) udsError="Erweiterte Sitzung nicht aktiv"; markSessionUnavailable(component,udsError); }
        else markSessionUnavailable(component,"nicht in der aktiven Sitzung");
        if(!udsError.isEmpty()) put(uds,"error",udsError);
        put(component,"uds",uds); put(component,"applied_at",System.currentTimeMillis());
        JSONObject knowledgeInfo; synchronized(stateLock) { knowledgeInfo=copyOf(state.optJSONObject("knowledge")==null ? new JSONObject() : state.optJSONObject("knowledge")); }
        put(component,"knowledge",knowledgeInfo);
        JSONObject published=copyOf(component); set("component",published);
        JSONObject envelope=new JSONObject(); put(envelope,"type","action"); put(envelope,"action","component.apply"); put(envelope,"argument",id);
        JSONObject recorded=new JSONObject(); put(recorded,"ok",true); put(recorded,"data",copyOf(component)); put(envelope,"result",recorded); record(envelope); // REQ-035.4
        JSONArray selected=component.optJSONArray("selected"), unavailable=component.optJSONArray("unavailable");
        if(selected.length()>0) { selectSignals(selected); storeSelection(); }
        StringBuilder names=new StringBuilder();
        for(int i=0;i<unavailable.length() && i<6;i++) { if(i>0) names.append(", "); names.append(SignalNames.shortName(unavailable.optString(i),unavailable.optString(i))); }
        if(unavailable.length()>6) names.append(" +").append(unavailable.length()-6);
        return label+" angewendet · "+selected.length()+" von "+component.optInt("total")+" verfügbar"+(unavailable.length()>0 ? " · nicht verfügbar: "+names : "")
            +(selected.length()==0 ? " · Auswahl unverändert" : "")
            +(uds.optBoolean("requested") && active ? " · UDS-Sitzung aktiviert" : !udsError.isEmpty() && component.optJSONObject("reasons").toString().contains("uds_unavailable") ? " · UDS nicht aktiv: "+udsError : "");
    }
    /** REQ-035.4: the session ended (switch, expiry, error, other operation): its entries become unavailable with the reason; the standard selection keeps polling. */
    private void componentSessionEnded(JSONObject uds) {
        if(uds.optBoolean("active")) return;
        String detail=text(uds,"error"); if(detail.isEmpty()) detail="Erweiterte Sitzung beendet";
        synchronized(stateLock) {
            JSONObject component=state.optJSONObject("component"); JSONArray entries=component==null ? null : component.optJSONArray("entries");
            if(entries==null || component.optBoolean("replay")) return;
            JSONArray selected=new JSONArray(), unavailable=new JSONArray(); JSONObject why=new JSONObject(); boolean ended=false;
            for(int i=0;i<entries.length();i++) { JSONObject entry=entries.optJSONObject(i);
                if(entry.optBoolean("session") && entry.optString("status").equals("selected")) { put(entry,"status","uds_ended"); put(entry,"detail",detail); ended=true; }
                if(entry.optString("status").equals("selected")) selected.put(entry.optString("key")); else { unavailable.put(entry.optString("semantic")); put(why,entry.optString("semantic"),entry.optString("status")); } }
            if(!ended) return;
            put(component,"selected",selected); put(component,"unavailable",unavailable); put(component,"reasons",why); put(component,"available",selected.length());
            JSONObject sessionState=component.optJSONObject("uds"); if(sessionState!=null) { put(sessionState,"active",false); put(sessionState,"error",detail); }
        }
        changed();
    }
    /** REQ-035.3: the explicit apply of one of the five built-in component presets. A separate path: never reached through the name of a stored preset, a profile or Knowledge. */
    public void applyComponentPreset(String id) {
        if(worker.isShutdown()) return;
        worker.execute(() -> { String result; try { result=applyComponentNow(id); } catch(RuntimeException e) { AppLog.e("component","apply failed",e); result="Komponenten-Preset nicht angewendet: "+(e.getMessage()==null ? e.toString() : e.getMessage()); } message(result); });
    }

    /** The selection was replaced by something other than the preset's own apply (manual choice, stored preset, restore, analysis): the status no longer describes it, so headers and replay must not claim it. */
    private void clearComponent() {
        synchronized(stateLock) { JSONObject component=state.optJSONObject("component"); if(component==null || component.length()==0) return; put(state,"component",new JSONObject()); }
        changed();
    }
    /** REQ-036.1: German reason why the smart analysis cannot start now, or null. A running analysis is never blocked by itself. */
    public static String smartBlocker(JSONObject state) {
        String mode=state.optString("mode","live"), phase=state.optString("phase","idle");
        if(mode.equals("replay")) return "Nicht in der Wiedergabe einer Aufnahme";
        if(mode.equals("demo")) return "Nur mit echtem Adapter, nicht in der Demo";
        if(!phase.equals("ready")) return "Zuerst den Adapter verbinden";
        if(!state.optString("recording").isEmpty()) return "Zuerst die benannte Aufzeichnung stoppen";
        JSONObject uds=state.optJSONObject("uds");
        if(uds!=null && (uds.optBoolean("active") || "indeterminate".equals(uds.optString("state")))) return "Erweiterte Sitzung aktiv oder unklar · zuerst beenden";
        if(state.optBoolean("busy")) return "Ein Auftrag läuft";
        return null;
    }
    public void startSmart() { if(!worker.isShutdown()) { pendingSmart.incrementAndGet(); worker.execute(() -> { try { startSmartNow(); } finally { pendingSmart.decrementAndGet(); } }); } }
    public void stopSmart() { if(!worker.isShutdown()) worker.execute(() -> { if(!smartRunning) message("Smart-Analyse läuft nicht"); else smartEnd("vom Nutzer gestoppt","user",true); }); }

    private void startSmartNow() {
        if(smartRunning) { message("Smart-Analyse läuft bereits"); return; }
        String blocked=smartBlocker(snapshot()); if(blocked!=null) { message("Smart-Analyse nicht gestartet: "+blocked); return; }
        if(copyOf("signals").length()==0) { message("Smart-Analyse nicht gestartet: keine Messwerte im Katalog"); return; }
        boolean open; String profile; synchronized(recordLock) { open=writer!=null; profile=recordingProfile; }
        if(open && !profile.equals(AUTO_PROFILE)) { message("Smart-Analyse nicht gestartet: benannte Aufzeichnung läuft"); return; }
        JSONArray userSelection=copyOf("selected");
        // REQ-036.1: the analysis only runs inside a running automatic recording; with the switch off it starts (and later ends) its own
        if(!open && !beginRecording(AUTO_PROFILE,userSelection)) { message("Smart-Analyse nicht gestartet: Aufzeichnung konnte nicht begonnen werden"); return; }
        smartRunning=true; smartSaved=userSelection; smartSelection=""; smartVersions=null; smartLastStep=0; smartStartedWall=System.currentTimeMillis();
        smartChanges.clear(); smartSkipped.clear(); smartAwaiting.clear(); smartLast=null; smartOn=true;
        coverageStart(); // REQ-038.9: the facts of this run go into the recording from here
        clearComponent(); // the planner chooses the selection from now on
        AppLog.i("smart","start"+(open ? "" : " in own recording"));
        JSONObject argument=new JSONObject(); put(argument,"unsupported",smartUnsupported());
        smartVersions=coverageCore("smart.plan.start",argument); // REQ-039.3: the core builds the catalog itself; the app only reports unsupported PIDs
        if(smartVersions==null) { smartEnd("Planer nicht gestartet: kein Abdeckungslauf","error",true); message("Smart-Analyse nicht gestartet: Aufzeichnung oder Abdeckungslauf nicht verfügbar"); return; }
        smartSessionStart(); // REQ-040.1: only here, after the user started this live run; never in demo or replay, at connect or reconnect
        smartStep();
        if(smartRunning) message("Smart-Analyse gestartet · Standard-Sitzung, nur Lesen"+(open ? "" : " · eigene Aufzeichnung (Dauer-Aufzeichnung ist aus)"));
    }
    /** The standard PIDs the vehicle does not report as supported: the only catalog fact the planner takes from the app. */
    private JSONArray smartUnsupported() {
        JSONArray unsupported=new JSONArray(), catalog=copyOf("signals");
        for(int i=0;i<catalog.length();i++) { JSONObject signal=catalog.optJSONObject(i); if(signal!=null && "unsupported".equals(signal.optString("status"))) unsupported.put(signal.optString("semantic")); }
        return unsupported;
    }
    /** The run clock of the coverage facts, in microseconds: the one time base of readings and plan steps. */
    private long smartNowUs() { synchronized(recordLock) { return coverageOffset(); } }
    /** {reason shown, token recorded} why the running analysis must end now, or null. REQ-039.1: user stop, disconnect, loss of the recording, error and conflicting work end it. */
    private String[] smartStop() {
        if(!mode.equals("live") || !phase().equals("ready")) return new String[]{"Verbindung nicht mehr bereit","disconnect"};
        if(udsActive()) return new String[]{"Erweiterte Sitzung aktiv","conflicting_work"};
        boolean open; String profile; synchronized(recordLock) { open=writer!=null; profile=recordingProfile; }
        if(!open) return new String[]{"Aufzeichnung verloren","recording_lost"};
        if(!profile.equals(AUTO_PROFILE)) return new String[]{"Benannte Aufnahme läuft","conflicting_work"};
        return null;
    }
    private void smartTick() throws Exception {
        if(!smartRunning) return;
        try { smartStep(); } catch(RuntimeException e) { AppLog.e("smart","step failed",e); smartEnd("Interner Fehler","error",true); }
        if(smartRunning) smartSessionTick(); // REQ-040: at most one session request per poll, only inside the running Smart run
    }
    /**
     * One planning step (REQ-039.5): asks the core for the next selection once every signal of the previous one was attempted (at most
     * {@link #SMART_STEP_MAX_MS} later, so a gap or a silent adapter cannot stall it), applies it and records the plan changes. Worker thread.
     */
    private void smartStep() {
        String[] stop=smartStop(); if(stop!=null) { smartEnd(stop[0],stop[1],true); return; }
        long mono=SystemClock.elapsedRealtime();
        if(smartLastStep!=0 && !smartAwaiting.isEmpty() && mono-smartLastStep<SMART_STEP_MAX_MS) return;
        JSONObject argument=new JSONObject(); put(argument,"now_us",smartNowUs());
        JSONObject plan=coverageCore("smart.plan.step",argument);
        if(plan==null) { smartEnd("Planer nicht verfügbar","error",true); return; }
        smartLastStep=mono;
        smartSessionWants=stringList(plan.optJSONArray("session_wants")); smartSessionFirstPass=plan.optBoolean("first_pass_done"); // REQ-040.5: the planner says which session signals are unfinished and when the standard pass is done
        JSONArray chosen=new JSONArray(), selection=plan.optJSONArray("selection");
        for(int i=0;selection!=null && i<selection.length();i++) chosen.put(selection.optJSONObject(i).optString("key"));
        String selectionKey=chosen.toString(); boolean changedSelection=!selectionKey.equals(smartSelection);
        if(changedSelection) { selectSignals(chosen); smartSelection=selectionKey; }
        smartAwaiting.clear(); JSONArray applied=copyOf("selected"); for(int i=0;i<applied.length();i++) smartAwaiting.add(applied.optString(i));
        JSONArray goals=plan.optJSONArray("goals"); if(goals==null) goals=new JSONArray();
        JSONObject last=new JSONObject(); put(last,"goals",goals); put(last,"selected",applied); smartLast=last; // before the records: a rotation inside them continues with this very plan
        if(changedSelection) recordSmart(smartData("selection",applied)); // the plan's selection: replay shows the tiles of what was read
        JSONArray events=plan.optJSONArray("events");
        for(int i=0;events!=null && i<events.length();i++) smartEvent(events.optJSONObject(i));
        JSONObject view=new JSONObject(); put(view,"active",true); put(view,"since",smartStartedWall); put(view,"selected_count",applied.length());
        put(view,"goals",goals); put(view,"session_targets",plan.optInt("session_targets")); put(view,"skipped",new JSONArray(smartSkipped.values()));
        put(view,"changes",new JSONArray(smartChanges)); put(view,"reason","");
        synchronized(stateLock) { put(view,"recording",activeRecording()); put(state,"smart",view); }
    }
    /** The data of a plan record that is no goal event: kind, the definition versions in force and, for a selection, the keys. */
    private JSONObject smartData(String kind,JSONArray selected) {
        JSONObject data=new JSONObject(); put(data,"kind",kind); put(data,"goal",JSONObject.NULL); put(data,"reason",JSONObject.NULL); put(data,"inputs",new JSONArray());
        JSONObject versions=smartVersions; if(versions!=null) { put(data,"goal_definition",versions.optInt("goal_definition")); put(data,"knowledge_revision",versions.optString("knowledge_revision")); }
        if(selected!=null) put(data,"selected",selected);
        return data;
    }
    /** One plan event of the core: a context end is a coverage fact, everything else a recorded and shown plan change (REQ-039.8). */
    private void smartEvent(JSONObject event) {
        String kind=event.optString("kind");
        if(kind.equals("context_ended")) { smartContextEnd(event); return; }
        recordSmart(event);
        JSONObject change=new JSONObject(); put(change,"at",System.currentTimeMillis()); put(change,"mono_ms",SystemClock.elapsedRealtime());
        for(String name:new String[]{"kind","goal","by","reason","signal"}) put(change,name,text(event,name));
        if(event.has("retry_in_ms") && !event.isNull("retry_in_ms")) put(change,"retry_at_mono",SystemClock.elapsedRealtime()+event.optLong("retry_in_ms"));
        if(kind.equals("skipped")) smartSkipped.put(text(event,"signal"),change);
        else { smartChanges.add(change); while(smartChanges.size()>SMART_CHANGES) smartChanges.remove(0); }
        AppLog.i("smart",kind+" "+(event.isNull("goal") ? "-" : event.optString("goal"))+" "+text(event,"reason")); // goals and reasons only; no signal, no reading
    }
    /** REQ-039.12: a goal context whose contiguous interval ended; the ledger ends its segments at the run clock (the readings after it were never counted toward it). */
    private void smartContextEnd(JSONObject event) {
        synchronized(recordLock) {
            if(coverageRun==null || writer==null) return;
            JSONObject data=new JSONObject(); put(data,"run",coverageRun); put(data,"context",event.optString("goal")); put(data,"goal_definition",event.optInt("goal_definition"));
            put(data,"knowledge_revision",event.optString("knowledge_revision")); put(data,"run_offset_us",coverageOffset());
            coverageWrite("coverage.context_end",data);
        }
    }
    /** REQ-039.8: one plan change into the running recording (the action envelope; replay shows it without traffic). */
    private void recordSmart(JSONObject data) {
        String seam=text(data,"kind"); if(seam.equals("stopped") && !data.isNull("goal")) seam=""; // test seam: "stopped" is the run's own stop record, not a goal's end
        if(!rotateAfterSmart.isEmpty() && rotateAfterSmart.equals(seam)) { rotateAfterSmart=""; synchronized(recordLock) { recordingStartedAt=SystemClock.elapsedRealtime()-rotateMs-1; } }
        JSONObject envelope=new JSONObject(), result=new JSONObject(); put(envelope,"type","action"); put(envelope,"action","smart.plan"); put(envelope,"argument","");
        put(result,"ok",true); put(result,"data",copyOf(data)); put(envelope,"result",result); record(envelope);
    }
    /** Writer thread or worker: the new file of a rotation starts with the goals and the selection it continues. */
    private void smartResume() {
        JSONObject last=smartLast; if(last==null) return;
        JSONObject data=smartData("resume",last.optJSONArray("selected")); put(data,"goals",last.optJSONArray("goals"));
        JSONObject envelope=new JSONObject(), result=new JSONObject(); put(envelope,"type","action"); put(envelope,"action","smart.plan"); put(envelope,"argument","");
        put(result,"ok",true); put(result,"data",data); put(envelope,"result",result); record(envelope);
    }
    /** The counting side of a read: the planner takes the reading and says which goal contexts it counts toward (REQ-039.2). null: no planner, the fact counts as the baseline. */
    private JSONArray smartObserve(String key,JSONObject fact,JSONObject result) {
        if(!smartRunning || smartVersions==null) return null;
        JSONObject data=result.optJSONObject("data"), argument=new JSONObject(); put(argument,"fact",fact); put(argument,"gap",gap.active());
        Object value=result.optBoolean("ok") && data!=null && !data.isNull("value") ? data.opt("value") : null;
        if(value instanceof Number) put(argument,"value",((Number)value).doubleValue());
        smartAwaiting.remove(key);
        JSONObject observed=coverageCore("smart.plan.observe",argument);
        return observed==null ? null : observed.optJSONArray("contexts");
    }
    /**
     * Ends the analysis (user, error, disconnect, recording loss, job, extended session): the goals in progress end with the reason, the
     * user's selection is restored, an own recording is closed. The stop events precede the run's last record.
     */
    private void smartEnd(String reason,String token,boolean closeOwned) {
        if(!smartRunning) return;
        smartSessionStop(token); // REQ-040.7: the sessions return to the standard session first, while the link may still carry the requests
        smartOn=false; // before the stop events: a rotation inside record() must not resume this analysis in the new file
        JSONArray saved=smartSaved==null ? new JSONArray() : smartSaved;
        selectSignals(saved); // the user's own selection, restored before the stop events: a rotation inside those writes must start its header with it; nothing the planner chose was ever stored
        JSONObject argument=new JSONObject(); put(argument,"now_us",smartNowUs()); put(argument,"reason",token);
        JSONObject stopped=coverageCore("smart.plan.stop",argument); JSONArray events=stopped==null ? null : stopped.optJSONArray("events");
        for(int i=0;events!=null && i<events.length();i++) smartEvent(events.optJSONObject(i));
        JSONObject end=smartData("stopped",saved); put(end,"reason",token); recordSmart(end);
        coverageEnd(); // REQ-038.9: the run's last record; a rotation inside the stop event above already continued the run in the new file
        coverageLedgerFinish(); // #340: that record counts, then the vehicle ledger is stored
        smartRunning=false; smartSaved=null; smartLast=null; smartVersions=null; smartAwaiting.clear();
        JSONObject idle=idleSmart(); put(idle,"reason",reason); put(idle,"changes",new JSONArray(smartChanges));
        synchronized(stateLock) { put(state,"smart",idle); }
        AppLog.i("smart","end: "+token);
        message("Smart-Analyse beendet · "+reason+coverageSaveNotice());
        if(closeOwned && !autoRecordEnabled(this) && recordingProfile.equals(AUTO_PROFILE)) closeRecording("stopped","",false);
    }
    /** REQ-039.8: shows a recorded plan change from the file, never sent. Goals are rebuilt from the changes; a resume record restates them; the selection follows the recorded plan. */
    private void replaySmart(JSONObject event) {
        JSONObject result=event.optJSONObject("result"), data=result==null ? null : result.optJSONObject("data"); if(data==null) return;
        String kind=data.optString("kind"), goal=text(data,"goal");
        synchronized(stateLock) {
            JSONObject current=state.optJSONObject("smart");
            if(current==null || !current.optBoolean("replay")) { current=idleSmart(); put(current,"replay",true); put(state,"smart",current); put(state,"component",new JSONObject()); } // the first recorded plan replaces the selection the header's preset described
            if(!kind.equals("selection")) {
                JSONArray goals=current.optJSONArray("goals"), next=new JSONArray();
                if(kind.equals("resume")) { JSONArray stated=data.optJSONArray("goals"); for(int i=0;stated!=null && i<stated.length();i++) next.put(stated.optJSONObject(i)); }
                else {
                    for(int i=0;goals!=null && i<goals.length();i++) { JSONObject row=goals.optJSONObject(i); if(goal.equals(row.optString("goal")) || kind.equals("stopped") && goal.isEmpty()) continue; next.put(row); }
                    String phase=kind.equals("started") || kind.equals("resumed") ? "serving" : kind.equals("interrupted") ? "interrupted" : kind.equals("completed") ? "complete" : "";
                    if(!phase.isEmpty()) { JSONObject row=new JSONObject(); put(row,"goal",goal); put(row,"phase",phase); put(row,"by",text(data,"by")); put(row,"reason",JSONObject.NULL); put(row,"warm",JSONObject.NULL); next.put(row); }
                }
                put(current,"goals",next);
                JSONObject change=new JSONObject(); put(change,"at",event.optLong("at")); put(change,"mono_ms",event.optLong("offset_us")/1000);
                for(String name:new String[]{"kind","goal","by","reason","signal"}) put(change,name,text(data,name));
                if(kind.equals("skipped")) { JSONArray skipped=current.optJSONArray("skipped"); if(skipped==null) { skipped=new JSONArray(); put(current,"skipped",skipped); } skipped.put(change); }
                else if(!kind.equals("resume")) { JSONArray changes=current.optJSONArray("changes"); changes.put(change); while(changes.length()>SMART_CHANGES) changes.remove(0); }
                if(kind.equals("stopped") && goal.isEmpty()) put(current,"reason",text(data,"reason"));
            }
        }
        JSONArray selected=data.optJSONArray("selected"); if(selected!=null) selectSignals(selected);
        changed();
    }
    // ---- #396 (REQ-040.1/.5/.7/.8/.9/.10): Smart's extended sessions, scheduled by the core, shown per ECU, recorded and replayed -----
    /** A successful smart.session.start and no stop since. The worker writes it; disconnect() reads it to return the sessions while the link is still open. */
    private volatile boolean smartSessionOn;
    private volatile JSONObject smartSessionView; // the latest published view: immutable once published, read when a recording rotates
    private List<String> smartSessionWants=new ArrayList<>(); private boolean smartSessionFirstPass; // worker only, from the latest planner step
    private final Set<String> smartSessionSettled=new HashSet<>(), smartSessionRefusals=new HashSet<>(); // signals needing no more reads this run; targets whose refusal is already in the ledger
    private final Map<String,Long> smartSessionDue=new HashMap<>();
    private JSONObject lastRecorded; private int lastSerial=-1; // worker: the record of the latest executeNow, null when it wrote none
    private int replaySessionDecoded, replaySessionUndecoded; // replay: session reads re-decoded offline, and those without a value
    private static final String[] SESSION_STOP_REASONS={"user","disconnect","error","conflicting_work","recording_lost"};

    private static List<String> stringList(JSONArray array) { List<String> list=new ArrayList<>(); for(int i=0;array!=null && i<array.length();i++) list.add(array.optString(i)); return list; }
    private void publishSessions(JSONObject view) { smartSessionView=view; set("smartSession",view); }
    /** Worker. REQ-040.1: once, right after the user's live Smart run began. The core refuses it when no such run, no initialised engine target or a manual session exists; nothing is sent here. */
    private void smartSessionStart() {
        smartSessionOn=false; smartSessionWants=new ArrayList<>(); smartSessionFirstPass=false; smartSessionSettled.clear(); smartSessionRefusals.clear(); smartSessionDue.clear(); smartSessionView=null;
        set("smartSession",new JSONObject());
        if(!mode.equals("live") || core==0) return;
        if(copyOf("sessionCandidates").length()==0) return; // no session-flagged Knowledge signal of an identified ECU: this run reads in the standard session only
        try {
            JSONObject result=execute("smart.session.start","");
            if(result.optBoolean("ok")) { smartSessionOn=true; publishSessions(sessionView(result,"")); }
            else {
                String why=result.optString("error","Sitzungen nicht verfügbar"); JSONObject view=new JSONObject();
                put(view,"running",false); put(view,"count",0); put(view,"lines",new JSONArray()); put(view,"refusal",why); publishSessions(view); AppLog.i("smart","sessions not started: "+why);
            }
        } catch(Exception e) { AppLog.e("smart","session start failed",e); fail(generation,e); }
    }
    /** The view of the sessions from one core envelope: one line per Smart-owned target with its observed state, the app's assumption, isolation and the scheduler's standing. A non-empty reason marks the end. */
    private static JSONObject sessionView(JSONObject envelope,String reason) {
        JSONObject data=envelope.optJSONObject("data"), uds=envelope.optJSONObject("uds");
        JSONArray entries=uds==null ? null : uds.optJSONArray("targets"), slots=data==null ? null : data.optJSONArray("targets"), restricted=data==null ? null : data.optJSONArray("session_restricted"), closes=data==null ? null : data.optJSONArray("closes");
        Map<String,JSONObject> lines=new LinkedHashMap<>();
        for(int i=0;entries!=null && i<entries.length();i++) {
            JSONObject entry=entries.optJSONObject(i); if(entry==null || !"smart".equals(entry.optString("owner"))) continue;
            JSONObject line=new JSONObject(); put(line,"request",entry.optString("target")); put(line,"responder",entry.optString("responder"));
            for(String name:new String[]{"observed","nrc","observed_age_ms","assumed","isolation","maintained_age_ms"}) if(entry.has(name) && !entry.isNull(name)) put(line,name,entry.opt(name));
            lines.put(entry.optString("target")+"|"+entry.optString("responder"),line);
        }
        for(int i=0;slots!=null && i<slots.length();i++) {
            JSONObject slot=slots.optJSONObject(i); if(slot==null) continue; String id=slot.optString("request")+"|"+slot.optString("responder"); JSONObject line=lines.get(id);
            if(line==null) { line=new JSONObject(); put(line,"request",slot.optString("request")); put(line,"responder",slot.optString("responder")); put(line,"observed","never"); put(line,"assumed","default"); lines.put(id,line); }
            for(String name:new String[]{"standing","wait_ms","failures","closing","capacity_limited"}) if(slot.has(name) && !slot.isNull(name)) put(line,name,slot.opt(name));
        }
        for(int i=0;restricted!=null && i<restricted.length();i++) {
            JSONObject refusal=restricted.optJSONObject(i), target=refusal==null ? null : refusal.optJSONObject("target"); if(target==null) continue;
            JSONObject line=lines.get(target.optString("request")+"|"+target.optString("responder")); if(line!=null) put(line,"refused_code",refusal.optInt("response_code"));
        }
        for(int i=0;closes!=null && i<closes.length();i++) {
            JSONObject close=closes.optJSONObject(i), target=close==null ? null : close.optJSONObject("target"); if(target==null) continue;
            JSONObject line=lines.get(target.optString("request")+"|"+target.optString("responder")); if(line!=null) put(line,"close_confirmed",close.optBoolean("confirmed"));
        }
        int assumed=0; JSONArray array=new JSONArray();
        for(JSONObject line:lines.values()) { if("extended".equals(line.optString("assumed"))) assumed++; array.put(line); }
        JSONObject view=new JSONObject(); put(view,"running",reason.isEmpty()); put(view,"count",reason.isEmpty() ? assumed : 0); put(view,"lines",array); put(view,"reason",reason);
        return view;
    }
    /** Worker. One scheduler step per poll inside the running Smart run: the core picks at most one request (maintenance first), the app records the event and the ledger facts. */
    private void smartSessionTick() throws Exception {
        if(!smartSessionOn) return;
        long now=SystemClock.elapsedRealtime(); JSONArray needed=new JSONArray();
        for(String key:smartSessionWants) {
            if(smartSessionSettled.contains(key)) continue;
            Long due=smartSessionDue.get(key); JSONObject want=new JSONObject(); put(want,"key",key); put(want,"priority",1); put(want,"due_in_ms",due==null ? 0 : Math.max(0,due-now)); needed.put(want);
        }
        JSONObject argument=new JSONObject(); put(argument,"first_pass_done",smartSessionFirstPass); put(argument,"needed",needed);
        JSONObject result=execute("smart.session.step",argument.toString());
        JSONObject record=lastRecorded; int serial=lastSerial; // before any further execute
        JSONObject report=result.optJSONObject("data");
        if(!result.optBoolean("ok") || report==null) { smartSessionHalted("error",result); return; }
        JSONArray rejected=report.optJSONArray("rejected");
        for(int i=0;rejected!=null && i<rejected.length();i++) { JSONObject item=rejected.optJSONObject(i); if(item!=null && !item.isNull("key")) smartSessionSettled.add(item.optString("key")); } // REQ-040.12: not an eligible engine session signal: never needed
        String signal=text(report,"signal");
        if(report.optString("action").equals("read") && !signal.isEmpty()) {
            smartSessionDue.put(signal,SystemClock.elapsedRealtime()+PollSchedule.DEFAULT_PERIOD_MS);
            JSONObject read=report.optJSONObject("read");
            if(read!=null && record!=null) { JSONObject fact=new JSONObject(); put(fact,"ok",true); put(fact,"data",read); markTransitional(transitions,fact,System.currentTimeMillis()); coverageFact(signal,fact,record,serial); } // REQ-040.9: counts only as a decoded read of the owning ECU, with the states of the read
            String effect=report.optString("effect"); JSONObject resolved=report.optJSONObject("resolved");
            if(effect.equals("unsupported") || effect.equals("restricted") || effect.equals("rejected")) smartSessionSettled.add(signal);
            if(resolved!=null && resolved.optString("outcome").equals("signal_only")) smartSessionSettled.add(resolved.optString("signal"));
            if(effect.equals("value")) smartSkipped.remove(signal); // it was announced as session-restricted before sessions existed
        }
        JSONArray refusals=report.optJSONArray("session_restricted");
        for(int i=0;record!=null && refusals!=null && i<refusals.length();i++) { // REQ-038.5: a definitive refusal leaves the target's signals session-restricted in the ledger
            JSONObject refusal=refusals.optJSONObject(i), target=refusal==null ? null : refusal.optJSONObject("target");
            if(target==null || !smartSessionRefusals.add(target.optString("request")+"|"+target.optString("responder"))) continue;
            JSONArray list=refusal.optJSONArray("signals");
            for(int j=0;list!=null && j<list.length();j++) {
                JSONObject item=list.optJSONObject(j); if(item==null) continue;
                JSONObject data=new JSONObject(); put(data,"target_id",item.optString("target_id"));
                JSONObject fact=new JSONObject(); put(fact,"ok",false); put(fact,"error",String.format(Locale.ROOT,"extended session refused by the ECU (response code 0x%02X)",refusal.optInt("response_code"))); put(fact,"data",data);
                coverageFact(item.optString("key"),fact,record,serial);
            }
        }
        publishSessions(sessionView(result,""));
    }
    /** REQ-040.6: the sessions ended on the core's own decision or an error; no traffic follows, every assumption is unconfirmed. */
    private void smartSessionHalted(String reason,JSONObject envelope) {
        smartSessionOn=false; JSONObject view=sessionView(envelope,reason); unconfirm(view);
        recordSessionEnd(view,reason); publishSessions(view); AppLog.w("smart","sessions halted: "+reason);
    }
    /** Nothing was sent to return the sessions: no return is claimed, every assumption is unconfirmed. */
    private static void unconfirm(JSONObject view) {
        JSONArray lines=view.optJSONArray("lines");
        for(int i=0;lines!=null && i<lines.length();i++) { JSONObject line=lines.optJSONObject(i); if(line!=null && !"default".equals(line.optString("assumed"))) { put(line,"assumed","unconfirmed"); put(line,"close_confirmed",false); } }
    }
    /** REQ-040.8: an end the core did not record itself (no core, no link, halted by another request) is written while the file is still open, before its session_end. */
    private void recordSessionEnd(JSONObject view,String reason) {
        JSONObject envelope=new JSONObject(), result=new JSONObject(), data=new JSONObject(); put(envelope,"type","action"); put(envelope,"action","smart.session.stop"); put(envelope,"argument","");
        put(data,"reason",reason); put(data,"closes",new JSONArray()); put(data,"view",copyOf(view)); put(result,"ok",true); put(result,"data",data); put(envelope,"result",result); record(envelope);
    }
    /** Worker. REQ-040.7: user stop, disconnect, conflicting work, loss of the recording and the end of the run: 10 01 to every target the app assumes in a session, when the link allows it. */
    private void smartSessionStop(String token) {
        if(!smartSessionOn) return;
        smartSessionOn=false; String reason="error";
        for(String known:SESSION_STOP_REASONS) if(known.equals(token)) reason=known;
        JSONObject view=null;
        if(core!=0) try { JSONObject argument=new JSONObject(); put(argument,"reason",reason); view=sessionView(execute("smart.session.stop",argument.toString()),reason); }
            catch(Exception e) { AppLog.w("smart","session stop: "+e.getMessage()); }
        if(view==null) { // no core or no link: nothing was sent, so no return is claimed
            JSONObject last=smartSessionView; view=last==null ? new JSONObject() : copyOf(last); put(view,"running",false); put(view,"count",0); put(view,"reason",reason);
            if(view.optJSONArray("lines")==null) put(view,"lines",new JSONArray());
            unconfirm(view); recordSessionEnd(view,reason);
        }
        publishSessions(view);
    }
    /** Caller holds recordLock when a file rotates: the new file starts with the sessions it continues. */
    private void smartSessionResume() {
        JSONObject view=smartSessionView; if(view==null || !smartSessionOn) return;
        JSONObject envelope=new JSONObject(), result=new JSONObject(); put(envelope,"type","action"); put(envelope,"action","smart.session.resume"); put(envelope,"argument","");
        put(result,"ok",true); put(result,"data",copyOf(view)); put(envelope,"result",result); record(envelope);
    }
    /** REQ-040.8: shows a recorded session event from the file and re-decodes its read offline; nothing is sent. */
    private void replaySmartSession(String action,JSONObject event) throws Exception {
        JSONObject result=event.optJSONObject("result"), data=result==null ? null : result.optJSONObject("data"); if(result==null) return;
        JSONObject view;
        if(action.equals("smart.session.resume")) { if(data==null) return; view=copyOf(data); }
        else {
            JSONObject stopped=data==null ? null : data.optJSONObject("stopped"), ended=data==null ? null : data.optJSONObject("view");
            view=ended!=null ? copyOf(ended) : sessionView(result,action.equals("smart.session.stop") ? text(data,"reason") : text(stopped,"reason")); // an end without the core carries its own view
            JSONObject read=data==null ? null : data.optJSONObject("read");
            if(read!=null) {
                JSONObject decoded=new JSONObject(NativeCore.execute(core,"replay.read",read.toString())), value=decoded.optJSONObject("data");
                if(decoded.optBoolean("ok") && value!=null && !value.isNull("value")) replaySessionDecoded++; else replaySessionUndecoded++;
            }
        }
        put(view,"replay",true); put(view,"decoded",replaySessionDecoded); put(view,"undecoded",replaySessionUndecoded);
        set("smartSession",view);
    }
    // ---- #339 (REQ-038.9): coverage facts in the recording ----------------------------------------------------------------------
    /** Worker thread. The run record of a new Smart run (part 1): the run id is a random token that names no vehicle or adapter. A run that cannot be recorded writes no facts at all. */
    private void coverageStart() {
        String run=UUID.randomUUID().toString(); long origin=SystemClock.elapsedRealtimeNanos();
        JSONObject argument=new JSONObject(); put(argument,"run",run); put(argument,"action","start"); put(argument,"part",1); put(argument,"run_offset_us",0);
        JSONObject data=coverageCore("coverage.run",argument);
        synchronized(recordLock) {
            if(data==null || writer==null) { AppLog.w("coverage","run not recorded"); return; }
            coverageRun=run; coveragePart=1; coverageOriginNanos=origin; coverageLastOffset=0; coverageRevision=data.optString("knowledge_revision"); coverageGoalDefinition=data.optInt("goal_definition");
            coverageWrite("coverage.run",data);
        }
        coverageLedgerBegin(run);
    }
    /** Caller holds recordLock (a wire callback may rotate while the core is busy, so no core call here): the first record of a file that continues the run. A run whose file cannot say so ends here. */
    private void coverageResume(int previousRecords) {
        if(coverageRun==null || writer==null) return;
        JSONObject data=new JSONObject(); put(data,"run",coverageRun); put(data,"action","resume"); put(data,"part",++coveragePart); put(data,"previous_part_records",previousRecords);
        put(data,"goal_definition",coverageGoalDefinition); put(data,"knowledge_revision",coverageRevision); put(data,"run_offset_us",coverageOffset());
        coverageWrite("coverage.run",data);
    }
    /** The run's own monotonic clock in microseconds, never backwards (caller holds recordLock). */
    private long coverageOffset() {
        coverageLastOffset=Math.max(coverageLastOffset,Math.max(0,(SystemClock.elapsedRealtimeNanos()-coverageOriginNanos)/1000));
        return coverageLastOffset;
    }
    /** Caller holds recordLock. One coverage record in the same envelope as every other event; record() adds at and offset_us and counts it. */
    private void coverageWrite(String action,JSONObject data) {
        JSONObject envelope=new JSONObject(), result=new JSONObject(); put(envelope,"type","action"); put(envelope,"action",action); put(envelope,"argument","");
        put(result,"ok",true); put(result,"data",data); put(envelope,"result",result);
        if(record(envelope)>=0 && coverageLedgerOn) { if(coverageQueue.size()<20000) coverageQueue.add(envelope); else coverageInvalid=true; } // written records only; a lost one would let the ledger overstate time
    }
    private JSONObject coverageCore(String action,JSONObject argument) {
        try { JSONObject result=new JSONObject(NativeCore.execute(core,action,argument.toString())); return result.optBoolean("ok") ? result.optJSONObject("data") : null; }
        catch(Exception e) { return null; }
    }
    /** A boundary of the running run (gap, disconnect); nothing when no run is on or the recording is gone. */
    private void coverageBoundary(String boundary) {
        synchronized(recordLock) { if(coverageRun!=null && writer!=null) coverageBoundaryWrite(coverageRun,boundary); }
    }
    private void coverageBoundaryWrite(String run,String boundary) {
        JSONObject data=new JSONObject(); put(data,"run",run); put(data,"class",boundary); put(data,"run_offset_us",coverageOffset());
        coverageWrite("coverage.boundary",data);
    }
    /** The run ends with the Smart stop: the run is off before its last record, so a rotation inside that write adds no part after it. */
    private void coverageEnd() {
        synchronized(recordLock) { String run=coverageRun; if(run==null) return; coverageRun=null; if(writer!=null) coverageBoundaryWrite(run,"run_end"); }
    }
    /** Worker thread, right after the raw read record: one fact per read attempt, carrying classes and references but never the value. A fact that cannot be produced is written as a failed read, never skipped. */
    private void coverageFact(String key,JSONObject result,JSONObject read,int serialBefore) {
        String run; long origin;
        synchronized(recordLock) { run=coverageRun; if(run==null || writer==null) return; origin=coverageOffset(); }
        if(!read.has("offset_us")) return; // the raw read was not written (no recording): nothing to refer to
        JSONObject data=result.optJSONObject("data"), at=result.optJSONObject("uds_at_request");
        if(at==null && data!=null) at=data.optJSONObject("uds");
        if(at==null) at=result.optJSONObject("uds");
        String session=at!=null && at.optBoolean("active") ? "extended" : "default";
        JSONObject smartRead=data==null ? null : data.optJSONObject("smart_session");
        if(smartRead!=null) session="extended".equals(smartRead.optString("assumed")) ? "extended" : "default"; // REQ-040.9: a Smart session read counts with the state the app assumed when it was sent
        String vin; synchronized(stateLock) { JSONObject vehicle=state.optJSONObject("vehicle"); vin=vehicle==null ? "" : vehicle.optString("vin"); }
        boolean confirmed=mode.equals("live") && !vin.isEmpty() && vin.equals(selectedVin());
        JSONObject evidence=new JSONObject(); put(evidence,"at",read.optLong("at")); put(evidence,"offset_us",read.optLong("offset_us"));
        JSONObject outcome=new JSONObject(); put(outcome,"ok",result.optBoolean("ok")); if(result.has("error")) put(outcome,"error",result.optString("error")); if(data!=null) put(outcome,"data",data);
        JSONObject negative=result.optJSONObject("negative_response"); if(negative!=null) put(outcome,"negative_response",negative); // a standard negative response: the core's structured rejection with its NRC, the one thing the classifier reads besides the error's wording
        JSONObject argument=new JSONObject(); put(argument,"run",run); put(argument,"key",key); put(argument,"run_offset_us",origin); put(argument,"session",session);
        put(argument,"identity_confirmed",confirmed); put(argument,"evidence",evidence); put(argument,"read",outcome);
        JSONObject fact=coverageCore("coverage.fact",argument);
        if(fact==null) { // fail closed: an unclassified read still ends the segments of its signal
            AppLog.w("coverage","classification failed");
            fact=new JSONObject(); put(fact,"run",run); put(fact,"signal_key",key); put(fact,"context","baseline"); put(fact,"ecu_target",JSONObject.NULL); put(fact,"session",session);
            put(fact,"outcome","error"); put(fact,"reason","classification_failed"); put(fact,"implausible",false); put(fact,"static_identity",false); put(fact,"identity_confirmed",confirmed);
            put(fact,"goal_definition",coverageGoalDefinition); put(fact,"knowledge_revision",coverageRevision); put(fact,"evidence",evidence); put(fact,"run_offset_us",origin);
        }
        JSONArray contexts=smartObserve(key,fact,result); // REQ-039.2: the read counts toward every goal context whose condition holds, and always toward the baseline
        synchronized(recordLock) {
            if(!run.equals(coverageRun) || writer==null) return;
            JSONObject reference=fact.optJSONObject("evidence"); if(reference!=null && fileSerial!=serialBefore) put(reference,"in_previous_file",true); // a rotation fell between the raw read and this fact (decided now, in the file that receives it)
            int count=contexts==null ? 0 : contexts.length();
            if(count==0) { put(fact,"run_offset_us",coverageOffset()); coverageWrite("coverage.fact",fact); }
            else for(int i=0;i<count;i++) { JSONObject one=copyOf(fact); put(one,"context",contexts.optString(i)); put(one,"run_offset_us",coverageOffset()); coverageWrite("coverage.fact",one); }
        }
        coverageLedgerPump();
    }
    // ---- #340 (REQ-038.6/.8/.10): live and vehicle coverage ledger ---------------------------------------------------------------
    private static final String EMPTY_LEDGER="{\"v\":1,\"entries\":[],\"identity\":[]}";
    /** Worker, run just started. Attaches the stored vehicle ledger when the identity is confirmed; every other case keeps only the run ledger and says why. */
    private void coverageLedgerBegin(String run) {
        coverageProblem=""; coverageVin=""; coverageInvalid=false; coverageSaveFailed=false; synchronized(recordLock) { coverageQueue.clear(); }
        String vin; synchronized(stateLock) { JSONObject vehicle=state.optJSONObject("vehicle"); vin=vehicle==null ? "" : vehicle.optString("vin"); }
        boolean confirmed=mode.equals("live") && !vin.isEmpty() && vin.equals(selectedVin());
        JSONObject argument=new JSONObject(); put(argument,"run",run); put(argument,"goal_definition",coverageGoalDefinition); put(argument,"knowledge_revision",coverageRevision); Object stored=JSONObject.NULL;
        if(mode.equals("live") && vehicles.unreadable()) coverageProblem=VehicleStore.UNREADABLE; // checked before the identity: an unreadable store has no selection, and "not confirmed" would name the wrong cause
        else if(confirmed) {
            JSONObject ledger=vehicles.coverageLedger(vin);
            if(ledger!=null) stored=ledger;
            else if(vehicles.hasCoverageEntry(vin)) coverageProblem="Abdeckungsdaten des Fahrzeugs nicht lesbar";
            else try { stored=new JSONObject(EMPTY_LEDGER); } catch(JSONException e) { throw new IllegalStateException(e); }
        }
        put(argument,"vehicle",stored);
        JSONObject started=coverageCore("coverage.live.start",argument);
        if(started==null) { coverageLedgerOn=false; AppLog.w("coverage","ledger not started"); publishCoverage(null); return; }
        if(stored!=JSONObject.NULL && started.optBoolean("vehicle_available")) coverageVin=vin;
        else if(stored!=JSONObject.NULL) coverageProblem="Abdeckungsdaten des Fahrzeugs nicht lesbar"+(started.isNull("vehicle_error") ? "" : " · "+started.optString("vehicle_error"));
        coverageLedgerOn=true; coverageSavedAt=SystemClock.elapsedRealtime(); coveragePublishedAt=0;
        publishCoverage(coverageCore("coverage.live.snapshot",new JSONObject()));
    }
    /** Worker, after each fact: the queued records go into the core, the state refreshes about once a second, the vehicle ledger is stored about every 30 s. */
    private void coverageLedgerPump() {
        if(!coverageLedgerOn) return;
        List<JSONObject> batch=new ArrayList<>(); synchronized(recordLock) { batch.addAll(coverageQueue); coverageQueue.clear(); }
        for(JSONObject record:batch) {
            try { JSONObject answer=new JSONObject(NativeCore.execute(core,"coverage.live.record",record.toString())); if(!answer.optBoolean("ok")) { coverageInvalid=true; AppLog.w("coverage","ledger record refused"); } }
            catch(Exception e) { coverageInvalid=true; AppLog.w("coverage","ledger record failed"); }
        }
        long now=SystemClock.elapsedRealtime();
        if(now-coveragePublishedAt>=1000) { coveragePublishedAt=now; publishCoverage(coverageCore("coverage.live.snapshot",new JSONObject())); }
        if(now-coverageSavedAt>=30000) coverageLedgerSave();
    }
    /** Worker. Stores the vehicle ledger on its record. Never stores an unreliable ledger; a failed write is shown once and the run goes on. */
    private void coverageLedgerSave() {
        coverageSavedAt=SystemClock.elapsedRealtime();
        if(!coverageLedgerOn || coverageVin.isEmpty() || coverageInvalid) return;
        JSONObject ledger=coverageCore("coverage.live.export",new JSONObject());
        if(ledger==null) return;
        String error=vehicles.setCoverageLedger(coverageVin,ledger);
        if(error!=null && !coverageSaveFailed) message("Fahrzeug-Abdeckung nicht gespeichert · "+error);
        coverageSaveFailed=error!=null; coverageSaveError=error==null ? "" : error;
        if(error!=null) AppLog.w("coverage","ledger not stored");
    }
    /** What the end of a run or session must still say after its own message replaced the one of the failed write; said once. */
    private String coverageSaveNotice() { String notice=coverageSaveFailed ? " · Fahrzeug-Abdeckung nicht gespeichert · "+coverageSaveError : ""; coverageSaveFailed=false; return notice; }
    /** Worker, before the core goes away or when the run ends: last records in, ledger stored, run closed. */
    private void coverageLedgerFinish() {
        if(!coverageLedgerOn) return;
        coverageLedgerPump(); coverageLedgerSave();
        coverageCore("coverage.live.end",new JSONObject()); coverageLedgerOn=false;
        publishCoverage(null); coverageStoredRefresh();
    }
    /** The state the Live tab shows for a run: the core's snapshot plus what is unavailable and why; null clears it. */
    private void publishCoverage(JSONObject snapshot) {
        JSONObject view=null;
        if(snapshot!=null) { view=copyOf(snapshot); put(view,"problem",coverageSaveFailed ? "Fahrzeug-Abdeckung nicht gespeichert" : coverageProblem); put(view,"vehicle_attached",!coverageVin.isEmpty()); if(coverageInvalid) put(view,"invalid",true); }
        synchronized(stateLock) { put(state,"coverageLive",view==null ? JSONObject.NULL : view); }
        changed();
    }
    /** Worker. The stored vehicle ledger of the selected vehicle, summarized for the Live tab when no run is on; an unreadable one is shown as unavailable, never as empty. */
    private void coverageStoredRefresh() {
        JSONObject view=null; String vin=selectedVin();
        boolean unreadable=mode.equals("live") && vehicles.unreadable(); // an unreadable store has no selection: the reason, not the missing selection, is what the card must say
        if(core!=0 && mode.equals("live") && (unreadable || !vin.isEmpty())) {
            view=new JSONObject(); put(view,"vehicle",JSONObject.NULL); put(view,"problem","");
            if(unreadable) put(view,"problem",VehicleStore.UNREADABLE);
            else { JSONObject ledger=vehicles.coverageLedger(vin);
                if(ledger!=null) { JSONObject argument=new JSONObject(); put(argument,"ledger",ledger); JSONObject summary=coverageCore("coverage.ledger.summary",argument);
                    if(summary!=null) put(view,"vehicle",summary); else put(view,"problem","Abdeckungsdaten des Fahrzeugs nicht lesbar"); }
                else if(vehicles.hasCoverageEntry(vin)) put(view,"problem","Abdeckungsdaten des Fahrzeugs nicht lesbar"); }
        }
        synchronized(stateLock) { put(state,"coverageStored",view==null ? JSONObject.NULL : view); }
        changed();
    }
    // ---- #314 (REQ-037): gap in live measurement ----------------------------------------------------------------------------
    private static JSONObject idleGap() {
        JSONObject idle=new JSONObject(); put(idle,"active",false); put(idle,"replay",false); put(idle,"text",""); put(idle,"probes",0); put(idle,"outcome",""); put(idle,"changes",new JSONArray());
        return idle;
    }
    /** Shown to the user: only what was observed (no value arrived), never why. */
    private void publishGap() {
        synchronized(stateLock) {
            boolean open=gapOpen; JSONObject view=new JSONObject(); put(view,"active",open); put(view,"replay",false); put(view,"text",open ? MeasurementGap.TEXT : "");
            put(view,"probes",gapProbes); put(view,"outcome",gapOutcome); if(open) put(view,"since",gapSince); put(view,"changes",new JSONArray(gapChanges)); put(state,"gap",view);
        }
        changed();
    }
    private void gapObserve(String key,JSONObject result,long started,long ended,List<String> eligible) {
        long pause=0; synchronized(due) { for(String candidate:eligible) pause=Math.max(pause,PollSchedule.period(intervals.get(candidate))); }
        gapApply(gap.observe(key,MeasurementGap.finite(result),started,ended,MeasurementGap.pauseLimitMs(pause))); // quiet longer than one period (plus a slow read) means reads were not being attempted
    }
    /** Worker thread. State change and event are one step under recordLock (reentrant): a rotation inside the write, also one started by a wire callback, continues exactly this state in the new file. */
    private void gapApply(MeasurementGap.Change change) {
        synchronized(recordLock) {
            switch(change) {
                case START: gapSince=System.currentTimeMillis(); gapProbes=0; gapOutcome=""; gapOpen=true; AppLog.i("gap","start"); gapNote("start","no_values"); coverageBoundary("gap"); break; // REQ-038.9: a gap start ends every open segment
                case RECOVERED: gapOpen=false; gapOutcome="recovered"; AppLog.i("gap","end: recovered"); gapNote("end","recovered"); break;
                case STOPPED: gapOpen=false; gapOutcome="stopped"; AppLog.i("gap","end: stopped"); gapNote("end","stopped"); break;
                default: break;
            }
        }
    }
    private void gapNote(String change,String reason) {
        JSONObject entry=new JSONObject(); put(entry,"at",System.currentTimeMillis()); put(entry,"change",change); put(entry,"reason",reason);
        synchronized(stateLock) { gapChanges.add(entry); while(gapChanges.size()>GAP_CHANGES) gapChanges.remove(0); }
        publishGap(); recordGap(change,reason);
    }
    /** The recorded contract: action measurement.gap, empty argument, result.data {change: start|resume|end, reason: no_values|recovered|stopped}; record() adds at and offset_us. */
    private void recordGap(String change,String reason) {
        JSONObject envelope=new JSONObject(), result=new JSONObject(), data=new JSONObject(); put(envelope,"type","action"); put(envelope,"action","measurement.gap"); put(envelope,"argument","");
        put(data,"change",change); put(data,"reason",reason); put(result,"ok",true); put(result,"data",data); put(envelope,"result",result);
        synchronized(recordLock) { fileGap=!change.equals("end"); record(envelope); } // before the write: a rotation inside it starts the next file (which sets its own state)
    }
    /** Writer thread or worker: a new file of a recording continues an open gap. */
    private void gapResume() { if(gapOpen) recordGap("resume","no_values"); }
    /** The session ended (disconnect, link failure) or starts fresh: the gap and its history are dropped; the recording already holds the end. */
    private void gapReset() {
        synchronized(recordLock) { gap.reset(); gapOpen=false; gapOutcome=""; gapProbes=0; }
        synchronized(stateLock) { gapChanges.clear(); }
        publishGap();
    }
    /** REQ-037.3: shows a recorded gap change from the file; nothing is sent. Unknown changes are ignored, older files simply have none. */
    private void replayGap(JSONObject event) {
        JSONObject result=event.optJSONObject("result"), data=result==null ? null : result.optJSONObject("data"); if(data==null) return;
        String change=text(data,"change"), reason=text(data,"reason");
        if(!change.equals("start") && !change.equals("resume") && !change.equals("end")) return;
        long at=event.optLong("at");
        synchronized(stateLock) {
            JSONObject current=state.optJSONObject("gap");
            if(current==null || !current.optBoolean("replay")) { current=idleGap(); put(current,"replay",true); put(state,"gap",current); }
            boolean open=!change.equals("end"), wasOpen=current.optBoolean("active");
            put(current,"active",open); put(current,"text",open ? MeasurementGap.TEXT : ""); put(current,"outcome",open ? "" : reason);
            if(open) { if(!wasOpen) { put(current,"since",at); put(current,"carried",change.equals("resume")); } } else { current.remove("since"); current.remove("carried"); } // a resume means the gap already existed when this file began; when it began is unknown
            JSONObject entry=new JSONObject(); put(entry,"at",at); put(entry,"change",change); put(entry,"reason",reason); put(entry,"mono_ms",event.optLong("offset_us")/1000);
            JSONArray changes=current.optJSONArray("changes"); changes.put(entry); while(changes.length()>GAP_CHANGES) changes.remove(0);
        }
        changed();
    }
    private final class Demo implements Link {
        private final String only; private volatile boolean open=true;
        Demo(String only) { this.only=only; }
        public boolean isOpen() { return open; }
        public void close() { open=false; }
        public String exchange(String command,long timeoutMs) throws Exception {
            if(!mode.equals(only) || !open) throw new IOException("Demo stopped");
            wire("TX",command); String response=respond(command.trim().replace(" ","").toUpperCase(Locale.ROOT));
            wire("RX",response); return response;
        }
        private String respond(String c) {
            String response;
            if(c.equals("ATI") || c.equals("ATZ")) response="ELM327 v1.4 DEMO\r>";
            else if(c.equals("AT@1")) response="CARLY-UNIVERSAL DEMO\r>";
            else if(c.equals("ATRV")) response="12.6V\r>";
            else if(c.startsWith("AT")) response="OK\r>";
            else if(c.equals("0100")) response="7E8 06 41 00 FF FF FF FF\r>";
            else if(c.equals("0120")) response="7E8 06 41 20 FF FF FF FF\r>";
            else if(c.equals("0140")) response="7E8 06 41 40 FF FF FF FF\r>";
            else if(c.equals("0160")) response="7E8 06 41 60 E0 00 00 01\r>";
            else if(c.equals("0180")) response="7E8 06 41 80 00 00 00 01\r>";
            else if(c.equals("01A0")) response="7E8 06 41 A0 04 00 00 00\r>";
            else if(c.equals("01A6")) response="7E8 06 41 A6 00 12 D6 87\r>";
            else if(c.equals("0902")) response="7E8 10 14 49 02 01 57 56 57\r7E8 21 30 30 30 30 30 30 30\r7E8 22 30 30 30 30 30 30 30\r>";
            else if(c.equals("011F")) response="7E8 04 41 1F 04 B0\r>";
            else if(c.equals("0121")) response="7E8 04 41 21 00 64\r>";
            else if(c.equals("0123")) response="7E8 04 41 23 0B B8\r>";
            else if(c.equals("012C")) response="7E8 03 41 2C 40\r>";
            else if(c.equals("012D")) response="7E8 03 41 2D 80\r>";
            else if(c.equals("0130")) response="7E8 03 41 30 05\r>";
            else if(c.equals("0131")) response="7E8 04 41 31 01 00\r>";
            else if(c.equals("0133")) response="7E8 03 41 33 64\r>";
            else if(c.equals("0145")) response="7E8 03 41 45 20\r>";
            else if(c.equals("0146")) response="7E8 03 41 46 3C\r>";
            else if(c.equals("014A")) response="7E8 03 41 4A 20\r>";
            else if(c.equals("014C")) response="7E8 03 41 4C 20\r>";
            else if(c.equals("010C")) response="7E8 04 41 0C 0C 80\r>";
            else if(c.equals("010D")) response="7E8 03 41 0D 00\r>";
            else if(c.equals("0105")) response="7E8 03 41 05 7B\r>";
            else if(c.equals("010F")) response="7E8 03 41 0F 45\r>";
            else if(c.equals("0110")) response="7E8 04 41 10 03 E8\r>";
            else if(c.equals("0104")) response="7E8 03 41 04 20\r>";
            else if(c.equals("010B")) response="7E8 03 41 0B 64\r>";
            else if(c.equals("0111")) response="7E8 03 41 11 10\r>";
            else if(c.equals("0142")) response="7E8 04 41 42 31 38\r>";
            else if(c.equals("0101")) response="7E8 06 41 01 81 07 65 00\r>";
            else if(c.equals("03")) response="7E8 07 43 01 33 00 00 00 00\r>";
            else if(c.equals("07")) response="7E8 03 47 00 00\r>";
            else if(c.equals("0A")) response="7E8 03 4A 00 00\r>";
            else {response=additionalDemoResponse(c);if(response==null)response=multiPidResponse(c);if(response==null)response="NO DATA\r>";}
            return response;
        }
        /** REQ-022: a Mode 01 request for 2 or 3 PIDs is answered from the single-PID answers (single frame, or ISO-TP with 3); more PIDs are rejected like a vehicle without multi-PID support. */
        private String multiPidResponse(String c) {
            if(!c.matches("01([0-9A-F]{2}){2,3}")) return null;
            StringBuilder bytes=new StringBuilder("41");
            for(int i=2;i<c.length();i+=2) {
                String single=respond("01"+c.substring(i,i+2)); String[] tokens=single.replace(">","").trim().split("\\s+");
                if(tokens.length<5 || !tokens[2].equals("41")) return null;
                for(int k=3;k<tokens.length;k++) bytes.append(' ').append(tokens[k]);
            }
            String[] payload=bytes.toString().split(" "); StringBuilder out=new StringBuilder();
            if(payload.length<=7) { out.append(String.format(Locale.ROOT,"7E8 %02X ",payload.length)).append(String.join(" ",payload)); }
            else {
                out.append(String.format(Locale.ROOT,"7E8 10 %02X ",payload.length)).append(String.join(" ",Arrays.copyOfRange(payload,0,6)));
                for(int at=6,seq=1;at<payload.length;at+=7,seq=(seq+1)&0xF) { String[] part=Arrays.copyOfRange(payload,at,Math.min(at+7,payload.length));
                    out.append("\r7E8 ").append(String.format(Locale.ROOT,"2%X ",seq)).append(String.join(" ",part)); for(int pad=part.length;pad<7;pad++) out.append(" 00"); }
            }
            return out.append("\r>").toString();
        }
        private String additionalDemoResponse(String command) {
            String data;
            switch(command) {
                case "0106":case "0107":case "0108":case "0109":case "012E":case "012F":
                case "0147":case "0148":case "0149":case "014B":case "0152":case "015A":data="80";break;
                case "010A":data="64";break;
                case "010E":data="90";break;
                case "0122":data="03 20";break;
                case "013C":case "013D":case "013E":case "013F":data="0F A0";break;
                case "0143":data="01 00";break;
                case "0144":data="80 00";break;
                case "0159":data="0B B8";break;
                case "015C":data="82";break;
                case "015D":data="69 00";break;
                case "015E":data="00 64";break;
                case "0161":case "0162":data="96";break;
                case "0163":data="01 90";break;
                default:return null;
            }
            return String.format(Locale.ROOT,"7E8 %02X 41 %s %s\r>",2+data.split(" ").length,command.substring(2),data);
        }
    }
}
