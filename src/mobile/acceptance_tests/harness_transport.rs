//! #359 transport harness: a virtual ELM adapter behind the production `mobile::Exchange` seam plus the
//! adverse-adapter scenarios of REQ-046.2 and REQ-046.5-.18.
//!
//! Everything here is synthetic and test-only. The adapter model answers by command *and* routing state
//! (header, response filter, echo/header/space flags, reset, protocol search, per-ECU session state), never by
//! FIFO position. All parsing, retry, routing and session policy under test belongs to the real `ElmSession`,
//! `MobileCore` and assistant policy; this module only supplies bytes, a virtual clock and a trace.
//!
//! Limits (stated, not hidden):
//! * The virtual clock drives the adapter model (reply latency, timeouts, ECU S3 timer). `MobileCore` itself
//!   still uses `std::time::Instant` for keepalive/expiry and `SystemTime` for result timestamps.
//! * Late bytes: the hostile default keeps them and prefixes them to the next diagnostic reply, proving what the
//!   Rust layer does when handed such bytes. `TraceProbe::buffer_unsolicited` instead models the production link
//!   (`BleTransport`), which buffers them and returns them from `try_exchange` without sending (REQ-040.4); the
//!   Java framing itself is covered by the Android acceptance run, not here.
#![allow(dead_code)] // The pub(super) API is for the parent acceptance tests.

use super::*;
use crate::elm::ElmExchange;
use crate::mobile::register::{Assumed, Isolation, Observed};
use crate::mobile::{execute_nonblocking, Exchanged, PlatformExchange, LATE_ANSWER_WINDOW};
use std::sync::atomic::{AtomicUsize, Ordering as AtomicOrdering};

const S3_MS: u64 = 5_000;
static VEHICLE_FIXTURE: std::sync::LazyLock<Value> = std::sync::LazyLock::new(|| {
    serde_json::from_str(include_str!("../../../tests/fixtures/virtual-vehicle.json")).unwrap()
});
fn vehicle_fixture() -> &'static Value {
    &VEHICLE_FIXTURE
}

// ------------------------------------------------------------------------------------------------------
// public-to-parent API
// ------------------------------------------------------------------------------------------------------

/// One adapter request as the transport boundary saw it.
#[derive(Clone, Debug)]
pub(super) struct Trace {
    pub(super) wire: String,
    pub(super) started_ms: u64,
    pub(super) ended_ms: u64,
    /// `Ok(raw adapter text)` or `Err(transport error text)`.
    pub(super) result: Result<String, String>,
}

/// A scripted adapter misbehavior that replaces the model's answer for one request.
#[derive(Clone)]
pub(super) enum Behavior {
    /// Immediate fixture response (or the default model latency outside Smart timing tests).
    Reply(Vec<String>),
    /// Raw adapter lines with their arrival time (ms after the request) and the time the prompt `>` arrives
    /// (`None`: never). Lines and prompt later than the request timeout are late: the exchange fails with a
    /// timeout and the late lines stay in the stale buffer.
    Lines {
        lines: Vec<(u64, String)>,
        prompt_at: Option<u64>,
    },
    /// The BLE link drops while the request is pending; the model's reply becomes an orphan.
    Disconnect,
    /// The normal model response after a specified delay.
    Delayed(u64),
}

impl Behavior {
    /// Lines arrive at 5 ms, the prompt at 10 ms.
    pub(super) fn reply(lines: &[&str]) -> Self {
        Self::Reply(lines.iter().map(|line| (*line).to_owned()).collect())
    }

    pub(super) fn timed(lines: &[(u64, &str)], prompt_at: Option<u64>) -> Self {
        Self::Lines {
            lines: lines
                .iter()
                .map(|(at, line)| (*at, (*line).to_owned()))
                .collect(),
            prompt_at,
        }
    }

    /// Nothing ever arrives.
    pub(super) fn silent() -> Self {
        Self::timed(&[], None)
    }
}

#[derive(Default)]
struct Gauge {
    active: AtomicUsize,
    peak: AtomicUsize,
}

/// The observer of a [`VirtualAdapter`]; clones share the adapter's state.
#[derive(Clone)]
pub(super) struct TraceProbe {
    sim: Arc<Mutex<Sim>>,
    gauge: Arc<Gauge>,
}

impl TraceProbe {
    pub(super) fn transactions(&self) -> Vec<Trace> {
        self.sim.lock().unwrap().traces.clone()
    }

    pub(super) fn len(&self) -> usize {
        self.sim.lock().unwrap().traces.len()
    }

    pub(super) fn transactions_since(&self, mark: usize) -> Vec<Trace> {
        self.sim.lock().unwrap().traces[mark..].to_vec()
    }

    pub(super) fn wires_since(&self, mark: usize) -> Vec<String> {
        self.transactions_since(mark)
            .into_iter()
            .map(|trace| trace.wire)
            .collect()
    }

    /// Requests inside `exchange` right now (counted outside the adapter lock, so overlap would show).
    pub(super) fn outstanding(&self) -> usize {
        self.gauge.active.load(AtomicOrdering::SeqCst)
    }

    /// The most requests that were ever inside `exchange` at once.
    pub(super) fn peak_outstanding(&self) -> usize {
        self.gauge.peak.load(AtomicOrdering::SeqCst)
    }

    pub(super) fn now_ms(&self) -> u64 {
        self.sim.lock().unwrap().now
    }

    pub(super) fn instant_responses(&self) {
        self.sim.lock().unwrap().instant_responses = true;
    }

    pub(super) fn clock_now(&self) -> Instant {
        let sim = self.sim.lock().unwrap();
        sim.origin + Duration::from_millis(sim.now)
    }
    /// Idle virtual time (no sleeping).
    pub(super) fn advance_ms(&self, ms: u64) {
        self.sim.lock().unwrap().now += ms;
    }

    /// REQ-040.4: model the production platform link (`BleTransport`), which buffers frames that arrive outside
    /// a request and returns them from `try_exchange` without sending, instead of the hostile default that
    /// prefixes them to the next reply.
    pub(super) fn buffer_unsolicited(&self) {
        self.sim.lock().unwrap().buffered = true;
    }

    /// Adapter lines that arrive while no request is outstanding.
    pub(super) fn arrive(&self, lines: &[&str]) {
        let mut sim = self.sim.lock().unwrap();
        sim.stale
            .extend(lines.iter().map(|line| (*line).to_owned()));
        sim.stale_any = true;
    }

    /// The next request with this exact wire (and, when given, this selected request header) is answered by
    /// `behavior`; scripts for the same match queue in order.
    pub(super) fn script(&self, wire: &str, header: Option<&str>, behavior: Behavior) {
        self.sim.lock().unwrap().scripts.push((
            wire.to_owned(),
            header.map(str::to_owned),
            behavior,
        ));
    }

    /// Scripts that were never consumed.
    pub(super) fn pending_scripts(&self) -> usize {
        self.sim.lock().unwrap().scripts.len()
    }

    /// Runs on the calling thread while the request is outstanding and the adapter lock is free.
    pub(super) fn on_command(&self, wire: &str, hook: impl Fn() + Send + Sync + 'static) {
        let hook: Arc<dyn Fn() + Send + Sync> = Arc::new(hook);
        self.sim.lock().unwrap().hooks.push((wire.to_owned(), hook));
    }

    /// Stored (Mode 03) codes of the engine ECU; empty answers `43 00`.
    pub(super) fn set_stored_dtcs(&self, codes: &[[u8; 2]]) {
        self.ecu_mut("7E0", |ecu| ecu.stored = codes.to_vec());
    }

    /// Pending (Mode 07) codes of the engine ECU; empty answers `47 00`.
    pub(super) fn set_pending_dtcs(&self, codes: &[[u8; 2]]) {
        self.ecu_mut("7E0", |ecu| ecu.pending = codes.to_vec());
    }

    /// Mode 01 PID data of the engine ECU (`None` removes the PID so it is unsupported).
    pub(super) fn set_pid(&self, pid: u8, data: Option<&[u8]>) {
        self.ecu_mut("7E0", |ecu| match data {
            Some(data) => {
                ecu.pids.insert(pid, data.to_vec());
            }
            None => {
                ecu.pids.remove(&pid);
            }
        });
    }

    /// A DID data record of the ECU with this request id.
    pub(super) fn set_did(&self, request: &str, did: u16, data: &[u8], session_only: bool) {
        self.ecu_mut(request, |ecu| {
            ecu.dids.insert(did, (data.to_vec(), session_only));
        });
    }

    /// Another present ECU with the engine's DID table (identification DIDs, 0x1356, session DID 0x1628).
    pub(super) fn add_ecu(&self, request: &str, response: &str) {
        let mut sim = self.sim.lock().unwrap();
        let mut ecu = sim.ecus[0].clone();
        ecu.req = request.to_owned();
        ecu.resp = response.to_owned();
        ecu.extended = false;
        sim.ecus.push(ecu);
    }

    /// `"default"` or `"extended"`, from the model's S3 timer on the virtual clock.
    pub(super) fn session_of(&self, request: &str) -> &'static str {
        let sim = self.sim.lock().unwrap();
        let ecu = sim.ecus.iter().find(|ecu| ecu.req == request).unwrap();
        if ecu.extended && sim.now.saturating_sub(ecu.last_ms) <= S3_MS {
            "extended"
        } else {
            "default"
        }
    }

    pub(super) fn link_up(&self) -> bool {
        self.sim.lock().unwrap().link_up
    }

    /// A fresh physical connection: adapter flags reset, stale bytes dropped. With `leak_orphan` the reply of the
    /// request that was pending at the disconnect is offered, as stale bytes, to the first request afterwards.
    /// ECU session state is not touched: the vehicle does not know about the BLE link.
    pub(super) fn reconnect(&self, leak_orphan: bool) {
        let mut sim = self.sim.lock().unwrap();
        sim.link_up = true;
        sim.reset_adapter();
        sim.stale.clear();
        sim.stale_any = false;
        let orphan = std::mem::take(&mut sim.orphan);
        if leak_orphan {
            sim.stale = orphan;
            sim.stale_any = true;
        }
    }

    fn ecu_mut(&self, request: &str, change: impl FnOnce(&mut VEcu)) {
        let mut sim = self.sim.lock().unwrap();
        let ecu = sim
            .ecus
            .iter_mut()
            .find(|ecu| ecu.req == request)
            .unwrap_or_else(|| panic!("no virtual ECU {request}"));
        change(ecu);
    }
}

/// The virtual adapter: implements the production seam.
pub(super) struct VirtualAdapter {
    sim: Arc<Mutex<Sim>>,
    gauge: Arc<Gauge>,
}

impl Exchange for VirtualAdapter {
    fn clock_now(&self) -> Instant {
        let sim = self.sim.lock().unwrap();
        sim.origin + Duration::from_millis(sim.now)
    }

    fn exchange(&mut self, command: &str, timeout: Duration) -> Result<String, String> {
        struct Leave<'a>(&'a AtomicUsize);
        impl Drop for Leave<'_> {
            fn drop(&mut self) {
                self.0.fetch_sub(1, AtomicOrdering::SeqCst);
            }
        }
        let now = self.gauge.active.fetch_add(1, AtomicOrdering::SeqCst) + 1;
        self.gauge.peak.fetch_max(now, AtomicOrdering::SeqCst);
        let _leave = Leave(&self.gauge.active);
        let hook = self
            .sim
            .lock()
            .unwrap()
            .hooks
            .iter()
            .find(|(wire, _)| wire == command)
            .map(|(_, hook)| hook.clone());
        if let Some(hook) = hook {
            hook();
        }
        let timeout_ms = timeout.as_millis() as u64;
        self.sim.lock().unwrap().handle(command, timeout_ms)
    }

    fn try_exchange(&mut self, command: &str, timeout: Duration) -> Result<Exchanged, String> {
        {
            let mut sim = self.sim.lock().unwrap();
            if sim.buffered && !sim.stale.is_empty() {
                let frames = std::mem::take(&mut sim.stale);
                sim.stale_any = false;
                return Ok(Exchanged::Unsolicited(format!("{}\r>", frames.join("\r"))));
            }
        }
        self.exchange(command, timeout).map(Exchanged::Response)
    }
}

/// An uninitialized core on the virtual adapter (nothing sent yet).
pub(super) fn unbooted() -> (MobileCore<VirtualAdapter>, TraceProbe) {
    let sim = Arc::new(Mutex::new(Sim::new()));
    let gauge = Arc::new(Gauge::default());
    let adapter = VirtualAdapter {
        sim: sim.clone(),
        gauge: gauge.clone(),
    };
    (MobileCore::new(adapter).unwrap(), TraceProbe { sim, gauge })
}

