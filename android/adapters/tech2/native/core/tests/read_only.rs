// SPDX-License-Identifier: MPL-2.0
use opensaab_tech2_companion::*;

const MARKERS: ReplyMarkers = BENCH_TECH2_MARKERS;

fn session() -> ReadOnlySession {
    ReadOnlySession::new(MARKERS, Limits::default()).unwrap()
}

fn ready() -> ReadOnlySession {
    let mut s = session();
    s.begin(0).unwrap();
    s.receive(&ENTER_ACK, 1).unwrap();
    s
}

fn synthetic_ssa() -> [u8; SSA_LEN] {
    let mut data = [0xff; SSA_LEN];
    for (i, b) in data.iter_mut().enumerate() {
        *b = (i % 251) as u8;
    }
    data[0x14..0x25].copy_from_slice(b"TEST0000000000001");
    data[0x26..0x2e].fill(0xff);
    data
}

// Test peer is independent of the production command encoder.
fn reply(header: u8, marker: u8, payload: &[u8]) -> Vec<u8> {
    let mut frame = vec![header, marker];
    frame.extend_from_slice(payload);
    let sum: u32 = frame.iter().map(|b| *b as u32).sum();
    frame.push(((256 - sum % 256) % 256) as u8);
    frame
}

fn chunk_reply(data: &[u8], offset: usize, len: usize) -> Vec<u8> {
    reply(
        0x81,
        if len == 40 { 0x7d } else { 0x77 },
        &data[offset..offset + len],
    )
}

fn finish_read(s: &mut ReadOnlySession, data: &[u8], fragmented: bool) -> Vec<Command> {
    let mut command = s.read_ssa(2).unwrap();
    let mut commands = Vec::new();
    let mut now = 3;
    loop {
        let CommandKind::ReadSsa { offset, len } = command.kind else {
            panic!("not a read")
        };
        let frame = chunk_reply(data, offset as usize, len as usize);
        commands.push(command);
        let mut next = None;
        if fragmented {
            for byte in frame {
                next = s.receive(&[byte], now).unwrap();
                now += 1;
            }
        } else {
            next = s.receive(&frame, now).unwrap();
            now += 1;
        }
        match next {
            Some(c) => command = c,
            None => break,
        }
    }
    commands
}

#[test]
fn exact_legacy_request_vectors_and_final_short_chunk() {
    let mut s = session();
    assert_eq!(s.begin(0).unwrap().bytes(), &[0xef, 0x56, 0x80, 0x3b]);
    s.receive(&ENTER_ACK, 1).unwrap();
    let commands = finish_read(&mut s, &synthetic_ssa(), false);
    assert_eq!(commands.len(), 18);
    assert_eq!(
        commands[0].bytes(),
        &[0x81, 0x5a, 0x0f, 0x2e, 0, 0, 0x28, 0xc0]
    );
    assert_eq!(
        commands[1].bytes(),
        &[0x81, 0x5a, 0x0f, 0x2e, 0, 0x28, 0x28, 0x98]
    );
    assert_eq!(
        commands[17].bytes(),
        &[0x81, 0x5a, 0x0f, 0x2e, 2, 0xa8, 0x22, 0x1c]
    );
    for (i, command) in commands.iter().enumerate() {
        assert_eq!(
            command.kind,
            CommandKind::ReadSsa {
                offset: (i * 40) as u16,
                len: if i == 17 { 34 } else { 40 }
            }
        );
        assert_eq!(
            command.bytes().iter().map(|b| *b as u32).sum::<u32>() % 256,
            0
        );
    }
    assert_eq!(s.stop(30).unwrap().bytes(), &[0x8b, 0x56, 1, 0x1e]);
    assert_eq!(s.cleanup(), ProtocolCleanup::Unconfirmed);
    s.receive(&EXIT_ACK, 31).unwrap();
    assert_eq!(s.cleanup(), ProtocolCleanup::Confirmed);
    assert_eq!(s.state(), State::Closed);
    assert_eq!(s.snapshot().unwrap().bytes(), &synthetic_ssa());
}

