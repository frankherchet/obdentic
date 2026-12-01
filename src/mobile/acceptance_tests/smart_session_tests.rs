//! #395 Smart session scheduler (REQ-040.1/.2/.3/.5/.6/.7/.9/.11/.12) through the virtual multi-ECU harness.
//!
//! Scheduler entry points and their acceptance checks (the PR carries the same table):
//!
//! | entry point | checks |
//! |---|---|
//! | start Smart | `req_040_1_start_*`, `req_040_12_start_is_refused_while_a_manual_session_runs` |
//! | demand appears | `req_040_5_demand_*`, `req_040_5_nothing_is_activated_before_the_first_pass` |
//! | demand disappears | `req_040_5_demand_disappearing_*`, `req_040_1_no_activation_limit_*` |
//! | maintenance due | `req_040_2_*` |
//! | retry/backoff | `req_040_5_transient_*`, `req_040_5_unconfirmed_*`, `req_040_5_definitive_*`, `req_040_5_correction_4_*` |
//! | NRC | `req_040_5_nrc_*`, `req_040_5_keepalive_*` |
//! | session loss | `req_040_5_two_unanswered_*`, `req_040_5_correction_4_*`, `req_040_5_keepalive_loss_*` |
//! | capacity | `req_040_11_*` |
//! | conflicting work ends Smart | `req_040_7_conflicting_work_*`, `req_040_7_run_end_*` |
//! | stop | `req_040_7_user_stop_*`, `req_040_6_shared_uncertainty_*` |
//! | disconnect | `req_040_7_disconnect_*` |
//!
//! Time is a logical clock handed to `smart_step`; the adapter's virtual clock is advanced to the same instants so
//! the modelled S3 timer agrees with it.
use super::harness_transport::{engaged, Behavior, TraceProbe, VirtualAdapter};
use super::run;
use crate::{
    elm::ResponderIdentity,
    mobile::{
        register::{Assumed, Isolation, Observed},
        smart_session::Needed,
        MobileCore,
    },
    topology::{AddressingContext, Protocol, ProtocolContext, RequestAddress, RequestTarget},
};
use serde_json::{json, Value};
use std::time::{Duration, Instant};

const SESSION_KEY: &str = "air.intercooler_outlet_temperature";
const SECOND_KEY: &str = "dpf.field_limit";
const DEFAULT_KEY: &str = "air.charge_limit_overcharge";
const FAR: u64 = 1_000_000;
const A: &str = "221628\r";
const B: &str = "2211F6\r";
const GOOD_A: &str = "7E8 05 62 16 28 0B 54";

/// One request the scheduler caused: when (logical ms), what, and the full report.
struct Event {
    ms: u64,
    action: String,
    requests: Vec<String>,
    report: Value,
}

struct Drive {
    core: MobileCore<VirtualAdapter>,
    probe: TraceProbe,
    base: Instant,
    base_ms: u64,
    mark: usize,
    header: String,
    t: u64,
    templates: Vec<Needed>,
    /// Logical time of the latest read the scheduler made: the planner's next read is due 400 ms later.
    last_read: Option<u64>,
}

/// A negative response `7F <sid> <code>` from the engine ECU.
fn negative(sid: u8, code: u8) -> String {
    format!("7E8 03 7F {sid:02X} {code:02X}")
}

