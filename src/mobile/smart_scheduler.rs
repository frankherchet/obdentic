//! REQ-040.1/.2/.5/.6/.11: the maintenance-first scheduler of Smart's per-ECU extended sessions (ADR 0006
//! sections 4 to 6). It is pure: it picks the next vehicle request from the session register, the demand and a
//! caller-supplied clock, and folds each outcome back. It never touches the transport, so every timing is tested
//! on a synthetic clock and the transport rules (header ownership, attribution, stop-all) stay in `ElmSession`.
//!
//! The values are the initial hardware-test values of ADR 0006 (maintainer decision 4): at most 3 sessions, a
//! 50 % maintenance budget, backoff 2 s then 4 s, a 60 s cool-down. They are a rate, not a count: there is no
//! hard cap per drive (correction 4).

use std::{
    collections::{HashMap, VecDeque},
    time::{Duration, Instant},
};

use super::{register::Register, uds::TESTER_PRESENT_INTERVAL};
use crate::mobile::register::Assumed;

/// A validated target: request header and expected responder.
pub(crate) type Key = (String, String);

/// Tester present never goes out earlier than this after the target's last activation or tester present.
const MAINTENANCE_PERIOD: Duration = TESTER_PRESENT_INTERVAL;
/// Failed attempts of one episode wait this long before the next attempt; the third ends the episode.
const BACKOFF: [Duration; 2] = [Duration::from_secs(2), Duration::from_secs(4)];
const COOL_DOWN: Duration = Duration::from_secs(60);
/// The same request is not repeated while its late answer may still arrive (REQ-040.4).
const REPEAT_WINDOW: Duration = super::LATE_ANSWER_WINDOW;
pub(crate) const MAX_SESSIONS: usize = 3;
/// Maintenance costs averaged for admission (header switch plus tester present, REQ-040.11).
const COST_WINDOW: usize = 8;
/// 50 % of the maintenance period.
const COST_BUDGET: Duration = Duration::from_millis(1_000);
/// Reads of one target in one visit while nothing better is waiting elsewhere (ADR 0006 section 4).
const BURST_READS: u8 = 3;
/// An isolated target only gets bounded close attempts.
const ISOLATED_CLOSE_INTERVAL: Duration = Duration::from_secs(60);
const ISOLATED_CLOSES: u8 = 3;
/// `10 01` attempts per close (REQ-040.6).
const CLOSE_ATTEMPTS: u8 = 2;

/// One session-only goal the planner currently wants read.
pub(crate) struct Want {
    pub(crate) signal: String,
    /// 0 is the DPF raw request status; a lower number is more urgent.
    pub(crate) priority: u8,
    pub(crate) due: Instant,
}

/// What the planner currently needs from one eligible target.
pub(crate) struct Demand {
    pub(crate) key: Key,
    /// The target's default-session signals have had their first pass (REQ-040.5).
    pub(crate) first_pass_done: bool,
    pub(crate) wants: Vec<Want>,
}

impl Demand {
    fn needs_session(&self) -> bool {
        !self.wants.is_empty()
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Standing {
    Idle,
    Active,
    /// A failed attempt backs off until this instant.
    Retry(Instant),
    CoolDown(Instant),
    /// Definitive for this Smart run (REQ-040.5).
    Refused(u8),
}

impl Standing {
    pub(crate) const fn as_str(self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Active => "active",
            Self::Retry(_) => "retry",
            Self::CoolDown(_) => "cool_down",
            Self::Refused(_) => "refused",
        }
    }
}

/// What a close leads to once the target is confirmed in the default session.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Then {
    /// No open goal needs the session any more.
    Idle,
    /// An unconfirmed activation was cleaned up: a failed attempt.
    Backoff,
    /// A refused keepalive: the target is refused for the run.
    Refuse(u8),
}

struct Closing {
    then: Then,
    attempts: u8,
    at: Instant,
}

pub(crate) struct Slot {
    key: Key,
    standing: Standing,
    /// Failed attempts of the current episode. A successful `10 03` does not reset it; a qualifying read does.
    failures: u8,
    /// A qualifying positive session read since the latest successful `10 03`.
    qualified: bool,
    /// The first session signal that answered positively in this activation: it decides whether a `31` is
    /// session loss.
    canary: Option<String>,
    /// A `31` for this signal waits for the canary read.
    canary_check: Option<String>,
    /// Session reads of this target that stayed unanswered in a row.
    unanswered: u8,
    closing: Option<Closing>,
    /// Nothing is sent to the target before this instant (a refused request that sent nothing).
    held_until: Option<Instant>,
    /// A suppressed tester-present answer may still arrive until this instant.
    maintain_after: Option<Instant>,
    /// A signal that stayed unanswered is not repeated inside the late window.
    read_after: HashMap<String, Instant>,
    isolated_closes: u8,
    isolated_next: Option<Instant>,
    capacity_limited: bool,
}