/// The adapter alone, for direct model checks.
pub(super) fn adapter_only() -> (VirtualAdapter, TraceProbe) {
    let sim = Arc::new(Mutex::new(Sim::new()));
    let gauge = Arc::new(Gauge::default());
    (
        VirtualAdapter {
            sim: sim.clone(),
            gauge: gauge.clone(),
        },
        TraceProbe { sim, gauge },
    )
}

/// The parent's entry point: a core on which the `initialize` action has **already run** (so the trace starts with
/// `ATI, AT@1, ATZ, ATE0, ATL0, ATS1, ATH1, ATSP0, 0100`). The vehicle is NOT inventoried: the caller runs the
/// real `inventory` (and `ecu.discover`) actions; nothing is seeded into `MobileCore`.
///
/// Model vehicle: a synthetic VAG identity (VIN `WVWZZZ1KZAM123456`), engine ECU 7E0/7E8 (only ECU present),
/// Mode 01 support `0C` (RPM, `1A F8` = 1726 rpm) and `10` (MAF, `03 E8` = 10.00 g/s) only, stored DTC P0401
/// (`7E8 03 43 04 01`), no pending DTC (`7E8 02 47 00`), embedded identification DIDs (`62 DD DD 31 32 33`),
/// Knowledge DID 0x1356 = `62 13 56 00 64` (value 1.0), session-only DID 0x1628 = `62 16 28 0B 54`.
pub(super) fn fixture() -> (MobileCore<VirtualAdapter>, TraceProbe) {
    let (mut core, probe) = unbooted();
    let initialized = run(&mut core, "initialize", "");
    assert_eq!(initialized["ok"], true, "{initialized}");
    (core, probe)
}

/// Real `initialize`, `inventory` and `ecu.discover` on a core (used after a reconnect as well).
pub(super) fn establish(core: &mut MobileCore<VirtualAdapter>) {
    let initialized = run(core, "initialize", "");
    assert_eq!(initialized["ok"], true, "{initialized}");
    inventory_and_discover(core);
}

fn inventory_and_discover(core: &mut MobileCore<VirtualAdapter>) {
    let inventory = run(core, "inventory", "");
    assert_eq!(inventory["ok"], true, "{inventory}");
    assert_eq!(
        inventory["data"]["engine_target_validated"], true,
        "{inventory}"
    );
    let discovery = run(core, "ecu.discover", "");
    assert_eq!(discovery["ok"], true, "{discovery}");
}

// ------------------------------------------------------------------------------------------------------
// the adapter + vehicle model
// ------------------------------------------------------------------------------------------------------

#[derive(Clone)]
struct VEcu {
    req: String,
    resp: String,
    extended: bool,
    last_ms: u64,
    /// DID -> (record, only answered in the extended session).
    dids: BTreeMap<u16, (Vec<u8>, bool)>,
    pids: BTreeMap<u8, Vec<u8>>,
    stored: Vec<[u8; 2]>,
    pending: Vec<[u8; 2]>,
}

impl VEcu {
    fn engine() -> Self {
        let fixture = vehicle_fixture();
        let catalog = KnowledgeCatalog::embedded_pinned().unwrap();
        let identification = parse_hex(fixture["identification"].as_str().unwrap()).unwrap();
        let extended = fixture["extended_dids"].as_array().unwrap();
        let mut dids = BTreeMap::new();
        for candidate in EcuIdentificationPlan::from_catalog(&catalog)
            .unwrap()
            .candidates()
        {
            dids.insert(candidate.did(), (identification.clone(), false));
        }
        for (key, value) in fixture["dids"].as_object().unwrap() {
            dids.insert(
                u16::from_str_radix(key, 16).unwrap(),
                (
                    parse_hex(value.as_str().unwrap()).unwrap(),
                    extended.iter().any(|v| v.as_str() == Some(key)),
                ),
            );
        }
        let pids = fixture["pids"]
            .as_object()
            .unwrap()
            .iter()
            .map(|(key, value)| {
                (
                    u8::from_str_radix(key, 16).unwrap(),
                    parse_hex(value.as_str().unwrap()).unwrap(),
                )
            })
            .collect();
        let codes = |field: &str| {
            fixture[field]
                .as_array()
                .unwrap()
                .iter()
                .map(|value| {
                    let bytes = parse_hex(value.as_str().unwrap()).unwrap();
                    [bytes[0], bytes[1]]
                })
                .collect()
        };
        Self {
            req: fixture["request_id"].as_str().unwrap().into(),
            resp: fixture["response_id"].as_str().unwrap().into(),
            extended: false,
            last_ms: 0,
            dids,
            pids,
            stored: codes("stored_dtcs"),
            pending: codes("pending_dtcs"),
        }
    }

    /// ISO-TP frames (with PCI) of this ECU's answer; empty when it stays silent.
    fn respond(&mut self, request: &[u8], now: u64) -> Vec<Vec<u8>> {
        if self.extended && now.saturating_sub(self.last_ms) > S3_MS {
            self.extended = false; // S3 expired on the virtual clock
        }
        if self.extended {
            self.last_ms = now;
        }
        let payload: Option<Vec<u8>> = match request {
            [0x01, 0x00] => {
                let mut bitmap = 0u32;
                for pid in self.pids.keys().filter(|pid| (1..=32).contains(*pid)) {
                    bitmap |= 1 << (32 - u32::from(*pid));
                }
                let mut payload = vec![0x41, 0x00];
                payload.extend_from_slice(&bitmap.to_be_bytes());
                Some(payload)
            }
            [0x01, pid] => self.pids.get(pid).map(|data| {
                let mut payload = vec![0x41, *pid];
                payload.extend_from_slice(data);
                payload
            }),
            [0x03] => Some(dtc_payload(0x43, &self.stored)),
            [0x07] => Some(dtc_payload(0x47, &self.pending)),
            [0x09, 0x02] => {
                let mut payload = vec![0x49, 0x02, 0x01];
                payload.extend_from_slice(vehicle_fixture()["vin"].as_str().unwrap().as_bytes());
                Some(payload)
            }
            [0x22, high, low] => {
                let did = u16::from_be_bytes([*high, *low]);
                self.dids.get(&did).map(|(data, session_only)| {
                    if *session_only && !self.extended {
                        vec![0x7F, 0x22, 0x7F]
                    } else {
                        let mut payload = vec![0x62, *high, *low];
                        payload.extend_from_slice(data);
                        payload
                    }
                })
            }
            [0x10, 0x03] => {
                self.extended = true;
                self.last_ms = now;
                Some(vec![0x50, 0x03, 0x00, 0x32, 0x01, 0xF4])
            }
            [0x10, 0x01] => {
                self.extended = false;
                Some(vec![0x50, 0x01])
            }
            [0x3E, 0x80] => None, // positive response suppressed; the S3 timer was refreshed above
            [0x3E, 0x00] => Some(vec![0x7E, 0x00]),
            [service, ..] => Some(vec![0x7F, *service, 0x11]),
            [] => None,
        };
        payload.map(|payload| isotp(&payload)).unwrap_or_default()
    }
}

fn dtc_payload(positive: u8, codes: &[[u8; 2]]) -> Vec<u8> {
    let mut payload = vec![positive];
    if codes.is_empty() {
        payload.push(0x00);
    }
    for code in codes {
        payload.extend_from_slice(code);
    }
    payload
}

fn isotp(payload: &[u8]) -> Vec<Vec<u8>> {
    if payload.len() <= 7 {
        let mut frame = vec![payload.len() as u8];
        frame.extend_from_slice(payload);
        return vec![frame];
    }
    let mut first = vec![
        0x10 | ((payload.len() >> 8) as u8 & 0x0F),
        payload.len() as u8,
    ];
    first.extend_from_slice(&payload[..6]);
    let mut frames = vec![first];
    for (index, chunk) in payload[6..].chunks(7).enumerate() {
        let mut frame = vec![0x20 | ((index + 1) & 0x0F) as u8];
        frame.extend_from_slice(chunk);
        frames.push(frame);
    }
    frames
}

fn parse_hex(text: &str) -> Option<Vec<u8>> {
    if text.is_empty()
        || !text.len().is_multiple_of(2)
        || !text.bytes().all(|byte| byte.is_ascii_hexdigit())
    {
        return None;
    }
    text.as_bytes()
        .chunks(2)
        .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).ok()?, 16).ok())
        .collect()
}

struct Sim {
    origin: Instant,
    now: u64,
    instant_responses: bool,
    traces: Vec<Trace>,
    ecus: Vec<VEcu>,
    scripts: Vec<(String, Option<String>, Behavior)>,
    hooks: Vec<(String, Arc<dyn Fn() + Send + Sync>)>,
    /// Bytes that arrived after their exchange ended, delivered in front of the next request's reply.
    stale: Vec<String>,
    /// Delivered to the next request of any kind (a reconnect leak) instead of the next diagnostic request.
    stale_any: bool,
    orphan: Vec<String>,
    link_up: bool,
    /// The platform buffers frames outside a request instead of prefixing them (see `buffer_unsolicited`).
    buffered: bool,
    // adapter state, reset by ATZ / a new connection
    echo: bool,
    headers: bool,
    spaces: bool,
    header: String,
    filter: Option<String>,
    searching: bool,
    /// Carly quirk (#215, #231): after any targeted `ATSH`, functional requests get `NO DATA` until `ATZ`.
    broken: bool,
}

impl Sim {
    fn new() -> Self {
        let mut sim = Self {
            origin: Instant::now(),
            now: 0,
            instant_responses: false,
            traces: Vec::new(),
            ecus: vec![VEcu::engine()],
            scripts: Vec::new(),
            hooks: Vec::new(),
            stale: Vec::new(),
            stale_any: false,
            orphan: Vec::new(),
            link_up: true,
            buffered: false,
            echo: true,
            headers: false,
            spaces: true,
            header: "7DF".into(),
            filter: None,
            searching: false,
            broken: false,
        };
        sim.reset_adapter();
        sim
    }

    fn reset_adapter(&mut self) {
        self.echo = true;
        self.headers = false;
        self.spaces = true;
        self.header = "7DF".into();
        self.filter = None;
        self.searching = false;
        self.broken = false;
    }

    fn handle(&mut self, command: &str, timeout_ms: u64) -> Result<String, String> {
        let started = self.now;
        let (result, elapsed) = self.resolve(command, timeout_ms);
        self.now = started + elapsed;
        self.traces.push(Trace {
            wire: command.to_owned(),
            started_ms: started,
            ended_ms: self.now,
            result: result.clone(),
        });
        result
    }

    fn take_script(&mut self, command: &str) -> Option<Behavior> {
        let header = self.header.clone();
        let index = self.scripts.iter().position(|(wire, wanted, _)| {
            wire == command && wanted.as_ref().is_none_or(|wanted| *wanted == header)
        })?;
        Some(self.scripts.remove(index).2)
    }

    fn resolve(&mut self, command: &str, timeout_ms: u64) -> (Result<String, String>, u64) {
        let shown = command.trim_end().to_owned();
        if !self.link_up {
            return (
                Err(format!("BLE link is down; request not sent: {shown}")),
                0,
            );
        }
        let diagnostic = !command.trim().to_ascii_uppercase().starts_with("AT");
        let mut prefix = Vec::new();
        if diagnostic || self.stale_any {
            prefix = std::mem::take(&mut self.stale);
            self.stale_any = false;
        }
        let (lines, prompt_at): (Vec<(u64, String)>, Option<u64>) = match self.take_script(command)
        {
            Some(Behavior::Reply(lines)) => {
                let delay = if self.instant_responses { 0 } else { 10 };
                let arrival = if self.instant_responses { 0 } else { 5 };
                (
                    lines.into_iter().map(|line| (arrival, line)).collect(),
                    Some(delay),
                )
            }
            Some(Behavior::Delayed(delay)) => {
                let (model, _) = self.model(command);
                (
                    model.into_iter().map(|line| (delay, line)).collect(),
                    Some(delay),
                )
            }
            Some(Behavior::Lines { lines, prompt_at }) => (lines, prompt_at),
            Some(Behavior::Disconnect) => {
                let (model, _) = self.model(command);
                self.orphan = model;
                self.link_up = false;
                return (
                    Err(format!(
                        "BLE link lost while waiting for the reply to {shown}"
                    )),
                    50,
                );
            }
            None => {
                let (model, latency) = self.model(command);
                let latency = if self.instant_responses { 0 } else { latency };
                (
                    model.into_iter().map(|line| (latency, line)).collect(),
                    Some(latency),
                )
            }
        };
        let (arrived, late): (Vec<_>, Vec<_>) = lines
            .into_iter()
            .partition(|(arrival, _)| *arrival <= timeout_ms);
        self.stale.extend(late.into_iter().map(|(_, line)| line));
        match prompt_at {
            Some(prompt) if prompt <= timeout_ms => {
                let mut text = prefix;
                text.extend(arrived.into_iter().map(|(_, line)| line));
                (Ok(format!("{}\r>", text.join("\r"))), prompt)
            }
            _ => (
                Err(format!(
                    "adapter reply timed out after {timeout_ms} ms waiting for the prompt: {shown}"
                )),
                timeout_ms,
            ),
        }
    }

