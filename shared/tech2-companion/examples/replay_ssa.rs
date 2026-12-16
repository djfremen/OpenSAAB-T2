// SPDX-License-Identifier: MPL-2.0
//! Private fixture on stdin -> simulated serial peer -> unchanged shared core.
//! Never opens USB, calls a security service, or embeds/logs fixture contents.
use opensaab_tech2_companion::*;
use std::collections::VecDeque;
use std::io::{self, Read, Write};

const MARKERS: ReplyMarkers = BENCH_TECH2_MARKERS;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Fault {
    None,
    BadChecksum,
    Truncated,
    Disconnect,
    MissingExitAck,
    Cancel,
}

/// An independent byte-stream peer validates every outgoing request and serves
/// only its requested slice. It does not use the core's command encoder.
struct MockSerial<'a> {
    fixture: &'a [u8; SSA_LEN],
    rx: VecDeque<u8>,
    entered: bool,
    exited: bool,
    closed: bool,
    disconnected: bool,
    offset: usize,
    fault: Fault,
    pattern: &'a [usize],
    reads: usize,
    commands: usize,
    wire_rx_bytes: usize,
}

fn encoded(opcode: u8, marker: u8, payload: &[u8]) -> Vec<u8> {
    let mut bytes = vec![opcode, marker];
    bytes.extend_from_slice(payload);
    let sum: u32 = bytes.iter().map(|b| u32::from(*b)).sum();
    bytes.push(((256 - sum % 256) % 256) as u8);
    bytes
}

impl<'a> MockSerial<'a> {
    fn new(fixture: &'a [u8; SSA_LEN], pattern: &'a [usize], fault: Fault) -> Self {
        Self {
            fixture,
            rx: VecDeque::new(),
            entered: false,
            exited: false,
            closed: false,
            disconnected: false,
            offset: 0,
            fault,
            pattern,
            reads: 0,
            commands: 0,
            wire_rx_bytes: 0,
        }
    }

    fn reject() -> io::Error {
        io::Error::new(io::ErrorKind::InvalidInput, "mock request rejected")
    }

    fn close(&mut self) {
        self.closed = true;
        self.rx.clear();
    }
}

impl Write for MockSerial<'_> {
    fn write(&mut self, request: &[u8]) -> io::Result<usize> {
        if self.closed || self.disconnected || self.exited || !self.rx.is_empty() {
            return Err(Self::reject());
        }
        let response = if !self.entered {
            if request != [0xef, 0x56, 0x80, 0x3b] {
                return Err(Self::reject());
            }
            self.entered = true;
            vec![0xef, 0x56, 0x01, 0xba]
        } else if self.offset < SSA_LEN {
            let len = 40.min(SSA_LEN - self.offset);
            let expected = encoded(
                0x81,
                0x5a,
                &[
                    0x0f,
                    0x2e,
                    (self.offset >> 8) as u8,
                    self.offset as u8,
                    len as u8,
                ],
            );
            if request != expected {
                return Err(Self::reject());
            }
            let faulty_chunk = self.offset == 320;
            let mut frame = encoded(
                0x81,
                if len == 40 { 0x7d } else { 0x77 },
                &self.fixture[self.offset..self.offset + len],
            );
            self.offset += len;
            if faulty_chunk {
                match self.fault {
                    Fault::BadChecksum => {
                        let last = frame.len() - 1;
                        frame[last] ^= 1;
                    }
                    Fault::Truncated => {
                        frame.truncate(frame.len() - 3);
                    }
                    Fault::Disconnect => {
                        self.disconnected = true;
                        frame.clear();
                    }
                    _ => {}
                }
            }
            frame
        } else {
            if request != [0x8b, 0x56, 0x01, 0x1e] {
                return Err(Self::reject());
            }
            self.exited = true;
            if self.fault == Fault::MissingExitAck {
                vec![]
            } else {
                vec![0x8b, 0x56, 0, 0x1f]
            }
        };
        self.commands += 1;
        self.rx.extend(response);
        Ok(request.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Read for MockSerial<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        if self.closed || self.disconnected {
            return Err(io::Error::new(
                io::ErrorKind::ConnectionReset,
                "mock transport closed",
            ));
        }
        if self.rx.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::WouldBlock,
                "mock reply pending or missing",
            ));
        }
        let len = self.pattern[self.reads % self.pattern.len()]
            .min(buffer.len())
            .min(self.rx.len());
        self.reads += 1;
        for byte in &mut buffer[..len] {
            *byte = self.rx.pop_front().unwrap();
        }
        self.wire_rx_bytes += len;
        Ok(len)
    }
}

struct Outcome {
    state: State,
    cleanup: ProtocolCleanup,
    full_read: bool,
    bytes_match: bool,
    vin_matches: bool,
    pre_auth_field: bool,
    commands: usize,
    reads: usize,
    wire_rx_bytes: usize,
    peak_validated_bytes: usize,
    stream_closed: bool,
    readback: Option<[u8; SSA_LEN]>,
}