#[test]
fn full_read_one_byte_at_a_time_matches_whole_frames() {
    let mut a = ready();
    let mut b = ready();
    let data = synthetic_ssa();
    assert_eq!(
        finish_read(&mut a, &data, false),
        finish_read(&mut b, &data, true)
    );
    assert_eq!(a.snapshot().unwrap().bytes(), b.snapshot().unwrap().bytes());
}

#[test]
fn every_split_of_entry_ack_and_full_chunk_is_supported() {
    for split in 0..=4 {
        let mut s = session();
        s.begin(0).unwrap();
        s.receive(&ENTER_ACK[..split], 1).unwrap();
        if split < 4 {
            s.receive(&ENTER_ACK[split..], 2).unwrap();
        }
        assert_eq!(s.state(), State::Ready);
    }
    let frame = chunk_reply(&synthetic_ssa(), 0, 40);
    for split in 0..=frame.len() {
        let mut s = ready();
        s.read_ssa(2).unwrap();
        let first = s.receive(&frame[..split], 3).unwrap();
        let next = if split < frame.len() {
            s.receive(&frame[split..], 4).unwrap()
        } else {
            first
        };
        assert_eq!(
            next.unwrap().kind,
            CommandKind::ReadSsa {
                offset: 40,
                len: 40
            }
        );
        assert_eq!(s.received_bytes(), 40);
    }
}

#[test]
fn no_partial_snapshot_is_exposed() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    let frame = chunk_reply(&synthetic_ssa(), 0, 40);
    s.receive(&frame, 3).unwrap();
    assert_eq!(s.received_bytes(), 40);
    assert!(s.snapshot().is_none());
}

#[test]
fn invalid_checksum_in_every_position_is_rejected() {
    let good = chunk_reply(&synthetic_ssa(), 0, 40);
    for i in 0..good.len() {
        let mut s = ready();
        s.read_ssa(2).unwrap();
        let mut bad = good.clone();
        bad[i] ^= 1;
        assert!(s.receive(&bad, 3).is_err());
        assert!(matches!(s.state(), State::Failed(_)));
        assert_eq!(s.received_bytes(), 0);
        assert!(s.snapshot().is_none());
    }
}

#[test]
fn checksummed_wrong_header_is_rejected() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    let frame = reply(0x84, 0x7d, &[0; 40]);
    assert_eq!(s.receive(&frame, 3), Err(Error::BadHeader));
}

#[test]
fn checksummed_wrong_reply_marker_is_rejected() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    assert_eq!(
        s.receive(&reply(0x81, 0x56, &[0; 40]), 3),
        Err(Error::BadMarker)
    );
}

#[test]
fn final_chunk_uses_its_separate_pinned_marker() {
    let mut s = ready();
    let data = synthetic_ssa();
    s.read_ssa(2).unwrap();
    for i in 0..17 {
        s.receive(&chunk_reply(&data, i * 40, 40), 3 + i as u64)
            .unwrap();
    }
    assert_eq!(
        s.receive(&reply(0x81, 0x7d, &data[680..]), 30),
        Err(Error::BadMarker)
    );
}

#[test]
fn wrong_entry_ack_with_valid_checksum_cannot_open_session() {
    let mut s = session();
    s.begin(0).unwrap();
    assert_eq!(s.receive(&[0xef, 0x56, 0, 0xbb], 1), Err(Error::BadAck));
    assert_eq!(s.read_ssa(2), Err(Error::InvalidState));
}

#[test]
fn wrong_exit_ack_with_valid_checksum_never_confirms_cleanup() {
    let mut s = ready();
    s.stop(2).unwrap();
    assert_eq!(s.receive(&[0x8b, 0x56, 1, 0x1e], 3), Err(Error::BadAck));
    assert_eq!(s.cleanup(), ProtocolCleanup::Unconfirmed);
}

#[test]
fn missing_exit_ack_is_failure_instead_of_legacy_success() {
    let mut s = ready();
    s.stop(2).unwrap();
    assert_eq!(s.tick(5002), Err(Error::ReplyTimeout));
    assert_eq!(s.cleanup(), ProtocolCleanup::Unconfirmed);
    assert_eq!(s.state(), State::Failed(Error::ReplyTimeout));
    assert_eq!(s.begin(5003), Err(Error::InvalidState));
}

