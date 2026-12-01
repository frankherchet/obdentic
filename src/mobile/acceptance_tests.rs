use super::{Exchange, MobileCore};
use crate::{
    ecu_identification::EcuIdentificationPlan,
    knowledge_db::KnowledgeCatalog,
    topology::{
        AddressingContext, Confidence, EcuRole, Protocol, ProtocolContext, Provenance,
        RequestAddress, RequestTarget, RequestTargetEvidence, ResponderIdentity, RoleAssignment,
    },
    vehicle_knowledge::EcuTargetMapping,
};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet, VecDeque},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

#[derive(Clone)]
enum Reply {
    Payload(Vec<u8>),
    /// Several frames from the same responder in one adapter answer.
    Frames(Vec<Vec<u8>>),
    NoData,
    Error(String),
}

#[derive(Clone, Copy)]
enum Presence {
    Positive,
    Negative(u8),
    WrongResponder,
    NoData,
}

#[derive(Clone)]
struct Command {
    wire: String,
    target: String,
}

struct LinkState {
    commands: Vec<Command>,
    target: String,
    responders: BTreeMap<String, String>,
    presence: BTreeMap<String, Presence>,
    all_present: bool,
    identification_dids: BTreeSet<u16>,
    did_replies: BTreeMap<u16, VecDeque<Reply>>,
    enter_reply: Reply,
    leave_reply: Reply,
    /// Queued answers to `010C` and `3E80`; the defaults apply when the queue is empty.
    mode01_replies: VecDeque<Reply>,
    tester_replies: VecDeque<Reply>,
    /// Runs when the adapter receives exactly this command, for example to cancel a diagnosis mid-scan.
    on_command: Option<(String, Box<dyn Fn() + Send>)>,
}

struct FakeExchange(Arc<Mutex<LinkState>>);

impl Exchange for FakeExchange {
    fn exchange(&mut self, command: &str, _: Duration) -> Result<String, String> {
        let mut state = self.0.lock().unwrap();
        let target = state.target.clone();
        state.commands.push(Command {
            wire: command.to_owned(),
            target,
        });
        if let Some((wire, hook)) = &state.on_command {
            if wire == command {
                hook();
            }
        }
        if let Some(target) = command
            .strip_prefix("ATSH ")
            .and_then(|value| value.strip_suffix('\r'))
        {
            state.target = target.to_ascii_uppercase();
            return Ok("OK\r>".into());
        }
        if command.starts_with("ATCRA") {
            return Ok("OK\r>".into());
        }
        if let Some(queue) = match command {
            "010C\r" => Some(&mut state.mode01_replies),
            "3E80\r" => Some(&mut state.tester_replies),
            _ => None,
        } {
            if let Some(reply) = queue.pop_front() {
                return match reply {
                    Reply::Error(error) => Err(error),
                    reply => Ok(reply_frame(&reply, "7E8")),
                };
            }
        }
        match command {
            "ATI\r" => return Ok("ELM327\r>".into()),
            "AT@1\r" => return Ok("CARLY-UNIVERSAL\r>".into()),
            "ATZ\r" => {
                state.target = "7DF".into();
                return Ok("ELM327\r>".into());
            }
            "ATE0\r" | "ATL0\r" | "ATS1\r" | "ATH1\r" | "ATSP0\r" => return Ok("OK\r>".into()),
            "0100\r" => return Ok(frame("7E8", &[0x41, 0x00, 0x00, 0x10, 0x00, 0x00])),
            "010C\r" => return Ok(frame("7E8", &[0x41, 0x0C, 0x1A, 0xF8])),
            "03\r" => return Ok(frame("7E8", &[0x43, 0x00])),
            "07\r" => return Ok(frame("7E8", &[0x47, 0x00])),
            "1003\r" => return Ok(reply_frame(&state.enter_reply, "7E8")),
            "1001\r" => return Ok(reply_frame(&state.leave_reply, "7E8")),
            "3E80\r" => return Ok(frame("7E8", &[0x7E, 0x00])),
            _ => {}
        }
        if let Some(did) = command
            .strip_prefix("22")
            .and_then(|value| value.strip_suffix('\r'))
            .and_then(|value| u16::from_str_radix(value, 16).ok())
        {
            let expected = state
                .responders
                .get(&state.target)
                .cloned()
                .unwrap_or_default();
            let queued = state
                .did_replies
                .get_mut(&did)
                .and_then(VecDeque::pop_front);
            let reply = if let Some(reply) = queued {
                reply
            } else if did == 0xF187 {
                match state
                    .presence
                    .get(&state.target)
                    .copied()
                    .unwrap_or(if state.all_present {
                        Presence::Positive
                    } else {
                        Presence::NoData
                    }) {
                    Presence::Positive => Reply::Payload(vec![0x62, 0xF1, 0x87, b'1', b'2', b'3']),
                    Presence::Negative(nrc) => Reply::Payload(vec![0x7F, 0x22, nrc]),
                    Presence::WrongResponder => {
                        let responder = if expected == "7E8" { "7E9" } else { "7E8" };
                        return Ok(frame(responder, &[0x62, 0xF1, 0x87, b'1', b'2', b'3']));
                    }
                    Presence::NoData => Reply::NoData,
                }
            } else if state.identification_dids.contains(&did) && target_is_present(&state) {
                Reply::Payload(vec![0x62, (did >> 8) as u8, did as u8, b'1', b'2', b'3'])
            } else {
                Reply::NoData
            };
            return match reply {
                Reply::Payload(payload) => Ok(frame(&expected, &payload)),
                Reply::Frames(frames) => Ok(frames_reply(&expected, &frames)),
                Reply::NoData => Ok("NO DATA\r>".into()),
                Reply::Error(error) => Err(error),
            };
        }
        panic!("unexpected fake adapter command: {command:?}")
    }
}

fn target_is_present(state: &LinkState) -> bool {
    matches!(
        state
            .presence
            .get(&state.target)
            .copied()
            .unwrap_or(if state.all_present {
                Presence::Positive
            } else {
                Presence::NoData
            }),
        Presence::Positive | Presence::Negative(_)
    )
}

fn frame(responder: &str, payload: &[u8]) -> String {
    let bytes = payload
        .iter()
        .map(|byte| format!(" {byte:02X}"))
        .collect::<String>();
    format!("{responder} {:02X}{bytes}\r>", payload.len())
}

fn frames_reply(responder: &str, frames: &[Vec<u8>]) -> String {
    let lines = frames
        .iter()
        .map(|payload| frame(responder, payload).trim_end_matches('>').to_owned())
        .collect::<String>();
    format!("{lines}>")
}

fn reply_frame(reply: &Reply, responder: &str) -> String {
    match reply {
        Reply::Payload(payload) => frame(responder, payload),
        Reply::Frames(frames) => frames_reply(responder, frames),
        Reply::NoData => "NO DATA\r>".into(),
        Reply::Error(error) => panic!("unexpected configured transport error: {error}"),
    }
}