impl Slot {
    fn new(key: &Key) -> Self {
        Self {
            key: key.clone(),
            standing: Standing::Idle,
            failures: 0,
            qualified: false,
            canary: None,
            canary_check: None,
            unanswered: 0,
            closing: None,
            held_until: None,
            maintain_after: None,
            read_after: HashMap::new(),
            isolated_closes: 0,
            isolated_next: None,
            capacity_limited: false,
        }
    }

    pub(crate) fn key(&self) -> &Key {
        &self.key
    }

    pub(crate) fn standing(&self) -> Standing {
        self.standing
    }

    pub(crate) fn failures(&self) -> u8 {
        self.failures
    }

    pub(crate) fn capacity_limited(&self) -> bool {
        self.capacity_limited
    }

    pub(crate) fn closing(&self) -> bool {
        self.closing.is_some()
    }

    /// The target counts against the session limit while it holds or is cleaning up a session.
    fn held(&self) -> bool {
        self.standing == Standing::Active || self.closing.is_some()
    }

    fn blocked(&self, now: Instant) -> bool {
        self.held_until.is_some_and(|until| now < until)
    }

    fn forget_session(&mut self) {
        self.qualified = false;
        self.canary = None;
        self.canary_check = None;
        self.unanswered = 0;
    }

    /// A failed attempt of the episode: back off 2 s, then 4 s; the third ends the episode with a cool-down.
    fn fail(&mut self, now: Instant) {
        self.failures = self.failures.saturating_add(1);
        self.standing = match BACKOFF.get(usize::from(self.failures) - 1) {
            Some(wait) => Standing::Retry(now + *wait),
            None => Standing::CoolDown(now + COOL_DOWN),
        };
    }
}

/// The next vehicle request (one at a time) or the instant to wake up.
#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) enum Step {
    Maintain(Key),
    Close(Key),
    Activate(Key),
    Read { key: Key, signal: String },
    Idle(Option<Instant>),
}

/// How an answered or unanswered session read counts (ADR 0006 section 6).
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum ReadResult {
    Positive,
    Nrc(u8),
    Unanswered,
}

/// What a read means, for the planner and the display.
#[derive(Debug, Default, Eq, PartialEq)]
pub(crate) struct ReadNote {
    /// `value`, `unsupported`, `restricted`, `busy`, `rejected`, `unanswered`, `session_lost` or
    /// `pending_canary`.
    pub(crate) effect: &'static str,
    /// A `31` decided by the canary read: the earlier signal and `signal_only` or `session_lost`.
    pub(crate) resolved: Option<(String, &'static str)>,
}

#[derive(Default)]
pub(crate) struct Scheduler {
    slots: Vec<Slot>,
    costs: VecDeque<Duration>,
    /// Duration of the latest read: no burst runs into another target's maintenance.
    read_cost: Duration,
    burst: Option<(Key, u8)>,
}

impl Scheduler {
    pub(crate) fn slots(&self) -> &[Slot] {
        &self.slots
    }

    pub(crate) fn held_count(&self) -> usize {
        self.slots.iter().filter(|slot| slot.held()).count()
    }

    /// Targets whose session activation ended definitively, with the refusing code.
    pub(crate) fn refused(&self) -> impl Iterator<Item = (&Key, u8)> {
        self.slots.iter().filter_map(|slot| match slot.standing {
            Standing::Refused(nrc) => Some((&slot.key, nrc)),
            _ => None,
        })
    }

    fn slot_index(&mut self, key: &Key) -> usize {
        match self.slots.iter().position(|slot| &slot.key == key) {
            Some(index) => index,
            None => {
                self.slots.push(Slot::new(key));
                self.slots.len() - 1
            }
        }
    }

    fn slot(&mut self, key: &Key) -> &mut Slot {
        let index = self.slot_index(key);
        &mut self.slots[index]
    }

    pub(crate) fn pending_return(&mut self, key: &Key, now: Instant) {
        self.slot(key).closing = Some(Closing {
            then: Then::Idle,
            attempts: 1,
            at: now,
        });
    }

