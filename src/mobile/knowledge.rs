use crate::{
    ecu_identification::{
        EcuIdentificationPlan, IdentificationCandidate, IdentificationObservation,
        IdentificationResponseEvidence, IdentificationResultStatus,
    },
    ecu_identification_discovery::{decisive_identification_payload, status_for_nrc},
    effective_knowledge::{EffectiveVehicleKnowledge, ObservedEcuFacts},
    elm::{ReadEvidence, ReadEvidenceError},
    knowledge_db::{KnowledgeCatalog, KnowledgeDefinition, KnowledgeEcuTarget},
    signal_read::{
        decode, hardware_validation, signal_key, validation_label, Decoder, Evidence,
        SignalOutcome, SignalRoute,
    },
    topology::{
        AddressingContext, Confidence, Protocol, ProtocolContext, Provenance, RequestAddress,
        RequestTarget, RequestTargetEvidence, ResponderIdentity,
    },
};
use serde_json::{json, Value};
use std::time::Duration;

pub(super) const LEARNING_LIMIT: Duration = Duration::from_secs(120);
/// REQ-030.1
pub(super) const AVAILABILITY_LIMIT: Duration = Duration::from_secs(90);
pub(super) const PRESENCE_DID: u16 = 0xF187;

#[derive(Clone)]
pub(super) struct CandidateTarget {
    pub(super) id: String,
    pub(super) role: String,
    pub(super) manufacturer: String,
    pub(super) request_id: u16,
    pub(super) response_id: u16,
    pub(super) target: RequestTarget,
    pub(super) responder: ResponderIdentity,
    pub(super) provenance: Provenance,
}

impl CandidateTarget {
    fn from_catalog(target: &KnowledgeEcuTarget, repository: &str) -> Result<Self, String> {
        if target.request_id() > 0x7ff || target.response_id() > 0x7ff {
            return Err(format!(
                "Knowledge target {} is not an 11-bit CAN address",
                target.id()
            ));
        }
        let context = ProtocolContext::new(Protocol::Obd2, AddressingContext::Physical);
        let request = RequestTarget::concrete(
            context.clone(),
            RequestAddress::new("elm-header", format!("{:03X}", target.request_id())),
        );
        let responder =
            ResponderIdentity::address(context, format!("{:03X}", target.response_id()));
        let provenance = Provenance::new(
            format!("pinned ECU target {} from {repository}", target.id()),
            Confidence::Medium,
        )
        .map_err(|error| error.to_string())?;
        Ok(Self {
            id: target.id().to_owned(),
            role: target.role().to_owned(),
            manufacturer: target.manufacturer().to_ascii_lowercase(),
            request_id: target.request_id(),
            response_id: target.response_id(),
            target: request,
            responder,
            provenance,
        })
    }

    pub(super) fn request_evidence(&self) -> RequestTargetEvidence {
        RequestTargetEvidence::new(self.target.clone(), self.provenance.clone())
    }

    pub(super) fn elm_responder(&self) -> crate::elm::ResponderIdentity {
        crate::elm::ResponderIdentity::ElmHeader(format!("{:03X}", self.response_id))
    }

    fn context(&self) -> ProtocolContext {
        self.target.context().clone()
    }

    pub(super) fn header(&self) -> String {
        format!("{:03X}", self.request_id)
    }

    pub(super) fn response_header(&self) -> String {
        format!("{:03X}", self.response_id)
    }
}

pub(super) struct EcuState {
    pub(super) candidate: CandidateTarget,
    pub(super) present: bool,
    pub(super) identity: Vec<IdentificationObservation>,
}

pub(super) struct MobileKnowledge {
    pub(super) catalog: KnowledgeCatalog,
    pub(super) plan: EcuIdentificationPlan,
    pub(super) targets: Vec<EcuState>,
    pub(super) manufacturer: String,
}

impl MobileKnowledge {
    pub(super) fn embedded(manufacturer: &str) -> Result<Self, String> {
        let catalog = KnowledgeCatalog::embedded_pinned().map_err(|error| error.to_string())?;
        Self::new(catalog, manufacturer)
    }

    pub(super) fn new(catalog: KnowledgeCatalog, manufacturer: &str) -> Result<Self, String> {
        let manufacturer = manufacturer.to_ascii_lowercase();
        let targets = catalog
            .ecu_targets()
            .iter()
            .filter(|target| target.manufacturer().eq_ignore_ascii_case(&manufacturer))
            .map(|target| {
                Ok(EcuState {
                    candidate: CandidateTarget::from_catalog(target, catalog.pin().repository())?,
                    present: false,
                    identity: Vec::new(),
                })
            })
            .collect::<Result<Vec<_>, String>>()?;
        if targets.is_empty() {
            return Err(format!(
                "pinned Knowledge has no ECU targets for {manufacturer:?}"
            ));
        }
        let plan = EcuIdentificationPlan::from_catalog(&catalog)?;
        if !plan
            .candidates()
            .iter()
            .any(|candidate| candidate.did() == PRESENCE_DID)
        {
            return Err("pinned Knowledge has no standard F187 identification candidate".into());
        }
        Ok(Self {
            catalog,
            plan,
            targets,
            manufacturer,
        })
    }

    pub(super) fn presence_candidate(&self) -> &IdentificationCandidate {
        self.plan
            .candidates()
            .iter()
            .find(|candidate| candidate.did() == PRESENCE_DID)
            .expect("catalog plan was checked for the standard F187 candidate")
    }

    pub(super) fn candidate(&self, target_id: &str) -> Option<&CandidateTarget> {
        self.targets
            .iter()
            .find(|target| target.candidate.id == target_id)
            .map(|target| &target.candidate)
    }

