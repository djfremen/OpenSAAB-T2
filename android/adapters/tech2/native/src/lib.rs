// SPDX-License-Identifier: MPL-2.0
use jni::{
    objects::{JByteArray, JClass},
    sys::jbyteArray,
    JNIEnv,
};
use opensaab_tech2_companion::write_session::{
    VerifiedWriteSession, WriteError, WriteLimits, WriteMode, WritePhase, WriteStep,
};
use opensaab_tech2_companion::{keyspan_usa90 as ks, *};
use std::cell::RefCell;

// One native session per short-lived worker thread, no pointers cross JNI.
// 0 releases it, 1 begins, 2 handles RX or a clock tick, and 3 returns the
// snapshot after confirmed exit. 4–10 are stateless USB framing and control operations.
thread_local! {
    static SESSION: RefCell<Option<ReadOnlySession>> = const {RefCell::new(None)};
    static WRITE_SESSION: RefCell<Option<VerifiedWriteSession>> = const {RefCell::new(None)};
}

fn step(
    slot: &mut Option<ReadOnlySession>,
    op: i32,
    data: &[u8],
    t: u64,
) -> Result<Vec<u8>, String> {
    if data.len() > ks::MAX_BULK_PACKET_BYTES {
        return Err("Expected one USB packet".into());
    }
    match op {
        0 => {
            *slot = None;
            return Ok(vec![]);
        }
        1 => {
            if slot.is_some() {
                return Err("Previous read has not been released".into());
            }
            *slot = Some(
                ReadOnlySession::new(BENCH_TECH2_MARKERS, Limits::default())
                    .map_err(|e| format!("{e:?}"))?,
            )
        }
        4 | 5 => {
            return ks::encode_control(if op == 4 {
                ks::PortConfig::tech2_default(true)
            } else {
                ks::PortConfig::tech2_close()
            })
            .map(|a| a.to_vec())
            .map_err(|e| format!("{e:?}"))
        }
        6 => {
            if data.is_empty() {
                return Ok(vec![]);
            }
            let paired = data[0] & 0x80 != 0;
            let invalid = if paired {
                !data.len().is_multiple_of(2) || data.iter().step_by(2).any(|s| s & 0x7f != 0)
            } else {
                data[0] != 0
            };
            if invalid {
                return Err("Keyspan line status error".into());
            }
            return Ok(ks::decode_rx_packet(data));
        }
        7 => {
            if data.len() < 2 || data[1] & 0x9e != 0 {
                return Err("FTDI line status error".into());
            }
            return Ok(data[2..].to_vec());
        }
        8 => return Ok(ch340::uart(data)?.to_vec()),
        // The host supplies only the transcript of completed USB transfers.
        // A zero-length response means the profile's setup is complete.
        9 => return Ok(ch340::next_setup(data)?.map(Vec::from).unwrap_or_default()),
        10 if data.is_empty() => return Ok(ch340::CLOSE.to_vec()),
        _ => {}
    }
    let s = slot.as_mut().ok_or("No session")?;
    if op == 3 {
        if s.state() != State::Closed || s.cleanup() != ProtocolCleanup::Confirmed {
            return Err("Exit not confirmed".into());
        }
        return Ok(s.snapshot().ok_or("No complete read")?.bytes().to_vec());
    }
    let next = (|| -> Result<Option<Command>, Error> {
        if op == 1 {
            return s.begin(t).map(Some);
        }
        if op != 2 {
            return Err(Error::InvalidState);
        }
        if data.is_empty() {
            s.tick(t)?;
            return Ok(None);
        }
        let cmd = s.receive(data, t)?;
        match s.state() {
            State::Ready => s.read_ssa(t).map(Some),
            State::SsaReady => s.stop(t).map(Some),
            _ => Ok(cmd),
        }
    })()
    .map_err(|e| format!("{e:?}"))?;
    let mut result = (s.received_bytes() as u16).to_be_bytes().to_vec();
    result.push((s.state() == State::Closed) as u8);
    if let Some(c) = next {
        result.extend_from_slice(c.bytes())
    }
    Ok(result)
}

