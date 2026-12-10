// SPDX-License-Identifier: MPL-2.0
use opensaab_kline_startup::{framing::Frame, *};
use std::collections::VecDeque;
fn rec(b: &[u8], flags: u32) -> Vec<u8> {
    let mut r = words(&[4, 1]);
    r.extend((b.len() as u16).to_le_bytes());
    r.extend(flags.to_le_bytes());
    r.extend(0u16.to_le_bytes());
    r.extend(b);
    r
}
fn read(b: &[u8], flags: u32) -> Vec<u8> {
    let r = rec(b, flags);
    let mut p = vec![1, 0];
    p.extend((r.len() as u16).to_le_bytes());
    p.extend(r);
    p
}
fn reply(op: u16, p: Vec<u8>) -> Frame {
    command(op, p)
}
struct Fake {
    rx: VecDeque<Frame>,
    tx: Vec<Frame>,
    cancel: bool,
}
impl Link for Fake {
    fn exchange(&mut self, f: Frame) -> Result<Frame, String> {
        self.tx.push(f.clone());
        let r = self.rx.pop_front().ok_or("unexpected extra request")?;
        assert_eq!(r.opcode, f.opcode);
        Ok(r)
    }
    fn stage(&mut self, _: &str) {}
    fn origin(&self) -> &'static str {
        "replay"
    }
    fn cancelled(&self) -> bool {
        self.cancel
    }
}
fn fixture() -> Fake {
    let id = reply(1, b"CHIPSOFT J2534 Pro v. 1.5.2".to_vec());
    let mut rx = VecDeque::from([id, reply(8, vec![]), reply(4, vec![])]);
    for v in [10400u32, 20, 55, 5] {
        rx.push_back(reply(12, words(&[v])));
    }
    rx.extend([
        reply(18, vec![]),
        reply(6, rec(&kwp(&[0xc1, 0xef, 0x8f], 0xf1, 0x11), 0)),
        reply(15, vec![0; 8]),
        reply(16, read(&kwp(b"\x5a\x90YS3DF58K712005543", 0xf1, 0x11), 0)),
        reply(5, vec![]),
        reply(32, vec![]),
    ]);
    Fake {
        rx,
        tx: vec![],
        cancel: false,
    }
}
#[test]
fn fresh_vin_one_request_and_cleanup() {
    let mut f = fixture();
    let r = run(&mut f);
    assert_eq!(r["status"], "vin_received");
    assert_eq!(r["vin"], "YS3DF58K712005543");
    assert_eq!(f.tx.iter().filter(|x| x.opcode == 15).count(), 1);
    assert_eq!(f.tx.last().unwrap().opcode, 32);
}
#[test]
fn wrong_baud_stops_before_vehicle_requests() {
    let mut f = fixture();
    f.rx[3] = reply(12, words(&[9600]));
    f.rx.drain(4..11);
    let r = run(&mut f);
    assert_eq!(r["reason"], "baud_readback_unverified_or_mismatch");
    assert!(!f.tx.iter().any(|x| x.opcode == 6 || x.opcode == 15));
}
#[test]
fn unknown_firmware_identified_without_channel() {
    let mut f = fixture();
    f.rx[0].payload = b"CHIPSOFT J2534 Mid v. 0.995".to_vec();
    let r = run(&mut f);
    assert_eq!(r["reason"], "firmware_profile_unqualified");
    assert_eq!(f.tx.len(), 1);
    assert!(r["firmware_reported"].as_str().unwrap().contains("Mid"));
}
#[test]
fn init_echo_is_not_ecu_response() {
    let mut f = fixture();
    f.rx[8] = reply(6, rec(&kwp(&[0x81], 0x11, 0xf1), 0));
    f.rx.drain(9..11);
    let r = run(&mut f);
    assert_eq!(r["stage"], "kline_initialization");
    assert!(!f.tx.iter().any(|x| x.opcode == 15));
}
#[test]
fn bad_vin_never_published() {
    let mut f = fixture();
    f.rx[10] = reply(16, read(&kwp(b"\x5a\x90YS3DF58KI12005543", 0xf1, 0x11), 0));
    let r = run(&mut f);
    assert_eq!(r["reason"], "invalid_complete_vin");
    assert!(r["vin"].is_null());
}
#[test]
fn checksum_corruption_fails() {
    let mut b = kwp(b"\x5a\x90YS3DF58K712005543", 0xf1, 0x11);
    b[6] ^= 1;
    assert!(kwp_payload(&b).is_err());
}
#[test]
fn incomplete_and_wrong_address_fail() {
    let b = kwp(&[0xc1], 0xf1, 0x11);
    for n in 0..b.len() {
        assert!(kwp_payload(&b[..n]).is_err());
    }
    assert!(kwp_payload(&kwp(&[0xc1], 0xf1, 0x12)).is_err());
}
#[test]
fn cancelled_before_identification_emits_nothing() {
    let mut f = fixture();
    f.cancel = true;
    let r = run(&mut f);
    assert_eq!(r["reason"], "cancelled");
    assert!(f.tx.is_empty());
}
#[test]
fn cleanup_failure_does_not_hide_vin_or_claim_success() {
    let mut f = fixture();
    f.rx[11].status = 1;
    let r = run(&mut f);
    assert_eq!(r["status"], "vin_received_cleanup_failed");
    assert!(r["vin"].is_string());
}
#[test]
fn negative_response_and_pending_are_distinct() {
    let mut f = fixture();
    f.rx.insert(
        10,
        reply(16, read(&kwp(&[0x7f, 0x1a, 0x78], 0xf1, 0x11), 0)),
    );
    assert_eq!(run(&mut f)["status"], "vin_received");
    let mut f = fixture();
    f.rx[10] = reply(16, read(&kwp(&[0x7f, 0x1a, 0x11], 0xf1, 0x11), 0));
    assert_eq!(run(&mut f)["status"], "failed");
}
#[test]
fn invalid_record_length_and_protocol_rejected() {
    let b = rec(&[1, 2], 0);
    for n in 0..b.len() {
        assert!(record(&b[..n]).is_err());
    }
    let mut b = b;
    b[0] = 5;
    assert!(record(&b).is_err());
}
#[test]
fn allowlist_contains_only_kline_and_one_vin() {
    let g = gate();
    assert_eq!(g["startup"].as_array().unwrap().len(), 10);
    assert_eq!(g["profile"], PROFILE);
    assert_eq!(fast_init().payload[16..], kwp(&[0x81], 0x11, 0xf1));
    assert_eq!(vin_request().payload[20..], kwp(&[0x1a, 0x90], 0x11, 0xf1));
}
