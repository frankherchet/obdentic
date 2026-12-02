//! Offline inspection of the independent agent-session JSONL audit.
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fs::{self, File},
    io::{BufRead, BufReader, Read, Seek, SeekFrom},
    path::Path,
};

fn resolve_evidence(audit: &Path, evidence: &Value, live: bool) -> bool {
    let Some(reference) = evidence.get("recording_ref").and_then(Value::as_str) else {
        return false;
    };
    let source = Path::new(reference);
    if source.components().count() != 1
        || !matches!(
            source.components().next(),
            Some(std::path::Component::Normal(_))
        )
    {
        return false;
    }
    let source = audit.parent().unwrap_or(Path::new(".")).join(source);
    if live {
        return evidence["offset"]
            .as_u64()
            .zip(evidence["event_sha256"].as_str())
            .is_some_and(|(offset, hash)| resolve_live_event(&source, offset, hash));
    }
    let claims = match evidence.get("evidence") {
        None if evidence.get("source_sha256").is_none() => return source.is_file(),
        None => &[][..],
        Some(Value::Array(claims)) => claims.as_slice(),
        _ => return false,
    };
    let Some(expected_hash) = evidence.get("source_sha256").and_then(Value::as_str) else {
        return false;
    };
    let mut by_line: HashMap<u64, Vec<&Value>> = HashMap::new();
    let mut numbers = std::collections::HashSet::new();
    for claim in claims {
        let (Some(number), Some(line)) = (claim["number"].as_u64(), claim["event_line"].as_u64())
        else {
            return false;
        };
        if number == 0 || line <= 1 || !numbers.insert(number) {
            return false;
        }
        by_line.entry(line).or_default().push(claim);
    }
    if !fs::symlink_metadata(&source).is_ok_and(|m| m.is_file() && m.len() <= 64 * 1024 * 1024) {
        return false;
    }
    let Ok(file) = File::open(source) else {
        return false;
    };
    let mut reader = BufReader::new(file);
    let mut hash = Sha256::new();
    let mut line = Vec::new();
    let mut line_number = 0u64;
    loop {
        line.clear();
        let Ok(count) = reader.read_until(b'\n', &mut line) else {
            return false;
        };
        if count == 0 {
            break;
        }
        hash.update(&line);
        line_number += 1;
        if let Some(at_line) = by_line.remove(&line_number) {
            let Ok(event) = serde_json::from_slice::<Value>(&line) else {
                return false;
            };
            if event["type"] != "action"
                || at_line.into_iter().any(|claim| {
                    claim["offset_us"] != event["offset_us"] || claim["recorded_at"] != event["at"]
                })
            {
                return false;
            }
        }
    }
    by_line.is_empty() && format!("{:x}", hash.finalize()) == expected_hash
}

fn resolve_live_event(source: &Path, offset: u64, hash: &str) -> bool {
    let Some(previous) = offset.checked_sub(1) else {
        return false;
    };
    if !fs::symlink_metadata(source).is_ok_and(|meta| meta.is_file() && offset < meta.len()) {
        return false;
    }
    let Ok(mut file) = File::open(source) else {
        return false;
    };
    let mut separator = [0];
    if file.seek(SeekFrom::Start(previous)).is_err()
        || file.read_exact(&mut separator).is_err()
        || separator != *b"\n"
    {
        return false;
    }
    let mut line = Vec::new();
    if BufReader::new(file.take(2 * 1024 * 1024 + 1))
        .read_until(b'\n', &mut line)
        .is_err()
        || line.pop() != Some(b'\n')
        || format!("{:x}", Sha256::digest(&line)) != hash
    {
        return false;
    }
    serde_json::from_slice::<Value>(&line)
        .is_ok_and(|event| event["type"] == "action" && event["action"] == "assistant.tool")
}