    pub(super) fn record(&mut self, target_id: &str, observation: IdentificationObservation) {
        if let Some(target) = self
            .targets
            .iter_mut()
            .find(|target| target.candidate.id == target_id)
        {
            target.present |= observation_marks_presence(&target.candidate, &observation);
            target.identity.push(observation);
        }
    }

    pub(super) fn present_targets(&self) -> impl Iterator<Item = &EcuState> {
        self.targets.iter().filter(|target| {
            target.present
                && target.identity.iter().any(|observation| {
                    observation.status() == IdentificationResultStatus::Supported
                })
        })
    }

    pub(super) fn observations_json(&self) -> Value {
        json!({
            "knowledge_repository": self.catalog.pin().repository(),
            "knowledge_revision": self.catalog.pin().revision(),
            "vehicle_manufacturer": &self.manufacturer,
            "targets": self.targets.iter().map(target_json).collect::<Vec<_>>()
        })
    }

    pub(super) fn effective(&self) -> Result<EffectiveVehicleKnowledge, String> {
        EffectiveVehicleKnowledge::resolve(&self.catalog, self.present_targets().map(target_facts))
    }

    pub(super) fn signal_catalog(
        &self,
        can_read: impl Fn(&CandidateTarget, &KnowledgeDefinition) -> bool,
    ) -> Result<Vec<Value>, String> {
        let effective = self.effective()?;
        let mut signals = Vec::new();
        for ecu in effective.ecus() {
            let target = self
                .candidate(ecu.ecu_id())
                .ok_or_else(|| format!("effective ECU {} has no pinned target", ecu.ecu_id()))?;
            for resolution in ecu.semantics() {
                let Some(definition) = resolution.selected_definition(&self.catalog) else {
                    continue;
                };
                if definition.requires_extended_session() && !can_read(target, definition) {
                    continue;
                }
                signals.push(signal_json(target, definition));
            }
        }
        signals.sort_by(|left, right| {
            left["semantic"]
                .as_str()
                .cmp(&right["semantic"].as_str())
                .then_with(|| left["target_id"].as_str().cmp(&right["target_id"].as_str()))
        });
        Ok(signals)
    }

    pub(super) fn select_signal(
        &self,
        key: &str,
        route: &SignalRoute,
        can_read: impl Fn(&CandidateTarget, &KnowledgeDefinition) -> bool,
    ) -> Result<ResolvedDid, String> {
        let SignalRoute::Knowledge {
            semantic,
            target_id: only_target,
        } = route
        else {
            return Err(format!("not a Knowledge signal: {key}"));
        };
        let effective = self.effective()?;
        let mut found = Vec::new();
        for ecu in effective.ecus() {
            let Some(resolution) = ecu.semantic(semantic.as_str()) else {
                continue;
            };
            if only_target
                .as_deref()
                .is_some_and(|only| self.candidate(ecu.ecu_id()).is_none_or(|t| t.id != only))
            {
                continue;
            }
            let Some(definition) = resolution.selected_definition(&self.catalog) else {
                continue;
            };
            let target = self
                .candidate(ecu.ecu_id())
                .ok_or_else(|| format!("effective ECU {} has no pinned target", ecu.ecu_id()))?;
            if !definition.requires_extended_session() || can_read(target, definition) {
                found.push(resolved_did(target, definition));
            }
        }
        match found.len() {
            0 => Err(format!(
                "Knowledge signal is not applicable to an identified ECU: {key}"
            )),
            1 => Ok(found.remove(0)),
            _ => Err(format!(
                "Knowledge signal matches more than one identified ECU: {key}"
            )),
        }
    }

    pub(super) fn learning_candidates(&self) -> Result<Vec<ResolvedDid>, String> {
        let effective = self.effective()?;
        let mut candidates = Vec::new();
        for ecu in effective.ecus() {
            let target = self
                .candidate(ecu.ecu_id())
                .ok_or_else(|| format!("effective ECU {} has no pinned target", ecu.ecu_id()))?;
            for resolution in ecu.semantics() {
                let Some(definition) = resolution.selected_definition(&self.catalog) else {
                    continue;
                };
                if definition.requires_extended_session() {
                    candidates.push(resolved_did(target, definition));
                }
            }
        }
        candidates.sort_by(|left, right| {
            left.target_id
                .cmp(&right.target_id)
                .then_with(|| left.definition.id().cmp(right.definition.id()))
        });
        Ok(candidates)
    }

    pub(super) fn learning_candidate_count_for(&self, target_id: &str) -> Result<usize, String> {
        Ok(self
            .learning_candidates()?
            .iter()
            .filter(|candidate| candidate.target_id == target_id)
            .count())
    }

    pub(super) fn learning_candidates_for_target(
        &self,
        target_id: &str,
    ) -> Result<Vec<ResolvedDid>, String> {
        Ok(self
            .learning_candidates()?
            .into_iter()
            .filter(|candidate| candidate.target_id == target_id)
            .collect())
    }
}

pub(super) fn manufacturer_from_vin(vin: &str) -> Option<String> {
    let identity = crate::vin_identity::describe(vin);
    match identity.get("make_hint").and_then(Value::as_str) {
        Some("Volkswagen" | "Audi") => Some("vag".into()),
        _ => None,
    }
}

pub(super) struct ResolvedDid {
    pub(super) target_id: String,
    pub(super) candidate: CandidateTarget,
    pub(super) definition: KnowledgeDefinition,
}

fn resolved_did(target: &CandidateTarget, definition: &KnowledgeDefinition) -> ResolvedDid {
    ResolvedDid {
        target_id: target.id.clone(),
        candidate: target.clone(),
        definition: definition.clone(),
    }
}

