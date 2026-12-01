//! REQ-040.3/.6/.12: one entry per validated target, keyed by request address and responder. The manual
//! Diagnose session and the Smart owner write the same entries; they never hold entries at the same time.

use std::{ops::Deref, time::Duration, time::Instant};

/// More than this since the last activation or tester present makes an extended assumption unconfirmed.
pub(crate) const ASSUMPTION_HORIZON: Duration = Duration::from_secs(4);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Owner {
    Manual,
    Smart,
}

impl Owner {
    pub(crate) const fn as_str(self) -> &'static str {
        match self {
            Self::Manual => "manual",
            Self::Smart => "smart",
        }
    }
}

/// What an attributed response from the target showed. Only a response changes it.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Observed {
    Never,
    Default,
    Extended,
    /// A session-only DID or tester present was answered as if the session had ended (ADR 0006 section 6).
    NotExtended,
    Refused(u8),
}

impl Observed {
    pub(crate) const fn as_str(self) -> &'static str {
        match self {
            Self::Never => "never",
            Self::Default => "default",
            Self::Extended => "extended",
            Self::NotExtended => "not_extended",
            Self::Refused(_) => "refused",
        }
    }
}

/// The app's decision about the target's session, not an ECU observation.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Assumed {
    Default,
    Extended,
    Unconfirmed,
}

impl Assumed {
    pub(crate) const fn as_str(self) -> &'static str {
        match self {
            Self::Default => "default",
            Self::Extended => "extended",
            Self::Unconfirmed => "unconfirmed",
        }
    }
}

/// Target-local standing. Only an unconfirmed return to the default session isolates a target: no reads and
/// no further activation, only bounded close attempts.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Isolation {
    Open,
    ReturnUnconfirmed,
}

impl Isolation {
    pub(crate) const fn as_str(self) -> &'static str {
        match self {
            Self::Open => "open",
            Self::ReturnUnconfirmed => "return_unconfirmed",
        }
    }
}

/// `10 01` attempts per close (REQ-040.6).
const MAX_RETURN_ATTEMPTS: u8 = 2;

#[derive(Clone, Debug)]
pub(crate) struct SessionEntry {
    pub(crate) target: String,
    pub(crate) responder: String,
    pub(crate) owner: Owner,
    pub(crate) observed: Observed,
    pub(crate) observed_at: Option<Instant>,
    pub(crate) assumed: Assumed,
    pub(crate) maintained_at: Option<Instant>,
    pub(crate) isolation: Isolation,
    return_failures: u8,
    pub(crate) smart_target: Option<(
        crate::topology::RequestTarget,
        crate::elm::ResponderIdentity,
    )>,
    pub(crate) return_after: Option<Instant>,
}

impl SessionEntry {
    fn new(target: &str, responder: &str, owner: Owner) -> Self {
        Self {
            target: target.to_owned(),
            responder: responder.to_owned(),
            owner,
            observed: Observed::Never,
            observed_at: None,
            assumed: Assumed::Unconfirmed,
            maintained_at: None,
            isolation: Isolation::Open,
            return_failures: 0,
            smart_target: None,
            return_after: None,
        }
    }

    fn matches(&self, target: &str, responder: &str) -> bool {
        self.target.eq_ignore_ascii_case(target) && self.responder.eq_ignore_ascii_case(responder)
    }

    pub(crate) fn nrc(&self) -> Option<u8> {
        match self.observed {
            Observed::Refused(nrc) => Some(nrc),
            _ => None,
        }
    }

    pub(crate) fn is_isolated(&self) -> bool {
        self.isolation != Isolation::Open
    }

    pub(crate) fn return_pending(&self) -> bool {
        self.owner == Owner::Smart && self.return_failures > 0 && !self.is_isolated()
    }

    /// The assumption after the 4 s horizon: an overdue extended session is unconfirmed (REQ-040.2).
    pub(crate) fn assumed_at(&self, now: Instant) -> Assumed {
        match (self.assumed, self.maintained_at) {
            (Assumed::Extended, Some(at))
                if now.saturating_duration_since(at) > ASSUMPTION_HORIZON =>
            {
                Assumed::Unconfirmed
            }
            (assumed, _) => assumed,
        }
    }

