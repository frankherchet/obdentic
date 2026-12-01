//! REQ-040: the executor of Smart's extended-session scheduler. The scheduler (`smart_scheduler`) decides; this
//! module sends the one chosen request through the register-aware Smart owner (`UdsSessionState::smart_*`) and
//! folds the answer back. The closed actions are `smart.session.start`, `.step` and `.stop`; the caller can name
//! only signal keys, never an address, service or DID (REQ-040.3), and sessions exist only inside a user-started
//! Smart run (REQ-040.1).
use std::{
    collections::{HashMap, HashSet},
    time::{Duration, Instant},
};

use serde_json::{json, Value};

use super::{
    register::{Assumed, Owner},
    smart_scheduler::{Demand, Key, ReadResult, Scheduler, Standing, Step, Want, MAX_SESSIONS},
    uds::{authorize_candidate, expected_negative_response},
    Exchange, MobileCore, PlatformExchange,
};
use crate::{
    elm::{ElmSession, ResponderIdentity, UdsSessionCommand},
    knowledge_db::{KnowledgeCatalog, KnowledgeDefinition},
    signal_read::SignalRoute,
    topology::RequestTarget,
};

/// At most 32 selected signals (REQ-036.1).
const MAX_NEEDED: usize = 32;

/// One session-only goal the planner currently wants read, resolved to a validated target.
#[derive(Clone)]
pub(super) struct Needed {
    pub(super) signal: String,
    pub(super) target_id: String,
    pub(super) target: RequestTarget,
    pub(super) responder: ResponderIdentity,
    pub(super) definition: KnowledgeDefinition,
    pub(super) priority: u8,
    pub(super) due: Instant,
    pub(super) first_pass_done: bool,
}

impl Needed {
    fn key(&self) -> Option<Key> {
        let address = self.target.address()?;
        Some((
            address.value().to_owned(),
            self.responder.as_str().to_owned(),
        ))
    }

    /// REQ-040.12: engine Knowledge definitions only, until the typed Knowledge marker is pinned; and the
    /// read-only authorisation of the definition.
    fn refusal(&self) -> Option<String> {
        if self.key().is_none() {
            return Some("invalid validated ECU target".into());
        }
        if !self.definition.requires_extended_session()
            || self.definition.operation().ecu_role() != Some("engine")
        {
            return Some("only engine Knowledge session signals are eligible".into());
        }
        authorize_candidate(&self.definition).err()
    }
}

struct Known {
    definition: KnowledgeDefinition,
    target_id: String,
}

/// The state of a running Smart session scheduler; gone when Smart ends.
#[derive(Default)]
pub(super) struct SmartSessions {
    pub(super) scheduler: Scheduler,
    targets: HashMap<Key, (RequestTarget, ResponderIdentity)>,
    known: HashMap<(Key, String), Known>,
    /// Targets for which Smart has requested a session in this run.
    requested: HashSet<Key>,
}

fn target_json(key: &Key) -> Value {
    json!({"request":key.0,"responder":key.1})
}

fn millis(duration: Duration) -> u64 {
    let rounded =
        duration.as_millis() + u128::from(!duration.subsec_nanos().is_multiple_of(1_000_000));
    u64::try_from(rounded).unwrap_or(u64::MAX)
}

fn silent(observations: &[crate::elm::ResponseObservation]) -> bool {
    observations
        .iter()
        .all(|observation| observation.responses.is_empty())
}

/// What one request did, for the caller.
#[derive(Default)]
struct Executed {
    action: &'static str,
    key: Option<Key>,
    signal: Option<String>,
    ok: bool,
    error: Option<String>,
    read: Option<Value>,
    effect: Option<&'static str>,
    resolved: Option<(String, &'static str)>,
    requested: bool,
    wake: Option<Instant>,
}

impl<E: Exchange> MobileCore<E> {
    fn smart_now(&self) -> Instant {
        self.session
            .as_ref()
            .map_or_else(Instant::now, |session| session.clock_now())
    }