    fn mean_cost(&self) -> Option<Duration> {
        let count = u32::try_from(self.costs.len())
            .ok()
            .filter(|count| *count > 0)?;
        Some(self.costs.iter().sum::<Duration>() / count)
    }

    /// Admission of one more session (REQ-040.11): fewer than 3, and, once one is held, one maintenance cost
    /// has been measured and their average stays within the budget.
    fn admits(&self) -> bool {
        let held = self.held_count();
        held == 0
            || (held < MAX_SESSIONS && self.mean_cost().is_some_and(|mean| mean <= COST_BUDGET))
    }

    /// A maintenance cost: the duration of a header switch plus tester present (REQ-040.11).
    pub(crate) fn cost(&mut self, cost: Duration) {
        self.costs.push_back(cost);
        if self.costs.len() > COST_WINDOW {
            self.costs.pop_front();
        }
    }

    /// The next request. Order (ADR 0006 section 4): due maintenance with the earliest deadline, a close, an
    /// activation of a needed target, the due read with the lowest priority number, otherwise idle.
    pub(crate) fn decide(&mut self, now: Instant, register: &Register, demand: &[Demand]) -> Step {
        for wanted in demand {
            self.slot_index(&wanted.key);
        }
        for slot in &mut self.slots {
            slot.capacity_limited = false;
            if matches!(slot.standing, Standing::CoolDown(until) if until <= now) {
                slot.standing = Standing::Idle;
                slot.failures = 0;
            }
            let isolated = register
                .entry(&slot.key.0, &slot.key.1)
                .is_some_and(|entry| entry.is_isolated());
            if isolated {
                slot.closing = None;
                if slot.standing == Standing::Active {
                    slot.standing = Standing::Idle;
                    slot.forget_session();
                }
                slot.isolated_next
                    .get_or_insert(now + ISOLATED_CLOSE_INTERVAL);
            } else {
                slot.isolated_next = None;
                slot.isolated_closes = 0;
            }
        }
        let demanded = |key: &Key| demand.iter().find(|wanted| &wanted.key == key);

        // (1) Due maintenance, earliest deadline first. A deadline still ahead gets nothing: tester present is
        // never continuous and never earlier than the period after the previous activation or tester present.
        let due = self
            .slots
            .iter()
            .filter_map(|slot| {
                let deadline = Self::deadline(slot, register, now)?;
                (deadline <= now).then_some((deadline, &slot.key))
            })
            .min();
        if let Some((_, key)) = due {
            let key = key.clone();
            if self.burst.as_ref().is_some_and(|(burst, _)| burst != &key) {
                self.burst = None;
            }
            return Step::Maintain(key);
        }

        // (2) A close: a pending clean-up first, then a session no goal needs, then a bounded attempt for an
        // isolated target.
        let pending = self
            .slots
            .iter()
            .filter(|slot| !slot.blocked(now))
            .filter_map(|slot| slot.closing.as_ref().map(|closing| (closing.at, &slot.key)))
            .filter(|(at, _)| *at <= now)
            .min_by_key(|(at, _)| *at)
            .map(|(_, key)| key.clone());
        if let Some(key) = pending {
            self.burst = None;
            return Step::Close(key);
        }
        for slot in &mut self.slots {
            let unneeded = slot.standing == Standing::Active
                && slot.closing.is_none()
                && !slot.blocked(now)
                && !demanded(&slot.key).is_some_and(Demand::needs_session);
            if unneeded {
                slot.closing = Some(Closing {
                    then: Then::Idle,
                    attempts: 0,
                    at: now,
                });
                self.burst = None;
                return Step::Close(slot.key.clone());
            }
        }
        if let Some(slot) = self.slots.iter().find(|slot| {
            !slot.blocked(now)
                && slot.isolated_closes < ISOLATED_CLOSES
                && slot.isolated_next.is_some_and(|next| next <= now)
        }) {
            self.burst = None;
            return Step::Close(slot.key.clone());
        }

        // (3) An activation of a needed, ready target. An overdue session is re-verified by a new `10 03`; a new
        // session is admitted only within the limit and the maintenance budget.
        let mut candidates: Vec<(u8, usize)> = Vec::new();
        let mut reverify: Vec<(u8, usize)> = Vec::new();
        let pending_close = self.slots.iter().any(|slot| slot.closing.is_some());
        for (index, slot) in self.slots.iter().enumerate() {
            if pending_close {
                continue;
            }
            let Some(wanted) = demanded(&slot.key).filter(|wanted| wanted.needs_session()) else {
                continue;
            };
            let isolated = register
                .entry(&slot.key.0, &slot.key.1)
                .is_some_and(|entry| entry.is_isolated());
            if slot.closing.is_some() || slot.blocked(now) || isolated {
                continue;
            }
            let priority = wanted
                .wants
                .iter()
                .map(|want| want.priority)
                .min()
                .unwrap_or(u8::MAX);
            match slot.standing {
                Standing::Active => {
                    let extended = register
                        .entry(&slot.key.0, &slot.key.1)
                        .is_some_and(|entry| entry.assumed_at(now) == Assumed::Extended);
                    if !extended {
                        reverify.push((priority, index));
                    }
                }
                Standing::Idle if wanted.first_pass_done => candidates.push((priority, index)),
                Standing::Retry(at) if wanted.first_pass_done && at <= now => {
                    candidates.push((priority, index));
                }
                _ => {}
            }
        }
        reverify.sort_by(|left, right| {
            (left.0, &self.slots[left.1].key).cmp(&(right.0, &self.slots[right.1].key))
        });
        if let Some((_, index)) = reverify.first() {
            self.burst = None;
            return Step::Activate(self.slots[*index].key.clone());
        }
        candidates.sort_by(|left, right| {
            (left.0, &self.slots[left.1].key).cmp(&(right.0, &self.slots[right.1].key))
        });
        if !candidates.is_empty() {
            if self.admits() {
                let (_, index) = candidates[0];
                self.burst = None;
                return Step::Activate(self.slots[index].key.clone());
            }
            for (_, index) in &candidates {
                self.slots[*index].capacity_limited = true;
            }
        }

        // (4) The due read with the lowest priority number, ties by earliest due.
        let mut reads: Vec<(u8, Instant, usize, String)> = Vec::new();
        for (index, slot) in self.slots.iter().enumerate() {
            let usable = slot.standing == Standing::Active
                && slot.closing.is_none()
                && !slot.blocked(now)
                && register
                    .entry(&slot.key.0, &slot.key.1)
                    .is_some_and(|entry| {
                        !entry.is_isolated() && entry.assumed_at(now) == Assumed::Extended
                    });
            if !usable {
                continue;
            }
            if let Some(canary) = slot.canary.as_ref().filter(|_| slot.canary_check.is_some()) {
                self.burst = None;
                return Step::Read {
                    key: slot.key.clone(),
                    signal: canary.clone(),
                };
            }
            let Some(wanted) = demanded(&slot.key) else {
                continue;
            };
            for want in &wanted.wants {
                let waiting = slot
                    .read_after
                    .get(&want.signal)
                    .is_some_and(|after| now < *after);
                if want.due <= now && !waiting {
                    reads.push((want.priority, want.due, index, want.signal.clone()));
                }
            }
        }
        reads.sort_by(|left, right| {
            (left.0, left.1, &self.slots[left.2].key).cmp(&(
                right.0,
                right.1,
                &self.slots[right.2].key,
            ))
        });
        if let Some(best) = reads.first() {
            let mut pick = best;
            if let Some((burst, count)) = &self.burst {
                let others_safe = self.slots.iter().all(|slot| {
                    &slot.key == burst
                        || Self::deadline(slot, register, now)
                            .is_none_or(|deadline| deadline > now + self.read_cost)
                });
                if *count < BURST_READS && others_safe {
                    if let Some(same) = reads
                        .iter()
                        .find(|read| &self.slots[read.2].key == burst && read.0 <= best.0)
                    {
                        pick = same;
                    }
                }
            }
            let key = self.slots[pick.2].key.clone();
            self.burst = Some(match self.burst.take() {
                Some((burst, count)) if burst == key && count < BURST_READS => (burst, count + 1),
                _ => (key.clone(), 1),
            });
            return Step::Read {
                key,
                signal: pick.3.clone(),
            };
        }

        // (5) Idle until the next due time.
        let mut next: Option<Instant> = None;
        let mut sooner = |at: Instant| {
            if at > now && next.is_none_or(|earliest| at < earliest) {
                next = Some(at);
            }
        };
        for slot in &self.slots {
            if let Some(deadline) = Self::deadline(slot, register, now) {
                sooner(deadline);
            }
            if let Some(closing) = &slot.closing {
                sooner(closing.at);
            }
            if let Some(until) = slot.held_until {
                sooner(until);
            }
            if let Some(isolated) = slot
                .isolated_next
                .filter(|_| slot.isolated_closes < ISOLATED_CLOSES)
            {
                sooner(isolated);
            }
            let needed = demanded(&slot.key).filter(|wanted| wanted.needs_session());
            match slot.standing {
                Standing::Retry(at) | Standing::CoolDown(at) if needed.is_some() => sooner(at),
                Standing::Active => {
                    for want in needed.iter().flat_map(|wanted| &wanted.wants) {
                        sooner(want.due);
                        if let Some(after) = slot.read_after.get(&want.signal) {
                            sooner(*after);
                        }
                    }
                }
                _ => {}
            }
        }
        self.burst = None;
        Step::Idle(next)
    }