fn smart_run(core: &mut MobileCore<VirtualAdapter>) {
    let catalog = run(core, "catalog", "");
    let revision = catalog["data"]["knowledge_revision"].as_str().unwrap();
    let start = json!({"run":"run-a","goal_definition":crate::mobile::coverage::GOAL_DEFINITION,
        "knowledge_revision":revision})
    .to_string();
    assert_eq!(run(core, "coverage.live.start", &start)["ok"], true);
    assert_eq!(
        run(core, "smart.plan.start", r#"{"unsupported":[]}"#)["ok"],
        true
    );
    let started = run(core, "smart.session.start", "");
    assert_eq!(started["ok"], true, "{started}");
}

fn drive() -> Drive {
    let (mut core, probe) = engaged();
    probe.instant_responses();
    // The production link buffers frames outside a request (REQ-040.4).
    probe.buffer_unsolicited();
    probe.set_did("7E0", 0x11F6, &[0x0B, 0x54], true);
    smart_run(&mut core);
    let base = probe.clock_now();
    let templates = [SESSION_KEY, SECOND_KEY]
        .iter()
        .map(|key| {
            let (needed, rejected) = core
                .resolve_needed(
                    base,
                    &json!({"first_pass_done":true,"needed":[{"key":key}]}),
                )
                .unwrap();
            assert!(rejected.is_empty(), "{rejected:?}");
            needed.into_iter().next().unwrap()
        })
        .collect();
    let mark = probe.len();
    let base_ms = probe.now_ms();
    Drive {
        core,
        probe,
        base,
        base_ms,
        mark,
        header: String::new(),
        t: 0,
        templates,
        last_read: None,
    }
}

impl Drive {
    fn at(&self, ms: u64) -> Instant {
        self.base + Duration::from_millis(ms)
    }

    /// The adapter's clock follows the logical one, so the modelled ECU S3 timer expires when it should.
    fn sync(&self, ms: u64) {
        let target = self.base_ms + ms;
        let now = self.probe.now_ms();
        if target > now {
            self.probe.advance_ms(target - now);
        }
    }

    /// A planner goal for `signal` on the validated engine target.
    fn need(&self, signal: &str, due_ms: u64, priority: u8) -> Needed {
        let template = self
            .templates
            .iter()
            .find(|needed| needed.signal == signal)
            .unwrap();
        let mut needed = template.clone();
        needed.due = self.at(due_ms);
        needed.priority = priority;
        needed
    }

    /// The same goal addressed to another present ECU (`request` / `response` headers).
    fn on(&self, needed: &Needed, request: &str, response: &str) -> Needed {
        let mut other = needed.clone();
        other.target = RequestTarget::concrete(
            ProtocolContext::new(Protocol::Obd2, AddressingContext::Physical),
            RequestAddress::new("elm-header", request),
        );
        other.responder = ResponderIdentity::ElmHeader(response.into());
        other
    }

    fn step(&mut self, ms: u64, needed: Vec<Needed>) -> Value {
        self.sync(ms);
        self.core
            .smart_step(self.probe.clock_now(), needed)
            .unwrap()
    }

    /// The requests since the last call as `<header>:<wire>`; header setup lines only track the header.
    fn requests(&mut self) -> Vec<String> {
        let mut out = Vec::new();
        for wire in self.probe.wires_since(self.mark) {
            if let Some(header) = wire.strip_prefix("ATSH ") {
                self.header = header.trim().to_owned();
            } else if !wire.starts_with("AT") {
                out.push(format!("{}:{}", self.header, wire.trim()));
            }
        }
        self.mark = self.probe.len();
        out
    }

    /// Runs steps from the current time to `to`: an action repeats at the same instant, an idle report moves the
    /// clock to its wake-up.
    fn pump(&mut self, to: u64, wants: &dyn Fn(&Drive, u64) -> Vec<Needed>) -> Vec<Event> {
        self.pump_with(to, wants, &mut |_, _| {})
    }

    fn pump_with(
        &mut self,
        to: u64,
        wants: &dyn Fn(&Drive, u64) -> Vec<Needed>,
        before: &mut dyn FnMut(&mut MobileCore<VirtualAdapter>, u64),
    ) -> Vec<Event> {
        let mut events = Vec::new();
        while self.t <= to {
            before(&mut self.core, self.t);
            self.requests();
            let needed = wants(self, self.t);
            let report = self.step(self.t, needed);
            let requests = self.requests();
            if report["stopped"].is_object() {
                events.push(Event {
                    ms: self.t,
                    action: "stopped".into(),
                    requests,
                    report,
                });
                break;
            }
            if report["action"] == "idle" {
                match report["next_wake_ms"].as_u64() {
                    Some(wait) => self.t += wait,
                    None => self.t = to + 1,
                }
            } else {
                assert!(events.len() < 400, "the scheduler does not settle");
                if report["action"] == "read" {
                    self.last_read = Some(self.t);
                }
                events.push(Event {
                    ms: self.t,
                    action: report["action"].as_str().unwrap().to_owned(),
                    requests,
                    report,
                });
            }
        }
        self.t = to;
        events
    }

    fn entry(&self, index: usize) -> &crate::mobile::register::SessionEntry {
        &self.core.uds.targets[index]
    }
}

/// The logical times of every event that sent `request` (as `<header>:<wire>`).
fn times(events: &[Event], request: &str) -> Vec<u64> {
    events
        .iter()
        .filter(|event| event.requests.iter().any(|sent| sent == request))
        .map(|event| event.ms)
        .collect()
}

fn sequence(events: &[Event]) -> Vec<(u64, String)> {
    events
        .iter()
        .flat_map(|event| event.requests.iter().map(|sent| (event.ms, sent.clone())))
        .collect()
}

fn pairs(list: &[(u64, &str)]) -> Vec<(u64, String)> {
    list.iter()
        .map(|(ms, wire)| (*ms, (*wire).to_owned()))
        .collect()
}

/// The engine session signal is wanted, due at once.
fn engine_now(drive: &Drive, _ms: u64) -> Vec<Needed> {
    let due = drive.last_read.map_or(0, |last| last + 400);
    vec![drive.need(SESSION_KEY, due, 0)]
}

/// The engine session signal is wanted but nothing to read for a long time.
fn engine_held(drive: &Drive, _ms: u64) -> Vec<Needed> {
    vec![drive.need(SESSION_KEY, FAR, 0)]
}

// ------------------------------------------------------------------------------------------------------
// start Smart
// ------------------------------------------------------------------------------------------------------

// REQ-040.1: Smart sessions exist only inside a user-started Smart run; refusing the start sends nothing.
#[test]
fn req_040_1_start_is_refused_outside_a_smart_run_and_sends_nothing() {
    let (mut core, probe) = engaged();
    let mark = probe.len();
    let refused = run(&mut core, "smart.session.start", "");
    assert_eq!(refused["ok"], false, "{refused}");
    assert!(
        refused["error"].as_str().unwrap().contains("Smart run"),
        "{refused}"
    );
    let step = run(&mut core, "smart.session.step", "{}");
    assert_eq!(step["ok"], false, "{step}");
    assert!(probe.wires_since(mark).is_empty());
}

// REQ-040.1: starting Smart sends nothing and activates nothing; a session needs demand.
#[test]
fn req_040_1_start_activates_nothing_without_demand() {
    let mut d = drive();
    assert!(d.requests().is_empty(), "start sent traffic");
    let events = d.pump(60_000, &|_, _| Vec::new());
    assert!(events.is_empty(), "{:?}", sequence(&events));
    assert!(d.requests().is_empty());
    let again = run(&mut d.core, "smart.session.start", "");
    assert_eq!(again["ok"], false, "already running: {again}");
}

// REQ-040.12: Smart and the manual session never run together.
#[test]
fn req_040_12_start_is_refused_while_a_manual_session_runs() {
    let (mut core, probe) = engaged();
    let catalog = run(&mut core, "catalog", "");
    let revision = catalog["data"]["knowledge_revision"].as_str().unwrap();
    run(
        &mut core,
        "coverage.live.start",
        &json!({"run":"r","goal_definition":crate::mobile::coverage::GOAL_DEFINITION,
            "knowledge_revision":revision})
        .to_string(),
    );
    run(&mut core, "smart.plan.start", r#"{"unsupported":[]}"#);
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    let mark = probe.len();
    let refused = run(&mut core, "smart.session.start", "");
    assert_eq!(refused["ok"], false, "{refused}");
    assert!(probe.wires_since(mark).is_empty());
}

// REQ-040.1: the Smart run ending ends the sessions' right to run, even when the caller keeps stepping.
#[test]
fn req_040_1_a_ended_smart_run_stops_the_scheduler() {
    let mut d = drive();
    d.pump(0, &engine_held);
    let stopped = run(
        &mut d.core,
        "smart.plan.stop",
        r#"{"now_us":0,"reason":"user"}"#,
    );
    assert_eq!(stopped["smart_session"]["reason"], "run_ended", "{stopped}");
    let mark = d.probe.len();
    let step = run(&mut d.core, "smart.session.step", "{}");
    assert_eq!(step["ok"], false, "{step}");
    assert_eq!(d.probe.wires_since(mark).len(), 0);
}

// ------------------------------------------------------------------------------------------------------
// demand appears / disappears
// ------------------------------------------------------------------------------------------------------

// REQ-040.5: a session is activated on demand only after the target's default-session first pass.
#[test]
fn req_040_5_nothing_is_activated_before_the_first_pass() {
    let mut d = drive();
    let mut waiting = d.need(SESSION_KEY, 0, 0);
    waiting.first_pass_done = false;
    let events = d.pump(10_000, &|_, _| vec![waiting.clone()]);
    assert!(events.is_empty(), "{:?}", sequence(&events));
    assert!(d.requests().is_empty());
}

// REQ-040.1, REQ-040.3, REQ-040.5: demand activates exactly the validated target with exactly `10 03`; the
// activation is not a measurement; the register shows observed and assumed state.
#[test]
fn req_040_5_demand_appearing_activates_the_validated_target_with_ten_zero_three() {
    let mut d = drive();
    let report = d.step(0, vec![d.need(SESSION_KEY, FAR, 0)]);
    assert_eq!(report["action"], "activate", "{report}");
    assert_eq!(report["ok"], true, "{report}");
    assert_eq!(report["target"], json!({"request":"7E0","responder":"7E8"}));
    assert!(report["read"].is_null(), "an activation is no measurement");
    assert_eq!(report["sessions"], 1);
    assert_eq!(
        d.probe.wires_since(d.mark),
        ["ATSH 7E0\r", "ATCRA 7E8\r", "1003\r"]
    );
    assert_eq!(d.entry(0).observed, Observed::Extended);
    assert_eq!(d.entry(0).assumed, Assumed::Extended);
    assert_eq!(d.probe.session_of("7E0"), "extended");
}

// REQ-040.5, REQ-040.1: a session no goal needs is closed with `10 01`; a later need activates it again. No
// limit of one activation applies.
#[test]
fn req_040_5_demand_disappearing_closes_the_session() {
    let mut d = drive();
    let events = d.pump(0, &engine_held);
    assert_eq!(sequence(&events), pairs(&[(0, "7E0:1003")]));
    let events = d.pump(100, &|_, _| Vec::new());
    assert_eq!(sequence(&events), pairs(&[(0, "7E0:1001")]));
    assert_eq!(d.entry(0).observed, Observed::Default);
    assert_eq!(d.entry(0).assumed, Assumed::Default);
    assert_eq!(d.probe.session_of("7E0"), "default");
    // Demand again, three times: every need activates again, no hard cap.
    let mut activations = 1;
    for round in 1..=3_u64 {
        let wants = |d: &Drive, _: u64| vec![d.need(SESSION_KEY, FAR, 0)];
        d.t = round * 1_000;
        let up = d.pump(round * 1_000, &wants);
        activations += times(&up, "7E0:1003").len();
        d.t = round * 1_000 + 500;
        let down = d.pump(round * 1_000 + 500, &|_, _| Vec::new());
        assert_eq!(sequence(&down).len(), 1, "close after round {round}");
    }
    assert_eq!(activations, 4);
}

// REQ-040.12: eligibility stays engine-first: a default-session or unknown signal is no session goal.
#[test]
fn req_040_12_only_engine_session_signals_are_eligible() {
    let mut d = drive();
    let argument = json!({"first_pass_done":true,"needed":[
        {"key":DEFAULT_KEY},{"key":"no.such.signal"},{"key":"engine.rpm"}]})
    .to_string();
    let report = run(&mut d.core, "smart.session.step", &argument);
    assert_eq!(report["ok"], true, "{report}");
    assert_eq!(report["data"]["action"], "idle", "{report}");
    assert_eq!(report["data"]["rejected"].as_array().unwrap().len(), 3);
    assert!(d.requests().is_empty());
}

// REQ-040.1: the JSON action is the production entry: signal keys in, one request per step out.
#[test]
fn req_040_1_the_step_action_names_signals_and_never_addresses() {
    let mut d = drive();
    let argument = json!({"first_pass_done":true,"needed":[
        {"key":SESSION_KEY,"priority":0,"due_in_ms":0}]})
    .to_string();
    let activated = run(&mut d.core, "smart.session.step", &argument);
    assert_eq!(activated["data"]["action"], "activate", "{activated}");
    let read = run(&mut d.core, "smart.session.step", &argument);
    assert_eq!(read["data"]["action"], "read", "{read}");
    assert_eq!(read["data"]["effect"], "value", "{read}");
    assert!(read["data"]["read"]["value"].is_number(), "{read}");
    assert_eq!(read["uds"]["targets"][0]["observed"], "extended");
    assert_eq!(read["uds"]["targets"][0]["assumed"], "extended");
    assert_eq!(
        d.requests(),
        ["7E0:1003", "7E0:221628"],
        "only the closed vocabulary"
    );
    let first_pass = run(
        &mut d.core,
        "smart.session.step",
        &json!({"first_pass_done":false,"needed":[{"key":SESSION_KEY}]}).to_string(),
    );
    assert_eq!(first_pass["ok"], true, "{first_pass}");
}

// REQ-040.3: everything a whole Smart session life puts on the wire is in the closed vocabulary.
#[test]
fn req_040_3_only_the_closed_vocabulary_reaches_the_vehicle() {
    let mut d = drive();
    let start = d.probe.len();
    d.probe.add_ecu("7E1", "7E9");
    let wants = |d: &Drive, _: u64| {
        let engine = d.need(SESSION_KEY, d.last_read.map_or(0, |last| last + 400), 0);
        vec![d.on(&engine, "7E1", "7E9"), engine]
    };
    d.pump(9_000, &wants);
    d.pump(9_500, &|_, _| Vec::new());
    let stopped = run(&mut d.core, "smart.session.stop", "");
    assert_eq!(stopped["ok"], true, "{stopped}");
    let wires = d.probe.wires_since(start);
    let allowed = |wire: &str| {
        matches!(wire, "1003\r" | "1001\r" | "3E80\r" | "221628\r")
            || wire.starts_with("ATSH 7")
            || wire.starts_with("ATCRA 7")
    };
    let smart_wires = wires;
    assert!(!smart_wires.is_empty());
    for wire in &smart_wires {
        assert!(allowed(wire), "outside the closed vocabulary: {wire:?}");
    }
    for service in ["2E", "2F", "27", "31", "11", "14", "28", "85"] {
        assert!(
            smart_wires.iter().all(|wire| !wire.starts_with(service)),
            "service {service} on the wire"
        );
    }
}

// ------------------------------------------------------------------------------------------------------
// maintenance due (REQ-040.2)
// ------------------------------------------------------------------------------------------------------

// REQ-040.2: tester present goes to the target only when due, never earlier than 2 s after its last activation or
// tester present; with nothing due the scheduler idles until the deadline.
#[test]
fn req_040_2_tester_present_is_never_sent_earlier_than_two_seconds() {
    let mut d = drive();
    assert_eq!(d.step(0, engine_held(&d, 0))["action"], "activate");
    let early = d.step(1_999, engine_held(&d, 0));
    assert_eq!(early["action"], "idle", "{early}");
    assert_eq!(early["next_wake_ms"], 1, "wakes at the deadline: {early}");
    assert!(!d.requests().contains(&"7E0:3E80".to_owned()));
    let due = d.step(2_000, engine_held(&d, 0));
    assert_eq!(due["action"], "maintain", "{due}");
    assert_eq!(d.requests(), ["7E0:3E80"]);
    // The suppressed reply is the normal case, not an isolation and no observation.
    assert_eq!(d.entry(0).isolation, Isolation::Open);
    assert_eq!(d.entry(0).assumed_at(d.at(2_000)), Assumed::Extended);
    // The next deadline is 2 s after this tester present.
    let next = d.step(3_999, engine_held(&d, 0));
    assert_eq!(next["action"], "idle", "{next}");
    let again = d.step(4_000, engine_held(&d, 0));
    assert_eq!(again["action"], "maintain", "{again}");
}

// REQ-040.2: the tester-present cadence over a whole run is every 2 s, no more often, no less often.
#[test]
fn req_040_2_tester_present_keeps_a_two_second_cadence() {
    let mut d = drive();
    let events = d.pump(10_000, &engine_held);
    assert_eq!(
        times(&events, "7E0:3E80"),
        [2_000, 4_000, 6_000, 8_000, 10_000]
    );
    assert_eq!(d.probe.session_of("7E0"), "extended");
}

// REQ-040.2: reads never renew the maintenance time: a read at 1.5 s leaves the deadline at 2 s.
#[test]
fn req_040_2_reads_do_not_renew_maintenance() {
    let mut d = drive();
    d.step(0, vec![d.need(SESSION_KEY, 1_500, 0)]);
    let before = d.entry(0).maintained_at;
    let read = d.step(1_500, vec![d.need(SESSION_KEY, 1_500, 0)]);
    assert_eq!(read["action"], "read", "{read}");
    assert_eq!(d.entry(0).maintained_at, before);
    let early = d.step(1_999, vec![d.need(SESSION_KEY, FAR, 0)]);
    assert_eq!(early["action"], "idle", "{early}");
    assert_eq!(
        d.step(2_000, vec![d.need(SESSION_KEY, FAR, 0)])["action"],
        "maintain"
    );
}

// REQ-040.2: due maintenance takes priority over a due read and over a close; maintenance is never skipped for
// reads.
#[test]
fn req_040_2_maintenance_comes_before_a_due_read() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    let wants = vec![d.need(SESSION_KEY, 2_000, 0)];
    let first = d.step(2_000, wants.clone());
    assert_eq!(first["action"], "maintain", "{first}");
    let second = d.step(2_000, wants);
    assert_eq!(second["action"], "read", "{second}");
    assert_eq!(d.requests(), ["7E0:1003", "7E0:3E80", "7E0:221628"]);
}

// REQ-040.2: earliest deadline first among several sessions; each target gets tester present only on its own
// deadline, addressed to itself.
#[test]
fn req_040_2_earliest_deadline_first_between_two_sessions() {
    let mut d = drive();
    d.probe.add_ecu("7E1", "7E9");
    let wants = |d: &Drive, _: u64| {
        let engine = d.need(SESSION_KEY, FAR, 0);
        vec![d.on(&engine, "7E1", "7E9"), engine]
    };
    // 7E0 active at 0; the second session is admitted only after a maintenance cost was measured, at 2000.
    let events = d.pump(2_000, &wants);
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E0:1003"), (2_000, "7E0:3E80"), (2_000, "7E1:1003")])
    );
    // Deadlines: 7E0 at 4000, 7E1 at 4000 (activated at 2000). A later activation time moves it behind.
    let events = d.pump(9_000, &wants);
    let tp: Vec<(u64, String)> = sequence(&events)
        .into_iter()
        .filter(|(_, wire)| wire.ends_with("3E80"))
        .collect();
    assert_eq!(
        tp,
        pairs(&[
            (4_000, "7E0:3E80"),
            (4_000, "7E1:3E80"),
            (6_000, "7E0:3E80"),
            (6_000, "7E1:3E80"),
            (8_000, "7E0:3E80"),
            (8_000, "7E1:3E80"),
        ])
    );
}