fn setup(
    all_present: bool,
    presence: &[(u16, Presence)],
) -> (
    MobileCore<FakeExchange>,
    Arc<Mutex<LinkState>>,
    KnowledgeCatalog,
) {
    let catalog = KnowledgeCatalog::embedded_pinned().unwrap();
    let responders = catalog
        .ecu_targets()
        .iter()
        .filter(|target| target.manufacturer() == "vag")
        .map(|target| {
            (
                format!("{:03X}", target.request_id()),
                format!("{:03X}", target.response_id()),
            )
        })
        .collect::<BTreeMap<_, _>>();
    let identification_dids = EcuIdentificationPlan::from_catalog(&catalog)
        .unwrap()
        .candidates()
        .iter()
        .map(|candidate| candidate.did())
        .collect();
    let presence = presence
        .iter()
        .map(|(request_id, behavior)| (format!("{request_id:03X}"), *behavior))
        .collect();
    let state = Arc::new(Mutex::new(LinkState {
        commands: Vec::new(),
        target: "7DF".into(),
        responders,
        presence,
        all_present,
        identification_dids,
        did_replies: BTreeMap::new(),
        enter_reply: Reply::Payload(vec![0x50, 0x03, 0, 0x32, 1, 0xF4]),
        leave_reply: Reply::Payload(vec![0x50, 0x01]),
        mode01_replies: VecDeque::new(),
        tester_replies: VecDeque::new(),
        on_command: None,
    }));
    let mut core = MobileCore::new(FakeExchange(state.clone())).unwrap();
    assert_eq!(run(&mut core, "initialize", "")["ok"], true);

    // Test-only vehicle inventory seed; it stands in for the validated result of inventory().
    let context = ProtocolContext::new(Protocol::Obd2, AddressingContext::Physical);
    let target = RequestTarget::concrete(context.clone(), RequestAddress::new("elm-header", "7E0"));
    let provenance = Provenance::new("synthetic test inventory", Confidence::Verified).unwrap();
    core.vehicle_manufacturer = Some("vag".into());
    core.engine = Some(EcuTargetMapping::new(
        RoleAssignment::new(EcuRole::Engine, provenance.clone()),
        RequestTargetEvidence::new(target, provenance),
        ResponderIdentity::address(context, "7E8"),
    ));
    (core, state, catalog)
}

fn run<E: Exchange>(core: &mut MobileCore<E>, action: &str, argument: &str) -> Value {
    serde_json::from_str(&core.execute(action, argument)).unwrap()
}

fn discover(core: &mut MobileCore<FakeExchange>) -> Value {
    let result = run(core, "ecu.discover", "");
    assert_eq!(result["ok"], true, "{result}");
    result["data"].clone()
}

fn commands(state: &Arc<Mutex<LinkState>>) -> Vec<Command> {
    state.lock().unwrap().commands.clone()
}

fn diagnostic_dids(state: &Arc<Mutex<LinkState>>) -> Vec<(String, u16)> {
    commands(state)
        .into_iter()
        .filter_map(|command| {
            command
                .wire
                .strip_prefix("22")
                .and_then(|value| value.strip_suffix('\r'))
                .and_then(|value| u16::from_str_radix(value, 16).ok())
                .map(|did| (command.target, did))
        })
        .collect()
}

fn clear_commands(state: &Arc<Mutex<LinkState>>) {
    state.lock().unwrap().commands.clear();
}

#[test]
// REQ-023.1, REQ-023.2, REQ-023.3, REQ-023.5
fn req_023_1_2_3_5_discovery_is_targeted_and_keeps_response_evidence() {
    let (mut core, state, catalog) = setup(
        false,
        &[
            (0x7E0, Presence::Positive),
            (0x7E1, Presence::Negative(0x31)),
            (0x714, Presence::WrongResponder),
        ],
    );
    let result = discover(&mut core);
    let targets = result["targets"].as_array().unwrap();
    let target_count = catalog
        .ecu_targets()
        .iter()
        .filter(|target| target.manufacturer() == "vag")
        .count();
    assert_eq!(target_count, 18);
    assert_eq!(targets.len(), target_count);

    let f187 = diagnostic_dids(&state)
        .into_iter()
        .filter(|(_, did)| *did == 0xF187)
        .collect::<Vec<_>>();
    assert_eq!(f187.len(), target_count);
    let expected_targets = catalog
        .ecu_targets()
        .iter()
        .filter(|target| target.manufacturer() == "vag")
        .map(|target| format!("{:03X}", target.request_id()))
        .collect::<BTreeSet<_>>();
    assert_eq!(
        f187.iter()
            .map(|(target, _)| target.clone())
            .collect::<BTreeSet<_>>(),
        expected_targets
    );

    let target = |id: &str| {
        targets
            .iter()
            .find(|target| target["target_id"] == id)
            .unwrap()
    };
    assert_eq!(target("vag.ecu_target.7e0")["status"], "present");
    assert_eq!(target("vag.ecu_target.7e1")["status"], "present");
    assert_eq!(target("vag.ecu_target.7e1")["observations"][0]["nrc"], 0x31);
    assert_eq!(target("vag.ecu_target.714")["status"], "not_observed");
    assert_eq!(target("vag.ecu_target.714")["absent"], false);
    assert!(target("vag.ecu_target.7e0")["identity"]
        .as_array()
        .unwrap()
        .iter()
        .any(
            |item| item["semantic"] == "ecu.manufacturer_spare_part_number"
                && item["value"] == json!([49, 50, 51])
                && item["response"] == json!([0x62, 0xF1, 0x87, 49, 50, 51])
        ));

    let candidates = EcuIdentificationPlan::from_catalog(&catalog).unwrap();
    let dids = candidates
        .candidates()
        .iter()
        .map(|candidate| candidate.did())
        .collect::<Vec<_>>();
    let requests = diagnostic_dids(&state);
    for did in dids {
        for target in ["7E0", "7E1"] {
            assert_eq!(
                requests
                    .iter()
                    .filter(|(address, request)| address == target && *request == did)
                    .count(),
                1
            );
        }
    }
    assert!(requests.iter().all(|(_, did)| *did != 0xF190));
}

#[test]
// REQ-023.4
fn req_023_4_discovery_uses_reads_only_and_next_functional_job_restores_addressing() {
    let (mut core, state, _) = setup(true, &[]);
    clear_commands(&state);
    discover(&mut core);
    assert_eq!(state.lock().unwrap().target, "7DF");
    let discovery_commands = commands(&state);
    let services = discovery_commands
        .iter()
        .filter(|command| !command.wire.starts_with("AT"))
        .map(|command| command.wire.as_str())
        .collect::<Vec<_>>();
    assert!(!services.is_empty());
    assert!(services.iter().all(|service| service.starts_with("22")));

    clear_commands(&state);
    let scan = run(&mut core, "dtc.scan", "");
    assert_eq!(scan["ok"], true, "{scan}");
    let read = commands(&state)
        .into_iter()
        .find(|command| command.wire == "03\r")
        .unwrap();
    assert_eq!(read.target, "7DF");
}