    /// The maintenance deadline of a session the app assumes: 2 s after its last activation or tester present.
    /// A session overdue beyond the horizon is no longer assumed and is re-verified instead.
    fn deadline(slot: &Slot, register: &Register, now: Instant) -> Option<Instant> {
        if slot.standing != Standing::Active || slot.closing.is_some() || slot.blocked(now) {
            return None;
        }
        let entry = register.entry(&slot.key.0, &slot.key.1)?;
        if entry.is_isolated() || entry.assumed_at(now) != Assumed::Extended {
            return None;
        }
        let due = entry.maintained_at? + MAINTENANCE_PERIOD;
        Some(slot.maintain_after.map_or(due, |after| due.max(after)))
    }

    /// Nothing was sent (the transport refused the request): try the target again after the late window.
    pub(crate) fn skipped(&mut self, key: &Key, now: Instant) {
        self.slot(key).held_until = Some(now + REPEAT_WINDOW);
    }

    pub(crate) fn maintained(&mut self, key: &Key, at: Instant) {
        self.slot(key).maintain_after = Some(at + REPEAT_WINDOW);
    }

    /// A positive `50 03`. The failure sequence stays: only a qualifying read resets it.
    pub(crate) fn entered(&mut self, key: &Key) {
        let slot = self.slot(key);
        slot.standing = Standing::Active;
        slot.forget_session();
        slot.held_until = None;
    }