fn send(port: &mut MockSerial<'_>, command: Command, now: &mut u64) -> Result<(), &'static str> {
    port.write_all(command.bytes())
        .map_err(|_| "mock rejected outgoing request")?;
    *now += 50; // Virtual hardware turnaround; no wall-clock sleep.
    Ok(())
}

fn simulate(
    fixture: &[u8; SSA_LEN],
    pattern: &[usize],
    fault: Fault,
) -> Result<Outcome, &'static str> {
    if pattern.is_empty() || pattern.contains(&0) {
        return Err("invalid fragment pattern");
    }
    let mut session =
        ReadOnlySession::new(MARKERS, Limits::default()).map_err(|_| "invalid configuration")?;
    let mut port = MockSerial::new(fixture, pattern, fault);
    let mut now = 0;
    let entry = session.begin(now).map_err(|_| "entry state failure")?;
    send(&mut port, entry, &mut now)?;
    let mut result = Outcome {
        state: State::New,
        cleanup: ProtocolCleanup::NotAttempted,
        full_read: false,
        bytes_match: false,
        vin_matches: false,
        pre_auth_field: false,
        commands: 0,
        reads: 0,
        wire_rx_bytes: 0,
        peak_validated_bytes: 0,
        stream_closed: false,
        readback: None,
    };
    // Hard iteration cap independent of the session's time/RX budgets.
    for _ in 0..2048 {
        result.peak_validated_bytes = result.peak_validated_bytes.max(session.received_bytes());
        if fault == Fault::Cancel && session.received_bytes() >= 320 {
            session.cancel();
        }
        match session.state() {
            State::Ready => {
                let command = session.read_ssa(now).map_err(|_| "read state failure")?;
                send(&mut port, command, &mut now)?;
            }
            State::SsaReady => {
                let snapshot = session.snapshot().ok_or("completed snapshot missing")?;
                result.full_read = true;
                result.bytes_match = snapshot.bytes() == fixture;
                result.vin_matches = snapshot
                    .vin()
                    .is_some_and(|v| v.as_bytes() == &fixture[0x14..0x25]);
                result.pre_auth_field = snapshot.card_field_status() == CardFieldStatus::Erased;
                result.readback = Some(*snapshot.bytes());
                let command = session.stop(now).map_err(|_| "stop state failure")?;
                send(&mut port, command, &mut now)?;
            }
            State::AwaitEnter | State::AwaitChunk | State::AwaitExit => {
                let mut buffer = [0; 64];
                match port.read(&mut buffer) {
                    Ok(len) => {
                        now += 5;
                        if let Ok(Some(command)) = session.receive(&buffer[..len], now) {
                            send(&mut port, command, &mut now)?;
                        }
                    }
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                        now += 8000;
                        if session.tick(now).is_ok() {
                            return Err("missing reply did not time out");
                        }
                    }
                    Err(_) => session.transport_lost(),
                }
            }
            State::Closed | State::Cancelled | State::Failed(_) => break,
            State::New => return Err("unexpected new session"),
        }
    }
    if !matches!(
        session.state(),
        State::Closed | State::Cancelled | State::Failed(_)
    ) {
        return Err("simulation iteration budget exceeded");
    }
    port.close();
    result.state = session.state();
    result.cleanup = session.cleanup();
    result.commands = port.commands;
    result.reads = port.reads;
    result.wire_rx_bytes = port.wire_rx_bytes;
    result.stream_closed = port.closed;
    // Failed/cancelled partial reads must not escape through the core's API.
    if !result.full_read && session.snapshot().is_some() {
        return Err("partial snapshot exposed");
    }
    Ok(result)
}

fn verify(result: &Outcome, fault: Fault) -> bool {
    let expected_state = match fault {
        Fault::None => State::Closed,
        Fault::BadChecksum => State::Failed(Error::BadChecksum),
        Fault::Truncated | Fault::MissingExitAck => State::Failed(Error::ReplyTimeout),
        Fault::Disconnect => State::Failed(Error::TransportLost),
        Fault::Cancel => State::Cancelled,
    };
    let expected_full = matches!(fault, Fault::None | Fault::MissingExitAck);
    result.state == expected_state
        && result.full_read == expected_full
        && result.stream_closed
        && result.cleanup
            == if fault == Fault::None {
                ProtocolCleanup::Confirmed
            } else {
                ProtocolCleanup::Unconfirmed
            }
        && (!expected_full || (result.bytes_match && result.vin_matches && result.pre_auth_field))
        && (fault != Fault::None || (result.commands == 20 && result.wire_rx_bytes == 776))
}

