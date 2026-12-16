// SPDX-License-Identifier: MPL-2.0
//! Canonical I/O-free physical Tech 2 SSA verified write-back state machine.
//!
//! Shared between macOS and Android (via JNI). Handles:
//! - `AutoSecurityAccess` (`Read -> OpenSAAB API -> Pre-erase exact match -> Write -> 714/714 readback -> Exit`)
//! - `InjectBinary` (714-byte validated Saab SSA `.bin` -> physical card)
//! - `InitBlank` (714 x `0xFF` written through the unified `WriteSsa` sequence, matching NoMoreGlobal)
//! - `RestoreBackup` (both in-session after a post-erase error and post-crash on reopen)
//!
//! Safety invariants enforced inside this state machine:
//! 1. Wrong-card sector-7 gate: refuses to erase unless the physical card reads `0xB1` or
//!    all-`0xFF` AND the 4 strategic tail probes in `0x2E02CA..0x2FFFFF` are all `0xFF`.
//! 2. Explicit host backup pause (`AwaitHostBackup`): the host MUST atomically `fsync` its
//!    714-byte backup and recovery journal BEFORE calling `confirm_backup_and_erase()`.
//! 3. Buffered `0x87`/`0x88` erase-status phase: waits `erase_settle_ms` and drains unsolicited
//!    bytes before first `0x88` poll; accepts `Ready` ONLY from a valid checksummed reply
//!    following a post-drain `0x88` poll; retries garbled/unknown replies within one strict
//!    monotonic 30 s deadline; never treats an empty FTDI read as `Ready`; drains again before
//!    Prepare Step 1.
//! 4. Prepare Step 2 uses `0x2E02CA` (`BASE + 714`) and records the returned 16-bit checksum.
//! 5. Non-cancellable critical section from `0x87` erase transmission through 714/714 readback.
//! 6. Full 714/714 readback completes BEFORE warm exit (`8B 56 01 1E`), proving flash persistence
//!    prior to exit. Post-erase failures transition to `RecoverableInSession` while still in
//!    Download Mode so the host can invoke `begin_in_session_restore()` or `stop()`.

use crate::ssa_write::{
    self, ErasePollState, ACK_ERASE_BUSY, ACK_ERASE_READY, SECTOR_TAIL_PROBE_ADDRS, SSA_BASE_ADDR,
};
use crate::{CHUNK_LEN, ENTER_ACK, EXIT_ACK, ProtocolCleanup, ReplyMarkers, SSA_LEN};

#[derive(Clone, Copy, Debug)]
pub struct WriteLimits {
    pub enter_timeout_ms: u64,
    pub reply_timeout_ms: u64,
    pub erase_settle_ms: u64,
    pub erase_poll_interval_ms: u64,
    pub erase_poll_reply_timeout_ms: u64,
    pub erase_timeout_ms: u64,
    pub post_erase_drain_ms: u64,
    pub total_timeout_ms: u64,
    pub max_receive_calls: usize,
}