#[test]
// REQ-024.1, REQ-024.2, REQ-024.3, REQ-024.5
fn req_024_1_2_3_5_catalog_and_reads_are_applicable_default_only_and_fail_closed() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    let discovery = discover(&mut core);
    let signals = discovery["signals"].as_array().unwrap();
    let signal = signals
        .iter()
        .find(|signal| signal["semantic"] == "air.charge_limit_overcharge")
        .unwrap();
    assert_eq!(signal["unit"], "g");
    assert_eq!(signal["group"], "air");
    assert_eq!(signal["validation"], "not_validated");
    assert_eq!(signal["validation_label"], "nicht abgeglichen");
    assert!(signals
        .iter()
        .all(|signal| signal["extended_session_required"] != true));

    state.lock().unwrap().did_replies.insert(
        0x1356,
        VecDeque::from([
            Reply::Payload(vec![0x62, 0x13, 0x56, 0x00, 0x64]),
            Reply::Payload(vec![0x7F, 0x22, 0x31]),
            Reply::Payload(vec![0x62, 0x13, 0x57, 0x00, 0x64]),
        ]),
    );
    let value = run(&mut core, "read", "air.charge_limit_overcharge");
    assert_eq!(value["ok"], true, "{value}");
    assert_eq!(value["data"]["value"], 1.0);
    assert_eq!(value["data"]["validation_label"], "nicht abgeglichen");
    let negative = run(&mut core, "read", "air.charge_limit_overcharge");
    assert_eq!(negative["data"]["status"], "unavailable");
    assert_eq!(negative["data"]["nrc"], 0x31);
    assert!(negative["data"]["value"].is_null());
    let malformed = run(&mut core, "read", "air.charge_limit_overcharge");
    assert_eq!(malformed["data"]["status"], "unavailable");
    assert!(malformed["data"]["value"].is_null());
    assert_eq!(
        diagnostic_dids(&state)
            .iter()
            .filter(|(_, did)| *did == 0x1356)
            .count(),
        3
    );

    let before = diagnostic_dids(&state).len();
    let flagged = run(&mut core, "read", "air.intercooler_outlet_temperature");
    assert_eq!(flagged["ok"], false);
    assert_eq!(diagnostic_dids(&state).len(), before);
}

#[test]
// #256: a Knowledge signal whose semantic is also a standard PID is addressed by its own key
fn issue_256_knowledge_signal_sharing_a_pid_semantic_is_read_by_its_key_not_as_the_pid() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    let discovery = discover(&mut core);
    let signal = discovery["signals"]
        .as_array()
        .unwrap()
        .iter()
        .find(|signal| signal["definition_id"] == "vag.ea189.oil.oil_temperature")
        .unwrap();
    assert_eq!(signal["semantic"], "engine.oil_temperature");
    assert_eq!(signal["key"], "engine.oil_temperature@vag.ecu_target.7e0");

    state.lock().unwrap().did_replies.insert(
        0x11BE,
        VecDeque::from([Reply::Payload(vec![0x62, 0x11, 0xBE, 0x04, 0x00])]),
    );
    let read = run(
        &mut core,
        "read",
        "engine.oil_temperature@vag.ecu_target.7e0",
    );
    assert_eq!(read["ok"], true, "{read}");
    assert_eq!(read["data"]["semantic"], "engine.oil_temperature");
    assert!(read["data"]["value"].is_number(), "{read}");
    assert_eq!(
        diagnostic_dids(&state)
            .iter()
            .filter(|(_, did)| *did == 0x11BE)
            .count(),
        1
    );

    let unknown = run(
        &mut core,
        "read",
        "engine.oil_temperature@vag.ecu_target.7e1",
    );
    assert_eq!(unknown["ok"], false, "{unknown}");
}

