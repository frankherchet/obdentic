package de.obdentic.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.text.Editable;
import android.text.TextWatcher;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;

/** Local-only diagnostic workbench. Transport and jobs belong to ObdService. */
public class MainActivity extends Activity {
    private static final int BG=0xff0c121b, CARD=0xff17212e, TEXT=0xffedf3fa, MUTED=0xffa5b5c7, ACCENT=0xff63dfc1;
    /** The visible instance, for the phone acceptance (cleared on pause). */
    public static volatile MainActivity resumed;
    /** The last text sent to accessibility services (REQ-021.5). */
    public volatile String lastAnnouncement="";
    /**
     * REQ-021 action -> how its end is observed in the service snapshot (any service message after the tap, counted by messageSeq, also ends it:
     * that is the error or refusal text). Limits: connect 30 s, search 15 s, jobs and export 60 s, rest 10 s.
     *   rec.start  recording non-empty            rec.stop   recording empty
     *   scan       phase left "scanning" after its message
     *   connect    phase ready/error, or refusal  disconnect message "Getrennt"
     *   job        busy false after its message   export.all message with the result
     *   auto.export autoExport flipped            auto.connect autoConnect flipped      auto.stop autoPending false
     *   vehicle.*  message with the result
     */
    private static boolean msg(JSONObject now,JSONObject base){return now.optLong("messageSeq")!=base.optLong("messageSeq");}
    private static boolean recording(JSONObject s){return !s.optString("recording").isEmpty();}
    private static boolean udsActive(JSONObject s){JSONObject uds=s.optJSONObject("uds");return uds!=null&&uds.optBoolean("active");}
    private static final PendingActions.Spec
        REC_START=new PendingActions.Spec("rec.start","Aufzeichnung starten","Aufzeichnung wird gestartet …",10000,(n,b)->recording(n)||msg(n,b)),
        REC_STOP=new PendingActions.Spec("rec.stop","Aufzeichnung stoppen","Aufzeichnung wird gestoppt …",10000,(n,b)->!recording(n)||msg(n,b)),
        SCAN=new PendingActions.Spec("scan","Adapter suchen","Suche läuft …",15000,(n,b)->!"scanning".equals(n.optString("phase"))&&msg(n,b)),
        CONNECT=new PendingActions.Spec("connect","Verbinden","Verbinde …",30000,(n,b)->{String p=n.optString("phase");return p.equals("ready")||p.equals("error")||(msg(n,b)&&!n.optBoolean("busy")&&!p.equals("connecting"));}),
        DISCONNECT=new PendingActions.Spec("disconnect","Verbindung trennen","Trenne …",10000,MainActivity::msg),
        AUTO_CONNECT=new PendingActions.Spec("auto.connect","Automatisch verbinden","Ändere automatische Verbindung …",10000,(n,b)->n.optBoolean("autoConnect")!=b.optBoolean("autoConnect")||msg(n,b)),
        AUTO_STOP=new PendingActions.Spec("auto.stop","Automatische Verbindung stoppen","Stoppe automatische Verbindung …",10000,(n,b)->!n.optBoolean("autoPending")||msg(n,b)),
        AUTO_RECORD=new PendingActions.Spec("auto.record","Dauer-Aufzeichnung","Ändere Dauer-Aufzeichnung …",10000,(n,b)->n.optBoolean("autoRecord")!=b.optBoolean("autoRecord")),
        AUTO_DTC=new PendingActions.Spec("auto.dtc","Fehlerspeicher beim Verbinden lesen","Ändere Einstellung …",10000,(n,b)->n.optBoolean("autoDtc")!=b.optBoolean("autoDtc")),
        AUTO_RECORD_DELETE=new PendingActions.Spec("auto.record.delete","Automatische Aufnahmen löschen","Lösche automatische Aufnahmen …",60000,MainActivity::msg),
        AUTO_EXPORT=new PendingActions.Spec("auto.export","Automatischer Export","Ändere automatischen Export …",10000,(n,b)->n.optBoolean("autoExport")!=b.optBoolean("autoExport")),
        EXPORT_NOW=new PendingActions.Spec("export.now","Jetzt exportieren","Exportiere …",60000,MainActivity::msg),
        EXPORT_ALL=new PendingActions.Spec("export.all","Alle exportieren","Exportiere …",60000,MainActivity::msg),
        UDS_ENABLE=new PendingActions.Spec("uds.enable","UDS-Sitzung aktivieren","UDS-Sitzung wird aktiviert …",10000,(n,b)->udsActive(n)!=udsActive(b)||msg(n,b)),
        UDS_DISABLE=new PendingActions.Spec("uds.disable","UDS-Sitzung beenden","Standard-Sitzung wird wiederhergestellt …",10000,(n,b)->udsActive(n)!=udsActive(b)||msg(n,b)),
        VEHICLE_SELECT=new PendingActions.Spec("vehicle.select","Fahrzeug auswählen","Wähle Fahrzeug …",10000,MainActivity::msg),
        VEHICLE_RENAME=new PendingActions.Spec("vehicle.rename","Fahrzeug umbenennen","Benenne um …",10000,MainActivity::msg),
        VEHICLE_DELETE=new PendingActions.Spec("vehicle.delete","Fahrzeug löschen","Lösche Fahrzeug …",10000,MainActivity::msg);
    private static String componentId(JSONObject s){JSONObject c=s.optJSONObject("component");return c==null?"":c.optString("id");}
    private static boolean smartActive(JSONObject s){JSONObject m=s.optJSONObject("smart");return m!=null&&m.optBoolean("active");}
    /** #291: applying a component preset ends on the new component in the snapshot or on any service message (refusal); it may arm the extended session first. #297: smart analysis starts and stops once, observed in snapshot.smart.active. */
    private static final PendingActions.Spec
        COMPONENT_APPLY=new PendingActions.Spec("component.apply","Komponenten-Preset anwenden","Komponente wird angewendet …",30000,(n,b)->msg(n,b)||!componentId(n).equals(componentId(b))),
        SMART_START=new PendingActions.Spec("smart.start","Smart-Analyse starten","Smart-Analyse wird gestartet …",15000,(n,b)->smartActive(n)||msg(n,b)),
        SMART_STOP=new PendingActions.Spec("smart.stop","Smart-Analyse beenden","Smart-Analyse wird beendet …",15000,(n,b)->!smartActive(n)||msg(n,b));
    private static PendingActions.Spec jobSpec(String name){return new PendingActions.Spec("job",name,"Auftrag läuft …",60000,(n,b)->!n.optBoolean("busy")&&msg(n,b));}
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final Map<String,TextView> valueViews=new HashMap<>();
    private final Map<String,TextView> freshnessViews=new HashMap<>();
    private final Map<String,SparklineView> graphViews=new HashMap<>();
    private final Map<String,TextView> rangeViews=new HashMap<>();
    private final Map<String,ArrayList<Float>> histories=new HashMap<>();
    private final Map<String,String> lastSamples=new HashMap<>();
    private JSONObject state=new JSONObject();
    private LinearLayout workbench, header, scrollContent, body, nav, contextBar;
    private String adapterProblem;
    private ScrollView scroll;
    private TextView pageTitle, status, udsIndicator, udsRemaining;
    private Button back, modeButton;
    private TextView smartSummary, smartChanges, smartSessions;
    private String lastSmartSet="";
    public volatile Dialog activeSignalSelector;
    private Button chip;
    /** The account dialogs, for the phone acceptance. */
    public volatile Dialog firstUseDialog, disconnectDialog;
    private AlertDialog networkSettingsDialog;
    /** Bottom tabs have labels; context targets return to the originating tab. */
    enum Screen {
        START("Start"), LIVE("Live"), DIAGNOSE("Diagnose"), AUFNAHMEN("Aufnahmen"), ADAPTER(null), FAHRZEUGE(null), KONTO(null);
        final String tab;
        Screen(String tab){this.tab=tab;}
        boolean main(){return tab!=null;}
        static Screen parse(String name){for(Screen s:values())if(s.name().equals(name))return s;return START;}
    }
    private Screen screen=Screen.START, returnTo=Screen.START;
    /** Collapsed sections, kept across refresh and rotation; opening one starts nothing. */
    private boolean moreChecks, recordingSettings;
    private final java.util.HashSet<String> fileActions=new java.util.HashSet<>();
    private static final int SHOWN_RECORDS=30;
    private String shownRecords(){JSONArray r=array("records"),shown=new JSONArray();for(int i=0;i<Math.min(r.length(),SHOWN_RECORDS);i++)shown.put(r.opt(i));return shown.toString();}
    private String structure="";
    private String historyMode="";
    private boolean launchDemo=false, scanAfterPermission=false;
    private String pendingExport="";
    private final Runnable poll=new Runnable(){public void run(){refresh();handler.postDelayed(this,500);}};