#[test]
fn truncated_read_times_out_without_snapshot() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    s.receive(&[0x81, 0x7d, 0], 3).unwrap();
    assert_eq!(s.tick(5002), Err(Error::ReplyTimeout));
    assert!(s.snapshot().is_none());
}

#[test]
fn slow_bytes_do_not_extend_deadline() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    s.receive(&[0x81], 1000).unwrap();
    s.receive(&[0x7d], 4999).unwrap();
    assert_eq!(s.receive(&[0], 5002), Err(Error::ReplyTimeout));
}

#[test]
fn entry_deadline_is_distinct_from_read_deadline() {
    let mut s = session();
    s.begin(10).unwrap();
    s.tick(8009).unwrap();
    assert_eq!(s.tick(8010), Err(Error::ReplyTimeout));
}

#[test]
fn idle_ready_state_has_absolute_session_deadline() {
    let mut s = ready();
    s.tick(119999).unwrap();
    assert_eq!(s.read_ssa(120000), Err(Error::TotalTimeout));
}

#[test]
fn complete_read_does_not_reset_total_deadline() {
    let mut s = ready();
    finish_read(&mut s, &synthetic_ssa(), false);
    assert_eq!(s.stop(120000), Err(Error::TotalTimeout));
}

#[test]
fn regressing_clock_fails_closed() {
    let mut s = ready();
    s.read_ssa(5).unwrap();
    assert_eq!(s.tick(4), Err(Error::ClockRegressed));
}

#[test]
fn monotonic_clock_near_u64_max_does_not_overflow() {
    let mut s = session();
    s.begin(u64::MAX - 10).unwrap();
    s.receive(&ENTER_ACK, u64::MAX - 9).unwrap();
    s.stop(u64::MAX - 8).unwrap();
    s.receive(&EXIT_ACK, u64::MAX).unwrap();
    assert_eq!(s.state(), State::Closed);
}

#[test]
fn receive_call_budget_bounds_empty_reads() {
    let mut s = ReadOnlySession::new(
        MARKERS,
        Limits {
            max_receive_calls: 2,
            ..Limits::default()
        },
    )
    .unwrap();
    s.begin(0).unwrap();
    s.receive(&[], 1).unwrap();
    s.receive(&[], 1).unwrap();
    assert_eq!(s.receive(&[], 1), Err(Error::ReceiveLimit));
}

#[test]
fn coalesced_duplicate_ack_is_rejected_without_silent_discard() {
    let mut s = session();
    s.begin(0).unwrap();
    let mut doubled = ENTER_ACK.to_vec();
    doubled.extend_from_slice(&ENTER_ACK);
    assert_eq!(s.receive(&doubled, 1), Err(Error::UnexpectedData));
}

#[test]
fn oversized_input_is_rejected_before_buffering() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    assert_eq!(s.receive(&[0; 4096], 3), Err(Error::UnexpectedData));
}

#[test]
fn trailing_byte_after_partial_reply_is_rejected() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    let frame = chunk_reply(&synthetic_ssa(), 0, 40);
    s.receive(&frame[..20], 3).unwrap();
    let mut rest = frame[20..].to_vec();
    rest.push(0);
    assert_eq!(s.receive(&rest, 4), Err(Error::UnexpectedData));
}

#[test]
fn no_noise_scanning_can_manufacture_a_valid_ack() {
    let mut s = session();
    s.begin(0).unwrap();
    assert_eq!(s.receive(&[0, 0xef, 0x56, 1], 1), Err(Error::BadHeader));
}

#[test]
fn cancellation_during_transfer_is_terminal_and_clears_partial_data() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    s.receive(&chunk_reply(&synthetic_ssa(), 0, 40), 3).unwrap();
    s.cancel();
    assert_eq!(s.state(), State::Cancelled);
    assert_eq!(s.received_bytes(), 0);
    assert_eq!(s.cleanup(), ProtocolCleanup::Unconfirmed);
    assert!(s.snapshot().is_none());
    assert_eq!(s.receive(&ENTER_ACK, 4), Err(Error::InvalidState));
    assert_eq!(s.stop(4), Err(Error::InvalidState));
}

