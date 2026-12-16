// SPDX-License-Identifier: MPL-2.0
//! Research-only physical Tech 2 serial companion. No USB driver or write workflow.
//! Hosts own explicit cable selection, exclusive port ownership and physical close.
//! No proprietary firmware, service credentials or vehicle fixtures are included.

use std::fmt;

pub mod keyspan_usa90;
pub mod ssa_write;
pub mod write_session;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const SSA_LEN: usize = 714;
pub const CHUNK_LEN: usize = 40;
pub const SERIAL_BAUD: u32 = 19_200;
pub const ENTER_ACK: [u8; 4] = [0xef, 0x56, 0x01, 0xba];
pub const EXIT_ACK: [u8; 4] = [0x8b, 0x56, 0x00, 0x1f];

/// Current Kotlin source profile, not a newly qualified electrical timing.
pub const RTS_PROFILE_MS: [(bool, u64); 4] = [(true, 100), (false, 50), (true, 150), (false, 0)];

/// Response byte 1 equals `0x55 + payload_len` on physical Tech 2 hardware.
/// Hosts must still supply markers explicitly (`BENCH_TECH2_MARKERS` pins the
/// December 9, 2026 bench capture over genuine FTDI FT232R on macOS ARM64).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ReplyMarkers {
    pub full_chunk: u8,
    pub final_chunk: u8,
}

/// Bench-verified markers on physical Tech 2 legacy hardware (0x55 + 40 = 0x7D,
/// 0x55 + 34 = 0x77) captured December 9, 2026 over genuine FTDI FT232R.
pub const BENCH_TECH2_MARKERS: ReplyMarkers = ReplyMarkers {
    full_chunk: 0x7d,
    final_chunk: 0x77,
};