#[test]
// #256: with several ECUs present, signals that repeat a semantic per ECU still have unique keys
fn issue_256_every_catalog_signal_key_is_unique_across_all_present_ecus() {
    let (mut core, _state, _) = setup(true, &[]);
    let discovery = discover(&mut core);
    let keys = discovery["signals"]
        .as_array()
        .unwrap()
        .iter()
        .map(|signal| signal["key"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    let unique = keys.iter().collect::<std::collections::HashSet<_>>();
    assert!(keys.len() > 1);
    assert_eq!(unique.len(), keys.len(), "duplicate signal keys: {keys:?}");
}

#[test]
// REQ-030.1, REQ-030.2, REQ-030.3
fn req_030_1_2_3_availability_reads_each_default_did_once_and_classifies_the_answers() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    let before_discovery = run(&mut core, "knowledge.availability", "");
    assert_eq!(before_discovery["ok"], false, "{before_discovery}");
    assert!(before_discovery["error"]
        .as_str()
        .unwrap()
        .contains("discover"));

    let discovery = discover(&mut core);
    let default_keys = discovery["signals"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|signal| signal["extended_session_required"] == false)
        .map(|signal| signal["key"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    assert!(default_keys.len() > 5);
    {
        let mut link = state.lock().unwrap();
        link.did_replies.insert(
            0x11BE,
            VecDeque::from([Reply::Payload(vec![0x62, 0x11, 0xBE, 0x04, 0x00])]),
        );
        link.did_replies.insert(
            0x1153,
            VecDeque::from([Reply::Payload(vec![0x7F, 0x22, 0x31])]),
        );
        link.commands.clear();
    }
    let result = run(&mut core, "knowledge.availability", "");
    assert_eq!(result["ok"], true, "{result}");
    let data = &result["data"];
    assert_eq!(data["truncated"], false);
    assert!(data["knowledge_revision"].as_str().unwrap().len() >= 7);
    let entries = data["entries"].as_array().unwrap();
    assert_eq!(
        entries.len(),
        default_keys.len() + 1,
        "plus the advertised Mode 01 PID"
    );
    let entry = |key: &str| entries.iter().find(|entry| entry["key"] == key).unwrap();
    assert_eq!(
        entry("engine.oil_temperature@vag.ecu_target.7e0")["status"],
        "answered"
    );
    let rejected = entries
        .iter()
        .find(|entry| entry["status"] == "rejected")
        .unwrap();
    assert_eq!(rejected["nrc"], 0x31);
    assert!(entries
        .iter()
        .filter(|entry| entry["status"] == "not_answered")
        .all(|entry| entry["reason"].is_string()));

    let dids = diagnostic_dids(&state);
    assert_eq!(dids.len(), default_keys.len(), "one 0x22 read per signal");
    let services = commands(&state)
        .into_iter()
        .filter(|command| !command.wire.starts_with("AT"))
        .map(|command| command.wire)
        .collect::<Vec<_>>();
    assert!(
        services
            .iter()
            .all(|wire| wire.starts_with("22") || wire == "010C\r"),
        "{services:?}"
    );
}

const OIL: &str = "engine.oil_temperature@vag.ecu_target.7e0";
const THROTTLE: &str = "air.throttle_valve_adaptation_actual@vag.ecu_target.7e0";
const ASH: &str = "dpf.oil_ash_volume@vag.ecu_target.7e0";
const BROKEN: &str = "air.charge_limit_overcharge@vag.ecu_target.7e0";

fn answered_sweep() -> (MobileCore<FakeExchange>, Arc<Mutex<LinkState>>, Value) {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    {
        let mut link = state.lock().unwrap();
        for (did, payload) in [
            (0x11BE, vec![0x62, 0x11, 0xBE, 0x04, 0x00]), // -170.7 C, below the range
            (0x12FC, vec![0x62, 0x12, 0xFC, 0x27, 0x10]), // 100.00 %, inside the range
            (0x1153, vec![0x62, 0x11, 0x53, 0x01, 0xF4]), // 5.00 l, no range defined
            (0x1356, vec![0x62, 0x13, 0x56, 0x01]),       // wrong length
        ] {
            link.did_replies
                .insert(did, VecDeque::from([Reply::Payload(payload)]));
        }
        link.commands.clear();
    }
    let result = run(&mut core, "knowledge.availability", "");
    assert_eq!(result["ok"], true, "{result}");
    (core, state, result["data"].clone())
}

fn entry_of<'a>(data: &'a Value, key: &str) -> &'a Value {
    data["entries"]
        .as_array()
        .unwrap()
        .iter()
        .find(|entry| entry["key"] == key)
        .unwrap_or_else(|| panic!("no entry {key}"))
}

#[test]
// REQ-030.8
fn req_030_8_answered_entries_carry_response_value_unit_and_implausible_flag() {
    let (_, _, data) = answered_sweep();
    let oil = entry_of(&data, OIL);
    assert_eq!(oil["status"], "answered");
    assert_eq!(oil["response"], json!([0x62, 0x11, 0xBE, 0x04, 0x00]));
    assert!(
        (oil["value"].as_f64().unwrap() + 170.7).abs() < 1e-6,
        "{oil}"
    );
    assert_eq!(oil["unit"], "°C");
    assert_eq!(oil["implausible"], true);
    assert_eq!(
        oil["plausible_range"],
        json!({"minimum":-60.0,"maximum":300.0})
    );

    let throttle = entry_of(&data, THROTTLE);
    assert_eq!(throttle["status"], "answered");
    assert!((throttle["value"].as_f64().unwrap() - 100.0).abs() < 1e-6);
    assert!(throttle.get("implausible").is_none(), "{throttle}");

    let ash = entry_of(&data, ASH);
    assert!((ash["value"].as_f64().unwrap() - 5.0).abs() < 1e-6);
    assert_eq!(ash["unit"], "l");
    assert!(ash.get("implausible").is_none(), "{ash}");

    let broken = entry_of(&data, BROKEN);
    assert_eq!(broken["status"], "not_answered");
    assert!(broken.get("value").is_none());
    assert!(broken["reason"].is_string());
}

#[test]
// REQ-024.6
fn req_024_6_same_evidence_same_outcome_live_replay_and_sweep() {
    let (mut core, state, sweep) = answered_sweep();
    state.lock().unwrap().did_replies.insert(
        0x11BE,
        VecDeque::from([Reply::Payload(vec![0x62, 0x11, 0xBE, 0x04, 0x00])]),
    );
    for key in [OIL, "engine.rpm"] {
        let live = run(&mut core, "read", key);
        assert_eq!(live["ok"], true, "{live}");
        let replay = run(&mut core, "replay.read", &live["data"].to_string());
        assert_eq!(replay["ok"], true, "{replay}");
        let entry = entry_of(&sweep, key);
        for view in [&live["data"], &replay["data"], entry] {
            assert_eq!(view["key"], key, "{view}");
            assert_eq!(view["value"], entry["value"], "{view}");
            assert_eq!(view["unit"], entry["unit"], "{view}");
        }
        let replayed_sweep = run(
            &mut core,
            "replay.knowledge.availability",
            &sweep.to_string(),
        );
        assert_eq!(entry_of(&replayed_sweep["data"], key), entry);
    }
}

#[test]
// REQ-030.9
fn req_030_9_advertised_mode_01_pids_are_read_once_from_the_engine_target() {
    let (_, state, data) = answered_sweep();
    let rpm = entry_of(&data, "engine.rpm");
    assert_eq!(rpm["status"], "answered");
    assert_eq!(rpm["response"], json!([0x41, 0x0C, 0x1A, 0xF8]));
    assert_eq!(rpm["value"], 1726.0);
    assert_eq!(rpm["unit"], "rpm");
    // 0100 reports only PID 0x0C: it is the one Mode 01 request sent, to the validated engine target.
    let mode01 = commands(&state)
        .into_iter()
        .filter(|command| command.wire.starts_with("01"))
        .collect::<Vec<_>>();
    assert_eq!(mode01.len(), 1);
    assert_eq!(mode01[0].wire, "010C\r");
    assert_eq!(mode01[0].target, "7E0");
}

#[test]
// REQ-030.8, REQ-030.9, REQ-030.10
fn req_030_10_replay_reproduces_values_without_adapter_traffic() {
    let (mut core, state, data) = answered_sweep();
    clear_commands(&state);
    let replay = run(
        &mut core,
        "replay.knowledge.availability",
        &data.to_string(),
    );
    assert_eq!(replay["ok"], true, "{replay}");
    assert_eq!(replay["data"]["replay"], true);
    assert_eq!(replay["data"]["entries"], data["entries"]);
    assert!(commands(&state).is_empty());
}

#[test]
// REQ-030.6
fn req_030_6_a_run_that_hits_the_limit_is_marked_truncated() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    state.lock().unwrap().commands.clear();
    let data = core
        .knowledge_availability(Duration::from_secs(11))
        .unwrap();
    assert_eq!(data["truncated"], true);
    assert!(data["entries"].as_array().unwrap().is_empty());
    assert!(diagnostic_dids(&state).is_empty());
}

#[test]
// REQ-026.1, REQ-026.2
fn req_026_1_2_learning_probes_each_candidate_once_without_session_change() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    let candidates = core
        .knowledge
        .as_ref()
        .unwrap()
        .learning_candidates()
        .unwrap();
    assert!(candidates.len() > 2);
    let mut replies = BTreeMap::<u16, VecDeque<Reply>>::new();
    let answered = candidates
        .iter()
        .find(|candidate| {
            candidate
                .definition
                .response()
                .exact_payload_length()
                .is_some()
        })
        .unwrap();
    let mut positive = vec![
        0x62,
        (answered.definition.operation().did() >> 8) as u8,
        answered.definition.operation().did() as u8,
    ];
    positive.resize(
        positive.len()
            + answered
                .definition
                .response()
                .exact_payload_length()
                .unwrap(),
        0,
    );
    replies.insert(
        answered.definition.operation().did(),
        VecDeque::from([Reply::Payload(positive)]),
    );
    let rejected = candidates
        .iter()
        .find(|candidate| candidate.definition.id() != answered.definition.id())
        .unwrap();
    replies.insert(
        rejected.definition.operation().did(),
        VecDeque::from([Reply::Payload(vec![0x7F, 0x22, 0x31])]),
    );
    state.lock().unwrap().did_replies = replies;
    clear_commands(&state);

    let result = run(&mut core, "knowledge.learn", "");
    assert_eq!(result["ok"], true, "{result}");
    let actual = diagnostic_dids(&state);
    assert_eq!(actual.len(), candidates.len());
    for candidate in &candidates {
        assert_eq!(
            actual
                .iter()
                .filter(|(_, did)| *did == candidate.definition.operation().did())
                .count(),
            1
        );
    }
    assert!(commands(&state)
        .iter()
        .filter(|command| !command.wire.starts_with("22"))
        .all(|command| {
            !["1001\r", "1003\r", "3E80\r", "2701\r", "3101\r"].contains(&command.wire.as_str())
        }));
    let results = result["data"]["results"].as_array().unwrap();
    assert!(results
        .iter()
        .any(|result| result["status"] == "answered" && result["validation"] == "unconfirmed"));
    assert!(results
        .iter()
        .any(|result| result["status"] == "rejected" && result["nrc"] == 0x31));
    assert!(results
        .iter()
        .any(|result| result["status"] == "not_answered"));
}