impl Default for WriteLimits {
    fn default() -> Self {
        Self {
            enter_timeout_ms: 10_000,
            reply_timeout_ms: 5_000,
            erase_settle_ms: 100,
            erase_poll_interval_ms: 150,
            erase_poll_reply_timeout_ms: 5_000,
            erase_timeout_ms: 30_000,
            post_erase_drain_ms: 50,
            total_timeout_ms: 180_000,
            max_receive_calls: 8_192,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum WriteMode {
    AutoSecurityAccess {
        expected_pre_auth: [u8; SSA_LEN],
        target_post_auth: [u8; SSA_LEN],
    },
    InjectBinary {
        target: [u8; SSA_LEN],
        skip_if_identical: bool,
    },
    InitBlank,
    RestoreBackup {
        backup: [u8; SSA_LEN],
        expected_pre_erase: Option<[u8; SSA_LEN]>,
        expected_target: Option<[u8; SSA_LEN]>,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WriteError {
    InvalidLimits,
    InvalidTarget,
    InvalidState,
    ClockRegressed,
    ReplyTimeout,
    EraseTimeout,
    TotalTimeout,
    ReceiveLimit,
    UnexpectedData,
    BadHeader,
    BadMarker,
    BadChecksum,
    BadAck,
    NonSaabCardHeader,
    SectorTailNotBlank,
    PreEraseIdentityMismatch,
    RestorePreconditionFailed,
    ReadbackMismatch { first_diff_offset: usize },
    CancelDeferredDuringFlash,
    TransportLost,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WritePhase {
    New,
    AwaitEnter,
    PreRead,
    TailProbe,
    AwaitHostBackup,
    EraseSettle,
    ErasePoll,
    PostEraseDrain,
    AwaitPrepareWriteAck,
    AwaitPrepareChecksum,
    WriteChunk(u8),
    VerifyRead,
    VerifiedReady,
    SkippedIdentical,
    AwaitExit,
    Closed,
    RecoverableInSession(WriteError),
    Cancelled,
    Failed(WriteError),
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct WriteOutcome {
    pub sector_tail_blank: bool,
    pub backup_confirmed: bool,
    pub erase_sent: bool,
    pub erase_confirmed: bool,
    pub prepare_checksum_u16: Option<u16>,
    pub write_chunks_acked: u8,
    pub readback_exact_match: bool,
    pub skipped_identical: bool,
    pub exit_confirmed: bool,
    pub garbled_erase_replies: u32,
    pub unsolicited_erase_bytes_drained: u32,
    pub cancel_deferred: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum WriteStep {
    None,
    Send(Vec<u8>),
}

pub fn is_all_ff(bytes: &[u8]) -> bool {
    bytes.iter().all(|&b| b == 0xff)
}

pub fn valid_vin(bytes: &[u8; SSA_LEN]) -> Option<&str> {
    let field = &bytes[0x14..0x14 + 17];
    if field
        .iter()
        .all(|b| (b.is_ascii_uppercase() || b.is_ascii_digit()) && !b"IOQ".contains(b))
    {
        std::str::from_utf8(field).ok()
    } else {
        None
    }
}

pub fn is_saab_ssa_card(bytes: &[u8; SSA_LEN]) -> bool {
    bytes[0] == 0xb1 || is_all_ff(bytes)
}

fn ssa_word(bytes: &[u8; SSA_LEN], pos: usize) -> u16 {
    u16::from_be_bytes([bytes[pos], bytes[pos + 1]])
}

fn ssa_seed_records(bytes: &[u8; SSA_LEN]) -> Result<Vec<usize>, WriteError> {
    let mut rows = Vec::new();
    let mut p = 0x132usize;
    while p <= SSA_LEN - 8 {
        if bytes[p..p + 8].iter().all(|&b| b == 0xff) {
            p += 8;
            continue;
        }
        if ssa_word(bytes, p) == 0xffff
            || (ssa_word(bytes, p + 2) >> 8) != 3
            || ssa_word(bytes, p + 4) == 0xffff
        {
            return Err(WriteError::InvalidTarget);
        }
        rows.push(p);
        p += 8;
    }
    Ok(rows)
}

/// Exact byte-for-byte parity with `SsaData.validateReplyAllowingPostAuth` / `security::validate_reply_allowing_post_auth`:
/// accepts either `[PRE-AUTH]` or prior-session `[POST-AUTH]` input (header `0xB1`, valid VIN,
/// valid seed record layout at `0x132..`), verifies `[POST-AUTH]` output (header `0xB1 0x00`,
/// identical VIN, printable ASCII auth codes at `0x26..0x2e`, identical seed record positions,
/// unchanged seed/algo bytes `[p..p+6]`, filled keys `[p+6..p+8] != 0xFFFF`), and rejects any
/// mutation outside `0x00..0x14`, `0x25`, `0x26..0x2e`, and `[p+6..p+8]`.
pub fn validate_auto_security_target(
    pre: &[u8; SSA_LEN],
    post: &[u8; SSA_LEN],
) -> Result<(), WriteError> {
    if pre[0] != 0xb1 || post[0] != 0xb1 || post[1] != 0 {
        return Err(WriteError::InvalidTarget);
    }
    let Some(pre_vin) = valid_vin(pre) else {
        return Err(WriteError::InvalidTarget);
    };
    let Some(post_vin) = valid_vin(post) else {
        return Err(WriteError::InvalidTarget);
    };
    if pre_vin != post_vin {
        return Err(WriteError::InvalidTarget);
    }
    if !post[0x26..0x2e].iter().all(|&b| (0x20..=0x7e).contains(&b)) {
        return Err(WriteError::InvalidTarget);
    }
    let pre_rows = ssa_seed_records(pre)?;
    let pre_codes_erased = pre[0x26..0x2e].iter().all(|&b| b == 0xff);
    if pre_codes_erased && pre_rows.is_empty() {
        return Err(WriteError::InvalidTarget);
    }
    let post_rows = ssa_seed_records(post)?;
    if pre_rows != post_rows {
        return Err(WriteError::InvalidTarget);
    }
    let mut allowed = [false; SSA_LEN];
    allowed[..0x14].fill(true);
    allowed[0x25] = true;
    allowed[0x26..0x2e].fill(true);
    for p in pre_rows {
        if pre[p..p + 6] != post[p..p + 6] {
            return Err(WriteError::InvalidTarget);
        }
        if ssa_word(post, p + 6) == 0xffff {
            return Err(WriteError::InvalidTarget);
        }
        allowed[p + 6] = true;
        allowed[p + 7] = true;
    }
    if !(0..SSA_LEN).all(|i| pre[i] == post[i] || allowed[i]) {
        return Err(WriteError::InvalidTarget);
    }
    Ok(())
}

pub fn is_half_written_prefix(live: &[u8; SSA_LEN], reference: &[u8; SSA_LEN]) -> bool {
    let mut off = 0usize;
    while off <= SSA_LEN {
        if live[..off] == reference[..off] && is_all_ff(&live[off..]) {
            return true;
        }
        if off == SSA_LEN {
            break;
        }
        off = (off + CHUNK_LEN).min(SSA_LEN);
    }
    false
}

pub fn is_restore_candidate_card(
    live: &[u8; SSA_LEN],
    backup: &[u8; SSA_LEN],
    expected_pre: Option<&[u8; SSA_LEN]>,
    expected_target: Option<&[u8; SSA_LEN]>,
) -> bool {
    if !is_saab_ssa_card(live) {
        return false;
    }
    if is_all_ff(live) || live == backup {
        return true;
    }
    if expected_pre.is_some_and(|p| live == p) {
        return true;
    }
    if expected_target.is_some_and(|t| live == t || is_half_written_prefix(live, t)) {
        return true;
    }
    is_half_written_prefix(live, backup)
}

pub struct VerifiedWriteSession {
    mode: WriteMode,
    target: [u8; SSA_LEN],
    markers: ReplyMarkers,
    limits: WriteLimits,
    phase: WritePhase,
    cleanup: ProtocolCleanup,
    outcome: WriteOutcome,
    started_ms: u64,
    enter_started_ms: u64,
    enter_attempts: u8,
    last_ms: u64,
    sent_ms: u64,
    erase_sent_ms: u64,
    erase_ready_ms: u64,
    next_poll_ms: u64,
    poll_in_flight: bool,
    receive_calls: usize,
    frame: Vec<u8>,
    pre_read: [u8; SSA_LEN],
    pre_read_valid: bool,
    enter_acked: bool,
    verify_read: [u8; SSA_LEN],
    offset: usize,
    chunk_len: usize,
    tail_probe_index: usize,
    write_chunks: Vec<Vec<u8>>,
    in_session_restore_active: bool,
}

impl VerifiedWriteSession {
    pub fn new(
        mode: WriteMode,
        markers: ReplyMarkers,
        limits: WriteLimits,
    ) -> Result<Self, WriteError> {
        if limits.enter_timeout_ms == 0
            || limits.reply_timeout_ms == 0
            || limits.erase_timeout_ms == 0
            || limits.erase_poll_reply_timeout_ms == 0
            || limits.total_timeout_ms < limits.erase_timeout_ms
            || limits.total_timeout_ms < limits.enter_timeout_ms
            || limits.max_receive_calls == 0
        {
            return Err(WriteError::InvalidLimits);
        }

        let target = match &mode {
            WriteMode::AutoSecurityAccess {
                expected_pre_auth,
                target_post_auth,
            } => {
                validate_auto_security_target(expected_pre_auth, target_post_auth)?;
                *target_post_auth
            }
            WriteMode::InjectBinary { target, .. } => {
                if !is_all_ff(target) && (target[0] != 0xb1 || valid_vin(target).is_none()) {
                    return Err(WriteError::InvalidTarget);
                }
                *target
            }
            WriteMode::InitBlank => [0xff; SSA_LEN],
            WriteMode::RestoreBackup { backup, .. } => {
                if !is_saab_ssa_card(backup) {
                    return Err(WriteError::InvalidTarget);
                }
                if backup[0] == 0xb1 && valid_vin(backup).is_none() {
                    return Err(WriteError::InvalidTarget);
                }
                *backup
            }
        };

        let write_chunks = ssa_write::build_all_ssa_write_chunks(&target)
            .map_err(|_| WriteError::InvalidTarget)?;

        Ok(Self {
            mode,
            target,
            markers,
            limits,
            phase: WritePhase::New,
            cleanup: ProtocolCleanup::NotAttempted,
            outcome: WriteOutcome::default(),
            started_ms: 0,
            enter_started_ms: 0,
            enter_attempts: 0,
            last_ms: 0,
            sent_ms: 0,
            erase_sent_ms: 0,
            erase_ready_ms: 0,
            next_poll_ms: 0,
            poll_in_flight: false,
            receive_calls: 0,
            frame: Vec::with_capacity(64),
            pre_read: [0; SSA_LEN],
            pre_read_valid: false,
            enter_acked: false,
            verify_read: [0; SSA_LEN],
            offset: 0,
            chunk_len: 0,
            tail_probe_index: 0,
            write_chunks,
            in_session_restore_active: false,
        })
    }

    pub fn phase(&self) -> WritePhase {
        self.phase
    }

    pub fn cleanup(&self) -> ProtocolCleanup {
        self.cleanup
    }

    pub fn outcome(&self) -> WriteOutcome {
        self.outcome
    }

    pub fn enter_attempts(&self) -> u8 {
        self.enter_attempts
    }

    pub fn current_chunk_index(&self) -> usize {
        (self.offset / CHUNK_LEN).min(17) + 1
    }

    pub fn tail_probe_index(&self) -> usize {
        self.tail_probe_index
    }

    pub fn is_cancel_locked(&self) -> bool {
        matches!(
            self.phase,
            WritePhase::EraseSettle
                | WritePhase::ErasePoll
                | WritePhase::PostEraseDrain
                | WritePhase::AwaitPrepareWriteAck
                | WritePhase::AwaitPrepareChecksum
                | WritePhase::WriteChunk(_)
                | WritePhase::VerifyRead
        )
    }

    pub fn pre_write_snapshot(&self) -> Option<&[u8; SSA_LEN]> {
        if self.pre_read_valid {
            Some(&self.pre_read)
        } else {
            None
        }
    }

    pub fn verified_snapshot(&self) -> Option<&[u8; SSA_LEN]> {
        if self.outcome.readback_exact_match
            && matches!(
                self.phase,
                WritePhase::VerifiedReady | WritePhase::AwaitExit | WritePhase::Closed
            )
        {
            Some(&self.verify_read)
        } else {
            None
        }
    }

    pub fn progress_bytes(&self) -> usize {
        match self.phase {
            WritePhase::PreRead => self.offset,
            WritePhase::WriteChunk(i) => (i as usize * CHUNK_LEN).min(SSA_LEN),
            WritePhase::VerifyRead => self.offset,
            WritePhase::VerifiedReady
            | WritePhase::SkippedIdentical
            | WritePhase::AwaitExit
            | WritePhase::Closed => SSA_LEN,
            _ => 0,
        }
    }

    pub fn begin(&mut self, now_ms: u64) -> Result<Vec<u8>, WriteError> {
        if self.phase != WritePhase::New {
            return Err(WriteError::InvalidState);
        }
        self.started_ms = now_ms;
        self.enter_started_ms = now_ms;
        self.enter_attempts = 1;
        self.last_ms = now_ms;
        self.sent_ms = now_ms;
        self.phase = WritePhase::AwaitEnter;
        self.cleanup = ProtocolCleanup::Unconfirmed;
        Ok(vec![0xef, 0x56, 0x80, 0x3b])
    }

    /// Host MUST atomically `fsync` `pre_write_snapshot()` + recovery journal BEFORE calling this.
    pub fn confirm_backup_and_erase(&mut self, now_ms: u64) -> Result<Vec<u8>, WriteError> {
        if self.phase != WritePhase::AwaitHostBackup {
            return Err(WriteError::InvalidState);
        }
        self.advance_clock(now_ms)?;
        self.outcome.backup_confirmed = true;
        Ok(self.start_erase(now_ms))
    }

    /// Invoked after a post-erase error (`RecoverableInSession`) while Download Mode is still open.
    /// In `RestoreBackup` mode rewrites the original `backup`; in all other modes rewrites `pre_read`.
    /// Resets `started_ms` so recovery gets a fresh total window even after a long erase timeout.
    pub fn begin_in_session_restore(&mut self, now_ms: u64) -> Result<Vec<u8>, WriteError> {
        if !matches!(self.phase, WritePhase::RecoverableInSession(_)) {
            return Err(WriteError::InvalidState);
        }
        if now_ms < self.last_ms {
            return self.fail_or_recover(WriteError::ClockRegressed);
        }
        self.last_ms = now_ms;
        self.started_ms = now_ms;
        let restore_target = match &self.mode {
            WriteMode::RestoreBackup { backup, .. } => *backup,
            _ => {
                if !self.pre_read_valid {
                    return Err(WriteError::InvalidState);
                }
                self.pre_read
            }
        };
        self.target = restore_target;
        self.write_chunks = ssa_write::build_all_ssa_write_chunks(&self.target)
            .map_err(|_| WriteError::InvalidTarget)?;
        self.in_session_restore_active = true;
        self.outcome.erase_confirmed = false;
        self.outcome.prepare_checksum_u16 = None;
        self.outcome.write_chunks_acked = 0;
        self.outcome.readback_exact_match = false;
        Ok(self.start_erase(now_ms))
    }

    /// Warm exit (`8B 56 01 1E`). Exempt from `total_timeout_ms` so Download Mode can ALWAYS be
    /// exited cleanly after verification, skip, backup pause, post-erase recovery, or pre-erase
    /// rejection/cancel once Download Mode was entered.
    pub fn stop(&mut self, now_ms: u64) -> Result<Vec<u8>, WriteError> {
        let allowed = matches!(
            self.phase,
            WritePhase::AwaitHostBackup
                | WritePhase::VerifiedReady
                | WritePhase::SkippedIdentical
                | WritePhase::RecoverableInSession(_)
        ) || (self.enter_acked
            && self.cleanup != ProtocolCleanup::Confirmed
            && matches!(self.phase, WritePhase::Failed(_) | WritePhase::Cancelled));
        if !allowed {
            return Err(WriteError::InvalidState);
        }
        if now_ms < self.last_ms {
            return Err(WriteError::ClockRegressed);
        }
        self.last_ms = now_ms;
        self.frame.clear();
        self.phase = WritePhase::AwaitExit;
        self.sent_ms = now_ms;
        Ok(vec![0x8b, 0x56, 0x01, 0x1e])
    }

    pub fn cancel(&mut self) -> Result<(), WriteError> {
        if self.is_cancel_locked() {
            self.outcome.cancel_deferred = true;
            return Err(WriteError::CancelDeferredDuringFlash);
        }
        if !matches!(
            self.phase,
            WritePhase::Closed | WritePhase::Cancelled | WritePhase::Failed(_)
        ) {
            self.phase = WritePhase::Cancelled;
        }
        Ok(())
    }

    pub fn transport_lost(&mut self) {
        if !matches!(
            self.phase,
            WritePhase::Closed | WritePhase::Cancelled | WritePhase::Failed(_)
        ) {
            self.phase = WritePhase::Failed(WriteError::TransportLost);
        }
    }

    fn start_erase(&mut self, now_ms: u64) -> Vec<u8> {
        self.frame.clear();
        self.poll_in_flight = false;
        self.erase_sent_ms = now_ms;
        self.sent_ms = now_ms;
        self.next_poll_ms = now_ms.saturating_add(self.limits.erase_settle_ms);
        self.outcome.erase_sent = true;
        self.phase = WritePhase::EraseSettle;
        ssa_write::cmd_erase_ssa_sector().to_vec()
    }

    fn next_read_chunk(&mut self, now_ms: u64) -> Vec<u8> {
        self.chunk_len = CHUNK_LEN.min(SSA_LEN - self.offset);
        self.sent_ms = now_ms;
        self.frame.clear();
        let addr = SSA_BASE_ADDR + self.offset as u32;
        ssa_write::cmd_read_sector_chunk(addr, self.chunk_len as u8)
            .expect("SSA read chunk in bounds")
    }

    fn next_tail_probe(&mut self, now_ms: u64) -> Vec<u8> {
        self.chunk_len = CHUNK_LEN;
        self.sent_ms = now_ms;
        self.frame.clear();
        let addr = SECTOR_TAIL_PROBE_ADDRS[self.tail_probe_index];
        ssa_write::cmd_read_sector_chunk(addr, CHUNK_LEN as u8)
            .expect("Sector 7 tail probe in bounds")
    }

    fn advance_clock(&mut self, now_ms: u64) -> Result<(), WriteError> {
        if now_ms < self.last_ms {
            return self.fail_or_recover(WriteError::ClockRegressed);
        }
        self.last_ms = now_ms;
        // Exempt AwaitExit from total_timeout_ms so warm-exit ACK can always finish cleanly.
        if self.phase != WritePhase::AwaitExit
            && now_ms.saturating_sub(self.started_ms) >= self.limits.total_timeout_ms
        {
            return self.fail_or_recover(WriteError::TotalTimeout);
        }
        Ok(())
    }

    fn fail_or_recover<T>(&mut self, err: WriteError) -> Result<T, WriteError> {
        self.frame.clear();
        if self.outcome.erase_sent
            && !matches!(
                err,
                WriteError::TransportLost | WriteError::ClockRegressed | WriteError::TotalTimeout
            )
            && !matches!(self.phase, WritePhase::AwaitExit)
        {
            self.phase = WritePhase::RecoverableInSession(err);
        } else {
            self.phase = WritePhase::Failed(err);
        }
        Err(err)
    }

    /// Idle clock tick. Drives post-`0x87` settle drain, `0x88` erase polling cadence,
    /// post-Ready drain before Prepare Step 1, and monotonic deadlines.
    pub fn tick(&mut self, now_ms: u64) -> Result<WriteStep, WriteError> {
        if matches!(
            self.phase,
            WritePhase::New
                | WritePhase::AwaitHostBackup
                | WritePhase::VerifiedReady
                | WritePhase::SkippedIdentical
                | WritePhase::Closed
                | WritePhase::RecoverableInSession(_)
                | WritePhase::Cancelled
                | WritePhase::Failed(_)
        ) {
            return Ok(WriteStep::None);
        }
        self.advance_clock(now_ms)?;

        match self.phase {
            WritePhase::EraseSettle => {
                if now_ms.saturating_sub(self.erase_sent_ms) >= self.limits.erase_timeout_ms {
                    return self.fail_or_recover(WriteError::EraseTimeout);
                }
                if now_ms >= self.next_poll_ms {
                    self.frame.clear();
                    self.phase = WritePhase::ErasePoll;
                    self.poll_in_flight = true;
                    self.sent_ms = now_ms;
                    return Ok(WriteStep::Send(ssa_write::cmd_poll_erase_status().to_vec()));
                }
                Ok(WriteStep::None)
            }
            WritePhase::ErasePoll => {
                if now_ms.saturating_sub(self.erase_sent_ms) >= self.limits.erase_timeout_ms {
                    return self.fail_or_recover(WriteError::EraseTimeout);
                }
                if self.poll_in_flight {
                    if now_ms.saturating_sub(self.sent_ms) >= self.limits.erase_poll_reply_timeout_ms
                    {
                        // Single poll timed out inside the 30 s monotonic erase window: retry poll.
                        self.frame.clear();
                        self.sent_ms = now_ms;
                        return Ok(WriteStep::Send(ssa_write::cmd_poll_erase_status().to_vec()));
                    }
                    return Ok(WriteStep::None);
                }
                if now_ms >= self.next_poll_ms {
                    self.frame.clear();
                    self.poll_in_flight = true;
                    self.sent_ms = now_ms;
                    return Ok(WriteStep::Send(ssa_write::cmd_poll_erase_status().to_vec()));
                }
                Ok(WriteStep::None)
            }
            WritePhase::PostEraseDrain => {
                if now_ms.saturating_sub(self.erase_ready_ms) >= self.limits.post_erase_drain_ms {
                    self.frame.clear();
                    self.phase = WritePhase::AwaitPrepareWriteAck;
                    self.sent_ms = now_ms;
                    return Ok(WriteStep::Send(ssa_write::cmd_prepare_write_word()));
                }
                Ok(WriteStep::None)
            }
            WritePhase::AwaitEnter => {
                if now_ms.saturating_sub(self.enter_started_ms) >= self.limits.enter_timeout_ms {
                    return self.fail_or_recover(WriteError::ReplyTimeout);
                }
                if self.frame.is_empty()
                    && self.enter_attempts < 6
                    && now_ms.saturating_sub(self.sent_ms) >= 1_500
                {
                    self.enter_attempts += 1;
                    self.sent_ms = now_ms;
                    return Ok(WriteStep::Send(vec![0xef, 0x56, 0x80, 0x3b]));
                }
                Ok(WriteStep::None)
            }
            WritePhase::PreRead
            | WritePhase::TailProbe
            | WritePhase::AwaitPrepareWriteAck
            | WritePhase::AwaitPrepareChecksum
            | WritePhase::WriteChunk(_)
            | WritePhase::VerifyRead
            | WritePhase::AwaitExit => {
                if now_ms.saturating_sub(self.sent_ms) >= self.limits.reply_timeout_ms {
                    return self.fail_or_recover(WriteError::ReplyTimeout);
                }
                Ok(WriteStep::None)
            }
            _ => Ok(WriteStep::None),
        }
    }

    pub fn receive(&mut self, bytes: &[u8], now_ms: u64) -> Result<WriteStep, WriteError> {
        if self.receive_calls >= self.limits.max_receive_calls {
            return self.fail_or_recover(WriteError::ReceiveLimit);
        }
        self.receive_calls += 1;

        if bytes.is_empty() {
            // Empty RX (including FTDI status-only packets) is NEVER treated as Ready.
            return self.tick(now_ms);
        }

        self.advance_clock(now_ms)?;

        match self.phase {
            WritePhase::EraseSettle => {
                // Drain any unsolicited bytes/frames arriving right after 0x87 without treating
                // them as Ready; log count for diagnostics.
                self.outcome.unsolicited_erase_bytes_drained = self
                    .outcome
                    .unsolicited_erase_bytes_drained
                    .saturating_add(bytes.len() as u32);
                self.tick(now_ms)
            }
            WritePhase::PostEraseDrain => {
                self.outcome.unsolicited_erase_bytes_drained = self
                    .outcome
                    .unsolicited_erase_bytes_drained
                    .saturating_add(bytes.len() as u32);
                self.tick(now_ms)
            }
            WritePhase::ErasePoll => self.handle_erase_poll_rx(bytes, now_ms),
            WritePhase::AwaitEnter => self.handle_fixed_rx(bytes, 4, now_ms),
            WritePhase::PreRead | WritePhase::TailProbe | WritePhase::VerifyRead => {
                let expected = self.chunk_len + 3;
                self.handle_fixed_rx(bytes, expected, now_ms)
            }
            WritePhase::AwaitPrepareWriteAck | WritePhase::WriteChunk(_) | WritePhase::AwaitExit => {
                self.handle_fixed_rx(bytes, 4, now_ms)
            }
            WritePhase::AwaitPrepareChecksum => self.handle_fixed_rx(bytes, 5, now_ms),
            _ => Err(WriteError::InvalidState),
        }
    }

    /// Buffered erase-status parser: preserves partial frames across reads, parses coalesced
    /// 4-byte frames individually, accepts `Ready` ONLY when a post-drain `0x88` poll is in
    /// flight, and retries garbled/unknown replies until the monotonic 30 s erase deadline.
    fn handle_erase_poll_rx(
        &mut self,
        bytes: &[u8],
        now_ms: u64,
    ) -> Result<WriteStep, WriteError> {
        if now_ms.saturating_sub(self.erase_sent_ms) >= self.limits.erase_timeout_ms {
            return self.fail_or_recover(WriteError::EraseTimeout);
        }
        if !self.poll_in_flight {
            // Drain stray/late bytes while waiting for the next scheduled 0x88 poll.
            self.outcome.unsolicited_erase_bytes_drained = self
                .outcome
                .unsolicited_erase_bytes_drained
                .saturating_add(bytes.len() as u32);
            return self.tick(now_ms);
        }

        // Bound erase buffer against runaway noise.
        if self.frame.len() + bytes.len() > 64 {
            self.frame.clear();
            self.outcome.garbled_erase_replies =
                self.outcome.garbled_erase_replies.saturating_add(1);
            self.poll_in_flight = false;
            self.next_poll_ms = now_ms.saturating_add(self.limits.erase_poll_interval_ms);
            return Ok(WriteStep::None);
        }
        self.frame.extend_from_slice(bytes);

        let mut last_valid: Option<ErasePollState> = None;
        let mut saw_garbled = false;

        while self.frame.len() >= 4 {
            // Resync to 0x87 header if leading noise precedes a valid erase status frame.
            if self.frame[0] != 0x87 {
                self.frame.remove(0);
                saw_garbled = true;
                continue;
            }
            let candidate = [self.frame[0], self.frame[1], self.frame[2], self.frame[3]];
            match ssa_write::parse_erase_status_reply(&candidate) {
                Ok(state) => {
                    self.frame.drain(..4);
                    last_valid = Some(state);
                }
                Err(_) => {
                    self.frame.remove(0);
                    saw_garbled = true;
                }
            }
        }

        if last_valid == Some(ErasePollState::Ready) {
            self.frame.clear();
            self.poll_in_flight = false;
            self.outcome.erase_confirmed = true;
            self.erase_ready_ms = now_ms;
            self.phase = WritePhase::PostEraseDrain;
            return Ok(WriteStep::None);
        }

        if last_valid == Some(ErasePollState::Busy) || saw_garbled {
            if saw_garbled {
                self.outcome.garbled_erase_replies =
                    self.outcome.garbled_erase_replies.saturating_add(1);
            }
            self.frame.clear();
            self.poll_in_flight = false;
            self.next_poll_ms = now_ms.saturating_add(self.limits.erase_poll_interval_ms);
        }

        Ok(WriteStep::None)
    }

    fn handle_fixed_rx(
        &mut self,
        bytes: &[u8],
        expected_len: usize,
        now_ms: u64,
    ) -> Result<WriteStep, WriteError> {
        if bytes.len() > expected_len.saturating_sub(self.frame.len()) {
            return self.fail_or_recover(WriteError::UnexpectedData);
        }
        self.frame.extend_from_slice(bytes);
        if self.frame.len() < expected_len {
            return Ok(WriteStep::None);
        }
        let complete = std::mem::take(&mut self.frame);

        match self.phase {
            WritePhase::AwaitEnter => {
                if complete[0] != 0xef {
                    return self.fail_or_recover(WriteError::BadHeader);
                }
                if !ssa_write::verify_checksum(&complete) {
                    return self.fail_or_recover(WriteError::BadChecksum);
                }
                if complete != ENTER_ACK {
                    return self.fail_or_recover(WriteError::BadAck);
                }
                self.enter_acked = true;
                self.offset = 0;
                self.phase = WritePhase::PreRead;
                Ok(WriteStep::Send(self.next_read_chunk(now_ms)))
            }
            WritePhase::PreRead => {
                let payload = self.validate_read_frame(&complete)?;
                self.pre_read[self.offset..self.offset + self.chunk_len].copy_from_slice(payload);
                self.offset += self.chunk_len;
                if self.offset < SSA_LEN {
                    return Ok(WriteStep::Send(self.next_read_chunk(now_ms)));
                }
                self.pre_read_valid = true;
                self.evaluate_pre_read(now_ms)
            }
            WritePhase::TailProbe => {
                let payload = self.validate_read_frame(&complete)?;
                if !is_all_ff(payload) {
                    return self.fail_or_recover(WriteError::SectorTailNotBlank);
                }
                self.tail_probe_index += 1;
                if self.tail_probe_index < SECTOR_TAIL_PROBE_ADDRS.len() {
                    return Ok(WriteStep::Send(self.next_tail_probe(now_ms)));
                }
                self.outcome.sector_tail_blank = true;
                self.phase = WritePhase::AwaitHostBackup;
                Ok(WriteStep::None)
            }
            WritePhase::AwaitPrepareWriteAck => {
                self.validate_write_ack_frame(&complete)?;
                self.phase = WritePhase::AwaitPrepareChecksum;
                self.sent_ms = now_ms;
                Ok(WriteStep::Send(ssa_write::cmd_prepare_range_checksum()))
            }
            WritePhase::AwaitPrepareChecksum => {
                let sum = match ssa_write::validate_range_checksum_reply(&complete) {
                    Ok(v) => v,
                    Err(ssa_write::WriteFrameError::BadChecksum) => {
                        return self.fail_or_recover(WriteError::BadChecksum);
                    }
                    Err(_) => return self.fail_or_recover(WriteError::BadAck),
                };
                self.outcome.prepare_checksum_u16 = Some(sum);
                self.phase = WritePhase::WriteChunk(0);
                self.sent_ms = now_ms;
                Ok(WriteStep::Send(self.write_chunks[0].clone()))
            }
            WritePhase::WriteChunk(idx) => {
                self.validate_write_ack_frame(&complete)?;
                let next_idx = idx + 1;
                self.outcome.write_chunks_acked = next_idx;
                if (next_idx as usize) < self.write_chunks.len() {
                    self.phase = WritePhase::WriteChunk(next_idx);
                    self.sent_ms = now_ms;
                    Ok(WriteStep::Send(self.write_chunks[next_idx as usize].clone()))
                } else {
                    self.offset = 0;
                    self.phase = WritePhase::VerifyRead;
                    Ok(WriteStep::Send(self.next_read_chunk(now_ms)))
                }
            }
            WritePhase::VerifyRead => {
                let payload = self.validate_read_frame(&complete)?;
                self.verify_read[self.offset..self.offset + self.chunk_len]
                    .copy_from_slice(payload);
                self.offset += self.chunk_len;
                if self.offset < SSA_LEN {
                    return Ok(WriteStep::Send(self.next_read_chunk(now_ms)));
                }
                if let Some(diff) = self
                    .verify_read
                    .iter()
                    .zip(self.target.iter())
                    .position(|(a, b)| a != b)
                {
                    return self.fail_or_recover(WriteError::ReadbackMismatch {
                        first_diff_offset: diff,
                    });
                }
                self.outcome.readback_exact_match = true;
                self.phase = WritePhase::VerifiedReady;
                Ok(WriteStep::None)
            }
            WritePhase::AwaitExit => {
                if complete[0] != 0x8b {
                    return self.fail_or_recover(WriteError::BadHeader);
                }
                if !ssa_write::verify_checksum(&complete) {
                    return self.fail_or_recover(WriteError::BadChecksum);
                }
                if complete != EXIT_ACK {
                    return self.fail_or_recover(WriteError::BadAck);
                }
                self.outcome.exit_confirmed = true;
                self.cleanup = ProtocolCleanup::Confirmed;
                self.phase = WritePhase::Closed;
                Ok(WriteStep::None)
            }
            _ => Err(WriteError::InvalidState),
        }
    }

    fn evaluate_pre_read(&mut self, now_ms: u64) -> Result<WriteStep, WriteError> {
        if !is_saab_ssa_card(&self.pre_read) {
            return self.fail_or_recover(WriteError::NonSaabCardHeader);
        }
        match &self.mode {
            WriteMode::AutoSecurityAccess {
                expected_pre_auth,
                target_post_auth,
            } => {
                if &self.pre_read != expected_pre_auth {
                    return self.fail_or_recover(WriteError::PreEraseIdentityMismatch);
                }
                validate_auto_security_target(&self.pre_read, target_post_auth)?;
            }
            WriteMode::InjectBinary {
                skip_if_identical, ..
            } => {
                if *skip_if_identical && self.pre_read == self.target {
                    self.outcome.skipped_identical = true;
                    self.outcome.readback_exact_match = true;
                    self.verify_read = self.pre_read;
                    self.phase = WritePhase::SkippedIdentical;
                    return Ok(WriteStep::None);
                }
            }
            WriteMode::InitBlank => {}
            WriteMode::RestoreBackup {
                backup,
                expected_pre_erase,
                expected_target,
            } => {
                if !is_restore_candidate_card(
                    &self.pre_read,
                    backup,
                    expected_pre_erase.as_ref(),
                    expected_target.as_ref(),
                ) {
                    return self.fail_or_recover(WriteError::RestorePreconditionFailed);
                }
            }
        }
        self.tail_probe_index = 0;
        self.phase = WritePhase::TailProbe;
        Ok(WriteStep::Send(self.next_tail_probe(now_ms)))
    }

    fn validate_read_frame<'a>(&mut self, frame: &'a [u8]) -> Result<&'a [u8], WriteError> {
        if frame[0] != 0x81 {
            return self.fail_or_recover(WriteError::BadHeader);
        }
        if !ssa_write::verify_checksum(frame) {
            return self.fail_or_recover(WriteError::BadChecksum);
        }
        let expected_marker = if self.chunk_len == CHUNK_LEN {
            self.markers.full_chunk
        } else {
            self.markers.final_chunk
        };
        if frame[1] != expected_marker {
            return self.fail_or_recover(WriteError::BadMarker);
        }
        Ok(&frame[2..2 + self.chunk_len])
    }

    fn validate_write_ack_frame(&mut self, frame: &[u8]) -> Result<(), WriteError> {
        match ssa_write::validate_write_ack(frame) {
            Ok(()) => Ok(()),
            Err(ssa_write::WriteFrameError::BadChecksum) => {
                self.fail_or_recover(WriteError::BadChecksum)
            }
            Err(_) => self.fail_or_recover(WriteError::BadAck),
        }
    }
}

/// Helper for unit/integration tests and host diagnostics: build a valid 4-byte erase reply.
pub const fn erase_busy_frame() -> [u8; 4] {
    ACK_ERASE_BUSY
}

pub const fn erase_ready_frame() -> [u8; 4] {
    ACK_ERASE_READY
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ssa_write::ACK_WRITE_OK;
    use crate::BENCH_TECH2_MARKERS;

    fn sample_pre_auth() -> [u8; SSA_LEN] {
        let mut buf = [0xffu8; SSA_LEN];
        buf[0] = 0xb1;
        buf[1] = 0x00;
        buf[0x14..0x14 + 17].copy_from_slice(b"YS3FB49S251012345");
        buf[0x26..0x2e].fill(0xff);
        // Valid unfilled seed record at 0x132: id=0x0001, kind=0x0300, seed=0x1234, key=0xFFFF
        buf[0x132..0x13a].copy_from_slice(&[0x00, 0x01, 0x03, 0x00, 0x12, 0x34, 0xff, 0xff]);
        buf
    }

    fn sample_post_auth() -> [u8; SSA_LEN] {
        let mut buf = sample_pre_auth();
        // Real server replies may update header bytes 0x02..0x13 and 0x25 while keeping [0]=0xB1, [1]=0.
        buf[0x04] = 0x42;
        buf[0x25] = 0x01;
        buf[0x26..0x2e].copy_from_slice(b"ABCD1234");
        // Filled 16-bit key for record at 0x132
        buf[0x138] = 0x56;
        buf[0x139] = 0x78;
        buf
    }

    fn read_reply(payload: &[u8]) -> Vec<u8> {
        let marker = if payload.len() == CHUNK_LEN {
            BENCH_TECH2_MARKERS.full_chunk
        } else {
            BENCH_TECH2_MARKERS.final_chunk
        };
        let mut f = Vec::with_capacity(payload.len() + 3);
        f.push(0x81);
        f.push(marker);
        f.extend_from_slice(payload);
        let sum = f.iter().fold(0u8, |acc, &b| acc.wrapping_add(b));
        f.push(0u8.wrapping_sub(sum));
        f
    }

    fn feed_full_read(s: &mut VerifiedWriteSession, image: &[u8; SSA_LEN], t: &mut u64) -> WriteStep {
        let mut off = 0usize;
        let mut last = WriteStep::None;
        while off < SSA_LEN {
            let len = CHUNK_LEN.min(SSA_LEN - off);
            *t += 10;
            last = s.receive(&read_reply(&image[off..off + len]), *t).unwrap();
            off += len;
        }
        last
    }

    fn feed_blank_tail(s: &mut VerifiedWriteSession, t: &mut u64) {
        let blank = [0xffu8; CHUNK_LEN];
        for _ in 0..SECTOR_TAIL_PROBE_ADDRS.len() {
            *t += 10;
            let _ = s.receive(&read_reply(&blank), *t).unwrap();
        }
    }

    #[test]
    fn auto_security_happy_path_with_drain_busy_coalesced_and_readback() {
        let pre = sample_pre_auth();
        let post = sample_post_auth();
        let mut s = VerifiedWriteSession::new(
            WriteMode::AutoSecurityAccess {
                expected_pre_auth: pre,
                target_post_auth: post,
            },
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();

        let mut t = 1_000u64;
        assert_eq!(s.begin(t).unwrap(), vec![0xef, 0x56, 0x80, 0x3b]);
        t += 20;
        let _ = s.receive(&ENTER_ACK, t).unwrap();
        assert_eq!(s.phase(), WritePhase::PreRead);

        let _ = feed_full_read(&mut s, &pre, &mut t);
        assert_eq!(s.phase(), WritePhase::TailProbe);
        feed_blank_tail(&mut s, &mut t);
        assert_eq!(s.phase(), WritePhase::AwaitHostBackup);
        assert_eq!(s.pre_write_snapshot(), Some(&pre));
        assert!(s.outcome().sector_tail_blank);

        // Host persists fsync backup + recovery journal, then arms erase.
        t += 10;
        assert_eq!(
            s.confirm_backup_and_erase(t).unwrap(),
            vec![0x87, 0x58, 0x00, 0x0f, 0x07, 0x0b]
        );
        assert_eq!(s.phase(), WritePhase::EraseSettle);
        assert!(s.is_cancel_locked());

        // Cancel during flash is refused and deferred.
        assert_eq!(s.cancel(), Err(WriteError::CancelDeferredDuringFlash));
        assert!(s.outcome().cancel_deferred);

        // Unsolicited Ready during settle window MUST be drained, NOT accepted as Ready.
        t += 40;
        assert_eq!(s.receive(&ACK_ERASE_READY, t).unwrap(), WriteStep::None);
        assert_eq!(s.phase(), WritePhase::EraseSettle);
        assert!(!s.outcome().erase_confirmed);
        assert_eq!(s.outcome().unsolicited_erase_bytes_drained, 4);

        // After 100 ms settle, tick sends first 0x88 poll.
        t += 70;
        assert_eq!(
            s.tick(t).unwrap(),
            WriteStep::Send(vec![0x88, 0x56, 0x00, 0x22])
        );
        assert_eq!(s.phase(), WritePhase::ErasePoll);

        // Empty FTDI read is NEVER treated as Ready.
        t += 20;
        assert_eq!(s.receive(&[], t).unwrap(), WriteStep::None);
        assert_eq!(s.phase(), WritePhase::ErasePoll);

        // Garbled frame counts and schedules retry poll without aborting.
        t += 20;
        assert_eq!(s.receive(&[0x99, 0x00, 0x01, 0x02], t).unwrap(), WriteStep::None);
        assert_eq!(s.outcome().garbled_erase_replies, 1);

        // Next poll after interval.
        t += 160;
        assert_eq!(
            s.tick(t).unwrap(),
            WriteStep::Send(vec![0x88, 0x56, 0x00, 0x22])
        );

        // Fragmented Busy + coalesced Ready in one poll cycle.
        t += 20;
        assert_eq!(s.receive(&ACK_ERASE_BUSY[..2], t).unwrap(), WriteStep::None);
        t += 10;
        let mut combined = ACK_ERASE_BUSY[2..].to_vec();
        combined.extend_from_slice(&ACK_ERASE_READY);
        assert_eq!(s.receive(&combined, t).unwrap(), WriteStep::None);
        assert!(s.outcome().erase_confirmed);
        assert_eq!(s.phase(), WritePhase::PostEraseDrain);

        // Post-erase drain before Prepare Step 1.
        t += 60;
        assert_eq!(
            s.tick(t).unwrap(),
            WriteStep::Send(ssa_write::cmd_prepare_write_word())
        );
        assert_eq!(s.phase(), WritePhase::AwaitPrepareWriteAck);

        // Prepare Step 1 ACK -> sends Prepare Step 2 (0x2E02CA).
        t += 20;
        assert_eq!(
            s.receive(&ACK_WRITE_OK, t).unwrap(),
            WriteStep::Send(ssa_write::cmd_prepare_range_checksum())
        );
        assert_eq!(s.phase(), WritePhase::AwaitPrepareChecksum);

        // Prepare Step 2 reply records u16 checksum -> starts Chunk 0.
        t += 20;
        let step = s.receive(&[0x89, 0x57, 0xab, 0xcd, 0xa8], t).unwrap();
        assert!(matches!(step, WriteStep::Send(_)));
        assert_eq!(s.outcome().prepare_checksum_u16, Some(0xabcd));
        assert_eq!(s.phase(), WritePhase::WriteChunk(0));

        // ACK all 18 chunks -> transitions to VerifyRead.
        for expected_idx in 0..18u8 {
            assert_eq!(s.phase(), WritePhase::WriteChunk(expected_idx));
            t += 20;
            let next = s.receive(&ACK_WRITE_OK, t).unwrap();
            assert!(matches!(next, WriteStep::Send(_)));
        }
        assert_eq!(s.outcome().write_chunks_acked, 18);
        assert_eq!(s.phase(), WritePhase::VerifyRead);

        // Full 714/714 readback matches post-auth before exit.
        let _ = feed_full_read(&mut s, &post, &mut t);
        assert_eq!(s.phase(), WritePhase::VerifiedReady);
        assert!(s.outcome().readback_exact_match);
        assert!(!s.is_cancel_locked());

        // Warm exit 8B 56 01 1E.
        t += 10;
        assert_eq!(s.stop(t).unwrap(), vec![0x8b, 0x56, 0x01, 0x1e]);
        t += 20;
        assert_eq!(s.receive(&EXIT_ACK, t).unwrap(), WriteStep::None);
        assert_eq!(s.phase(), WritePhase::Closed);
        assert!(s.outcome().exit_confirmed);
        assert_eq!(s.cleanup(), ProtocolCleanup::Confirmed);
    }

    #[test]
    fn rejects_non_saab_gm_card_header_and_non_blank_sector_tail() {
        let pre = sample_pre_auth();
        let mut gm_card = [0xffu8; SSA_LEN];
        gm_card[..8].copy_from_slice(&[0x00, 0x00, 0x00, 0x09, 0x00, 0x00, 0x00, 0x5e]);

        // 1. Non-Saab GM header rejected immediately after PreRead.
        let mut s = VerifiedWriteSession::new(
            WriteMode::InitBlank,
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        let mut t = 100u64;
        s.begin(t).unwrap();
        s.receive(&ENTER_ACK, t + 10).unwrap();
        t += 20;
        let mut off = 0usize;
        while off < SSA_LEN {
            let len = CHUNK_LEN.min(SSA_LEN - off);
            t += 10;
            let res = s.receive(&read_reply(&gm_card[off..off + len]), t);
            off += len;
            if off == SSA_LEN {
                assert_eq!(res, Err(WriteError::NonSaabCardHeader));
            } else {
                assert!(res.is_ok());
            }
        }
        assert!(!s.outcome().erase_sent);

        // 2. Valid 0xB1 header but non-0xFF byte at 0x2E02CA tail probe rejected before erase.
        let mut s2 = VerifiedWriteSession::new(
            WriteMode::InitBlank,
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        let mut t2 = 100u64;
        s2.begin(t2).unwrap();
        s2.receive(&ENTER_ACK, t2 + 10).unwrap();
        t2 += 20;
        feed_full_read(&mut s2, &pre, &mut t2);
        let mut dirty_tail = [0xffu8; CHUNK_LEN];
        dirty_tail[5] = 0x42;
        assert_eq!(
            s2.receive(&read_reply(&dirty_tail), t2 + 10),
            Err(WriteError::SectorTailNotBlank)
        );
        assert!(!s2.outcome().erase_sent);
    }

    #[test]
    fn readback_mismatch_allows_in_session_restore_and_exit() {
        let pre = sample_pre_auth();
        let post = sample_post_auth();
        let mut s = VerifiedWriteSession::new(
            WriteMode::InjectBinary {
                target: post,
                skip_if_identical: true,
            },
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        let mut t = 100u64;
        s.begin(t).unwrap();
        s.receive(&ENTER_ACK, t + 10).unwrap();
        t += 20;
        feed_full_read(&mut s, &pre, &mut t);
        feed_blank_tail(&mut s, &mut t);
        t += 10;
        s.confirm_backup_and_erase(t).unwrap();
        t += 110;
        s.tick(t).unwrap();
        s.receive(&ACK_ERASE_READY, t + 20).unwrap();
        t += 80;
        s.tick(t).unwrap();
        s.receive(&ACK_WRITE_OK, t + 20).unwrap();
        t += 40;
        s.receive(&[0x89, 0x57, 0x00, 0x00, 0x20], t).unwrap();
        for _ in 0..18 {
            t += 20;
            s.receive(&ACK_WRITE_OK, t).unwrap();
        }
        // Feed corrupted readback (byte 40 differs).
        let mut bad = post;
        bad[40] ^= 0xff;
        let mut off = 0usize;
        while off < SSA_LEN {
            let len = CHUNK_LEN.min(SSA_LEN - off);
            t += 10;
            let res = s.receive(&read_reply(&bad[off..off + len]), t);
            off += len;
            if off == SSA_LEN {
                assert_eq!(
                    res,
                    Err(WriteError::ReadbackMismatch {
                        first_diff_offset: 40
                    })
                );
            } else {
                assert!(res.is_ok());
            }
        }
        assert!(matches!(
            s.phase(),
            WritePhase::RecoverableInSession(WriteError::ReadbackMismatch {
                first_diff_offset: 40
            })
        ));

        // Immediately restore pre-write snapshot in the SAME Download Mode session!
        t += 20;
        assert_eq!(
            s.begin_in_session_restore(t).unwrap(),
            vec![0x87, 0x58, 0x00, 0x0f, 0x07, 0x0b]
        );
        t += 110;
        s.tick(t).unwrap();
        s.receive(&ACK_ERASE_READY, t + 20).unwrap();
        t += 80;
        s.tick(t).unwrap();
        s.receive(&ACK_WRITE_OK, t + 20).unwrap();
        t += 40;
        s.receive(&[0x89, 0x57, 0x00, 0x00, 0x20], t).unwrap();
        for _ in 0..18 {
            t += 20;
            s.receive(&ACK_WRITE_OK, t).unwrap();
        }
        feed_full_read(&mut s, &pre, &mut t);
        assert_eq!(s.phase(), WritePhase::VerifiedReady);
        assert!(s.outcome().readback_exact_match);
        s.stop(t + 10).unwrap();
        s.receive(&EXIT_ACK, t + 30).unwrap();
        assert_eq!(s.phase(), WritePhase::Closed);
    }

    #[test]
    fn inject_skips_identical_and_restore_accepts_blank_or_half_written() {
        let pre = sample_pre_auth();
        let post = sample_post_auth();

        // Identical target skips erase/write completely.
        let mut s = VerifiedWriteSession::new(
            WriteMode::InjectBinary {
                target: pre,
                skip_if_identical: true,
            },
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        let mut t = 100u64;
        s.begin(t).unwrap();
        s.receive(&ENTER_ACK, t + 10).unwrap();
        t += 20;
        feed_full_read(&mut s, &pre, &mut t);
        assert_eq!(s.phase(), WritePhase::SkippedIdentical);
        assert!(!s.outcome().erase_sent);
        assert!(s.outcome().skipped_identical);

        // Restore entry precondition accepts blank and half-written cards, rejects unrelated VIN.
        let blank = [0xffu8; SSA_LEN];
        let mut half = [0xffu8; SSA_LEN];
        half[..80].copy_from_slice(&post[..80]);
        let mut other_vin = sample_pre_auth();
        other_vin[0x14..0x14 + 17].copy_from_slice(b"YS3FH49Y161999999");

        assert!(is_restore_candidate_card(&blank, &pre, Some(&pre), Some(&post)));
        assert!(is_restore_candidate_card(&half, &pre, Some(&pre), Some(&post)));
        assert!(!is_restore_candidate_card(&other_vin, &pre, Some(&pre), Some(&post)));
    }

    #[test]
    fn erase_monotonic_timeout_enters_recoverable_in_session() {
        let pre = sample_pre_auth();
        let mut s = VerifiedWriteSession::new(
            WriteMode::InitBlank,
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        let mut t = 100u64;
        s.begin(t).unwrap();
        s.receive(&ENTER_ACK, t + 10).unwrap();
        t += 20;
        feed_full_read(&mut s, &pre, &mut t);
        feed_blank_tail(&mut s, &mut t);
        t += 10;
        s.confirm_backup_and_erase(t).unwrap();
        let erase_start = t;
        t += 110;
        assert!(matches!(s.tick(t).unwrap(), WriteStep::Send(_)));
        // Past 30 s monotonic deadline fails with EraseTimeout into RecoverableInSession.
        assert_eq!(
            s.tick(erase_start + 30_000),
            Err(WriteError::EraseTimeout)
        );
        assert_eq!(
            s.phase(),
            WritePhase::RecoverableInSession(WriteError::EraseTimeout)
        );
        // Host can still warm-exit cleanly instead of leaving card stranded.
        assert_eq!(
            s.stop(erase_start + 30_050).unwrap(),
            vec![0x8b, 0x56, 0x01, 0x1e]
        );
    }

    #[test]
    fn restore_mode_in_session_retry_uses_backup_not_blank_preread_and_stop_works_after_total_timeout() {
        let backup = sample_pre_auth();
        let blank = [0xffu8; SSA_LEN];
        let mut s = VerifiedWriteSession::new(
            WriteMode::RestoreBackup {
                backup,
                expected_pre_erase: Some(backup),
                expected_target: None,
            },
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        let mut t = 100u64;
        s.begin(t).unwrap();
        s.receive(&ENTER_ACK, t + 10).unwrap();
        t += 20;
        feed_full_read(&mut s, &blank, &mut t);
        feed_blank_tail(&mut s, &mut t);
        t += 10;
        s.confirm_backup_and_erase(t).unwrap();
        // Force erase timeout -> RecoverableInSession
        assert_eq!(s.tick(t + 30_000), Err(WriteError::EraseTimeout));
        // Retry in-session restore PAST the original 180s total timeout!
        let retry_t = t + 200_000;
        assert_eq!(
            s.begin_in_session_restore(retry_t).unwrap(),
            vec![0x87, 0x58, 0x00, 0x0f, 0x07, 0x0b]
        );
        t = retry_t + 110;
        s.tick(t).unwrap();
        // Coalesced Ready followed by Busy MUST remain Busy (last frame wins)
        let mut ready_then_busy = ACK_ERASE_READY.to_vec();
        ready_then_busy.extend_from_slice(&ACK_ERASE_BUSY);
        s.receive(&ready_then_busy, t + 10).unwrap();
        assert_eq!(s.phase(), WritePhase::ErasePoll);
        assert!(!s.outcome().erase_confirmed);
        // Next poll returns Ready
        t += 200;
        assert!(matches!(s.tick(t).unwrap(), WriteStep::Send(_)));
        s.receive(&ACK_ERASE_READY, t + 10).unwrap();
        assert_eq!(s.phase(), WritePhase::PostEraseDrain);
        t += 70;
        s.tick(t).unwrap();
        s.receive(&ACK_WRITE_OK, t + 10).unwrap();
        t += 20;
        s.receive(&[0x89, 0x57, 0x00, 0x00, 0x20], t).unwrap();
        for _ in 0..18 {
            t += 10;
            s.receive(&ACK_WRITE_OK, t).unwrap();
        }
        // Readback must match `backup`, NOT `blank`!
        feed_full_read(&mut s, &backup, &mut t);
        assert_eq!(s.phase(), WritePhase::VerifiedReady);
        assert!(s.outcome().readback_exact_match);
        // Stop succeeds even well past original 180s window
        assert_eq!(s.stop(t + 300_000).unwrap(), vec![0x8b, 0x56, 0x01, 0x1e]);
        s.receive(&EXIT_ACK, t + 300_020).unwrap();
        assert_eq!(s.phase(), WritePhase::Closed);
    }

    #[test]
    fn validate_auto_security_target_enforces_full_reply_parity() {
        let pre = sample_pre_auth();
        let post = sample_post_auth();
        assert_eq!(validate_auto_security_target(&pre, &post), Ok(()));

        // 1. Mutated seed/algorithm byte inside [p..p+6]
        let mut bad_seed = post;
        bad_seed[0x136] ^= 0x01;
        assert_eq!(validate_auto_security_target(&pre, &bad_seed), Err(WriteError::InvalidTarget));

        // 2. Unfilled key (0xFFFF)
        let mut unfilled_key = post;
        unfilled_key[0x138] = 0xff;
        unfilled_key[0x139] = 0xff;
        assert_eq!(validate_auto_security_target(&pre, &unfilled_key), Err(WriteError::InvalidTarget));

        // 3. Added/moved seed record position
        let mut extra_record = post;
        extra_record[0x13a..0x142].copy_from_slice(&[0x00, 0x02, 0x03, 0x00, 0x12, 0x34, 0x99, 0x88]);
        assert_eq!(validate_auto_security_target(&pre, &extra_record), Err(WriteError::InvalidTarget));

        // 4. Unrelated byte change outside allowed mask (e.g. 0x40)
        let mut unrelated = post;
        unrelated[0x40] = 0x00;
        assert_eq!(validate_auto_security_target(&pre, &unrelated), Err(WriteError::InvalidTarget));

        // 5. Pre-auth missing seeds
        let mut no_seeds = pre;
        no_seeds[0x132..0x13a].fill(0xff);
        assert_eq!(validate_auto_security_target(&no_seeds, &post), Err(WriteError::InvalidTarget));

        // 6. Prior-session POST-AUTH input re-authorization is permitted when VIN/seeds/mask match
        let mut renewed = post;
        renewed[0x26..0x2e].copy_from_slice(b"WXYZ9876");
        renewed[0x138] = 0x9a;
        renewed[0x139] = 0xbc;
        assert_eq!(validate_auto_security_target(&post, &renewed), Ok(()));
    }

    #[test]
    fn await_enter_retries_up_to_six_attempts_and_accepts_attempt_two_ack() {
        let mut s = VerifiedWriteSession::new(
            WriteMode::InitBlank,
            BENCH_TECH2_MARKERS,
            WriteLimits::default(),
        )
        .unwrap();
        assert_eq!(s.begin(1_000).unwrap(), vec![0xef, 0x56, 0x80, 0x3b]);
        assert_eq!(s.enter_attempts(), 1);
        assert_eq!(s.tick(2_000).unwrap(), WriteStep::None);
        // After 1500 ms idle with no reply, automatically resends EF 56 80 3B (attempt 2/6)
        assert_eq!(
            s.tick(2_500).unwrap(),
            WriteStep::Send(vec![0xef, 0x56, 0x80, 0x3b])
        );
        assert_eq!(s.enter_attempts(), 2);
        // Handheld replies on attempt 2 -> transitions straight to PreRead!
        assert!(matches!(s.receive(&ENTER_ACK, 2_520).unwrap(), WriteStep::Send(_)));
        assert_eq!(s.phase(), WritePhase::PreRead);
    }
}
