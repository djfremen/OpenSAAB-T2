// SPDX-License-Identifier: MPL-2.0
//! Experimental, single-profile Chipsoft K-Line VIN startup. No CAN dependency.
//! Independently authored from public KWP/J2534 interfaces and OEM wire analysis.
#[path = "../../../src/adapters/chipsoft/protocol.rs"]
pub mod framing;
use framing::Frame;
use serde_json::{json, Value};
use std::time::{Duration, Instant};

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const PROTOCOL: u32 = 4; // J2534 ISO14230, ordinary pin-7 route.
pub const BAUD: u32 = 10400;
pub const PROFILE: &str = "og93-t7-pin7-vin-static.2";
pub fn command(opcode: u16, payload: Vec<u8>) -> Frame {
    Frame {
        opcode,
        status: 0,
        payload,
    }
}
pub fn words(v: &[u32]) -> Vec<u8> {
    v.iter().flat_map(|x| x.to_le_bytes()).collect()
}
pub fn gate() -> Value {
    let mut startup = vec![
        command(1, vec![]),
        command(8, vec![]),
        command(4, words(&[PROTOCOL, 0x200, BAUD])),
    ];
    for p in [1, 7, 10, 12] {
        startup.push(command(12, words(&[PROTOCOL, p, 0])));
    }
    startup.extend([command(18, words(&[PROTOCOL])), fast_init(), vin_request()]);
    let hex = |f: Frame| {
        f.encode()
            .unwrap()
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect::<String>()
    };
    json!({"profile":PROFILE,"startup":startup.into_iter().map(hex).collect::<Vec<_>>(),
        "read":hex(command(16,words(&[PROTOCOL,20]))),
        "channel_close":hex(command(5,words(&[PROTOCOL]))),"device_close":hex(command(32,vec![]))})
}