    fn render(&self, responder: &str, frame: &[u8]) -> String {
        let separator = if self.spaces { " " } else { "" };
        let body = frame
            .iter()
            .map(|byte| format!("{byte:02X}"))
            .collect::<Vec<_>>()
            .join(separator);
        if self.headers {
            format!("{responder}{separator}{body}")
        } else {
            body
        }
    }

    /// The adapter's lines and latency for one command; applies its state effects.
    fn model(&mut self, command: &str) -> (Vec<String>, u64) {
        let upper = command.trim().to_ascii_uppercase();
        let mut lines = Vec::new();
        if self.echo {
            lines.push(command.trim_end().to_owned());
        }
        if upper.starts_with("AT") {
            let mut latency = 20;
            match upper.as_str() {
                "ATZ" => {
                    self.reset_adapter();
                    lines.push("ELM327 v1.5".into());
                    latency = 800;
                }
                "ATI" => lines.push("ELM327 v1.5".into()),
                "AT@1" => lines.push("CARLY-UNIVERSAL".into()),
                "ATE0" | "ATE1" | "ATL0" | "ATL1" | "ATS0" | "ATS1" | "ATH0" | "ATH1" | "ATSP0" => {
                    match upper.as_str() {
                        "ATE0" => self.echo = false,
                        "ATE1" => self.echo = true,
                        "ATS0" => self.spaces = false,
                        "ATS1" => self.spaces = true,
                        "ATH0" => self.headers = false,
                        "ATH1" => self.headers = true,
                        "ATSP0" => self.searching = true,
                        _ => {}
                    }
                    lines.push("OK".into());
                }
                "ATCRA" => {
                    self.filter = None;
                    lines.push("OK".into());
                }
                other => {
                    let argument = other.split_once(' ').map(|(_, argument)| argument.trim());
                    let valid = argument.filter(|value| {
                        value.len() == 3 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
                    });
                    match (other.split(' ').next(), valid) {
                        (Some("ATSH"), Some(value)) => {
                            self.header = value.to_owned();
                            if value != "7DF" {
                                self.broken = true;
                            }
                            lines.push("OK".into());
                        }
                        (Some("ATCRA"), Some(value)) => {
                            self.filter = Some(value.to_owned());
                            lines.push("OK".into());
                        }
                        _ => lines.push("?".into()),
                    }
                }
            }
            return (lines, latency);
        }
        let hex: String = upper.split_whitespace().collect();
        let Some(request) = parse_hex(&hex) else {
            lines.push("?".into());
            return (lines, 20);
        };
        let mut latency = 50;
        if self.searching {
            self.searching = false;
            lines.push("SEARCHING...".into());
            latency += 1_500;
        }
        let header = self.header.clone();
        let functional = header == "7DF";
        let now = self.now;
        let mut frames: Vec<(String, Vec<u8>)> = Vec::new();
        if !(functional && self.broken) {
            for ecu in self.ecus.iter_mut() {
                if functional || ecu.req == header {
                    for frame in ecu.respond(&request, now) {
                        frames.push((ecu.resp.clone(), frame));
                    }
                }
            }
        }
        if let Some(filter) = &self.filter {
            frames.retain(|(responder, _)| responder == filter);
        }
        if frames.is_empty() {
            lines.push("NO DATA".into());
            latency = 200;
        } else {
            latency += 30 * frames.len() as u64;
            for (responder, frame) in &frames {
                lines.push(self.render(responder, frame));
            }
        }
        (lines, latency)
    }
}

// ------------------------------------------------------------------------------------------------------
// scenarios
// ------------------------------------------------------------------------------------------------------

const KEY: &str = "air.charge_limit_overcharge";
const SESSION_KEY: &str = "air.intercooler_outlet_temperature";
const DID_READ: &str = "221356\r";
pub(super) const ATSH_ENGINE: &str = "ATSH 7E0\r";
pub(super) const ATCRA_ENGINE: &str = "ATCRA 7E8\r";
const GOOD: &str = "7E8 05 62 13 56 00 64";
const FULL_INIT: [&str; 9] = [
    "ATI\r", "AT@1\r", "ATZ\r", "ATE0\r", "ATL0\r", "ATS1\r", "ATH1\r", "ATSP0\r", "0100\r",
];
const REINIT: [&str; 7] = [
    "ATZ\r", "ATE0\r", "ATL0\r", "ATS1\r", "ATH1\r", "ATSP0\r", "0100\r",
];
const VIN_FF: &str = "7E8 10 14 49 02 01 57 56 57";
const VIN_CF1: &str = "7E8 21 5A 5A 5A 31 4B 5A 41";

/// Initialized, inventoried (real action) and ECU-discovered (real action) core.
pub(super) fn engaged() -> (MobileCore<VirtualAdapter>, TraceProbe) {
    let (mut core, probe) = fixture();
    inventory_and_discover(&mut core);
    (core, probe)
}

fn value_of(envelope: &Value) -> Option<f64> {
    if envelope["ok"] == true {
        envelope["data"]["value"].as_f64()
    } else {
        None
    }
}

fn assert_tx(probe: &TraceProbe, mark: usize, expected: &[&str], what: &str) {
    let wanted: Vec<String> = expected.iter().map(|wire| (*wire).to_owned()).collect();
    assert_eq!(probe.wires_since(mark), wanted, "exact TX: {what}");
}

fn assert_unavailable(read: &Value, what: &str) {
    assert_eq!(read["ok"], true, "{what}: {read}");
    assert_eq!(read["data"]["status"], "unavailable", "{what}: {read}");
    assert!(read["data"]["value"].is_null(), "{what}: {read}");
}

fn assert_serial(probe: &TraceProbe) {
    assert_eq!(probe.outstanding(), 0);
    assert!(probe.peak_outstanding() <= 1, "serial adapter requests");
}

fn raw_of(trace: &Trace) -> &str {
    match &trace.result {
        Ok(text) => text,
        Err(error) => error,
    }
}

/// Runs every adverse transport case once (called from the parent's single measured suite test).
pub(super) fn run_fault_cases() {
    req_046_2_second_request_is_refused_while_an_exchange_is_outstanding();
    req_046_5_model_state_changes_the_observed_response();
    req_046_5_session_state_is_modeled_per_ecu_through_the_production_path();
    req_046_6_busy_is_intermediate_and_never_retried();
    req_046_7_pending_needs_a_decisive_reply_before_the_virtual_deadline();
    req_046_8_out_of_range_is_decisive_and_not_pending();
    req_046_9_a_reply_for_another_operation_gives_no_value();
    req_046_10_a_duplicated_valid_reply_is_one_measurement();
    req_046_11_a_non_target_ecu_never_supplies_the_value();
    req_046_12_a_late_reply_never_satisfies_the_expired_or_a_later_request();
    req_046_13_only_a_complete_reply_is_attributed();
    req_046_14_malformed_frames_give_no_value_and_no_healthy_zero();
    req_046_15_a_missing_prompt_is_a_bounded_timeout_and_no_assumed_readiness();
    req_046_16_unconfirmed_routing_stops_without_an_assumed_target();
    req_046_17_a_failed_return_to_default_session_stops_all_diagnosis();
    req_046_18_disconnect_fails_the_request_and_reconnect_cannot_fulfill_it();
}

// REQ-040.12: the manual owner writes the same per-target observations and
// assumptions that the Smart owner will use.
#[test]
fn req_040_12_manual_activation_updates_the_target_register() {
    let (mut core, _probe) = engaged();
    let result = run(&mut core, "uds.enable", "");
    assert_eq!(result["uds"]["targets"][0]["target"], "7E0", "{result}");
    assert_eq!(result["uds"]["targets"][0]["responder"], "7E8", "{result}");
    assert_eq!(
        result["uds"]["targets"][0]["observed"], "extended",
        "{result}"
    );
    assert_eq!(
        result["uds"]["targets"][0]["assumed"], "extended",
        "{result}"
    );
}

// REQ-040.12: the shared register must not retain an extended assumption after
// the manual owner receives an attributed positive return to default.
#[test]
fn req_040_12_manual_close_updates_the_target_register() {
    let (mut core, _probe) = engaged();
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    let result = run(&mut core, "uds.disable", "");
    assert_eq!(
        result["uds"]["targets"][0]["observed"], "default",
        "{result}"
    );
    assert_eq!(
        result["uds"]["targets"][0]["assumed"], "default",
        "{result}"
    );
}

// REQ-040.6: a failed default-session return cannot leave an extended assumption.
#[test]
fn req_040_6_unconfirmed_close_preserves_observation_not_assumption() {
    let (mut core, probe) = engaged();
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    probe.script("1001\r", Some("7E0"), Behavior::reply(&["7E8 03 7F 10 22"]));
    let result = run(&mut core, "uds.disable", "");
    assert_eq!(
        result["uds"]["targets"][0]["observed"], "extended",
        "{result}"
    );
    assert_eq!(
        result["uds"]["targets"][0]["assumed"], "unconfirmed",
        "{result}"
    );
}

// REQ-040.6: suppressed tester-present maintains the target without creating
// a new ECU observation.
#[test]
fn req_040_6_suppressed_keepalive_renews_only_assumption() {
    let (mut core, _probe) = engaged();
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    let before = core.uds.targets[0].clone();
    let sent = before.maintained_at.unwrap() + Duration::from_secs(2);
    core.runtime
        .block_on(core.uds.tick(core.session.as_mut().unwrap(), sent));
    let after = &core.uds.targets[0];
    assert_eq!(after.observed_at, before.observed_at);
    assert_eq!(after.maintained_at, Some(sent));
}

// REQ-040.12: a successful manual DID read does not renew the shared entry's
// activation/maintenance timestamp.
#[test]
fn req_040_12_manual_read_does_not_renew_maintenance() {
    let (mut core, _probe) = engaged();
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    let before = core.uds.targets[0].maintained_at;
    assert!(value_of(&run(&mut core, "read", SESSION_KEY)).is_some());
    assert_eq!(core.uds.targets[0].maintained_at, before);
}

// The shared register exposes an unconfirmed assumption after the four-second
// horizon; the later scheduler will use it for re-verification.
#[test]
fn session_register_marks_an_overdue_assumption_unconfirmed() {
    let (mut core, _probe) = engaged();
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    core.uds
        .targets
        .find_mut("7E0", "7E8")
        .unwrap()
        .maintained_at = Some(Instant::now() - Duration::from_secs(5));
    let result = run(&mut core, "catalog", "");
    assert_eq!(
        result["uds"]["targets"][0]["observed"], "extended",
        "{result}"
    );
    assert_eq!(
        result["uds"]["targets"][0]["assumed"], "unconfirmed",
        "{result}"
    );
}

// REQ-040.6: an unanswered activation is not evidence that the target stayed
// in default; a failed cleanup leaves its assumption unconfirmed.
#[test]
fn req_040_6_unanswered_activation_has_no_observation() {
    let (mut core, probe) = engaged();
    probe.script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    probe.script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let result = run(&mut core, "uds.enable", "");
    assert_eq!(result["uds"]["targets"][0]["observed"], "never", "{result}");
    assert_eq!(
        result["uds"]["targets"][0]["assumed"], "unconfirmed",
        "{result}"
    );
}

// REQ-040.6: only an attributed final refusal establishes the refusal code.
#[test]
fn req_040_6_final_activation_refusal_is_observed() {
    let (mut core, probe) = engaged();
    probe.script("1003\r", Some("7E0"), Behavior::reply(&["7E8 03 7F 10 22"]));
    let result = run(&mut core, "uds.enable", "");
    assert_eq!(
        result["uds"]["targets"][0]["observed"], "refused",
        "{result}"
    );
    assert_eq!(result["uds"]["targets"][0]["nrc"], 0x22, "{result}");
    assert_eq!(
        result["uds"]["targets"][0]["assumed"], "default",
        "{result}"
    );
}

fn smart_reg(
    core: &mut MobileCore<VirtualAdapter>,
    command: crate::elm::UdsSessionCommand,
) -> Result<crate::elm::ReadEvidence, crate::elm::SessionCommandError> {
    let (target, responder) = core.engine_target().unwrap();
    let now = core.session.as_ref().unwrap().clock_now();
    core.runtime.block_on(core.uds.smart_command(
        core.session.as_mut().unwrap(),
        command,
        &target,
        &responder,
        now,
    ))
}

