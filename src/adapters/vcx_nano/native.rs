// SPDX-License-Identifier: MPL-2.0
//! Hardware-independent native CANdi -> Nano driver protocol core.
//! No adapter is opened here. The caller owns USB and must report its exact
//! write outcome. USB acceptance models OEM software-loopback semantics only;
//! diagnostic success still requires a fresh ECU response through guest firmware.
use crate::{
    can_adapter::{electrical_route, CompletionSource, Event},
    candi_cpu::{CanFrame, CanTransmission},
    nano_channel::RawCan,
    nano_usb::Frame,
};
use std::time::{Duration, Instant};

use crate::adapters::common::policy::programming_service;
pub use crate::adapters::common::policy::{
    allowed_for_profile, allowed_for_session, diagnostic_allowed, CommandGate, Profile,
};

/// Explicit original-firmware control retains the proven physical/frame boundary.
/// No diagnostic payload is generated or modified here. Programming stays paused.
pub(crate) fn full_native_allowed(controller: usize, tx: &CanTransmission) -> bool {
    electrical_route(controller, tx).is_ok()
        && programming_service(tx.frame.id, &tx.frame.data).is_none()
}

/// The original Service > Check Ignition Key Status DeviceControl request.
/// Normal Nano read diagnostics, counter-reset prerequisites and explicit key-status sessions share this
/// exact three-request allowance. It never extends the generic DeviceControl
/// policy or the seed/clear profiles.
#[derive(Default)]
pub(crate) struct KeyStatusGate {
    enabled: bool,
    sent: u8,
}
impl KeyStatusGate {
    pub(crate) fn new(enabled: bool) -> Self {
        Self { enabled, sent: 0 }
    }
    pub(crate) fn allowed(&mut self, controller: usize, tx: &CanTransmission) -> bool {
        if !self.enabled
            || self.sent >= 3
            || controller != 2
            || tx.frame.id != 0x241
            || tx.frame.data != [3, 0xae, 3, 2, 0, 0, 0, 0]
            || !electrical_route(controller, tx).is_ok_and(|r| r.channel == 1 && r.wire_flags == 0)
        {
            return false;
        }
        self.sent += 1;
        true
    }
}

/// Pure encoding. It preserves every original data/padding byte, including
/// guest ISO-TP headers; no host segmentation, query generation or ECU rewriting.
pub fn encode(controller: usize, tx: &CanTransmission, sequence: u8) -> Result<Frame, String> {
    encode_for_session(controller, tx, sequence, false)
}
pub fn encode_for_session(
    controller: usize,
    tx: &CanTransmission,
    sequence: u8,
    seeds: bool,
) -> Result<Frame, String> {
    encode_for_profile(controller, tx, sequence, Profile::collection(seeds))
}
pub fn encode_for_profile(
    controller: usize,
    tx: &CanTransmission,
    sequence: u8,
    profile: Profile,
) -> Result<Frame, String> {
    if !allowed_for_profile(controller, tx, profile) {
        return Err("Native Android session gate rejected request".into());
    }
    encode_authorized(controller, tx, sequence)
}
fn encode_authorized(
    controller: usize,
    tx: &CanTransmission,
    sequence: u8,
) -> Result<Frame, String> {
    let route = electrical_route(controller, tx)?;
    let mut payload = route.wire_flags.to_be_bytes().to_vec();
    payload.extend_from_slice(&((4 + tx.frame.data.len()) as u16).to_be_bytes());
    payload.extend_from_slice(&tx.frame.id.to_be_bytes());
    payload.extend_from_slice(&tx.frame.data);
    Ok(Frame {
        header: [0x80, sequence, 0, route.channel],
        payload,
    })
}