// REQ-040.2: the earlier deadline is served first, not the first slot. 7E1 (priority 0) is activated first and
// maintained at 2000; 7E0 becomes ready only at 2300. At 4400 both are due: 7E1's deadline (4000) is earlier than
// 7E0's (4300), although 7E0 was demanded first.
#[test]
fn req_040_2_the_earlier_deadline_is_served_first() {
    let mut d = drive();
    d.probe.add_ecu("7E1", "7E9");
    let wants = |d: &Drive, ms: u64| {
        let mut engine = d.need(SESSION_KEY, FAR, 1);
        engine.first_pass_done = ms >= 2_300;
        let other = d.on(&d.need(SESSION_KEY, FAR, 0), "7E1", "7E9");
        vec![engine, other]
    };
    let events = d.pump(2_000, &wants);
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E1:1003"), (2_000, "7E1:3E80")])
    );
    let ready = d.step(2_300, wants(&d, 2_300));
    assert_eq!(ready["target"]["request"], "7E0", "{ready}");
    assert_eq!(ready["action"], "activate");
    // The caller was away until 4400: both are due in the same step.
    let first = d.step(4_400, wants(&d, 4_400));
    assert_eq!(first["target"]["request"], "7E1", "{first}");
    assert_eq!(first["action"], "maintain");
    let second = d.step(4_400, wants(&d, 4_400));
    assert_eq!(second["target"]["request"], "7E0", "{second}");
    assert_eq!(second["action"], "maintain");
}

// REQ-040.2, REQ-040.6: a session overdue beyond the 4 s horizon is no longer assumed: no read goes to it, it is
// re-verified by a new `10 03`, and that is not an isolation.
#[test]
fn req_040_2_an_overdue_session_is_re_verified_not_isolated() {
    let mut d = drive();
    d.step(0, engine_now(&d, 0));
    assert_eq!(d.probe.session_of("7E0"), "extended");
    // The caller was blocked for 6 s: the deadline was missed and the model ECU's S3 (5 s) ran out.
    d.sync(6_000);
    assert_eq!(d.entry(0).assumed_at(d.at(6_000)), Assumed::Unconfirmed);
    assert_eq!(
        d.probe.session_of("7E0"),
        "default",
        "the model ECU lost it"
    );
    let report = d.step(6_000, engine_now(&d, 0));
    assert_eq!(
        report["action"], "activate",
        "no read under Unconfirmed: {report}"
    );
    assert_eq!(d.requests(), ["7E0:1003", "7E0:1003"]);
    assert_eq!(d.entry(0).isolation, Isolation::Open);
    assert_eq!(d.entry(0).assumed_at(d.at(5_000)), Assumed::Extended);
    let read = d.step(5_000, engine_now(&d, 0));
    assert_eq!(read["action"], "read", "{read}");
    assert_eq!(read["effect"], "value", "{read}");
}

// ------------------------------------------------------------------------------------------------------
// retry / backoff
// ------------------------------------------------------------------------------------------------------

fn refuse_activation(probe: &TraceProbe, code: u8, times: usize) {
    for _ in 0..times {
        probe.script(
            "1003\r",
            Some("7E0"),
            Behavior::reply(&[&negative(0x10, code)]),
        );
    }
}

// REQ-040.5: a transient refusal backs off 2 s, then 4 s; the third ends the episode with a 60 s cool-down; a new
// episode starts afterwards. The bound is a rate, not a count.
#[test]
fn req_040_5_transient_refusal_backs_off_then_cools_down_and_repeats() {
    let mut d = drive();
    refuse_activation(&d.probe, 0x22, 6);
    let events = d.pump(75_000, &engine_now);
    assert_eq!(
        times(&events, "7E0:1003"),
        [0, 2_000, 6_000, 66_000, 68_000, 72_000]
    );
    let third = events
        .iter()
        .find(|event| event.ms == 6_000 && event.action == "activate")
        .unwrap();
    assert_eq!(third.report["targets"][0]["standing"], "cool_down");
    assert_eq!(third.report["targets"][0]["wait_ms"], 60_000);
    // A refused activation is observed, the session stays default; no read, no tester present.
    assert!(times(&events, "7E0:221628").is_empty());
    assert!(times(&events, "7E0:3E80").is_empty());
    assert_eq!(d.entry(0).observed, Observed::Refused(0x22));
    assert_eq!(d.entry(0).assumed, Assumed::Default);
}