#[test]
// REQ-026.3
fn req_026_3_zero_limit_and_link_loss_keep_a_partial_result() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    clear_commands(&state);
    let zero = core.learn_knowledge(Duration::ZERO).unwrap();
    assert_eq!(zero["results"].as_array().unwrap().len(), 0);
    assert_eq!(zero["truncated"], true);
    assert!(diagnostic_dids(&state).is_empty());

    let first_did = core
        .knowledge
        .as_ref()
        .unwrap()
        .learning_candidates()
        .unwrap()[0]
        .definition
        .operation()
        .did();
    state.lock().unwrap().did_replies.insert(
        first_did,
        VecDeque::from([Reply::Error(
            "Bluetooth connection failed: test link loss".into(),
        )]),
    );
    let partial = run(&mut core, "knowledge.learn", "");
    assert_eq!(partial["ok"], true, "{partial}");
    assert_eq!(partial["data"]["stopped"], true);
    assert_eq!(partial["data"]["results"].as_array().unwrap().len(), 1);
}

#[test]
// REQ-027.1, REQ-027.2, REQ-027.3, REQ-027.4, REQ-027.5
fn req_027_1_2_3_4_5_mobile_session_lifecycle_reads_and_replays_raw_response() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    let definition = core
        .knowledge
        .as_ref()
        .unwrap()
        .learning_candidates()
        .unwrap()
        .into_iter()
        .find(|candidate| candidate.definition.semantic() == "air.intercooler_outlet_temperature")
        .unwrap()
        .definition;
    let did = definition.operation().did();
    let mut positive = vec![0x62, (did >> 8) as u8, did as u8];
    positive.resize(
        positive.len() + definition.response().exact_payload_length().unwrap(),
        0,
    );
    state.lock().unwrap().did_replies.insert(
        did,
        VecDeque::from([
            Reply::Payload(positive),
            Reply::Payload(vec![0x7F, 0x22, 0x31]),
        ]),
    );
    clear_commands(&state);

    let enabled = run(&mut core, "uds.enable", "");
    assert_eq!(enabled["data"]["active"], true, "{enabled}");
    assert!(commands(&state)
        .iter()
        .any(|command| command.wire == "1003\r"));
    let active_catalog = run(&mut core, "catalog", "");
    let active_signal = active_catalog["data"]["signals"]
        .as_array()
        .unwrap()
        .iter()
        .find(|signal| signal["semantic"] == "air.intercooler_outlet_temperature")
        .unwrap();
    assert_eq!(active_signal["protocol"], "UDS");
    assert_eq!(active_signal["extended_session_required"], true);
    let start = Instant::now();
    let _ = core.runtime.block_on(core.uds.tick(
        core.session.as_mut().unwrap(),
        start + Duration::from_secs(2),
    ));
    assert!(commands(&state)
        .iter()
        .any(|command| command.wire == "3E80\r"));

    let read = run(&mut core, "read", "air.intercooler_outlet_temperature");
    assert_eq!(read["ok"], true, "{read}");
    assert_eq!(read["data"]["uds"]["active"], true);
    assert_eq!(read["data"]["uds_state_after_read"]["state"], "active");
    assert!(core.uds.is_active(), "state after live read: {read}");
    assert!(!read["data"]["value"].is_null());
    let recorded = read["data"].clone();
    let replay = run(&mut core, "replay.read", &recorded.to_string());
    assert_eq!(replay["ok"], true, "{replay}");
    assert_eq!(replay["data"]["value"], read["data"]["value"]);
    assert_eq!(replay["data"]["replay"], true);
    assert!(core.uds.is_active(), "state after replay: {replay}");

    let rejected = run(&mut core, "read", "air.intercooler_outlet_temperature");
    assert_eq!(rejected["ok"], true, "{rejected}");
    assert_eq!(rejected["data"]["status"], "unavailable");
    assert_eq!(rejected["data"]["nrc"], 0x31);
    assert_eq!(rejected["data"]["uds"]["active"], true);
    assert!(
        rejected["data"]["observations"][0]["responses"][0]["payload"] == json!([0x7F, 0x22, 0x31])
    );
    assert!(rejected["data"]["uds_session_observations"]
        .as_array()
        .unwrap()
        .iter()
        .flat_map(|observation| observation["responses"].as_array().into_iter().flatten())
        .any(|response| response["payload"] == json!([0x50, 0x01])));
    let rejected_replay = run(&mut core, "replay.read", &rejected["data"].to_string());
    assert_eq!(rejected_replay["ok"], true, "{rejected_replay}");
    assert_eq!(rejected_replay["data"]["status"], "unavailable");
    assert_eq!(rejected_replay["data"]["nrc"], 0x31);

    let scan = run(&mut core, "dtc.scan", "");
    assert_eq!(scan["ok"], true, "{scan}");
    let commands = commands(&state);
    let leave = commands
        .iter()
        .rposition(|command| command.wire == "1001\r")
        .unwrap();
    let dtc = commands
        .iter()
        .position(|command| command.wire == "03\r")
        .unwrap();
    assert!(leave < dtc);
    assert_eq!(commands[dtc].target, "7DF");
    let inactive_catalog = run(&mut core, "catalog", "");
    assert_eq!(inactive_catalog["data"]["uds"]["active"], false);
    assert!(!inactive_catalog["data"]["signals"]
        .as_array()
        .unwrap()
        .iter()
        .any(|signal| signal["semantic"] == "air.intercooler_outlet_temperature"));
}

#[test]
// REQ-027.5
fn req_027_5_negative_activation_stays_off_and_never_offers_candidates() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    state.lock().unwrap().enter_reply = Reply::Payload(vec![0x7F, 0x10, 0x22]);
    clear_commands(&state);
    let result = run(&mut core, "uds.enable", "");
    assert_eq!(result["data"]["active"], false);
    assert!(result["data"]["error"]
        .as_str()
        .unwrap()
        .contains("7F 10 22"));
    assert_eq!(
        run(&mut core, "catalog", "")["data"]["uds"]["active"],
        false
    );
    assert!(!commands(&state)
        .iter()
        .any(|command| command.wire.starts_with("3E80")));
    assert!(!commands(&state)
        .iter()
        .any(|command| command.wire == "1001\r"));
}

fn catalog_data(core: &mut MobileCore<FakeExchange>) -> Value {
    let catalog = run(core, "catalog", "");
    assert_eq!(catalog["ok"], true, "{catalog}");
    catalog["data"].clone()
}

fn has_semantic(list: &Value, semantic: &str) -> bool {
    list.as_array()
        .unwrap()
        .iter()
        .any(|signal| signal["semantic"] == semantic)
}