fn target_facts(target: &EcuState) -> ObservedEcuFacts {
    ObservedEcuFacts::new(target.candidate.id.clone())
        .and_then(|facts| {
            facts.with_fact(
                crate::knowledge_db::FingerprintField::VehicleManufacturer,
                target.candidate.manufacturer.clone(),
            )
        })
        .and_then(|facts| {
            facts.with_fact(
                crate::knowledge_db::FingerprintField::EcuLogicalRole,
                target.candidate.role.clone(),
            )
        })
        .expect("pinned target ids and normalized fields are validated")
}

fn signal_json(target: &CandidateTarget, definition: &KnowledgeDefinition) -> Value {
    let id_parts = definition.id().split('.').collect::<Vec<_>>();
    let validation = hardware_validation(definition);
    json!({
        "semantic":definition.semantic(),
        "key":signal_key(definition.semantic(), &target.id),
        "definition_id":definition.id(),
        "target_id":target.id,
        "title":definition.description().unwrap_or(definition.semantic()),
        "ecu":target.role,
        "group":id_parts.get(2).copied().unwrap_or("Knowledge"),
        "unit":definition.unit().unwrap_or(""),
        "protocol":if definition.requires_extended_session() {"UDS"} else {"VW"},
        "supported":null,
        "validation":validation,
        "validation_label":validation_label(validation),
        "extended_session_required":definition.requires_extended_session()
    })
}

pub(super) fn target_json(target: &EcuState) -> Value {
    let identity = target
        .identity
        .iter()
        .filter(|observation| observation.status() == IdentificationResultStatus::Supported)
        .map(|observation| {
            json!({
                "semantic":observation.semantic(),
                "definition_id":observation.definition_id(),
                "did":observation_did(observation),
                "value":observation.value().map(<[u8]>::to_vec),
                "response":observation.responses().iter().find(|response| response.responder().and_then(ResponderIdentity::value).is_some_and(|value|value.eq_ignore_ascii_case(&target.candidate.response_header()))).map(|response|response.payload().to_vec())
            })
        })
        .collect::<Vec<_>>();
    json!({
        "target_id":target.candidate.id,
        "role":target.candidate.role,
        "manufacturer":target.candidate.manufacturer,
        "request_id":target.candidate.header(),
        "response_id":target.candidate.response_header(),
        "status":if target.present {"present"} else {"not_observed"},
        "absent":false,
        "identity":identity,
        "observations":target.identity.iter().map(identification_json).collect::<Vec<_>>()
    })
}

pub(super) fn identification_json(observation: &IdentificationObservation) -> Value {
    json!({
        "semantic":observation.semantic(),
        "definition_id":observation.definition_id(),
        "did":observation_did(observation),
        "request":observation.request(),
        "status":identification_status(observation.status()),
        "nrc":observation.nrc(),
        "value":observation.value(),
        "responses":observation.responses().iter().map(|response| json!({
            "responder":response.responder().and_then(ResponderIdentity::value),
            "payload":response.payload()
        })).collect::<Vec<_>>(),
        "errors":observation.errors()
    })
}

fn observation_did(observation: &IdentificationObservation) -> u16 {
    let request = observation.request();
    u16::from_be_bytes([request[1], request[2]])
}

fn observation_marks_presence(
    target: &CandidateTarget,
    observation: &IdentificationObservation,
) -> bool {
    observation_did(observation) == PRESENCE_DID
        && observation.responses().iter().any(|response| {
            response
                .responder()
                .and_then(ResponderIdentity::value)
                .is_some_and(|value| value.eq_ignore_ascii_case(&target.response_header()))
                && (response.payload().starts_with(&[0x62, 0xF1, 0x87])
                    || (response.payload().starts_with(&[0x7F, 0x22])
                        && response.payload().len() == 3))
        })
}

pub(super) fn identification_observation(
    catalog: &KnowledgeCatalog,
    target: &CandidateTarget,
    candidate: &IdentificationCandidate,
    result: Result<ReadEvidence, ReadEvidenceError>,
) -> Result<(IdentificationObservation, bool), String> {
    let definition = catalog
        .definition(candidate.definition_id())
        .ok_or_else(|| {
            format!(
                "identification definition {} is missing",
                candidate.definition_id()
            )
        })?;
    let mut responses = Vec::new();
    let mut errors = Vec::new();
    let (payload, response_observations, transport_error) = match result {
        Ok(read) => (Some(read.payload), read.observations, None),
        Err(error) => (None, error.observations, Some(error.error)),
    };
    for observation in response_observations {
        for response in observation.responses {
            let responder = response
                .responder
                .map(|value| ResponderIdentity::address(target.context(), value));
            responses.push(IdentificationResponseEvidence::new(
                responder,
                response.payload,
            ));
        }
    }
    if let Some(error) = transport_error {
        errors.push(error);
    }
    let (status, nrc, value) = match payload.as_deref() {
        None if errors
            .last()
            .is_some_and(|error| error.starts_with("conflicting responses")) =>
        {
            (IdentificationResultStatus::Malformed, None, None)
        }
        Some(response) if response.starts_with(&[0x7f, 0x22]) && response.len() == 3 => {
            (status_for_nrc(response[2]), Some(response[2]), None)
        }
        Some(response) => match definition.validate_response(response) {
            Ok(value) => (
                IdentificationResultStatus::Supported,
                None,
                Some(value.to_vec()),
            ),
            Err(error) => {
                errors.push(error);
                (IdentificationResultStatus::Malformed, None, None)
            }
        },
        None => {
            let error = errors
                .last()
                .cloned()
                .unwrap_or_else(|| "no response observed before request timeout".into());
            if errors.is_empty() {
                errors.push(error.clone());
            }
            let status = if error.to_ascii_lowercase().contains("timeout")
                || error.to_ascii_lowercase().contains("timed out")
            {
                IdentificationResultStatus::Timeout
            } else {
                IdentificationResultStatus::Unavailable
            };
            (status, None, None)
        }
    };
    let observation = IdentificationObservation::new(
        target.target.clone(),
        target.responder.clone(),
        candidate.semantic(),
        candidate.definition_id(),
        candidate.definition_version(),
        catalog.pin().repository(),
        catalog.pin().revision(),
        candidate.request_bytes(),
        status,
        responses,
        nrc,
        value,
        errors,
    )?;
    let present = observation_marks_presence(target, &observation);
    Ok((observation, present))
}