    /// The closed `smart.session.*` actions.
    pub(super) fn smart_session_action(
        &mut self,
        action: &str,
        argument: &str,
    ) -> Result<Value, String> {
        match action {
            "start" => self.smart_session_start(),
            "step" => {
                let now = self.smart_now();
                let argument: Value = if argument.trim().is_empty() {
                    Value::Null
                } else {
                    serde_json::from_str(argument).map_err(|_| "argument is not JSON".to_owned())?
                };
                if self.smart_sessions.is_some() && !self.coverage_live.smart_running() {
                    // REQ-040.1: sessions never outlive the user's Smart run.
                    return Ok(
                        json!({"action":"stopped","stopped":self.end_smart("run_ended", now)}),
                    );
                }
                let (needed, rejected) = self.resolve_needed(now, &argument)?;
                let mut report = self.smart_step(now, needed)?;
                if let Some(list) = report["rejected"].as_array_mut() {
                    list.extend(rejected);
                }
                Ok(report)
            }
            "stop" => {
                let argument: Value = if argument.trim().is_empty() {
                    Value::Null
                } else {
                    serde_json::from_str(argument).map_err(|_| "argument is not JSON".to_owned())?
                };
                let reason = match argument["reason"].as_str() {
                    None | Some("user") => "user",
                    Some("disconnect") => "disconnect",
                    Some("error") => "error",
                    Some("conflicting_work") => "conflicting_work",
                    Some("recording_lost") => "recording_lost",
                    _ => return Err("unknown stop reason".into()),
                };
                match self.smart_sessions {
                    Some(_) => Ok(self.end_smart(reason, self.smart_now())),
                    None => Err("no Smart session scheduler is running".into()),
                }
            }
            _ => Err("unknown smart session action".into()),
        }
    }

    /// REQ-040.1: only inside a running Smart run, never while a manual session exists.
    fn smart_session_start(&mut self) -> Result<Value, String> {
        if self.smart_sessions.is_some() {
            return Err("Smart sessions are already running".into());
        }
        if !self.initialized {
            return Err("initialize the adapter first".into());
        }
        if !self.coverage_live.smart_running() {
            return Err("Smart sessions run only inside a user-started Smart run".into());
        }
        if self.uds.is_active()
            || self.uds.snapshot().status == super::uds::UdsSessionStatus::Indeterminate
            || self
                .uds
                .targets
                .iter()
                .any(|entry| entry.owner == Owner::Manual && entry.assumed != Assumed::Default)
        {
            return Err("a manual extended session is active; Smart sessions refused".into());
        }
        self.session
            .as_ref()
            .ok_or("session unavailable")?
            .ensure_safe()?;
        self.engine_target()?;
        let mut smart = SmartSessions::default();
        let now = self.smart_now();
        for entry in self
            .uds
            .targets
            .iter()
            .filter(|entry| entry.return_pending())
        {
            if let Some(target) = &entry.smart_target {
                let key = (entry.target.clone(), entry.responder.clone());
                smart
                    .scheduler
                    .pending_return(&key, entry.return_after.unwrap_or(now).max(now));
                smart.targets.insert(key, target.clone());
            }
        }
        self.smart_sessions = Some(smart);
        Ok(json!({"running":true,"max_sessions":MAX_SESSIONS}))
    }

    /// The planner's wants as validated engine goals: the caller names signal keys only.
    pub(super) fn resolve_needed(
        &self,
        now: Instant,
        argument: &Value,
    ) -> Result<(Vec<Needed>, Vec<Value>), String> {
        let items = argument["needed"].as_array().map_or(&[][..], Vec::as_slice);
        if items.len() > MAX_NEEDED {
            return Err("too many session signals".into());
        }
        let first_pass_done = argument["first_pass_done"] == true;
        let mut needed = Vec::new();
        let mut rejected = Vec::new();
        if items.is_empty() {
            return Ok((needed, rejected));
        }
        let knowledge = self
            .knowledge
            .as_ref()
            .ok_or("discover an identified engine ECU before Smart sessions")?;
        let engine_id = self
            .knowledge_engine_target_id(knowledge)
            .ok_or("Smart sessions require the validated, identified engine ECU")?;
        let (target, responder) = self.engine_target()?;
        for item in items {
            let Some(key) = item["key"].as_str() else {
                rejected.push(json!({"key":null,"reason":"signal key missing"}));
                continue;
            };
            let route = SignalRoute::of(key);
            let resolved = knowledge.select_signal(key, &route, |candidate, definition| {
                candidate.id == engine_id && definition.requires_extended_session()
            });
            let resolved = match resolved {
                Ok(resolved) if resolved.definition.requires_extended_session() => resolved,
                Ok(_) => {
                    rejected.push(json!({"key":key,"reason":"not a session-only signal"}));
                    continue;
                }
                Err(reason) => {
                    rejected.push(json!({"key":key,"reason":reason}));
                    continue;
                }
            };
            let priority = item["priority"]
                .as_u64()
                .and_then(|priority| u8::try_from(priority).ok())
                .unwrap_or(u8::MAX);
            let due_in = Duration::from_millis(item["due_in_ms"].as_u64().unwrap_or(0));
            needed.push(Needed {
                signal: key.to_owned(),
                target_id: resolved.target_id,
                target: target.clone(),
                responder: responder.clone(),
                definition: resolved.definition,
                priority,
                due: now + due_in,
                first_pass_done,
            });
        }
        Ok((needed, rejected))
    }