// REQ-040.4, REQ-040.6: a foreign frame alongside a positive response must
// not establish the observation or cause a cleanup request on an unsafe link.
#[test]
fn req_040_4_foreign_activation_response_stops_without_cleanup() {
    let (mut core, probe) = engaged();
    probe.script(
        "1003\r",
        Some("7E0"),
        Behavior::reply(&["7E8 06 50 03 00 32 01 F4", "7E9 02 50 03"]),
    );
    let mark = probe.len();
    let error = smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter).unwrap_err();
    assert!(error.shared_uncertain);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    assert_eq!(core.uds.targets[0].observed, Observed::Never);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
    assert_eq!(
        probe.wires_since(mark),
        [ATSH_ENGINE, ATCRA_ENGINE, "1003\r"]
    );
}

// REQ-040.4: a valid final response cannot hide a truncated foreign frame.
#[test]
fn req_040_4_truncated_activation_response_stops_without_cleanup() {
    let (mut core, probe) = engaged();
    probe.script(
        "1003\r",
        Some("7E0"),
        Behavior::reply(&["7E8 06 50 03 00 32 01 F4", "7E9 10 0A 62 12"]),
    );
    let mark = probe.len();
    let error = smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter).unwrap_err();
    assert!(error.shared_uncertain);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    assert_eq!(core.uds.targets[0].observed, Observed::Never);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
    assert_eq!(
        probe.wires_since(mark),
        [ATSH_ENGINE, ATCRA_ENGINE, "1003\r"]
    );
}

// REQ-040.4, REQ-040.6: uncertain target setup is a shared-state stop, not an
// invitation to send cleanup traffic using an unverified header.
#[test]
fn req_040_4_unclean_session_setup_stops_without_cleanup() {
    let (mut core, probe) = engaged();
    probe.script(ATSH_ENGINE, None, Behavior::reply(&["OK", "unexpected"]));
    let mark = probe.len();
    let error = smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter).unwrap_err();
    assert!(error.shared_uncertain);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    assert_eq!(core.uds.targets[0].observed, Observed::Never);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
    assert_eq!(probe.wires_since(mark), [ATSH_ENGINE]);
}

// REQ-040.4, REQ-040.6: NO DATA is not a clean suppressed reply when another
// adapter error accompanies it.
#[test]
fn req_040_6_unclean_suppressed_reply_stops_without_cleanup() {
    let (mut core, probe) = engaged();
    smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter).unwrap();
    probe.script(
        "3E80\r",
        Some("7E0"),
        Behavior::reply(&["NO DATA", "ERROR"]),
    );
    let mark = probe.len();
    let error = smart_reg(&mut core, crate::elm::UdsSessionCommand::TesterPresent).unwrap_err();
    assert!(error.shared_uncertain);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    assert_eq!(core.uds.targets[0].observed, Observed::Extended);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
    assert_eq!(probe.wires_since(mark), ["3E80\r"]);
}

// REQ-040.4: a Smart-owned activation attributes a single positive final
// response after response-pending; this must not change the manual policy.
#[test]
fn req_040_4_smart_pending_then_positive_is_attributed() {
    let (mut core, probe) = engaged();
    probe.script(
        "1003\r",
        Some("7E0"),
        Behavior::reply(&["7E8 03 7F 10 78", "7E8 06 50 03 00 32 01 F4"]),
    );
    let (target, responder) = core.engine_target().unwrap();
    let result = core
        .runtime
        .block_on(core.session.as_mut().unwrap().uds_session_command_for(
            crate::elm::UdsSessionCommand::Enter,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ));
    assert!(result.is_ok(), "{result:?}");
}

// REQ-040.4: a Smart-owned silent exchange immediately re-establishes the
// same target's header and response filter before any subsequent request.
#[test]
fn req_040_4_smart_silent_keepalive_resynchronises() {
    let (mut core, probe) = engaged();
    let (target, responder) = core.engine_target().unwrap();
    let session = core.session.as_mut().unwrap();
    core.runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::Enter,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .unwrap();
    let mark = probe.len();
    core.runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::TesterPresent,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .unwrap();
    assert_eq!(
        probe.wires_since(mark),
        ["3E80\r", ATSH_ENGINE, ATCRA_ENGINE]
    );
}

// REQ-040.4: a silent Smart request is not repeated inside its late window.
#[test]
fn req_040_4_smart_silent_request_is_not_immediately_repeated() {
    let (mut core, probe) = engaged();
    let (target, responder) = core.engine_target().unwrap();
    let session = core.session.as_mut().unwrap();
    core.runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::Enter,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .unwrap();
    core.runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::TesterPresent,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .unwrap();
    let mark = probe.len();
    let result = core.runtime.block_on(session.uds_session_command_for(
        crate::elm::UdsSessionCommand::TesterPresent,
        &target,
        &responder,
        crate::elm::UdsSessionOwner::Smart,
        Instant::now(),
    ));
    assert!(result.is_err());
    assert_eq!(probe.len(), mark);
}

fn smart(
    core: &mut MobileCore<VirtualAdapter>,
    command: crate::elm::UdsSessionCommand,
) -> Result<crate::elm::ReadEvidence, crate::elm::SessionCommandError> {
    let (target, responder) = core.engine_target().unwrap();
    core.runtime
        .block_on(core.session.as_mut().unwrap().uds_session_command_for(
            command,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
}

fn smart_read_definition(
    core: &MobileCore<VirtualAdapter>,
) -> crate::knowledge_db::KnowledgeDefinition {
    core.knowledge
        .as_ref()
        .unwrap()
        .learning_candidates()
        .unwrap()
        .into_iter()
        .find(|candidate| candidate.definition.semantic() == "air.intercooler_outlet_temperature")
        .unwrap()
        .definition
}

fn smart_read(
    core: &mut MobileCore<VirtualAdapter>,
    definition: &crate::knowledge_db::KnowledgeDefinition,
) -> Result<crate::elm::ReadEvidence, crate::elm::ReadEvidenceError> {
    let (target, responder) = core.engine_target().unwrap();
    core.runtime.block_on(core.uds.smart_read(
        core.session.as_mut().unwrap(),
        definition,
        &target,
        &responder,
        Instant::now(),
    ))
}

// REQ-040.4: pending is intermediate; exactly one correctly echoed final answer is accepted.
#[test]
fn req_040_4_smart_did_pending_then_final_is_attributed() {
    let (mut core, probe) = engaged();
    let definition = smart_read_definition(&core);
    let did = definition.operation().did();
    let command = format!("22{did:04X}\r");
    let final_frame = format!("7E8 04 62 {:02X} {:02X} 00", did >> 8, did & 0xFF);
    probe.script(
        &command,
        Some("7E0"),
        Behavior::reply(&["7E8 03 7F 22 78", &final_frame]),
    );
    let result = smart_read(&mut core, &definition).unwrap();
    assert_eq!(result.payload, [0x62, (did >> 8) as u8, did as u8, 0]);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_ok());
}

// REQ-040.4, REQ-040.6: foreign, truncated and multiple final frames stop all further traffic.
#[test]
fn req_040_6_smart_did_unassociated_or_extra_response_stops() {
    for extra in ["7E9 03 7F 22 31", "7E8 10 0A 62 12", "7E8 03 7F 22 31"] {
        let (mut core, probe) = engaged();
        let definition = smart_read_definition(&core);
        let did = definition.operation().did();
        let command = format!("22{did:04X}\r");
        let final_frame = format!("7E8 04 62 {:02X} {:02X} 00", did >> 8, did & 0xFF);
        probe.script(
            &command,
            Some("7E0"),
            Behavior::reply(&[&final_frame, extra]),
        );
        assert!(smart_read(&mut core, &definition).is_err(), "{extra}");
        assert!(
            core.session.as_ref().unwrap().ensure_safe().is_err(),
            "{extra}"
        );
        let mark = probe.len();
        assert!(smart_read(&mut core, &definition).is_err());
        assert!(probe.wires_since(mark).is_empty());
    }
}

// REQ-040.4: a silent DID resynchronises before a late answer is discarded.
#[test]
fn req_040_4_smart_silent_did_resynchronises_and_discards_late_answer() {
    let (mut core, probe) = engaged();
    probe.buffer_unsolicited();
    let definition = smart_read_definition(&core);
    let did = definition.operation().did();
    let command = format!("22{did:04X}\r");
    probe.script(&command, Some("7E0"), Behavior::reply(&["NO DATA"]));
    let mark = probe.len();
    assert!(smart_read(&mut core, &definition).is_err());
    assert_eq!(
        probe.wires_since(mark),
        [
            ATSH_ENGINE,
            ATCRA_ENGINE,
            &command,
            ATSH_ENGINE,
            ATCRA_ENGINE
        ]
    );
    let late = format!("7E8 04 62 {:02X} {:02X} 00", did >> 8, did & 0xFF);
    probe.arrive(&[&late]);
    assert!(smart(&mut core, crate::elm::UdsSessionCommand::Leave).is_ok());
    assert!(core.session.as_ref().unwrap().ensure_safe().is_ok());
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
    let mark = probe.len();
    assert!(smart_read(&mut core, &definition).is_err());
    assert!(
        probe.wires_since(mark).is_empty(),
        "same DID not repeated in the late window"
    );
}

// REQ-040.4: a delayed reply and resynchronisation cannot consume the late-answer window.
#[test]
fn req_040_4_repeat_window_begins_after_delayed_completion() {
    use crate::elm::UdsSessionCommand::Enter;
    let (mut core, probe) = engaged();
    probe.buffer_unsolicited();
    probe.script("ATSH 7E0\r", None, Behavior::Delayed(0));
    probe.script("ATSH 7E0\r", None, Behavior::Delayed(250));
    probe.script(
        "1003\r",
        Some("7E0"),
        Behavior::timed(&[(100, "NO DATA")], Some(100)),
    );
    let (target, responder) = core.engine_target().unwrap();
    let start = probe.clock_now();
    let first = core.runtime.block_on(core.uds.smart_command(
        core.session.as_mut().unwrap(),
        Enter,
        &target,
        &responder,
        start,
    ));
    assert!(first.is_err());
    let completed = probe.now_ms();
    probe.arrive(&["7E8 06 50 03 00 32 01 F4"]);
    assert!(smart(&mut core, crate::elm::UdsSessionCommand::Leave).is_ok());
    assert!(core.session.as_ref().unwrap().ensure_safe().is_ok());
    probe.advance_ms(completed + 1_999 - probe.now_ms());
    let mark = probe.len();
    let repeat = core.runtime.block_on(core.uds.smart_command(
        core.session.as_mut().unwrap(),
        Enter,
        &target,
        &responder,
        probe.clock_now(),
    ));
    assert!(repeat.is_err(), "premature repeat was accepted");
    assert!(
        probe.wires_since(mark).is_empty(),
        "premature repeat was sent"
    );
    probe.advance_ms(1);
    let repeat = core.runtime.block_on(core.uds.smart_command(
        core.session.as_mut().unwrap(),
        Enter,
        &target,
        &responder,
        probe.clock_now(),
    ));
    assert!(repeat.is_ok(), "{repeat:?}");
    let trace = probe.transactions_since(mark);
    assert_eq!(
        trace
            .iter()
            .map(|event| event.wire.as_str())
            .collect::<Vec<_>>(),
        ["1003\r"]
    );
    assert_eq!(trace[0].started_ms, completed + 2_000);
}

// REQ-040.12: the manual and the Smart owner never hold sessions at the same time.
#[test]
fn req_040_12_smart_cannot_claim_while_the_manual_session_is_active() {
    let (mut core, probe) = engaged();
    assert_eq!(run(&mut core, "uds.enable", "")["data"]["active"], true);
    let mark = probe.len();
    let error = smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter).unwrap_err();
    assert!(!error.shared_uncertain);
    assert!(probe.wires_since(mark).is_empty());
    assert_eq!(
        core.uds.targets[0].owner,
        crate::mobile::register::Owner::Manual
    );
}

// REQ-040.6: stop-all is a typed signal in the action envelope (not error text), so the platform closes the link
// and reconnects with full initialisation. A clean envelope does not carry it.
#[test]
fn req_040_6_the_envelope_carries_a_typed_transport_uncertain_signal() {
    let (mut core, probe) = engaged();
    let clean = run(&mut core, "catalog", "");
    assert!(clean.get("transport_uncertain").is_none(), "{clean}");
    probe.buffer_unsolicited();
    probe.arrive(&["7E9 03 7F 10 11"]);
    let mark = probe.len();
    let stopped = run(&mut core, "read", "engine.rpm");
    assert_eq!(stopped["ok"], false, "{stopped}");
    assert_eq!(stopped["transport_uncertain"], true, "{stopped}");
    assert!(probe.wires_since(mark).is_empty());
}