// REQ-040.5: NRC 37, 92 and 93 are transient too.
#[test]
fn req_040_5_transient_refusal_codes_are_22_37_92_93() {
    for code in [0x22, 0x37, 0x92, 0x93] {
        let mut d = drive();
        refuse_activation(&d.probe, code, 2);
        let events = d.pump(2_100, &engine_now);
        assert_eq!(times(&events, "7E0:1003"), [0, 2_000], "NRC {code:02X}");
        assert_eq!(d.entry(0).observed, Observed::Refused(code));
    }
}

// REQ-040.5: any other final refusal ends activation for this run and marks the goals session-restricted.
#[test]
fn req_040_5_definitive_refusal_ends_activation_for_the_run() {
    for code in [0x11, 0x12, 0x13, 0x7E, 0x7F, 0x33, 0x10, 0x55] {
        let mut d = drive();
        refuse_activation(&d.probe, code, 1);
        let events = d.pump(200_000, &engine_now);
        assert_eq!(times(&events, "7E0:1003"), [0], "NRC {code:02X}");
        let last = &events[0].report;
        assert_eq!(last["targets"][0]["standing"], "refused", "{last}");
        assert_eq!(
            last["session_restricted"][0]["response_code"],
            i64::from(code),
            "{last}"
        );
        assert_eq!(d.entry(0).observed, Observed::Refused(code));
        assert_eq!(d.entry(0).isolation, Isolation::Open);
    }
}

// REQ-040.5 (carry-over, ADR 0006 section 5): an unanswered activation does not establish default or extended;
// two `10 01` are attempted, the second before any new `10 03`; only a positive `50 01` starts the backoff.
#[test]
fn req_040_5_unconfirmed_activation_returns_twice_before_any_new_ten_zero_three() {
    let mut d = drive();
    d.probe
        .script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let events = d.pump(4_000, &engine_held);
    assert_eq!(
        sequence(&events),
        pairs(&[
            (0, "7E0:1003"),
            (0, "7E0:1001"),
            (2_000, "7E0:1001"),
            (4_000, "7E0:1003"),
        ])
    );
    assert_eq!(
        d.entry(0).observed,
        Observed::Extended,
        "the new activation"
    );
    // No tester present and no read while the activation was unconfirmed.
    assert!(times(&events, "7E0:3E80").is_empty());
}

// REQ-040.6: the second `10 01` unconfirmed isolates the target: no read, no further `10 03`; only bounded
// close attempts follow.
#[test]
fn req_040_6_two_unconfirmed_returns_isolate_and_stop_further_activation() {
    let mut d = drive();
    d.probe
        .script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    for _ in 0..2 {
        d.probe
            .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    }
    let events = d.pump(30_000, &engine_now);
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E0:1003"), (0, "7E0:1001"), (2_000, "7E0:1001")])
    );
    assert_eq!(d.entry(0).isolation, Isolation::ReturnUnconfirmed);
    assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
    assert_eq!(d.entry(0).observed, Observed::Never);
}

// REQ-040.6: an isolated target gets a bounded number of close attempts, a minute apart, and none after that.
#[test]
fn req_040_6_an_isolated_target_gets_bounded_close_attempts() {
    let mut d = drive();
    d.probe
        .script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    for _ in 0..5 {
        d.probe
            .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    }
    let events = d.pump(400_000, &engine_now);
    assert_eq!(
        times(&events, "7E0:1001"),
        [0, 2_000, 62_000, 122_000, 182_000]
    );
    assert_eq!(times(&events, "7E0:1003"), [0]);
    assert_eq!(d.entry(0).isolation, Isolation::ReturnUnconfirmed);
}

// REQ-040.6: a confirmed `50 01` clears the isolation; the target may then be activated again.
#[test]
fn req_040_6_a_confirmed_return_clears_the_isolation() {
    let mut d = drive();
    d.probe
        .script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    for _ in 0..2 {
        d.probe
            .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    }
    let events = d.pump(70_000, &engine_held);
    assert_eq!(times(&events, "7E0:1001"), [0, 2_000, 62_000]);
    assert_eq!(d.entry(0).isolation, Isolation::Open);
    assert_eq!(d.entry(0).observed, Observed::Extended, "activated again");
    assert_eq!(times(&events, "7E0:1003"), [0, 62_000]);
}

// REQ-040.5, ADR 0006 section 6: NRC 21 on `10 03` is not a refusal and not a session: it is cleaned up like an
// unanswered activation.
#[test]
fn req_040_5_unconfirmed_nrc_21_is_cleaned_up_not_refused() {
    let mut d = drive();
    refuse_activation(&d.probe, 0x21, 1);
    let events = d.pump(2_100, &engine_held);
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E0:1003"), (0, "7E0:1001"), (2_000, "7E0:1003")])
    );
    assert!(!matches!(d.entry(0).observed, Observed::Refused(_)));
}

// REQ-040.5: the activation answered only by response-pending is unconfirmed too.
#[test]
fn req_040_5_unconfirmed_pending_activation_is_cleaned_up() {
    let mut d = drive();
    d.probe
        .script("1003\r", Some("7E0"), Behavior::reply(&["7E8 03 7F 10 78"]));
    let events = d.pump(2_100, &engine_held);
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E0:1003"), (0, "7E0:1001"), (2_000, "7E0:1003")])
    );
}

// ------------------------------------------------------------------------------------------------------
// NRC
// ------------------------------------------------------------------------------------------------------

fn nrc_read(code: u8) -> (Drive, Value) {
    let mut d = drive();
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&[&negative(0x22, code)]));
    d.step(0, engine_now(&d, 0));
    let read = d.step(0, engine_now(&d, 0));
    assert_eq!(read["action"], "read", "{read}");
    (d, read)
}

// ADR 0006 section 6: signal-only answers never touch the session.
#[test]
fn req_040_5_nrc_table_signal_only_answers_have_no_session_effect() {
    let cases: &[(u8, &str)] = &[
        (0x31, "unsupported"),
        (0x33, "restricted"),
        (0x21, "busy"),
        (0x22, "busy"),
        (0x92, "busy"),
        (0x93, "busy"),
        (0x10, "rejected"),
        (0x13, "rejected"),
        (0x14, "rejected"),
        (0x24, "rejected"),
        (0x25, "rejected"),
        (0x26, "rejected"),
        (0x55, "rejected"),
    ];
    for (code, effect) in cases {
        let (mut d, read) = nrc_read(*code);
        assert_eq!(read["effect"], *effect, "NRC {code:02X}: {read}");
        assert_eq!(read["ok"], false);
        assert!(
            read["read"]["value"].is_null(),
            "no value from a negative response"
        );
        assert_eq!(d.entry(0).assumed, Assumed::Extended, "NRC {code:02X}");
        assert_eq!(d.entry(0).observed, Observed::Extended, "NRC {code:02X}");
        d.requests();
        // Nothing else is sent: no `10 01`, no new `10 03`.
        let quiet = d.step(500, engine_held(&d, 0));
        assert_eq!(quiet["action"], "idle", "NRC {code:02X}: {quiet}");
        assert!(d.requests().is_empty());
    }
}

// ADR 0006 section 6: `7F` and `7E` on a session DID are loss evidence: observed not extended, re-activation as a
// failed attempt (no qualifying read since the activation).
#[test]
fn req_040_5_nrc_7f_and_7e_are_session_loss_evidence() {
    for code in [0x7F, 0x7E] {
        let (mut d, read) = nrc_read(code);
        assert_eq!(read["effect"], "session_lost", "{read}");
        assert_eq!(d.entry(0).observed, Observed::NotExtended);
        assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
        assert_eq!(read["targets"][0]["standing"], "retry");
        assert_eq!(read["targets"][0]["wait_ms"], 2_000);
        d.requests();
        let events = d.pump(2_000, &engine_held);
        assert_eq!(times(&events, "7E0:1003"), [2_000], "NRC {code:02X}");
    }
}

fn two_signal_wants(drive: &Drive, a_due: u64, b_due: u64) -> Vec<Needed> {
    vec![
        drive.need(SESSION_KEY, a_due, 1),
        drive.need(SECOND_KEY, b_due, 2),
    ]
}

// ADR 0006 section 6: `31` for a DID after another session DID answered: the canary read of that DID decides.
// Positive: the signal is unsupported or gated, the session stays.
#[test]
fn req_040_5_nrc_31_with_a_positive_canary_is_signal_only() {
    let mut d = drive();
    d.probe
        .script(B, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x31)]));
    d.step(0, two_signal_wants(&d, 0, 0));
    let a = d.step(0, two_signal_wants(&d, 0, 0));
    assert_eq!(a["signal"], SESSION_KEY);
    assert_eq!(a["effect"], "value");
    let b = d.step(0, two_signal_wants(&d, FAR, 0));
    assert_eq!(b["signal"], SECOND_KEY);
    assert_eq!(b["effect"], "pending_canary", "{b}");
    // The next request is the canary read, whatever is due.
    let canary = d.step(0, two_signal_wants(&d, FAR, FAR));
    assert_eq!(canary["signal"], SESSION_KEY, "{canary}");
    assert_eq!(canary["effect"], "value");
    assert_eq!(
        canary["resolved"],
        json!({"signal":SECOND_KEY,"outcome":"signal_only"})
    );
    assert_eq!(d.entry(0).assumed, Assumed::Extended);
    assert_eq!(
        d.requests(),
        ["7E0:1003", "7E0:221628", "7E0:2211F6", "7E0:221628"]
    );
}