fn run() -> Result<(), &'static str> {
    if std::env::args_os().len() != 1 {
        return Err("provide a private 714-byte pre-auth fixture on stdin; no arguments");
    }
    let mut bytes = Vec::new();
    io::stdin()
        .take((SSA_LEN + 1) as u64)
        .read_to_end(&mut bytes)
        .map_err(|_| "fixture read failed")?;
    let fixture: [u8; SSA_LEN] = bytes
        .try_into()
        .map_err(|_| "fixture must contain exactly 714 bytes")?;
    if fixture[0x26..0x2e] != [0xff; 8] {
        return Err("fixture does not have the expected pre-auth card field");
    }
    let cases: [(&str, &[usize], Fault); 9] = [
        ("whole_frames", &[64], Fault::None),
        ("fragmented", &[1, 2, 7, 13], Fault::None),
        ("bytewise", &[1], Fault::None),
        ("bad_checksum_chunk_9", &[1, 2, 7, 13], Fault::BadChecksum),
        ("truncated_chunk_9", &[1, 2, 7, 13], Fault::Truncated),
        ("disconnect_chunk_9", &[1, 2, 7, 13], Fault::Disconnect),
        ("missing_exit_ack", &[1, 2, 7, 13], Fault::MissingExitAck),
        ("cancel_after_8_chunks", &[1, 2, 7, 13], Fault::Cancel),
        ("fresh_session_reconnect", &[3, 11, 2], Fault::None),
    ];
    for (name, pattern, fault) in cases {
        let result = simulate(&fixture, pattern, fault)?;
        if !verify(&result, fault) {
            return Err("simulation outcome did not meet expectations");
        }
        if name == "fragmented" {
            if let Some(path) = std::env::var_os("OPENSAAB_TECH2_REPLAY_OUTPUT") {
                let mut file = std::fs::OpenOptions::new()
                    .write(true)
                    .create_new(true)
                    .open(path)
                    .map_err(|_| "private output must be a new writable file")?;
                file.write_all(result.readback.as_ref().ok_or("readback missing")?)
                    .map_err(|_| "private readback save failed")?;
            }
        }
        // Fixed labels, counters and booleans only. Never print fixture/path/VIN.
        println!("{{\"version\":\"{VERSION}\",\"evidence_kind\":\"simulated_serial\",\"scenario\":\"{name}\",\"passed\":true,\"state\":\"{:?}\",\"protocol_cleanup\":\"{:?}\",\"full_read\":{},\"byte_exact\":{},\"vin_matches_fixture\":{},\"pre_auth_card_field\":{},\"commands\":{},\"read_calls\":{},\"wire_rx_bytes\":{},\"peak_validated_bytes\":{},\"mock_stream_closed\":{}}}",
            result.state, result.cleanup, result.full_read, result.bytes_match, result.vin_matches,
            result.pre_auth_field, result.commands, result.reads, result.wire_rx_bytes,
            result.peak_validated_bytes, result.stream_closed);
    }
    Ok(())
}

fn main() {
    if let Err(reason) = run() {
        eprintln!("{reason}");
        std::process::exit(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> [u8; SSA_LEN] {
        let mut data = [0xff; SSA_LEN];
        data[0x14..0x25].copy_from_slice(b"TEST0000000000001");
        data
    }

    #[test]
    fn peer_rejects_erase_and_wrong_read_offset() {
        let data = fixture();
        let mut port = MockSerial::new(&data, &[64], Fault::None);
        assert!(port.write_all(&[0x87, 0x58, 0, 0x0f, 7, 0x0b]).is_err());
        port.write_all(&[0xef, 0x56, 0x80, 0x3b]).unwrap();
        port.read_exact(&mut [0; 4]).unwrap();
        let wrong = encoded(0x81, 0x5a, &[0x0f, 0x2e, 0, 40, 40]);
        assert!(port.write_all(&wrong).is_err());
        assert_eq!(port.commands, 1);
    }

    #[test]
    fn peer_rejects_next_command_before_draining_previous_reply() {
        let data = fixture();
        let mut port = MockSerial::new(&data, &[1], Fault::None);
        port.write_all(&[0xef, 0x56, 0x80, 0x3b]).unwrap();
        let read = encoded(0x81, 0x5a, &[0x0f, 0x2e, 0, 0, 40]);
        assert!(port.write_all(&read).is_err());
    }

    #[test]
    fn synthetic_peer_runs_all_success_and_fault_states() {
        for fault in [
            Fault::None,
            Fault::BadChecksum,
            Fault::Truncated,
            Fault::Disconnect,
            Fault::MissingExitAck,
            Fault::Cancel,
        ] {
            let result = simulate(&fixture(), &[1, 2, 7, 13], fault).unwrap();
            assert!(verify(&result, fault));
        }
    }

    #[test]
    fn invalid_fragment_pattern_is_rejected() {
        assert!(simulate(&fixture(), &[], Fault::None).is_err());
        assert!(simulate(&fixture(), &[0], Fault::None).is_err());
    }
}