/// Inspect only evidenced events; malformed or interrupted tails are never treated as complete.
pub fn inspect(path: &Path) -> Result<Value, String> {
    let bytes = fs::read(path).map_err(|_| "audit cannot be read".to_owned())?;
    let mut events = Vec::new();
    let mut session = None;
    let mut last_time = 0u64;
    let mut damaged = !bytes.is_empty() && !bytes.ends_with(b"\n");
    let mut open = HashMap::new();
    let mut ended = false;
    let mut diagnosis = Value::Null;
    let mut live = false;
    let mut references: Vec<Value> = Vec::new();
    for (expected, line) in (1u64..).zip(bytes.split_inclusive(|b| *b == b'\n')) {
        if !line.ends_with(b"\n") {
            break;
        }
        let event: Value = match serde_json::from_slice(&line[..line.len() - 1]) {
            Ok(v) => v,
            Err(_) => {
                damaged = true;
                break;
            }
        };
        let id = event.get("session_id").and_then(Value::as_str);
        let kind = event.get("type").and_then(Value::as_str);
        let mono = event.get("mono_ns").and_then(Value::as_u64);
        let valid = event.get("schema").and_then(Value::as_str) == Some("obdentic-agent-audit")
            && event.get("version").and_then(Value::as_u64) == Some(1)
            && event.get("seq").and_then(Value::as_u64) == Some(expected)
            && event.get("wall_ms").and_then(Value::as_u64).is_some()
            && mono.is_some_and(|m| m >= last_time)
            && id.is_some_and(|id| !id.is_empty() && session.as_deref().is_none_or(|s| s == id))
            && kind.is_some()
            && event.get("data").is_some_and(Value::is_object)
            && !ended
            && (expected != 1 || kind == Some("session_start"));
        if !valid {
            damaged = true;
            break;
        }
        if session.is_none() {
            session = id.map(str::to_owned);
            live = event["data"]["runtime_version"] == "live-diagnosis-v1";
        }
        last_time = mono.unwrap();
        let kind = kind.unwrap();
        let key = match kind {
            "request_intent" | "request_dispatched" | "request_end" => {
                event.get("request_id").and_then(Value::as_str)
            }
            "tool_intent" | "tool_dispatched" | "tool_end" => {
                event.get("tool_call_id").and_then(Value::as_str)
            }
            _ => None,
        };
        if matches!(kind, "request_intent" | "tool_intent") {
            if let Some(key) = key {
                if open
                    .insert((kind == "tool_intent", key.to_owned()), false)
                    .is_some()
                {
                    damaged = true;
                    break;
                }
            } else {
                damaged = true;
                break;
            }
        } else if matches!(kind, "request_dispatched" | "tool_dispatched") {
            if let Some(key) = key {
                if let Some(dispatched) = open.get_mut(&(kind == "tool_dispatched", key.to_owned()))
                {
                    if *dispatched {
                        damaged = true;
                        break;
                    }
                    *dispatched = true;
                } else {
                    damaged = true;
                    break;
                }
            } else {
                damaged = true;
                break;
            }
        } else if matches!(kind, "request_end" | "tool_end") {
            if let Some(key) = key {
                if open.remove(&(kind == "tool_end", key.to_owned())).is_none() {
                    damaged = true;
                    break;
                }
            } else {
                damaged = true;
                break;
            }
        } else if kind == "session_end" {
            ended = true;
            diagnosis = event["data"]
                .get("diagnosis_status")
                .cloned()
                .unwrap_or(Value::Null);
        }
        let data = &event["data"];
        let evidence = data.get("evidence_ref").cloned().or_else(|| {
            data.get("recording_ref")
                .and_then(Value::as_str)
                .map(|reference| json!({"recording_ref": reference}))
        });
        if let Some(evidence) = evidence {
            // Repeated tool results point at the same immutable recording and mapping.
            let resolved = references
                .iter()
                .find(|r| r["evidence_ref"] == evidence)
                .map_or_else(
                    || resolve_evidence(path, &evidence, live),
                    |r| r["status"] == "resolved",
                );
            references.push(json!({"seq": expected, "evidence_ref": evidence,
                "status": if resolved { "resolved" } else { "unresolved" }}));
        }
        events.push(event);
    }
    let last = events.last().and_then(|e| e["type"].as_str());
    let complete = ended && open.is_empty() && !damaged;
    Ok(json!({
        "audit_status": if complete { "complete" } else { "incomplete" },
        "diagnosis_status": diagnosis,
        "last_evidenced_action": last,
        "dispatch_status": if open.is_empty() { "not_applicable" } else if open.values().all(|sent| *sent) { "dispatched" } else { "unknown" },
        "events": events,
        "source_references": references,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_evidence_requires_the_original_source_and_recorded_event() {
        let dir = std::env::temp_dir().join(format!("obdentic-evidence-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let source = dir.join("capture.jsonl");
        let audit = dir.join("audit.jsonl");
        let original =
            b"{\"type\":\"session\"}\n{\"type\":\"action\",\"at\":123,\"offset_us\":42}\n";
        fs::write(&source, original).unwrap();
        let mut reference = json!({"recording_ref":"capture.jsonl",
            "source_sha256":format!("{:x}", Sha256::digest(original)),
            "evidence":[{"number":1,"event_line":2,"offset_us":42,"recorded_at":123}]});
        assert!(resolve_evidence(&audit, &reference, false));
        reference["evidence"][0]["event_line"] = json!(3);
        assert!(!resolve_evidence(&audit, &reference, false));
        reference["evidence"][0]["event_line"] = json!(2);
        reference["evidence"][0]["offset_us"] = json!(43);
        assert!(!resolve_evidence(&audit, &reference, false));
        reference["evidence"][0]["offset_us"] = json!(42);
        fs::write(&source, b"{\"type\":\"session\",\"other\":true}\n{\"type\":\"action\",\"at\":123,\"offset_us\":42}\n").unwrap();
        assert!(!resolve_evidence(&audit, &reference, false));
        fs::remove_file(source).unwrap();
        fs::remove_dir(dir).unwrap();
    }

    #[test]
    fn req_051_1_live_reference_requires_exact_capture_line() {
        let dir =
            std::env::temp_dir().join(format!("obdentic-live-evidence-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let source = dir.join("capture.jsonl");
        let audit = dir.join("audit.jsonl");
        let header = "{\"type\":\"session\",\"name\":\"Prüfung\"}\n";
        let action =
            "{\"type\":\"action\",\"action\":\"assistant.tool\",\"result\":{\"value\":10}}";
        fs::write(&source, format!("{header}{action}\n")).unwrap();
        let mut reference = json!({
            "recording_ref": "capture.jsonl",
            "offset": header.len(),
            "event_sha256": format!("{:x}", Sha256::digest(action.as_bytes())),
        });
        assert!(resolve_evidence(&audit, &reference, true));
        reference["offset"] = json!(header.len() + 1);
        assert!(!resolve_evidence(&audit, &reference, true));
        reference["offset"] = json!(header.len());
        let hash = reference
            .as_object_mut()
            .unwrap()
            .remove("event_sha256")
            .unwrap();
        assert!(!resolve_evidence(&audit, &reference, true));
        reference["event_sha256"] = hash;
        fs::write(&source, format!("{header}{}\n", action.replace("10", "20"))).unwrap();
        assert!(!resolve_evidence(&audit, &reference, true));
        fs::remove_dir_all(dir).unwrap();
    }
}