#[derive(Debug, PartialEq, Eq)]
pub enum RxOutcome {
    Event(Event),
    /// Non-fatal RX frame safely ignored (e.g., 29-bit extended frame on an 11-bit bus,
    /// or TX loopback echo / indication). Never counts as an ECU reply or TX completion.
    Ignored(&'static str),
}

const WIRE_FLAG_CAN_29BIT: u32 = 0x0100;
const WIRE_FLAG_SW_CAN_HV: u32 = 0x1000;
const WIRE_FLAG_TX_INDICATION: u32 = 0x0008;
const WIRE_FLAG_TX_ECHO: u32 = 0x2000;

pub fn receive(frame: &Frame) -> Result<Event, String> {
    // The failing Android DTC capture returned 80 61 00 01 | 9B.
    // Preserve adapter status separately from CAN data. Its precise meaning is
    // not established, and it must never become an ECU reply or TX success.
    if frame.header[0] == 0x80
        && frame.header[2] == 0
        && frame.header[3] <= 1
        && frame.payload.len() == 1
    {
        return Err(format!(
            "Nano adapter status {:02X} on channel {} sequence {:02X}; no CAN frame returned",
            frame.payload[0], frame.header[3], frame.header[1]
        ));
    }
    let raw = RawCan::decode(frame)?;
    let valid_flags = raw.flags == 0 || (raw.channel == 1 && raw.flags == WIRE_FLAG_SW_CAN_HV);
    if !valid_flags || raw.id > 0x7ff {
        return Err("Unverified Nano RX flags or extended identifier".into());
    }
    let frame = CanFrame {
        id: raw.id,
        extended: false,
        rtr: false,
        dlc: raw.data.len() as u8,
        data: raw.data,
    };
    frame.validate()?;
    Ok(Event::Received(if raw.channel == 0 { 0 } else { 2 }, frame))
}

/// Live-session RX classifier:
/// - Accepts standard 11-bit RX frames (including SW-CAN HV RX wire flag 0x1000 on channel 1).
/// - Safely ignores verified TX echo/indication frames, 29-bit extended frames, and 1-byte async
///   VCX Nano adapter status frames (e.g. 80 <seq> 00 <ch> | 9B) instead of killing the session.
///   Ignored frames never count as ECU replies or TX completions and remain logged + budgeted.
/// - Preserves fail-closed errors for unknown RX flags.
pub fn receive_classified(frame: &Frame) -> Result<RxOutcome, String> {
    if frame.header[0] == 0x80
        && frame.header[2] == 0
        && frame.header[3] <= 1
        && frame.payload.len() == 1
    {
        return Ok(RxOutcome::Ignored("adapter_status_frame"));
    }
    let raw = RawCan::decode(frame)?;
    let known_mask = WIRE_FLAG_CAN_29BIT
        | WIRE_FLAG_TX_INDICATION
        | WIRE_FLAG_TX_ECHO
        | if raw.channel == 1 { WIRE_FLAG_SW_CAN_HV } else { 0 };
    if (raw.flags & !known_mask) != 0 {
        return Err("Unverified Nano RX flags or extended identifier".into());
    }
    if (raw.flags & (WIRE_FLAG_TX_ECHO | WIRE_FLAG_TX_INDICATION)) != 0 {
        return Ok(RxOutcome::Ignored("tx_echo_or_indication"));
    }
    if raw.id > 0x7ff || (raw.flags & WIRE_FLAG_CAN_29BIT) != 0 {
        return Ok(RxOutcome::Ignored("extended_id"));
    }
    receive(frame).map(RxOutcome::Event)
}

#[derive(Clone, Debug)]
pub struct Prepared {
    pub controller: usize,
    pub ticket: u64,
    pub wire: Vec<u8>,
    deadline: Instant,
}

/// One in-flight write per native controller. A short/error/late/duplicate
/// completion poisons this session so a replacement USB connection starts fresh.
/// Wire sequence bytes wrap; the native ticket remains the completion identity.
pub struct TxLedger {
    pending: [Option<Prepared>; 3],
    last_ticket: [u64; 3],
    sequence: [u8; 3],
    closed: bool,
    gate: CommandGate,
    key_status: KeyStatusGate,
    full_native: bool,
}
impl Default for TxLedger {
    fn default() -> Self {
        Self {
            pending: std::array::from_fn(|_| None),
            last_ticket: [0; 3],
            sequence: [0; 3],
            closed: false,
            gate: CommandGate::default(),
            key_status: KeyStatusGate::default(),
            full_native: false,
        }
    }
}
impl TxLedger {
    pub(crate) fn with_key_status(enabled: bool) -> Self {
        Self {
            key_status: KeyStatusGate::new(enabled),
            ..Self::default()
        }
    }
    pub(crate) fn with_full_native() -> Self {
        Self {
            full_native: true,
            ..Self::default()
        }
    }
    pub fn close(&mut self) {
        self.closed = true;
        self.gate = CommandGate::default();
        self.pending = std::array::from_fn(|_| None);
    }
    pub fn is_closed(&self) -> bool {
        self.closed
    }
    fn fail<T>(&mut self, message: &str) -> Result<T, String> {
        self.close();
        Err(message.into())
    }
    pub fn check_deadline(&mut self, now: Instant) -> Result<(), String> {
        if self.closed {
            return Err("Native Nano session closed; create a fresh connection".into());
        }
        if self.pending.iter().flatten().any(|p| now >= p.deadline) {
            return self.fail("Native Nano USB write deadline expired; outcome unknown");
        }
        Ok(())
    }
    pub fn prepare(
        &mut self,
        controller: usize,
        tx: &CanTransmission,
        now: Instant,
    ) -> Result<Prepared, String> {
        self.prepare_for_session(controller, tx, now, false)
    }
    pub fn prepare_for_session(
        &mut self,
        controller: usize,
        tx: &CanTransmission,
        now: Instant,
        seeds: bool,
    ) -> Result<Prepared, String> {
        self.prepare_for_profile(controller, tx, now, Profile::collection(seeds))
    }
    pub fn prepare_for_profile(
        &mut self,
        controller: usize,
        tx: &CanTransmission,
        now: Instant,
        profile: Profile,
    ) -> Result<Prepared, String> {
        self.check_deadline(now)?;
        if (self.full_native && profile != Profile::Read)
            || (self.key_status.enabled && !profile.permits_key_status_read()) {
            return self.fail("Nano explicit native mode cannot combine with seeds or clear mode");
        }
        // Validate before indexing arrays or mutating any ledger state.
        let sequence = self
            .sequence
            .get(controller)
            .copied()
            .unwrap_or(0)
            .wrapping_add(1);
        if self.pending.get(controller).is_some_and(Option::is_some) {
            return Err("Native Nano write already pending on this controller".into());
        }
        if self
            .last_ticket
            .get(controller)
            .is_some_and(|last| tx.ticket <= *last)
        {
            return self.fail("Stale/reused native Nano transmission ticket");
        }
        let allowed = if self.full_native {
            full_native_allowed(controller, tx)
        } else {
            self.gate.allowed(controller, tx, profile, now)
                || self.key_status.allowed(controller, tx)
        };
        if !allowed {
            return Err("Native Android command/continuation gate rejected request".into());
        }
        let frame = encode_authorized(controller, tx, sequence)?;
        let prepared = Prepared {
            controller,
            ticket: tx.ticket,
            wire: frame.encode()?,
            deadline: now + Duration::from_secs(2),
        };
        self.last_ticket[controller] = tx.ticket;
        self.sequence[controller] = sequence;
        self.pending[controller] = Some(prepared.clone());
        Ok(prepared)
    }
    /// Call only after the transport's full-write result, never on queued work.
    /// The returned source names the compatibility behavior; it is NOT a CAN ACK.
    pub fn usb_write_finished(
        &mut self,
        controller: usize,
        ticket: u64,
        outcome: Result<usize, String>,
        now: Instant,
    ) -> Result<Event, String> {
        self.check_deadline(now)?;
        let Some(pending) = self.pending.get(controller).and_then(Option::as_ref) else {
            return self.fail("USB completion has no pending native ticket");
        };
        if pending.ticket != ticket {
            return self.fail("USB completion does not match the pending native ticket");
        }
        match outcome {
            Ok(n) if n == pending.wire.len() => {}
            _ => return self.fail("Native Nano USB write failed or was short; outcome unknown"),
        }
        self.pending[controller] = None;
        Ok(Event::Completed {
            controller,
            ticket,
            source: CompletionSource::VcxUsbWriteCompatibility,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::candi_cpu::CanElectricalState;
    fn tx(controller: usize, ticket: u64, id: u32, data: &[u8]) -> CanTransmission {
        CanTransmission {
            ticket,
            frame: CanFrame {
                id,
                extended: false,
                rtr: false,
                dlc: data.len() as u8,
                data: data.to_vec(),
            },
            btr0: if controller == 0 { 0xc1 } else { 0xdd },
            btr1: 0x36,
            electrical: if controller == 0 {
                CanElectricalState::StandardCan
            } else {
                CanElectricalState::SingleWireGpio {
                    latch: 3,
                    assignment: 0,
                    direction: 3,
                }
            },
        }
    }
    #[test]
    fn full_native_preserves_original_protected_and_continuation_payloads() {
        let now = Instant::now();
        for (controller, id, data) in [
            (2, 0x241, vec![4, 0x27, 2, 0x12, 0x34, 0, 0, 0]),
            (2, 0x244, vec![2, 0x27, 0x0c, 0, 0, 0, 0, 0]),
            (2, 0x244, vec![4, 0x3b, 0x60, 0x12, 0x34, 0, 0, 0]),
            (0, 0x7e0, vec![0x10, 0x20, 0x3b, 0x12, 0x34, 0x56, 0x78, 0]),
            (2, 0x244, vec![0x21, 0x27, 2, 0x12, 0x34, 0, 0, 0]),
            (0, 0x000, vec![]),
        ] {
            let request = tx(controller, 1, id, &data);
            assert!(full_native_allowed(controller, &request));
            assert!(TxLedger::default().prepare(controller, &request, now).is_err());
            let mut ledger = TxLedger::with_full_native();
            let prepared = ledger.prepare(controller, &request, now).unwrap();
            let frame = crate::nano_usb::Decoder::default().feed(&prepared.wire).unwrap().pop().unwrap();
            assert_eq!(&frame.payload[10..], data);
            assert_eq!(&frame.payload[6..10], &id.to_be_bytes());
            assert_eq!(frame.header[3], if controller == 0 {0} else {1});
            assert!(ledger.usb_write_finished(controller, 1, Ok(prepared.wire.len()), now).is_ok());
        }
    }
    #[test]
    fn full_native_pauses_programming_without_blocking_diagnostics() {
        let now = Instant::now();
        for (controller, id) in [(0, 0x7e0), (2, 0x241)] {
            for service in [0xa5, 0x34, 0x36, 0x37] {
                for data in [[2, service, 1, 0, 0, 0, 0, 0], [0x10, 0x82, service, 0, 0, 0, 0, 0]] {
                    let request = tx(controller, 1, id, &data);
                    assert!(!full_native_allowed(controller, &request));
                    assert!(!allowed_for_profile(controller, &request, Profile::FullNative));
                    assert!(!CommandGate::default().allowed(controller, &request, Profile::FullNative, now));
                    assert!(TxLedger::with_full_native().prepare(controller, &request, now).is_err());
                }
            }
            for data in [[2, 0x1a, 0x90, 0, 0, 0, 0, 0], [3, 0xa9, 0x81, 0x12, 0, 0, 0, 0],
                [3, 0xaa, 1, 1, 0, 0, 0, 0], [1, 4, 0, 0, 0, 0, 0, 0], [2, 0x27, 1, 0, 0, 0, 0, 0],
                [4, 0x27, 2, 0xa5, 0x34, 0, 0, 0], [0x21, 0xa5, 0x34, 0x36, 0x37, 0, 0, 0], [0x30, 0, 0, 0, 0, 0, 0, 0]] {
                let request = tx(controller, 1, id, &data);
                assert!(allowed_for_profile(controller, &request, Profile::FullNative));
                assert!(TxLedger::with_full_native().prepare(controller, &request, now).is_ok());
            }
        }
        let broadcast = tx(0, 1, 0x101, &[0xfe, 2, 0xa5, 1, 0, 0, 0, 0]);
        assert!(!full_native_allowed(0, &broadcast));
        let state = tx(0, 1, 0x101, &[0xfe, 1, 0xa2, 0, 0, 0, 0, 0]);
        assert!(full_native_allowed(0, &state));
    }
    #[test]
    fn full_native_physical_boundary_and_write_lifecycle_remain_enforced() {
        let good = tx(2, 1, 0x244, &[4, 0x27, 2, 0x12, 0x34, 0, 0, 0]);
        for kind in 0..10 {
            let mut bad = good.clone();
            let mut controller = 2;
            match kind {
                0 => bad.frame.extended = true,
                1 => bad.frame.rtr = true,
                2 => bad.frame.id = 0x800,
                3 => bad.frame.dlc = 7,
                4 => { bad.frame.dlc = 9; bad.frame.data.push(0); },
                5 => bad.btr0 = 0xc1,
                6 => bad.btr1 = 0x35,
                7 => bad.electrical = CanElectricalState::SingleWireGpio {latch:2, assignment:0, direction:3},
                8 => bad.electrical = CanElectricalState::SingleWireGpio {latch:3, assignment:1, direction:3},
                _ => controller = 1,
            }
            assert!(!full_native_allowed(controller, &bad));
            assert!(TxLedger::with_full_native().prepare(controller, &bad, Instant::now()).is_err());
        }
        let mut wake = tx(2, 1, 0x100, &[]);
        wake.electrical = CanElectricalState::SingleWireGpio {latch:2, assignment:0, direction:3};
        let mut ledger = TxLedger::with_full_native();
        let p = ledger.prepare(2, &wake, Instant::now()).unwrap();
        let frame = crate::nano_usb::Decoder::default().feed(&p.wire).unwrap().pop().unwrap();
        assert_eq!(&frame.payload[..4], &0x1000u32.to_be_bytes());
        let now = Instant::now();
        let mut ledger = TxLedger::with_full_native();
        let p = ledger.prepare(2, &good, now).unwrap();
        assert!(ledger.prepare(2, &good, now).is_err());
        assert!(ledger.usb_write_finished(2, 1, Ok(p.wire.len()-1), now).is_err());
        assert!(ledger.is_closed());
        assert!(ledger.prepare(2, &good, now).is_err());
        let mut ledger = TxLedger::with_full_native();
        ledger.prepare(2, &good, now).unwrap();
        assert!(ledger.check_deadline(now+Duration::from_secs(2)).is_err());
    }
    #[test]
    fn full_native_cannot_combine_with_seed_clear_or_key_status_permissions() {
        let request = tx(2, 1, 0x244, &[4, 0x27, 2, 0x12, 0x34, 0, 0, 0]);
        for profile in [Profile::Seeds, Profile::ClearDtc] {
            let mut ledger = TxLedger::with_full_native();
            assert!(ledger.prepare_for_profile(2, &request, Instant::now(), profile).is_err());
            assert!(ledger.is_closed());
        }
        assert!(!KeyStatusGate::new(true).allowed(2, &request));
        assert!(TxLedger::with_key_status(true).prepare(2, &request, Instant::now()).is_err());
    }
    #[test]
    fn key_status_requires_exact_standard_sw_route_payload_and_three_request_bound() {
        let good = tx(2, 1, 0x241, &[3, 0xae, 3, 2, 0, 0, 0, 0]);
        assert!(!KeyStatusGate::default().allowed(2, &good));
        let mut gate = KeyStatusGate::new(true);
        for byte in 0..8 {
            let mut bad = good.clone();
            bad.frame.data[byte] ^= 1;
            assert!(!gate.allowed(2, &bad), "Mutated request byte{byte}");
        }
        for id in [0x100, 0x101, 0x240, 0x242, 0x541, 0x7e0] {
            let mut bad = good.clone();
            bad.frame.id = id;
            assert!(!gate.allowed(2, &bad));
        }
        for c in [0, 1, 3] {
            assert!(!gate.allowed(c, &good));
        }
        for n in 0..=9 {
            if n == 8 {
                continue;
            }
            let mut bad = good.clone();
            bad.frame.data.resize(n, 0);
            bad.frame.dlc = n as u8;
            assert!(!gate.allowed(2, &bad));
        }
        let mut variants = vec![];
        let mut bad = good.clone();
        bad.frame.extended = true;
        variants.push(bad);
        let mut bad = good.clone();
        bad.frame.rtr = true;
        variants.push(bad);
        let mut bad = good.clone();
        bad.frame.dlc = 7;
        variants.push(bad);
        let mut bad = good.clone();
        bad.btr0 = 0xc1;
        variants.push(bad);
        let mut bad = good.clone();
        bad.btr1 = 0x35;
        variants.push(bad);
        let mut bad = good.clone();
        bad.electrical = CanElectricalState::StandardCan;
        variants.push(bad);
        for (latch, assignment, direction) in [(2, 0, 3), (3, 1, 3), (3, 0, 0)] {
            let mut bad = good.clone();
            bad.electrical = CanElectricalState::SingleWireGpio {
                latch,
                assignment,
                direction,
            };
            variants.push(bad);
        }
        for bad in variants {
            assert!(!gate.allowed(2, &bad));
        }
        for _ in 0..3 {
            assert!(gate.allowed(2, &good));
        }
        assert!(!gate.allowed(2, &good));
    }
    #[test]
    fn key_status_worker_is_read_based_bounded_and_preserves_original_wire() {
        let now = Instant::now();
        let data = [3, 0xae, 3, 2, 0, 0, 0, 0];
        for profile in [Profile::Read, Profile::Seeds, Profile::ClearDtc] {
            assert!(!allowed_for_profile(2, &tx(2, 1, 0x241, &data), profile));
            assert!(TxLedger::default()
                .prepare_for_profile(2, &tx(2, 1, 0x241, &data), now, profile)
                .is_err());
        }
        let mut ledger = TxLedger::with_key_status(true);
        for ticket in 1..=3 {
            let prepared = ledger
                .prepare_for_profile(2, &tx(2, ticket, 0x241, &data), now, Profile::Read)
                .unwrap();
            let mut decoder = crate::nano_usb::Decoder::default();
            let frames = decoder.feed(&prepared.wire).unwrap();
            decoder.finish().unwrap();
            assert_eq!(frames.len(), 1);
            assert_eq!(frames[0].header, [0x80, ticket as u8, 0, 1]);
            assert_eq!(&frames[0].payload[..4], &[0, 0, 0, 0]);
            assert_eq!(&frames[0].payload[6..10], &0x241u32.to_be_bytes());
            assert_eq!(&frames[0].payload[10..], &data);
            ledger
                .usb_write_finished(2, ticket, Ok(prepared.wire.len()), now)
                .unwrap();
        }
        assert!(ledger
            .prepare_for_profile(2, &tx(2, 4, 0x241, &data), now, Profile::Read)
            .is_err());
        // Exhausting the exact service permission does not widen or break Read.
        assert!(ledger
            .prepare_for_profile(
                2,
                &tx(2, 4, 0x241, &[3, 0xaa, 1, 1, 0, 0, 0, 0]),
                now,
                Profile::Read
            )
            .is_ok());
    }
    #[test]
    fn key_status_worker_cannot_combine_with_seed_clear_or_reuse_closed_session() {
        let now = Instant::now();
        let request = tx(2, 1, 0x241, &[3, 0xae, 3, 2, 0, 0, 0, 0]);
        for profile in [Profile::Seeds, Profile::ClearDtc] {
            let mut ledger = TxLedger::with_key_status(true);
            assert!(ledger
                .prepare_for_profile(2, &request, now, profile)
                .is_err());
            assert!(ledger.is_closed());
        }
        let mut ledger = TxLedger::with_key_status(true);
        ledger.close();
        assert!(ledger
            .prepare_for_profile(2, &request, now, Profile::Read)
            .is_err());
        assert!(TxLedger::with_key_status(true)
            .prepare_for_profile(2, &request, now, Profile::Read)
            .is_ok());
    }
    #[test]
    fn engine_multiframe_preserves_payload_and_enforces_transaction_boundaries() {
        let now = Instant::now();
        let first = tx(0, 1, 0x7e0, &[0x10, 0x10, 0x2c, 0xf3, 0, 0x0f, 0x11, 0]);
        let one = tx(0, 2, 0x7e0, &[0x21, 1, 2, 3, 4, 5, 6, 7]);
        let two = tx(0, 3, 0x7e0, &[0x22, 8, 9, 10, 0, 0, 0, 0]);
        let mut ledger = TxLedger::default();
        let p = ledger.prepare(0, &first, now).unwrap();
        assert!(ledger.prepare(0, &one, now).is_err()); // Must not advance stream while FF write pending.
        ledger
            .usb_write_finished(0, 1, Ok(p.wire.len()), now)
            .unwrap();
        let p = ledger.prepare(0, &one, now).unwrap();
        ledger
            .usb_write_finished(0, 2, Ok(p.wire.len()), now)
            .unwrap();
        let p = ledger.prepare(0, &two, now).unwrap();
        ledger
            .usb_write_finished(0, 3, Ok(p.wire.len()), now)
            .unwrap();
        assert!(ledger
            .prepare(0, &tx(0, 4, 0x7e0, &[0x23, 0, 0, 0, 0, 0, 0, 0]), now)
            .is_err());
        for bad in [
            tx(0, 2, 0x7e0, &[0x22, 0, 0, 0, 0, 0, 0, 0]),
            tx(2, 2, 0x241, &one.frame.data),
            tx(0, 2, 0x7e0, &[0x21, 0]),
        ] {
            let mut gate = CommandGate::default();
            assert!(gate.allowed(0, &first, Profile::Read, now));
            assert!(!gate.allowed(
                if bad.frame.id == 0x241 { 2 } else { 0 },
                &bad,
                Profile::Read,
                now
            ));
        }
        let mut gate = CommandGate::default();
        assert!(!gate.allowed(0, &one, Profile::Read, now));
        assert!(gate.allowed(0, &first, Profile::Read, now));
        assert!(!gate.allowed(0, &first, Profile::Read, now));
        assert!(!gate.allowed(0, &one, Profile::Seeds, now));
        assert!(!gate.allowed(0, &one, Profile::Read, now + Duration::from_secs(3)));
        for data in [
            [0x10, 0x10, 0x34, 0xf3, 0, 0, 0, 0],
            [0x10, 0x10, 0x27, 0xf3, 0, 0, 0, 0],
            [0x10, 0x10, 0x2c, 0xff, 0, 0, 0, 0],
            [0x10, 65, 0x2c, 0xf3, 0, 0, 0, 0],
        ] {
            assert!(!CommandGate::default().allowed(
                0,
                &tx(0, 1, 0x7e0, &data),
                Profile::Read,
                now
            ));
        }
    }

    #[test]
    fn engine_segmented_periodic_reads_validate_all_packet_ids() {
        let now = Instant::now();
        let first = tx(0, 1, 0x7e0, &[0x10, 0x0d, 0xaa, 4, 0x12, 0x13, 0x15, 0x16]);
        let mut gate = CommandGate::default();
        assert!(gate.allowed(0, &first, Profile::Read, now));
        assert!(!gate.allowed(
            0,
            &tx(0, 2, 0x7e0, &[0x21, 0xff, 1, 2, 3, 4, 5, 6]),
            Profile::Read,
            now
        ));
        assert!(gate.allowed(
            0,
            &tx(
                0,
                2,
                0x7e0,
                &[0x21, 0x17, 0x18, 0x19, 0x1a, 0x1b, 0x1c, 0x1d]
            ),
            Profile::Read,
            now
        ));
        assert!(!gate.allowed(
            0,
            &tx(0, 3, 0x7e0, &[0x22, 1, 2, 3, 4, 5, 6, 7]),
            Profile::Read,
            now
        ));
        for data in [
            [0x10, 13, 0xaa, 5, 1, 2, 3, 4],
            [0x10, 13, 0xaa, 4, 0xff, 2, 3, 4],
            [0x10, 33, 0xaa, 4, 1, 2, 3, 4],
        ] {
            assert!(!CommandGate::default().allowed(
                0,
                &tx(0, 1, 0x7e0, &data),
                Profile::Read,
                now
            ));
        }
    }

    #[test]
    fn engine_packet_definitions_are_read_configuration_only() {
        // Original 2004 T8 engine-entry request captured through Nano J2534.
        let t8_packet = [4, 0x2c, 0xfe, 0x03, 0x8e, 0, 0, 0];
        assert!(diagnostic_allowed(0, &tx(0, 1, 0x7e0, &t8_packet)));
        assert!(!diagnostic_allowed(2, &tx(2, 1, 0x241, &t8_packet)));
        for dpid in 0xf3..=0xfe {
            let data = [0x10, 0x0c, 0x2c, dpid, 0x14, 0x70, 0x15, 0x34];
            assert!(CommandGate::default().allowed(
                0,
                &tx(0, 1, 0x7e0, &data),
                Profile::Read,
                Instant::now()
            ));
            assert!(diagnostic_allowed(
                0,
                &tx(0, 1, 0x7e0, &[6, 0x2c, dpid, 0, 1, 0, 2])
            ));
        }
        for rate in 0..=4 {
            assert!(diagnostic_allowed(
                0,
                &tx(0, 1, 0x7e0, &[4, 0xaa, rate, 0xf3, 0xf4])
            ));
            assert!(!diagnostic_allowed(
                2,
                &tx(2, 1, 0x241, &[4, 0xaa, rate, 0xf3, 0xf4])
            ));
        }
        assert!(diagnostic_allowed(0, &tx(0, 1, 0x7e0, &[2, 0xaa, 0])));
        assert!(!diagnostic_allowed(
            0,
            &tx(0, 1, 0x7e0, &[3, 0xaa, 5, 0xf3])
        ));
        for pid in [0x0001u16, 0x001c, 0x1234] {
            let d = [4, 0x2c, 0xf3, (pid >> 8) as u8, pid as u8, 0, 0, 0];
            assert!(diagnostic_allowed(0, &tx(0, 1, 0x7e0, &d)));
            assert!(!diagnostic_allowed(2, &tx(2, 1, 0x241, &d)));
        }
        for d in [
            vec![4, 0x2c, 0xff, 0, 1],
            vec![3, 0x2c, 0xf3, 1],
            vec![5, 0x2c, 0xf3, 0, 1, 2],
            vec![1, 4],
            vec![1, 0x34],
            vec![2, 0x27, 2],
        ] {
            assert!(!diagnostic_allowed(0, &tx(0, 1, 0x7e0, &d)));
        }
    }

    #[test]
    fn sps_state_query_does_not_admit_programming_or_other_routes() {
        let data = [0xfe, 1, 0xa2, 0, 0, 0, 0, 0];
        assert!(diagnostic_allowed(0, &tx(0, 1, 0x101, &data)));
        assert!(!diagnostic_allowed(2, &tx(2, 1, 0x101, &data)));
        assert!(!diagnostic_allowed(0, &tx(0, 1, 0x242, &data)));
        for service in [0xa5, 0x28, 0x34, 0x36, 0x3b, 0x27, 0x04] {
            let mut denied = data;
            denied[2] = service;
            assert!(!diagnostic_allowed(0, &tx(0, 1, 0x101, &denied)));
        }
        for length in 0..8 {
            assert!(!diagnostic_allowed(0, &tx(0, 1, 0x101, &data[..length])));
        }
        let mut denied = data;
        denied[7] = 1;
        assert!(!diagnostic_allowed(0, &tx(0, 1, 0x101, &denied)));
    }

    #[test]
    fn seed_collection_covers_physical_modules_on_both_buses_without_keys() {
        for controller in [0, 2] {
            for id in 0x240..=0x25f {
                let seed = tx(controller, 1, id, &[2, 0x27, 1, 0, 0, 0, 0, 0]);
                assert!(allowed_for_profile(controller, &seed, Profile::Seeds));
                assert!(!diagnostic_allowed(controller, &seed));
                for data in [vec![4, 0x27, 2, 1, 2], vec![4, 0x3b, 1, 0x99, 0xc0]] {
                    assert!(!allowed_for_profile(
                        controller,
                        &tx(controller, 1, id, &data),
                        Profile::Seeds
                    ));
                }
            }
        }
    }

    #[test]
    fn tcm_dtc_reads_use_high_speed_7e1_without_write_authority() {
        for data in [
            vec![3, 0xa9, 0x81, 0x10, 0, 0, 0, 0],
            vec![3, 0xa9, 0x81, 0x12],
            vec![3, 0xa9, 0x81, 0x0c],
            vec![0x30, 0, 0],
            vec![2, 0x1a, 0x90],
        ] {
            assert!(diagnostic_allowed(0, &tx(0, 1, 0x7e1, &data)));
            assert!(!diagnostic_allowed(2, &tx(2, 1, 0x7e1, &data)));
            assert!(!diagnostic_allowed(0, &tx(0, 1, 0x7e2, &data)));
        }
        for data in [
            vec![1, 4],
            vec![3, 0xa9, 0x81, 0x0a],
            vec![2, 0x27, 1],
            vec![4, 0x27, 2, 1, 2],
            vec![4, 0x3b, 1, 0x99, 0],
        ] {
            assert!(!diagnostic_allowed(0, &tx(0, 1, 0x7e1, &data)));
        }
    }

    #[test]
    fn counter_reset_is_exact_explicit_and_preserves_guest_payload() {
        let data = [2, 0xae, 0x14, 0, 0, 0, 0, 0];
        let request = tx(0, 1, 0x7e0, &data);
        for profile in [Profile::Read, Profile::Seeds, Profile::ClearDtc] {
            assert!(!allowed_for_profile(0, &request, profile));
        }
        let profile = Profile::ResetEngineCounters;
        assert!(allowed_for_profile(0, &request, profile));
        let encoded = encode_for_profile(0, &request, 1, profile).unwrap();
        assert_eq!(&encoded.payload[10..], &data);
        assert!(TxLedger::default().prepare_for_profile(0, &request, Instant::now(), profile).is_ok());
        for position in 0..data.len() {
            let mut changed = data; changed[position] ^= 1;
            assert!(!allowed_for_profile(0, &tx(0, 1, 0x7e0, &changed), profile));
        }
        for id in [0x101, 0x241, 0x7df, 0x7e1] {
            assert!(!allowed_for_profile(0, &tx(0, 1, id, &data), profile));
        }
        for controller in [1, 2] {
            assert!(!allowed_for_profile(controller, &tx(controller, 1, 0x7e0, &data), profile));
        }
        for data in [vec![2,0xae,0x14], vec![1,4], vec![2,0x27,1],
            vec![4,0x27,2,1,2], vec![3,0xae,3,2,0,0,0,0], vec![1,0x34]] {
            assert!(!allowed_for_profile(0, &tx(0, 1, 0x7e0, &data), profile));
        }
        let mut malformed=request.clone(); malformed.frame.extended=true;
        assert!(!allowed_for_profile(0, &malformed, profile));
        malformed=request.clone(); malformed.frame.rtr=true;
        assert!(!allowed_for_profile(0, &malformed, profile));
        assert!(TxLedger::with_full_native().prepare_for_profile(0, &request, Instant::now(), profile).is_err());
        assert!(TxLedger::with_key_status(true).prepare_for_profile(0, &request, Instant::now(), profile).is_ok());
    }

    #[test]
    fn counter_reset_retains_bounded_key_position_prerequisite() {
        let now=Instant::now();
        let mut ledger=TxLedger::with_key_status(Profile::ResetEngineCounters.permits_key_status_read());
        for ticket in 1..=3 {
            let request=tx(2,ticket,0x241,&[3,0xae,3,2,0,0,0,0]);
            let prepared=ledger.prepare_for_profile(2,&request,now,Profile::ResetEngineCounters).unwrap();
            let bytes=prepared.wire.len();
            assert!(ledger.usb_write_finished(2,ticket,Ok(bytes),now).is_ok());
        }
        assert!(ledger.prepare_for_profile(2,&tx(2,4,0x241,&[3,0xae,3,2,0,0,0,0]),now,Profile::ResetEngineCounters).is_err());
    }

    #[test]
    fn clear_is_explicit_and_preserves_original_wire_payload() {
        for (c, id, data) in [
            (0, 0x7e0, vec![1, 4, 0, 0, 0, 0, 0, 0]),
            (2, 0x241, vec![1, 4]),
            (2, 0x101, vec![0xfe, 1, 4, 0, 0, 0, 0, 0]),
        ] {
            let request = tx(c, 1, id, &data);
            for profile in [Profile::Read, Profile::Seeds] {
                assert!(!allowed_for_profile(c, &request, profile));
            }
            let encoded = encode_for_profile(c, &request, 1, Profile::ClearDtc).unwrap();
            assert_eq!(&encoded.payload[10..], data.as_slice());
            assert!(TxLedger::default()
                .prepare_for_profile(c, &request, Instant::now(), Profile::ClearDtc)
                .is_ok());
        }
        assert!(allowed_for_profile(
            2,
            &tx(2, 1, 0x257, &[3, 0xa9, 0x81, 0x0a, 0, 0, 0, 0]),
            Profile::ClearDtc
        ));
        assert!(!diagnostic_allowed(
            2,
            &tx(2, 1, 0x257, &[3, 0xa9, 0x81, 0x0a])
        ));
        for data in [
            vec![2, 4, 0],
            vec![1, 0x14],
            vec![2, 0x27, 1],
            vec![4, 0x27, 2, 1, 2],
            vec![2, 0xae, 0],
            vec![1, 0x34],
            vec![1, 0x11],
        ] {
            assert!(!allowed_for_profile(
                2,
                &tx(2, 1, 0x241, &data),
                Profile::ClearDtc
            ));
        }
        assert!(!allowed_for_profile(
            2,
            &tx(2, 1, 0x777, &[1, 4]),
            Profile::ClearDtc
        ));
        assert!(!allowed_for_profile(
            1,
            &tx(1, 1, 0x241, &[1, 4]),
            Profile::ClearDtc
        ));
    }

    #[test]
    fn seed_collection_requires_explicit_profile_and_never_accepts_keys() {
        for (c, id, data) in [
            (2, 0x241, vec![2, 0xae, 0, 0, 0, 0, 0, 0]),
            (2, 0x241, vec![2, 0x27, 0x0b, 0, 0, 0, 0, 0]),
            (2, 0x244, vec![2, 0x27, 1, 0, 0, 0, 0, 0]),
            (0, 0x7e1, vec![2, 0x27, 1, 0, 0, 0, 0, 0]),
        ] {
            let request = tx(c, 1, id, &data);
            assert!(!diagnostic_allowed(c, &request));
            assert!(allowed_for_session(c, &request, true));
            assert!(encode_for_session(c, &request, 1, true).is_ok());
        }
        for data in [
            &[4, 0x27, 2, 0x12, 0x34, 0, 0, 0][..],
            &[2, 0x27, 0x0c, 0, 0, 0, 0, 0],
            &[2, 0xae, 1, 0, 0, 0, 0, 0],
            &[0xfe, 2, 0x27, 1, 0, 0, 0, 0],
            &[1, 0x14, 0, 0, 0, 0, 0, 0],
        ] {
            assert!(!allowed_for_session(2, &tx(2, 1, 0x241, data), true));
        }
        assert!(!allowed_for_session(
            0,
            &tx(0, 1, 0x241, &[2, 0x27, 0x0b, 0, 0, 0, 0, 0]),
            true
        ));
        assert!(!allowed_for_session(
            2,
            &tx(2, 1, 0x242, &[2, 0xae, 0, 0, 0, 0, 0, 0]),
            true
        ));
    }
    #[test]
    #[ignore = "requires NANO_DTC_USB_LOG private Android capture; no hardware is opened"]
    fn android_dtc_failure_capture_preserves_adapter_status() {
        let text = std::fs::read_to_string(std::env::var("NANO_DTC_USB_LOG").unwrap()).unwrap();
        let mut decoder = crate::nano_usb::Decoder::default();
        let mut can_frames = 0;
        let mut statuses = Vec::new();
        for line in text.lines() {
            let Some((_, wire)) = line.split_once(" RX ") else {
                continue;
            };
            let wire = wire.split_whitespace().next().unwrap();
            let bytes: Vec<_> = (0..wire.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&wire[i..i + 2], 16).unwrap())
                .collect();
            for frame in decoder.feed(&bytes).unwrap() {
                if frame.header[2] != 0 {
                    continue;
                }
                match receive(&frame) {
                    Ok(Event::Received(..)) => can_frames += 1,
                    Ok(_) => panic!("Capture RX cannot become TX completion"),
                    Err(error) => statuses.push(error),
                }
            }
        }
        decoder.finish().unwrap();
        assert!(can_frames > 90_000);
        assert_eq!(
            statuses,
            ["Nano adapter status 9B on channel 1 sequence 61; no CAN frame returned"]
        );
        println!("PRIVATE_ANDROID_DTC_REPLAY can_frames={can_frames} adapter_status=9B checksum_errors=0 hardware_opened=false");
    }
    #[test]
    #[ignore = "requires private native DTC driver capture; no hardware is opened"]
    fn full_native_capture_matches_android_raw_protocol() {
        let text =
            std::fs::read_to_string("runs/native-dtc-20260908-215951Z/windows-vcx-driver.log")
                .unwrap();
        fn unhex(s: &str) -> Vec<u8> {
            s.split_whitespace()
                .map(|b| u8::from_str_radix(b, 16).unwrap())
                .collect()
        }
        let mut tx_count = 0;
        let mut rx_count = 0;
        let mut cim_status = false;
        for line in text.lines() {
            let Some((_, record)) = line.split_once("] ") else {
                continue;
            };
            let Some((direction, record)) = record.split_once(' ') else {
                continue;
            };
            if direction != ">" && direction != "<" {
                continue;
            }
            let parts: Vec<_> = record.split('|').collect();
            if parts.len() != 3 {
                continue;
            }
            let header = unhex(parts[0]);
            if header.len() != 4 || header[2] != 0 {
                continue;
            }
            let payload = unhex(parts[1]);
            let checksum = unhex(parts[2]);
            assert_eq!(
                checksum,
                [header
                    .iter()
                    .chain(payload.iter())
                    .fold(0u8, |a, b| a.wrapping_add(*b))]
            );
            let frame = Frame {
                header: header.try_into().unwrap(),
                payload,
            };
            if direction == ">" {
                let raw = RawCan::decode(&frame).unwrap();
                let c = if raw.channel == 0 { 0 } else { 2 };
                let mut request = tx(c, tx_count + 1, raw.id, &raw.data);
                if raw.flags == 0x1000 {
                    request.electrical = CanElectricalState::SingleWireGpio {
                        latch: 2,
                        assignment: 0,
                        direction: 3,
                    };
                } else {
                    assert_eq!(raw.flags, 0);
                }
                assert_eq!(
                    encode(c, &request, raw.sequence).unwrap(),
                    frame,
                    "captured TX #{tx_count}"
                );
                let decoded = crate::nano_usb::Decoder::default()
                    .feed(&frame.encode().unwrap())
                    .unwrap();
                assert_eq!(decoded, [frame]);
                tx_count += 1;
            } else {
                let Event::Received(c, can) = receive(&frame).unwrap() else {
                    panic!("RX became completion")
                };
                if c == 2 && can.id == 0x541 && can.data == [0x81, 0x45, 0x47, 4, 0x11, 0, 0, 0] {
                    cim_status = true;
                }
                rx_count += 1;
            }
        }
        assert_eq!((tx_count, rx_count), (223, 110480));
        assert!(cim_status);
        println!("PRIVATE_CAPTURE_CHECK tx={tx_count} rx={rx_count} original_cim_status_preserved=true hardware_opened=false");
    }
    #[test]
    fn exact_captured_cim_request_and_wake_routing() {
        let tx = tx(2, 1, 0x241, &[3, 0xa9, 0x81, 0x10, 0, 0, 0, 0]);
        let frame = encode(2, &tx, 0x96).unwrap();
        assert_eq!(frame.header, [0x80, 0x96, 0, 1]);
        assert_eq!(
            frame.payload,
            [0, 0, 0, 0, 0, 12, 0, 0, 2, 0x41, 3, 0xa9, 0x81, 0x10, 0, 0, 0, 0]
        );
        let mut wake = tx.clone();
        wake.frame.id = 0x100;
        wake.frame.dlc = 0;
        wake.frame.data.clear();
        wake.electrical = CanElectricalState::SingleWireGpio {
            latch: 2,
            assignment: 0,
            direction: 3,
        };
        assert_eq!(
            encode(2, &wake, 1).unwrap().payload,
            [0, 0, 0x10, 0, 0, 4, 0, 0, 1, 0]
        );
        assert!(encode(0, &wake, 1).is_err());
        assert!(encode(1, &tx, 1).is_err());
    }
    #[test]
    fn gate_rejects_writes_wrong_timing_and_unknown_electrical_modes() {
        for data in [
            [2, 0x27, 1],
            [2, 0x27, 2],
            [1, 4, 0],
            [2, 0x34, 0],
            [2, 0xae, 0],
        ] {
            assert!(!diagnostic_allowed(2, &tx(2, 1, 0x241, &data)));
        }
        let mut request = tx(0, 1, 0x7e0, &[2, 0x1a, 0x90]);
        assert!(diagnostic_allowed(0, &request));
        request.btr0 = 0;
        assert!(encode(0, &request, 1).is_err());
        request = tx(2, 1, 0x241, &[3, 0xaa, 1, 1]);
        request.electrical = CanElectricalState::Unspecified;
        assert!(encode(2, &request, 1).is_err());
        assert!(!diagnostic_allowed(0, &tx(0, 1, 0x7e0, &[7, 0x1a, 0x90])));
        assert!(!diagnostic_allowed(
            0,
            &tx(0, 1, 0x7e0, &[0x10, 19, 0x1a, 0x90])
        ));
    }
    #[test]
    fn pending_per_controller_and_usb_completion_provenance() {
        let now = Instant::now();
        let mut ledger = TxLedger::default();
        let a = tx(0, 1, 0x7e0, &[2, 0x1a, 0x90]);
        let b = tx(2, 9, 0x241, &[3, 0xa9, 0x81, 0x10]);
        let pa = ledger.prepare(0, &a, now).unwrap();
        let pb = ledger.prepare(2, &b, now).unwrap();
        assert!(ledger.prepare(0, &a, now).is_err());
        assert_eq!(
            ledger
                .usb_write_finished(2, 9, Ok(pb.wire.len()), now)
                .unwrap(),
            Event::Completed {
                controller: 2,
                ticket: 9,
                source: CompletionSource::VcxUsbWriteCompatibility
            }
        );
        assert_eq!(
            ledger
                .usb_write_finished(0, 1, Ok(pa.wire.len()), now)
                .unwrap(),
            Event::Completed {
                controller: 0,
                ticket: 1,
                source: CompletionSource::VcxUsbWriteCompatibility
            }
        );
        assert!(ledger
            .usb_write_finished(0, 1, Ok(pa.wire.len()), now)
            .is_err());
        assert!(ledger.is_closed());
    }
    #[test]
    fn short_failed_late_or_wrong_ticket_never_completes() {
        for kind in 0..4 {
            let now = Instant::now();
            let mut ledger = TxLedger::default();
            let t = tx(0, 1, 0x7e0, &[2, 0x1a, 0x90]);
            let p = ledger.prepare(0, &t, now).unwrap();
            let outcome = match kind {
                0 => Ok(p.wire.len() - 1),
                1 => Err("detached".into()),
                _ => Ok(p.wire.len()),
            };
            let at = if kind == 2 {
                now + Duration::from_secs(2)
            } else {
                now
            };
            let ticket = if kind == 3 { 2 } else { 1 };
            assert!(ledger.usb_write_finished(0, ticket, outcome, at).is_err());
            assert!(ledger.is_closed());
            assert!(ledger.prepare(0, &t, now).is_err());
        }
    }
    #[test]
    fn received_data_is_not_completion_and_unknown_flags_fail() {
        let mut f = Frame {
            header: [0x80, 0x96, 0, 1],
            payload: vec![
                0, 0, 0, 0, 0, 12, 0, 0, 5, 0x41, 0x81, 0x45, 0x47, 4, 0x11, 0, 0, 0,
            ],
        };
        let Event::Received(c, rx) = receive(&f).unwrap() else {
            panic!("RX cannot complete TX")
        };
        assert_eq!(c, 2);
        assert_eq!(rx.data, [0x81, 0x45, 0x47, 4, 0x11, 0, 0, 0]);
        f.payload[3] = 1;
        assert!(receive(&f).is_err());
        assert!(receive_classified(&f).is_err());
    }
    #[test]
    fn swcan_hv_rx_accepted_and_echo_or_29bit_ignored_safely() {
        // SW-CAN HV RX (wire flag 0x1000 on channel 1, standard ID 0x100, DLC 0)
        let hv_sw = Frame {
            header: [0x80, 1, 0, 1],
            payload: vec![0x00, 0x00, 0x10, 0x00, 0x00, 0x04, 0x00, 0x00, 0x01, 0x00],
        };
        let Event::Received(c, rx) = receive(&hv_sw).unwrap() else {
            panic!("HV RX must produce Received event")
        };
        assert_eq!((c, rx.id, rx.dlc), (2, 0x100, 0));
        assert_eq!(receive_classified(&hv_sw).unwrap(), RxOutcome::Event(Event::Received(2, rx)));

        // HV flag 0x1000 on HS-CAN (channel 0) must still be rejected
        let mut hv_hs = hv_sw.clone();
        hv_hs.header[3] = 0;
        assert!(receive(&hv_hs).is_err());
        assert!(receive_classified(&hv_hs).is_err());

        // TX echo (0x2000) and TX indication (0x0008) ignored safely without killing session
        let tx_echo = Frame {
            header: [0x80, 2, 0, 1],
            payload: vec![0x00, 0x00, 0x20, 0x00, 0x00, 0x04, 0x00, 0x00, 0x01, 0x00],
        };
        assert_eq!(
            receive_classified(&tx_echo).unwrap(),
            RxOutcome::Ignored("tx_echo_or_indication")
        );
        let tx_ind = Frame {
            header: [0x80, 3, 0, 0],
            payload: vec![0x00, 0x00, 0x00, 0x08, 0x00, 0x04, 0x00, 0x00, 0x07, 0xe0],
        };
        assert_eq!(
            receive_classified(&tx_ind).unwrap(),
            RxOutcome::Ignored("tx_echo_or_indication")
        );

        // 29-bit extended frame ignored safely without killing session
        let ext = Frame {
            header: [0x80, 4, 0, 0],
            payload: vec![0x00, 0x00, 0x01, 0x00, 0x00, 0x06, 0x18, 0xda, 0xf1, 0x10, 0x01, 0x02],
        };
        assert_eq!(
            receive_classified(&ext).unwrap(),
            RxOutcome::Ignored("extended_id")
        );
    }
    #[test]
    fn captured_short_adapter_status_is_not_a_can_frame_or_success() {
        let frames = crate::nano_usb::Decoder::default()
            .feed(&[0xbb, 0x80, 0x61, 0, 1, 0x9b, 0x7d, 0xbb])
            .unwrap();
        assert_eq!(frames.len(), 1);
        assert_eq!(
            receive(&frames[0]).unwrap_err(),
            "Nano adapter status 9B on channel 1 sequence 61; no CAN frame returned"
        );
        // Live sessions log and ignore transient 1-byte adapter status frames instead of aborting.
        assert_eq!(
            receive_classified(&frames[0]).unwrap(),
            RxOutcome::Ignored("adapter_status_frame")
        );
        let mut zero = frames[0].clone();
        zero.payload[0] = 0;
        assert!(receive(&zero).is_err());
        assert_eq!(
            receive_classified(&zero).unwrap(),
            RxOutcome::Ignored("adapter_status_frame")
        );
    }
    #[test]
    fn sequence_wrap_never_reuses_native_ticket() {
        let mut ledger = TxLedger::default();
        let now = Instant::now();
        for ticket in 1..=257 {
            let prepared = ledger
                .prepare(0, &tx(0, ticket, 0x7e0, &[2, 0x1a, 0x90]), now)
                .unwrap();
            let frames = crate::nano_usb::Decoder::default()
                .feed(&prepared.wire)
                .unwrap();
            assert_eq!(frames[0].header[1], ticket as u8);
            ledger
                .usb_write_finished(0, ticket, Ok(prepared.wire.len()), now)
                .unwrap();
        }
        assert!(ledger
            .prepare(0, &tx(0, 1, 0x7e0, &[2, 0x1a, 0x90]), now)
            .is_err());
    }
}