    /// A final negative answer to `10 03`: `22`, `37`, `92`, `93` are transient (the ECU stayed in default), any
    /// other code ends activation for this run.
    pub(crate) fn activation_refused(&mut self, key: &Key, nrc: u8, now: Instant) {
        let slot = self.slot(key);
        slot.forget_session();
        match nrc {
            0x22 | 0x37 | 0x92 | 0x93 => slot.fail(now),
            _ => slot.standing = Standing::Refused(nrc),
        }
    }

    /// No answer, NRC `21` or only `78` to `10 03`: the ECU may have entered the session. Clean up with at most
    /// two `10 01`; only a positive `50 01` starts the backoff.
    pub(crate) fn activation_unconfirmed(&mut self, key: &Key, now: Instant) {
        let slot = self.slot(key);
        slot.forget_session();
        slot.standing = Standing::Idle;
        slot.closing = Some(Closing {
            then: Then::Backoff,
            attempts: 0,
            at: now,
        });
    }

    /// `3E 80` answered `11`, `12` or `13`: close with `10 01`, then the target is refused for the run.
    pub(crate) fn keepalive_refused(&mut self, key: &Key, nrc: u8, now: Instant) {
        let slot = self.slot(key);
        slot.forget_session();
        slot.standing = Standing::Idle;
        slot.closing = Some(Closing {
            then: Then::Refuse(nrc),
            attempts: 0,
            at: now,
        });
    }

    /// Loss evidence: `3E 80` answered with anything but `11`, `12`, `13`. Re-activation follows.
    pub(crate) fn keepalive_lost(&mut self, key: &Key, now: Instant, register: &mut Register) {
        self.lose(key, now, register, true);
    }

    /// Session loss. Before any qualifying read since the latest `10 03` it is a failed attempt of the episode
    /// (correction 4); afterwards the target may be re-activated at once.
    fn lose(&mut self, key: &Key, now: Instant, register: &mut Register, evidence: bool) {
        if let Some(entry) = register.find_mut(&key.0, &key.1) {
            if evidence {
                entry.session_lost(now);
            } else {
                entry.unconfirmed();
            }
        }
        let slot = self.slot(key);
        let qualified = slot.qualified;
        slot.forget_session();
        if qualified {
            slot.standing = Standing::Retry(now);
        } else {
            slot.fail(now);
        }
    }