pub(super) fn target_from_catalog(
    catalog: &KnowledgeCatalog,
    target_id: &str,
) -> Result<CandidateTarget, String> {
    let target = catalog
        .ecu_targets()
        .iter()
        .find(|target| target.id() == target_id)
        .ok_or_else(|| format!("unknown pinned Knowledge ECU target: {target_id}"))?;
    CandidateTarget::from_catalog(target, catalog.pin().repository())
}

pub(super) fn replay_read(recorded: &Value, key: &str) -> Result<Value, String> {
    let catalog = KnowledgeCatalog::embedded_pinned().map_err(|error| error.to_string())?;
    require_revision(recorded, &catalog)?;
    let semantic = recorded
        .get("semantic")
        .and_then(Value::as_str)
        .ok_or("recording semantic missing")?;
    let definition_id = recorded
        .get("definition_id")
        .and_then(Value::as_str)
        .ok_or("Knowledge recording definition_id missing")?;
    let target_id = recorded
        .get("target_id")
        .and_then(Value::as_str)
        .ok_or("Knowledge recording target_id missing")?;
    let definition = catalog
        .definition(definition_id)
        .filter(|definition| definition.semantic() == semantic)
        .ok_or("recorded Knowledge definition does not match semantic")?;
    validate_applicability(&catalog, target_id, definition)?;
    let target = target_from_catalog(&catalog, target_id)?;
    if definition.requires_extended_session() {
        if let Some(smart) = recorded.get("smart_session") {
            // REQ-040.8: a Smart read states the validated target it was sent to and the state the app assumed.
            let text = |field: &str| smart.get(field).and_then(Value::as_str);
            if text("target") != Some(target.header().as_str())
                || text("responder") != Some(target.response_header().as_str())
                || text("assumed") != Some("extended")
                || !matches!(
                    text("observed"),
                    Some("never" | "default" | "extended" | "not_extended" | "refused")
                )
            {
                return Err(
                    "session-required Knowledge replay was not read in a Smart session of its ECU"
                        .into(),
                );
            }
        } else {
            let uds = recorded
                .get("uds")
                .ok_or("session-required Knowledge replay is missing read-time UDS state")?;
            if uds.get("state").and_then(Value::as_str) != Some("active")
                || uds.get("active").and_then(Value::as_bool) != Some(true)
                || uds.get("target").and_then(Value::as_str) != Some(target.header().as_str())
                || uds.get("responder").and_then(Value::as_str)
                    != Some(target.response_header().as_str())
                || !uds
                    .get("signals")
                    .and_then(Value::as_array)
                    .is_some_and(|signals| {
                        signals
                            .iter()
                            .any(|id| id.as_str() == Some(definition.id()))
                    })
            {
                return Err(
                    "session-required Knowledge replay was not read in its authorized ECU session"
                        .into(),
                );
            }
        }
    }
    let response = recorded_evidence_payload(recorded, &target, definition)?;
    let mut result = knowledge_outcome(
        key,
        &catalog,
        target_id,
        definition,
        response,
        recorded.get("error").and_then(Value::as_str),
    )
    .read_json(true)?;
    for field in [
        "observations",
        "uds",
        "smart_session",
        "uds_state_after_read",
        "uds_session_observations",
        "timestamp_ms",
    ] {
        if let Some(value) = recorded.get(field) {
            result[field] = value.clone();
        }
    }
    Ok(result)
}

pub(super) fn replay_learning(recorded: &Value) -> Result<Value, String> {
    let catalog = KnowledgeCatalog::embedded_pinned().map_err(|error| error.to_string())?;
    require_revision(recorded, &catalog)?;
    let results = recorded
        .get("results")
        .and_then(Value::as_array)
        .ok_or("learning recording results missing")?;
    let mut decoded = Vec::with_capacity(results.len());
    for result in results {
        require_revision(result, &catalog)?;
        let semantic = result
            .get("semantic")
            .and_then(Value::as_str)
            .ok_or("learning result semantic missing")?;
        let definition_id = result
            .get("definition_id")
            .and_then(Value::as_str)
            .ok_or("learning result definition_id missing")?;
        let target_id = result
            .get("target_id")
            .and_then(Value::as_str)
            .ok_or("learning result target_id missing")?;
        let definition = catalog
            .definition(definition_id)
            .filter(|definition| definition.semantic() == semantic)
            .ok_or("learning definition does not match semantic")?;
        if !definition.requires_extended_session() {
            return Err("learning accepts only session-flagged Knowledge definitions".into());
        }
        validate_applicability(&catalog, target_id, definition)?;
        let target = target_from_catalog(&catalog, target_id)?;
        let response = recorded_evidence_payload(result, &target, definition)?;
        decoded.push(
            knowledge_outcome(
                &signal_key(semantic, target_id),
                &catalog,
                target_id,
                definition,
                response,
                result.get("error").and_then(Value::as_str),
            )
            .learning_json(),
        );
    }
    Ok(json!({
        "knowledge_repository":catalog.pin().repository(),
        "knowledge_revision":catalog.pin().revision(),
        "results":decoded,
        "replay":true
    }))
}