pub trait Link {
    fn exchange(&mut self, request: Frame) -> Result<Frame, String>;
    fn stage(&mut self, name: &str);
    fn origin(&self) -> &'static str {
        "physical"
    }
    fn cancelled(&self) -> bool {
        false
    }
}
fn checked(link: &mut impl Link, request: Frame) -> Result<Frame, String> {
    if link.cancelled() {
        return Err("cancelled".into());
    }
    let r = link.exchange(request)?;
    if r.status != 0 {
        return Err(format!("adapter_status_{:04x}", r.status));
    }
    Ok(r)
}
pub fn kwp(payload: &[u8], target: u8, source: u8) -> Vec<u8> {
    let mut b = vec![0x80, target, source, payload.len() as u8];
    b.extend(payload);
    b.push(b.iter().fold(0u8, |a, b| a.wrapping_add(*b)));
    b
}
/// Strict one-frame KWP addressing, length and checksum validation. No guessing.
pub fn kwp_payload(b: &[u8]) -> Result<&[u8], String> {
    if b.len() < 5 || b[0] & 0xc0 != 0x80 || b[1..3] != [0xf1, 0x11] {
        return Err("kwp_header_or_address".into());
    }
    let (start, len) = if b[0] & 0x3f == 0 {
        (4, b[3] as usize)
    } else {
        (3, (b[0] & 0x3f) as usize)
    };
    if len == 0 || start + len + 1 != b.len() {
        return Err("kwp_length".into());
    }
    if b[..b.len() - 1].iter().fold(0u8, |a, b| a.wrapping_add(*b)) != b[b.len() - 1] {
        return Err("kwp_checksum".into());
    }
    Ok(&b[start..start + len])
}
pub fn vin(payload: &[u8]) -> Result<String, String> {
    if payload.len() != 19
        || payload[..2] != [0x5a, 0x90]
        || &payload[2..5] != b"YS3"
        || !payload[2..]
            .iter()
            .all(|b| b.is_ascii_digit() || (b.is_ascii_uppercase() && !b"IOQ".contains(b)))
    {
        return Err("invalid_complete_vin".into());
    }
    String::from_utf8(payload[2..].to_vec()).map_err(|_| "vin_encoding".into())
}
pub fn fast_init() -> Frame {
    let data = kwp(&[0x81], 0x11, 0xf1);
    let mut p = words(&[PROTOCOL, 0]);
    p.extend((data.len() as u16).to_le_bytes());
    p.extend(0u32.to_le_bytes());
    p.extend(1u16.to_le_bytes()); // OEM FAST_INIT output requested.
    p.extend(data);
    command(6, p)
}
pub fn vin_request() -> Frame {
    let data = kwp(&[0x1a, 0x90], 0x11, 0xf1);
    let mut p = words(&[1000, PROTOCOL, 0]);
    p.extend((data.len() as u16).to_le_bytes());
    p.extend(0u32.to_le_bytes());
    p.extend(0u16.to_le_bytes());
    p.extend(data);
    command(15, p)
}
/// Chipsoft serial message record: no CAN identifier prefix and no CAN DLC.
pub fn record(p: &[u8]) -> Result<(u32, &[u8]), String> {
    if p.len() < 16 {
        return Err("record_header".into());
    }
    let get = |n| u32::from_le_bytes(p[n..n + 4].try_into().unwrap());
    let len = u16::from_le_bytes(p[8..10].try_into().unwrap()) as usize;
    if get(0) != PROTOCOL || len > 260 || p.len() != 16 + len || p[14..16] != [0, 0] {
        return Err("record_protocol_length_status".into());
    }
    Ok((get(10), &p[16..]))
}
pub fn records(p: &[u8]) -> Result<Vec<(u32, &[u8])>, String> {
    if p.len() < 4 {
        return Err("read_header".into());
    }
    let count = u16::from_le_bytes(p[..2].try_into().unwrap()) as usize;
    let size = u16::from_le_bytes(p[2..4].try_into().unwrap()) as usize;
    if count > 64 || size != p.len() - 4 {
        return Err("read_count_or_size".into());
    }
    let mut at = 4;
    let mut out = Vec::new();
    for _ in 0..count {
        if at + 16 > p.len() {
            return Err("read_truncated".into());
        }
        let n = 16 + u16::from_le_bytes(p[at + 8..at + 10].try_into().unwrap()) as usize;
        if at + n > p.len() {
            return Err("read_truncated".into());
        }
        out.push(record(&p[at..at + n])?);
        at += n;
    }
    if at != p.len() {
        return Err("read_trailing".into());
    }
    Ok(out)
}

