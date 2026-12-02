package de.obdentic.app;

import java.util.ArrayDeque;

/**
 * REQ-057: decides the automatic work that follows a live connection or a manual vehicle inventory.
 * Events in, one command out. No Android classes, no JSON, no I/O: the service executes the command
 * (a read-only job from the closed set below, or the resume of an interrupted named recording).
 *
 * Every event carries the token of the connection it belongs to; an event of a connection that is no longer
 * the current one changes nothing and returns NONE (REQ-057.5). All methods are synchronized, so the single
 * running-job claim of {@link #tryStart()} is atomic across threads (REQ-057.6).
 */
final class ConnectionPlan {
    /** REQ-057.7: the closed command set; no raw request, address, service or write exists here. */
    enum Kind { NONE, ECU_DISCOVER, AVAILABILITY, DTC_SCAN, RESUME_RECORDING }

    static final class Command {
        static final Command NONE = new Command(Kind.NONE, "");
        final Kind kind;
        /** Only for RESUME_RECORDING: the interrupted named profile. */
        final String profile;
        private Command(Kind kind, String profile) { this.kind = kind; this.profile = profile; }
        static Command of(Kind kind) { return new Command(kind, ""); }
        static Command resume(String profile) { return new Command(Kind.RESUME_RECORDING, profile); }
    }

    private int token = -1;
    private boolean live;
    private boolean running;
    private final ArrayDeque<Kind> survey = new ArrayDeque<>();
    private boolean scanPending;
    private String resumeProfile = "";

    /** A new connection, demo or replay session becomes the current one; whatever the previous one still wanted is dropped. */
    synchronized void open(int token, boolean live) {
        this.token = token; this.live = live; running = false; clear();
    }

    /** The connection ended (disconnect, loss without reconnect, shutdown). */
    synchronized void close() { token = -1; live = false; running = false; clear(); }

    private void clear() { survey.clear(); scanPending = false; resumeProfile = ""; }

    /** REQ-057.6: exactly one caller wins the right to run a job; the other gets false and no plan state changes. */
    synchronized boolean tryStart() {
        if (running) return false;
        running = true; return true;
    }

    /** True while the plan still holds work for this connection that has not been handed out. */
    synchronized boolean pending(int token) {
        return token == this.token && (!survey.isEmpty() || scanPending);
    }

    /**
     * The inventory of a fresh live connection finished (REQ-057.1, REQ-057.3).
     * @param manufacturerKnown the inventory identified a Knowledge manufacturer
     * @param vehicleCreated this connection created a new vehicle record
     * @param interruptedProfile the named profile an earlier loss interrupted, or ""
     */
    synchronized Command connected(int token, boolean inventoryOk, boolean manufacturerKnown, boolean vehicleCreated,
                                   boolean surveyOn, boolean scanWanted, String interruptedProfile) {
        if (token != this.token || !live) return Command.NONE;
        clear();
        if (inventoryOk) {
            if (surveyOn && manufacturerKnown) {
                survey.add(Kind.ECU_DISCOVER);
                if (vehicleCreated) survey.add(Kind.AVAILABILITY);
            }
            scanPending = scanWanted;
        }
        resumeProfile = interruptedProfile == null ? "" : interruptedProfile;
        return next(true, scanWanted);
    }

    /** A job finished (REQ-057.4: a failed job drops the rest of the survey; the scan and the resume still follow once). */
    synchronized Command jobFinished(int token, boolean ok, boolean scanWanted) {
        if (token != this.token) return Command.NONE;
        running = false;
        return next(ok, scanWanted);
    }

    /** The user's manual inventory finished (REQ-057.2): survey (and scan) follow only with the survey setting on, never a resume. */
    synchronized Command manualInventoryFinished(int token, boolean ok, boolean surveyOn, boolean scanWanted) {
        if (token != this.token) return Command.NONE;
        running = false;
        if (ok && surveyOn && live) {
            clear();
            survey.add(Kind.ECU_DISCOVER);
            survey.add(Kind.AVAILABILITY);
            scanPending = scanWanted;
        }
        return next(ok, scanWanted);
    }

    /** A handed-out command was not started (busy, blocked): same as a failed job, and nothing stays queued behind it. */
    synchronized Command jobRejected(int token, boolean scanWanted) {
        if (token != this.token) return Command.NONE;
        return next(false, scanWanted);
    }

    private Command next(boolean ok, boolean scanWanted) {
        if (!live) { clear(); return Command.NONE; }
        if (ok && !survey.isEmpty()) return Command.of(survey.poll());
        survey.clear();
        if (scanPending) {
            scanPending = false;
            if (scanWanted) return Command.of(Kind.DTC_SCAN);
        }
        if (!resumeProfile.isEmpty()) {
            String profile = resumeProfile; resumeProfile = "";
            return Command.resume(profile);
        }
        return Command.NONE;
    }
}