pub(super) fn replay_discovery(recorded: &Value) -> Result<Value, String> {
    let catalog = KnowledgeCatalog::embedded_pinned().map_err(|error| error.to_string())?;
    require_revision(recorded, &catalog)?;
    let recorded_targets = recorded
        .get("targets")
        .and_then(Value::as_array)
        .ok_or("discovery recording targets missing")?;
    let plan = EcuIdentificationPlan::from_catalog(&catalog)?;
    let mut states = Vec::with_capacity(recorded_targets.len());
    let mut target_ids = std::collections::BTreeSet::new();
    for recorded_target in recorded_targets {
        let target_id = recorded_target
            .get("target_id")
            .and_then(Value::as_str)
            .ok_or("discovery result target_id missing")?;
        if !target_ids.insert(target_id) {
            return Err(format!("duplicate recorded ECU target: {target_id}"));
        }
        let candidate_target = target_from_catalog(&catalog, target_id)?;
        let input = recorded_target
            .get("observations")
            .and_then(Value::as_array)
            .ok_or("discovery result observations missing")?;
        let mut state = EcuState {
            candidate: candidate_target.clone(),
            present: false,
            identity: Vec::with_capacity(input.len()),
        };
        let mut definition_ids = std::collections::BTreeSet::new();
        for item in input {
            let definition_id = item
                .get("definition_id")
                .and_then(Value::as_str)
                .ok_or("discovery observation definition_id missing")?;
            if !definition_ids.insert(definition_id) {
                return Err(format!(
                    "duplicate ECU identification response for {definition_id}"
                ));
            }
            let request = item
                .get("request")
                .cloned()
                .ok_or("discovery observation request missing")?;
            let candidate = plan
                .candidates()
                .iter()
                .find(|candidate| candidate.definition_id() == definition_id)
                .ok_or("discovery observation is not a canonical identification candidate")?;
            if serde_json::from_value::<Vec<u8>>(request).map_err(|error| error.to_string())?
                != candidate.request_bytes()
            {
                return Err("discovery observation request does not match its definition".into());
            }
            let definition = catalog
                .definition(definition_id)
                .ok_or("discovery definition missing from pinned Knowledge")?;
            if item.get("semantic").and_then(Value::as_str) != Some(definition.semantic()) {
                return Err("discovery observation semantic does not match its definition".into());
            }
            let responses = item
                .get("responses")
                .and_then(Value::as_array)
                .ok_or("discovery observation responses missing")?;
            let replay = classify_replay_response(definition, &candidate_target, responses)?;
            let observation = IdentificationObservation::new(
                candidate_target.target.clone(),
                candidate_target.responder.clone(),
                candidate.semantic(),
                candidate.definition_id(),
                candidate.definition_version(),
                catalog.pin().repository(),
                catalog.pin().revision(),
                candidate.request_bytes(),
                replay.status,
                replay
                    .responses
                    .iter()
                    .map(|response| {
                        let responder =
                            response
                                .get("responder")
                                .and_then(Value::as_str)
                                .map(|value| {
                                    ResponderIdentity::address(candidate_target.context(), value)
                                });
                        let payload = response
                            .get("payload")
                            .cloned()
                            .map(|payload| {
                                serde_json::from_value::<Vec<u8>>(payload)
                                    .map_err(|error| error.to_string())
                            })
                            .transpose()?
                            .ok_or("discovery response payload missing")?;
                        Ok(IdentificationResponseEvidence::new(responder, payload))
                    })
                    .collect::<Result<Vec<_>, String>>()?,
                replay.nrc,
                replay.value,
                replay.error.into_iter().collect(),
            )?;
            state.present |= observation_marks_presence(&candidate_target, &observation);
            state.identity.push(observation);
        }
        states.push(state);
    }

    let manufacturer = recorded
        .get("vehicle_manufacturer")
        .and_then(Value::as_str)
        .or_else(|| {
            states
                .first()
                .map(|state| state.candidate.manufacturer.as_str())
        })
        .unwrap_or_default()
        .to_ascii_lowercase();
    let targets = states.iter().map(target_json).collect::<Vec<_>>();
    let signals = if manufacturer.is_empty() {
        Vec::new()
    } else {
        let mut knowledge = MobileKnowledge::new(catalog.clone(), &manufacturer)?;
        for state in states {
            if state.candidate.manufacturer != manufacturer {
                return Err("recorded ECU target does not match vehicle manufacturer".into());
            }
            if let Some(slot) = knowledge
                .targets
                .iter_mut()
                .find(|candidate| candidate.candidate.id == state.candidate.id)
            {
                *slot = state;
            }
        }
        knowledge.signal_catalog(|_, definition| !definition.requires_extended_session())?
    };
    Ok(json!({
        "knowledge_repository":catalog.pin().repository(),
        "knowledge_revision":catalog.pin().revision(),
        "vehicle_manufacturer":manufacturer,
        "targets":targets,
        "signals":signals,
        "replay":true
    }))
}