#[test]
// REQ-035.1, REQ-035.2
fn req_035_1_2_session_candidates_are_metadata_until_the_session_is_active() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    let key = "dpf.surface_temperature@vag.ecu_target.7e0";

    let inactive = catalog_data(&mut core);
    let candidates = inactive["session_candidates"].as_array().unwrap();
    assert_eq!(candidates.len() as u64, inactive["uds_candidates"]);
    assert!(!candidates.is_empty());
    let surface = candidates
        .iter()
        .find(|signal| signal["semantic"] == "dpf.surface_temperature")
        .expect("the DPF surface temperature is an applicable engine session candidate");
    assert_eq!(surface["key"], key);
    assert_eq!(surface["target_id"], "vag.ecu_target.7e0");
    assert_eq!(
        surface["definition_id"],
        "vag.ea189_session.dpf.surface_temperature"
    );
    assert_eq!(surface["extended_session_required"], true);
    assert_eq!(surface["active"], false);
    assert!(candidates
        .iter()
        .all(|signal| signal["extended_session_required"] == true
            && signal["target_id"] == "vag.ecu_target.7e0"
            && signal["active"] == false));
    for candidate in candidates {
        assert!(
            !inactive["signals"]
                .as_array()
                .unwrap()
                .iter()
                .any(|signal| signal["key"] == candidate["key"]),
            "inactive candidate must not be selectable: {candidate}"
        );
    }

    // Safe inactive gate: neither the key nor the bare semantic reads, and no DID goes on the wire.
    clear_commands(&state);
    for argument in [key, "dpf.surface_temperature"] {
        let refused = run(&mut core, "read", argument);
        assert_eq!(refused["ok"], false, "{refused}");
    }
    assert!(diagnostic_dids(&state).is_empty());

    // A refused activation keeps the candidates as metadata only.
    state.lock().unwrap().enter_reply = Reply::Payload(vec![0x7F, 0x10, 0x22]);
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], false);
    let refused = catalog_data(&mut core);
    assert_eq!(
        refused["session_candidates"].as_array().unwrap().len(),
        candidates.len()
    );
    assert!(!has_semantic(
        &refused["signals"],
        "dpf.surface_temperature"
    ));

    // Active session: the same signals become selectable with the same key, flagged active.
    state.lock().unwrap().enter_reply = Reply::Payload(vec![0x50, 0x03, 0, 0x32, 1, 0xF4]);
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    let active = catalog_data(&mut core);
    let live = active["signals"]
        .as_array()
        .unwrap()
        .iter()
        .find(|signal| signal["key"] == key)
        .expect("active session signal is selectable");
    assert_eq!(live["extended_session_required"], true);
    let active_candidates = active["session_candidates"].as_array().unwrap();
    assert_eq!(active_candidates.len(), candidates.len());
    assert!(active_candidates
        .iter()
        .all(|signal| signal["active"] == true));

    // Leaving the session removes them from the selectable catalog again; the metadata stays.
    assert_eq!(run(&mut core, "uds.disable", "")["data"]["active"], false);
    let after = catalog_data(&mut core);
    assert!(!has_semantic(&after["signals"], "dpf.surface_temperature"));
    assert_eq!(
        after["session_candidates"].as_array().unwrap().len(),
        candidates.len()
    );
}

#[test]
// REQ-035.1, REQ-035.3
fn req_035_3_component_preset_semantics_exist_in_the_effective_catalog() {
    // Mirrors the semantics of ComponentPresets.java: standard PIDs, default-session Knowledge, session-only.
    let standard = [
        "engine.rpm",
        "engine.egr.commanded",
        "engine.egr.error",
        "engine.maf",
        "engine.intake_manifold_pressure",
        "engine.barometric_pressure",
        "engine.load",
        "engine.coolant_temperature",
        "engine.oil_temperature",
        "vehicle.ambient_air_temperature",
        "vehicle.speed",
    ];
    let knowledge = [
        "dpf.differential_pressure",
        "dpf.differential_pressure_offset",
        "dpf.soot_mass_calculated",
        "dpf.soot_mass_measured",
        "dpf.distance_since_regeneration",
        "dpf.time_since_regeneration",
        "dpf.field_regeneration_request_status",
        "dpf.field_regeneration_lock_status",
        "exhaust.temperature.pre_dpf",
        "exhaust.temperature.post_dpf",
        "egr.valve_duty",
        "engine.boost_pressure_actual",
        "engine.boost_pressure_commanded",
        "boost.regulator_feedback",
        "boost.turbine_actuator_activation",
        "pedal.accelerator_sensor_1",
        "cooling.radiator_outlet_temperature_actual",
        "cooling.radiator_outlet_temperature_commanded",
        "cooling.fan1_duty",
        "cooling.fan2_duty",
        "engine.rail_pressure_actual",
        "engine.rail_pressure_commanded",
        "fuel.rail_pressure_control_deviation",
        "fuel.metering_valve_duty",
        "fuel.pressure_regulator_duty",
        "injection.quantity_deviation_cylinder1",
        "injection.quantity_deviation_cylinder2",
        "injection.quantity_deviation_cylinder3",
        "injection.quantity_deviation_cylinder4",
    ];
    let session = [
        "dpf.surface_temperature",
        "egr.low_pressure_closing",
        "air.intercooler_outlet_temperature",
    ];
    let (mut core, _, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    let data = catalog_data(&mut core);
    for semantic in standard {
        assert!(has_semantic(&data["signals"], semantic), "{semantic}");
    }
    for semantic in knowledge {
        let signal = data["signals"]
            .as_array()
            .unwrap()
            .iter()
            .find(|signal| signal["semantic"] == semantic && signal["key"].is_string())
            .unwrap_or_else(|| panic!("{semantic} is a default-session Knowledge signal"));
        assert_eq!(signal["extended_session_required"], false, "{semantic}");
        assert!(signal["key"].as_str().unwrap().starts_with(semantic));
    }
    for semantic in session {
        assert!(
            has_semantic(&data["session_candidates"], semantic),
            "{semantic}"
        );
        assert!(
            !data["signals"]
                .as_array()
                .unwrap()
                .iter()
                .any(|signal| signal["semantic"] == semantic && signal["key"].is_string()),
            "{semantic} is not selectable while the session is inactive"
        );
    }
}

#[test]
// REQ-035.2
fn req_035_2_without_knowledge_or_engine_there_are_no_session_candidates() {
    let mut core = MobileCore::new(FakeExchange(Arc::new(Mutex::new(LinkState {
        commands: Vec::new(),
        target: "7DF".into(),
        responders: BTreeMap::new(),
        presence: BTreeMap::new(),
        all_present: false,
        identification_dids: BTreeSet::new(),
        did_replies: BTreeMap::new(),
        enter_reply: Reply::NoData,
        leave_reply: Reply::NoData,
        mode01_replies: VecDeque::new(),
        tester_replies: VecDeque::new(),
        on_command: None,
    }))))
    .unwrap();
    let data = catalog_data(&mut core);
    assert_eq!(data["session_candidates"], json!([]));
    assert_eq!(data["uds_candidates"], 0);
}

#[test]
// REQ-024.4, REQ-027.5
fn req_024_4_malformed_offline_replay_does_not_touch_active_vehicle_session() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    let enabled = run(&mut core, "uds.enable", "");
    assert_eq!(enabled["data"]["active"], true, "{enabled}");
    clear_commands(&state);

    let replay = run(&mut core, "replay.read", "{}");

    assert_eq!(replay["ok"], false, "{replay}");
    assert!(commands(&state).is_empty());
    assert_eq!(replay["uds"]["active"], true);
}

const SESSION_SIGNAL: &str = "air.intercooler_outlet_temperature";
const RPM_RESPONSE: [u8; 4] = [0x41, 0x0C, 0x1A, 0xF8];