pub fn run(link: &mut impl Link) -> Value {
    let mut result = json!({"schema":1,"version":VERSION,"profile":PROFILE,"origin":link.origin(),
        "qualification":"experimental; static wire mapping; OG vehicle verification pending",
        "status":"failed","stage":"adapter_identity","firmware_reported":null,
        "firmware_image_verified":false,"settings":[],"vin":null,"vin_requests":0,
        "channel_close_confirmed":false,"device_close_confirmed":false});
    let mut stage = "adapter_identity";
    let mut opened = false;
    let mut channel = false;
    let mut settings = Vec::new();
    let mut found = None;
    let operation = (|| -> Result<(), String> {
        link.stage(stage);
        let id = checked(link, command(1, vec![]))?;
        let text = std::str::from_utf8(&id.payload).map_err(|_| "identity_encoding")?;
        if text.len() > 128 || !text.bytes().all(|b| (0x20..=0x7e).contains(&b)) {
            return Err("identity_format".into());
        }
        result["firmware_reported"] = json!(text);
        if text != "CHIPSOFT J2534 Pro v. 1.5.2" {
            return Err("firmware_profile_unqualified".into());
        }
        stage = "device_open";
        link.stage(stage);
        opened = true;
        checked(link, command(8, vec![]))?;
        stage = "kline_channel";
        link.stage(stage);
        channel = true;
        checked(link, command(4, words(&[PROTOCOL, 0x200, BAUD])))?;
        stage = "settings_readback";
        link.stage(stage);
        for (parameter, name, required) in [
            (1, "baud", true),
            (7, "p1_max", false),
            (10, "p3_min", false),
            (12, "p4_min", false),
        ] {
            let r = link.exchange(command(12, words(&[PROTOCOL, parameter, 0])))?;
            let value = if r.status == 0 && r.payload.len() == 4 {
                Some(u32::from_le_bytes(r.payload[..].try_into().unwrap()))
            } else {
                None
            };
            settings.push(
                json!({"parameter":parameter,"name":name,"adapter_status":r.status,"value":value,
                "verification":if value.is_some(){"device_reply"}else{"unverified"}}),
            );
            if required && value != Some(BAUD) {
                return Err("baud_readback_unverified_or_mismatch".into());
            }
        }
        stage = "receive_queue_reset";
        link.stage(stage);
        checked(link, command(18, words(&[PROTOCOL])))?;
        stage = "kline_initialization";
        link.stage(stage);
        let init = checked(link, fast_init())?;
        let (flags, data) = record(&init.payload)?;
        if flags != 0 || kwp_payload(data)?.first() != Some(&0xc1) {
            return Err("fast_init_no_verified_ecu_response".into());
        }
        stage = "vin_request";
        link.stage(stage);
        result["vin_requests"] = json!(1);
        let sent = checked(link, vin_request())?;
        if sent.payload.len() != 8 || sent.payload[4..] != [0; 4] {
            return Err("vin_write_ack".into());
        }
        stage = "vin_response";
        link.stage(stage);
        let deadline = Instant::now() + Duration::from_secs(6);
        for _ in 0..1024 {
            if link.cancelled() {
                return Err("cancelled".into());
            }
            if Instant::now() >= deadline {
                break;
            }
            let reply = link.exchange(command(16, words(&[PROTOCOL, 20])))?;
            if (reply.status == 0x85 || reply.status == 207) && reply.payload.is_empty() {
                continue;
            }
            if reply.status != 0 {
                return Err(format!("read_status_{:04x}", reply.status));
            }
            for (flags, data) in records(&reply.payload)? {
                if flags & 3 != 0 && flags & !3 == 0 {
                    continue;
                } // TX indication/start of message are not ECU replies.
                if flags != 0 {
                    return Err("unknown_rx_flags".into());
                }
                if data == kwp(&[0x1a, 0x90], 0x11, 0xf1) {
                    continue;
                } // Exact request echo.
                let p = kwp_payload(data)?;
                if p == [0x7f, 0x1a, 0x78] {
                    continue;
                }
                if p.starts_with(&[0x7f, 0x1a]) {
                    return Err(format!("vin_negative_response_{:02x?}", p));
                }
                if found.is_some() {
                    return Err("multiple_vin_replies".into());
                }
                found = Some(vin(p)?);
            }
            if found.is_some() {
                return Ok(());
            }
        }
        Err("vin_timeout".into())
    })();
    if operation.is_err() {
        found = None;
    }
    result["stage"] = json!(stage);
    result["settings"] = json!(settings);
    result["vin"] = json!(found);
    if let Err(ref e) = operation {
        result["reason"] = json!(e);
    }
    link.stage("cleanup");
    // Cleanup is attempted even after cancellation. A desynchronized Link must refuse further I/O.
    if channel {
        result["channel_close_confirmed"] = json!(link
            .exchange(command(5, words(&[PROTOCOL])))
            .map(|r| r.status == 0)
            .unwrap_or(false));
    }
    if opened {
        result["device_close_confirmed"] = json!(link
            .exchange(command(32, vec![]))
            .map(|r| r.status == 0)
            .unwrap_or(false));
    }
    let clean = (!channel || result["channel_close_confirmed"] == true)
        && (!opened || result["device_close_confirmed"] == true);
    result["protocol_cleanup_confirmed"] = json!(clean);
    result["status"] = json!(if operation.is_ok() && clean {
        "vin_received"
    } else if operation.is_ok() {
        "vin_received_cleanup_failed"
    } else {
        "failed"
    });
    result
}