    pub(crate) fn activation_started(&mut self) {
        self.assumed = Assumed::Unconfirmed;
    }

    pub(crate) fn activated(&mut self, observed_at: Instant, maintained_at: Instant) {
        self.observed = Observed::Extended;
        self.observed_at = Some(observed_at);
        self.assumed = Assumed::Extended;
        self.maintained_at = Some(maintained_at);
    }

    /// A confirmed `50 01` also clears isolation and the failed-attempt count.
    pub(crate) fn returned_to_default(&mut self) {
        self.observed = Observed::Default;
        self.observed_at = Some(Instant::now());
        self.assumed = Assumed::Default;
        self.return_failures = 0;
        self.return_after = None;
        self.isolation = Isolation::Open;
    }

    /// A final activation refusal is an observation, not isolation: Smart may retry later.
    pub(crate) fn refused(&mut self, nrc: u8) {
        self.observed = Observed::Refused(nrc);
        self.observed_at = Some(Instant::now());
        self.assumed = Assumed::Default;
    }

    pub(crate) fn maintained(&mut self, at: Instant) {
        self.maintained_at = Some(at);
    }

    /// A positive answer of a session-only DID shows the extended session (ADR 0006 section 1). It renews
    /// nothing: reads never keep a session alive (REQ-040.2).
    pub(crate) fn observed_extended(&mut self, at: Instant) {
        self.observed = Observed::Extended;
        self.observed_at = Some(at);
    }

    /// Loss evidence (an NRC that only a default session gives): the session is observed ended and no longer
    /// assumed, so it is re-verified by a new `10 03`.
    pub(crate) fn session_lost(&mut self, at: Instant) {
        self.observed = Observed::NotExtended;
        self.observed_at = Some(at);
        self.assumed = Assumed::Unconfirmed;
    }

    pub(crate) fn unconfirmed(&mut self) {
        self.assumed = Assumed::Unconfirmed;
    }

    /// A close (`10 01`) without positive `50 01`. Two failed attempts isolate the target (ADR 0006 section 3).
    pub(crate) fn return_failed(&mut self) {
        self.assumed = Assumed::Unconfirmed;
        self.return_failures = self.return_failures.saturating_add(1);
        if self.return_failures >= MAX_RETURN_ATTEMPTS {
            self.isolation = Isolation::ReturnUnconfirmed;
        }
    }
}

#[derive(Default)]
pub(crate) struct Register {
    entries: Vec<SessionEntry>,
}

impl Deref for Register {
    type Target = [SessionEntry];

    fn deref(&self) -> &[SessionEntry] {
        &self.entries
    }
}

impl Register {
    pub(crate) fn entry(&self, target: &str, responder: &str) -> Option<&SessionEntry> {
        self.entries
            .iter()
            .find(|entry| entry.matches(target, responder))
    }

    pub(crate) fn find_mut(&mut self, target: &str, responder: &str) -> Option<&mut SessionEntry> {
        self.entries
            .iter_mut()
            .find(|entry| entry.matches(target, responder))
    }

    /// The entry of this target for `owner`. Entries still assumed extended or unconfirmed under the other
    /// owner refuse the claim; settled default entries change owner.
    pub(crate) fn claim(
        &mut self,
        target: &str,
        responder: &str,
        owner: Owner,
    ) -> Result<&mut SessionEntry, String> {
        if self
            .entries
            .iter()
            .any(|entry| entry.owner != owner && entry.assumed != Assumed::Default)
        {
            return Err("the manual and the Smart owner never hold sessions together".into());
        }
        for entry in &mut self.entries {
            entry.owner = owner;
        }
        let index = match self
            .entries
            .iter()
            .position(|entry| entry.matches(target, responder))
        {
            Some(index) => index,
            None => {
                self.entries
                    .push(SessionEntry::new(target, responder, owner));
                self.entries.len() - 1
            }
        };
        Ok(&mut self.entries[index])
    }

    /// Shared uncertainty: no entry's assumption can be trusted (REQ-040.6).
    pub(crate) fn mark_all_unconfirmed(&mut self) {
        for entry in &mut self.entries {
            entry.unconfirmed();
        }
    }
}