/// REQ-030.10: recomputes every entry of a recorded availability result from its recorded response.
pub(super) fn replay_availability(recorded: &Value) -> Result<Value, String> {
    let catalog = KnowledgeCatalog::embedded_pinned().map_err(|error| error.to_string())?;
    require_revision(recorded, &catalog)?;
    let entries = recorded
        .get("entries")
        .and_then(Value::as_array)
        .ok_or("availability recording entries missing")?;
    let mut decoded = Vec::with_capacity(entries.len());
    for entry in entries {
        let key = entry
            .get("key")
            .and_then(Value::as_str)
            .ok_or("availability entry key missing")?;
        let response: Option<Vec<u8>> = entry
            .get("response")
            .filter(|response| !response.is_null())
            .map(|response| serde_json::from_value(response.clone()))
            .transpose()
            .map_err(|error| error.to_string())?;
        let reason = entry.get("reason").and_then(Value::as_str);
        let target = entry.get("target").and_then(Value::as_str);
        let evidence = Evidence {
            response,
            error: reason.map(str::to_owned),
        };
        decoded.push(
            match (
                SignalRoute::of(key),
                entry.get("definition_id").and_then(Value::as_str),
            ) {
                (SignalRoute::Standard(request), _) => {
                    let mut outcome = decode(
                        key,
                        Decoder::Standard {
                            request,
                            source: "replay",
                        },
                        evidence,
                    );
                    outcome.target_id = target.map(str::to_owned);
                    outcome.sweep_entry()
                }
                (SignalRoute::Knowledge { .. }, Some(definition_id)) => {
                    let definition = catalog
                        .definition(definition_id)
                        .ok_or_else(|| format!("unknown Knowledge definition: {definition_id}"))?;
                    let target = target.ok_or("availability entry target missing")?;
                    decode(
                        key,
                        Decoder::Knowledge {
                            definition,
                            target_id: target,
                            pin: catalog.pin(),
                        },
                        evidence,
                    )
                    .sweep_entry()
                }
                // A read that failed before any ECU was addressed never had a definition.
                (SignalRoute::Knowledge { .. }, None) if evidence.response.is_none() => {
                    json!({"key":key,"target":target,"status":"not_answered",
                        "reason":evidence.error.as_deref().unwrap_or("no usable answer")})
                }
                (SignalRoute::Knowledge { .. }, None) => {
                    return Err("availability entry definition_id missing".into())
                }
            },
        );
    }
    let mut result = recorded.clone();
    result["entries"] = json!(decoded);
    result["replay"] = json!(true);
    Ok(result)
}

fn identification_status(status: IdentificationResultStatus) -> &'static str {
    match status {
        IdentificationResultStatus::Supported => "supported",
        IdentificationResultStatus::Unsupported => "unsupported",
        IdentificationResultStatus::NegativeResponse => "negative_response",
        IdentificationResultStatus::Unavailable => "unavailable",
        IdentificationResultStatus::Malformed => "malformed",
        IdentificationResultStatus::Timeout => "timeout",
        IdentificationResultStatus::TransportError => "transport_error",
        IdentificationResultStatus::NotProbed => "not_probed",
    }
}

fn recorded_evidence_payload(
    item: &Value,
    target: &CandidateTarget,
    definition: &KnowledgeDefinition,
) -> Result<Option<Vec<u8>>, String> {
    let request = item
        .get("request")
        .cloned()
        .ok_or("Knowledge recording request missing")?;
    if serde_json::from_value::<Vec<u8>>(request).map_err(|error| error.to_string())?
        != definition.operation().request_bytes()
    {
        return Err("recorded Knowledge request does not match its definition".into());
    }
    let observations = item
        .get("observations")
        .and_then(Value::as_array)
        .ok_or("Knowledge recording observations missing")?;
    let expected = target.response_header();
    let mut payloads = Vec::new();
    for observation in observations {
        let responses = observation
            .get("responses")
            .and_then(Value::as_array)
            .ok_or("Knowledge response observations missing")?;
        for response in responses {
            if response
                .get("responder")
                .and_then(Value::as_str)
                .is_some_and(|responder| responder.eq_ignore_ascii_case(&expected))
            {
                let payload = response
                    .get("payload")
                    .cloned()
                    .ok_or("Knowledge response payload missing")?;
                payloads.push(
                    serde_json::from_value::<Vec<u8>>(payload)
                        .map_err(|error| error.to_string())?,
                );
            }
        }
    }
    let payload_refs = payloads.iter().map(Vec::as_slice).collect::<Vec<_>>();
    let evidence = if payload_refs.is_empty() {
        None
    } else {
        Some(
            decisive_identification_payload(&payload_refs)
                .ok_or("conflicting Knowledge responses from the expected ECU")?
                .to_vec(),
        )
    };
    let recorded = item
        .get("response")
        .filter(|response| !response.is_null())
        .cloned()
        .map(|response| {
            serde_json::from_value::<Vec<u8>>(response).map_err(|error| error.to_string())
        })
        .transpose()?;
    if recorded != evidence {
        return Err("recorded Knowledge response does not match normalized ECU evidence".into());
    }
    Ok(evidence)
}

/// Ends the error of a recording whose Knowledge pin differs from the embedded one (REQ-041.10).
pub(super) const PIN_MISMATCH: &str = "does not match the embedded pin";

fn require_revision(recorded: &Value, catalog: &KnowledgeCatalog) -> Result<(), String> {
    let revision = recorded
        .get("knowledge_revision")
        .and_then(Value::as_str)
        .ok_or("recording knowledge_revision missing")?;
    if revision != catalog.pin().revision() {
        return Err(format!("recording Knowledge revision {PIN_MISMATCH}"));
    }
    let repository = recorded
        .get("knowledge_repository")
        .and_then(Value::as_str)
        .ok_or("recording knowledge_repository missing")?;
    if repository != catalog.pin().repository() {
        return Err(format!("recording Knowledge repository {PIN_MISMATCH}"));
    }
    Ok(())
}

fn validate_applicability(
    catalog: &KnowledgeCatalog,
    target_id: &str,
    definition: &KnowledgeDefinition,
) -> Result<(), String> {
    let target = target_from_catalog(catalog, target_id)?;
    let effective =
        EffectiveVehicleKnowledge::resolve(catalog, [target_facts_from_candidate(&target)?])?;
    let selected = effective
        .ecu(target_id)
        .and_then(|ecu| ecu.semantic(definition.semantic()))
        .and_then(|resolution| resolution.selected_definition_id());
    if selected != Some(definition.id()) {
        return Err("recorded Knowledge definition is not applicable to its ECU target".into());
    }
    Ok(())
}

fn target_facts_from_candidate(target: &CandidateTarget) -> Result<ObservedEcuFacts, String> {
    ObservedEcuFacts::new(target.id.clone())?
        .with_fact(
            crate::knowledge_db::FingerprintField::VehicleManufacturer,
            target.manufacturer.clone(),
        )?
        .with_fact(
            crate::knowledge_db::FingerprintField::EcuLogicalRole,
            target.role.clone(),
        )
}