// ADR 0006 section 6: a failing canary means the session is lost.
#[test]
fn req_040_5_nrc_31_with_a_failing_canary_is_session_loss() {
    let mut d = drive();
    d.probe
        .script(B, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x31)]));
    d.step(0, two_signal_wants(&d, 0, 0));
    d.step(0, two_signal_wants(&d, 0, 0));
    d.step(0, two_signal_wants(&d, FAR, 0));
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x7F)]));
    let canary = d.step(0, two_signal_wants(&d, FAR, FAR));
    assert_eq!(canary["effect"], "session_lost", "{canary}");
    assert_eq!(
        canary["resolved"],
        json!({"signal":SECOND_KEY,"outcome":"session_lost"})
    );
    assert_eq!(d.entry(0).observed, Observed::NotExtended);
    assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
}

// ADR 0006 section 6: if the failing DID is the canary itself the session is lost; with no earlier answer a `31`
// is signal-only.
#[test]
fn req_040_5_nrc_31_on_the_canary_or_without_one() {
    let mut d = drive();
    d.step(0, two_signal_wants(&d, 0, FAR));
    d.step(0, two_signal_wants(&d, 0, FAR));
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x31)]));
    let lost = d.step(0, two_signal_wants(&d, 0, FAR));
    assert_eq!(lost["effect"], "session_lost", "{lost}");

    let mut d = drive();
    d.probe
        .script(B, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x31)]));
    d.step(0, two_signal_wants(&d, FAR, 0));
    let only = d.step(0, two_signal_wants(&d, FAR, 0));
    assert_eq!(only["signal"], SECOND_KEY);
    assert_eq!(only["effect"], "unsupported", "{only}");
    assert_eq!(d.entry(0).assumed, Assumed::Extended);
}

// ADR 0006 section 6: two unanswered session reads in a row lose the session; the same request is not repeated
// inside the 2 s late window; maintenance comes first when it is due.
#[test]
fn req_040_5_two_unanswered_session_reads_lose_the_session() {
    let mut d = drive();
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&["NO DATA"]));
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&["NO DATA"]));
    d.step(0, engine_now(&d, 0));
    let first = d.step(0, engine_now(&d, 0));
    assert_eq!(first["effect"], "unanswered", "{first}");
    assert_eq!(d.entry(0).assumed, Assumed::Extended, "one is not loss");
    d.requests();
    let early = d.step(1_999, engine_now(&d, 0));
    assert_eq!(early["action"], "idle", "{early}");
    assert!(d.requests().is_empty(), "not repeated inside the window");
    let tp = d.step(2_000, engine_now(&d, 0));
    assert_eq!(tp["action"], "maintain", "maintenance first: {tp}");
    let second = d.step(2_000, engine_now(&d, 0));
    assert_eq!(second["effect"], "session_lost", "{second}");
    assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
    assert_eq!(
        d.entry(0).observed,
        Observed::Extended,
        "unanswered is no observation"
    );
    assert_eq!(second["targets"][0]["standing"], "retry");
}

// ADR 0006 section 6: `3E 80` answered 11, 12 or 13 refuses the keepalive: close with `10 01`, then the target is
// refused for the run.
#[test]
fn req_040_5_keepalive_refusal_closes_and_refuses_the_target() {
    for code in [0x11, 0x12, 0x13] {
        let mut d = drive();
        d.probe.script(
            "3E80\r",
            Some("7E0"),
            Behavior::reply(&[&negative(0x3E, code)]),
        );
        let events = d.pump(60_000, &engine_held);
        assert_eq!(
            sequence(&events),
            pairs(&[(0, "7E0:1003"), (2_000, "7E0:3E80"), (2_000, "7E0:1001")]),
            "NRC {code:02X}"
        );
        assert_eq!(d.entry(0).observed, Observed::Refused(code));
        assert_eq!(d.entry(0).assumed, Assumed::Default);
        let last = &events.last().unwrap().report;
        assert_eq!(
            last["session_restricted"][0]["response_code"],
            i64::from(code)
        );
    }
}

// ADR 0006 section 6: `3E 80` answered with another NRC is loss evidence: re-activate as a failed attempt.
#[test]
fn req_040_5_keepalive_loss_evidence_reactivates_with_backoff() {
    let mut d = drive();
    d.probe.script(
        "3E80\r",
        Some("7E0"),
        Behavior::reply(&[&negative(0x3E, 0x7F)]),
    );
    let events = d.pump(5_000, &engine_held);
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E0:1003"), (2_000, "7E0:3E80"), (4_000, "7E0:1003")])
    );
    assert_eq!(times(&events, "7E0:1001"), Vec::<u64>::new());
}

// Correction 4 (u): `10 03` succeeds, every session read is answered `7F 22 7F`: activations follow after 2 s,
// 4 s, then a 60 s cool-down, repeating. A successful `10 03` does not reset the sequence.
#[test]
fn req_040_5_correction_4_a_successful_activation_does_not_reset_the_sequence() {
    let mut d = drive();
    for _ in 0..20 {
        d.probe
            .script(A, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x7F)]));
    }
    let events = d.pump(137_000, &engine_now);
    let activations = times(&events, "7E0:1003");
    assert_eq!(
        activations,
        [0, 2_000, 6_000, 66_000, 68_000, 72_000, 132_000, 134_000],
        "{activations:?}"
    );
    // No sample under the lost session and no close: the loss is re-verified by `10 03`.
    assert!(times(&events, "7E0:1001").is_empty());
}

// Correction 4 (v): default-session reads of the same target that keep answering do not reset the sequence.
#[test]
fn req_040_5_correction_4_default_session_reads_do_not_reset_the_sequence() {
    let mut d = drive();
    for _ in 0..20 {
        d.probe
            .script(A, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x7F)]));
    }
    let events = d.pump_with(80_000, &engine_now, &mut |core, _| {
        let read = run(core, "read", DEFAULT_KEY);
        assert_eq!(read["ok"], true, "{read}");
    });
    assert_eq!(
        times(&events, "7E0:1003"),
        [0, 2_000, 6_000, 66_000, 68_000, 72_000]
    );
}

// Correction 4 (w): a qualifying read resets the sequence; a loss after it re-activates at once, and the next
// unqualified loss backs off 2 s again.
#[test]
fn req_040_5_correction_4_a_qualifying_read_resets_the_sequence() {
    let mut d = drive();
    for reply in [
        negative(0x22, 0x7F),
        negative(0x22, 0x7F),
        GOOD_A.to_owned(),
        GOOD_A.to_owned(),
        negative(0x22, 0x7F),
        negative(0x22, 0x7F),
    ] {
        d.probe.script(A, Some("7E0"), Behavior::reply(&[&reply]));
    }
    let events = d.pump(10_000, &engine_now);
    // Reads 3 and 4 qualify at 6000 and 6400; read 5 (7F) loses the session at 6800, which is re-activated at
    // once; read 6 (7F) is unqualified: 2 s backoff, not 4 s and not 60 s.
    assert_eq!(times(&events, "7E0:1003"), [0, 2_000, 6_000, 6_800, 9_200]);
}

// ------------------------------------------------------------------------------------------------------
// capacity (REQ-040.11)
// ------------------------------------------------------------------------------------------------------

fn four_targets(drive: &Drive, count: usize) -> Vec<Needed> {
    let engine = drive.need(SESSION_KEY, FAR, 0);
    let mut all = vec![engine.clone()];
    for (request, response) in [("7E1", "7E9"), ("7E2", "7EA"), ("7E3", "7EB")]
        .iter()
        .take(count - 1)
    {
        all.push(drive.on(&engine, request, response));
    }
    all
}

fn add_ecus(probe: &TraceProbe) {
    probe.add_ecu("7E1", "7E9");
    probe.add_ecu("7E2", "7EA");
    probe.add_ecu("7E3", "7EB");
}