    /// A confirmed `50 01`. After an unconfirmed activation this is the failed attempt: the backoff starts here.
    pub(crate) fn closed(&mut self, key: &Key, now: Instant, register: &mut Register) {
        let slot = self.slot(key);
        let then = slot.closing.take().map(|closing| closing.then);
        slot.forget_session();
        slot.isolated_closes = 0;
        slot.isolated_next = None;
        slot.standing = Standing::Idle;
        match then {
            Some(Then::Backoff) => slot.fail(now),
            Some(Then::Refuse(nrc)) => {
                slot.standing = Standing::Refused(nrc);
                if let Some(entry) = register.find_mut(&key.0, &key.1) {
                    entry.refused(nrc);
                }
            }
            Some(Then::Idle) | None => {}
        }
    }

    /// A close without a positive `50 01`. The register isolates the target after the second; a silent one
    /// waits out the late window before the next attempt.
    pub(crate) fn close_failed(
        &mut self,
        key: &Key,
        now: Instant,
        silent: bool,
        register: &Register,
    ) {
        let isolated = register
            .entry(&key.0, &key.1)
            .is_some_and(|entry| entry.is_isolated());
        let slot = self.slot(key);
        match slot.closing.as_mut() {
            Some(closing) if !isolated && closing.attempts + 1 < CLOSE_ATTEMPTS => {
                closing.attempts += 1;
                closing.at = if silent { now + REPEAT_WINDOW } else { now };
            }
            Some(_) => {
                slot.closing = None;
                slot.standing = Standing::Idle;
                slot.forget_session();
                slot.isolated_next = Some(now + ISOLATED_CLOSE_INTERVAL);
            }
            None => {
                slot.isolated_closes = slot.isolated_closes.saturating_add(1);
                slot.isolated_next = Some(now + ISOLATED_CLOSE_INTERVAL);
            }
        }
    }

    /// One session-only DID read of an active target (the NRC table of ADR 0006 section 6).
    pub(crate) fn read(
        &mut self,
        key: &Key,
        signal: &str,
        result: ReadResult,
        now: Instant,
        cost: Duration,
        register: &mut Register,
    ) -> ReadNote {
        self.read_cost = cost;
        let slot = self.slot(key);
        let checking = slot
            .canary_check
            .clone()
            .filter(|_| slot.canary.as_deref() == Some(signal));
        let mut note = ReadNote::default();
        match result {
            ReadResult::Positive => {
                slot.qualified = true;
                slot.failures = 0;
                slot.unanswered = 0;
                slot.canary.get_or_insert_with(|| signal.to_owned());
                slot.read_after.remove(signal);
                if let Some(earlier) = checking {
                    slot.canary_check = None;
                    note.resolved = Some((earlier, "signal_only"));
                }
                note.effect = "value";
                if let Some(entry) = register.find_mut(&key.0, &key.1) {
                    entry.observed_extended(now);
                }
            }
            ReadResult::Unanswered => {
                slot.unanswered += 1;
                slot.read_after
                    .insert(signal.to_owned(), now + REPEAT_WINDOW);
                note.effect = "unanswered";
                if let Some(earlier) = checking {
                    note.resolved = Some((earlier, "session_lost"));
                    self.lose(key, now, register, false);
                } else if self.slot(key).unanswered >= 2 {
                    note.effect = "session_lost";
                    self.lose(key, now, register, false);
                }
            }
            ReadResult::Nrc(nrc) => {
                slot.unanswered = 0;
                if let Some(earlier) = checking {
                    // The canary itself failed: the session is lost, whatever the code.
                    note.effect = "session_lost";
                    note.resolved = Some((earlier, "session_lost"));
                    self.lose(key, now, register, true);
                    return note;
                }
                match nrc {
                    0x31 => match slot.canary.clone() {
                        None => note.effect = "unsupported",
                        Some(canary) if canary == signal => {
                            note.effect = "session_lost";
                            self.lose(key, now, register, true);
                        }
                        Some(_) => {
                            slot.canary_check = Some(signal.to_owned());
                            note.effect = "pending_canary";
                        }
                    },
                    0x33 => note.effect = "restricted",
                    0x21 | 0x22 | 0x92 | 0x93 => note.effect = "busy",
                    0x7E | 0x7F => {
                        note.effect = "session_lost";
                        self.lose(key, now, register, true);
                    }
                    _ => note.effect = "rejected",
                }
            }
        }
        note
    }
}