struct ReplayIdentification {
    status: IdentificationResultStatus,
    nrc: Option<u8>,
    value: Option<Vec<u8>>,
    error: Option<String>,
    responses: Vec<Value>,
}

fn classify_replay_response(
    definition: &KnowledgeDefinition,
    target: &CandidateTarget,
    responses: &[Value],
) -> Result<ReplayIdentification, String> {
    let expected = target.response_header();
    let matching = responses
        .iter()
        .filter(|response| {
            response
                .get("responder")
                .and_then(Value::as_str)
                .is_some_and(|responder| responder.eq_ignore_ascii_case(&expected))
        })
        .cloned()
        .collect::<Vec<_>>();
    let payloads = matching
        .iter()
        .map(|response| {
            response
                .get("payload")
                .cloned()
                .ok_or_else(|| "discovery response payload missing".to_owned())
                .and_then(|payload| {
                    serde_json::from_value::<Vec<u8>>(payload).map_err(|error| error.to_string())
                })
        })
        .collect::<Result<Vec<_>, _>>()?;
    let payload_refs = payloads.iter().map(Vec::as_slice).collect::<Vec<_>>();
    if payload_refs.is_empty() {
        return Ok(ReplayIdentification {
            status: IdentificationResultStatus::Unavailable,
            nrc: None,
            value: None,
            error: Some("no response observed".into()),
            responses: responses.to_vec(),
        });
    }
    let Some(payload) = decisive_identification_payload(&payload_refs) else {
        return Ok(ReplayIdentification {
            status: IdentificationResultStatus::Malformed,
            nrc: None,
            value: None,
            error: Some("conflicting discovery responses from the expected ECU".into()),
            responses: matching,
        });
    };
    if payload.starts_with(&[0x7f, 0x22]) && payload.len() == 3 {
        return Ok(ReplayIdentification {
            status: status_for_nrc(payload[2]),
            nrc: Some(payload[2]),
            value: None,
            error: None,
            responses: matching,
        });
    }
    match definition.validate_response(payload) {
        Ok(value) => Ok(ReplayIdentification {
            status: IdentificationResultStatus::Supported,
            nrc: None,
            value: Some(value.to_vec()),
            error: None,
            responses: matching,
        }),
        Err(error) => Ok(ReplayIdentification {
            status: IdentificationResultStatus::Malformed,
            nrc: None,
            value: None,
            error: Some(error),
            responses: matching,
        }),
    }
}

pub(super) fn read_evidence_json(result: &Result<ReadEvidence, ReadEvidenceError>) -> Vec<Value> {
    let observations = match result {
        Ok(read) => &read.observations,
        Err(error) => &error.observations,
    };
    observations
        .iter()
        .map(|observation| {
            json!({
                "selected_responder":observation.selected_responder,
                "selection_error":observation.selection_error,
                "responses":observation.responses.iter().map(|response|json!({
                    "responder":response.responder,
                    "payload":response.payload
                })).collect::<Vec<_>>()
            })
        })
        .collect()
}

/// The Knowledge read of `resolved` decoded by the one signal-read module; its key is `<semantic>@<target>`.
pub(crate) fn knowledge_outcome(
    key: &str,
    catalog: &KnowledgeCatalog,
    target_id: &str,
    definition: &KnowledgeDefinition,
    response: Option<Vec<u8>>,
    error: Option<&str>,
) -> SignalOutcome {
    decode(
        key,
        Decoder::Knowledge {
            definition,
            target_id,
            pin: catalog.pin(),
        },
        Evidence {
            response,
            error: error.map(str::to_owned),
        },
    )
}

pub(super) fn read_outcome(
    catalog: &KnowledgeCatalog,
    resolved: &ResolvedDid,
    result: &Result<ReadEvidence, ReadEvidenceError>,
) -> SignalOutcome {
    knowledge_outcome(
        &signal_key(resolved.definition.semantic(), &resolved.target_id),
        catalog,
        &resolved.target_id,
        &resolved.definition,
        result.as_ref().ok().map(|read| read.payload.clone()),
        result.as_ref().err().map(|error| error.error.as_str()),
    )
}

pub(super) fn learning_result(
    catalog: &KnowledgeCatalog,
    resolved: &ResolvedDid,
    result: Result<ReadEvidence, ReadEvidenceError>,
) -> Value {
    let mut decoded = read_outcome(catalog, resolved, &result).learning_json();
    decoded["observations"] = json!(read_evidence_json(&result));
    decoded
}

/// The evidence fields a live read adds to its result next to the decoded outcome.
pub(super) fn read_extras(
    result: &Result<ReadEvidence, ReadEvidenceError>,
) -> serde_json::Map<String, Value> {
    let mut extras = serde_json::Map::new();
    extras.insert("observations".into(), json!(read_evidence_json(result)));
    extras.insert(
        "timestamp_ms".into(),
        json!(std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |elapsed| elapsed.as_millis())),
    );
    extras
}

