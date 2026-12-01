package de.obdentic.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;

/**
 * Focused run of the Smart planner and Smart session acceptance against simulated adapters only (#396): `-e suite component|session`
 * (default both). The full {@link AcceptanceRunner} runs the same classes in its fixed order.
 */
public final class SmartSessionAcceptanceRunner extends Instrumentation {
    private String suite = "both";
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        if (args != null && args.getString("suite") != null) suite = args.getString("suite");
        if (args != null && args.getString("hold") != null) SmartSessionAcceptance.holdMs = Long.parseLong(args.getString("hold"));
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            ObdService.autoScan = false; ObdService.autoSurvey = false;
            startActivitySync(new Intent(getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            long end = SystemClock.elapsedRealtime() + 60000;
            while (ObdService.current == null && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100);
            if (ObdService.current == null) throw new AssertionError("service unavailable");
            ObdService service = ObdService.current;
            if (!suite.equals("session")) ComponentSmartAcceptance.run(service, getTargetContext());
            if (!suite.equals("component")) SmartSessionAcceptance.run(service, getTargetContext());
            result.putString("stream", "Smart acceptance passed (" + suite + ")\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("stream", "FAILED: " + error + "\n" + android.util.Log.getStackTraceString(error));
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