// REQ-040.11: at most 3 sessions; the next is admitted only after one maintenance cost was measured; the target
// that is not admitted is reported as capacity-limited and admitted when a session closes.
#[test]
fn req_040_11_at_most_three_sessions_with_slow_start() {
    let mut d = drive();
    add_ecus(&d.probe);
    let first = d.step(0, four_targets(&d, 4));
    assert_eq!(first["target"]["request"], "7E0");
    let second = d.step(0, four_targets(&d, 4));
    assert_eq!(second["action"], "idle", "slow start: {second}");
    assert_eq!(second["sessions"], 1);
    assert_eq!(second["capacity_limited"].as_array().unwrap().len(), 3);
    d.requests();
    let events = d.pump(2_000, &|d, _| four_targets(d, 4));
    assert_eq!(
        sequence(&events),
        pairs(&[
            (2_000, "7E0:3E80"),
            (2_000, "7E1:1003"),
            (2_000, "7E2:1003"),
        ])
    );
    let report = d.step(2_000, four_targets(&d, 4));
    assert_eq!(report["sessions"], 3, "{report}");
    assert_eq!(
        report["capacity_limited"],
        json!([{"request":"7E3","responder":"7EB"}]),
        "the fourth is capacity-limited"
    );
    assert!(d.requests().is_empty(), "no fourth session");
    // A session closes (7E2 has no goal any more): the limited target is admitted.
    let events = d.pump_with(
        2_000,
        &|d, _| {
            let mut all = four_targets(d, 4);
            all.remove(2);
            all
        },
        &mut |_, _| {},
    );
    assert_eq!(
        sequence(&events),
        pairs(&[(2_000, "7E2:1001"), (2_000, "7E3:1003")])
    );
    let wants_after = four_targets(&d, 4);
    let held = d.step(2_000, wants_after);
    assert_eq!(held["sessions"], 3);
}

// REQ-040.11: sessions are admitted only while the measured maintenance cost stays within 50 % of the 2 s period,
// averaged over the last 8 costs.
#[test]
fn req_040_11_a_slow_maintenance_cost_refuses_further_sessions() {
    let mut d = drive();
    add_ecus(&d.probe);
    d.probe
        .script("3E80\r", Some("7E0"), Behavior::Delayed(1_100));
    let events = d.pump(2_000, &|d, _| four_targets(d, 2));
    assert_eq!(
        sequence(&events),
        pairs(&[(0, "7E0:1003"), (2_000, "7E0:3E80")])
    );
    let report = d.step(2_000, four_targets(&d, 2));
    assert_eq!(report["sessions"], 1, "{report}");
    assert_eq!(
        report["capacity_limited"],
        json!([{"request":"7E1","responder":"7E9"}])
    );
    // Eight cheap costs push the slow one out of the window of 8: the target is admitted.
    for _ in 0..8 {
        d.core
            .smart_sessions
            .as_mut()
            .unwrap()
            .scheduler
            .cost(Duration::from_millis(10));
    }
    let admitted = d.step(2_000, four_targets(&d, 2));
    assert_eq!(admitted["action"], "activate", "{admitted}");
    assert_eq!(admitted["target"]["request"], "7E1");
}

// REQ-040.6: one target that cannot be returned to default is isolated; the others keep their sessions and
// their maintenance while the transport stays safe.
#[test]
fn req_040_6_an_isolated_target_leaves_the_other_sessions_maintained() {
    let mut d = drive();
    add_ecus(&d.probe);
    let wants = |d: &Drive, _: u64| four_targets(d, 2);
    d.pump(2_000, &wants);
    // 7E0's keepalive is refused; its two `10 01` stay unanswered: the target is isolated.
    d.probe.script(
        "3E80\r",
        Some("7E0"),
        Behavior::reply(&[&negative(0x3E, 0x12)]),
    );
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let events = d.pump(14_000, &wants);
    assert_eq!(d.entry(0).isolation, Isolation::ReturnUnconfirmed);
    assert_eq!(d.entry(1).isolation, Isolation::Open);
    assert_eq!(d.entry(1).assumed_at(d.at(14_000)), Assumed::Extended);
    let b_tp = times(&events, "7E1:3E80");
    assert_eq!(b_tp, [4_000, 6_000, 8_000, 10_000, 12_000, 14_000]);
    assert!(
        times(&events, "7E0:1003").is_empty(),
        "no further activation"
    );
    assert!(d.core.session.as_ref().unwrap().ensure_safe().is_ok());
}

// ------------------------------------------------------------------------------------------------------
// stop-all, stop, conflicting work, disconnect (REQ-040.6/.7)
// ------------------------------------------------------------------------------------------------------

// REQ-040.6: a frame the scheduler cannot attribute stops everything, with no further traffic, not even `10 01`.
#[test]
fn req_040_6_shared_uncertainty_stops_all_without_traffic() {
    let mut d = drive();
    d.step(0, engine_now(&d, 0));
    d.probe.script(
        A,
        Some("7E0"),
        Behavior::reply(&[GOOD_A, "7E9 03 7F 22 31"]),
    );
    let report = d.step(0, engine_now(&d, 0));
    assert_eq!(
        report["stopped"]["reason"], "transport_uncertain",
        "{report}"
    );
    assert!(
        report["read"].is_null(),
        "an unattributed answer counts for nothing"
    );
    assert_eq!(report["stopped"]["closes"], json!([]));
    assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
    d.requests();
    let mark = d.probe.len();
    let refused = run(&mut d.core, "smart.session.step", "{}");
    assert_eq!(refused["ok"], false, "{refused}");
    assert_eq!(refused["transport_uncertain"], true, "{refused}");
    assert!(d.probe.wires_since(mark).is_empty());
}

// REQ-040.6: an unsuppressed tester-present answer, or a lost link, stops all as well.
#[test]
fn req_040_6_an_unsuppressed_keepalive_or_a_lost_link_stops_all() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.probe
        .script("3E80\r", Some("7E0"), Behavior::reply(&["7E8 02 7E 00"]));
    let report = d.step(2_000, engine_held(&d, 0));
    assert_eq!(
        report["stopped"]["reason"], "transport_uncertain",
        "{report}"
    );
    assert_eq!(
        d.requests(),
        ["7E0:1003", "7E0:3E80"],
        "no close after stop-all"
    );

    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.probe.script("3E80\r", Some("7E0"), Behavior::Disconnect);
    let report = d.step(2_000, engine_held(&d, 0));
    assert_eq!(
        report["stopped"]["reason"], "transport_uncertain",
        "{report}"
    );
    assert!(!d.probe.link_up());
    assert!(d.core.smart_sessions.is_none());
}

fn two_sessions() -> Drive {
    let mut d = drive();
    d.probe.add_ecu("7E1", "7E9");
    d.pump(2_000, &|d, _| four_targets(d, 2));
    assert_eq!(
        d.core
            .smart_sessions
            .as_ref()
            .unwrap()
            .scheduler
            .held_count(),
        2
    );
    d.requests();
    d
}

// REQ-040.7: the user stops Smart: `10 01` to every target the app assumes in a session, then no traffic.
#[test]
fn req_040_7_user_stop_returns_every_assumed_session_then_sends_nothing() {
    let mut d = two_sessions();
    let stopped = run(&mut d.core, "smart.session.stop", "");
    assert_eq!(stopped["ok"], true, "{stopped}");
    assert_eq!(stopped["data"]["reason"], "user");
    assert_eq!(
        stopped["data"]["closes"].as_array().unwrap().len(),
        2,
        "{stopped}"
    );
    assert_eq!(d.requests(), ["7E0:1001", "7E1:1001"]);
    assert_eq!(d.entry(0).assumed, Assumed::Default);
    assert_eq!(d.entry(1).assumed, Assumed::Default);
    assert_eq!(d.entry(0).observed, Observed::Default);
    assert_eq!(d.probe.session_of("7E0"), "default");
    assert_eq!(d.probe.session_of("7E1"), "default");
    let mark = d.probe.len();
    for action in ["smart.session.step", "smart.session.stop"] {
        let refused = run(&mut d.core, action, "{}");
        assert_eq!(refused["ok"], false, "{refused}");
    }
    assert!(
        d.probe.wires_since(mark).is_empty(),
        "no traffic after stop"
    );
}

// REQ-040.7: a stop whose return is not confirmed leaves the assumption unconfirmed.
#[test]
fn req_040_7_a_stop_that_cannot_confirm_the_return_keeps_the_assumption_unconfirmed() {
    let mut d = two_sessions();
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let stopped = run(
        &mut d.core,
        "smart.session.stop",
        r#"{"reason":"disconnect"}"#,
    );
    assert_eq!(stopped["data"]["reason"], "disconnect", "{stopped}");
    assert_eq!(stopped["data"]["closes"][0]["confirmed"], false);
    assert_eq!(stopped["data"]["closes"][1]["confirmed"], true);
    assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
    assert_eq!(d.entry(1).assumed, Assumed::Default);
}

// REQ-040.2: setup time must not consume the minimum gap after the actual activation send.
#[test]
fn req_040_2_header_setup_delay_does_not_shorten_maintenance_gap() {
    let mut d = drive();
    d.probe.script("ATSH 7E0\r", None, Behavior::Delayed(100));
    d.step(0, engine_held(&d, 0));
    d.requests();
    let report = d.step(2_000, engine_held(&d, 2_000));
    assert_eq!(report["action"], "idle", "{report}");
    assert!(d.requests().is_empty());
    let report = d.step(2_099, engine_held(&d, 2_099));
    assert_eq!(report["action"], "idle", "{report}");
    let report = d.step(2_100, engine_held(&d, 2_100));
    assert_eq!(report["action"], "maintain", "{report}");
    let trace = d.probe.transactions_since(d.mark);
    let activation = d
        .probe
        .transactions()
        .into_iter()
        .find(|event| event.wire == "1003\r")
        .unwrap();
    let maintenance = trace.iter().find(|event| event.wire == "3E80\r").unwrap();
    assert_eq!(maintenance.started_ms - activation.started_ms, 2_000);
}