pub(super) fn definition_read_request(
    resolved: &ResolvedDid,
) -> (
    KnowledgeDefinition,
    RequestTarget,
    crate::elm::ResponderIdentity,
) {
    (
        resolved.definition.clone(),
        resolved.candidate.target.clone(),
        resolved.candidate.elm_responder(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn catalog() -> KnowledgeCatalog {
        KnowledgeCatalog::embedded_pinned().unwrap()
    }

    #[test]
    fn req_024_1_effective_knowledge_selects_only_matching_default_definitions() {
        let catalog = catalog();
        let target = target_from_catalog(&catalog, "vag.ecu_target.7e0").unwrap();
        let effective = EffectiveVehicleKnowledge::resolve(
            &catalog,
            [target_facts_from_candidate(&target).unwrap()],
        )
        .unwrap();
        let ecu = effective.ecu("vag.ecu_target.7e0").unwrap();
        let normal = ecu.semantic("air.charge_limit_overcharge").unwrap();
        assert_eq!(
            normal.selected_definition_id(),
            Some("vag.ea189.air.charge_limit_overcharge")
        );
        let flagged = ecu.semantic("air.intercooler_outlet_temperature").unwrap();
        assert_eq!(
            flagged.selected_definition_id(),
            Some("vag.ea189_session.air.intercooler_outlet_temperature")
        );
        assert!(!catalog
            .definition(normal.selected_definition_id().unwrap())
            .unwrap()
            .requires_extended_session());
        assert!(catalog
            .definition(flagged.selected_definition_id().unwrap())
            .unwrap()
            .requires_extended_session());
        let raw_status = catalog.semantic("dpf.service_regeneration_status").unwrap();
        assert!(raw_status.unit().is_none());
        assert_eq!(signal_json(&target, raw_status)["unit"], "");
    }

    // REQ-023.7
    #[test]
    fn req_023_7_replay_busy_responses_before_final_response_match_live_classification() {
        let catalog = catalog();
        let definition = catalog
            .definition("uds.f187.manufacturer_spare_part_number")
            .unwrap();
        let target = CandidateTarget::from_catalog(
            catalog
                .ecu_targets()
                .iter()
                .find(|target| target.id() == "vag.ecu_target.7e0")
                .unwrap(),
            "frankherchet/obdentic-knowledge",
        )
        .unwrap();
        let reply = |payload: &[u8]| json!({"responder": "7E8", "payload": payload});
        let busy = [0x7f, 0x22, 0x21];

        let positive = classify_replay_response(
            definition,
            &target,
            &[
                reply(&busy),
                reply(&busy),
                reply(&[0x62, 0xf1, 0x87, b'A', b'B', b'C']),
            ],
        )
        .unwrap();
        let busy_then_nrc = classify_replay_response(
            definition,
            &target,
            &[reply(&busy), reply(&[0x7f, 0x22, 0x31])],
        )
        .unwrap();
        let only_busy = classify_replay_response(
            definition,
            &target,
            &[reply(&busy), reply(&busy), reply(&busy)],
        )
        .unwrap();
        let conflicting_final = classify_replay_response(
            definition,
            &target,
            &[
                reply(&busy),
                reply(&[0x62, 0xf1, 0x87, b'A', b'B', b'C']),
                reply(&[0x62, 0xf1, 0x87, b'X', b'Y', b'Z']),
            ],
        );

        assert_eq!(positive.status, IdentificationResultStatus::Supported);
        assert_eq!(positive.value.as_deref(), Some(&b"ABC"[..]));
        assert_eq!(positive.nrc, None);
        assert_eq!(positive.responses.len(), 3);
        assert_eq!(
            busy_then_nrc.status,
            IdentificationResultStatus::Unsupported
        );
        assert_eq!(busy_then_nrc.nrc, Some(0x31));
        assert_eq!(
            only_busy.status,
            IdentificationResultStatus::NegativeResponse
        );
        assert_eq!(only_busy.nrc, Some(0x21));
        assert_eq!(only_busy.value, None);
        assert_eq!(
            conflicting_final.unwrap().status,
            IdentificationResultStatus::Malformed
        );
    }

    // REQ-023.8
    #[test]
    fn req_023_8_replay_response_pending_before_final_response_match_live_classification() {
        let catalog = catalog();
        let definition = catalog
            .definition("uds.f187.manufacturer_spare_part_number")
            .unwrap();
        let target = CandidateTarget::from_catalog(
            catalog
                .ecu_targets()
                .iter()
                .find(|target| target.id() == "vag.ecu_target.7e0")
                .unwrap(),
            "frankherchet/obdentic-knowledge",
        )
        .unwrap();
        let reply = |payload: &[u8]| json!({"responder": "7E8", "payload": payload});
        let pending = [0x7f, 0x22, 0x78];
        let final_value = [0x62, 0xf1, 0x87, b'A', b'B', b'C'];

        let pending_then_positive =
            classify_replay_response(definition, &target, &[reply(&pending), reply(&final_value)])
                .unwrap();
        let pending_then_nrc = classify_replay_response(
            definition,
            &target,
            &[reply(&pending), reply(&[0x7f, 0x22, 0x31])],
        )
        .unwrap();
        let only_pending =
            classify_replay_response(definition, &target, &[reply(&pending), reply(&pending)])
                .unwrap();
        let mixed_busy_pending_positive = classify_replay_response(
            definition,
            &target,
            &[
                reply(&[0x7f, 0x22, 0x21]),
                reply(&pending),
                reply(&final_value),
            ],
        )
        .unwrap();

        assert_eq!(
            pending_then_positive.status,
            IdentificationResultStatus::Supported
        );
        assert_eq!(pending_then_positive.value.as_deref(), Some(&b"ABC"[..]));
        assert_eq!(pending_then_positive.nrc, None);
        assert_eq!(
            pending_then_nrc.status,
            IdentificationResultStatus::Unsupported
        );
        assert_eq!(pending_then_nrc.nrc, Some(0x31));
        assert_eq!(
            only_pending.status,
            IdentificationResultStatus::NegativeResponse
        );
        assert_eq!(only_pending.nrc, Some(0x78));
        assert_eq!(only_pending.value, None);
        assert_eq!(
            mixed_busy_pending_positive.status,
            IdentificationResultStatus::Supported
        );
        assert_eq!(
            mixed_busy_pending_positive.value.as_deref(),
            Some(&b"ABC"[..])
        );
    }
}