fn session_definition(core: &MobileCore<FakeExchange>) -> crate::knowledge_db::KnowledgeDefinition {
    core.knowledge
        .as_ref()
        .unwrap()
        .learning_candidates()
        .unwrap()
        .into_iter()
        .find(|candidate| candidate.definition.semantic() == SESSION_SIGNAL)
        .unwrap()
        .definition
}

/// An active extended session on the engine target with `answers` all-zero session DID replies queued;
/// the command log starts empty.
fn active_session(answers: usize) -> (MobileCore<FakeExchange>, Arc<Mutex<LinkState>>) {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    let definition = session_definition(&core);
    let did = definition.operation().did();
    let mut positive = vec![0x62, (did >> 8) as u8, did as u8];
    positive.resize(
        positive.len() + definition.response().exact_payload_length().unwrap(),
        0,
    );
    state.lock().unwrap().did_replies.insert(
        did,
        (0..answers)
            .map(|_| Reply::Payload(positive.clone()))
            .collect(),
    );
    let enabled = run(&mut core, "uds.enable", "");
    assert_eq!(enabled["data"]["active"], true, "{enabled}");
    clear_commands(&state);
    (core, state)
}

fn wires(state: &Arc<Mutex<LinkState>>) -> Vec<String> {
    commands(state)
        .into_iter()
        .map(|command| command.wire)
        .collect()
}

fn contains_payload(observations: &Value, payload: &[u8]) -> bool {
    observations
        .as_array()
        .into_iter()
        .flatten()
        .flat_map(|observation| observation["responses"].as_array().into_iter().flatten())
        .any(|response| response["payload"] == json!(payload))
}

#[test]
// REQ-027.6
fn req_027_6_standard_and_session_reads_alternate_in_one_active_session() {
    let (mut core, state) = active_session(2);
    let mut recordings = Vec::new();
    for _ in 0..2 {
        let standard = run(&mut core, "read", "engine.rpm");
        assert_eq!(standard["ok"], true, "{standard}");
        assert_eq!(standard["data"]["value"].as_f64(), Some(1726.0));
        assert_eq!(standard["data"]["uds"]["active"], true);
        assert_eq!(standard["data"]["uds_state_after_read"]["state"], "active");
        assert!(contains_payload(
            &standard["data"]["observations"],
            &RPM_RESPONSE
        ));
        recordings.push(standard["data"].clone());
        let session = run(&mut core, "read", SESSION_SIGNAL);
        assert_eq!(session["ok"], true, "{session}");
        assert_eq!(session["data"]["uds"]["active"], true);
    }
    assert!(core.uds.is_active());

    let log = commands(&state);
    // Serialized alternation on the engine target, with no session change or functional reinitialization.
    let reads: Vec<&str> = log
        .iter()
        .map(|command| command.wire.as_str())
        .filter(|wire| *wire == "010C\r" || wire.starts_with("22"))
        .collect();
    assert_eq!(reads.len(), 4, "{reads:?}");
    assert_eq!(reads[0], "010C\r");
    assert!(reads[1].starts_with("22"));
    assert_eq!(reads[2], "010C\r");
    assert!(reads[3].starts_with("22"));
    for command in &log {
        assert!(
            !matches!(command.wire.as_str(), "1003\r" | "1001\r" | "ATZ\r"),
            "unexpected {:?}",
            command.wire
        );
        assert_eq!(command.target, "7E0", "{:?}", command.wire);
    }
    assert!(!log.iter().any(|command| command.wire == "ATSH 7DF\r"));

    // The recording of a standard read replays offline, without traffic or a session change.
    clear_commands(&state);
    let replay = run(&mut core, "replay.read", &recordings[0].to_string());
    assert_eq!(replay["ok"], true, "{replay}");
    assert_eq!(replay["data"]["value"].as_f64(), Some(1726.0));
    assert_eq!(replay["data"]["replay"], true);
    assert_eq!(replay["data"]["uds"]["active"], true);
    assert!(commands(&state).is_empty());
    assert!(core.uds.is_active());
}

#[test]
// REQ-027.6, REQ-027.3
fn req_027_6_failed_standard_read_returns_to_default_and_keeps_evidence() {
    let failures = [
        Reply::Payload(vec![0x7F, 0x01, 0x12]),
        Reply::NoData,
        Reply::Error("link lost".into()),
    ];
    for failure in failures {
        let (mut core, state) = active_session(1);
        state.lock().unwrap().mode01_replies.push_back(failure);

        let failed = run(&mut core, "read", "engine.rpm");

        assert_eq!(failed["ok"], false, "{failed}");
        assert_eq!(failed["uds"]["active"], false, "{failed}");
        assert_eq!(failed["uds"]["state"], "inactive", "{failed}");
        assert_eq!(failed["uds_at_request"]["active"], true, "{failed}");
        assert!(failed["observations"].is_array(), "{failed}");
        assert!(contains_payload(
            &failed["uds_session_observations"],
            &[0x50, 0x01]
        ));
        let log = wires(&state);
        let read = log.iter().position(|wire| wire == "010C\r").unwrap();
        let leave = log.iter().position(|wire| wire == "1001\r").unwrap();
        assert!(read < leave, "{log:?}");

        // The next selected read is an ordinary default-session read to the engine target.
        clear_commands(&state);
        let next = run(&mut core, "read", "engine.rpm");
        assert_eq!(next["ok"], true, "{next}");
        assert_eq!(next["data"]["uds"]["active"], false);
        assert!(!wires(&state)
            .iter()
            .any(|wire| matches!(wire.as_str(), "1003\r" | "ATZ\r")));
        let session = run(&mut core, "read", SESSION_SIGNAL);
        assert_eq!(session["ok"], false, "{session}");
    }
}

#[test]
// REQ-027.6, REQ-027.4
fn req_027_6_missing_engine_target_ends_the_session_without_a_read() {
    let (mut core, state) = active_session(1);
    core.engine = None;

    let result = run(&mut core, "read", "engine.rpm");

    assert_eq!(result["ok"], false, "{result}");
    assert!(
        result["error"]
            .as_str()
            .unwrap()
            .contains("validated engine target"),
        "{result}"
    );
    assert_eq!(result["uds_at_request"]["active"], true, "{result}");
    assert_eq!(result["uds"]["active"], false, "{result}");
    assert!(contains_payload(
        &result["uds_session_observations"],
        &[0x50, 0x01]
    ));
    let log = wires(&state);
    assert!(log.iter().any(|wire| wire == "1001\r"), "{log:?}");
    assert!(
        !log.iter()
            .any(|wire| matches!(wire.as_str(), "010C\r" | "ATZ\r")),
        "{log:?}"
    );
}