// REQ-040.5: a transient refusal after delayed header setup backs off from the completion, not the step start.
#[test]
fn req_040_5_refusal_backoff_runs_from_completion_after_header_setup_delay() {
    let mut d = drive();
    d.probe.script("ATSH 7E0\r", None, Behavior::Delayed(100));
    refuse_activation(&d.probe, 0x22, 2);
    assert_eq!(d.step(0, engine_now(&d, 0))["action"], "activate");
    d.requests();
    let early = d.step(2_000, engine_now(&d, 2_000));
    assert_eq!(early["action"], "idle", "{early}");
    let early = d.step(2_099, engine_now(&d, 2_099));
    assert_eq!(early["action"], "idle", "{early}");
    assert!(d.requests().is_empty());
    let retry = d.step(2_100, engine_now(&d, 2_100));
    assert_eq!(retry["action"], "activate", "{retry}");
    assert_eq!(d.requests(), ["7E0:1003"]);
    let sent: Vec<_> = d
        .probe
        .transactions()
        .into_iter()
        .filter(|event| event.wire == "1003\r")
        .collect();
    assert_eq!(sent[1].started_ms - sent[0].started_ms, 2_000);
}

// REQ-040.5: the backoff after a confirmed return of an unconfirmed activation starts at the delayed `50 01`.
#[test]
fn req_040_5_confirmed_return_backoff_runs_from_completion() {
    let mut d = drive();
    d.probe
        .script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    d.probe
        .script("1001\r", Some("7E0"), Behavior::Delayed(100));
    assert_eq!(d.step(0, engine_held(&d, 0))["action"], "activate");
    assert_eq!(d.step(0, engine_held(&d, 0))["action"], "close");
    d.requests();
    let early = d.step(2_000, engine_held(&d, 2_000));
    assert_eq!(early["action"], "idle", "{early}");
    let early = d.step(2_099, engine_held(&d, 2_099));
    assert_eq!(early["action"], "idle", "{early}");
    assert!(d.requests().is_empty());
    let retry = d.step(2_100, engine_held(&d, 2_100));
    assert_eq!(retry["action"], "activate", "{retry}");
}

// REQ-040.5: loss evidence from `3E 80` starts its backoff at the delayed answer.
#[test]
fn req_040_5_keepalive_loss_backoff_runs_from_completion() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.probe.script(
        "3E80\r",
        Some("7E0"),
        Behavior::timed(&[(100, &negative(0x3E, 0x7F))], Some(100)),
    );
    assert_eq!(d.step(2_000, engine_held(&d, 2_000))["action"], "maintain");
    d.requests();
    let early = d.step(4_099, engine_held(&d, 4_099));
    assert_eq!(early["action"], "idle", "{early}");
    assert!(d.requests().is_empty());
    let retry = d.step(4_100, engine_held(&d, 4_100));
    assert_eq!(retry["action"], "activate", "{retry}");
}

// REQ-040.2: setup latency does not consume any of the four-second assumption horizon.
#[test]
fn req_040_2_horizon_is_measured_from_activation_send_after_setup() {
    for (time, expected) in [(4_100, "maintain"), (4_101, "activate")] {
        let mut d = drive();
        d.probe.script("ATSH 7E0\r", None, Behavior::Delayed(100));
        d.step(0, engine_held(&d, 0));
        d.requests();
        let report = d.step(time, engine_held(&d, time));
        assert_eq!(report["action"], expected, "{time}: {report}");
        let trace = d.probe.transactions_since(d.mark);
        let wires: Vec<&str> = trace.iter().map(|event| event.wire.as_str()).collect();
        if expected == "maintain" {
            assert_eq!(wires, ["3E80\r", "ATSH 7E0\r", "ATCRA 7E8\r"]);
        } else {
            assert_eq!(wires, ["1003\r"]);
        }
        assert_eq!(trace[0].started_ms - d.base_ms, time);
    }
}

// REQ-040.4: a suppressed keepalive is not selected again until its late window has ended.
#[test]
fn req_040_4_maintenance_waits_for_delayed_completion_window() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.probe
        .script("3E80\r", Some("7E0"), Behavior::Delayed(500));
    assert_eq!(d.step(2_000, engine_held(&d, 2_000))["action"], "maintain");
    d.requests();
    let early = d.step(4_000, engine_held(&d, 4_000));
    assert_eq!(early["action"], "idle", "{early}");
    assert_eq!(early["next_wake_ms"], 500);
    assert!(d.requests().is_empty());
    assert_eq!(d.step(4_500, engine_held(&d, 4_500))["action"], "maintain");
    assert_eq!(d.requests(), ["7E0:3E80"]);
}

// REQ-040.5/.6: stopping cannot erase a failed return and permit a fresh activation.
#[test]
fn req_040_6_restart_finishes_failed_stop_return_before_activation() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.requests();
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let stopped = run(&mut d.core, "smart.session.stop", "");
    assert_eq!(stopped["data"]["closes"][0]["confirmed"], false);
    assert_eq!(d.requests(), ["7E0:1001"]);
    assert_eq!(run(&mut d.core, "smart.session.start", "")["ok"], true);
    let report = d.step(3_000, engine_held(&d, 3_000));
    assert_eq!(report["action"], "close", "{report}");
    assert_eq!(d.requests(), ["7E0:1001"]);
}

// REQ-040.6: a second failed return after stop isolates the ECU across the next Smart run.
#[test]
fn req_040_6_failed_stop_return_isolated_after_second_attempt_across_restart() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    run(&mut d.core, "smart.session.stop", "");
    d.requests();
    assert_eq!(run(&mut d.core, "smart.session.start", "")["ok"], true);
    let early = d.step(1_999, engine_held(&d, 1_999));
    assert_ne!(early["action"], "activate");
    assert!(d.requests().is_empty());
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let second = d.step(2_000, engine_held(&d, 2_000));
    assert_eq!(second["action"], "close", "{second}");
    assert_eq!(d.requests(), ["7E0:1001"]);
    assert_eq!(d.entry(0).isolation, Isolation::ReturnUnconfirmed);
    run(&mut d.core, "smart.session.stop", "");
    assert_eq!(run(&mut d.core, "smart.session.start", "")["ok"], true);
    let report = d.step(3_000, engine_held(&d, 3_000));
    assert_ne!(report["action"], "activate");
    assert!(!d
        .requests()
        .iter()
        .any(|request| request.ends_with(":1003")));
}

// REQ-040.5/.6: starting a new Smart run cannot discard a failed conflict cleanup.
#[test]
fn req_040_6_new_run_retains_failed_conflict_return() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let restarted = run(&mut d.core, "smart.plan.start", r#"{"unsupported":[]}"#);
    assert_eq!(restarted["smart_session"]["closes"][0]["confirmed"], false);
    d.requests();
    assert_eq!(run(&mut d.core, "smart.session.start", "")["ok"], true);
    let early = d.step(1_999, engine_held(&d, 1_999));
    assert_ne!(early["action"], "activate");
    assert!(d.requests().is_empty());
    let close = d.step(2_000, engine_held(&d, 2_000));
    assert_eq!(close["action"], "close", "{close}");
    assert_eq!(d.requests(), ["7E0:1001"]);
}

// REQ-040.6: a pending return never sends on a link that became uncertain; a new run is refused.
#[test]
fn req_040_6_pending_return_sends_nothing_on_an_uncertain_link() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    d.requests();
    d.probe
        .script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    run(&mut d.core, "smart.session.stop", "");
    d.requests();
    d.probe.arrive(&["7E9 03 7F 10 11"]);
    let mark = d.probe.len();
    assert_eq!(run(&mut d.core, "smart.session.start", "")["ok"], true);
    let report = d.step(2_000, engine_held(&d, 2_000));
    assert_eq!(
        report["stopped"]["reason"], "transport_uncertain",
        "{report}"
    );
    assert!(d.probe.wires_since(mark).is_empty());
    let refused = run(&mut d.core, "smart.session.step", "{}");
    assert_eq!(refused["ok"], false, "{refused}");
    assert!(d.probe.wires_since(mark).is_empty());
}

// REQ-040.7, REQ-036.1: other functional work ends Smart before it runs: `10 01` first, then the work.
#[test]
fn req_040_7_conflicting_work_ends_smart_before_it_runs() {
    for action in ["dtc.scan", "inventory", "uds.enable", "ecu.discover"] {
        let mut d = drive();
        d.step(0, engine_held(&d, 0));
        d.requests();
        let result = run(&mut d.core, action, "");
        assert_eq!(
            result["smart_session"]["reason"], "conflicting_work",
            "{action}: {result}"
        );
        assert_eq!(result["smart_session"]["closes"][0]["confirmed"], true);
        let requests = d.requests();
        assert_eq!(requests[0], "7E0:1001", "{action}: {requests:?}");
        assert!(d.core.smart_sessions.is_none());
        if action != "uds.enable" {
            assert_eq!(d.entry(0).assumed, Assumed::Default);
        }
        let refused = run(&mut d.core, "smart.session.step", "{}");
        assert_eq!(refused["ok"], false);
        if action == "uds.enable" {
            assert_eq!(
                result["data"]["active"], true,
                "the manual session proceeds: {result}"
            );
        }
    }
}