#[no_mangle]
pub extern "system" fn Java_com_opensaab_usb_Tech2Native_step(
    mut env: JNIEnv,
    _: JClass,
    op: i32,
    input: JByteArray,
    now: i64,
) -> jbyteArray {
    if now < 0 || input.is_null() {
        let _ = env.throw_new("java/io/IOException", "Invalid reader input");
        return std::ptr::null_mut();
    }
    let Ok(bytes) = env.convert_byte_array(input) else {
        return std::ptr::null_mut();
    };
    match SESSION.with(|s| step(&mut s.borrow_mut(), op, &bytes, now as u64)) {
        Ok(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|b| b.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(msg) => {
            let _ = env.throw_new("java/io/IOException", msg);
            std::ptr::null_mut()
        }
    }
}

fn phase_code(phase: WritePhase) -> u8 {
    match phase {
        WritePhase::New => 0,
        WritePhase::AwaitEnter => 1,
        WritePhase::PreRead => 2,
        WritePhase::TailProbe => 3,
        WritePhase::AwaitHostBackup => 4,
        WritePhase::EraseSettle => 5,
        WritePhase::ErasePoll => 6,
        WritePhase::PostEraseDrain => 7,
        WritePhase::AwaitPrepareWriteAck => 8,
        WritePhase::AwaitPrepareChecksum => 9,
        WritePhase::WriteChunk(_) => 10,
        WritePhase::VerifyRead => 11,
        WritePhase::VerifiedReady => 12,
        WritePhase::SkippedIdentical => 13,
        WritePhase::AwaitExit => 14,
        WritePhase::Closed => 15,
        WritePhase::RecoverableInSession(_) => 16,
        WritePhase::Cancelled => 17,
        WritePhase::Failed(_) => 18,
    }
}

fn encode_write_response(s: &VerifiedWriteSession, cmd: Option<Vec<u8>>) -> Vec<u8> {
    let o = s.outcome();
    let mut flags = 0u8;
    if s.is_cancel_locked() {
        flags |= 1 << 0;
    }
    if o.erase_sent {
        flags |= 1 << 1;
    }
    if o.readback_exact_match {
        flags |= 1 << 2;
    }
    if o.exit_confirmed {
        flags |= 1 << 3;
    }
    if o.skipped_identical {
        flags |= 1 << 4;
    }
    if o.cancel_deferred {
        flags |= 1 << 5;
    }
    let progress = s.progress_bytes() as u16;
    let mut out = Vec::with_capacity(4 + cmd.as_ref().map_or(0, Vec::len));
    out.push(phase_code(s.phase()));
    out.extend_from_slice(&progress.to_be_bytes());
    out.push(flags);
    if let Some(c) = cmd {
        out.extend_from_slice(&c);
    }
    out
}

fn parse_ssa_slice(slice: &[u8]) -> Result<[u8; SSA_LEN], String> {
    slice
        .try_into()
        .map_err(|_| "Expected exact 714-byte SSA block".to_string())
}

fn format_write_error(err: WriteError) -> String {
    match err {
        WriteError::CancelDeferredDuringFlash => "CANCEL_DEFERRED_DURING_FLASH".into(),
        WriteError::NonSaabCardHeader => "NON_SAAB_CARD_HEADER".into(),
        WriteError::SectorTailNotBlank => "SECTOR_TAIL_NOT_BLANK".into(),
        WriteError::PreEraseIdentityMismatch => "PRE_ERASE_IDENTITY_MISMATCH".into(),
        WriteError::RestorePreconditionFailed => "RESTORE_PRECONDITION_FAILED".into(),
        WriteError::EraseTimeout => "ERASE_TIMEOUT".into(),
        WriteError::ReadbackMismatch { first_diff_offset } => {
            format!("READBACK_MISMATCH:{first_diff_offset}")
        }
        other => format!("{other:?}"),
    }
}

/// Write-session JNI dispatch:
/// - 0: release session
/// - 10: start AutoSecurityAccess (`pre[714] || post[714]`)
/// - 11: start InjectBinary (`[skip_if_identical(1)] || target[714]`)
/// - 12: start InitBlank (`[]`)
/// - 13: start RestoreBackup (`[has_pre(1), has_target(1)] || backup[714] || [pre[714]] || [target[714]]`)
/// - 14: receive/tick (empty `data` -> `tick(t)`, non-empty <= 64 B -> `receive(data, t)`)
/// - 15: confirm_backup_and_erase(t)
/// - 16: begin_in_session_restore(t)
/// - 17: stop(t) (warm exit `8B 56 01 1E`)
/// - 18: cancel()
/// - 19: get_pre_write_snapshot() -> 714 B
/// - 20: get_verified_snapshot() -> 714 B
/// - 21: get_outcome() -> 16 B
/// - 22: transport_lost()
fn write_step(
    slot: &mut Option<VerifiedWriteSession>,
    op: i32,
    data: &[u8],
    t: u64,
) -> Result<Vec<u8>, String> {
    match op {
        0 => {
            *slot = None;
            return Ok(vec![]);
        }
        10 | 11 | 12 | 13 => {
            if slot.is_some() {
                return Err("Previous write session has not been released".into());
            }
            let mode = match op {
                10 => {
                    if data.len() != SSA_LEN * 2 {
                        return Err("AutoSecurityAccess requires 1428 bytes (pre + post)".into());
                    }
                    WriteMode::AutoSecurityAccess {
                        expected_pre_auth: parse_ssa_slice(&data[..SSA_LEN])?,
                        target_post_auth: parse_ssa_slice(&data[SSA_LEN..])?,
                    }
                }
                11 => {
                    if data.len() != 1 + SSA_LEN {
                        return Err("InjectBinary requires 1 flag byte + 714 SSA bytes".into());
                    }
                    WriteMode::InjectBinary {
                        target: parse_ssa_slice(&data[1..])?,
                        skip_if_identical: data[0] != 0,
                    }
                }
                12 => {
                    if !data.is_empty() {
                        return Err("InitBlank takes no payload".into());
                    }
                    WriteMode::InitBlank
                }
                13 => {
                    if data.len() < 2 + SSA_LEN {
                        return Err("RestoreBackup requires flags + 714-byte backup".into());
                    }
                    let has_pre = data[0] != 0;
                    let has_tgt = data[1] != 0;
                    let expected_len = 2
                        + SSA_LEN
                        + if has_pre { SSA_LEN } else { 0 }
                        + if has_tgt { SSA_LEN } else { 0 };
                    if data.len() != expected_len {
                        return Err("RestoreBackup payload length mismatch".into());
                    }
                    let mut off = 2;
                    let backup = parse_ssa_slice(&data[off..off + SSA_LEN])?;
                    off += SSA_LEN;
                    let expected_pre_erase = if has_pre {
                        let b = parse_ssa_slice(&data[off..off + SSA_LEN])?;
                        off += SSA_LEN;
                        Some(b)
                    } else {
                        None
                    };
                    let expected_target = if has_tgt {
                        Some(parse_ssa_slice(&data[off..off + SSA_LEN])?)
                    } else {
                        None
                    };
                    WriteMode::RestoreBackup {
                        backup,
                        expected_pre_erase,
                        expected_target,
                    }
                }
                _ => unreachable!(),
            };
            let mut session =
                VerifiedWriteSession::new(mode, BENCH_TECH2_MARKERS, WriteLimits::default())
                    .map_err(format_write_error)?;
            let cmd = session.begin(t).map_err(format_write_error)?;
            let resp = encode_write_response(&session, Some(cmd));
            *slot = Some(session);
            return Ok(resp);
        }
        _ => {}
    }

    let s = slot.as_mut().ok_or("No write session")?;
    match op {
        14 => {
            if data.len() > ks::MAX_BULK_PACKET_BYTES {
                return Err("Expected one USB packet".into());
            }
            let step = if data.is_empty() {
                s.tick(t)
            } else {
                s.receive(data, t)
            }
            .map_err(format_write_error)?;
            let cmd = match step {
                WriteStep::None => None,
                WriteStep::Send(c) => Some(c),
            };
            Ok(encode_write_response(s, cmd))
        }
        15 => {
            let cmd = s.confirm_backup_and_erase(t).map_err(format_write_error)?;
            Ok(encode_write_response(s, Some(cmd)))
        }
        16 => {
            let cmd = s.begin_in_session_restore(t).map_err(format_write_error)?;
            Ok(encode_write_response(s, Some(cmd)))
        }
        17 => {
            let cmd = s.stop(t).map_err(format_write_error)?;
            Ok(encode_write_response(s, Some(cmd)))
        }
        18 => {
            s.cancel().map_err(format_write_error)?;
            Ok(encode_write_response(s, None))
        }
        19 => Ok(s
            .pre_write_snapshot()
            .ok_or("Pre-write snapshot not ready")?
            .to_vec()),
        20 => Ok(s
            .verified_snapshot()
            .ok_or("Verified snapshot not ready")?
            .to_vec()),
        21 => {
            let o = s.outcome();
            let (has_crc, crc_hi, crc_lo) = match o.prepare_checksum_u16 {
                Some(v) => (1u8, (v >> 8) as u8, v as u8),
                None => (0u8, 0u8, 0u8),
            };
            let garbled = (o.garbled_erase_replies.min(u16::MAX as u32)) as u16;
            let drained = (o.unsolicited_erase_bytes_drained.min(u16::MAX as u32)) as u16;
            Ok(vec![
                o.sector_tail_blank as u8,
                o.backup_confirmed as u8,
                o.erase_sent as u8,
                o.erase_confirmed as u8,
                has_crc,
                crc_hi,
                crc_lo,
                o.write_chunks_acked,
                o.readback_exact_match as u8,
                o.skipped_identical as u8,
                o.exit_confirmed as u8,
                o.cancel_deferred as u8,
                (garbled >> 8) as u8,
                garbled as u8,
                (drained >> 8) as u8,
                drained as u8,
            ])
        }
        22 => {
            s.transport_lost();
            Ok(encode_write_response(s, None))
        }
        _ => Err("Unknown write opcode".into()),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_opensaab_usb_Tech2Native_writeStep(
    mut env: JNIEnv,
    _: JClass,
    op: i32,
    input: JByteArray,
    now: i64,
) -> jbyteArray {
    if now < 0 || input.is_null() {
        let _ = env.throw_new("java/io/IOException", "Invalid writer input");
        return std::ptr::null_mut();
    }
    let Ok(bytes) = env.convert_byte_array(input) else {
        return std::ptr::null_mut();
    };
    match WRITE_SESSION.with(|s| write_step(&mut s.borrow_mut(), op, &bytes, now as u64)) {
        Ok(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(|b| b.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(msg) => {
            let _ = env.throw_new("java/io/IOException", msg);
            std::ptr::null_mut()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn packet_boundaries() {
        for (op, packet) in [
            (6, vec![0, 1, 2]),
            (6, vec![0x80, 1, 0x80, 2]),
            (7, vec![1, 0x60, 1, 2]),
        ] {
            assert_eq!(step(&mut None, op, &packet, 0).unwrap(), vec![1, 2]);
        }
        for (op, packet) in [
            (6, vec![0x80]),
            (6, vec![0x82, 1]),
            (7, vec![0]),
            (7, vec![1, 0x62]),
        ] {
            assert!(step(&mut None, op, &packet, 0).is_err());
        }
    }
    #[test]
    fn no_early_snapshot_or_implicit_retry() {
        let mut session = None;
        assert_eq!(
            &step(&mut session, 1, &[], 0).unwrap()[3..],
            &[0xef, 0x56, 0x80, 0x3b]
        );
        assert!(step(&mut session, 3, &[], 1).is_err());
        assert!(step(&mut session, 2, &[], 8001).is_err());
        assert!(step(&mut session, 2, &ENTER_ACK, 8002).is_err());
        step(&mut session, 0, &[], 8003).unwrap();
        assert!(session.is_none());
    }

    #[test]
    fn one_packet_at_a_time_with_clean_line_status() {
        for (op, payload_len) in [(6, 63), (7, 62)] {
            assert!(step(&mut None, op, &[0; 65], 0).is_err());
            assert_eq!(step(&mut None, op, &[0; 64], 0).unwrap().len(), payload_len);
        }
        assert!(step(&mut None, 6, &[0x80, 1, 0x82, 2], 0).is_err());
        assert!(step(&mut None, 6, &[0x01], 0).is_err());
        assert!(step(&mut None, 7, &[1, 0x60], 0).unwrap().is_empty());
        assert!(step(&mut None, 6, &[0], 0).unwrap().is_empty());
    }

    #[test]
    fn a_new_session_requires_explicit_release() {
        let mut session = None;
        step(&mut session, 1, &[], 0).unwrap();
        assert!(step(&mut session, 1, &[], 1).is_err());
        step(&mut session, 0, &[], 2).unwrap();
        assert!(step(&mut session, 2, &ENTER_ACK, 3).is_err());
        assert_eq!(&step(&mut session, 1, &[], 4).unwrap()[..3], &[0, 0, 0]);
    }

    #[test]
    fn verified_exit_is_required_even_after_the_last_chunk() {
        let mut session = None;
        step(&mut session, 1, &[], 0).unwrap();
        let mut request = step(&mut session, 2, &ENTER_ACK, 1).unwrap();
        let expected: Vec<u8> = (0..SSA_LEN).map(|i| (i * 37 + 13) as u8).collect();
        for (i, chunk) in expected.chunks(CHUNK_LEN).enumerate() {
            assert_eq!(request[3], 0x81);
            assert_eq!(
                u16::from_be_bytes([request[7], request[8]]) as usize,
                i * CHUNK_LEN
            );
            assert_eq!(request[9] as usize, chunk.len());
            let mut frame = vec![0x81, 0x55 + chunk.len() as u8];
            frame.extend_from_slice(chunk);
            frame.push(frame.iter().fold(0u8, |sum, b| sum.wrapping_sub(*b)));
            request = step(&mut session, 2, &frame, 2 + i as u64).unwrap();
        }
        assert_eq!(&request[3..], &[0x8b, 0x56, 1, 0x1e]);
        assert!(step(&mut session, 3, &[], 20).is_err());
        assert_eq!(step(&mut session, 2, &EXIT_ACK, 21).unwrap(), [2, 202, 1]);
        assert_eq!(step(&mut session, 3, &[], 22).unwrap(), expected);
        step(&mut session, 0, &[], 23).unwrap();
        assert!(step(&mut session, 3, &[], 24).is_err());
    }

    #[test]
    fn write_step_enforces_backup_pause_cancel_lock_and_exit() {
        let mut pre = [0xffu8; SSA_LEN];
        pre[0] = 0xb1;
        pre[1] = 0x00;
        pre[0x14..0x14 + 17].copy_from_slice(b"YS3FB49S251012345");
        pre[0x132..0x13a].copy_from_slice(&[0x00, 0x01, 0x03, 0x00, 0x12, 0x34, 0xff, 0xff]);
        let mut post = pre;
        post[0x04] = 0x42;
        post[0x25] = 0x01;
        post[0x26..0x2e].copy_from_slice(b"ABCD1234");
        post[0x138] = 0x56;
        post[0x139] = 0x78;
        let mut init_payload = Vec::with_capacity(SSA_LEN * 2);
        init_payload.extend_from_slice(&pre);
        init_payload.extend_from_slice(&post);

        let mut ws = None;
        let r0 = write_step(&mut ws, 10, &init_payload, 100).unwrap();
        assert_eq!(r0[0], 1); // AwaitEnter
        assert_eq!(&r0[4..], &[0xef, 0x56, 0x80, 0x3b]);

        let mut t = 110u64;
        let _ = write_step(&mut ws, 14, &ENTER_ACK, t).unwrap();
        for chunk in pre.chunks(CHUNK_LEN) {
            t += 10;
            let mut f = vec![0x81, 0x55 + chunk.len() as u8];
            f.extend_from_slice(chunk);
            f.push(f.iter().fold(0u8, |s, b| s.wrapping_sub(*b)));
            write_step(&mut ws, 14, &f, t).unwrap();
        }
        // 4 blank tail probes
        let mut blank_f = vec![0x81, 0x7d];
        blank_f.extend_from_slice(&[0xffu8; CHUNK_LEN]);
        blank_f.push(blank_f.iter().fold(0u8, |s, b| s.wrapping_sub(*b)));
        let mut last = vec![];
        for _ in 0..4 {
            t += 10;
            last = write_step(&mut ws, 14, &blank_f, t).unwrap();
        }
        assert_eq!(last[0], 4); // AwaitHostBackup
        assert_eq!(write_step(&mut ws, 19, &[], t).unwrap(), pre);

        // Confirm backup -> emits 0x87 erase and locks cancel
        t += 10;
        let erase_resp = write_step(&mut ws, 15, &[], t).unwrap();
        assert_eq!(erase_resp[0], 5); // EraseSettle
        assert_ne!(erase_resp[3] & 1, 0); // cancel_locked
        assert_eq!(&erase_resp[4..], &[0x87, 0x58, 0x00, 0x0f, 0x07, 0x0b]);
        assert_eq!(
            write_step(&mut ws, 18, &[], t + 5).unwrap_err(),
            "CANCEL_DEFERRED_DURING_FLASH"
        );
        write_step(&mut ws, 0, &[], t + 10).unwrap();
    }
}
