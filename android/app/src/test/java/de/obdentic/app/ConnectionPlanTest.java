package de.obdentic.app;

import static de.obdentic.app.ConnectionPlan.Kind.AVAILABILITY;
import static de.obdentic.app.ConnectionPlan.Kind.DTC_SCAN;
import static de.obdentic.app.ConnectionPlan.Kind.ECU_DISCOVER;
import static de.obdentic.app.ConnectionPlan.Kind.NONE;
import static de.obdentic.app.ConnectionPlan.Kind.RESUME_RECORDING;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class ConnectionPlanTest {
    private static final int T = 7;

    private static List<ConnectionPlan.Kind> kinds(ConnectionPlan plan, ConnectionPlan.Command first, boolean ok, boolean scanWanted) {
        List<ConnectionPlan.Kind> out = new ArrayList<>();
        ConnectionPlan.Command c = first;
        while (c.kind != NONE) {
            out.add(c.kind);
            if (c.kind == RESUME_RECORDING) break;
            assertTrue("a handed-out job can be started", plan.tryStart());
            c = plan.jobFinished(T, ok, scanWanted);
        }
        return out;
    }

    private static ConnectionPlan live() { ConnectionPlan plan = new ConnectionPlan(); plan.open(T, true); return plan; }

    @Test public void req057_1_everyCombinationOfManufacturerVehicleAndScan() {
        boolean[] bools = {false, true};
        for (boolean known : bools) for (boolean created : bools) for (boolean scan : bools) {
            ConnectionPlan plan = live();
            ConnectionPlan.Command first = plan.connected(T, true, known, created, true, scan, "fahrt");
            List<ConnectionPlan.Kind> expected = new ArrayList<>();
            if (known) { expected.add(ECU_DISCOVER); if (created) expected.add(AVAILABILITY); }
            if (scan) expected.add(DTC_SCAN);
            expected.add(RESUME_RECORDING);
            String name = "known=" + known + " created=" + created + " scan=" + scan;
            assertEquals(name, expected, kinds(plan, first, true, scan));
        }
    }

    @Test public void req057_1_withoutTheSurveySettingOnlyScanAndResumeFollow() {
        ConnectionPlan plan = live();
        ConnectionPlan.Command first = plan.connected(T, true, true, true, false, true, "fahrt");
        assertEquals(List.of(DTC_SCAN, RESUME_RECORDING), kinds(plan, first, true, true));
    }

    @Test public void req057_1_resumeNamesTheInterruptedProfileAndIsHandedOutOnce() {
        ConnectionPlan plan = live();
        ConnectionPlan.Command c = plan.connected(T, true, false, false, true, false, "fahrt");
        assertEquals(RESUME_RECORDING, c.kind);
        assertEquals("fahrt", c.profile);
        assertEquals(NONE, plan.jobFinished(T, true, false).kind);
        assertEquals(NONE, plan.jobRejected(T, false).kind);
    }

    @Test public void req057_2_manualInventoryRunsSurveyThenScanAndNeverResumes() {
        ConnectionPlan plan = live();
        assertTrue(plan.tryStart());
        ConnectionPlan.Command first = plan.manualInventoryFinished(T, true, true, true);
        assertEquals(List.of(ECU_DISCOVER, AVAILABILITY, DTC_SCAN), kinds(plan, first, true, true));
    }

    @Test public void req057_2_manualInventoryWithSurveyOffReturnsNothing() {
        ConnectionPlan plan = live();
        assertTrue(plan.tryStart());
        assertEquals(NONE, plan.manualInventoryFinished(T, true, false, true).kind);
        assertTrue("the finished job released the claim", plan.tryStart());
    }

    @Test public void req057_3_failedInventoryReturnsNoJobButStillResumesInLive() {
        ConnectionPlan plan = live();
        ConnectionPlan.Command c = plan.connected(T, false, true, true, true, true, "fahrt");
        assertEquals(RESUME_RECORDING, c.kind);
        assertEquals(NONE, plan.jobFinished(T, true, true).kind);
        ConnectionPlan again = live();
        assertEquals(NONE, again.connected(T, false, true, true, true, true, "").kind);
    }

    @Test public void req057_3_demoAndReplayReturnNothing() {
        ConnectionPlan plan = new ConnectionPlan();
        plan.open(T, false);
        assertEquals(NONE, plan.connected(T, true, true, true, true, true, "fahrt").kind);
        assertTrue(plan.tryStart());
        assertEquals(NONE, plan.manualInventoryFinished(T, true, true, true).kind);
        assertEquals(NONE, plan.jobFinished(T, true, true).kind);
        assertFalse(plan.pending(T));
    }

    @Test public void req057_4_failedSurveyJobDropsTheRestButScanAndResumeFollowOnce() {
        ConnectionPlan plan = live();
        ConnectionPlan.Command first = plan.connected(T, true, true, true, true, true, "fahrt");
        assertEquals(ECU_DISCOVER, first.kind);
        assertTrue(plan.tryStart());
        ConnectionPlan.Command scan = plan.jobFinished(T, false, true);
        assertEquals("the availability check is dropped", DTC_SCAN, scan.kind);
        assertTrue(plan.tryStart());
        ConnectionPlan.Command resume = plan.jobFinished(T, false, true);
        assertEquals("a failed scan is only its own result", RESUME_RECORDING, resume.kind);
        assertEquals(NONE, plan.jobFinished(T, true, true).kind);
        assertFalse("nothing stays queued for a later user job", plan.pending(T));
    }

    @Test public void req057_4_rejectedJobIsTreatedLikeAFailedOne() {
        ConnectionPlan plan = live();
        assertEquals(ECU_DISCOVER, plan.connected(T, true, true, true, true, true, "fahrt").kind);
        assertEquals(DTC_SCAN, plan.jobRejected(T, true).kind);
        assertEquals(RESUME_RECORDING, plan.jobRejected(T, true).kind);
        assertEquals(NONE, plan.jobRejected(T, true).kind);
        assertFalse(plan.pending(T));
    }

    @Test public void req057_4_scanTheUserSwitchedOffInTheMeantimeIsNotStarted() {
        ConnectionPlan plan = live();
        assertEquals(ECU_DISCOVER, plan.connected(T, true, true, false, true, true, "").kind);
        assertTrue(plan.tryStart());
        assertEquals(NONE, plan.jobFinished(T, true, false).kind);
    }

    @Test public void req057_5_eventsOfAReplacedOrEndedConnectionChangeNothing() {
        ConnectionPlan plan = live();
        assertEquals(ECU_DISCOVER, plan.connected(T, true, true, true, true, true, "fahrt").kind);
        assertTrue(plan.tryStart());
        assertEquals(NONE, plan.jobFinished(T - 1, true, true).kind);
        assertEquals(NONE, plan.jobRejected(T - 1, true).kind);
        assertEquals(NONE, plan.manualInventoryFinished(T - 1, true, true, true).kind);
        assertEquals(NONE, plan.connected(T - 1, true, true, true, true, true, "x").kind);
        assertFalse("a stale event did not release the running job", plan.tryStart());
        assertTrue(plan.pending(T));
        assertFalse(plan.pending(T - 1));
        assertEquals("the current connection continues unchanged", AVAILABILITY, plan.jobFinished(T, true, true).kind);

        plan.open(T + 1, true);
        assertEquals("the replaced connection's work is gone", NONE, plan.jobFinished(T, true, true).kind);
        assertFalse(plan.pending(T));
        plan.close();
        assertEquals(NONE, plan.jobFinished(T + 1, true, true).kind);
    }

    @Test public void req057_6_exactlyOneOfTwoSimultaneousStartsWins() throws Exception {
        for (int round = 0; round < 200; round++) {
            ConnectionPlan plan = live();
            AtomicInteger winners = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1), done = new CountDownLatch(2);
            Runnable r = () -> { try { go.await(); } catch (InterruptedException e) { return; } if (plan.tryStart()) winners.incrementAndGet(); done.countDown(); };
            new Thread(r).start(); new Thread(r).start();
            go.countDown(); done.await();
            assertEquals(1, winners.get());
            assertFalse("the loser changed no state: the claim is still held", plan.tryStart());
            plan.jobFinished(T, true, false);
            assertTrue("finishing released the claim", plan.tryStart());
        }
    }

    @Test public void req057_7_onlyTheClosedCommandSetAndTheInterruptedProfileAreHandedOut() {
        ConnectionPlan plan = live();
        ConnectionPlan.Command c = plan.connected(T, true, true, true, true, true, "fahrt");
        List<ConnectionPlan.Kind> seen = kinds(plan, c, true, true);
        assertTrue(List.of(ECU_DISCOVER, AVAILABILITY, DTC_SCAN, RESUME_RECORDING).containsAll(seen));
        assertEquals(1, seen.stream().filter(k -> k == RESUME_RECORDING).count());
        assertEquals("fahrt", plan.connected(T, true, false, false, true, false, "fahrt").profile);
    }
}