    @Override public void onCreate(Bundle saved){AppLog.init(this);
        setTheme(android.R.style.Theme_Material_NoActionBar);
        super.onCreate(saved);
        if(saved!=null){screen=Screen.parse(saved.getString("screen"));Screen r=Screen.parse(saved.getString("returnTo"));returnTo=r.main()?r:Screen.START;moreChecks=saved.getBoolean("moreChecks");recordingSettings=saved.getBoolean("recordingSettings");ArrayList<String> open=saved.getStringArrayList("fileActions");if(open!=null)fileActions.addAll(open);pendingExport=saved.getString("pendingExport","");}
        launchDemo=saved==null&&"demo".equals(getIntent().getStringExtra("mode"));
        if(launchDemo)screen=Screen.LIVE;
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        workbench=new LinearLayout(this);workbench.setOrientation(LinearLayout.VERTICAL);workbench.setBackgroundColor(BG);
        workbench.setOnApplyWindowInsetsListener((v,insets)->{v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());return insets;});
        setContentView(workbench);
        header=new LinearLayout(this);header.setOrientation(LinearLayout.VERTICAL);workbench.addView(header);
        LinearLayout heading=row();heading.setPadding(dp(12),dp(6),dp(16),dp(2));
        back=button("Zurück",this::goBack);back.setVisibility(View.GONE);heading.addView(back,new LinearLayout.LayoutParams(-2,-2));
        pageTitle=text("",20,TEXT);pageTitle.setTypeface(null,Typeface.BOLD);pageTitle.setPadding(dp(8),0,dp(8),0);if(Build.VERSION.SDK_INT>=28)pageTitle.setAccessibilityHeading(true);heading.addView(pageTitle,new LinearLayout.LayoutParams(0,-2,1));
        udsIndicator=text("UDS erweiterte Sitzung aktiv",11,ACCENT);udsIndicator.setGravity(Gravity.CENTER);udsIndicator.setMaxWidth(dp(150));udsIndicator.setPadding(dp(7),dp(6),dp(7),dp(6));udsIndicator.setBackground(surface(0xff203f3a,10));udsIndicator.setVisibility(View.GONE);heading.addView(udsIndicator);
        header.addView(heading);
        // the context bar: connection/mode opens the adapter view, the vehicle name the vehicle list; stacked when the text would not fit side by side
        contextBar=flow();contextBar.setPadding(dp(16),0,dp(16),dp(2));
        modeButton=button("STARTET",()->show(Screen.ADAPTER));modeButton.setTag("context-adapter");modeButton.setTypeface(null,Typeface.BOLD);modeButton.setTextSize(13);
        chip=button("Kein Fahrzeug gewählt",()->show(Screen.FAHRZEUGE));chip.setTag("context-vehicle");
        header.addView(contextBar);
        status=text("",13,MUTED);status.setMaxLines(4);status.setEllipsize(android.text.TextUtils.TruncateAt.END);status.setPadding(dp(20),dp(2),dp(20),dp(4));status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);status.setVisibility(View.GONE);header.addView(status);
        scroll=new ScrollView(this);scroll.setFillViewport(true);
        scrollContent=new LinearLayout(this);scrollContent.setOrientation(LinearLayout.VERTICAL);scroll.addView(scrollContent);
        body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);body.setPadding(dp(16),dp(0),dp(16),dp(20));scrollContent.addView(body);
        workbench.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        nav=row();nav.setPadding(dp(4),dp(6),dp(4),dp(6));workbench.addView(nav);buildNav();
        // Starting from the visible Activity is allowed. The service promotes itself
        // once a real Bluetooth connection has the required runtime permissions.
        startService(new Intent(this,ObdService.class));
    }
    @Override protected void onStart(){super.onStart();getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);}
    @Override protected void onStop(){getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);super.onStop();}
    @Override protected void onResume(){super.onResume();resumed=this;handler.post(poll);if(service()!=null)service().resumeIfBlocked();}
    @Override protected void onPause(){handler.removeCallbacks(poll);if(resumed==this)resumed=null;if(firstUseDialog!=null)firstUseDialog.dismiss();if(networkSettingsDialog!=null)networkSettingsDialog.dismiss();super.onPause();}
    @Override protected void onSaveInstanceState(Bundle out){out.putString("screen",screen.name());out.putString("returnTo",returnTo.name());out.putBoolean("moreChecks",moreChecks);out.putBoolean("recordingSettings",recordingSettings);out.putStringArrayList("fileActions",new ArrayList<>(fileActions));out.putString("pendingExport",pendingExport);super.onSaveInstanceState(out);}
    private android.window.OnBackInvokedCallback backToWorkArea;
    /** Back on a context target returns to its work area; on a work area the system handles back as before. Registered only while needed. */
    private void syncBack(){
        if(Build.VERSION.SDK_INT<33)return;
        boolean want=!screen.main();if(want==(backToWorkArea!=null))return;
        if(want){backToWorkArea=this::goBack;getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backToWorkArea);}
        else{getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backToWorkArea);backToWorkArea=null;}
    }
    /** Before API 33 the back key still arrives as a key event. */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e){
        if(Build.VERSION.SDK_INT<33&&e.getKeyCode()==android.view.KeyEvent.KEYCODE_BACK&&!screen.main()){if(e.getAction()==android.view.KeyEvent.ACTION_UP)goBack();return true;}
        return super.dispatchKeyEvent(e);
    }
    /** The one way to change the view. A work area replaces the view directly; a context target remembers the work area it was opened from. Never starts a search or a job. */
    private void show(Screen next){if(!next.main()&&screen.main())returnTo=screen;screen=next;structure="";scroll.scrollTo(0,0);buildNav();refresh();}
    private void goBack(){show(returnTo);}
    /** Side by side when the labels fit; below each other on narrow displays or with large text, so nothing is cut off. */
    private boolean narrow(){android.content.res.Configuration c=getResources().getConfiguration();return c.screenWidthDp/Math.max(1f,c.fontScale)<360;}
    private LinearLayout flow(){LinearLayout l=new LinearLayout(this);l.setOrientation(narrow()?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    private LinearLayout.LayoutParams flowParams(LinearLayout parent){boolean across=parent.getOrientation()==LinearLayout.HORIZONTAL;LinearLayout.LayoutParams p=across?new LinearLayout.LayoutParams(0,-2,1):new LinearLayout.LayoutParams(-1,-2);if(across)p.setMargins(parent.getChildCount()>0?dp(3):0,dp(3),0,dp(3));else p.setMargins(0,dp(3),0,dp(3));return p;}
    private ObdService service(){return ObdService.current;}
    private void act(Runnable action){try{if(service()!=null)action.run();else toast("Dienst startet. Bitte kurz warten.");}catch(Exception e){toast(e.getMessage()==null?"Aktion fehlgeschlagen":e.getMessage());}refresh();}
    /** REQ-021.1/.4: starts the pending state, then the service call; a second tap while pending starts nothing. */
    private void perform(PendingActions.Spec spec,String suffix,Runnable call){
        ObdService s=service();if(s==null){toast("Dienst startet. Bitte kurz warten.");return;}
        if(!s.pending.start(spec,suffix,s.snapshot(),SystemClock.elapsedRealtime()))return;
        announce(spec.pending);
        try{call.run();}catch(Exception e){s.pending.resolve(spec.key+suffix);toast(e.getMessage()==null?"Aktion fehlgeschlagen":e.getMessage());}
        refresh();
    }
    /** REQ-021.1/.5: while pending the button is disabled, shows the pending text (also as content description) and a progress indicator. */
    private Button actionButton(LinearLayout parent,PendingActions.Spec spec,String suffix,String idle,boolean enabled,Runnable onTap){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,dp(5),0,dp(3));
        return actionButton(parent,p,spec,suffix,idle,enabled,onTap);
    }
    private Button actionButton(LinearLayout parent,LinearLayout.LayoutParams p,PendingActions.Spec spec,String suffix,String idle,boolean enabled,Runnable onTap){
        boolean pend=service()!=null&&service().pending.isPending(spec.key+suffix);
        Button b=button(pend?spec.pending:idle,onTap);b.setEnabled(enabled&&!pend);
        if(!pend){parent.addView(b,p);return b;}
        b.setContentDescription(spec.pending);
        LinearLayout r=row();ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleSmall);bar.setIndeterminate(true);bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        r.addView(bar,new LinearLayout.LayoutParams(dp(28),dp(28)));r.addView(b,new LinearLayout.LayoutParams(0,-2,1));parent.addView(r,p);return b;
    }
    private void announce(String text){lastAnnouncement=text;if(status!=null)status.announceForAccessibility(text);}
    private void refresh(){
        if(service()==null)return;
        if(launchDemo){launchDemo=false;service().setDemo();}
        state=service().snapshot();
        PendingActions pending=service().pending;long seq=state.optLong("messageSeq");
        for(PendingActions.Entry e:pending.observe(state))announce(msg(state,e.baseline)?state.optString("message"):e.name+" abgeschlossen"); // REQ-021.2/.5
        for(PendingActions.Entry e:pending.expire(SystemClock.elapsedRealtime())){String note="Keine Rückmeldung · "+e.name;pending.setNotice(note,seq);announce(note);} // REQ-021.3
        JSONObject chosen=selectedVehicle();String chipName=chosen==null?"Kein Fahrzeug gewählt":chosen.optString("name");
        chip.setText(chipName);chip.setContentDescription("Gewähltes Fahrzeug: "+(chosen==null?"keines":chipName));
        String mode=state.optString("mode","live"), phase=state.optString("phase","idle");
        String modeText=modeText(state);modeButton.setText(modeText);modeButton.setTextColor(mode.equals("live")?ACCENT:0xffffca75);modeButton.setContentDescription("Verbindung: "+modeText.replace('\n',' ')+". Adapter öffnen");
        // the connection state is in the context bar; this line only carries a running job and the service's last feedback or error
        String message=pending.notice(seq);if(message.isEmpty())message=state.optString("message","");
        String line=(state.optBoolean("busy")?"Auftrag läuft"+(message.isEmpty()?"":" · "):"")+message;
        status.setText(line);status.setVisibility(line.isEmpty()?View.GONE:View.VISIBLE);
        status.setTextColor(phase.equals("error")?0xffffa79c:MUTED);
        if(!historyMode.equals(mode)){historyMode=mode;histories.clear();lastSamples.clear();}
        collectHistory();
        String key=pending.signature()+"|"+screen+"|"+mode+"|"+phase+"|"+state.optString("recording")+"|"+state.optString("autoRecording")+state.optBoolean("autoRecord")+"|"+array("selected").toString()+"|"+state.opt("vehicles")+"|"+udsStructureKey()+"|"+agentState();
        if(screen==Screen.LIVE)key+="|"+smartStructureKey()+"|"+state.opt("component")+"|"+gapStructureKey()+"|"+coverageKind(state)+"|"+(array("values").length()>0);
        if(screen==Screen.LIVE&&mode.equals("replay"))key+="|"+state.optBoolean("busy")+"|"+state.optString("replayFile");
        if(screen==Screen.DIAGNOSE||screen==Screen.AUFNAHMEN||screen==Screen.ADAPTER)key+="|"+state.optBoolean("busy");
        if(screen==Screen.DIAGNOSE)key+="|"+state.opt("diagnostics")+"|"+state.opt("jobResult")+"|"+state.opt("vehicle")+"|"+state.opt("throughput");
        if(screen==Screen.AUFNAHMEN)key+="|"+shownRecords()+"|"+array("records").length()+"|"+RecordingExporter.folder(this)+"|"+RecordingExporter.auto(this)+"|"+state.optString("replayFile");
        if(screen==Screen.ADAPTER){
            adapterProblem=Build.VERSION.SDK_INT<31&&checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED
                ? "Standortberechtigung für die Bluetooth-Suche fehlt" : service().environmentBlocker();
            key+="|"+array("devices").toString()+"|"+state.optBoolean("autoConnect")+"|"+state.optBoolean("autoPending")+"|"+state.optString("knownAdapter")+"|"+state.optBoolean("autoDtc",true)+"|"+adapterProblem;
        }
        if(screen==Screen.ADAPTER||screen==Screen.KONTO)key+="|"+ChatGptAccount.get(this).snapshot().version;
        if(!key.equals(structure)){structure=key;int y=scroll.getScrollY();render();scroll.post(()->scroll.scrollTo(0,y));}
        updateValues();
        updateCoverage();
        updateUdsStatus();
        updateSmartStatus();
        announceSmartSet();
        announceGap();
        accountDialog();
        showNetworkSettingsPrompt();
    }
    /** The connection or data source in words: live disconnected or with adapter, simulated demo, replay with its source and a partial file. */
    public static String modeText(JSONObject state){
        String mode=state.optString("mode","live"),phase=state.optString("phase","idle");
        if(mode.equals("demo"))return phase.equals("ready")?"DEMO · SIMULIERT":phase.equals("connecting")?"DEMO · STARTET …":"DEMO · BEENDET";
        if(mode.equals("replay"))return "REPLAY · "+(state.optString("replaySourceMode").equals("demo")?"DEMO":"DATEI")+(state.optBoolean("replayPartial")?" · TEILAUFNAHME":"");
        switch(phase){case "ready":return "LIVE · ADAPTER";case "scanning":return "LIVE · SUCHE …";case "connecting":return "LIVE · VERBINDET …";default:return state.optBoolean("autoPending")?"LIVE · GETRENNT · AUTOMATISCHER VERSUCH":"LIVE · GETRENNT";}
    }
    private String udsStructureKey(){JSONObject uds=state.optJSONObject("uds");return uds==null?"":uds.optString("state")+"|"+uds.optBoolean("active")+"|"+uds.optString("error")+"|"+uds.optString("target",uds.optString("target_id"));}
    private void updateUdsStatus(){if(udsIndicator==null)return;int smart=smartSessionsAssumed(state);boolean manual=udsActive(state),active=manual||smart>0;String label="UDS erweiterte Sitzung aktiv"+(manual||smart==0?"":" · "+smart+" angenommen");udsIndicator.setText(label);udsIndicator.setVisibility(active?View.VISIBLE:View.GONE);udsIndicator.setContentDescription(active?label+(manual?"":" · Annahme der App, nicht vom Steuergerät bestätigt"):"UDS Standardsitzung");if(udsRemaining!=null)udsRemaining.setText(udsStatusText());}
    private String udsStatusText(){JSONObject uds=state.optJSONObject("uds");if(udsActive(state)){long seconds=uds==null?0:uds.optLong("remaining_s",uds.optLong("remaining_ms")/1000);String target=uds==null?"":uds.optString("target",uds.optString("target_id"));return "UDS erweiterte Sitzung aktiv"+(target.isEmpty()?"":" · "+target)+(seconds>0?" · noch etwa "+seconds+" s":"");}String error=uds==null?"":uds.optString("error");if(error.isEmpty()&&uds!=null&&"indeterminate".equals(uds.optString("state")))error="Sitzungsstatus unklar";return error.isEmpty()?udsEnableBlocker():"Erweiterte Sitzung nicht aktiv · "+error;}
    private String udsEnableBlocker(){if(!state.optString("mode","live").equals("live"))return "Nur im Livebetrieb verfügbar";if(!state.optString("phase").equals("ready"))return "Erst eine bereite Live-Verbindung herstellen";if(!state.optString("recording").isEmpty())return "Während einer Aufzeichnung nicht aktivierbar";JSONObject uds=state.optJSONObject("uds");if(uds!=null&&"indeterminate".equals(uds.optString("state")))return "UDS-Sitzungsstatus unklar · Adapter neu verbinden";if(state.optBoolean("busy"))return "Ein Diagnoseauftrag läuft";if(!identifiedEngineResponded())return "Erst ein identifiziertes Motorsteuergerät erkennen";if(!udsCandidatesExpected())return "Keine passenden session-markierten Knowledge-Messwerte verfügbar";return "";}
    private boolean identifiedEngineResponded(){JSONObject result=state.optJSONObject("ecuDiscovery"),record=selectedVehicle();if((result==null||result.length()==0)&&record!=null)result=record.optJSONObject("ecu_discovery");JSONArray targets=result==null?null:result.optJSONArray("targets");for(int i=0;targets!=null&&i<targets.length();i++){JSONObject target=targets.optJSONObject(i);if(target==null||!"present".equals(target.optString("status")))continue;String role=target.optString("role",target.optString("logical_role"));boolean engine=role.toLowerCase(java.util.Locale.ROOT).contains("engine")||role.toLowerCase(java.util.Locale.ROOT).contains("motor"),identified=false;JSONArray identity=target.optJSONArray("identity");if(identity==null)identity=target.optJSONArray("identification");for(int j=0;identity!=null&&j<identity.length();j++){JSONObject item=identity.optJSONObject(j);if(item==null)continue;String semantic=item.optString("semantic"),value=item.optString("value");if(semantic.contains("logical_role")&&(value.toLowerCase(java.util.Locale.ROOT).contains("engine")||value.toLowerCase(java.util.Locale.ROOT).contains("motor")))engine=true;if(!value.isEmpty()||positiveUdsResponse(item.opt("response")))identified=true;}if(engine&&identified)return true;}return false;}
    private static boolean positiveUdsResponse(Object response){if(response instanceof JSONArray){JSONArray bytes=(JSONArray)response;return bytes.length()>0&&bytes.optInt(0,-1)==0x62;}if(response instanceof String)return ((String)response).trim().toLowerCase(java.util.Locale.ROOT).startsWith("62");return false;}
    private boolean udsCandidatesExpected(){if(state.optInt("udsCandidates",0)>0)return true;JSONArray candidates=state.optJSONArray("udsCandidates");if(candidates!=null&&candidates.length()>0)return true;for(int i=0;i<array("signals").length();i++){JSONObject signal=array("signals").optJSONObject(i);if(signal==null)continue;String protocol=signalField(signal,"protocol").toLowerCase(java.util.Locale.ROOT),session=signalField(signal,"session_requirement").toLowerCase(java.util.Locale.ROOT);if(protocol.equals("uds")||signal.optBoolean("session_required")||session.contains("extended")||session.contains("required"))return true;}return false;}
    private void buildNav(){
        boolean overview=screen==Screen.START;
        LinearLayout container=overview?scrollContent:workbench;
        if(header.getParent()!=container){
            ((LinearLayout)header.getParent()).removeView(header);
            container.addView(header,0,new LinearLayout.LayoutParams(-1,-2));
        }
        contextBar.removeAllViews();
        contextBar.setOrientation(overview||narrow()?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        chip.setTextSize(overview?22:13);
        chip.setTypeface(null,overview?Typeface.BOLD:Typeface.NORMAL);
        int gravity=overview?Gravity.START|Gravity.CENTER_VERTICAL:Gravity.CENTER;
        chip.setGravity(gravity);modeButton.setGravity(gravity);
        if(overview)contextBar.addView(chip,flowParams(contextBar));
        contextBar.addView(modeButton,flowParams(contextBar));
        if(!overview)contextBar.addView(chip,flowParams(contextBar));
        nav.removeAllViews();
        for(Screen next:Screen.values()){if(!next.main())continue;boolean selected=screen==next;
            Button b=button(next.tab,()->show(next));b.setTextSize(13);b.setMinWidth(0);b.setMinimumWidth(0);b.setPadding(dp(2),dp(4),dp(2),dp(4));b.setTextColor(selected?BG:MUTED);b.setBackground(surface(selected?ACCENT:CARD,12));b.setBackgroundTintList(null);b.setSelected(selected);
            if(Build.VERSION.SDK_INT>=30)b.setStateDescription(selected?"ausgewählt":"");
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(dp(2),0,dp(2),0);nav.addView(b,p);}
        boolean context=!screen.main();back.setVisibility(context?View.VISIBLE:View.GONE);
        if(context)back.setContentDescription("Zurück zu "+returnTo.tab);
        syncBack();
    }
    /** REQ-042.1, REQ-042.10, REQ-042.12: the optional ChatGPT account section. Never touches the vehicle service. */
    private void accountTab(){
        ChatGptAccount account=ChatGptAccount.get(this);ChatGptAccount.Snapshot s=account.snapshot();
        title("ChatGPT-Konto");
        LinearLayout c=card();
        boolean connected=s.status==ChatGptAccount.Status.CONNECTED||s.status==ChatGptAccount.Status.UNREACHABLE||s.status==ChatGptAccount.Status.PLAN_MISSING;
        boolean signingIn=s.phase==ChatGptAccount.Phase.WAITING||s.phase==ChatGptAccount.Phase.EXCHANGING;
        if(!connected){note(c,"Use your ChatGPT plan",ACCENT);note(c,"Berechtigte KI-Anfragen nutzen deinen ChatGPT-Plan. Beim Verbinden werden keine Fahrzeugdaten gesendet. Die App funktioniert auch ohne Konto.",MUTED);}
        TextView status=text(s.status.label,18,TEXT);status.setTypeface(null,Typeface.BOLD);status.setPadding(0,dp(4),0,dp(4));c.addView(status);
        if(connected&&!s.email.isEmpty())note(c,"Konto: "+s.email,TEXT);
        if(s.status==ChatGptAccount.Status.PLAN_MISSING)note(c,"Die Anmeldung ist gespeichert, aber die Nutzung deines ChatGPT-Plans ist noch nicht erlaubt. Der Assistent bleibt inaktiv. Erlaube die Plan-Nutzung im Browser, wenn du erneut fortfährst.",MUTED);
        if(s.status==ChatGptAccount.Status.CONNECTED)c.addView(new PlanIndicatorView(this,account));
        if(!s.message.isEmpty()&&!s.message.equals(s.status.label))note(c,s.message,MUTED);
        if(s.revocationUnconfirmed)addButton(c,"Manage usage",()->{if(!account.openUsage())new AlertDialog.Builder(this).setMessage("Kein Browser gefunden · ChatGPT-Einstellungen konnten nicht geöffnet werden").setPositiveButton("OK",null).show();});
        if(s.phase==ChatGptAccount.Phase.WAITING)note(c,"Warte auf den Browser … Melde dich dort an und kehre dann zu OBDentic zurück.",ACCENT);
        if(s.phase==ChatGptAccount.Phase.EXCHANGING)note(c,"Anmeldung wird abgeschlossen …",ACCENT);
        boolean offerSignIn=s.status==ChatGptAccount.Status.NOT_CONNECTED||s.status==ChatGptAccount.Status.EXPIRED||s.status==ChatGptAccount.Status.PLAN_MISSING;
        if(offerSignIn)accountButton(c,"Continue with ChatGPT","Anmeldung läuft …",signingIn,s.phase==ChatGptAccount.Phase.IDLE,()->{account.signIn();structure="";refresh();});
        if(s.phase==ChatGptAccount.Phase.WAITING)addButton(c,"Anmeldung abbrechen",()->{account.cancel();structure="";refresh();});
        if(connected)accountButton(c,"Trennen …","Trenne …",s.phase==ChatGptAccount.Phase.DISCONNECTING,s.phase==ChatGptAccount.Phase.IDLE,this::confirmDisconnect);
        LinearLayout audit=card();note(audit,"AGENTENPROTOKOLL",ACCENT);
        String folder=AgentAuditStorage.folder(this),effective=AgentAuditStorage.effectiveFolder(this);
        smallNote(audit,effective.isEmpty()?"Noch kein Ordner gewählt · ohne eigenen Protokollordner schreibt die Diagnose in den Unterordner „"+AgentAuditStorage.SUBFOLDER+"“ des Exportordners":folder.isEmpty()?"Protokolle im Exportordner: "+folderName(effective)+"/"+AgentAuditStorage.SUBFOLDER:"Protokollordner: "+folderName(folder),MUTED);
        try{if(!effective.isEmpty()&&AgentAuditSession.storageWarning(this))smallNote(audit,"Warnung: der Protokollspeicher ist zu mehr als 80 % belegt",0xffffca75);}catch(java.io.IOException ignored){/* an unreadable folder is reported when work starts */}
        addButton(audit,"Protokollordner auswählen",this::chooseAuditFolder);
    }
    private void chooseAuditFolder(){
        new AlertDialog.Builder(this).setTitle("Agentenprotokoll speichern")
            .setMessage("Die vollständigen Protokolle werden unverschlüsselt im Dateimanager sichtbar. Andere Apps oder Backups können sie ohne die Exportvorschau kopieren. Wähle einen Ordner im internen Gerätespeicher.")
            .setPositiveButton("Ordner wählen",(d,w)->{
                Intent open=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try{startActivityForResult(open,43);}catch(Exception e){toast("Ordnerauswahl nicht möglich");}
            }).setNegativeButton("Abbrechen",null).show();
    }
    /** REQ-042.12: a button with immediate pending feedback (disabled, text, progress indicator, content description) like {@link #actionButton}. */
    private void accountButton(LinearLayout parent,String idle,String pendingText,boolean pending,boolean enabled,Runnable onTap){
        Button b=button(pending?pendingText:idle,onTap);b.setEnabled(enabled&&!pending);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,dp(5),0,dp(3));
        if(!pending){parent.addView(b,p);return;}
        b.setContentDescription(pendingText);
        LinearLayout r=row();ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleSmall);bar.setIndeterminate(true);bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        r.addView(bar,new LinearLayout.LayoutParams(dp(28),dp(28)));r.addView(b,new LinearLayout.LayoutParams(0,-2,1));parent.addView(r,p);
    }
    /** REQ-043.10: disconnecting asks first. */
    private void confirmDisconnect(){
        disconnectDialog=new AlertDialog.Builder(this).setTitle("ChatGPT-Konto trennen?").setMessage("Der Zugriff wird bei ChatGPT widerrufen und die Anmeldung auf diesem Gerät gelöscht. Danach arbeitet die App wie zuvor ohne Konto.")
            .setPositiveButton("Trennen",(d,w)->{ChatGptAccount.get(this).disconnect();structure="";refresh();}).setNegativeButton("Abbrechen",null).show();
    }
    /** REQ-042.11: the one-time confirmation after the first connection with the plan permission; shown until 'Got it'. */
    private void accountDialog(){
        ChatGptAccount account=ChatGptAccount.get(this);
        if(firstUseDialog!=null||resumed!=this||!account.firstUseDue())return;
        firstUseDialog=new AlertDialog.Builder(this).setTitle("You're using your ChatGPT plan").setCancelable(false)
            .setMessage("Berechtigte KI-Anfragen nutzen jetzt deinen ChatGPT-Plan (eligible AI requests use your ChatGPT plan). Die Nutzung lässt sich in den ChatGPT-Einstellungen verwalten.")
            .setPositiveButton("Got it",(d,w)->account.firstUseAcknowledged()).create();
        firstUseDialog.setOnDismissListener(d->firstUseDialog=null);firstUseDialog.show();
    }
    /** REQ-042.13: only a denied sign-in socket offers the app's Android network settings. */
    private void showNetworkSettingsPrompt() {
        if (screen != Screen.KONTO || resumed != this || networkSettingsDialog != null) return;
        ChatGptAccount account = ChatGptAccount.get(this);
        if (!account.networkSettingsPromptDue()) return;
        networkSettingsDialog = new AlertDialog.Builder(this).setTitle("Netzwerkzugriff für OBDentic erlauben")
            .setMessage("Öffne die Android-Einstellungen und erlaube OBDentic den Netzwerkzugriff und WLAN-Daten. Falls sich die App-Info öffnet, findest du den Schalter unter „WLAN-Datennutzung“. Tippe danach erneut auf „Continue with ChatGPT“.")
            .setPositiveButton("Einstellungen öffnen", (d, w) -> {
                account.dismissNetworkSettingsPrompt();
                openNetworkSettings();
            })
            .setNegativeButton("Abbrechen", (d, w) -> account.dismissNetworkSettingsPrompt())
            .setOnCancelListener(d -> account.dismissNetworkSettingsPrompt()).create();
        networkSettingsDialog.setOnDismissListener(d -> networkSettingsDialog = null);
        networkSettingsDialog.show();
    }

    private void openNetworkSettings() {
        Uri app = Uri.fromParts("package", getPackageName(), null);
        // Despite its name this action opens the app's data usage page on Android and LineageOS.
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, app));
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app));
            } catch (ActivityNotFoundException | SecurityException noAppInfo) {
                toast("App-Info konnte nicht geöffnet werden. Öffne sie in den Android-Einstellungen.");
            }
        }
    }
    // ---- #340 (REQ-038.10): coverage per goal context on the Live tab, plain text, no input needed --------------------------------
    private TextView coverageView;
    /** Below the tiles, beside the Smart card: the first screen keeps its eight tiles (#239). The text refreshes in place. */
    private void coverageCard(){
        if(coverageKind(state).isEmpty())return;
        LinearLayout c=card();note(c,"ABDECKUNG",ACCENT);
        coverageView=text(coverageText(state),14,TEXT);coverageView.setTag("coverage-text");c.addView(coverageView);
    }
    private void updateCoverage(){if(coverageView==null)return;String now=coverageText(state);if(!now.contentEquals(coverageView.getText()))coverageView.setText(now);}
    /** "" when there is nothing to show, else replay, live (a running run) or stored (the selected vehicle's persisted ledger). */
    static String coverageKind(JSONObject s){
        if("replay".equals(s.optString("mode"))){JSONObject set=s.optJSONObject("coverage");JSONArray runs=set==null?null:set.optJSONArray("runs");return runs!=null&&runs.length()>0?"replay":"";}
        if(s.optJSONObject("coverageLive")!=null)return "live";
        JSONObject stored=s.optJSONObject("coverageStored");
        return stored!=null&&(stored.optJSONObject("vehicle")!=null||!stored.optString("problem").isEmpty())?"stored":"";
    }
    /** The card text. Pure: an unavailable or unreliable ledger says so and shows no figure, never a zero (REQ-038.8); a replayed partial set never reads as the whole run. */
    static String coverageText(JSONObject s){
        StringBuilder b=new StringBuilder();
        switch(coverageKind(s)){
            case "replay":{
                JSONArray runs=s.optJSONObject("coverage").optJSONArray("runs");
                for(int i=0;i<runs.length();i++){JSONObject r=runs.optJSONObject(i);if(r==null)continue;if(b.length()>0)b.append("\n\n");
                    if(r.optBoolean("coverage_invalid")){JSONArray issues=r.optJSONArray("issues");b.append("Abdeckung aus der Aufnahme nicht verlässlich · ").append(issues!=null&&issues.length()>0?issues.optString(0):"Aufnahme unvollständig");continue;}
                    if(r.optBoolean("partial")){JSONArray why=r.optJSONArray("partial_reasons");StringBuilder reasons=new StringBuilder();for(int k=0;why!=null&&k<why.length();k++){if(k>0)reasons.append(", ");reasons.append(partialReason(why.optString(k)));}
                        b.append("Teil der Aufnahme · nur die gelieferten Teile, nicht der ganze Lauf").append(reasons.length()>0?" ("+reasons+")":"").append('\n');}
                    else b.append("Ganzer Lauf aus der Aufnahme\n");
                    coverageSummary(b,r,"Lauf");}
                break;}
            case "live":{
                JSONObject live=s.optJSONObject("coverageLive");
                if(live.optBoolean("invalid"))b.append("Abdeckung dieses Laufs nicht verlässlich · es werden keine Zahlen gezeigt");
                else{
                    if(live.optBoolean("session_only")&&live.optString("problem").isEmpty())b.append("Nur dieser Lauf · Fahrzeug nicht bestätigt\n"); // a named problem (unreadable store) is the cause, not the identity
                    coverageSummary(b,live.optJSONObject("run"),"Dieser Lauf");
                    if(live.optBoolean("vehicle_attached")){b.append('\n');coverageSummary(b,live.optJSONObject("vehicle"),"Fahrzeug gesamt");}
                }
                String problem=live.optString("problem");if(!problem.isEmpty())b.append("\nFahrzeug-Abdeckung nicht verfügbar · ").append(problem);
                break;}
            case "stored":{
                JSONObject stored=s.optJSONObject("coverageStored"),summary=stored.optJSONObject("vehicle");
                if(summary!=null)coverageSummary(b,summary,"Fahrzeug gesamt (gespeichert)");
                String problem=stored.optString("problem");if(!problem.isEmpty()){if(b.length()>0)b.append('\n');b.append("Fahrzeug-Abdeckung nicht verfügbar · ").append(problem);}
                break;}
            default:break;
        }
        return b.toString();
    }
    private static String partialReason(String reason){
        switch(reason){case "missing_start":return "Anfang fehlt";case "missing_parts":return "Teile fehlen";case "unverified_join":return "Übergang nicht belegt";case "no_run_end":return "Ende fehlt";default:return reason;}
    }
    /** One line group per goal context: counts, summed measured time, longest segment and the latest states that are not a success. A summary that is missing is unavailable, never empty. */
    private static void coverageSummary(StringBuilder b,JSONObject summary,String title){
        if(summary==null){b.append(title).append(" · nicht verfügbar");return;}
        JSONArray contexts=summary.optJSONArray("contexts"),entries=summary.optJSONArray("entries");
        if(contexts==null||contexts.length()==0){b.append(title).append(" · noch nichts gemessen");return;}
        for(int i=0;i<contexts.length();i++){JSONObject c=contexts.optJSONObject(i);if(c==null)continue;String id=c.optString("context");
            long total=0,longest=0;java.util.TreeMap<String,Integer> states=new java.util.TreeMap<>();
            for(int k=0;entries!=null&&k<entries.length();k++){JSONObject e=entries.optJSONObject(k);if(e==null||!id.equals(e.optString("context")))continue;
                total+=e.optLong("valid_time_ms");longest=Math.max(longest,e.optLong("longest_segment_ms"));
                JSONObject latest=e.optJSONObject("latest");String state=latest==null?"":latest.optString("state");String name=latestState(state);if(!name.isEmpty())states.merge(name,1,Integer::sum);}
            if(b.length()>0&&b.charAt(b.length()-1)!='\n')b.append('\n');
            b.append(title).append(" · ").append(goalLabel(id)).append(": ")
                .append(c.optInt("covered")).append(" abgedeckt · ").append(c.optInt("partial")).append(" teilweise · ").append(c.optInt("not_covered")).append(" nicht abgedeckt")
                .append("\nMesszeit ").append(duration(total)).append(" · längstes Segment ").append(duration(longest));
            if(!states.isEmpty()){StringBuilder latest=new StringBuilder();for(java.util.Map.Entry<String,Integer> e:states.entrySet()){if(latest.length()>0)latest.append(" · ");latest.append(e.getValue()).append(' ').append(e.getKey());}b.append("\nZuletzt: ").append(latest);}
        }
    }
    private static String latestState(String state){
        switch(state){case "rejected":return "abgelehnt";case "error":return "Fehler";case "no_answer":return "ohne Antwort";case "unsupported":return "nicht unterstützt";case "empty":return "leer";case "gap":return "Messlücke";case "session_restricted":return "Sitzung nötig";case "implausible":return "unplausibel";case "transitional":return "Übergangswert";case "context_not_fresh":return "Kontext veraltet";default:return "";}
    }
    /** REQ-060.1: a value read right after an observed transition; shown, not counted. */
    static final String TRANSITIONAL="Übergangswert · nicht gezählt";
    private static String duration(long ms){long s=ms/1000;return s>=60?(s/60)+" min "+(s%60)+" s":s+" s";}
    private void render(){body.removeAllViews();valueViews.clear();freshnessViews.clear();graphViews.clear();rangeViews.clear();udsRemaining=null;coverageView=null;smartSummary=smartChanges=smartSessions=null;
        switch(screen){case START:overview();break;case LIVE:live();break;case DIAGNOSE:diagnose();break;case AUFNAHMEN:recordings();break;case ADAPTER:connection();break;case FAHRZEUGE:vehicles();break;case KONTO:accountTab();break;}}

    /** REQ-055: the header carries vehicle and source; shortcuts only open existing views. */
    private void overview(){
        title("Start");
        String mode=state.optString("mode","live");
        boolean ready="ready".equals(state.optString("phase"));
        LinearLayout actions=card();
        if(ready&&"live".equals(mode)){
            note(actions,"DIAGNOSE",ACCENT);
            note(actions,"Fehlercodes lesen oder Fahrzeug und Steuergeräte erfassen.",MUTED);
            primary(addButton(actions,"Fahrzeug prüfen",()->show(Screen.DIAGNOSE)));
            addButton(actions,"Live-Messwerte",()->show(Screen.LIVE));
        }else if(ready||"replay".equals(mode)){
            note(actions,"MESSWERTE",ACCENT);
            primary(addButton(actions,"Live-Messwerte",()->show(Screen.LIVE)));
        }else{
            note(actions,"VERBINDUNG",ACCENT);
            note(actions,"Mit einem Adapter Messwerte lesen oder die App ohne Fahrzeug ausprobieren.",MUTED);
            primary(addButton(actions,"Adapter verbinden",()->show(Screen.ADAPTER)));
            addButton(actions,"Demo starten",this::startDemo);
        }
        addButton(actions,"Aufnahmen",()->show(Screen.AUFNAHMEN));
    }

    private void startDemo(){act(()->service().setDemo());if(screen!=Screen.LIVE)show(Screen.LIVE);}
    /** #418: a diagnosis runs in the agent window; while one runs, every start button reopens it instead of starting another. */
    private static boolean agentRunning(){AgentRun run=AgentRun.current();return run!=null&&run.running();}
    /** A finished run stays viewable until the next one starts, so its outcome and finding remain reachable (REQ-059.4). */
    private static boolean agentFinished(){AgentRun run=AgentRun.current();return run!=null&&!run.running();}
    private static String agentState(){return agentRunning()?"running":agentFinished()?"finished":"none";}
    private void openAgentWindow(){startActivity(new Intent(this,AgentActivity.class));}
    private void openRecordingDiagnosis(String filename){
        if(agentRunning()){openAgentWindow();return;}
        try {
            AgentRun.startRecording(this,service().replayDiagnosisSource(filename),new ChatGptRecordingModel(ChatGptAccount.get(this)));
            openAgentWindow();
        } catch(java.io.IOException e){toast(e.getMessage());}
    }
    private void openLiveDiagnosis(){
        if(agentRunning()){openAgentWindow();return;}
        RecordingDiagnosis.LiveSource source=service().liveDiagnosisSource();
        String blocked=source.gate();
        if(blocked!=null){toast(AgentRun.message(blocked,true));return;}
        AgentRun.startLive(this,source,new ChatGptRecordingModel(ChatGptAccount.get(this)));
        openAgentWindow();
    }
    private void live(){
        title("Live");
        String mode=state.optString("mode","live");boolean replay=mode.equals("replay"),ready=state.optString("phase").equals("ready");
        JSONArray selected=array("selected");
        if(replay){
            String filename=state.optString("replayFile");
            LinearLayout assistant=card();
            note(assistant,"AUFNAHME ANALYSIEREN",ACCENT);
            note(assistant,filename.isEmpty()?"Keine Aufnahme ausgewählt":filename,MUTED);
            Button analyze=addButton(assistant,agentRunning()?"Laufende ChatGPT-Diagnose öffnen":"Diagnose mit ChatGPT",()->act(()->openRecordingDiagnosis(filename)));
            analyze.setEnabled(agentRunning()||!filename.isEmpty()&&!state.optBoolean("busy"));
            if(agentFinished()&&!AgentRun.current().live())addButton(assistant,"Letzte Diagnose ansehen",this::openAgentWindow);
        }
        boolean recordingNow=!state.optString("recording").isEmpty();
        if(!replay&&!ready){
            // without a connection: one start surface, no locked recording actions and no old values shown as current
            LinearLayout c=card();note(c,"VERBINDUNG STARTEN",ACCENT);
            note(c,"Verbinde deinen OBD-Adapter, um Messwerte zu lesen. Ohne Fahrzeug zeigt die Demo simulierte Werte.",MUTED);
            primary(addButton(c,"Adapter verbinden",()->show(Screen.ADAPTER)));
            addButton(c,"Demo starten",this::startDemo);
            if(recordingNow){actionButton(c,REC_STOP,"","Aufzeichnung stoppen",true,()->perform(REC_STOP,"",()->service().stopRecording()));smallNote(c,"● Aufzeichnung läuft · "+state.optString("recording"),ACCENT);}
            return;
        }
        boolean canRecordSelection=!replay&&ready&&!state.optBoolean("busy")&&!recordingNow&&selected.length()>0&&smartRecordingBlocker(state)==null;
        gapCard();
        // the selection and recording bar above the tiles: start and stop without changing the view
        LinearLayout bar=flow();LinearLayout.LayoutParams barParams=new LinearLayout.LayoutParams(-1,-2);barParams.setMargins(0,dp(2),0,0);body.addView(bar,barParams);
        Button choose=button("Messwerte auswählen",this::chooseSignals);choose.setEnabled(!recordingNow&&!(smartActive(state)&&!replay));bar.addView(choose,flowParams(bar));
        if(recordingNow)actionButton(bar,flowParams(bar),REC_STOP,"","Aufzeichnung stoppen",true,()->perform(REC_STOP,"",()->service().stopRecording()));
        else if(!replay)primary(actionButton(bar,flowParams(bar),REC_START,"","Auswahl aufzeichnen",canRecordSelection,()->perform(REC_START,"",()->service().startRecording("live-selection"))));
        if(recordingNow)smallNote(body,"● Aufzeichnung läuft · "+state.optString("recording"),ACCENT);
        JSONArray values=array("values");
        LinkedHashMap<String,JSONObject> shown=new LinkedHashMap<>();
        for(int i=0;i<selected.length();i++){String s=selected.optString(i);shown.put(s,signal(s));}
        for(int i=0;i<values.length();i++){JSONObject v=values.optJSONObject(i);if(v!=null&&selected.length()==0)shown.put(v.optString("semantic"),v);}
        if(shown.isEmpty())empty("Noch keine Messwerte",replay?"Diese Aufnahme enthält keine Messwerte.":"Wähle mit „Messwerte auswählen“, was angezeigt und gelesen wird.");
        int columns=getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE?3:2,col=0;LinearLayout row=null;
        for(Map.Entry<String,JSONObject> entry:shown.entrySet()){
            String id=entry.getKey();JSONObject s=entry.getValue();
            if(col==0){row=new LinearLayout(this);row.setOrientation(LinearLayout.HORIZONTAL);LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,-2);rp.setMargins(0,dp(6),0,0);body.addView(row,rp);}
            LinearLayout tile=new LinearLayout(this);tile.setOrientation(LinearLayout.VERTICAL);tile.setPadding(dp(10),dp(6),dp(10),dp(6));tile.setBackground(surface(CARD,20));tile.setTag("live-tile");
            LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(0,-2,1);tp.setMargins(col==0?0:dp(3),0,col==columns-1?0:dp(3),0);row.addView(tile,tp);
            TextView name=text(signalLabel(id,s),13,MUTED);name.setSingleLine(true);name.setEllipsize(android.text.TextUtils.TruncateAt.END);tile.addView(name);
            TextView number=text("—",24,TEXT);number.setTypeface(Typeface.MONOSPACE);number.setFontFeatureSettings("tnum");number.setSingleLine(true);number.setEllipsize(android.text.TextUtils.TruncateAt.END);tile.addView(number);valueViews.put(id,number);
            SparklineView graph=new SparklineView(this,ACCENT);tile.addView(graph,new LinearLayout.LayoutParams(-1,dp(20)));graphViews.put(id,graph);
            TextView range=text("",11,MUTED);range.setSingleLine(true);range.setEllipsize(android.text.TextUtils.TruncateAt.END);range.setTag("live-range");tile.addView(range);rangeViews.put(id,range);
            TextView freshness=text("",11,0xffffca75);freshness.setVisibility(View.GONE);tile.addView(freshness);freshnessViews.put(id,freshness);
            String reason=missingReason(id,null);if(!reason.isEmpty()){number.setText("Nicht verfügbar");number.setTextSize(15);number.setTextColor(0xffffca75);freshness.setText(reason);freshness.setVisibility(View.VISIBLE);number.setContentDescription(signalLabel(id,s)+": Nicht verfügbar. "+reason);}
            String protocol=signalProtocolLabel(s,udsActive(state));if(!protocol.isEmpty()&&(!protocol.equals("OBD2")||udsActive(state))){TextView meta=text(protocol,10,ACCENT);meta.setTag("live-protocol");tile.addView(meta);}
            String validation=knowledgeValidationBadge(s);if(!validation.isEmpty()){TextView meta=text(validation,10,MUTED);meta.setTag("live-validation");tile.addView(meta);}
            col=(col+1)%columns;
        }
        while(col!=0&&col<columns){row.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));col++;}
        // below the tiles: the first screen keeps its tile density (#239)
        smartCard();
        coverageCard();
        if(!recordingNow&&smartRecordingBlocker(state)!=null)note(body,smartRecordingBlocker(state),MUTED);
        componentCard();
    }
    /** REQ-037: the headline when live reads (or the recorded ones) show no current value. Observation only; the cause is never named. */
    public static String gapText(JSONObject state){JSONObject gap=state.optJSONObject("gap");return gap!=null&&gap.optBoolean("active")?MeasurementGap.TEXT:"";}
    private static String gapClock(long at){return at>0?new java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.GERMANY).format(new java.util.Date(at)):"";}
    /** The line under the headline, or for a replay that ended inside a gap. */
    static String gapDetail(JSONObject state){
        JSONObject gap=state.optJSONObject("gap");if(gap==null)return "";
        boolean replay=gap.optBoolean("replay"),active=gap.optBoolean("active");String since=gapClock(gap.optLong("since"));
        if(active)return replay?(gap.optBoolean("carried")?"Aus der Aufnahme · Die Lücke bestand bereits bei Aufnahmebeginn"+(since.isEmpty()?"":" ("+since+")"):"Aus der Aufnahme · beobachtet"+(since.isEmpty()?"":" seit "+since))+" · Ursache unbekannt":(since.isEmpty()?"":"Seit "+since+" · ")+"Ursache unbekannt · Es wird nur noch ein früher gelesener Messwert alle 5 s abgefragt; sobald wieder ein Wert eintrifft, läuft die Messung normal weiter.";
        if(replay&&gap.optString("outcome").equals("stopped"))return "Aus der Aufnahme · Die Lücke wurde beendet, ohne dass eine Erholung beobachtet wurde";
        return "";
    }
    /** Last changes of the gap, newest first; only observed outcomes. */
    static String gapHistoryText(JSONObject state){
        JSONObject gap=state.optJSONObject("gap");JSONArray changes=gap==null?null:gap.optJSONArray("changes");StringBuilder h=new StringBuilder();int shown=0;
        for(int i=changes==null?-1:changes.length()-1;i>=0&&shown<5;i--){JSONObject c=changes.optJSONObject(i);if(c==null)continue;shown++;
            String what=c.optString("change"),reason=c.optString("reason");
            String label=what.equals("start")?"Keine aktuellen Messwerte":what.equals("resume")?"Lücke bestand bereits bei Aufnahmebeginn":reason.equals("recovered")?"Messwerte wieder eingetroffen":"Lücke beendet · keine Erholung beobachtet";
            if(h.length()==0)h.append("LÜCKEN");h.append("\n• ").append(gapClock(c.optLong("at"))).append(" · ").append(label);}
        return h.toString();
    }
    private String gapStructureKey(){JSONObject gap=state.optJSONObject("gap");JSONArray changes=gap==null?null:gap.optJSONArray("changes");return gap==null?"":gap.optBoolean("active")+"|"+gap.optBoolean("replay")+"|"+gap.optString("outcome")+"|"+(changes==null?0:changes.length());}
    private void gapCard(){
        String headline=gapText(state),history=gapHistoryText(state);if(headline.isEmpty()&&history.isEmpty())return;
        LinearLayout c=card();
        if(!headline.isEmpty()){TextView t=text(headline,16,0xffffca75);t.setTag("measurement-gap");t.setContentDescription(headline);c.addView(t);}
        String detail=gapDetail(state);if(!detail.isEmpty()){TextView d=text(detail,12,MUTED);d.setTag("measurement-gap-detail");d.setPadding(0,dp(4),0,dp(4));c.addView(d);}
        if(!history.isEmpty()){TextView h=text(history,12,MUTED);h.setTag("measurement-gap-history");h.setPadding(0,dp(4),0,dp(4));c.addView(h);}
    }
    private boolean lastGapActive;
    /** One spoken notice when a live gap starts, and when it ends by recovery; any other ending (selection, session end, replay) is silent. */
    private void announceGap(){
        JSONObject gap=state.optJSONObject("gap");boolean replay=gap!=null&&gap.optBoolean("replay"),active=gap!=null&&gap.optBoolean("active")&&!replay;
        if(active==lastGapActive)return;lastGapActive=active;
        if(active)announce(MeasurementGap.TEXT);else if(!replay&&"recovered".equals(gap.optString("outcome")))announce("Messwerte wieder aktuell");
    }
    /** #297: one start/stop for the whole drive, then no interaction needed; component, reason, time left, last changes and the trigger readings with their age are shown (replay: the recorded set changes, read only). */
    private void smartCard(){
        boolean active=smartActive(state),replay=state.optString("mode","live").equals("replay");
        LinearLayout c=card();note(c,"SMART-ANALYSE"+(replay?" · REPLAY":""),ACCENT);
        smartSummary=text("",14,active?ACCENT:MUTED);c.addView(smartSummary);
        if(!replay){
            PendingActions.Spec spec=active?SMART_STOP:SMART_START;boolean pend=service()!=null&&service().pending.isPending(spec.key);
            String blocker=active||pend?null:ObdService.smartBlocker(state);
            actionButton(c,spec,"",active?"Smart-Analyse beenden":"Smart-Analyse starten",active||blocker==null,()->perform(spec,"",()->{if(active)service().stopSmart();else service().startSmart();}));
            if(blocker!=null)note(c,blocker,MUTED);
            smallNote(c,active?"Die Messwerte werden automatisch gewählt; die Auswahl ist gesperrt, bis du die Smart-Analyse beendest. Es ist keine Bedienung während der Fahrt nötig.":"Einmal starten: plant die Messwerte automatisch nach dem Fahrzustand (Kühlung, DPF, Turbo, Rail, AGR) und deckt über mehrere Fahrten alle lesbaren Messwerte ab. Nur Lesen, keine Bedienung während der Fahrt nötig.",MUTED);
        }
        smartChanges=text("",12,MUTED);smartChanges.setPadding(0,dp(4),0,dp(4));c.addView(smartChanges);
        smartSessions=text("",13,TEXT);smartSessions.setPadding(0,dp(4),0,dp(4));c.addView(smartSessions);
        updateSmartStatus();
    }
    private String smartStructureKey(){JSONObject smart=state.optJSONObject("smart");boolean replay=state.optString("mode","live").equals("replay");return smartActive(state)+"|"+replay+"|"+(smart!=null&&smart.optBoolean("replay"))+"|"+(replay||smartActive(state)?"":ObdService.smartBlocker(state));}
    /** Label of a component preset id; "" for none, the id itself when unknown. */
    public static String componentLabel(String id){
        if(id.isEmpty())return "";
        JSONArray all=ComponentPresets.list();for(int i=0;i<all.length();i++){JSONObject preset=all.optJSONObject(i);if(preset!=null&&id.equals(preset.optString("id"))&&!preset.optString("label").isEmpty())return preset.optString("label");}
        return id;
    }
    private static String ageText(long ms){return ms<10000?String.format(java.util.Locale.GERMANY,"%.1f s",ms/1000.0):ms<120000?(ms/1000)+" s":(ms/60000)+" min";}
    /** German name of a planner goal context id (REQ-039.2). The baseline is a technical baseline, never a diagnosis. */
    public static String goalLabel(String id){
        switch(id){
            case "cooling.warm_up":return "Kühlung · Warmlauf";case "cooling.warm_driving":return "Kühlung · warme Fahrt";case "dpf.warm_up":return "DPF · Warmlauf";case "dpf.warm_driving":return "DPF · warme Fahrt";
            case "dpf.raw_request":return REGEN_REQUEST_LABEL;case "turbo":return "Turbo · hohe Last";case "rail.warm_up":return "Rail · Warmlauf";case "rail":return "Rail · warmer Leerlauf";
            case "egr":return "AGR · gleichmäßige Teillast";case "baseline":return "Technische Basisabdeckung";default:return id;
        }
    }
    /** German wording of a planner reason or stop token; unknown tokens are shown as they are. */
    public static String smartReason(String token){
        switch(token){
            case "no_reading":return "kein Messwert";case "stale":return "Messwert veraltet";case "gap":return "Messlücke";case "unsupported":return "vom Fahrzeug nicht unterstützt";
            case "rejected":return "Steuergerät lehnt ab";case "empty":return "leere Antwort";case "unanswered":return "keine Antwort";case "read_error":return "Lesefehler";
            case "session_restricted":return "braucht die erweiterte Sitzung";case "implausible":return "unplausibler Wert";case "transitional":return "Übergangswert, nicht gezählt";case "non_finite":return "ungültiger Wert";
            case "condition_ended":return "Bedingung beendet";case "warm_not_yet_reached":return "Warm noch nicht erreicht";case "rearming":return "wartet auf erneute Bereitschaft";
            case "higher_priority":return "Vorrang eines anderen Ziels";case "no_signals_in_catalog":return "keine Messwerte im Katalog";case "all_signals_unavailable":return "alle Messwerte nicht verfügbar";
            case "condition_input_unavailable":return "Eingangswert der Bedingung nicht verfügbar";case "user_stop":case "user":return "vom Nutzer gestoppt";
            case "disconnect":return "Verbindung getrennt";case "recording_lost":return "Aufzeichnung verloren";case "error":return "Fehler";case "conflicting_work":return "anderer Auftrag gestartet";
            default:return token;
        }
    }
    /** A signal key as the user knows it: short name, else catalog title, else the key. */
    private static String signalLabel(String key,JSONArray catalog){
        String label=semanticLabel(key,catalog);if(!label.equals(key))return label;
        for(int i=0;catalog!=null&&i<catalog.length();i++){JSONObject s=catalog.optJSONObject(i);if(s!=null&&key.equals(s.optString("semantic"))&&!s.optString("title").isEmpty())return s.optString("title");}
        return key;
    }
    /** Why a named recording of the selection is not offered while smart analysis drives the selection (it records on its own), or null. */
    public static String smartRecordingBlocker(JSONObject state){return smartActive(state)&&!state.optString("mode","live").equals("replay")?"Während der Smart-Analyse nicht verfügbar: Sie zeichnet selbst auf, eine Aufzeichnung der Auswahl würde die vom Planer gewählten Messwerte nicht festhalten.":null;}
    /** What a goal in progress is doing, including its remaining times (REQ-039.21). */
    private static String goalPhaseText(JSONObject goal){
        String id=goal.optString("goal");
        switch(goal.optString("phase")){
            case "interrupted":{String by=goal.optString("by");return "pausiert"+(by.isEmpty()?"":" · Vorrang: "+goalLabel(by));}
            case "awaiting_retry":return "wartet auf neuen Versuch einzelner Messwerte";
            case "complete":return "alle lesbaren Messwerte erfasst";
            default:{
                if(id.equals("baseline"))return "wird gemessen";
                long missing=goal.has("contiguous_missing_ms")&&!goal.isNull("contiguous_missing_ms")?goal.optLong("contiguous_missing_ms",-1):-1;
                if(id.equals("egr")&&missing>0)return "wird gemessen · noch "+ageText(missing)+" bis 30 s zusammenhängend";
                return "wird gemessen · bis die Bedingung endet";
            }
        }
    }
    /** The smart card's headline: goals in progress with reason and remaining time, goals that wait or cannot be reached, skipped signals and, after a stop, why it ended. */
    public static String smartSummaryText(JSONObject state){
        JSONObject smart=state.optJSONObject("smart");boolean replay=state.optString("mode","live").equals("replay"),active=smartActive(state);
        JSONArray goals=smart==null?null:smart.optJSONArray("goals"),skipped=smart==null?null:smart.optJSONArray("skipped"),catalog=state.optJSONArray("signals"),changes=smart==null?null:smart.optJSONArray("changes");
        boolean recorded=replay&&smart!=null&&smart.optBoolean("replay")&&((changes!=null&&changes.length()>0)||(goals!=null&&goals.length()>0)||(skipped!=null&&skipped.length()>0)||!smart.optString("reason").isEmpty());
        StringBuilder s=new StringBuilder();
        if(active){
            s.append("Aktiv · ").append(smart.optInt("selected_count")).append(" Messwerte gewählt");
            if(!smart.optString("recording").isEmpty())s.append("\n● Planänderungen werden aufgezeichnet");
        }else if(recorded){
            s.append("Aus der Aufnahme");
            if(!smart.optString("reason").isEmpty())s.append(" · beendet: ").append(smartReason(smart.optString("reason")));
        }else{
            s.append(replay?(state.optBoolean("replayLegacySmart")?"Ältere Smart-Analyse in dieser Aufnahme nicht angezeigt":"In dieser Aufnahme wurde keine Smart-Analyse mitgeschnitten."):"Nicht aktiv");
            if(!replay&&smart!=null&&!smart.optString("reason").isEmpty())s.append("\nZuletzt beendet: ").append(smart.optString("reason"));
            return s.toString();
        }
        if(replay&&state.optBoolean("replayLegacySmart"))s.append("\nÄltere Smart-Analyse in dieser Aufnahme nicht angezeigt");
        boolean warmWaiting=false;StringBuilder gone=new StringBuilder(),unknown=new StringBuilder();
        for(int i=0;goals!=null&&i<goals.length();i++){
            JSONObject goal=goals.optJSONObject(i);if(goal==null)continue;String label=goalLabel(goal.optString("goal")),reason=smartReason(goal.optString("reason"));
            switch(goal.optString("phase")){
                case "serving":case "interrupted":case "awaiting_retry":case "complete":s.append("\n• ").append(label).append(": ").append(goalPhaseText(goal));break;
                case "not_reachable":if(gone.length()>0)gone.append(", ");gone.append(label).append(" (").append(reason).append(")");break;
                case "condition_unknown":if(unknown.length()>0)unknown.append(", ");unknown.append(label).append(" (").append(reason).append(")");break;
                default:break;
            }
            if(goal.has("hold_remaining_ms")&&!goal.isNull("hold_remaining_ms"))s.append("\n• ").append(label).append(": Nachlauf noch ").append(ageText(goal.optLong("hold_remaining_ms")));
            if(goal.has("rearm_remaining_ms")&&!goal.isNull("rearm_remaining_ms"))s.append("\n• ").append(label).append(": erneute Bereitschaft benötigt noch ").append(ageText(goal.optLong("rearm_remaining_ms"))).append(" frische Zeit ohne Bedingung");
            if("not_yet_reached".equals(goal.optString("warm")))warmWaiting=true;
        }
        if(warmWaiting)s.append("\nWarm noch nicht erreicht · technische Grenze 80 °C Kühlmitteltemperatur, keine Aussage über den Zustand");
        if(unknown.length()>0)s.append("\nBedingung unbekannt, kein Messwert zählt dafür: ").append(unknown);
        if(gone.length()>0)s.append("\nIn dieser Fahrt nicht erreichbar: ").append(gone);
        if(skipped!=null&&skipped.length()>0){
            s.append("\nÜbersprungen: ").append(skipped.length()).append(" Messwerte");
            for(int i=0;i<skipped.length()&&i<3;i++){JSONObject skip=skipped.optJSONObject(i);if(skip==null)continue;
                s.append("\n• ").append(signalLabel(skip.optString("signal"),catalog)).append(" · ").append(smartReason(skip.optString("reason")));
                long retry=skip.has("retry_at_mono")?skip.optLong("retry_at_mono")-android.os.SystemClock.elapsedRealtime():-1;
                if(retry>0)s.append(" · neuer Versuch in ").append(ageText(retry));}
        }
        if(smart!=null&&smart.optInt("session_targets")>0){JSONObject sessions=state.optJSONObject("smartSession");s.append("\n").append(smart.optInt("session_targets")).append(" Messwerte brauchen die erweiterte Sitzung · ").append(sessions!=null&&sessions.optBoolean("running")&&!replay?"Smart fordert sie erst nach dem ersten Durchlauf der Standard-Messwerte an":"hier nicht verwendet");}
        return s.toString();
    }
    /** The latest plan changes: time, goal, what happened and why. */
    public static String smartChangesText(JSONObject smart){
        JSONArray changes=smart==null?null:smart.optJSONArray("changes");StringBuilder h=new StringBuilder();int shown=0;
        for(int i=changes==null?-1:changes.length()-1;i>=0&&shown<5;i--){JSONObject change=changes.optJSONObject(i);if(change==null)continue;shown++;
            Object at=change.opt("at");String when=at instanceof Number&&((Number)at).longValue()>0?new java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.GERMANY).format(new java.util.Date(((Number)at).longValue())):"";
            String goal=change.optString("goal"),reason=change.optString("reason"),by=change.optString("by");
            String what;switch(change.optString("kind")){
                case "started":what="gestartet";break;case "interrupted":what="unterbrochen"+(by.isEmpty()?"":" · Vorrang: "+goalLabel(by));break;case "resumed":what="fortgesetzt";break;
                case "completed":what="abgeschlossen";break;case "expired":what="beendet";break;case "not_reachable":what="in dieser Fahrt nicht erreichbar";break;
                case "stopped":what="gestoppt";break;default:what=change.optString("kind");}
            if(h.length()==0)h.append("LETZTE PLANÄNDERUNGEN");
            h.append("\n• ").append(when.isEmpty()?"":when+" · ").append(goal.isEmpty()?"Smart-Analyse":goalLabel(goal)).append(" · ").append(what);
            if(!reason.isEmpty())h.append("\n   ").append(smartReason(reason));}
        return h.toString();
    }
    private void updateSmartStatus(){
        if(smartSummary==null)return;
        JSONObject smart=state.optJSONObject("smart");boolean replay=state.optString("mode","live").equals("replay"),active=smartActive(state);
        smartSummary.setText(smartSummaryText(state));smartSummary.setTextColor(active&&!replay?ACCENT:MUTED);
        String changes=smartChangesText(smart);
        smartChanges.setText(changes);smartChanges.setVisibility(changes.isEmpty()?View.GONE:View.VISIBLE);
        if(smartSessions!=null){String sessions=smartSessionText(state);smartSessions.setText(sessions);smartSessions.setVisibility(sessions.isEmpty()?View.GONE:View.VISIBLE);}
    }
    /** The number of extended sessions the app assumes for Smart right now (live only; never from a recording). */
    static int smartSessionsAssumed(JSONObject state){JSONObject view=state.optJSONObject("smartSession");return view!=null&&view.optBoolean("running")&&!view.optBoolean("replay")&&!state.optString("mode","live").equals("replay")?view.optInt("count"):0;}
    static String sessionReason(String token){
        switch(token){case "user":return "vom Nutzer gestoppt";case "disconnect":return "Verbindung getrennt";case "error":return "Fehler, keine weitere Anforderung";case "conflicting_work":return "anderer Auftrag gestartet";
            case "transport_uncertain":return "Adapterzustand unklar, Verbindung wird neu aufgebaut";case "recording_lost":return "Aufzeichnung verloren";case "run_ended":return "Smart-Analyse beendet";default:return token;}
    }
    /** REQ-040.10: one line per ECU. Observed (what a response showed) and assumed (the app's decision) are separate statements; nothing here claims a state that was not observed, a diagnosis, a repair or a regeneration. */
    public static String smartSessionText(JSONObject state){
        JSONObject view=state.optJSONObject("smartSession");if(view==null||view.length()==0)return "";
        boolean replay=view.optBoolean("replay"),running=view.optBoolean("running");JSONArray lines=view.optJSONArray("lines");String reason=view.optString("reason"),refusal=view.optString("refusal");
        if(!refusal.isEmpty())return "Erweiterte Sitzungen: nicht angefordert · "+refusal;
        StringBuilder s=new StringBuilder(replay?"Erweiterte Sitzungen laut Aufnahme":"Erweiterte Sitzungen (Smart)");
        if(running)s.append(" · ").append(view.optInt("count")).append(" von der App angenommen");
        else s.append(" · beendet").append(reason.isEmpty()?"":": "+sessionReason(reason));
        if(lines==null||lines.length()==0)s.append("\n• noch keine Sitzung angefordert");
        for(int i=0;lines!=null&&i<lines.length();i++){JSONObject line=lines.optJSONObject(i);if(line!=null)s.append("\n").append(sessionLine(line,replay));}
        if(replay&&(view.optInt("decoded")>0||view.optInt("undecoded")>0))s.append("\nOffline neu dekodiert: ").append(view.optInt("decoded")).append(" Messwerte mit Wert, ").append(view.optInt("undecoded")).append(" ohne Wert");
        s.append("\nBeobachtet = Antwort des Steuergeräts; angenommen = Annahme der App. Beides ist die Sicht der App und vom Steuergerät nicht bestätigt.");
        return s.toString();
    }
    private static String sessionLine(JSONObject line,boolean replay){
        String observed=line.optString("observed","never"),assumed=line.optString("assumed","default"),standing=line.optString("standing");
        StringBuilder s=new StringBuilder("• Steuergerät ").append(line.optString("request")).append("→").append(line.optString("responder")).append(" · beobachtet: ");
        switch(observed){case "default":s.append("Standard-Sitzung");break;case "extended":s.append("erweiterte Sitzung");break;case "not_extended":s.append("Antwort wie außerhalb der Sitzung");break;
            case "refused":s.append(String.format(java.util.Locale.ROOT,"abgelehnt (NRC 0x%02X)",line.optInt("nrc")));break;default:s.append("noch nichts");}
        if(!replay&&!observed.equals("never")&&line.has("observed_age_ms"))s.append(" (vor ").append(ageText(line.optLong("observed_age_ms"))).append(")");
        s.append(" · App nimmt an: ");
        switch(assumed){case "extended":s.append("erweitert");break;case "unconfirmed":s.append("unbestätigt · unsicher");break;default:s.append("Standard-Sitzung");}
        if("return_unconfirmed".equals(line.optString("isolation")))s.append(" · isoliert: Rückkehr zur Standard-Sitzung nicht bestätigt, keine Messung");
        if(line.has("refused_code")||"refused".equals(standing))s.append(String.format(java.util.Locale.ROOT," · in diesem Lauf abgelehnt (NRC 0x%02X), keine weitere Anforderung",line.optInt("refused_code",line.optInt("nrc"))));
        else if("retry".equals(standing))s.append(" · neuer Versuch in ").append(ageText(line.optLong("wait_ms")));
        else if("cool_down".equals(standing))s.append(" · Pause, neuer Versuch in ").append(ageText(line.optLong("wait_ms")));
        if(line.optBoolean("capacity_limited"))s.append(" · wartet: höchstens 3 Sitzungen gleichzeitig");
        if(line.optBoolean("closing"))s.append(" · wird zurückgesetzt");
        if(line.has("close_confirmed"))s.append(line.optBoolean("close_confirmed")?" · Rückkehr zur Standard-Sitzung bestätigt":" · Rückkehr nicht bestätigt");
        return s.toString();
    }
    /** Announces a change of the goals in progress once; nothing else is announced, so a driving user is not interrupted. */
    private void announceSmartSet(){
        JSONObject smart=state.optJSONObject("smart");JSONArray goals=smartActive(state)&&smart!=null?smart.optJSONArray("goals"):null;StringBuilder now=new StringBuilder(),labels=new StringBuilder();
        for(int i=0;goals!=null&&i<goals.length();i++){JSONObject goal=goals.optJSONObject(i);if(goal==null||goal.optString("goal").equals("baseline"))continue;String phase=goal.optString("phase");
            if(phase.equals("serving")||phase.equals("interrupted")||phase.equals("awaiting_retry")||phase.equals("complete")){now.append(goal.optString("goal")).append(',');if(labels.length()>0)labels.append(", ");labels.append(goalLabel(goal.optString("goal")));}}
        String set=now.toString();
        if(set.equals(lastSmartSet))return;String previous=lastSmartSet;lastSmartSet=set;
        if(set.isEmpty()&&previous.isEmpty())return;announce(set.isEmpty()?(smartActive(state)?"Smart-Analyse: nur Grundabdeckung":"Smart-Analyse beendet"):"Smart-Analyse zeigt "+labels);
    }
    private static int count(JSONObject o,String key){Object v=o.opt(key);return v instanceof JSONArray?((JSONArray)v).length():o.optInt(key);}
    private static String componentReason(String status){
        switch(status){case "missing":return "im Fahrzeug nicht vorhanden";case "unsupported":return "vom Fahrzeug nicht unterstützt";case "no_ecu":return "kein passendes Steuergerät erkannt";case "ambiguous":return "mehrdeutig (mehrere Steuergeräte), nicht geraten";case "rejected":return "Steuergerät lehnt die Abfrage ab";case "not_answered":return "Steuergerät antwortet nicht";case "session_excluded":return "braucht die erweiterte Sitzung, nicht angefordert";case "pending_uds":return "wartet auf die erweiterte UDS-Sitzung";case "uds_unavailable":return "erweiterte Sitzung nicht verfügbar";case "uds_ended":return "erweiterte Sitzung beendet";default:return status;}
    }
    /** Every entry of an applied component preset that is not selected, as "label · reason[ · detail]"; nothing is summarised into a count. */
    public static java.util.List<String> componentUnavailableLines(JSONObject component,JSONArray catalog){
        ArrayList<String> lines=new ArrayList<>();if(component==null)return lines;
        JSONArray entries=component.optJSONArray("entries"),gone=component.optJSONArray("unavailable");JSONObject reasons=component.optJSONObject("reasons");
        LinkedHashMap<String,String[]> rows=new LinkedHashMap<>();
        for(int i=0;entries!=null&&i<entries.length();i++){JSONObject entry=entries.optJSONObject(i);if(entry==null||entry.optString("status").equals("selected"))continue;rows.put(entry.optString("semantic"),new String[]{entry.optString("status"),entry.optString("detail")});}
        for(int i=0;gone!=null&&i<gone.length();i++)if(!rows.containsKey(gone.optString(i)))rows.put(gone.optString(i),new String[]{"missing",""});
        for(Map.Entry<String,String[]> row:rows.entrySet()){String status=reasons==null||reasons.optString(row.getKey()).isEmpty()?row.getValue()[0]:reasons.optString(row.getKey()),detail=row.getValue()[1];
            lines.add(semanticLabel(row.getKey(),catalog)+" · "+componentReason(status)+(detail.isEmpty()?"":" · "+detail));}
        return lines;
    }
    /** The raw DPF regeneration request is a request status, never a confirmed regeneration; the exact label the UI shows. */
    static final String REGEN_REQUEST_LABEL="Regenerationsanforderung (Rohwert)";
    /**
     * Display name of a semantic: the exact raw-DPF label, else the app's short name, else the catalog title when exactly one catalog signal
     * has this semantic and nobody else shares the title, else the full semantic id. Never a truncated title, so labels stay distinct.
     */
    public static String semanticLabel(String semantic,JSONArray catalog){
        if(semantic.equals("dpf.field_regeneration_request_status"))return REGEN_REQUEST_LABEL;
        String mapped=SignalNames.shortName(semantic,"\u0000");if(!mapped.equals("\u0000"))return mapped;
        String title="";int matches=0,sameTitle=0;
        for(int i=0;catalog!=null&&i<catalog.length();i++){JSONObject s=catalog.optJSONObject(i);if(s==null)continue;if(semantic.equals(s.optString("meaning",s.optString("semantic")))){matches++;title=s.optString("title");}}
        for(int i=0;catalog!=null&&!title.isEmpty()&&i<catalog.length();i++){JSONObject s=catalog.optJSONObject(i);if(s!=null&&title.equals(s.optString("title")))sameTitle++;}
        return matches==1&&!title.isEmpty()&&sameTitle==1?title:semantic;
    }
    /** #291: the applied component preset: counts, extended-session state and every semantic with its status; unavailable ones first, each with its reason. */
    private void componentCard(){
        boolean applying=false;JSONArray presetList=ComponentPresets.list();for(int i=0;service()!=null&&i<presetList.length();i++)applying|=service().pending.isPending(COMPONENT_APPLY.key+":"+presetList.optJSONObject(i).optString("id"));
        JSONObject component=state.optJSONObject("component");
        if(applying){LinearLayout wait=card();ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleSmall);bar.setIndeterminate(true);bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);LinearLayout r=row();r.addView(bar,new LinearLayout.LayoutParams(dp(28),dp(28)));TextView t=text(COMPONENT_APPLY.pending,14,ACCENT);t.setPadding(dp(10),0,0,0);r.addView(t);wait.addView(r);}
        if(component==null||component.optString("id").isEmpty())return;
        String label=component.optString("label");if(label.isEmpty())label=componentLabel(component.optString("id"));
        LinearLayout c=card();note(c,"KOMPONENTE · "+label,ACCENT);
        if(component.optBoolean("replay"))note(c,"Aus der Aufnahme · keine Fahrzeugabfrage",MUTED);
        note(c,count(component,"available")+" von "+count(component,"total")+" Messwerten verfügbar · "+count(component,"selected")+" ausgewählt",TEXT);
        JSONObject uds=component.optJSONObject("uds");
        if(uds!=null){String error=uds.optString("error");note(c,uds.optBoolean("active")?"UDS erweiterte Sitzung: aktiv":uds.optBoolean("requested")?"UDS erweiterte Sitzung: "+(error.isEmpty()?"angefordert, noch nicht aktiv":"nicht aktiv · "+error):"UDS erweiterte Sitzung: nicht angefordert · Standard-Sitzung",uds.optBoolean("requested")&&!uds.optBoolean("active")?0xffffca75:MUTED);}
        JSONArray entries=component.optJSONArray("entries");
        if(entries==null)entries=new JSONArray();
        boolean header=false;
        for(String line:componentUnavailableLines(component,array("signals"))){if(!header){note(c,"NICHT VERFÜGBAR",0xffffca75);header=true;}note(c,line,0xffffca75);}
        header=false;
        for(int i=0;i<entries.length();i++){JSONObject entry=entries.optJSONObject(i);if(entry==null||!entry.optString("status").equals("selected"))continue;
            if(!header){note(c,"AUSGEWÄHLT",TEXT);header=true;}
            Object session=entry.opt("session");smallNote(c,semanticLabel(entry.optString("semantic"),array("signals"))+(Boolean.TRUE.equals(session)?" · erweiterte Sitzung":"")+(entry.optString("detail").isEmpty()?"":" · "+entry.optString("detail")),MUTED);}
    }
    private void diagnose(){
        title("Diagnose");
        JSONObject result=state.optJSONObject("jobResult");
        boolean failed=result!=null&&result.length()>0&&!result.optBoolean("ok",true)&&!result.optString("error").isEmpty();
        if(failed)jobFailureCard(result); // the last error stays above everything, never inside the collapsed checks
        String blocked=jobBlocker(),lastFailed=failed?result.optString("action"):"";
        LinearLayout c=card();note(c,"FEHLERCODES",ACCENT);
        primary(job(c,"Fehlercodes lesen","dtc.scan"));
        if(blocked!=null)smallNote(c,blocked,MUTED);
        JSONObject dtcs=state.optJSONObject("diagnostics");boolean dtcsShown=dtcs!=null&&dtcs.length()>0;
        if(!dtcsShown)smallNote(c,lastFailed.equals("dtc.scan")?"Beim letzten Versuch nicht gelesen · keine aktuellen Fehlercodes bekannt":"Noch nicht gelesen · liest gespeicherte und anstehende Codes je Steuergerät, löscht nichts",MUTED);
        if(dtcsShown)showDtcs(dtcs);
        LinearLayout v=card();note(v,"FAHRZEUG UND STEUERGERÄTE",ACCENT);
        primary(job(v,"Fahrzeug und Steuergeräte erfassen","inventory"));
        JSONObject vehicle=state.optJSONObject("vehicle");boolean inventoryShown=vehicle!=null&&vehicle.length()>0;
        if(!inventoryShown)smallNote(v,lastFailed.equals("inventory")?"Beim letzten Versuch nicht erfasst":"Noch nicht erfasst · liest FIN und antwortende Steuergeräte",MUTED);
        if(inventoryShown)showInventory(vehicle);
        boolean liveReady="live".equals(state.optString("mode"))&&"ready".equals(state.optString("phase")),lastLive=agentFinished()&&AgentRun.current().live();
        if(agentRunning()||liveReady||lastLive){
            LinearLayout assistant=card();note(assistant,"LIVE-DIAGNOSE MIT CHATGPT",ACCENT);
            smallNote(assistant,agentRunning()?"Eine ChatGPT-Diagnose läuft im Hintergrund weiter.":"Startet sofort, auch während der Fahrt, im eigenen Fenster. Liest vorhandene Signale und Fehlercodes, ändert nichts; die gelesenen Fakten gehen an ChatGPT. Das Fenster darfst du verlassen, die Diagnose läuft weiter.",MUTED);
            if(agentRunning()||liveReady)addButton(assistant,agentRunning()?"Laufende Diagnose öffnen":"Live-Diagnose starten",()->act(this::openLiveDiagnosis));
            if(lastLive)addButton(assistant,"Letzte Diagnose ansehen",this::openAgentWindow);
        }
        boolean extended=udsActive(state);
        if(extended)udsSessionCard(); // the way back to the standard session stays reachable without opening the checks
        Button more=addButton(body,moreChecks?"Weitere Prüfungen ausblenden":"Weitere Prüfungen anzeigen",()->{moreChecks=!moreChecks;structure="";refresh();});
        more.setTag("more-checks");
        if(!moreChecks){smallNote(body,"Steuergeräteerkennung, Verfügbarkeit, Knowledge-Prüfung, Adapter-Leistung"+(extended?"":", erweiterte Sitzung"),MUTED);return;}
        ecuDiscoveryCard();availabilityCard();knowledgeLearningCard();throughputCard();
        if(!extended)udsSessionCard();
    }
    /** Why no diagnostic job can start now, or null. */
    private String jobBlocker(){String mode=state.optString("mode","live");if(mode.equals("replay"))return "In der Wiedergabe wird nichts an ein Fahrzeug gesendet";if(state.optBoolean("busy"))return "Ein Auftrag läuft";if(!canRun())return "Erst einen Adapter verbinden oder die Demo starten";return null;}
    /** A failed job: what was not determined, whether an earlier result still applies, and the recording that holds its traffic only when one exists. */
    private void jobFailureCard(JSONObject result){
        String action=result.optString("action");
        LinearLayout c=card();note(c,jobFailureTitle(action),0xffffa79c);note(c,result.optString("error"),TEXT);
        smallNote(c,jobFailureScope(action),MUTED);
        String file=failureRecordingNote(result,state);if(!file.isEmpty())smallNote(c,file,MUTED);
    }
    /** Points to the offline evaluation only when the recording that holds the failed job's traffic actually exists; "" otherwise. */
    public static String failureRecordingNote(JSONObject result,JSONObject state){
        String file=result.optString("recording");if(file.isEmpty())return "";
        boolean exists=file.equals(state.optString("recording"))||file.equals(state.optString("autoRecording"));
        JSONArray r=state.optJSONArray("records");for(int i=0;!exists&&r!=null&&i<r.length();i++){JSONObject o=r.optJSONObject(i);exists=o!=null&&file.equals(o.optString("name"));}
        return exists?"Anfragen und Antworten stehen in der Aufnahme „"+file+"“ zur Offline-Auswertung.":"";
    }
    public static String jobFailureTitle(String action){
        switch(action){case "dtc.scan":return "FEHLERCODES NICHT GELESEN";case "inventory":return "FAHRZEUG NICHT ERFASST";case "ecu.discover":return "STEUERGERÄTE NICHT ERKANNT";case ObdService.AVAILABILITY:return "VERFÜGBARKEIT NICHT GEPRÜFT";case "knowledge.learn":return "KNOWLEDGE-PRÜFUNG NICHT ABGESCHLOSSEN";case ObdService.THROUGHPUT:return "ADAPTER-LEISTUNG NICHT GEMESSEN";case "uds.enable":return "ERWEITERTE SITZUNG NICHT AKTIVIERT";case "uds.disable":return "STANDARD-SITZUNG NICHT BESTÄTIGT";default:return action.startsWith("read:")?"MESSWERT NICHT GELESEN":"AUFTRAG NICHT ABGESCHLOSSEN";}
    }
    /** Fault codes and inventory are replaced by each run, so a failure leaves none shown as current; the other checks keep their last successful result. */
    public static String jobFailureScope(String action){
        switch(action){case "dtc.scan":case "inventory":return "Es wurde kein neues Ergebnis ermittelt. Ein früheres Ergebnis wird nicht als aktuell angezeigt.";
            case "ecu.discover":case ObdService.AVAILABILITY:case "knowledge.learn":case ObdService.THROUGHPUT:return "Es wurde kein neues Ergebnis ermittelt. Ein zuvor erfolgreich ermitteltes Ergebnis bleibt unverändert und gilt weiter.";
            default:return "Es wurde kein neues Ergebnis ermittelt.";}
    }
    /** REQ-022.1/.6: the button (live and ready only, otherwise the reason) and the summary of the last or replayed measurement. */
    private void throughputCard(){
        LinearLayout c=card();note(c,"ADAPTER-LEISTUNG",ACCENT);
        PendingActions.Spec spec=jobSpec("Adapter-Leistung messen");String suffix=":"+ObdService.THROUGHPUT;
        boolean pend=service()!=null&&service().pending.isPending(spec.key+suffix);String blocked=pend?null:ObdService.throughputBlocker(state);
        actionButton(c,spec,suffix,"Adapter-Leistung messen",blocked==null,()->perform(spec,suffix,()->service().runJob(ObdService.THROUGHPUT)));
        if(blocked!=null)note(c,blocked,MUTED);
        smallNote(c,"Liest bis zu 6 Messwerte je 10-mal einzeln und dann 2, 3 und 6 Werte in einer Anfrage (nur Lesen, höchstens 60 s). Alle Antworten werden in einer eigenen Aufnahme gespeichert.",MUTED);
        JSONObject t=state.optJSONObject("throughput");if(t==null||t.length()==0)return;
        showThroughput(c,t);
    }
    private void showThroughput(LinearLayout c,JSONObject t){
        JSONObject overall=t.optJSONObject("phase1")==null?new JSONObject():t.optJSONObject("phase1").optJSONObject("overall");if(overall==null)overall=new JSONObject();
        int reads=overall.optInt("n");
        String rate=overall.isNull("reads_per_s")?(reads>0?"Leserate nicht messbar":"—"):MeasurementFormat.formatMeasurement(overall.optDouble("reads_per_s"),"Lesungen/s");
        note(c,"Gesamt: "+rate+" · Median "+ms(overall,"median_ms")+" · P90 "+ms(overall,"p90_ms")+" ("+reads+" Lesungen)",TEXT);
        JSONArray pids=t.optJSONObject("phase1")==null?null:t.optJSONObject("phase1").optJSONArray("pids");
        for(int i=0;pids!=null&&i<pids.length();i++){JSONObject p=pids.optJSONObject(i);if(p==null)continue;
            smallNote(c,SignalNames.shortName(p.optString("semantic"),p.optString("semantic"))+" · Median "+ms(p,"median_ms")+" · P90 "+ms(p,"p90_ms")+(p.optInt("errors")>0?" · "+p.optInt("errors")+" Fehler":""),MUTED);}
        JSONArray multi=t.optJSONArray("phase2");
        for(int i=0;multi!=null&&i<multi.length();i++){JSONObject r=multi.optJSONObject(i);if(r==null)continue;
            String outcome=r.optString("outcome");StringBuilder text=new StringBuilder(r.optJSONArray("pids").length()+" Werte: "+(outcome.equals("full")?"vollständig":outcome.equals("partial")?"teilweise":"abgelehnt")+", "+ms(r,"elapsed_ms"));
            JSONArray values=r.optJSONArray("values");StringBuilder missing=new StringBuilder();
            for(int j=0;outcome.equals("partial")&&values!=null&&j<values.length();j++){JSONObject v=values.optJSONObject(j);if(v!=null&&!v.optString("status").equals("ok")){if(missing.length()>0)missing.append(", ");missing.append(SignalNames.shortName(v.optString("semantic"),v.optString("semantic")));}}
            if(missing.length()>0)text.append(" · ohne Antwort: ").append(missing);
            note(c,text.toString(),outcome.equals("full")?TEXT:0xffffca75);}
        if(!t.isNull("phase2_note")&&!t.optString("phase2_note").isEmpty())note(c,"Mehrfachanfrage nicht möglich: weniger als 2 unterstützte Messwerte",MUTED);
        if(t.optBoolean("truncated"))note(c,"Nach 60 s beendet, Messung unvollständig",0xffffca75);
        if(t.optBoolean("replay"))smallNote(c,"Aus gespeicherter Aufnahme neu berechnet",MUTED);
    }
    private static String ms(JSONObject o,String key){return o.isNull(key)||!o.has(key)?"—":MeasurementFormat.formatMeasurement(o.optDouble(key),"ms");}
    /** Canonical identification is opaque: show bytes and label printable text as a preview. */
    public static String identityValue(JSONObject item){
        if(item.isNull("value"))return "";
        JSONArray bytes=item.optJSONArray("value");if(bytes==null)return item.optString("value","");
        StringBuilder hex=new StringBuilder(),ascii=new StringBuilder();boolean printable=bytes.length()>0;
        for(int i=0;i<bytes.length();i++){int value=bytes.optInt(i,-1);if(value<0||value>255)return "Ungültige Identifikationsbytes";if(i>0)hex.append(' ');hex.append(String.format(java.util.Locale.ROOT,"%02X",value));if(value<32||value>126)printable=false;ascii.append((char)value);}
        return printable?"ASCII: "+ascii+" · Bytes: "+hex:"Bytes: "+hex;
    }
    private void showInventory(JSONObject vehicle){
        LinearLayout c=card();note(c,"FAHRZEUG · TEILABDECKUNG",ACCENT);note(c,"Funktionale OBD-Erkennung · kein vollständiges Herstellerverzeichnis",MUTED);
        String vin=vehicle.optString("vin","");String identityError=vehicle.optString("identity_error","");
        note(c,!vin.isEmpty()?"FIN: "+vin:!identityError.isEmpty()?"FIN nicht lesbar: "+identityError:"FIN noch nicht erfasst",vin.isEmpty()?MUTED:TEXT);
        JSONObject identity=vehicle.optJSONObject("vin_identity");
        if(identity!=null){
            String make=identity.optString("make_hint","");if(identity.isNull("make_hint"))make="";
            String manufacturer=identity.optString("manufacturer","");if(identity.isNull("manufacturer"))manufacturer="";
            if(identity.optString("status").equals("identified")){
                note(c,"Herstellerhinweis: "+(!make.isEmpty()?make:manufacturer)+" · WMI "+identity.optString("wmi"),TEXT);
                if(!manufacturer.isEmpty()&&!manufacturer.equals(make))note(c,manufacturer,MUTED);
            }else note(c,identity.optString("status").equals("invalid_vin")?"FIN-Format nicht auswertbar":"Hersteller in der lokalen WMI-Liste nicht eindeutig bestimmt",MUTED);
            note(c,"Modell und Motor nicht aus dem Herstellerpräfix bestimmt. Ein Diagnoseprofil wird dadurch nicht automatisch gewählt.",MUTED);
        }
        JSONArray responders=vehicle.optJSONArray("responders");
        if(responders==null||responders.length()==0)note(c,"Keine funktionalen Responder erfasst",MUTED);
        else{StringBuilder ids=new StringBuilder();for(int i=0;i<responders.length();i++){if(i>0)ids.append(", ");ids.append(responders.optString(i));}note(c,"Responder (Steuergeräte): "+ids,TEXT);}
        JSONArray signals=vehicle.optJSONArray("signals");if(signals!=null){int supported=0;for(int i=0;i<signals.length();i++)if("supported".equals(signals.optJSONObject(i).optString("status")))supported++;note(c,"Messwerte unterstützt: "+supported+" von "+signals.length(),MUTED);}
        if(vehicle.optBoolean("engine_target_validated"))note(c,"Motorsteuergerät gezielt geprüft",MUTED);
    }
    /** REQ-023.5: shows persisted present ECUs and not-observed targets separately. */
    /** REQ-030: measured availability of the Knowledge signals; the selector shows it per signal (#261). */
    private void availabilityCard(){
        LinearLayout c=card();note(c,"VERFÜGBARKEIT DER MESSWERTE",ACCENT);job(c,"Verfügbarkeit prüfen","knowledge.availability");
        JSONObject result=state.optJSONObject("availability"),record=selectedVehicle();if((result==null||result.length()==0)&&record!=null)result=record.optJSONObject("availability");
        JSONArray entries=result==null?null:result.optJSONArray("entries");
        if(entries==null||entries.length()==0){smallNote(c,"Fragt jeden Wert der erkannten Steuergeräte einmal lesend ab (ca. 25 s) · läuft automatisch bei neuen Fahrzeugen und beim Erfassen.",MUTED);return;}
        int answered=0,rejected=0,silent=0;for(int i=0;i<entries.length();i++){String status=entries.optJSONObject(i).optString("status");if(status.equals("answered"))answered++;else if(status.equals("rejected"))rejected++;else silent++;}
        note(c,answered+" antworten · "+rejected+" lehnen ab · "+silent+" ohne Antwort"+(result.optBoolean("truncated")||result.optBoolean("stopped")?" · unvollständig":""),TEXT);
    }
    private void ecuDiscoveryCard(){
        LinearLayout c=card();note(c,"STEUERGERÄTE ERKENNEN",ACCENT);job(c,"Steuergeräte aus Knowledge-Zielen erkennen","ecu.discover");
        JSONObject result=state.optJSONObject("ecuDiscovery"),record=selectedVehicle();if((result==null||result.length()==0)&&record!=null)result=record.optJSONObject("ecu_discovery");
        JSONArray targets=result==null?null:result.optJSONArray("targets");if(targets==null||targets.length()==0){smallNote(c,"Erkennt nur die für den Hersteller hinterlegten Ziele · nicht beobachtet bedeutet nicht abwesend.",MUTED);return;}
        boolean hasPresent=false,hasUnobserved=false,hasOther=false;for(int i=0;i<targets.length();i++){JSONObject target=targets.optJSONObject(i);if(target==null)continue;String status=target.optString("status");if("present".equals(status))hasPresent=true;else if("not_observed".equals(status))hasUnobserved=true;else hasOther=true;}
        if(hasPresent){note(c,"VORHANDEN",TEXT);for(int i=0;i<targets.length();i++){JSONObject target=targets.optJSONObject(i);if(target==null||!"present".equals(target.optString("status")))continue;
            String role=target.optString("role","Steuergerät"),request=signalField(target,"request_id"),response=signalField(target,"response_id"),route=!request.isEmpty()?" · Anfrage "+request+(response.isEmpty()?"":" · erwartete Antwort "+response):signalField(target,"address");if(route.isEmpty())route=signalField(target,"target");note(c,role+(route.isEmpty()?"":" · "+route),TEXT);
            JSONArray identity=target.optJSONArray("identity");if(identity==null)identity=target.optJSONArray("identification");
            if(identity!=null){for(int j=0;j<identity.length();j++){JSONObject item=identity.optJSONObject(j);if(item==null)continue;String semantic=signalField(item,"semantic");if(semantic.isEmpty())semantic=signalField(item,"name");if(semantic.isEmpty())semantic="Identifikation";String value=identityValue(item);String label=SignalNames.shortName(semantic,semantic);if(label.equals(semantic)&&semantic.contains("."))label=semantic.substring(semantic.lastIndexOf('.')+1).replace('_',' ');if(!value.isEmpty())smallNote(c,label+": "+value,MUTED);else if(!item.isNull("nrc"))smallNote(c,label+" · NRC "+item.optString("nrc"),MUTED);}}
            else{JSONObject fields=target.optJSONObject("identity");if(fields==null)fields=target.optJSONObject("identification");if(fields!=null){java.util.Iterator<String> keys=fields.keys();while(keys.hasNext()){String key=keys.next(),value=fields.optString(key);if(!value.isEmpty())smallNote(c,key.replace('_',' ')+": "+value,MUTED);}}}
        }}
        if(hasUnobserved){note(c,"NICHT BEOBACHTET",TEXT);for(int i=0;i<targets.length();i++){JSONObject target=targets.optJSONObject(i);if(target==null||!"not_observed".equals(target.optString("status")))continue;String role=target.optString("role","Steuergerät"),address=target.optString("address",target.optString("target"));smallNote(c,role+(address.isEmpty()?"":" · "+address)+" · nicht beobachtet",MUTED);}}
        if(hasOther){note(c,"WEITERE ERGEBNISSE",TEXT);for(int i=0;i<targets.length();i++){JSONObject target=targets.optJSONObject(i);if(target==null)continue;String status=target.optString("status");if(!status.isEmpty()&&!status.equals("present")&&!status.equals("not_observed"))smallNote(c,target.optString("role","Steuergerät")+" · "+status,MUTED);}}
    }
    /** REQ-026.2: keeps default-session learning outcomes and unconfirmed values visible. */
    private void knowledgeLearningCard(){
        LinearLayout c=card();note(c,"STANDARD-SITZUNG LERNEN",ACCENT);job(c,"Knowledge-Messwerte prüfen","knowledge.learn");
        JSONObject result=state.optJSONObject("knowledgeLearning"),record=selectedVehicle();if((result==null||result.length()==0)&&record!=null)result=record.optJSONObject("knowledge_learning");
        JSONArray rows=result==null?null:result.optJSONArray("results");if(rows==null||rows.length()==0){smallNote(c,"Prüft markierte Knowledge-Messwerte in der Standard-Sitzung · Werte bleiben unbestätigt.",MUTED);return;}
        for(int i=0;i<rows.length();i++){JSONObject item=rows.optJSONObject(i);if(item==null)continue;String semantic=item.optString("semantic",item.optString("name",item.optString("did","Messwert"))),status=item.optString("status");
            String label=SignalNames.shortName(semantic,semantic);String outcome=status.equals("answered")?"beantwortet · Wert unbestätigt":status.equals("rejected")?"abgelehnt":status.equals("not_answered")?"nicht beantwortet":status;
            String nrc=item.optString("nrc","");if(!nrc.isEmpty()&&status.equals("rejected"))outcome+=" · NRC "+nrc;
            String value=item.optString("value",item.optString("text",""));note(c,label+" · "+outcome,TEXT);if(!value.isEmpty())smallNote(c,"Wert: "+value,MUTED);
        }
    }
    /** REQ-027.1/.3: explicit, gated extended-session controls; disabling remains available during recording. */
    private void udsSessionCard(){
        LinearLayout c=card();note(c,"UDS · ERWEITERTE SITZUNG",ACCENT);boolean active=udsActive(state);
        udsRemaining=text("",14,active?ACCENT:MUTED);c.addView(udsRemaining);
        PendingActions.Spec spec=active?UDS_DISABLE:UDS_ENABLE;String action=active?"uds.disable":"uds.enable";
        boolean enabled=active?!state.optBoolean("busy"):udsEnableBlocker().isEmpty();
        actionButton(c,spec,"",active?"Standard-Sitzung wiederherstellen":"Erweiterte Sitzung aktivieren",enabled,()->perform(spec,"",()->service().runJob(action)));
        if(!active){String reason=udsEnableBlocker();if(!reason.isEmpty())smallNote(c,reason,MUTED);}
        smallNote(c,"Gewählte Standard-Messwerte (Modus 01) werden in der Sitzung weiter abgefragt, zusätzlich zu den Knowledge-Messwerten des identifizierten Steuergeräts · Rückkehr zur Standard-Sitzung nach dem Ausschalten und vor anderen Diagnoseaufträgen.",MUTED);
    }
    private void showDtcs(JSONObject dtcs){
        showDtcSection("GESPEICHERTE FEHLERCODES","Keine gespeicherten Fehlercodes",dtcs);
        JSONObject pending=dtcs.optJSONObject("pending");
        if(pending!=null)showDtcSection("ANSTEHENDE FEHLERCODES","Keine anstehenden Fehlercodes",pending); // REQ-034.2: Mode 07
    }
    private void showDtcSection(String heading,String none,JSONObject dtcs){
        LinearLayout c=card();note(c,heading,ACCENT);
        for(String[] line:dtcLines(dtcs,none))note(c,line[0],line[1].equals("error")?0xffffa79c:line[1].equals("muted")?MUTED:TEXT);
    }
    /**
     * The lines of one fault-code section as {text, "error"|"text"|"muted"}. "{@code none}" (no codes) only for a responder that answered
     * without codes; a timeout, a missing answer or an error is never shown as "no fault codes".
     */
    public static java.util.List<String[]> dtcLines(JSONObject dtcs,String none){
        ArrayList<String[]> lines=new ArrayList<>();JSONArray observations=dtcs.optJSONArray("observations");
        if(dtcs.has("error"))lines.add(new String[]{"Fehler: "+dtcs.optString("error"),"error"});
        if(observations==null||observations.length()==0)lines.add(new String[]{"Keine Steuergeräte-Antworten","muted"});
        else for(int i=0;i<observations.length();i++){JSONObject item=observations.optJSONObject(i);if(item==null)continue;String responder=displayResponder(item.optString("responder",""));String error=item.optString("error","");JSONArray codes=item.optJSONArray("codes");
            if(!error.isEmpty())lines.add(new String[]{responder+" · Fehler: "+error,"error"});
            else if(item.optBoolean("no_dtcs")||(codes!=null&&codes.length()==0))lines.add(new String[]{responder+" · "+none,"text"});
            else if(codes!=null){StringBuilder values=new StringBuilder();for(int j=0;j<codes.length();j++){if(j>0)values.append(", ");values.append(codes.optString(j));}lines.add(new String[]{responder+" · "+values,"text"});}
            else lines.add(new String[]{responder+" · Keine auswertbaren Codes","muted"});
        }
        JSONArray errors=dtcs.optJSONArray("errors");if(errors!=null)for(int i=0;i<errors.length();i++){JSONObject item=errors.optJSONObject(i);if(item!=null)lines.add(new String[]{displayResponder(item.optString("responder",""))+" · "+item.optString("error","Antwortfehler"),"error"});}
        return lines;
    }
    private static String displayResponder(String responder){return responder.isEmpty()?"Unbekannter Responder":responder;}
    private Button job(LinearLayout parent,String label,String action){PendingActions.Spec spec=jobSpec(label);return actionButton(parent,spec,":"+action,label,canRun(),()->perform(spec,":"+action,()->service().runJob(action)));}
    private boolean canRun(){String mode=state.optString("mode");return !state.optBoolean("busy")&&!mode.equals("replay")&&(mode.equals("demo")||state.optString("phase").equals("ready"));}
    /** A library: running recording, export folder and one-tap export first, then the newest files; settings stay collapsed below the export head. */
    private void recordings(){
        title("Aufnahmen");
        String folder=RecordingExporter.folder(this),active=activeRecordingName();
        LinearLayout head=card();
        if(!active.isEmpty())note(head,"● Aufzeichnung läuft · "+active,ACCENT);
        note(head,folder.isEmpty()?"Kein Export-Ordner gewählt":"Export-Ordner: "+folderName(folder),folder.isEmpty()?MUTED:TEXT);
        if(folder.isEmpty())primary(addButton(head,"Export-Ordner wählen …",this::chooseFolder));
        else primary(actionButton(head,EXPORT_ALL,"","Alle exportieren",true,()->perform(EXPORT_ALL,"",()->service().exportAll())));
        smallNote(head,"Aufnahmen können FIN, Steuergerätekennungen und km-Stand enthalten. Sie verlassen das Handy nur durch deinen Export.",MUTED);
        addButton(body,recordingSettings?"Aufnahme- und Exporteinstellungen ausblenden":"Aufnahme- und Exporteinstellungen anzeigen",()->{recordingSettings=!recordingSettings;structure="";refresh();}).setTag("recording-settings");
        if(recordingSettings){autoRecordCard();exportCard();}
        JSONArray records=array("records");
        if(records.length()==0){LinearLayout e=card();note(e,"Noch keine Aufnahmen",TEXT);note(e,"Aufnahmen startest du unter Live. Die Dateien bleiben auf diesem Handy.",MUTED);addButton(e,"Zu Live",()->show(Screen.LIVE));return;}
        // REQ-028.13: only the newest ones; thousands of cards froze the main thread
        if(records.length()>SHOWN_RECORDS)smallNote(body,(records.length()-SHOWN_RECORDS)+" ältere Aufnahmen nicht angezeigt – Export und Teilen erfassen alle.",MUTED);
        for(int i=0;i<Math.min(records.length(),SHOWN_RECORDS);i++){JSONObject record=records.optJSONObject(i);if(record==null)continue;String name=record.optString("name");
            boolean running=name.equals(active),replayed=name.equals(state.optString("replayFile"));
            LinearLayout item=card();note(item,name,TEXT);smallNote(item,sizeText(record.optLong("bytes"))+(running?" · Aufzeichnung läuft":replayed?" · als Replay geöffnet":""),running?ACCENT:MUTED);
            LinearLayout actions=flow();item.addView(actions,new LinearLayout.LayoutParams(-1,-2));
            Button open=button("Als Replay öffnen",()->{act(()->service().openRecording(name));show(Screen.LIVE);});actions.addView(open,flowParams(actions));
            boolean expanded=fileActions.contains(name);
            Button more=button(expanded?"Weniger":"Weitere Aktionen",()->{if(!fileActions.remove(name))fileActions.add(name);structure="";refresh();});more.setContentDescription((expanded?"Weitere Aktionen ausblenden: ":"Weitere Aktionen: ")+name);actions.addView(more,flowParams(actions));
            if(!expanded)continue;
            addButton(item,"Datei exportieren …",()->export(name));
            addButton(item,"Aufnahme löschen …",()->confirmDeleteRecording(name)).setEnabled(!running&&!replayed);
        }
    }
    static String sizeText(long bytes){if(bytes<1024)return bytes+" Bytes";java.text.NumberFormat f=java.text.NumberFormat.getNumberInstance(java.util.Locale.GERMANY);f.setMaximumFractionDigits(1);return bytes<1024L*1024?f.format(bytes/1024.0)+" KB":f.format(bytes/(1024.0*1024))+" MB";}
    /** REQ-028: always-on session recording switch and delete-all. */
    private void autoRecordCard(){
        boolean on=state.optBoolean("autoRecord",true);
        LinearLayout c=card();note(c,"DAUER-AUFZEICHNUNG",ACCENT);
        note(c,"Jede Live-Verbindung wird ab dem Verbindungsaufbau zum Adapter automatisch aufgezeichnet (…-auto.jsonl, alle 30 min oder 10 MB neue Datei). Die App löscht nichts selbst.",MUTED);
        actionButton(c,AUTO_RECORD,"","Dauer-Aufzeichnung: "+(on?"an":"aus"),true,()->perform(AUTO_RECORD,"",()->service().setAutoRecord(!on)));
        actionButton(c,EXPORT_NOW,"","Jetzt exportieren",true,()->perform(EXPORT_NOW,"",()->service().exportCurrent())); // REQ-028.11
        actionButton(c,AUTO_RECORD_DELETE,"","Automatische Aufnahmen löschen …",true,()->new AlertDialog.Builder(this).setTitle("Automatische Aufnahmen löschen?").setMessage("Alle abgeschlossenen automatischen Aufnahmen werden dauerhaft gelöscht. Benannte Aufnahmen und exportierte Kopien bleiben.").setPositiveButton("Löschen",(d,w)->perform(AUTO_RECORD_DELETE,"",()->service().deleteAutoRecordings())).setNegativeButton("Abbrechen",null).show());
    }
    /** REQ-018: the export actions besides "Alle exportieren": folder, automatic export, share sheet. */
    private void exportCard(){
        boolean auto=RecordingExporter.auto(this);
        LinearLayout c=card();note(c,"EXPORT",ACCENT);
        addButton(c,"Export-Ordner wählen …",this::chooseFolder);
        actionButton(c,AUTO_EXPORT,"","Automatischer Export: "+(auto?"an":"aus"),true,()->{if(!auto&&RecordingExporter.folder(this).isEmpty()){toast("Zuerst Export-Ordner wählen");return;}perform(AUTO_EXPORT,"",()->RecordingExporter.setAuto(this,!auto));});
        addButton(c,"Aufnahmen teilen …",this::shareAll);
        smallNote(c,"Empfohlen: Download/OBDentic. Nur abgeschlossene Aufnahmen werden kopiert, Originale bleiben auf dem Handy.",MUTED);
    }
    private static String folderName(String tree){try{return Uri.decode(android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(tree)));}catch(RuntimeException e){return tree;}}
    private void chooseFolder(){
        Runnable pick=()->{
            Intent open=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents","primary:Download/OBDentic"));
            try{startActivityForResult(open,42);}catch(Exception e){toast("Ordnerauswahl nicht möglich: "+e.getMessage());}
        };
        if(!RecordingExporter.folder(this).isEmpty()){pick.run();return;}
        new AlertDialog.Builder(this).setTitle("Export-Ordner wählen").setMessage("Aufnahmen können Fahrzeugdaten enthalten: FIN, Steuergerätekennungen und km-Stand. Sie werden nur in den Ordner kopiert, den du jetzt wählst, und erst wenn du exportierst oder den automatischen Export einschaltest.\n\nEmpfohlen: Download/OBDentic (Standardquelle von tools/pull-recordings.sh).")
            .setPositiveButton("Ordner wählen",(d,w)->pick.run()).setNegativeButton("Abbrechen",null).show();
    }
    private void shareAll(){
        java.util.List<String> names=RecordingExporter.completed(array("records"),activeRecordingName());
        if(names.isEmpty()){toast("Keine abgeschlossenen Aufnahmen");return;}
        try{startActivity(Intent.createChooser(RecordingExporter.share(this,names),"Aufnahmen teilen"));}catch(Exception e){toast("Teilen nicht möglich: "+e.getMessage());}
    }
    private JSONObject vehicleStore(){JSONObject v=state.optJSONObject("vehicles");return v==null?new JSONObject():v;}
    private JSONObject selectedVehicle(){JSONObject store=vehicleStore();JSONArray rows=store.optJSONArray("vehicles");String selected=store.optString("selected");if(rows!=null)for(int i=0;i<rows.length();i++)if(selected.equals(rows.optJSONObject(i).optString("vin")))return rows.optJSONObject(i);return null;}
    private static String formatDate(long millis){return new java.text.SimpleDateFormat("dd.MM.yyyy",java.util.Locale.GERMANY).format(new java.util.Date(millis));}
    private String date(long millis){return formatDate(millis);}
    private static String km(double value){java.text.NumberFormat f=java.text.NumberFormat.getNumberInstance(java.util.Locale.GERMANY);f.setMaximumFractionDigits(1);return f.format(value)+" km";}
    private void vehicles(){
        title("Fahrzeuge");smallNote(body,"Lokal gespeichert · nur auf diesem Handy",MUTED);
        JSONObject store=vehicleStore();
        if(store.optBoolean("unreadable")){LinearLayout e=card();note(e,"FAHRZEUGSPEICHER NICHT LESBAR",0xffffa79c);note(e,"Die gespeicherten Fahrzeuge konnten nicht gelesen werden. Verbindungen funktionieren weiter. Die Datei wird nicht überschrieben, solange du den Speicher nicht selbst zurücksetzt.",MUTED);addButton(e,"Fahrzeugspeicher zurücksetzen …",this::confirmResetVehicles);return;}
        JSONArray rows=store.optJSONArray("vehicles");
        if(rows==null||rows.length()==0){empty("Noch keine Fahrzeuge","Verbinde den Adapter mit einem Fahrzeug. Die FIN wird beim ersten Verbinden gelesen und das Fahrzeug hier gespeichert.");return;}
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);if(row==null)continue;String vin=row.optString("vin"),name=row.optString("name");boolean selected=vin.equals(store.optString("selected"));
            LinearLayout c=card();note(c,name+(selected?" · gewählt":""),TEXT);
            note(c,(vin.length()>=7?vin.substring(0,3)+"…"+vin.substring(vin.length()-4):vin)+" · "+odometerListText(row),MUTED);
            note(c,"Zuletzt verbunden: "+date(row.optLong("last_connected")),MUTED);
            actionButton(c,VEHICLE_SELECT,":"+vin,"Auswählen",!selected,()->perform(VEHICLE_SELECT,":"+vin,()->service().selectVehicle(vin)));
            addButton(c,"Details",()->showVehicle(row));actionButton(c,VEHICLE_RENAME,":"+vin,"Umbenennen …",true,()->renameVehicle(vin,name));actionButton(c,VEHICLE_DELETE,":"+vin,"Löschen …",true,()->confirmDeleteVehicle(vin,name));
        }
    }
    static String odometerListText(JSONObject row){
        JSONObject a6=row.optJSONObject("odometer");
        if(a6!=null)return km(a6.optDouble("km"))+" · "+formatDate(a6.optLong("read_at"));
        return "km-Stand nicht verfügbar";
    }
    private void showVehicle(JSONObject row){
        new AlertDialog.Builder(this).setTitle(row.optString("name")).setMessage(vehicleDetails(row)).setPositiveButton("Schließen",null).show();
    }
    public static String vehicleDetails(JSONObject row){
        StringBuilder m=new StringBuilder("FIN: "+row.optString("vin")+"\nHerstellerhinweis: "+row.optString("manufacturer_hint","keiner"));
        JSONArray responders=row.optJSONArray("responders");StringBuilder ids=new StringBuilder();for(int i=0;responders!=null&&i<responders.length();i++){if(i>0)ids.append(", ");ids.append(responders.optString(i));}
        m.append("\nResponder: ").append(ids.length()==0?"keine":ids);
        JSONArray signals=row.optJSONArray("signals");int supported=0;for(int i=0;signals!=null&&i<signals.length();i++)if("supported".equals(signals.optJSONObject(i).optString("status")))supported++;
        m.append("\nMesswerte unterstützt: ").append(supported).append(" von ").append(signals==null?0:signals.length());
        m.append("\nMotorsteuergerät gezielt geprüft: ").append(row.optBoolean("engine_target_validated")?"ja":"nein");
        JSONObject odometer=row.optJSONObject("odometer"),failure=row.optJSONObject("odometer_error"),decrease=row.optJSONObject("odometer_decrease");
        m.append("\nkm-Stand: ").append(odometer==null?"nicht verfügbar":km(odometer.optDouble("km"))+" (Quelle: "+odometer.optString("source")+", gelesen "+formatDate(odometer.optLong("read_at"))+")");
        if(failure!=null)m.append("\nLetzter Leseversuch fehlgeschlagen: ").append(failure.optString("error")).append(" (").append(formatDate(failure.optLong("at"))).append(")").append(odometer==null?" · kein km-Stand ermittelt":" · der gespeicherte km-Stand gilt weiter");
        if(decrease!=null)m.append("\nNiedriger als zuvor gelesen: ").append(km(decrease.optDouble("previous_km"))).append(" am ").append(formatDate(decrease.optLong("previous_at")));
        m.append("\nErste Verbindung: ").append(formatDate(row.optLong("first_connected"))).append("\nLetzte Verbindung: ").append(formatDate(row.optLong("last_connected")));
        return m.toString();
    }
    private void renameVehicle(String vin,String name){
        android.widget.EditText input=new android.widget.EditText(this);input.setSingleLine(true);input.setText(name);input.selectAll();
        new AlertDialog.Builder(this).setTitle("Fahrzeug umbenennen").setMessage("1 bis 40 Zeichen").setView(input).setPositiveButton("Speichern",(d,w)->{String entered=input.getText().toString();perform(VEHICLE_RENAME,":"+vin,()->service().renameVehicle(vin,entered));}).setNegativeButton("Abbrechen",null).show();
    }
    private void confirmDeleteVehicle(String vin,String name){new AlertDialog.Builder(this).setTitle("Fahrzeug endgültig löschen?").setMessage(name+"\n\nDer Eintrag wird dauerhaft aus dem internen Speicher gelöscht. Aufnahmen bleiben erhalten.").setPositiveButton("Endgültig löschen",(d,w)->perform(VEHICLE_DELETE,":"+vin,()->service().deleteVehicle(vin))).setNegativeButton("Abbrechen",null).show();}
    private void confirmResetVehicles(){new AlertDialog.Builder(this).setTitle("Fahrzeugspeicher zurücksetzen?").setMessage("Alle gespeicherten Fahrzeuge werden dauerhaft gelöscht und der Speicher wird neu angelegt. Aufnahmen bleiben erhalten.").setPositiveButton("Zurücksetzen",(d,w)->act(()->service().resetVehicleStore())).setNegativeButton("Abbrechen",null).show();}
    private void confirmDeleteRecording(String name){new AlertDialog.Builder(this).setTitle("Aufnahme endgültig löschen?").setMessage("Diese Datei wird dauerhaft aus dem internen Speicher gelöscht. Exportierte Kopien bleiben bestehen.\n\n"+name).setPositiveButton("Endgültig löschen",(dialog,which)->act(()->service().deleteRecording(name))).setNegativeButton("Abbrechen",null).show();}
    /** Search results directly under the search, then the automatic options; disconnecting or stopping an automatic attempt stays reachable without opening anything. */
    private void connection(){
        title("Adapter");
        LinearLayout c=card();note(c,"ADAPTER SUCHEN",ACCENT);
        if(adapterProblem!=null)note(c,adapterProblem,TEXT);
        if(ObdService.BLUETOOTH_OFF.equals(adapterProblem))
            addButton(c,"Bluetooth-Einstellungen",()->act(()->startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))));
        primary(actionButton(c,SCAN,"","Adapter suchen",true,this::requestScan));
        if(state.optBoolean("autoPending")||service().pending.isPending(AUTO_STOP.key))actionButton(c,AUTO_STOP,"","Automatische Verbindung stoppen",true,()->perform(AUTO_STOP,"",()->service().stopAutoConnect()));
        if(!state.optString("phase").equals("idle")||service().pending.isPending(DISCONNECT.key))actionButton(c,DISCONNECT,"","Verbindung trennen",true,()->perform(DISCONNECT,"",()->service().disconnect()));
        JSONArray devices=array("devices");if(devices.length()==0)smallNote(c,"Noch keine Adapter gefunden. Adapter mit Strom versorgen, Bluetooth einschalten und Suche starten.",MUTED);
        for(int i=0;i<devices.length();i++){JSONObject d=devices.optJSONObject(i);if(d==null)continue;String address=d.optString("address"),name=d.optString("name","Bluetooth-Gerät");LinearLayout device=card();note(device,name,TEXT);note(device,address+" · "+d.optInt("rssi")+" dBm",MUTED);actionButton(device,CONNECT,":"+address,"Verbinden",!state.optBoolean("busy"),()->perform(CONNECT,":"+address,()->service().connect(address)));}
        boolean autoOn=state.optBoolean("autoConnect",true);String known=state.optString("knownAdapter");
        LinearLayout auto=card();note(auto,"AUTOMATISCH VERBINDEN",ACCENT);
        note(auto,known.isEmpty()?"Noch kein Adapter bekannt · wird nach der ersten erfolgreichen Verbindung gemerkt":"Bekannter Adapter: "+known+" · Verbindung beim Start und nach Abbruch, Pausen 2, 5, 10 s, dann alle 30 s",known.isEmpty()?MUTED:TEXT);
        actionButton(auto,AUTO_CONNECT,"","Automatisch verbinden: "+(autoOn?"an":"aus"),true,()->perform(AUTO_CONNECT,"",()->service().setAutoConnect(!autoOn)));
        boolean dtcOn=state.optBoolean("autoDtc",true);
        actionButton(auto,AUTO_DTC,"","Fehlerspeicher beim Verbinden lesen: "+(dtcOn?"an":"aus"),true,()->perform(AUTO_DTC,"",()->service().setAutoDtc(!dtcOn)));
        LinearLayout demo=card();note(demo,"OHNE FAHRZEUG TESTEN",ACCENT);note(demo,"Die Demo liefert simulierte Messwerte und Diagnoseantworten. Aufnahmen und Export lassen sich damit am Schreibtisch prüfen.",MUTED);addButton(demo,"Demo starten",this::startDemo);
        LinearLayout account=card();note(account,"CHATGPT-KONTO (OPTIONAL)",ACCENT);note(account,ChatGptAccount.get(this).snapshot().status.label,MUTED);
        addButton(account,"Konto öffnen",()->show(Screen.KONTO));
    }
    private void requestScan(){ArrayList<String> missing=new ArrayList<>();if(Build.VERSION.SDK_INT>=31){missing.add(Manifest.permission.BLUETOOTH_SCAN);missing.add(Manifest.permission.BLUETOOTH_CONNECT);}else missing.add(Manifest.permission.ACCESS_FINE_LOCATION);if(Build.VERSION.SDK_INT>=33)missing.add(Manifest.permission.POST_NOTIFICATIONS);missing.removeIf(p->checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED);if(!missing.isEmpty()){scanAfterPermission=true;requestPermissions(missing.toArray(new String[0]),7);}else perform(SCAN,"",()->service().scan());}
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){super.onRequestPermissionsResult(request,permissions,results);if(request==7&&scanAfterPermission){scanAfterPermission=false;boolean allowed=true;for(int i=0;i<permissions.length;i++)if(!permissions[i].equals(Manifest.permission.POST_NOTIFICATIONS)&&results[i]!=PackageManager.PERMISSION_GRANTED)allowed=false;if(allowed)perform(SCAN,"",()->service().scan());else new AlertDialog.Builder(this).setTitle("Bluetooth-Berechtigung fehlt").setMessage("Erlaube Geräte in der Nähe in den Android-App-Einstellungen, um den Adapter zu suchen und zu verbinden.").setPositiveButton("Einstellungen",(d,w)->startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())))).setNegativeButton("Schließen",null).show();}}
    /** REQ-014.2: current-session support wins; otherwise the selected record's last observation, marked with its date. */
    public static String supportLabel(String current,String stored,long seenAt){
        if(!current.isEmpty())return current.equals("unsupported")?" · nicht unterstützt":current.equals("supported")?"":" · ungeprüft";
        if(stored.equals("supported")||stored.equals("unsupported"))return (stored.equals("supported")?" · unterstützt":" · nicht unterstützt")+" (zuletzt gesehen "+formatDate(seenAt)+")";
        return " · ungeprüft";
    }
    private void chooseSignals(){
        if(!state.optString("recording").isEmpty()){toast("Messwertauswahl während Aufnahme gesperrt");return;}
        JSONArray signals=array("signals");JSONObject vehicle=selectedVehicle();JSONObject stored=new JSONObject();long seenAt=0;String name="";
        boolean session=!state.optString("mode","live").equals("live")||state.optString("phase").equals("ready");
        if(vehicle!=null){seenAt=vehicle.optLong("last_connected");name=vehicle.optString("name");JSONArray rows=vehicle.optJSONArray("signals");for(int i=0;rows!=null&&i<rows.length();i++){JSONObject row=rows.optJSONObject(i);if(row!=null)try{stored.put(row.optString("semantic"),row.optString("status"));}catch(org.json.JSONException ignored){}}}
        final long supportSeenAt=seenAt;
        LinkedHashMap<String,LinkedHashMap<String,ArrayList<Integer>>> groups=new LinkedHashMap<>();
        for(int i=0;i<signals.length();i++){
            JSONObject signal=signals.optJSONObject(i);if(signal==null)continue;
            String ecu=signalField(signal,"ecu");if(ecu.isEmpty())ecu="OBD-Standard";
            String group=signalField(signal,"group");if(group.isEmpty())group=signalField(signal,"subsystem");if(group.isEmpty())group="Allgemein";
            groups.computeIfAbsent(ecu,k->new LinkedHashMap<>()).computeIfAbsent(group,k->new ArrayList<>()).add(i);
        }
        LinkedHashSet<String> chosen=new LinkedHashSet<>();JSONArray current=array("selected");for(int i=0;i<current.length()&&chosen.size()<32;i++)chosen.add(current.optString(i));
        Dialog dialog=new Dialog(this,android.R.style.Theme_Material_NoActionBar);dialog.setCanceledOnTouchOutside(true);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(BG);root.setPadding(dp(18),dp(12),dp(18),dp(12));
        LinearLayout heading=row();TextView title=text("Live-Messwerte",22,TEXT);title.setTypeface(null,Typeface.BOLD);heading.addView(title,new LinearLayout.LayoutParams(0,-2,1));Button close=button("Schließen",dialog::dismiss);heading.addView(close);root.addView(heading);
        if(!name.isEmpty())smallNote(root,name,MUTED);
        EditText search=new EditText(this);search.setSingleLine(true);search.setTextColor(TEXT);search.setHintTextColor(MUTED);search.setHint("Messwert, Gruppe oder Einheit suchen");search.setPadding(dp(12),0,dp(12),0);search.setBackground(surface(CARD,12));LinearLayout.LayoutParams searchParams=new LinearLayout.LayoutParams(-1,dp(50));searchParams.setMargins(0,dp(8),0,dp(6));root.addView(search,searchParams);
        TextView count=text("",15,ACCENT);count.setTypeface(null,Typeface.BOLD);root.addView(count);
        TextView feedback=text("",13,0xffffca75);root.addView(feedback);
        ScrollView listScroll=new ScrollView(this);listScroll.setFillViewport(false);LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);listScroll.addView(list);root.addView(listScroll,new LinearLayout.LayoutParams(-1,0,1));
        boolean locked=!state.optString("recording").isEmpty();
        LinearLayout presetRow=row();Button save=button("Preset speichern",()->saveSignalPreset(chosen));save.setEnabled(!locked&&vehicle!=null&&state.optString("mode","live").equals("live"));presetRow.addView(save,new LinearLayout.LayoutParams(0,-2,1));Button apply=button("Preset anwenden",()->chooseSignalPreset(dialog));apply.setEnabled(!locked&&!state.optString("mode","live").equals("replay"));presetRow.addView(apply,new LinearLayout.LayoutParams(0,-2,1));root.addView(presetRow);
        LinearLayout actions=row();Button cancel=button("Abbrechen",dialog::dismiss);actions.addView(cancel,new LinearLayout.LayoutParams(0,-2,1));Button accept=button("Übernehmen",()->{
            if(service()==null)return;
            if(!service().snapshot().optString("recording").isEmpty()){toast("Messwertauswahl während Aufnahme gesperrt");return;}
            JSONArray selection=new JSONArray();for(String semantic:chosen)selection.put(semantic);
            dialog.dismiss();act(()->service().setSignals(selection));
        });actions.addView(accept,new LinearLayout.LayoutParams(0,-2,1));root.addView(actions);
        boolean[] onlyAvailable={true};int[] hidden={0};
        Button filter=button("Nur verfügbare: an",()->{});root.addView(filter,root.indexOfChild(listScroll));
        TextView hiddenNote=text("",12,MUTED);root.addView(hiddenNote,root.indexOfChild(listScroll));
        Runnable[] rebuild=new Runnable[1];
        filter.setOnClickListener(v->{onlyAvailable[0]=!onlyAvailable[0];filter.setText(onlyAvailable[0]?"Nur verfügbare: an":"Nur verfügbare: aus");rebuild[0].run();}); // a Button: the list's checkboxes stay the signals
        Runnable updateCount=()->count.setText(chosen.size()+" / 32 gewählt");
        rebuild[0]=()->{
            String query=search.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);list.removeAllViews();hidden[0]=0;
            for(Map.Entry<String,LinkedHashMap<String,ArrayList<Integer>>> section:groups.entrySet()){
                boolean sectionShown=false;LinearLayout sectionView=new LinearLayout(this);sectionView.setOrientation(LinearLayout.VERTICAL);
                for(Map.Entry<String,ArrayList<Integer>> group:section.getValue().entrySet()){
                    ArrayList<Integer> matches=new ArrayList<>();
                    for(int index:group.getValue()){JSONObject candidate=signals.optJSONObject(index);if(!matchesSignal(candidate,group.getKey(),query))continue;
                        if(onlyAvailable[0]&&knownUnavailable(candidate,session)&&!chosen.contains(candidate.optString("semantic"))){hidden[0]++;continue;} // REQ-031.2
                        matches.add(index);}
                    if(matches.isEmpty())continue;
                    sectionShown=true;
                    LinearLayout groupHeader=row();TextView groupTitle=text(group.getKey(),16,ACCENT);groupTitle.setTypeface(null,Typeface.BOLD);groupHeader.addView(groupTitle,new LinearLayout.LayoutParams(0,-2,1));
                    Button none=button("Keine",()->{if(recordingNow()){toast("Messwertauswahl während Aufnahme gesperrt");return;}for(int index:group.getValue())chosen.remove(signals.optJSONObject(index).optString("semantic"));feedback.setText("");rebuild[0].run();});none.setTextSize(12);none.setEnabled(!locked);groupHeader.addView(none);
                    Button all=button("Alle",()->{if(recordingNow()){toast("Messwertauswahl während Aufnahme gesperrt");return;}int room=32-chosen.size(),skipped=0;for(int index:group.getValue()){String semantic=signals.optJSONObject(index).optString("semantic");if(chosen.contains(semantic))continue;if(room>0){chosen.add(semantic);room--;}else skipped++;}feedback.setText(skipped>0?"Gruppe gekürzt · maximal 32 Messwerte":"");rebuild[0].run();});all.setTextSize(12);all.setEnabled(!locked);groupHeader.addView(all);sectionView.addView(groupHeader);
                    for(int index:matches){JSONObject signal=signals.optJSONObject(index);String semantic=signal.optString("semantic");String unit=MeasurementFormat.displayUnit(signal.optString("unit"));String protocol=signalProtocolLabel(signal,udsActive(state));CheckBox check=new CheckBox(this);check.setText(signalLabel(semantic,signal)+(unit.isEmpty()?"":" · "+unit));check.setTextColor(TEXT);check.setMinHeight(dp(44));check.setChecked(chosen.contains(semantic));check.setEnabled(!locked);check.setContentDescription(check.getText()+", "+supportOrAvailability(signal,stored.optString(semantic,""),session,supportSeenAt)+", "+validationState(signal)+(protocol.isEmpty()?"":", "+protocol));
                        android.widget.CompoundButton.OnCheckedChangeListener[] listener=new android.widget.CompoundButton.OnCheckedChangeListener[1];listener[0]=(button,on)->{if(recordingNow()){button.setOnCheckedChangeListener(null);button.setChecked(chosen.contains(semantic));button.setOnCheckedChangeListener(listener[0]);feedback.setText("Messwertauswahl während Aufnahme gesperrt");return;}if(on&&chosen.size()>=32){button.setChecked(false);feedback.setText("Maximal 32 Messwerte · Auswahl nicht erweitert");return;}if(on)chosen.add(semantic);else chosen.remove(semantic);feedback.setText("");updateCount.run();};check.setOnCheckedChangeListener(listener[0]);
                        sectionView.addView(check);
                        TextView details=text(supportOrAvailability(signal,stored.optString(semantic,""),session,supportSeenAt)+" · "+validationState(signal)+(protocol.isEmpty()?"":" · "+protocol),12,MUTED);details.setPadding(dp(36),0,0,dp(5));sectionView.addView(details);
                    }
                }
                if(sectionShown){TextView sectionTitle=text(section.getKey().equals("OBD-Standard")?"OBD-Standard":"Steuergerät · "+section.getKey(),18,TEXT);sectionTitle.setTypeface(null,Typeface.BOLD);sectionTitle.setPadding(0,dp(12),0,dp(4));list.addView(sectionTitle);list.addView(sectionView);}
            }
            if(list.getChildCount()==0)note(list,"Keine passenden Messwerte",MUTED);
            hiddenNote.setText(hidden[0]>0?hidden[0]+" nicht verfügbare Messwerte ausgeblendet":"");
            updateCount.run();
        };
        search.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int count,int after){}public void onTextChanged(CharSequence s,int start,int before,int count){rebuild[0].run();}public void afterTextChanged(Editable e){}});
        rebuild[0].run();dialog.setContentView(root);dialog.setOnDismissListener(ignored->{if(activeSignalSelector==dialog)activeSignalSelector=null;});dialog.show();activeSignalSelector=dialog;Window window=dialog.getWindow();if(window!=null){window.setLayout(-1,-1);window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(BG));window.setStatusBarColor(BG);window.setNavigationBarColor(BG);}
    }
    private static String signalField(JSONObject signal,String key){Object value=signal.opt(key);if(value instanceof JSONObject){JSONObject object=(JSONObject)value;return object.optString("status",object.optString("state",object.optString("name","")));}return value==null||JSONObject.NULL.equals(value)?"":String.valueOf(value);}
    public static String signalProtocolLabel(JSONObject signal,boolean udsActive){String protocol=signalField(signal,"protocol"),lower=protocol.toLowerCase(java.util.Locale.ROOT);boolean extended=signal.optBoolean("extended_session_required")||signal.optBoolean("session_required");if(udsActive&&extended)return "UDS · erweiterte Sitzung";if(udsActive&&isObd2Signal(signal))return "OBD2";if(protocol.isEmpty())return "";return lower.equals("uds")&&udsActive?"UDS · erweiterte Sitzung":protocol.toUpperCase(java.util.Locale.ROOT);}
    private static boolean isObd2Signal(JSONObject signal){String protocol=signalField(signal,"protocol").toLowerCase(java.util.Locale.ROOT);if(!protocol.isEmpty())return protocol.contains("obd");String ecu=signalField(signal,"ecu");return ecu.isEmpty()||ecu.equalsIgnoreCase("OBD-Standard");}
    private String activeRecordingName(){String named=state.optString("recording");return named.isEmpty()?state.optString("autoRecording"):named;}
    private boolean recordingNow(){return service()!=null&&!service().snapshot().optString("recording").isEmpty();}
    private static boolean matchesSignal(JSONObject signal,String group,String query){if(query.isEmpty())return true;String name=SignalNames.shortName(signal.optString("meaning",signal.optString("semantic")),signal.optString("title","")),unit=MeasurementFormat.displayUnit(signal.optString("unit"));return (name+" "+group+" "+unit).toLowerCase(java.util.Locale.ROOT).contains(query);}
    private static String validationState(JSONObject signal){String value=signalField(signal,"validation");if(value.isEmpty())return "Validierung: nicht angegeben";if(value.equals("not_validated"))value="nicht validiert";else if(value.equals("validated"))value="validiert";else if(value.equals("unconfirmed"))value="unbestätigt";return "Validierung: "+value;}
    private static String validationLabel(JSONObject signal){String value=signalField(signal,"validation_label");if(!value.isEmpty())return value;value=signalField(signal,"validation");if(value.equals("not_validated"))return "nicht abgeglichen";if(value.equals("validated"))return "validiert";if(value.equals("not_applicable"))return "nicht anwendbar";if(value.equals("unconfirmed"))return "unbestätigt";return value.isEmpty()?"Validierung nicht angegeben":value;}
    public static String knowledgeValidationBadge(JSONObject signal){return signal.has("definition_id")&&!signal.isNull("definition_id")?validationLabel(signal):"";}
    private String supportOrAvailability(JSONObject signal,String stored,boolean session,long seenAt){return signal.has("definition_id")?"Verfügbarkeit: "+availabilityLabel(signal.optString("semantic")):signalSupport(signal,stored,session,seenAt);}
    private static String signalSupport(JSONObject signal,String stored,boolean session,long seenAt){String status=session?signal.optString("status",""):"";if(status.isEmpty()&&session&&signal.has("supported")&&!signal.isNull("supported"))status=signal.optBoolean("supported")?"supported":"unsupported";boolean lastSeen=false;if(status.isEmpty()){status=stored;lastSeen=!status.isEmpty();}String label=status.equals("supported")?"unterstützt":status.equals("unsupported")?"nicht unterstützt":"ungeprüft";if(lastSeen)label+=" (zuletzt gesehen "+formatDate(seenAt)+")";return "Unterstützung: "+label;}
    private void saveSignalPreset(LinkedHashSet<String> selection){
        if(service()==null)return;EditText input=new EditText(this);input.setSingleLine(true);input.setHint("Name · 1 bis 40 Zeichen");
        new AlertDialog.Builder(this).setTitle("Auswahl als Preset speichern").setView(input).setPositiveButton("Speichern",(d,w)->{String name=input.getText().toString().trim();if(name.isEmpty()||name.length()>40){toast("Der Presetname muss 1 bis 40 Zeichen lang sein");return;}JSONArray semantics=new JSONArray();for(String semantic:selection)semantics.put(semantic);act(()->service().saveSignalPreset(name,semantics));}).setNegativeButton("Abbrechen",null).show();
    }
    /** REQ-025.6: built-in presets (the former recording profiles) first, then the vehicle's own presets. */
    private void chooseSignalPreset(Dialog selector){
        ArrayList<String> names=new ArrayList<>(),keys=new ArrayList<>(),components=new ArrayList<>();
        JSONArray profiles=array("profiles");for(int i=0;i<profiles.length();i++){String id=profiles.optJSONObject(i).optString("id");names.add("Vorlage · "+builtinName(id));keys.add(ObdService.BUILTIN+id);components.add(null);}
        // #291: the five component presets; selected by id, never by a name that a vehicle preset could share
        JSONArray all=ComponentPresets.list();for(int i=0;i<all.length();i++){JSONObject preset=all.optJSONObject(i);if(preset!=null){names.add("Komponente · "+preset.optString("label"));keys.add("");components.add(preset.optString("id"));}}
        JSONObject vehicle=selectedVehicle();JSONArray presets=vehicle==null||!state.optString("mode","live").equals("live")?null:vehicle.optJSONArray("presets");
        if(presets!=null)for(int i=0;i<presets.length();i++){JSONObject preset=presets.optJSONObject(i);if(preset!=null){names.add(preset.optString("name"));keys.add(preset.optString("name"));components.add(null);}}
        if(names.isEmpty()){toast("Keine Presets verfügbar");return;}
        new AlertDialog.Builder(this).setTitle("Preset anwenden").setItems(names.toArray(new String[0]),(d,which)->{String key=keys.get(which),component=components.get(which);selector.dismiss();if(component!=null)perform(COMPONENT_APPLY,":"+component,()->service().applyComponentPreset(component));else act(()->service().applySignalPreset(key));}).setNegativeButton("Abbrechen",null).show();
    }
    private static String builtinName(String id){switch(id){case "engine-baseline":return "Motor-Grundwerte";case "engine-drive":return "Fahrt";case "obd2-expansion-validation":return "OBD-Zusatzwerte";case "obd2-extended-validation":return "Weitere OBD-Werte";default:return id;}}
    private void export(String name) {
        if(name.equals(activeRecordingName())) {toast("Aufzeichnung vor dem Export stoppen");return;}
        pendingExport=name;
        Intent save=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/x-ndjson").putExtra(Intent.EXTRA_TITLE,name);
        try {startActivityForResult(save,41);} catch(Exception e) {pendingExport="";toast("Export nicht möglich: "+e.getMessage());}
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==43){
            Uri tree=result==RESULT_OK&&data!=null?data.getData():null;if(tree==null)return;
            if(!AgentAuditStorage.isLocalTree(tree)){toast("Nur ein Ordner im internen Gerätespeicher ist erlaubt");return;}
            int flags=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            try{
                getContentResolver().takePersistableUriPermission(tree,flags);
                try{AgentAuditCatalog.verify(this,tree);}
                catch(java.io.IOException changed){
                    new AlertDialog.Builder(this).setMessage("Die vollständigen Protokolle werden unverschlüsselt im Dateimanager sichtbar. Andere Apps oder Backups können sie ohne die Exportvorschau kopieren.\n\nDer Ordner wurde außerhalb von OBDentic verändert. Neu übernehmen?")
                        .setPositiveButton("Neu übernehmen",(dialog,which)->{
                            try{AgentAuditCatalog.adopt(this,tree);AgentAuditStorage.select(this,tree);toast("Protokollordner gespeichert");structure="";refresh();}
                            catch(java.io.IOException e){toast("Protokollordner nicht dauerhaft nutzbar");}
                        }).setNegativeButton("Abbrechen",null).show();
                    return;
                }
                AgentAuditStorage.select(this,tree);
            }catch(SecurityException|java.io.IOException e){toast("Protokollordner nicht dauerhaft nutzbar");return;}
            toast("Protokollordner gespeichert");structure="";refresh();return;
        }
        if(request==42){
            Uri tree=result==RESULT_OK&&data!=null?data.getData():null;if(tree==null)return;
            int flags=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            try{getContentResolver().takePersistableUriPermission(tree,flags);}catch(SecurityException e){toast("Ordner nicht dauerhaft nutzbar: "+e.getMessage());return;}
            String old=RecordingExporter.folder(this);
            if(!old.isEmpty()&&!old.equals(tree.toString()))try{getContentResolver().releasePersistableUriPermission(Uri.parse(old),flags);}catch(RuntimeException ignored){}
            RecordingExporter.setFolder(this,tree.toString());toast("Export-Ordner gespeichert");structure="";refresh();return;
        }
        if(request!=41)return;
        String name=pendingExport;pendingExport="";
        if(result!=RESULT_OK||data==null||data.getData()==null||name.isEmpty())return;
        Uri destination=data.getData();
        Uri source=new Uri.Builder().scheme("content").authority(RecordingExporter.authority(this)).appendPath("recordings").appendPath(name).build();
        new Thread(()->{
            try {
                try(java.io.InputStream input=getContentResolver().openInputStream(source);
                    java.io.OutputStream output=getContentResolver().openOutputStream(destination,"wt")) {
                    if(input==null||output==null)throw new java.io.IOException("Dateizugriff nicht verfügbar");
                    byte[] buffer=new byte[8192];int count;
                    while((count=input.read(buffer))!=-1)output.write(buffer,0,count);
                    output.flush();
                }
                runOnUiThread(()->toast("Aufzeichnung gespeichert"));
            } catch(Exception e) {runOnUiThread(()->toast("Export fehlgeschlagen: "+e.getMessage()));}
        },"obdentic-export").start();
    }
    private void collectHistory(){JSONArray values=array("values");String mode=state.optString("mode");for(int i=0;i<values.length();i++){JSONObject v=values.optJSONObject(i);if(v==null)continue;String id=v.optString("semantic"),stamp=mode+v.optString("updatedAt")+v.optString("value");if(stamp.equals(lastSamples.get(id)))continue;lastSamples.put(id,stamp);JSONArray recordedHistory=v.optJSONArray("history");if(recordedHistory!=null){ArrayList<Float> restored=new ArrayList<>();for(int j=0;j<recordedHistory.length();j++){JSONObject sample=recordedHistory.optJSONObject(j);if(sample!=null&&Double.isFinite(sample.optDouble("value",Double.NaN)))restored.add((float)sample.optDouble("value"));}histories.put(id,restored);continue;}double number=v.optDouble("value",Double.NaN);if(!Double.isFinite(number))continue;ArrayList<Float> h=histories.get(id);if(h==null){h=new ArrayList<>();histories.put(id,h);}h.add((float)number);while(h.size()>90)h.remove(0);}}
    /** #239: freshness text shown on a tile only when a live value is stale (> 10 s); empty otherwise. */
    public static String staleText(long ageSeconds,boolean replay){return ageSeconds>10&&!replay?"vor "+ageSeconds+" s":"";}
    /** #239: "min … · max …" over a signal's session history. */
    public static String rangeText(ArrayList<Float> h,String unit){if(h==null||h.isEmpty())return "";float lo=h.get(0),hi=lo;for(float f:h){lo=Math.min(lo,f);hi=Math.max(hi,f);}return "min "+MeasurementFormat.formatMeasurement(lo,unit)+" · max "+MeasurementFormat.formatMeasurement(hi,unit);}
    private void updateValues(){JSONArray values=array("values");for(int i=0;i<values.length();i++){JSONObject v=values.optJSONObject(i);if(v==null)continue;String id=v.optString("semantic");TextView target=valueViews.get(id);if(target==null)continue;String error=missingReason(id,v);String value=v.has("value")?MeasurementFormat.formatReading(v):MeasurementFormat.formatMeasurement(v.optString("text","—"),v.optString("unit"));long age=Math.max(0,(System.currentTimeMillis()-v.optLong("updatedAt",System.currentTimeMillis()))/1000);boolean replay=state.optString("mode").equals("replay"),stale=age>10&&!replay,transitional=error.isEmpty()&&v.optBoolean("transitional");String stateText=transitional?TRANSITIONAL:staleText(age,replay);target.setText(error.isEmpty()?value:"Nicht verfügbar");target.setTextSize(error.isEmpty()?24:15);target.setTextColor(error.isEmpty()&&!stale&&!transitional?TEXT:0xffffca75);target.setContentDescription(signalLabel(id,signal(id))+": "+target.getText()+(error.isEmpty()?(stale||transitional?". "+(transitional?"":"Veraltet, ")+stateText:""):". Nicht verfügbar. "+error));TextView freshness=freshnessViews.get(id);if(freshness!=null){freshness.setText(error.isEmpty()?stateText:error);freshness.setVisibility(!error.isEmpty()||stale||transitional?View.VISIBLE:View.GONE);}TextView range=rangeViews.get(id);if(range!=null)range.setText(rangeText(histories.get(id),v.optString("unit")));SparklineView graph=graphViews.get(id);if(graph!=null)graph.setValues(histories.get(id));}}
    /** REQ-031.1: the measured availability entry of a Knowledge signal (current session first, else the vehicle record), or null. */
    private JSONObject availabilityEntry(String key,boolean[] stored){
        JSONObject result=state.optJSONObject("availability");if(result==null||result.optJSONArray("entries")==null){JSONObject record=selectedVehicle();result=record==null?null:record.optJSONObject("availability");if(stored!=null)stored[0]=true;}
        JSONArray entries=result==null?null:result.optJSONArray("entries");
        for(int i=0;entries!=null&&i<entries.length();i++){JSONObject entry=entries.optJSONObject(i);if(entry!=null&&key.equals(entry.optString("key")))return entry;}
        return null;
    }
    private static String nrcText(JSONObject source){return "NRC 0x"+String.format(java.util.Locale.ROOT,"%02X",source.optInt("nrc"));}
    private String availabilityLabel(String key){
        boolean[] stored={false};JSONObject entry=availabilityEntry(key,stored);if(entry==null)return "ungeprüft";
        String status=entry.optString("status"),label=status.equals("answered")?"antwortet":status.equals("rejected")?"lehnt ab ("+nrcText(entry)+")":"ohne Antwort";
        if(stored[0]){JSONObject record=selectedVehicle(),result=record==null?null:record.optJSONObject("availability");label+=" (zuletzt gemessen "+formatDate(result==null?0:result.optLong("started_at_ms"))+")";}
        return label;
    }
    /** REQ-031.2: the signal is known not to deliver in this vehicle. */
    private boolean knownUnavailable(JSONObject signal,boolean session){
        if(signal.has("definition_id")){JSONObject entry=availabilityEntry(signal.optString("semantic"),null);return entry!=null&&!entry.optString("status").equals("answered");}
        return session&&"unsupported".equals(signal.optString("status"));
    }
    /** REQ-031.4: why a signal has no value, or "". */
    private String missingReason(String id,JSONObject row){
        if(row!=null&&(row.optString("status").equals("unavailable")||!row.optString("error","").isEmpty())){
            if(row.has("nrc")&&!row.isNull("nrc"))return "lehnt ab · "+nrcText(row);
            return row.optString("error","").isEmpty()?"keine Antwort":row.optString("error");
        }
        if(row!=null&&row.has("value"))return "";
        JSONObject signal=signal(id);
        if(signal.has("definition_id")){JSONObject entry=availabilityEntry(id,null);if(entry!=null&&entry.optString("status").equals("rejected"))return "lehnt ab · "+nrcText(entry);if(entry!=null&&entry.optString("status").equals("not_answered"))return "keine Antwort";return "";}
        return "unsupported".equals(signal.optString("status"))?"nicht unterstützt (Fahrzeug meldet PID nicht)":"";
    }
    private JSONObject signal(String id){JSONArray signals=array("signals");for(int i=0;i<signals.length();i++){JSONObject s=signals.optJSONObject(i);if(s!=null&&s.optString("semantic").equals(id))return s;}JSONObject fallback=new JSONObject();try{fallback.put("semantic",id);fallback.put("title",id);}catch(Exception ignored){}return fallback;}
    private String signalLabel(String id,JSONObject signal){return SignalNames.shortName(signal.optString("meaning",id),signal.optString("title",""));}
    private JSONArray array(String key){JSONArray a=state.optJSONArray(key);return a==null?new JSONArray():a;}
    private boolean contains(JSONArray a,String s){for(int i=0;i<a.length();i++)if(s.equals(a.optString(i)))return true;return false;}
    /** The current page's title lives in the header, not in the scrolling body. */
    private void title(String title){pageTitle.setText(title);setTitle(title);}
    /** The one accent action of a section; secondary actions keep the plain button. */
    private Button primary(Button b){b.setTextColor(new android.content.res.ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{0xff78899c,BG}));b.setBackgroundTintList(new android.content.res.ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{0xff1d2938,ACCENT}));b.setTypeface(null,Typeface.BOLD);return b;}
    private void empty(String title,String detail){LinearLayout c=card();note(c,title,TEXT);note(c,detail,MUTED);}
    private LinearLayout card(){LinearLayout c=new LinearLayout(this);c.setOrientation(LinearLayout.VERTICAL);c.setPadding(dp(16),dp(14),dp(16),dp(14));c.setBackground(surface(CARD,20));LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,dp(12),0,0);body.addView(c,p);return c;}
    private LinearLayout row(){LinearLayout r=new LinearLayout(this);r.setOrientation(LinearLayout.HORIZONTAL);r.setGravity(Gravity.CENTER_VERTICAL);return r;}
    private TextView text(String value,int size,int color){TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(color);t.setLineSpacing(dp(3),1);return t;}
    private void note(LinearLayout p,String value,int color){TextView t=text(value,14,color);t.setPadding(0,dp(4),0,dp(7));p.addView(t);}
    private void smallNote(LinearLayout p,String value,int color){TextView t=text(value,12,color);t.setPadding(0,dp(2),0,dp(5));p.addView(t);}
    private Button button(String title,Runnable action){Button b=new Button(this);b.setText(title);b.setTextSize(14);b.setAllCaps(false);b.setTextColor(new android.content.res.ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{0xff78899c,TEXT}));b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));b.setPadding(dp(16),dp(8),dp(16),dp(8));b.setBackgroundTintList(new android.content.res.ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{0xff1d2938,0xff28394b}));b.setOnClickListener(v->action.run());return b;}
    private Button addButton(LinearLayout parent,String title,Runnable action){Button b=button(title,action);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.setMargins(0,dp(5),0,dp(3));parent.addView(b,p);return b;}
    private GradientDrawable surface(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_LONG).show();}
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
}