#[test]
fn cancellation_while_awaiting_exit_cannot_later_report_success() {
    let mut s = ready();
    s.stop(2).unwrap();
    s.cancel();
    assert_eq!(s.receive(&EXIT_ACK, 3), Err(Error::InvalidState));
    assert_eq!(s.cleanup(), ProtocolCleanup::Unconfirmed);
}

#[test]
fn transport_loss_never_retries_or_exposes_partial_ssa() {
    let mut s = ready();
    s.read_ssa(2).unwrap();
    s.transport_lost();
    assert_eq!(s.state(), State::Failed(Error::TransportLost));
    assert_eq!(s.read_ssa(3), Err(Error::InvalidState));
    assert_eq!(s.cleanup(), ProtocolCleanup::Unconfirmed);
}

#[test]
fn commands_cannot_overlap_or_be_injected_before_entry_ack() {
    let mut s = session();
    assert_eq!(s.read_ssa(0), Err(Error::InvalidState));
    s.begin(0).unwrap();
    assert_eq!(s.begin(0), Err(Error::InvalidState));
    assert_eq!(s.stop(0), Err(Error::InvalidState));
    s.receive(&ENTER_ACK, 1).unwrap();
    s.read_ssa(2).unwrap();
    assert_eq!(s.read_ssa(2), Err(Error::InvalidState));
    assert_eq!(s.stop(2), Err(Error::InvalidState));
}

#[test]
fn snapshot_has_safe_field_names_and_redacted_debug() {
    let mut s = ready();
    finish_read(&mut s, &synthetic_ssa(), false);
    let data = s.snapshot().unwrap();
    assert_eq!(data.vin(), Some("TEST0000000000001"));
    assert_eq!(data.card_field_status(), CardFieldStatus::Erased);
    assert_eq!(
        format!("{data:?}"),
        "SsaSnapshot { bytes: [REDACTED; 714] }"
    );
}

#[test]
fn non_erased_card_field_is_only_a_card_observation() {
    let mut data = synthetic_ssa();
    data[0x26] = 0;
    let mut s = ready();
    finish_read(&mut s, &data, false);
    assert_eq!(
        s.snapshot().unwrap().card_field_status(),
        CardFieldStatus::NonErased
    );
}

#[test]
fn invalid_vin_bytes_are_not_silently_trimmed_or_decoded() {
    for b in [0, 0xff, b'I', b'O', b'Q', b'a'] {
        let mut data = synthetic_ssa();
        data[0x14] = b;
        let mut s = ready();
        finish_read(&mut s, &data, false);
        assert_eq!(s.snapshot().unwrap().vin(), None);
    }
}

#[test]
fn reconnect_requires_a_fresh_session_and_starts_at_zero() {
    let mut old = ready();
    finish_read(&mut old, &synthetic_ssa(), false);
    old.stop(30).unwrap();
    old.receive(&EXIT_ACK, 31).unwrap();
    assert_eq!(old.begin(32), Err(Error::InvalidState));
    let mut fresh = ready();
    assert!(fresh.snapshot().is_none());
    assert_eq!(
        fresh.read_ssa(2).unwrap().kind,
        CommandKind::ReadSsa { offset: 0, len: 40 }
    );
}

#[test]
fn invalid_limits_are_rejected() {
    for limits in [
        Limits {
            enter_timeout_ms: 0,
            ..Limits::default()
        },
        Limits {
            reply_timeout_ms: 0,
            ..Limits::default()
        },
        Limits {
            total_timeout_ms: 1,
            ..Limits::default()
        },
        Limits {
            max_receive_calls: 0,
            ..Limits::default()
        },
    ] {
        assert!(matches!(
            ReadOnlySession::new(MARKERS, limits),
            Err(Error::InvalidLimits)
        ));
    }
}