// REQ-040.6: a confirmed Smart close (positive 50 01) records the default session for that target.
#[test]
fn req_040_6_smart_close_records_the_default_session() {
    use crate::elm::UdsSessionCommand::{Enter, Leave};
    let (mut core, _probe) = engaged();
    smart_reg(&mut core, Enter).unwrap();
    assert_eq!(core.uds.targets[0].assumed, Assumed::Extended);
    smart_reg(&mut core, Leave).unwrap();
    assert_eq!(core.uds.targets[0].observed, Observed::Default);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Default);
}

// REQ-040.6: reconnect is a new core on a new connection; it clears the stop-all latch and sends again after
// full initialisation.
#[test]
fn req_040_6_a_new_connection_clears_the_stop_and_initialises_fully() {
    let (mut core, probe) = engaged();
    probe.script(ATSH_ENGINE, None, Behavior::reply(&["OK", "unexpected"]));
    assert!(
        smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter)
            .unwrap_err()
            .shared_uncertain
    );
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    drop(core);
    probe.reconnect(false);
    let mut fresh = MobileCore::new(VirtualAdapter {
        sim: probe.sim.clone(),
        gauge: probe.gauge.clone(),
    })
    .unwrap();
    let mark = probe.len();
    establish(&mut fresh);
    assert_eq!(probe.wires_since(mark)[..FULL_INIT.len()], FULL_INIT);
    assert!(fresh.session.as_ref().unwrap().ensure_safe().is_ok());
    let mark = probe.len();
    smart_reg(&mut fresh, crate::elm::UdsSessionCommand::Enter).unwrap();
    assert!(probe.wires_since(mark).contains(&"1003\r".to_owned()));
}

fn late_link() -> (PlatformExchange<VirtualAdapter>, TraceProbe) {
    let (adapter, probe) = adapter_only();
    probe.buffer_unsolicited();
    (PlatformExchange::new(adapter), probe)
}

fn send(link: &mut PlatformExchange<VirtualAdapter>, command: &str) -> Result<String, String> {
    tokio::runtime::Builder::new_current_thread()
        .build()
        .unwrap()
        .block_on(link.exchange(command, Duration::from_secs(1)))
        .map_err(String::from)
}

// REQ-040.4: the late answer of an unanswered Smart request, delivered by the platform before the next send, is
// discarded once and the next command is still sent.
#[test]
fn req_040_4_late_answer_is_discarded_before_the_next_send() {
    let (mut core, probe) = engaged();
    probe.buffer_unsolicited();
    probe.script("1003\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    let unanswered = smart(&mut core, crate::elm::UdsSessionCommand::Enter);
    assert!(unanswered.is_err(), "{unanswered:?}");
    probe.arrive(&["7E8 06 50 03 00 32 01 F4"]);
    let mark = probe.len();
    smart(&mut core, crate::elm::UdsSessionCommand::TesterPresent).unwrap();
    assert_eq!(probe.wires_since(mark)[0], "3E80\r");
    assert!(core.session.as_ref().unwrap().ensure_safe().is_ok());
}

// REQ-040.6: a frame that matches no unanswered request stops all traffic before anything is sent, until a new
// connection.
#[test]
fn req_040_6_unattributed_frame_stops_before_the_next_send() {
    let (mut core, probe) = engaged();
    probe.buffer_unsolicited();
    probe.arrive(&["7E9 03 7F 10 11"]);
    let mark = probe.len();
    let stopped = smart(&mut core, crate::elm::UdsSessionCommand::TesterPresent);
    assert!(stopped.is_err(), "{stopped:?}");
    let read = smart(&mut core, crate::elm::UdsSessionCommand::Leave);
    assert!(read.is_err(), "{read:?}");
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    assert!(probe.wires_since(mark).is_empty());
}

// REQ-040.4: response pending keeps the request expected, so pending and final answer are both discarded.
#[test]
fn req_040_4_late_pending_and_final_answer_are_discarded() {
    let (mut link, probe) = late_link();
    link.expect_late_answer("7E8", 0x10, &[0x50, 0x03]);
    probe.arrive(&["7E8 03 7F 10 78", "7E8 06 50 03 00 32 01 F4"]);
    assert!(send(&mut link, "ATI\r").is_ok());
    assert_eq!(probe.len(), 1);
    assert!(!link.transport_uncertain());
}

// REQ-040.4, REQ-040.6: an answer is attributed only to exactly one unanswered request; two candidates, a second
// answer for one request, or a truncated frame stop without sending.
#[test]
fn req_040_6_ambiguous_repeated_or_truncated_late_frames_stop() {
    for (expected, frames) in [
        (2, &["7E8 06 50 03 00 32 01 F4"][..]),
        (1, &["7E8 06 50 03 00 32 01 F4", "7E8 02 50 03"][..]),
        (1, &["7E8 10 14 50 03"][..]),
        (0, &["7E8 06 50 03 00 32 01 F4"][..]),
    ] {
        let (mut link, probe) = late_link();
        for _ in 0..expected {
            link.expect_late_answer("7E8", 0x10, &[0x50, 0x03]);
        }
        probe.arrive(frames);
        assert!(send(&mut link, "ATI\r").is_err(), "{frames:?}");
        assert!(link.transport_uncertain(), "{frames:?}");
        assert!(send(&mut link, "ATI\r").is_err(), "{frames:?}");
        assert_eq!(probe.len(), 0, "{frames:?}");
    }
}

// REQ-040.4: a late frame is attributed by responder and the exact echo. A wrong DID echo, or a `50 01` after an
// unanswered `10 03`, is unattributable and stops all traffic; two unanswered DIDs stay distinct.
#[test]
fn req_040_4_late_frames_need_the_exact_echo() {
    for (expected, frames) in [
        (&[0x62, 0x13, 0x56][..], &["7E8 05 62 13 57 00 64"][..]),
        (&[0x50, 0x03][..], &["7E8 02 50 01"][..]),
        (&[0x50, 0x03][..], &["7E9 02 50 03"][..]),
        (&[][..], &["7E8 02 7E 00"][..]),
    ] {
        let (mut link, probe) = late_link();
        let sid = if expected.is_empty() {
            0x3E
        } else {
            expected[0] - 0x40
        };
        link.expect_late_answer("7E8", sid, expected);
        probe.arrive(frames);
        assert!(send(&mut link, "ATI\r").is_err(), "{frames:?}");
        assert!(link.transport_uncertain(), "{frames:?}");
        assert_eq!(probe.len(), 0, "{frames:?}");
    }
    let (mut link, probe) = late_link();
    link.expect_late_answer("7E8", 0x22, &[0x62, 0x13, 0x56]);
    link.expect_late_answer("7E8", 0x22, &[0x62, 0x16, 0x28]);
    probe.arrive(&["7E8 05 62 13 56 00 64"]);
    assert!(send(&mut link, "ATI\r").is_ok());
    assert!(!link.transport_uncertain());
    probe.arrive(&["7E8 05 62 16 28 0B 54"]);
    assert!(send(&mut link, "ATI\r").is_ok());
    assert!(!link.transport_uncertain());
}

// REQ-040.4: the transport's late-frame deadline is the completion instant plus the shared window, the same
// deadline the scheduler suppresses repeats until; two distinguishable requests keep their own deadlines.
#[test]
fn req_040_4_late_deadline_is_completion_plus_two_seconds_per_request() {
    assert_eq!(LATE_ANSWER_WINDOW, Duration::from_secs(2));
    let (mut link, probe) = late_link();
    probe.advance_ms(300);
    let first = link.expect_late_answer("7E8", 0x10, &[0x50, 0x03]);
    probe.advance_ms(700);
    let second = link.expect_late_answer("7E8", 0x22, &[0x62, 0x13, 0x56]);
    assert_eq!(second - first, Duration::from_millis(700));
    // 1 999 ms after the first completion: its frame is still attributed; the second request stays expected.
    probe.advance_ms(1_299);
    probe.arrive(&["7E8 06 50 03 00 32 01 F4"]);
    assert!(send(&mut link, "ATI\r").is_ok());
    assert!(!link.transport_uncertain());
    // The second request's frame is still inside its own window one millisecond after the first one ended.
    probe.advance_ms(2);
    probe.arrive(&["7E8 05 62 13 56 00 64"]);
    assert!(send(&mut link, "ATI\r").is_ok());
    assert!(!link.transport_uncertain());
    // Exactly completion + 2 s: the window is over and a frame is no longer attributable.
    let (mut link, probe) = late_link();
    probe.advance_ms(300);
    link.expect_late_answer("7E8", 0x10, &[0x50, 0x03]);
    probe.advance_ms(2_000);
    probe.arrive(&["7E8 06 50 03 00 32 01 F4"]);
    assert!(send(&mut link, "ATI\r").is_err());
    assert!(link.transport_uncertain());
}

// REQ-040.4, REQ-040.6: an unclean resynchronisation makes shared state
// uncertain and prevents a following vehicle command.
#[test]
fn req_040_4_smart_unclean_resynchronisation_is_uncertain() {
    let (mut core, probe) = engaged();
    let (target, responder) = core.engine_target().unwrap();
    let session = core.session.as_mut().unwrap();
    core.runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::Enter,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .unwrap();
    probe.script(
        ATSH_ENGINE,
        Some("7E0"),
        Behavior::reply(&["OK", "unexpected"]),
    );
    let mark = probe.len();
    let result = core
        .runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::TesterPresent,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .unwrap_err();
    assert!(result.shared_uncertain);
    assert_eq!(probe.wires_since(mark), ["3E80\r", ATSH_ENGINE]);
    let mark = probe.len();
    assert!(core
        .runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::Leave,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .is_err());
    assert_eq!(probe.len(), mark);
}

// REQ-040.6: an unclean initial Smart header setup latches the stop before any
// later command, even when the caller tries another target operation.
#[test]
fn req_040_6_smart_unclean_initial_setup_latches_stop() {
    let (mut core, probe) = engaged();
    let (target, responder) = core.engine_target().unwrap();
    probe.script(ATSH_ENGINE, None, Behavior::reply(&["OK", "unexpected"]));
    let session = core.session.as_mut().unwrap();
    assert!(
        core.runtime
            .block_on(session.uds_session_command_for(
                crate::elm::UdsSessionCommand::Enter,
                &target,
                &responder,
                crate::elm::UdsSessionOwner::Smart,
                Instant::now(),
            ))
            .unwrap_err()
            .shared_uncertain
    );
    let mark = probe.len();
    assert!(core
        .runtime
        .block_on(session.uds_session_command_for(
            crate::elm::UdsSessionCommand::Leave,
            &target,
            &responder,
            crate::elm::UdsSessionOwner::Smart,
            Instant::now(),
        ))
        .is_err());
    assert_eq!(probe.len(), mark);
    let read = crate::elm::TargetedReadRequest::new(
        crate::prepare_read("engine.rpm").unwrap(),
        target.clone(),
        responder.clone(),
    )
    .unwrap();
    assert!(core
        .runtime
        .block_on(session.read_targeted_with_evidence(&read))
        .is_err());
    assert_eq!(probe.len(), mark);
    assert!(core
        .runtime
        .block_on(session.restore_functional_addressing())
        .is_err());
    assert!(core.runtime.block_on(session.read_stored_dtcs()).is_err());
    assert_eq!(probe.len(), mark);
}

// REQ-040.6: a positive answer to suppress-positive-response tester-present
// is not the adapter's required NO DATA evidence.
#[test]
fn req_040_6_unsuppressed_keepalive_stops_without_cleanup() {
    let (mut core, probe) = engaged();
    smart_reg(&mut core, crate::elm::UdsSessionCommand::Enter).unwrap();
    probe.script("3E80\r", Some("7E0"), Behavior::reply(&["7E8 02 7E 00"]));
    let mark = probe.len();
    let error = smart_reg(&mut core, crate::elm::UdsSessionCommand::TesterPresent).unwrap_err();
    assert!(error.shared_uncertain);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_err());
    assert_eq!(core.uds.targets[0].observed, Observed::Extended);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
    assert_eq!(probe.wires_since(mark), ["3E80\r"]);
}

fn smart_second(
    core: &mut MobileCore<VirtualAdapter>,
    command: crate::elm::UdsSessionCommand,
) -> Result<crate::elm::ReadEvidence, crate::elm::SessionCommandError> {
    let target = RequestTarget::concrete(
        ProtocolContext::new(Protocol::Obd2, AddressingContext::Physical),
        RequestAddress::new("elm-header", "7E1"),
    );
    let responder = crate::elm::ResponderIdentity::ElmHeader("7E9".into());
    let now = core.session.as_ref().unwrap().clock_now();
    core.runtime.block_on(core.uds.smart_command(
        core.session.as_mut().unwrap(),
        command,
        &target,
        &responder,
        now,
    ))
}