    /// One scheduler step: at most one vehicle request, chosen maintenance-first (ADR 0006 section 4).
    pub(super) fn smart_step(
        &mut self,
        now: Instant,
        needed: Vec<Needed>,
    ) -> Result<Value, String> {
        if self.smart_sessions.is_none() {
            return Err("no Smart session scheduler is running".into());
        }
        if self
            .session
            .as_ref()
            .is_none_or(|session| session.ensure_safe().is_err())
        {
            // REQ-040.6: no traffic on an uncertain link, not even `10 01`.
            return Ok(
                json!({"action":"stopped","stopped":self.end_smart("transport_uncertain", now)}),
            );
        }
        let mut rejected = Vec::new();
        let mut accepted = Vec::new();
        for item in needed {
            match item.refusal() {
                Some(reason) => rejected.push(json!({"key":item.signal,"reason":reason})),
                None => accepted.push(item),
            }
        }
        let Self {
            runtime,
            session,
            uds,
            smart_sessions,
            knowledge,
            ..
        } = self;
        let smart = smart_sessions.as_mut().expect("checked above");
        let session = session.as_mut().expect("checked above");
        let mut demand: Vec<Demand> = Vec::new();
        for item in &accepted {
            let Some(key) = item.key() else { continue };
            smart
                .targets
                .entry(key.clone())
                .or_insert_with(|| (item.target.clone(), item.responder.clone()));
            smart.known.insert(
                (key.clone(), item.signal.clone()),
                Known {
                    definition: item.definition.clone(),
                    target_id: item.target_id.clone(),
                },
            );
            let want = Want {
                signal: item.signal.clone(),
                priority: item.priority,
                due: item.due,
            };
            match demand.iter_mut().find(|wanted| wanted.key == key) {
                Some(wanted) => {
                    wanted.first_pass_done &= item.first_pass_done;
                    wanted.wants.push(want);
                }
                None => demand.push(Demand {
                    key,
                    first_pass_done: item.first_pass_done,
                    wants: vec![want],
                }),
            }
        }
        let step = smart.scheduler.decide(now, &uds.targets, &demand);
        let catalog = knowledge.as_ref().map(|knowledge| &knowledge.catalog);
        let executed = runtime.block_on(execute(&step, smart, uds, session, catalog, now));
        let unsafe_transport = session.ensure_safe().is_err();

        let mut report = json!({
            "action":executed.action,"requested":executed.requested,
            "target":executed.key.as_ref().map(target_json),
            "signal":executed.signal,
            "ok":executed.ok,
            "error":executed.error,
            "read":executed.read,
            "effect":executed.effect,
            "resolved":executed.resolved.map(|(signal, outcome)| json!({"signal":signal,"outcome":outcome})),
            "next_wake_ms":executed.wake.map(|at| millis(at.saturating_duration_since(now))),
            "rejected":rejected,
        });
        let smart = self.smart_sessions.as_ref().expect("checked above");
        report["sessions"] = json!(smart.scheduler.held_count());
        report["capacity_limited"] = json!(smart
            .scheduler
            .slots()
            .iter()
            .filter(|slot| slot.capacity_limited())
            .map(|slot| target_json(slot.key()))
            .collect::<Vec<_>>());
        report["session_restricted"] = json!(smart
            .scheduler
            .refused()
            .map(|(key, nrc)| json!({
                "target":target_json(key),"response_code":nrc,
                // REQ-038.5: the signals of this target that the refusal leaves session-restricted.
                "signals":smart.known.iter().filter(|((known, _), _)| known == key)
                    .map(|((_, signal), known)| json!({"key":signal,"target_id":known.target_id}))
                    .collect::<Vec<_>>(),
            }))
            .collect::<Vec<_>>());
        report["targets"] = json!(smart
            .scheduler
            .slots()
            .iter()
            .map(|slot| {
                let wait = match slot.standing() {
                    Standing::Retry(at) | Standing::CoolDown(at) => {
                        Some(millis(at.saturating_duration_since(now)))
                    }
                    _ => None,
                };
                json!({
                    "request":slot.key().0,"responder":slot.key().1,
                    "standing":slot.standing().as_str(),"wait_ms":wait,
                    "failures":slot.failures(),"closing":slot.closing(),
                    "capacity_limited":slot.capacity_limited()
                })
            })
            .collect::<Vec<_>>());
        if unsafe_transport {
            report["stopped"] = self.end_smart("transport_uncertain", now);
        }
        Ok(report)
    }