// REQ-040.7: ending the Smart run (planner stop, run end) ends the sessions the same way.
#[test]
fn req_040_7_run_end_returns_the_sessions() {
    for (action, argument) in [
        ("smart.plan.stop", r#"{"now_us":0,"reason":"disconnect"}"#),
        ("coverage.live.end", ""),
    ] {
        let mut d = drive();
        d.step(0, engine_held(&d, 0));
        d.requests();
        let result = run(&mut d.core, action, argument);
        assert_eq!(
            result["smart_session"]["reason"], "run_ended",
            "{action}: {result}"
        );
        assert_eq!(d.requests()[0], "7E0:1001");
        assert_eq!(d.entry(0).assumed, Assumed::Default);
    }
}

// REQ-040.7: a lost link stops tester present and sends nothing afterwards; a new connection starts clean.
#[test]
fn req_040_7_disconnect_sends_nothing_and_a_new_connection_starts_clean() {
    let mut d = drive();
    d.step(0, engine_held(&d, 0));
    let mark = d.probe.len();
    d.core.on_disconnect();
    assert!(d.core.smart_sessions.is_none());
    assert!(
        d.probe.wires_since(mark).is_empty(),
        "no `10 01` on a lost link"
    );
    assert_eq!(d.entry(0).assumed, Assumed::Unconfirmed);
    let step = run(&mut d.core, "smart.session.step", "{}");
    assert_eq!(step["ok"], false, "{step}");
    assert!(d.probe.wires_since(mark).is_empty());
    // A new physical connection and a new Smart run: the scheduler starts without any old state.
    d.probe.reconnect(false);
    d.core.on_reconnect();
    super::harness_transport::establish(&mut d.core);
    run(
        &mut d.core,
        "smart.plan.stop",
        r#"{"now_us":0,"reason":"disconnect"}"#,
    );
    smart_run(&mut d.core);
    let mark = d.probe.len();
    d.mark = mark;
    let events = d.pump(0, &engine_held);
    assert_eq!(sequence(&events), pairs(&[(0, "7E0:1003")]));
}

// ------------------------------------------------------------------------------------------------------
// REQ-040.9
// ------------------------------------------------------------------------------------------------------

// REQ-040.9: an activation is no diagnostic claim and no measurement; only a decoded read of the owning ECU
// counts, and it carries the observed and assumed session state of that moment.
#[test]
fn req_040_9_only_a_qualifying_read_counts_and_carries_both_states() {
    let mut d = drive();
    let activated = d.step(0, engine_now(&d, 0));
    assert_eq!(activated["action"], "activate");
    assert!(activated["read"].is_null() && activated["effect"].is_null());
    let read = d.step(0, engine_now(&d, 0));
    assert_eq!(read["effect"], "value", "{read}");
    assert!(read["read"]["value"].is_number(), "{read}");
    assert_eq!(read["read"]["status"], "available", "{read}");
    let snapshot = run(&mut d.core, "catalog", "");
    assert_eq!(snapshot["uds"]["targets"][0]["observed"], "extended");
    assert_eq!(snapshot["uds"]["targets"][0]["assumed"], "extended");
    let text = format!("{activated}{read}").to_lowercase();
    for claim in ["repair", "regenerat", "diagnos", "complete", "fixed"] {
        assert!(!text.contains(claim), "{claim} in {text}");
    }
    // A malformed record of the right DID counts for nothing and has no session effect.
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&["7E8 03 62 16 28"]));
    let bad = d.step(0, engine_now(&d, 0));
    assert!(bad["read"].is_null(), "{bad}");
    assert_eq!(bad["ok"], false);
    assert_eq!(d.entry(0).assumed, Assumed::Extended);
}

// ------------------------------------------------------------------------------------------------------
// REQ-040.8: recorded per-target events and offline replay
// ------------------------------------------------------------------------------------------------------

// REQ-040.8: a session read is reported with its raw observations and the observed and app-assumed state of the
// target it was sent to; replaying that record decodes it offline with no adapter traffic, and a record that does
// not name its validated target or an assumed extended session is refused.
#[test]
fn req_040_8_a_session_read_carries_its_target_and_states_and_replays_offline() {
    let mut d = drive();
    let activated = d.step(0, engine_now(&d, 0));
    assert_eq!(activated["requested"], true, "{activated}");
    let read = d.step(0, engine_now(&d, 0));
    assert_eq!(read["requested"], false, "{read}");
    let recorded = read["read"].clone();
    assert_eq!(
        recorded["smart_session"],
        json!({"target":"7E0","responder":"7E8","observed":"extended","assumed":"extended"}),
        "{read}"
    );
    assert_eq!(
        recorded["observations"][0]["responses"][0]["responder"], "7E8",
        "{recorded}"
    );
    let (mut offline, probe) = engaged();
    let mark = probe.len();
    let replayed = run(&mut offline, "replay.read", &recorded.to_string());
    assert_eq!(replayed["ok"], true, "{replayed}");
    assert_eq!(replayed["data"]["value"], recorded["value"], "{replayed}");
    assert_eq!(replayed["data"]["replay"], true);
    assert_eq!(replayed["data"]["smart_session"], recorded["smart_session"]);
    assert!(
        probe.wires_since(mark).is_empty(),
        "replay used the adapter"
    );
    for (field, value) in [
        ("target", "7E1"),
        ("responder", "7E9"),
        ("assumed", "default"),
    ] {
        let mut forged = recorded.clone();
        forged["smart_session"][field] = json!(value);
        let refused = run(&mut offline, "replay.read", &forged.to_string());
        assert_eq!(refused["ok"], false, "{field}: {refused}");
    }
    let mut bare = recorded;
    bare.as_object_mut().unwrap().remove("smart_session");
    assert_eq!(
        run(&mut offline, "replay.read", &bare.to_string())["ok"],
        false,
        "a session read without any session state does not replay"
    );
}

// REQ-040.8: the first activation of a target in a Smart run is the session Smart requested for it, later ones
// are retries or new episodes; a definitive refusal names the signals it leaves session-restricted (REQ-038.5).
#[test]
fn req_040_8_the_first_activation_is_the_request_and_a_refusal_lists_its_signals() {
    let mut d = drive();
    refuse_activation(&d.probe, 0x22, 1);
    let first = d.step(0, engine_held(&d, 0));
    assert_eq!(first["action"], "activate");
    assert_eq!(first["requested"], true, "{first}");
    assert_eq!(first["targets"][0]["standing"], "retry", "{first}");
    assert_eq!(first["targets"][0]["wait_ms"], 2_000, "{first}");
    let events = d.pump(2_000, &engine_held);
    let retry = events
        .iter()
        .find(|event| event.action == "activate")
        .expect("the retry");
    assert_eq!(retry.report["requested"], false, "{}", retry.report);

    let mut d = drive();
    refuse_activation(&d.probe, 0x11, 1);
    let refused = d.step(0, engine_held(&d, 0));
    assert_eq!(
        refused["session_restricted"][0]["signals"][0]["key"], SESSION_KEY,
        "{refused}"
    );
    assert!(refused["session_restricted"][0]["signals"][0]["target_id"].is_string());
}

// REQ-040.8: a negative and an unanswered session read are recorded with their state too, so replay shows the
// outcome (rejected with its code, no answer) and never a value.
#[test]
fn req_040_8_rejected_and_unanswered_session_reads_replay_without_a_value() {
    let mut d = drive();
    d.step(0, engine_now(&d, 0));
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&[&negative(0x22, 0x22)]));
    let rejected = d.step(0, engine_now(&d, 0));
    assert_eq!(rejected["effect"], "busy", "{rejected}");
    assert_eq!(rejected["read"]["status"], "unavailable", "{rejected}");
    assert_eq!(rejected["read"]["nrc"], 0x22, "{rejected}");
    assert!(rejected["read"]["value"].is_null());
    d.probe
        .script(A, Some("7E0"), Behavior::reply(&["NO DATA"]));
    let silent = d.step(0, engine_now(&d, 0));
    assert_eq!(silent["effect"], "unanswered", "{silent}");
    assert_eq!(silent["read"]["status"], "unavailable", "{silent}");
    let (mut offline, _) = engaged();
    for recorded in [&rejected["read"], &silent["read"]] {
        let replayed = run(&mut offline, "replay.read", &recorded.to_string());
        assert_eq!(replayed["ok"], true, "{replayed}");
        assert_eq!(replayed["data"]["status"], "unavailable", "{replayed}");
        assert!(replayed["data"]["value"].is_null(), "{replayed}");
    }
}

// REQ-040.7/.8: the loss of the recording is its own stop reason, never folded into "error".
#[test]
fn req_040_8_recording_lost_is_a_stop_reason_of_its_own() {
    let mut d = drive();
    d.pump(0, &engine_held);
    let stopped = run(
        &mut d.core,
        "smart.session.stop",
        r#"{"reason":"recording_lost"}"#,
    );
    assert_eq!(stopped["ok"], true, "{stopped}");
    assert_eq!(stopped["data"]["reason"], "recording_lost", "{stopped}");
}