// REQ-040.3, REQ-040.6, REQ-040.12: each validated target has its own register entry. A target-local failure
// isolates only that ECU; the other keeps its state and maintenance.
#[test]
fn req_040_6_isolating_one_target_leaves_the_other_maintained() {
    use crate::elm::UdsSessionCommand::{Enter, Leave, TesterPresent};
    let (mut core, probe) = engaged();
    probe.add_ecu("7E1", "7E9");
    smart_reg(&mut core, Enter).unwrap();
    smart_second(&mut core, Enter).unwrap();
    assert_eq!(core.uds.targets.len(), 2);
    // Two unanswered closes (the same request is not repeated inside its 2 s window).
    probe.script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    probe.script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    assert!(smart_reg(&mut core, Leave).is_err());
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
    probe.advance_ms(2_000);
    assert!(smart_reg(&mut core, Leave).is_err());
    assert_eq!(core.uds.targets[0].isolation, Isolation::ReturnUnconfirmed);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
    assert_eq!(core.uds.targets[1].isolation, Isolation::Open);
    assert_eq!(core.uds.targets[1].assumed, Assumed::Extended);
    let mark = probe.len();
    assert!(
        smart_reg(&mut core, Enter).is_err(),
        "no further activation"
    );
    assert!(probe.wires_since(mark).is_empty());
    smart_second(&mut core, TesterPresent).unwrap();
    assert_eq!(core.uds.targets[1].assumed, Assumed::Extended);
    assert!(core.session.as_ref().unwrap().ensure_safe().is_ok());
    // Only a confirmed 50 01 clears the isolation (a close is still allowed; the late window passes first).
    probe.advance_ms(2_000);
    smart_reg(&mut core, Leave).unwrap();
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
    assert_eq!(core.uds.targets[0].observed, Observed::Default);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Default);
}

// REQ-040.6, REQ-040.4: an unconfirmed close is attempted at most twice, then the target is isolated; one
// failed attempt does not isolate.
#[test]
fn req_040_6_one_unconfirmed_close_is_not_isolation() {
    use crate::elm::UdsSessionCommand::{Enter, Leave};
    let (mut core, probe) = engaged();
    smart_reg(&mut core, Enter).unwrap();
    probe.script("1001\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    assert!(smart_reg(&mut core, Leave).is_err());
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
    assert_eq!(core.uds.targets[0].assumed, Assumed::Unconfirmed);
}

// REQ-040.6: a final activation refusal is observed, never isolation; a manual refusal does not block Smart.
#[test]
fn req_040_6_refusal_does_not_isolate_and_does_not_block_smart() {
    use crate::elm::UdsSessionCommand::Enter;
    let (mut core, probe) = engaged();
    probe.script("1003\r", Some("7E0"), Behavior::reply(&["7E8 03 7F 10 22"]));
    let manual = run(&mut core, "uds.enable", "");
    assert_eq!(manual["data"]["active"], false, "{manual}");
    assert_eq!(core.uds.targets[0].observed, Observed::Refused(0x22));
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
    smart_reg(&mut core, Enter).unwrap();
    assert_eq!(
        core.uds.targets[0].owner,
        crate::mobile::register::Owner::Smart
    );
    assert_eq!(core.uds.targets[0].assumed, Assumed::Extended);
    // And a Smart refusal does not isolate either.
    let (mut other, probe) = engaged();
    probe.script("1003\r", Some("7E0"), Behavior::reply(&["7E8 03 7F 10 22"]));
    assert!(smart_reg(&mut other, Enter).is_err());
    assert_eq!(other.uds.targets[0].observed, Observed::Refused(0x22));
    assert_eq!(other.uds.targets[0].isolation, Isolation::Open);
}

// REQ-040.4: a silent keepalive is local to the request: no isolation, and no repeat within the 2 s window.
#[test]
fn req_040_4_silent_keepalive_never_isolates() {
    use crate::elm::UdsSessionCommand::{Enter, TesterPresent};
    let (mut core, probe) = engaged();
    smart_reg(&mut core, Enter).unwrap();
    probe.script("3E80\r", Some("7E0"), Behavior::reply(&["NO DATA"]));
    smart_reg(&mut core, TesterPresent).unwrap();
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
    let mark = probe.len();
    assert!(smart_reg(&mut core, TesterPresent).is_err());
    assert!(probe.wires_since(mark).is_empty());
    assert_eq!(core.uds.targets[0].isolation, Isolation::Open);
}

// REQ-040.6: shared uncertainty marks every entry unconfirmed and stops all traffic.
#[test]
fn req_040_6_shared_uncertainty_affects_every_target() {
    use crate::elm::UdsSessionCommand::{Enter, TesterPresent};
    let (mut core, probe) = engaged();
    probe.add_ecu("7E1", "7E9");
    smart_reg(&mut core, Enter).unwrap();
    smart_second(&mut core, Enter).unwrap();
    probe.script("3E80\r", Some("7E1"), Behavior::reply(&["7E9 02 7E 00"]));
    let error = smart_second(&mut core, TesterPresent).unwrap_err();
    assert!(error.shared_uncertain);
    for entry in core.uds.targets.iter() {
        assert_eq!(entry.assumed, Assumed::Unconfirmed, "{entry:?}");
        assert_eq!(entry.observed, Observed::Extended, "{entry:?}");
    }
    let mark = probe.len();
    assert!(smart_reg(&mut core, TesterPresent).is_err());
    assert!(probe.wires_since(mark).is_empty());
}

// REQ-040.4: a setup acknowledgement containing an extra line is not a clean
// acknowledgement, even when it also contains OK.
#[test]
fn req_040_4_unclean_target_setup_never_sends_the_read() {
    let (mut core, probe) = engaged();
    probe.script(ATSH_ENGINE, None, Behavior::reply(&["OK", "unexpected"]));
    let mark = probe.len();

    let result = run(&mut core, "read", KEY);

    assert!(value_of(&result).is_none(), "{result}");
    assert_eq!(probe.wires_since(mark), [ATSH_ENGINE]);
}

// REQ-046.2: a second request while one exchange is outstanding is refused with a typed busy result, sends
// nothing, and the adapter probe observes at most one outstanding request. This proves the Rust owner lock
// (`execute_nonblocking`), not the Kotlin GATT framing.
fn req_046_2_second_request_is_refused_while_an_exchange_is_outstanding() {
    let (core, probe) = engaged();
    let core = Arc::new(Mutex::new(core));
    let refusal: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
    let (hook_core, hook_slot) = (core.clone(), refusal.clone());
    probe.on_command(DID_READ, move || {
        let answer = execute_nonblocking(&hook_core, "assistant.tool", r#"{"tool":"signal_list"}"#);
        *hook_slot.lock().unwrap() = Some(answer);
    });
    let mark = probe.len();
    let read: Value = serde_json::from_str(&execute_nonblocking(&core, "read", KEY)).unwrap();
    assert_eq!(value_of(&read), Some(1.0), "{read}");
    let busy: Value =
        serde_json::from_str(refusal.lock().unwrap().as_ref().expect("hook ran")).unwrap();
    assert_eq!(busy["data"]["outcome"], "busy", "{busy}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.2",
    );
    assert_eq!(probe.peak_outstanding(), 1);
    assert_serial(&probe);
}

// REQ-046.5: the observed reply depends on adapter flags, reset, protocol search, routing header, response filter,
// multi-frame replies and per-ECU session state; the same wire gets different replies in different states.
fn req_046_5_model_state_changes_the_observed_response() {
    let (mut adapter, _probe) = adapter_only();
    let timeout = Duration::from_secs(3);
    let mut send = |wire: &str| -> String { adapter.exchange(wire, timeout).unwrap() };

    // power-on state: echo on
    assert_eq!(send("ATI\r"), "ATI\rELM327 v1.5\r>");
    assert_eq!(send("ATE0\r"), "ATE0\rOK\r>");
    assert_eq!(send("ATI\r"), "ELM327 v1.5\r>");
    for wire in ["ATL0\r", "ATS1\r", "ATH1\r", "ATSP0\r"] {
        assert_eq!(send(wire), "OK\r>");
    }
    // protocol search happens once, on the first request after ATSP0
    assert_eq!(send("0100\r"), "SEARCHING...\r7E8 06 41 00 00 11 00 00\r>");
    assert_eq!(send("0100\r"), "7E8 06 41 00 00 11 00 00\r>");
    // header flag
    assert_eq!(send("010C\r"), "7E8 04 41 0C 1A F8\r>");
    assert_eq!(send("ATH0\r"), "OK\r>");
    assert_eq!(send("010C\r"), "04 41 0C 1A F8\r>");
    assert_eq!(send("ATH1\r"), "OK\r>");
    // multi-frame reply
    assert_eq!(
        send("0902\r"),
        "7E8 10 14 49 02 01 57 56 57\r7E8 21 5A 5A 5A 31 4B 5A 41\r7E8 22 4D 31 32 33 34 35 36\r>"
    );
    // routing header and response filter
    assert_eq!(send("ATSH 7E0\r"), "OK\r>");
    assert_eq!(send("ATCRA 7E8\r"), "OK\r>");
    assert_eq!(send("221356\r"), "7E8 05 62 13 56 00 64\r>");
    assert_eq!(send("ATCRA 7E9\r"), "OK\r>");
    assert_eq!(send("221356\r"), "NO DATA\r>"); // the filter hides 7E8
    assert_eq!(send("ATCRA\r"), "OK\r>");
    assert_eq!(send("221356\r"), "7E8 05 62 13 56 00 64\r>");
    assert_eq!(send("ATSH 7E2\r"), "OK\r>");
    assert_eq!(send("221356\r"), "NO DATA\r>"); // no ECU at 7E2
                                                // Carly quirk: functional requests stay dead after a targeted header until ATZ
    assert_eq!(send("ATSH 7DF\r"), "OK\r>");
    assert_eq!(send("010C\r"), "NO DATA\r>");
    // reset restores echo on, headers off and functional addressing
    assert_eq!(send("ATZ\r"), "ELM327 v1.5\r>"); // echo was off when ATZ arrived
    assert_eq!(send("010C\r"), "010C\r04 41 0C 1A F8\r>");
    // an unknown AT command or non-hex request is rejected by the adapter
    assert_eq!(send("ATXX\r"), "ATXX\r?\r>");
    assert_eq!(send("ZZ\r"), "ZZ\r?\r>");
}

// REQ-046.5 (continued): ECU session state (default/extended, S3 expiry on the virtual clock, tester present) is
// per ECU, and the real UDS session actions observe it.
fn req_046_5_session_state_is_modeled_per_ecu_through_the_production_path() {
    let (mut adapter, probe) = adapter_only();
    probe.add_ecu("7E1", "7E9");
    let timeout = Duration::from_secs(3);
    let mut send = |wire: &str| -> String { adapter.exchange(wire, timeout).unwrap() };
    for wire in ["ATZ\r", "ATE0\r", "ATH1\r", "ATSH 7E0\r"] {
        send(wire);
    }
    assert_eq!(send("221628\r"), "7E8 03 7F 22 7F\r>");
    assert_eq!(send("1003\r"), "7E8 06 50 03 00 32 01 F4\r>");
    assert_eq!(send("221628\r"), "7E8 05 62 16 28 0B 54\r>");
    assert_eq!(probe.session_of("7E0"), "extended");
    send("ATSH 7E1\r");
    assert_eq!(send("221628\r"), "7E9 03 7F 22 7F\r>"); // 7E1 never entered the session
    assert_eq!(probe.session_of("7E1"), "default");
    send("ATSH 7E0\r");
    probe.advance_ms(6_000);
    assert_eq!(probe.session_of("7E0"), "default"); // S3 expired without tester present
    assert_eq!(send("221628\r"), "7E8 03 7F 22 7F\r>");
    assert_eq!(send("1003\r"), "7E8 06 50 03 00 32 01 F4\r>");
    probe.advance_ms(3_000);
    assert_eq!(send("3E80\r"), "NO DATA\r>"); // suppressed positive response
    probe.advance_ms(3_000);
    assert_eq!(send("221628\r"), "7E8 05 62 16 28 0B 54\r>"); // tester present kept it alive
    assert_eq!(send("1001\r"), "7E8 02 50 01\r>");
    assert_eq!(send("221628\r"), "7E8 03 7F 22 7F\r>");
    assert_serial(&probe);

    // The production session actions: no 1003, no session value; with 1003, the value; 1001 ends it.
    let (mut core, probe) = engaged();
    let mark = probe.len();
    let enabled = run(&mut core, "uds.enable", "");
    assert_eq!(enabled["data"]["active"], true, "{enabled}");
    assert_eq!(probe.session_of("7E0"), "extended");
    let session = run(&mut core, "read", SESSION_KEY);
    assert_eq!(session["ok"], true, "{session}");
    assert!(value_of(&session).is_some(), "{session}");
    let disabled = run(&mut core, "uds.disable", "");
    assert_eq!(disabled["data"]["active"], false, "{disabled}");
    assert_eq!(probe.session_of("7E0"), "default");
    let wires = probe.wires_since(mark);
    assert_eq!(
        wires[..4].to_vec(),
        vec![ATSH_ENGINE, ATCRA_ENGINE, "1003\r", "221628\r"],
        "{wires:?}"
    );
    assert_eq!(wires[4], "1001\r", "{wires:?}");
    assert_serial(&probe);
}

// REQ-046.6: NRC 0x21 is intermediate. A decisive reply in the same exchange decides; busy alone yields no value
// and the busy response stays visible; the read is sent exactly once (no unbounded retry).
fn req_046_6_busy_is_intermediate_and_never_retried() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::timed(&[(5, "7E8 03 7F 22 21"), (300, GOOD)], Some(300)),
    );
    let mark = probe.len();
    let decisive = run(&mut core, "read", KEY);
    assert_eq!(decisive["data"]["status"], "available", "{decisive}");
    assert_eq!(value_of(&decisive), Some(1.0));
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.6 decisive",
    );
    let traces = probe.transactions_since(mark);
    assert_eq!(traces[2].ended_ms - traces[2].started_ms, 300);
    assert!(
        raw_of(&traces[2]).contains("7F 22 21") && raw_of(&traces[2]).contains("62 13 56 00 64")
    );

    probe.script(DID_READ, Some("7E0"), Behavior::reply(&["7E8 03 7F 22 21"]));
    let mark = probe.len();
    let busy = run(&mut core, "read", KEY);
    assert_unavailable(&busy, "046.6 busy only");
    assert_eq!(busy["data"]["nrc"], 0x21, "{busy}");
    assert_tx(&probe, mark, &[DID_READ], "046.6 busy only, one request");
    assert_eq!(
        busy["data"]["observations"][0]["responses"][0]["payload"],
        json!([0x7F, 0x22, 0x21])
    );
    assert_eq!(probe.pending_scripts(), 0);
    assert_serial(&probe);
}