#[test]
// REQ-027.6, REQ-027.4
fn req_027_6_session_on_another_request_address_ends_without_a_read() {
    let (mut core, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut core);
    // The identified, validated engine target is 7E0/7E8. Open the session on 7E1 through the session
    // state directly, so the check compares two different, otherwise valid targets.
    let definition = session_definition(&core);
    let other = RequestTarget::concrete(
        ProtocolContext::new(Protocol::Obd2, AddressingContext::Physical),
        RequestAddress::new("elm-header", "7E1"),
    );
    let responder = crate::elm::ResponderIdentity::ElmHeader("7E8".into());
    let _ = core.runtime.block_on(core.uds.enable(
        core.session.as_mut().unwrap(),
        other,
        responder,
        &[&definition],
        Instant::now(),
    ));
    assert!(core.uds.is_active());
    assert!(!core.uds_matches_validated_engine());
    clear_commands(&state);

    let result = run(&mut core, "read", "engine.rpm");

    assert_eq!(result["ok"], false, "{result}");
    assert!(
        result["error"]
            .as_str()
            .unwrap()
            .contains("validated engine target"),
        "{result}"
    );
    assert_eq!(result["uds_at_request"]["target"], "7E1", "{result}");
    assert_eq!(result["uds"]["active"], false, "{result}");
    let log = commands(&state);
    let leave = log.iter().find(|command| command.wire == "1001\r").unwrap();
    assert_eq!(leave.target, "7E1");
    assert!(
        !log.iter()
            .any(|command| matches!(command.wire.as_str(), "010C\r" | "ATZ\r")),
        "{:?}",
        wires(&state)
    );
}

#[test]
// REQ-027.6, REQ-027.2
fn req_027_6_failed_keepalive_never_falls_back_to_an_ordinary_read() {
    let (mut core, state) = active_session(0);
    state
        .lock()
        .unwrap()
        .tester_replies
        .push_back(Reply::Error("link lost".into()));
    // Tester present is due two seconds after activation.
    std::thread::sleep(Duration::from_millis(2100));

    let result = run(&mut core, "read", "engine.rpm");

    assert_eq!(result["ok"], false, "{result}");
    assert!(result["error"].as_str().unwrap().contains("link lost"));
    assert_eq!(result["uds"]["active"], false, "{result}");
    assert_eq!(result["uds_at_request"]["active"], true, "{result}");
    assert!(contains_payload(
        &result["uds_session_observations"],
        &[0x50, 0x01]
    ));
    let log = wires(&state);
    assert!(log.iter().any(|wire| wire == "3E80\r"), "{log:?}");
    assert!(log.iter().any(|wire| wire == "1001\r"), "{log:?}");
    assert!(
        !log.iter()
            .any(|wire| matches!(wire.as_str(), "010C\r" | "ATZ\r")),
        "{log:?}"
    );
}

const BUSY: [u8; 3] = [0x7F, 0x22, 0x21];
const PENDING: [u8; 3] = [0x7F, 0x22, 0x78];
const F187_ABC: [u8; 6] = [0x62, 0xF1, 0x87, b'A', b'B', b'C'];
const F187_XYZ: [u8; 6] = [0x62, 0xF1, 0x87, b'X', b'Y', b'Z'];

/// One evidence table shared by the live mobile path and its replay.
type Case = (&'static str, Vec<Vec<u8>>, &'static str, Option<u8>);

fn intermediate_cases() -> Vec<Case> {
    vec![
        (
            "busy then positive",
            vec![BUSY.to_vec(), F187_ABC.to_vec()],
            "supported",
            None,
        ),
        (
            "pending then positive",
            vec![PENDING.to_vec(), F187_ABC.to_vec()],
            "supported",
            None,
        ),
        (
            "busy then out of range",
            vec![BUSY.to_vec(), vec![0x7F, 0x22, 0x31]],
            "unsupported",
            None,
        ),
        (
            "only busy",
            vec![BUSY.to_vec(), BUSY.to_vec()],
            "negative_response",
            Some(0x21),
        ),
        (
            "conflicting finals",
            vec![BUSY.to_vec(), F187_ABC.to_vec(), F187_XYZ.to_vec()],
            "malformed",
            None,
        ),
    ]
}

#[test]
// REQ-023.7, REQ-023.8
fn req_023_7_8_live_mobile_discovery_and_replay_agree_on_intermediate_responses() {
    for (name, frames, status, nrc) in intermediate_cases() {
        let (mut live, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
        state
            .lock()
            .unwrap()
            .did_replies
            .insert(0xF187, VecDeque::from([Reply::Frames(frames.clone())]));
        let live_result = discover(&mut live);
        let live_observation = &live_result["targets"][0]["observations"][0];
        assert_eq!(live_result["targets"][0]["target_id"], "vag.ecu_target.7e0");
        assert_eq!(
            live_observation["status"], status,
            "live {name}: {live_result}"
        );
        assert_eq!(
            live_observation["responses"].as_array().unwrap().len(),
            frames.len()
        );
        if let Some(nrc) = nrc {
            assert_eq!(live_observation["nrc"], nrc, "live {name}");
        }

        let catalog = KnowledgeCatalog::embedded_pinned().unwrap();
        let recording = json!({
            "knowledge_repository": catalog.pin().repository(),
            "knowledge_revision": catalog.pin().revision(),
            "targets": [{"target_id": "vag.ecu_target.7e0", "observations": [{
                "semantic": "ecu.manufacturer_spare_part_number",
                "definition_id": "uds.f187.manufacturer_spare_part_number",
                "request": [0x22, 0xF1, 0x87],
                "responses": frames
                    .iter()
                    .map(|payload| json!({"responder": "7E8", "payload": payload}))
                    .collect::<Vec<_>>()
            }]}]
        });
        let mut replay = MobileCore::new(FakeExchange(state)).unwrap();
        let replayed = run(&mut replay, "replay.ecu.discover", &recording.to_string());
        assert_eq!(replayed["ok"], true, "replay {name}: {replayed}");
        assert_eq!(
            replayed["data"]["targets"][0]["observations"][0]["status"], status,
            "replay {name}"
        );
    }
}

#[test]
// REQ-023.7, REQ-023.8
fn req_023_7_8_live_knowledge_read_and_replay_use_the_decisive_response() {
    let (mut live, state, _) = setup(false, &[(0x7E0, Presence::Positive)]);
    discover(&mut live);
    let definition = live
        .knowledge
        .as_ref()
        .unwrap()
        .learning_candidates()
        .unwrap()
        .into_iter()
        .find(|candidate| candidate.definition.semantic() == "air.intercooler_outlet_temperature")
        .unwrap()
        .definition;
    let did = definition.operation().did();
    let mut positive = vec![0x62, (did >> 8) as u8, did as u8];
    positive.resize(
        positive.len() + definition.response().exact_payload_length().unwrap(),
        0,
    );
    state.lock().unwrap().did_replies.insert(
        did,
        VecDeque::from([Reply::Frames(vec![BUSY.to_vec(), positive])]),
    );
    let learned = run(&mut live, "knowledge.learn", "");
    assert_eq!(learned["ok"], true, "{learned}");
    let answered = |result: &Value| {
        result["data"]["results"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|item| item["definition_id"] == definition.id() && item["status"] == "answered")
            .count()
    };
    assert_eq!(answered(&learned), 1, "live {learned}");

    let mut replay = MobileCore::new(FakeExchange(state)).unwrap();
    let replayed = run(
        &mut replay,
        "replay.knowledge.learn",
        &learned["data"].to_string(),
    );
    assert_eq!(replayed["ok"], true, "{replayed}");
    assert_eq!(answered(&replayed), 1, "replay {replayed}");
}

mod assistant_tests;

mod harness_tests;
mod harness_transport;
mod smart_session_tests;
