---
title: Finish bundled hardware acceptance
type: todo
created: 2026-10-23
updated: 2026-12-21
---

Real-vehicle acceptance stays open in issue #178. Do not assume the adapter and vehicle are available; ask before any live session.

Confirmed on the vehicle by 2026-11-12: VIN record, PID 0xA6 not advertised (expected for EA189), export and pull, auto-reconnect, Firebase updates, automatic `…-live-auto.jsonl` with handshake, the availability check and default-session learning, Knowledge oil temperature and DPF values in Live, sealed and exported app logs, BLE abort with stack trace and GATT status, and F187 identification on the engine ECU (#85 comment). Removed experimental jobs (#230) stay removed.

Confirmed 2026-12-13 (drives 11-24 … 12-13): F192 from 74F (#283); first DPF regeneration observed on 12-10. `dpf.field_regeneration_request_status` stays 0 during a regeneration, so it is not an indicator. Oil raw 0x0DC4 (79.3 °C) is also a normal reading, so REQ-060 marks a time window instead of the raw value.

Confirmed 2026-12-21 (drives 12-16 and 12-19, v0.6.6): transition marking (REQ-060), 10-minute idle disconnect (REQ-037.4), no repeated stack traces (REQ-029.9). New bug #429: one recording and sealed log per failed retry at the parked car; needs an owner decision. #293 was closed without a reference tool (none available).

Private summaries: `evidence/phone/ANALYSE-*.md` in the main checkout.

**Next step:** on a coming drive, with explicit user confirmation: values from #427 (torque reduction, exhaust sensor 2), the availability check with a cold engine, and a warm idle with rail pressure. The thermostat probably opens too early (coolant never above 82 °C, radiator outlet follows from about 75 °C); this is a suspicion, not proof. Then pull with `tools/pull-recordings.sh` and report on #178. Keep evidence private. Delete this memo when #178 and #85 hardware acceptance are complete.