// REQ-046.7: NRC 0x78 is intermediate. A decisive reply inside the exchange decides (here at 4000 ms); a pending-only
// reply gives no value (nrc 0x78 stays visible); a decisive reply after the 5000 ms deadline is a timeout.
fn req_046_7_pending_needs_a_decisive_reply_before_the_virtual_deadline() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::timed(&[(5, "7E8 03 7F 22 78"), (4_000, GOOD)], Some(4_000)),
    );
    let mark = probe.len();
    let decisive = run(&mut core, "read", KEY);
    assert_eq!(value_of(&decisive), Some(1.0), "{decisive}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.7 decisive",
    );
    let traces = probe.transactions_since(mark);
    assert_eq!(traces[2].ended_ms - traces[2].started_ms, 4_000);

    probe.script(DID_READ, Some("7E0"), Behavior::reply(&["7E8 03 7F 22 78"]));
    let mark = probe.len();
    let pending = run(&mut core, "read", KEY);
    assert_unavailable(&pending, "046.7 pending only");
    assert_eq!(pending["data"]["nrc"], 0x78, "{pending}");
    assert_tx(&probe, mark, &[DID_READ], "046.7 pending only, one request");

    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::timed(&[(5, "7E8 03 7F 22 78"), (6_000, GOOD)], Some(6_000)),
    );
    let (mark, started) = (probe.len(), probe.now_ms());
    let expired = run(&mut core, "read", KEY);
    assert_unavailable(&expired, "046.7 decisive after the deadline");
    assert_tx(&probe, mark, &[DID_READ], "046.7 expiry, one request");
    let traces = probe.transactions_since(mark);
    assert!(traces[0]
        .result
        .as_ref()
        .is_err_and(|error| error.contains("timed out")));
    assert_eq!(traces[0].ended_ms - traces[0].started_ms, 5_000);
    assert_eq!(
        probe.now_ms() - started,
        5_000,
        "the virtual deadline, not the late reply"
    );
    assert_serial(&probe);
}

// REQ-046.8: NRC 0x31 is decisive: no value, nrc visible, no further request as if it were pending.
fn req_046_8_out_of_range_is_decisive_and_not_pending() {
    let (mut core, probe) = engaged();
    probe.script(DID_READ, Some("7E0"), Behavior::reply(&["7E8 03 7F 22 31"]));
    let mark = probe.len();
    let rejected = run(&mut core, "read", KEY);
    assert_unavailable(&rejected, "046.8");
    assert_eq!(rejected["data"]["nrc"], 0x31, "{rejected}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.8",
    );
    assert_eq!(probe.pending_scripts(), 0);
    assert_serial(&probe);
}

// REQ-046.9: the requested ECU answers another operation: a Knowledge DID echo for 0x1357, and a Mode 01 reply for
// PID 0D to a 010C request. Neither supplies a value; the actual replies stay in the trace.
fn req_046_9_a_reply_for_another_operation_gives_no_value() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::reply(&["7E8 05 62 13 57 00 64"]),
    );
    let mark = probe.len();
    let other_did = run(&mut core, "read", KEY);
    assert_unavailable(&other_did, "046.9 wrong DID");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.9 wrong DID",
    );
    assert!(raw_of(&probe.transactions_since(mark)[2]).contains("62 13 57"));

    probe.script("010C\r", Some("7E0"), Behavior::reply(&["7E8 03 41 0D 32"]));
    let mark = probe.len();
    let other_pid = run(&mut core, "read", "engine.rpm");
    assert!(value_of(&other_pid).is_none(), "{other_pid}");
    assert_tx(
        &probe,
        mark,
        &["010C\r"],
        "046.9 wrong PID (target stays configured)",
    );
    assert!(raw_of(&probe.transactions_since(mark)[0]).contains("41 0D 32"));
    assert_serial(&probe);
}

// REQ-046.10: one valid reply delivered twice is one measurement: one request, one value, both lines kept as RX.
fn req_046_10_a_duplicated_valid_reply_is_one_measurement() {
    let (mut core, probe) = engaged();
    probe.script(
        "010C\r",
        Some("7E0"),
        Behavior::reply(&["7E8 04 41 0C 1A F8", "7E8 04 41 0C 1A F8"]),
    );
    let mark = probe.len();
    let rpm = run(&mut core, "read", "engine.rpm");
    assert_eq!(value_of(&rpm), Some(1726.0), "{rpm}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, "010C\r"],
        "046.10 mode 01",
    );
    assert_eq!(
        raw_of(&probe.transactions_since(mark)[2])
            .matches("41 0C 1A F8")
            .count(),
        2
    );
    assert_eq!(rpm["data"]["observations"].as_array().unwrap().len(), 1);

    probe.script(DID_READ, Some("7E0"), Behavior::reply(&[GOOD, GOOD]));
    let mark = probe.len();
    let knowledge = run(&mut core, "read", KEY);
    assert_eq!(value_of(&knowledge), Some(1.0), "{knowledge}");
    // the same target stays configured: exactly one request, no second "completed" read
    assert_tx(&probe, mark, &[DID_READ], "046.10 knowledge");
    assert_serial(&probe);
}

// REQ-046.11: only a non-target ECU (7E9) answers a request to 7E0/7E8; the adapter leaks it past the 7E8 filter.
// No value; the actual source is visible.
fn req_046_11_a_non_target_ecu_never_supplies_the_value() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::reply(&["7E9 05 62 13 56 00 64"]),
    );
    let mark = probe.len();
    let knowledge = run(&mut core, "read", KEY);
    assert_unavailable(&knowledge, "046.11 knowledge");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.11 knowledge",
    );
    assert_eq!(
        knowledge["data"]["observations"][0]["responses"][0]["responder"],
        "7E9"
    );
    assert!(knowledge["data"]["observations"][0]["selected_responder"].is_null());

    probe.script(
        "010C\r",
        Some("7E0"),
        Behavior::reply(&["7E9 04 41 0C 0C 80"]),
    );
    let mark = probe.len();
    let rpm = run(&mut core, "read", "engine.rpm");
    assert_eq!(rpm["ok"], false, "{rpm}");
    assert!(
        rpm["error"]
            .as_str()
            .unwrap()
            .contains("unexpected responder 7E9"),
        "{rpm}"
    );
    assert_eq!(rpm["observations"][0]["responses"][0]["responder"], "7E9");
    assert_tx(&probe, mark, &["010C\r"], "046.11 mode 01");
    assert_serial(&probe);
}

// REQ-046.12: the reply arrives at 6000 ms, after the 5000 ms exchange expired. The timeout stays; the late bytes
// (kept by the platform until the next request) are offered in front of the next request's reply and must not
// satisfy it; a later clean read gets only its own value.
fn req_046_12_a_late_reply_never_satisfies_the_expired_or_a_later_request() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::timed(&[(5, "7E8 03 7F 22 78"), (6_000, GOOD)], Some(6_000)),
    );
    let mark = probe.len();
    let expired = run(&mut core, "read", KEY);
    assert_unavailable(&expired, "046.12 expired");
    let traces = probe.transactions_since(mark);
    assert!(traces[2]
        .result
        .as_ref()
        .is_err_and(|error| error.contains("timed out")));

    // The ECU now genuinely rejects; the stale (valid-looking) value arrives in front of that reply.
    probe.script(DID_READ, Some("7E0"), Behavior::reply(&["7E8 03 7F 22 31"]));
    let mark = probe.len();
    let next = run(&mut core, "read", KEY);
    assert_unavailable(&next, "046.12 next request with stale bytes");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.12 next request",
    );
    let raw = raw_of(&probe.transactions_since(mark)[2]).to_owned();
    assert!(
        raw.contains("62 13 56 00 64") && raw.contains("7F 22 31"),
        "{raw}"
    );

    let mark = probe.len();
    let clean = run(&mut core, "read", KEY);
    assert_eq!(value_of(&clean), Some(1.0), "{clean}");
    assert_tx(&probe, mark, &[DID_READ], "046.12 clean read");
    assert!(!raw_of(&probe.transactions_since(mark)[0]).contains("7F"));
    assert_serial(&probe);
}

// REQ-046.13: fragments. A complete first+consecutive frame is attributed; a first frame alone, and a VIN missing its
// last consecutive frame, never yield a value or identity (the VIN read is repeated once by the real inventory).
fn req_046_13_only_a_complete_reply_is_attributed() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::reply(&["7E8 10 05 62 13 56 00", "7E8 21 64"]),
    );
    let mark = probe.len();
    let complete = run(&mut core, "read", KEY);
    assert_eq!(value_of(&complete), Some(1.0), "{complete}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.13 complete",
    );

    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::reply(&["7E8 10 05 62 13 56 00"]),
    );
    let mark = probe.len();
    let first_only = run(&mut core, "read", KEY);
    assert_unavailable(&first_only, "046.13 first frame only");
    assert_tx(&probe, mark, &[DID_READ], "046.13 first frame only");

    // VIN: first attempt truncated, retry complete -> identity from the complete reply only
    let (mut core, probe) = fixture();
    probe.script("0902\r", Some("7DF"), Behavior::reply(&[VIN_FF, VIN_CF1]));
    let mark = probe.len();
    let inventory = run(&mut core, "inventory", "");
    assert_eq!(inventory["data"]["vin"], "WVWZZZ1KZAM123456", "{inventory}");
    assert!(inventory["data"]["identity_error"].is_null(), "{inventory}");
    assert_tx(
        &probe,
        mark,
        &[
            "0100\r",
            "0902\r",
            "0100\r",
            "0902\r",
            ATSH_ENGINE,
            ATCRA_ENGINE,
            "010C\r",
        ],
        "046.13 VIN retry once",
    );
    assert_eq!(core.vehicle_manufacturer.as_deref(), Some("vag"));

    // VIN: both attempts truncated -> no identity, no manufacturer, discovery refuses without TX
    let (mut core, probe) = fixture();
    probe.script("0902\r", Some("7DF"), Behavior::reply(&[VIN_FF, VIN_CF1]));
    probe.script("0902\r", Some("7DF"), Behavior::reply(&[VIN_FF, VIN_CF1]));
    let mark = probe.len();
    let inventory = run(&mut core, "inventory", "");
    assert_eq!(
        inventory["data"]["identity_error"], "truncated ISO-TP Mode 09 response",
        "{inventory}"
    );
    assert!(inventory["data"]["vin"].is_null(), "{inventory}");
    assert!(core.vehicle_manufacturer.is_none());
    assert_tx(
        &probe,
        mark,
        &[
            "0100\r",
            "0902\r",
            "0100\r",
            "0902\r",
            ATSH_ENGINE,
            ATCRA_ENGINE,
            "010C\r",
        ],
        "046.13 VIN truncated twice",
    );
    let mark = probe.len();
    let discovery = run(&mut core, "ecu.discover", "");
    assert_eq!(discovery["ok"], false, "{discovery}");
    assert_eq!(probe.len(), mark, "no TX on an unidentified vehicle");
    assert_serial(&probe);
}