    /// REQ-040.7: Smart ends. Every target the app assumes in a session gets `10 01` when that is possible; an
    /// uncertain link gets nothing (REQ-040.6), and no traffic follows.
    pub(super) fn end_smart(&mut self, reason: &str, now: Instant) -> Value {
        let Some(smart) = self.smart_sessions.take() else {
            return Value::Null;
        };
        let Self {
            runtime,
            session,
            uds,
            ..
        } = self;
        let mut closes = Vec::new();
        let mut restore_error = None;
        let mut sent = false;
        if let Some(session) = session.as_mut() {
            if reason != "transport_uncertain" && session.ensure_safe().is_ok() {
                let mut keys: Vec<&Key> = smart.targets.keys().collect();
                keys.sort();
                for key in keys {
                    let open = uds
                        .targets
                        .entry(&key.0, &key.1)
                        .is_some_and(|entry| entry.assumed != Assumed::Default);
                    if !open {
                        continue;
                    }
                    let (target, responder) = &smart.targets[key];
                    let result = runtime.block_on(uds.smart_command(
                        session,
                        UdsSessionCommand::Leave,
                        target,
                        responder,
                        now,
                    ));
                    let attempted = match &result {
                        Ok(_) => true,
                        Err(error) => !error.observations.is_empty() || error.shared_uncertain,
                    };
                    sent |= attempted;
                    closes.push(json!({
                        "target":target_json(key),
                        "confirmed":result.is_ok(),
                        "error":result.as_ref().err().map(|error| error.error.clone()),
                    }));
                    if session.ensure_safe().is_err() {
                        break;
                    }
                }
                if sent && session.ensure_safe().is_ok() {
                    if let Err(error) = runtime.block_on(session.restore_functional_addressing()) {
                        restore_error = Some(error);
                    }
                }
            }
            if session.ensure_safe().is_err() {
                uds.targets.mark_all_unconfirmed();
            }
        }
        if reason == "transport_uncertain" {
            uds.targets.mark_all_unconfirmed();
        }
        json!({"reason":reason,"closes":closes,"functional_restore_error":restore_error})
    }