#[derive(Clone, Copy, Debug)]
pub struct Limits {
    pub enter_timeout_ms: u64,
    pub reply_timeout_ms: u64,
    pub total_timeout_ms: u64,
    pub max_receive_calls: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            enter_timeout_ms: 8_000,
            reply_timeout_ms: 5_000,
            total_timeout_ms: 120_000,
            max_receive_calls: 2_048,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    InvalidLimits,
    InvalidState,
    ClockRegressed,
    ReplyTimeout,
    TotalTimeout,
    ReceiveLimit,
    UnexpectedData,
    BadHeader,
    BadMarker,
    BadChecksum,
    BadAck,
    TransportLost,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum State {
    New,
    AwaitEnter,
    Ready,
    AwaitChunk,
    SsaReady,
    AwaitExit,
    Closed,
    Cancelled,
    Failed(Error),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProtocolCleanup {
    NotAttempted,
    Unconfirmed,
    Confirmed,
}

/// These are the only available wire operations. No arbitrary command builder,
/// restart, erase, prepare, card flash or security write is exposed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CommandKind {
    EnterDownload,
    ReadSsa { offset: u16, len: u8 },
    ExitWithoutRestart,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Command {
    pub kind: CommandKind,
    bytes: Vec<u8>,
}

impl Command {
    pub fn bytes(&self) -> &[u8] {
        &self.bytes
    }

    fn new(kind: CommandKind, opcode: u8, params: &[u8]) -> Self {
        let mut bytes = vec![opcode, 0x55 + params.len() as u8];
        bytes.extend_from_slice(params);
        bytes.push(0u8.wrapping_sub(bytes.iter().fold(0u8, |sum, b| sum.wrapping_add(*b))));
        Self { kind, bytes }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CardFieldStatus {
    Erased,
    NonErased,
}

/// Exactly 714 received bytes. This is not a full card image or an ECU grant.
/// Raw bytes/VIN must stay in private host storage and out of public logs.
pub struct SsaSnapshot([u8; SSA_LEN]);

impl fmt::Debug for SsaSnapshot {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("SsaSnapshot { bytes: [REDACTED; 714] }")
    }
}

impl SsaSnapshot {
    pub fn bytes(&self) -> &[u8; SSA_LEN] {
        &self.0
    }

    /// Basic field validation only; not VIN authenticity or vehicle identity.
    pub fn vin(&self) -> Option<&str> {
        let field = &self.0[0x14..0x14 + 17];
        if field
            .iter()
            .all(|b| (b.is_ascii_uppercase() || b.is_ascii_digit()) && !b"IOQ".contains(b))
        {
            std::str::from_utf8(field).ok()
        } else {
            None
        }
    }

    /// Legacy non-FF heuristic, deliberately never named "authorized".
    pub fn card_field_status(&self) -> CardFieldStatus {
        if self.0[0x26..0x2e].iter().all(|b| *b == 0xff) {
            CardFieldStatus::Erased
        } else {
            CardFieldStatus::NonErased
        }
    }
}

/// One outstanding request at a time; no implicit retry or reconnection.
/// Every I/O callback and idle tick supplies the same monotonic millisecond clock.
/// Partial frames are bounded; extra/coalesced unsolicited bytes fail closed.
pub struct ReadOnlySession {
    state: State,
    cleanup: ProtocolCleanup,
    markers: ReplyMarkers,
    limits: Limits,
    started_ms: u64,
    last_ms: u64,
    sent_ms: u64,
    receive_calls: usize,
    frame: Vec<u8>,
    data: SsaSnapshot,
    offset: usize,
    chunk_len: usize,
}

impl ReadOnlySession {
    pub fn new(markers: ReplyMarkers, limits: Limits) -> Result<Self, Error> {
        if limits.enter_timeout_ms == 0
            || limits.reply_timeout_ms == 0
            || limits.total_timeout_ms < limits.enter_timeout_ms
            || limits.total_timeout_ms < limits.reply_timeout_ms
            || limits.max_receive_calls == 0
        {
            return Err(Error::InvalidLimits);
        }
        Ok(Self {
            state: State::New,
            cleanup: ProtocolCleanup::NotAttempted,
            markers,
            limits,
            started_ms: 0,
            last_ms: 0,
            sent_ms: 0,
            receive_calls: 0,
            frame: Vec::with_capacity(CHUNK_LEN + 3),
            data: SsaSnapshot([0; SSA_LEN]),
            offset: 0,
            chunk_len: 0,
        })
    }

    pub fn state(&self) -> State {
        self.state
    }

    pub fn cleanup(&self) -> ProtocolCleanup {
        self.cleanup
    }

    pub fn received_bytes(&self) -> usize {
        self.offset
    }

    pub fn snapshot(&self) -> Option<&SsaSnapshot> {
        if self.offset == SSA_LEN && matches!(self.state, State::SsaReady | State::Closed) {
            Some(&self.data)
        } else {
            None
        }
    }

    /// Call only after explicit transport selection, ownership and configuration.
    pub fn begin(&mut self, now_ms: u64) -> Result<Command, Error> {
        if self.state != State::New {
            return Err(Error::InvalidState);
        }
        self.started_ms = now_ms;
        self.last_ms = now_ms;
        self.sent_ms = now_ms;
        self.state = State::AwaitEnter;
        self.cleanup = ProtocolCleanup::Unconfirmed;
        Ok(Command::new(CommandKind::EnterDownload, 0xef, &[0x80]))
    }

    pub fn read_ssa(&mut self, now_ms: u64) -> Result<Command, Error> {
        if self.state != State::Ready {
            return Err(Error::InvalidState);
        }
        self.tick(now_ms)?;
        Ok(self.next_chunk(now_ms))
    }

    /// Warm exit from Download Mode (`8B 56 01 1E`, mode `0x01`).
    /// Verified in Tech 2 M68K boot ROM (`eprom.bin` `$00282A–$002882`, `$003362`):
    /// all `0x8B` modes first return flash chips to Read-Array mode and emit the
    /// identical ACK `8B 56 00 1F` (`EXIT_ACK`), then branch on the mode byte:
    /// - `0x01` jumps cleanly to ROM warm startup (`$009018` -> `$17424`).
    /// - `0x00` forces a cold double-bus-fault reset (`SP=0xFFFFFFFF; JMP $000501`).
    ///
    /// Hosts that want to keep the handheld in Download Mode without restarting
    /// simply hold the session open after `SsaReady` instead of calling `stop()`.
    pub fn stop(&mut self, now_ms: u64) -> Result<Command, Error> {
        if !matches!(self.state, State::Ready | State::SsaReady) {
            return Err(Error::InvalidState);
        }
        self.tick(now_ms)?;
        self.state = State::AwaitExit;
        self.sent_ms = now_ms;
        Ok(Command::new(CommandKind::ExitWithoutRestart, 0x8b, &[0x01]))
    }

    fn next_chunk(&mut self, now_ms: u64) -> Command {
        self.chunk_len = CHUNK_LEN.min(SSA_LEN - self.offset);
        self.state = State::AwaitChunk;
        self.sent_ms = now_ms;
        let offset = self.offset as u16;
        // 24-bit big-endian address inside segment 0x0F: 0x2E0000 + offset.
        Command::new(
            CommandKind::ReadSsa {
                offset,
                len: self.chunk_len as u8,
            },
            0x81,
            &[
                0x0f,
                0x2e,
                (offset >> 8) as u8,
                offset as u8,
                self.chunk_len as u8,
            ],
        )
    }

    pub fn receive(&mut self, bytes: &[u8], now_ms: u64) -> Result<Option<Command>, Error> {
        if !matches!(
            self.state,
            State::AwaitEnter | State::AwaitChunk | State::AwaitExit
        ) {
            return Err(Error::InvalidState);
        }
        self.tick(now_ms)?;
        if self.receive_calls >= self.limits.max_receive_calls {
            return self.fail(Error::ReceiveLimit);
        }
        self.receive_calls += 1;
        let expected_len = if self.state == State::AwaitChunk {
            self.chunk_len + 3
        } else {
            4
        };
        if bytes.len() > expected_len - self.frame.len() {
            return self.fail(Error::UnexpectedData);
        }
        self.frame.extend_from_slice(bytes);
        if self.frame.len() < expected_len {
            return Ok(None);
        }
        let expected_header = match self.state {
            State::AwaitEnter => 0xef,
            State::AwaitChunk => 0x81,
            State::AwaitExit => 0x8b,
            _ => unreachable!(),
        };
        if self.frame[0] != expected_header {
            return self.fail(Error::BadHeader);
        }
        if self.frame.iter().fold(0u8, |sum, b| sum.wrapping_add(*b)) != 0 {
            return self.fail(Error::BadChecksum);
        }
        match self.state {
            State::AwaitEnter => {
                if self.frame != ENTER_ACK {
                    return self.fail(Error::BadAck);
                }
                self.state = State::Ready;
            }
            State::AwaitExit => {
                if self.frame != EXIT_ACK {
                    return self.fail(Error::BadAck);
                }
                self.state = State::Closed;
                self.cleanup = ProtocolCleanup::Confirmed;
            }
            State::AwaitChunk => {
                let marker = if self.chunk_len == CHUNK_LEN {
                    self.markers.full_chunk
                } else {
                    self.markers.final_chunk
                };
                if self.frame[1] != marker {
                    return self.fail(Error::BadMarker);
                }
                self.data.0[self.offset..self.offset + self.chunk_len]
                    .copy_from_slice(&self.frame[2..2 + self.chunk_len]);
                self.offset += self.chunk_len;
                self.frame.fill(0);
                self.frame.clear();
                if self.offset < SSA_LEN {
                    return Ok(Some(self.next_chunk(now_ms)));
                }
                self.state = State::SsaReady;
            }
            _ => unreachable!(),
        }
        self.frame.fill(0);
        self.frame.clear();
        Ok(None)
    }

    /// Call while idle as well as before I/O. Deadlines are never extended by RX.
    pub fn tick(&mut self, now_ms: u64) -> Result<(), Error> {
        if matches!(
            self.state,
            State::New | State::Closed | State::Cancelled | State::Failed(_)
        ) {
            return Err(Error::InvalidState);
        }
        if now_ms < self.last_ms {
            return self.fail(Error::ClockRegressed);
        }
        self.last_ms = now_ms;
        if now_ms - self.started_ms >= self.limits.total_timeout_ms {
            return self.fail(Error::TotalTimeout);
        }
        let timeout = match self.state {
            State::AwaitEnter => Some(self.limits.enter_timeout_ms),
            State::AwaitChunk | State::AwaitExit => Some(self.limits.reply_timeout_ms),
            _ => None,
        };
        if timeout.is_some_and(|limit| now_ms - self.sent_ms >= limit) {
            return self.fail(Error::ReplyTimeout);
        }
        Ok(())
    }

    pub fn cancel(&mut self) {
        if !matches!(
            self.state,
            State::Closed | State::Cancelled | State::Failed(_)
        ) {
            self.clear_data();
            self.state = State::Cancelled;
        }
    }

    /// Host must cancel native I/O and close its handle after any terminal error.
    pub fn transport_lost(&mut self) {
        if !matches!(
            self.state,
            State::Closed | State::Cancelled | State::Failed(_)
        ) {
            let _: Result<(), Error> = self.fail(Error::TransportLost);
        }
    }

    fn fail<T>(&mut self, error: Error) -> Result<T, Error> {
        self.clear_data();
        self.state = State::Failed(error);
        Err(error)
    }

    fn clear_data(&mut self) {
        // Hygiene only; not a guarantee of cryptographic memory erasure.
        self.data.0.fill(0);
        self.frame.fill(0);
        self.frame.clear();
        self.offset = 0;
    }
}

impl Drop for ReadOnlySession {
    fn drop(&mut self) {
        self.clear_data();
    }
}