// REQ-046.14: malformed frames (non-hex byte, truncated single frames, truncated DTC answer) give no value and no
// "no DTCs" claim.
fn req_046_14_malformed_frames_give_no_value_and_no_healthy_zero() {
    let (mut core, probe) = engaged();
    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::reply(&["7E8 05 62 13 5G 00 64"]),
    );
    let mark = probe.len();
    let bad_hex = run(&mut core, "read", KEY);
    assert_unavailable(&bad_hex, "046.14 non-hex");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.14 non-hex",
    );
    assert!(raw_of(&probe.transactions_since(mark)[2]).contains("5G"));

    probe.script(
        DID_READ,
        Some("7E0"),
        Behavior::reply(&["7E8 05 62 13 56 00"]),
    );
    let mark = probe.len();
    let truncated = run(&mut core, "read", KEY);
    assert_unavailable(&truncated, "046.14 truncated single frame");
    assert_tx(&probe, mark, &[DID_READ], "046.14 truncated single frame");

    probe.script("010C\r", Some("7E0"), Behavior::reply(&["7E8 04 41 0C 1A"]));
    let mark = probe.len();
    let rpm = run(&mut core, "read", "engine.rpm");
    assert!(value_of(&rpm).is_none(), "{rpm}");
    assert_tx(&probe, mark, &["010C\r"], "046.14 truncated Mode 01");

    probe.script("03\r", Some("7DF"), Behavior::reply(&["7E8 03 43 04"]));
    let mark = probe.len();
    let scan = run(&mut core, "dtc.scan", "");
    let wires = probe.wires_since(mark);
    assert_eq!(wires[..REINIT.len()].to_vec(), REINIT.to_vec(), "{wires:?}");
    assert!(
        wires[REINIT.len()..] == ["03\r"] || wires[REINIT.len()..] == ["03\r", "07\r"],
        "{wires:?}"
    );
    let reports_no_dtcs = scan["data"]["observations"]
        .as_array()
        .is_some_and(|items| items.iter().any(|item| item["no_dtcs"] == true));
    assert!(
        !reports_no_dtcs,
        "a truncated DTC answer is not a clean scan: {scan}"
    );
    assert_serial(&probe);
}

// REQ-046.15: the prompt never comes: a bounded timeout at the request's own limit (5000 ms targeted read, 3000 ms
// adapter setup), no retry, no autonomous follow-up; setup stops at the failed command and later actions are refused
// without TX.
fn req_046_15_a_missing_prompt_is_a_bounded_timeout_and_no_assumed_readiness() {
    let (mut core, probe) = engaged();
    probe.script(
        "010C\r",
        Some("7E0"),
        Behavior::timed(&[(5, "7E8 04 41 0C 1A F8")], None),
    );
    let mark = probe.len();
    let rpm = run(&mut core, "read", "engine.rpm");
    assert!(value_of(&rpm).is_none(), "{rpm}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, "010C\r"],
        "046.15 targeted read",
    );
    let traces = probe.transactions_since(mark);
    assert!(traces[2]
        .result
        .as_ref()
        .is_err_and(|error| error.contains("timed out")));
    assert_eq!(traces[2].ended_ms - traces[2].started_ms, 5_000);
    assert_eq!(
        probe.len(),
        mark + 3,
        "nothing is sent on its own afterwards"
    );
    // only a new request starts a new exchange, and it re-establishes the target first
    let retry_mark = probe.len();
    let retry = run(&mut core, "read", "engine.rpm");
    assert_eq!(value_of(&retry), Some(1726.0), "{retry}");
    assert_tx(
        &probe,
        retry_mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, "010C\r"],
        "046.15 new request reconfigures",
    );

    let (mut core, probe) = unbooted();
    probe.script("ATSP0\r", Some("7DF"), Behavior::timed(&[(5, "OK")], None));
    let init = run(&mut core, "initialize", "");
    assert_eq!(init["ok"], false, "{init}");
    assert_tx(
        &probe,
        0,
        &[
            "ATI\r", "AT@1\r", "ATZ\r", "ATE0\r", "ATL0\r", "ATS1\r", "ATH1\r", "ATSP0\r",
        ],
        "046.15 initialize stops at the failed command",
    );
    let last = probe.transactions().pop().unwrap();
    assert_eq!(last.ended_ms - last.started_ms, 3_000);
    let mark = probe.len();
    for action in ["inventory", "dtc.scan", "ecu.discover"] {
        let refused = run(&mut core, action, "");
        assert_eq!(refused["ok"], false, "{action}: {refused}");
        assert!(refused["error"]
            .as_str()
            .unwrap()
            .contains("initialize the adapter first"));
    }
    let refused = run(&mut core, "read", "engine.rpm");
    assert_eq!(refused["ok"], false, "{refused}");
    assert_eq!(
        probe.len(),
        mark,
        "no new adapter exchange on assumed readiness"
    );
    assert_serial(&probe);
}

// REQ-046.16: routing (response filter) is not confirmed (`?` instead of OK). The read stops before any request; the
// next read re-establishes routing. During inventory the engine target is not validated, never assumed, and no
// targeted request follows.
fn req_046_16_unconfirmed_routing_stops_without_an_assumed_target() {
    let (mut core, probe) = engaged();
    probe.script(ATCRA_ENGINE, Some("7E0"), Behavior::reply(&["?"]));
    let mark = probe.len();
    let stopped = run(&mut core, "read", KEY);
    assert_unavailable(&stopped, "046.16 read");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE],
        "046.16: no DID request after unconfirmed routing",
    );
    let mark = probe.len();
    let again = run(&mut core, "read", KEY);
    assert_eq!(value_of(&again), Some(1.0), "{again}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.16: routing is re-confirmed, not assumed",
    );

    let (mut core, probe) = fixture();
    probe.script(ATCRA_ENGINE, Some("7E0"), Behavior::reply(&["?"]));
    let mark = probe.len();
    let inventory = run(&mut core, "inventory", "");
    assert_eq!(inventory["ok"], true, "{inventory}");
    assert!(
        inventory["data"]["engine_target_error"].as_str().is_some(),
        "{inventory}"
    );
    assert!(
        inventory["data"]["engine_target_validated"].is_null(),
        "{inventory}"
    );
    assert!(core.engine.is_none());
    assert_tx(
        &probe,
        mark,
        &["0100\r", "0902\r", ATSH_ENGINE, ATCRA_ENGINE],
        "046.16 inventory stops at the unconfirmed routing",
    );
    // Bounded existing cleanup: with no validated target a read is a functional read after a full reinitialization;
    // it never uses the unconfirmed 7E0/7E8 routing.
    let mark = probe.len();
    let read = run(&mut core, "read", "engine.rpm");
    assert_eq!(value_of(&read), Some(1726.0), "{read}");
    let mut expected = REINIT.to_vec();
    expected.push("010C\r");
    assert_tx(
        &probe,
        mark,
        &expected,
        "046.16 functional read after reinitialization",
    );
    assert_serial(&probe);
}

// REQ-046.17: the return to the default session fails (negative reply, then timeout). The session is indeterminate,
// the ECU model still is in the extended session, and every later diagnostic action is refused without TX until a
// new connection is established.
fn req_046_17_a_failed_return_to_default_session_stops_all_diagnosis() {
    for (name, behavior) in [
        ("negative reply", Behavior::reply(&["7E8 03 7F 10 22"])),
        ("timeout", Behavior::silent()),
    ] {
        let (mut core, probe) = engaged();
        let mark = probe.len();
        let enabled = run(&mut core, "uds.enable", "");
        assert_eq!(enabled["data"]["active"], true, "{name}: {enabled}");
        assert_tx(
            &probe,
            mark,
            &[ATSH_ENGINE, ATCRA_ENGINE, "1003\r"],
            "046.17 enable",
        );
        probe.script("1001\r", Some("7E0"), behavior);
        let mark = probe.len();
        let disabled = run(&mut core, "uds.disable", "");
        assert_eq!(
            disabled["data"]["state"], "indeterminate",
            "{name}: {disabled}"
        );
        assert!(
            disabled["data"]["error"].as_str().is_some(),
            "{name}: {disabled}"
        );
        assert_tx(
            &probe,
            mark,
            &["1001\r"],
            "046.17 exactly one return attempt",
        );
        if name == "negative reply" {
            assert_eq!(
                probe.session_of("7E0"),
                "extended",
                "a refusal leaves the vehicle in the session"
            );
        }

        let mark = probe.len();
        for action in ["dtc.scan", "inventory"] {
            let refused = run(&mut core, action, "");
            assert_eq!(refused["ok"], false, "{name} {action}: {refused}");
            assert!(
                refused["error"].as_str().unwrap().contains("indeterminate"),
                "{refused}"
            );
        }
        let read = run(&mut core, "read", KEY);
        assert_eq!(read["ok"], false, "{name}: {read}");
        let rpm = run(&mut core, "read", "engine.rpm");
        assert_eq!(rpm["ok"], false, "{name}: {rpm}");
        let again = run(&mut core, "uds.enable", "");
        assert_eq!(again["data"]["active"], false, "{name}: {again}");
        assert_eq!(again["data"]["state"], "indeterminate", "{name}: {again}");
        assert_eq!(
            probe.len(),
            mark,
            "{name}: no TX while the session state is unknown"
        );

        // only a newly established connection clears it
        probe.advance_ms(6_000);
        probe.reconnect(false);
        core.on_reconnect();
        let mark = probe.len();
        let initialized = run(&mut core, "initialize", "");
        assert_eq!(initialized["ok"], true, "{name}: {initialized}");
        assert_tx(&probe, mark, &FULL_INIT, "046.17 new connection state");
        assert_eq!(probe.session_of("7E0"), "default");
        assert_serial(&probe);
    }
}

// REQ-046.18: the link drops while a request is pending. The request fails as a disconnect; with the link down only
// failed attempts happen; after `on_disconnect` nothing is sent; after a reconnect (even with the orphaned reply
// leaking into the first exchange) nothing is fulfilled from it, a new request needs newly established state, and
// it gets only its own value.
fn req_046_18_disconnect_fails_the_request_and_reconnect_cannot_fulfill_it() {
    let (mut core, probe) = engaged();
    probe.script(DID_READ, Some("7E0"), Behavior::Disconnect);
    let mark = probe.len();
    let dropped = run(&mut core, "read", KEY);
    assert_unavailable(&dropped, "046.18 disconnect");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.18",
    );
    let traces = probe.transactions_since(mark);
    assert!(traces[2]
        .result
        .as_ref()
        .is_err_and(|error| error.contains("link lost")));
    assert!(!probe.link_up());

    // link still down, platform has not told the core yet: the attempt fails at the boundary
    let mark = probe.len();
    let blind = run(&mut core, "read", KEY);
    assert_unavailable(&blind, "046.18 link down");
    assert!(probe
        .transactions_since(mark)
        .iter()
        .all(|trace| trace.result.is_err()));

    core.on_disconnect();
    let mark = probe.len();
    let refused = run(&mut core, "read", KEY);
    assert_eq!(refused["ok"], false, "{refused}");
    assert_eq!(probe.len(), mark, "no TX after the disconnect");

    probe.set_did("7E0", 0x1356, &[0x00, 0xC8], false); // the vehicle's value afterwards: 2.0, not 1.0
    probe.reconnect(true);
    core.on_reconnect();
    let refused = run(&mut core, "read", KEY);
    assert_eq!(refused["ok"], false, "{refused}");
    assert_eq!(
        probe.len(),
        mark,
        "reconnect alone re-sends or fulfills nothing"
    );

    let mark = probe.len();
    establish(&mut core);
    let after = probe.transactions_since(mark);
    assert_eq!(after[0].wire, "ATI\r");
    assert!(
        raw_of(&after[0]).contains("62 13 56 00 64"),
        "the orphaned reply was offered to the first exchange"
    );
    let mark = probe.len();
    let fresh = run(&mut core, "read", KEY);
    assert_eq!(value_of(&fresh), Some(2.0), "{fresh}");
    assert_tx(
        &probe,
        mark,
        &[ATSH_ENGINE, ATCRA_ENGINE, DID_READ],
        "046.18 newly established state",
    );
    assert_serial(&probe);
}