    /// REQ-040.7/REQ-036.1: other functional work, a new Smart run or the end of the run ends Smart first.
    pub(super) fn end_smart_for(&mut self, action: &str) -> Option<Value> {
        let reason = match action {
            "initialize"
            | "inventory"
            | "dtc.scan"
            | "adapter.throughput"
            | "ecu.discover"
            | "knowledge.learn"
            | "knowledge.availability"
            | "uds.enable" => "conflicting_work",
            "smart.plan.start"
            | "smart.plan.stop"
            | "coverage.live.start"
            | "coverage.live.end" => "run_ended",
            _ => return None,
        };
        self.smart_sessions.as_ref()?;
        Some(self.end_smart(reason, self.smart_now()))
    }
}

/// Sends the chosen request and folds the answer into the scheduler. The register is written by the Smart owner
/// (`smart_command`, `smart_read`); a request the transport refused without sending changes nothing but holds the
/// target for the late window.
async fn execute<E: Exchange>(
    step: &Step,
    smart: &mut SmartSessions,
    uds: &mut super::uds::UdsSessionState,
    session: &mut ElmSession<PlatformExchange<E>>,
    catalog: Option<&KnowledgeCatalog>,
    now: Instant,
) -> Executed {
    let mut done = Executed::default();
    match step {
        Step::Idle(wake) => {
            done.action = "idle";
            done.ok = true;
            done.wake = *wake;
        }
        Step::Maintain(key) | Step::Activate(key) | Step::Close(key) => {
            let (command, action) = match step {
                Step::Maintain(_) => (UdsSessionCommand::TesterPresent, "maintain"),
                Step::Activate(_) => (UdsSessionCommand::Enter, "activate"),
                _ => (UdsSessionCommand::Leave, "close"),
            };
            done.action = action;
            done.key = Some(key.clone());
            // REQ-040.8: the first activation of a target in this run is the session Smart requested for it.
            done.requested =
                matches!(step, Step::Activate(_)) && smart.requested.insert(key.clone());
            let (target, responder) = smart.targets[key].clone();
            let started = session.clock_now();
            let result = uds
                .smart_command(session, command, &target, &responder, now)
                .await;
            let cost = session.clock_now().saturating_duration_since(started);
            let completed = session
                .last_unanswered_at()
                .unwrap_or_else(|| session.clock_now());
            let scheduler = &mut smart.scheduler;
            match result {
                Ok(_) => {
                    done.ok = true;
                    match command {
                        UdsSessionCommand::Enter => scheduler.entered(key),
                        UdsSessionCommand::Leave => {
                            scheduler.closed(key, completed, &mut uds.targets)
                        }
                        UdsSessionCommand::TesterPresent => {
                            scheduler.cost(cost);
                            scheduler.maintained(key, completed);
                        }
                    }
                }
                Err(error) => {
                    done.error = Some(error.error.clone());
                    if error.shared_uncertain {
                        return done;
                    }
                    if error.observations.is_empty() {
                        scheduler.skipped(key, now);
                        return done;
                    }
                    match command {
                        UdsSessionCommand::Enter => {
                            match expected_negative_response(0x10, &error.observations, &responder)
                            {
                                Some(nrc) => scheduler.activation_refused(key, nrc, completed),
                                None => scheduler.activation_unconfirmed(key, completed),
                            }
                        }
                        UdsSessionCommand::Leave => scheduler.close_failed(
                            key,
                            completed,
                            silent(&error.observations),
                            &uds.targets,
                        ),
                        UdsSessionCommand::TesterPresent => {
                            scheduler.cost(cost);
                            match expected_negative_response(0x3E, &error.observations, &responder)
                            {
                                Some(nrc @ 0x11..=0x13) => {
                                    scheduler.keepalive_refused(key, nrc, completed);
                                }
                                _ => scheduler.keepalive_lost(key, completed, &mut uds.targets),
                            }
                        }
                    }
                }
            }
        }
        Step::Read { key, signal } => {
            done.action = "read";
            done.key = Some(key.clone());
            done.signal = Some(signal.clone());
            let (target, responder) = smart.targets[key].clone();
            let known = &smart.known[&(key.clone(), signal.clone())];
            let definition = known.definition.clone();
            let did = definition.operation().did();
            let (observed, assumed) = uds
                .targets
                .entry(&key.0, &key.1)
                .map_or(("never", "default"), |entry| {
                    (entry.observed.as_str(), entry.assumed_at(now).as_str())
                });
            let started = session.clock_now();
            let result = uds
                .smart_read(session, &definition, &target, &responder, now)
                .await;
            let cost = session.clock_now().saturating_duration_since(started);
            let completed = session
                .last_unanswered_at()
                .unwrap_or_else(|| session.clock_now());
            let scheduler = &mut smart.scheduler;
            let classified = match &result {
                Ok(evidence) => match evidence.payload.as_slice() {
                    [0x7F, 0x22, nrc] => Some(ReadResult::Nrc(*nrc)),
                    payload
                        if payload.starts_with(&[0x62, (did >> 8) as u8, did as u8])
                            && definition.validate_response(payload).is_ok() =>
                    {
                        Some(ReadResult::Positive)
                    }
                    _ => None,
                },
                Err(error) if error.observations.is_empty() => {
                    // Nothing was sent: the late window of an unanswered request, an isolated target.
                    scheduler.skipped(key, now);
                    done.error = Some(error.error.clone());
                    return done;
                }
                Err(error) => {
                    done.error = Some(error.error.clone());
                    if session.ensure_safe().is_err() {
                        return done;
                    }
                    Some(ReadResult::Unanswered)
                }
            };
            match classified {
                Some(read) => {
                    let note = scheduler.read(key, signal, read, completed, cost, &mut uds.targets);
                    done.effect = Some(note.effect);
                    done.resolved = note.resolved;
                    done.ok = read == ReadResult::Positive;
                }
                None => {
                    // Answered, but neither a record of this DID nor a negative response to it: no session
                    // effect, no coverage.
                    done.effect = Some("rejected");
                    done.error = Some("session DID answered with an unusable record".into());
                }
            }
            // REQ-040.8/.9: the recorded read carries its raw observations (offline re-decoding) and the
            // observed and app-assumed state of its target when it was sent.
            if let (Some(_), Some(catalog)) = (classified, catalog) {
                let (payload, failure, observations) = match &result {
                    Ok(evidence) => (Some(evidence.payload.clone()), None, &evidence.observations),
                    Err(error) => (None, Some(error.error.as_str()), &error.observations),
                };
                let outcome = super::knowledge::knowledge_outcome(
                    &crate::signal_read::signal_key(definition.semantic(), &known.target_id),
                    catalog,
                    &known.target_id,
                    &definition,
                    payload,
                    failure,
                );
                if let Ok(mut read) = outcome.read_json(false) {
                    read["observations"] = json!(super::response_observations_json(observations));
                    read["smart_session"] = json!({
                        "target":key.0,"responder":key.1,"observed":observed,"assumed":assumed
                    });
                    done.read = Some(read);
                }
            }
        }
    }
    done
}
