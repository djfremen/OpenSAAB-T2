// SPDX-License-Identifier: MPL-2.0
//! Bounded schema-1 worker for the physical Tech 2 companion (read-only + verified write-back).
//!
//! Owns all protocol framing (`opensaab_tech2_companion::ReadOnlySession` and
//! `opensaab_tech2_companion::write_session::VerifiedWriteSession`),
//! Keyspan USA-90 wire encoding/decoding (`opensaab_tech2_companion::keyspan_usa90`),
//! POSIX serial transport, and SSA inspection/reply validation (`tech2_emu::security`).

use base64::{engine::general_purpose::STANDARD, Engine};
use opensaab_tech2_companion::{
    keyspan_usa90::{self, PortConfig, PortStatus},
    write_session::{self, VerifiedWriteSession, WriteLimits, WriteMode, WritePhase, WriteStep},
    Limits, ProtocolCleanup, ReadOnlySession, State, BENCH_TECH2_MARKERS, SERIAL_BAUD, SSA_LEN,
};
use serde_json::{json, Value};
use std::env;
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::time::{Duration, Instant};
use tech2_emu::security;

const MAX_REQUEST_BYTES: usize = 2 * 1024 * 1024;
const ENTER_MAX_ATTEMPTS: usize = 6;

fn main() {
    if env::args().any(|a| a == "--keyspan-stdio") {
        if let Err(err) = run_keyspan_stdio() {
            let _ = emit_line(&json!({"action": "done", "ok": false, "error": err}));
            std::process::exit(1);
        }
        return;
    }
    if env::args().any(|a| a == "--keyspan-exit-stdio") {
        if let Err(err) = run_keyspan_exit_stdio() {
            let _ = emit_line(&json!({"action": "done", "ok": false, "error": err}));
            std::process::exit(1);
        }
        return;
    }
    if env::args().any(|a| a == "--keyspan-write-stdio") {
        if let Err(err) = run_keyspan_write_stdio() {
            let _ = emit_line(&json!({"action": "done", "ok": false, "error": err}));
            std::process::exit(1);
        }
        return;
    }

    let mut input = Vec::new();
    let result = (|| -> Result<Value, String> {
        io::stdin()
            .take((MAX_REQUEST_BYTES + 1) as u64)
            .read_to_end(&mut input)
            .map_err(|_| "Cannot read request")?;
        if input.len() > MAX_REQUEST_BYTES {
            return Err("Request too large".into());
        }
        let v: Value = serde_json::from_slice(&input).map_err(|_| "Invalid request JSON")?;
        dispatch(&v)
    })();

    match result {
        Ok(v) => println!("{}", json!({"ok": true, "result": v})),
        Err(e) => {
            println!("{}", json!({"ok": false, "error": e}));
            std::process::exit(1);
        }
    }
}

fn dispatch(req: &Value) -> Result<Value, String> {
    if req.get("schema").and_then(Value::as_u64) != Some(1) {
        return Err("Unsupported request schema".into());
    }
    let op = req
        .get("op")
        .and_then(Value::as_str)
        .ok_or("Missing op field")?;
    match op {
        "version" => Ok(json!({
            "companion_crate_version": opensaab_tech2_companion::VERSION,
            "ssa_len": SSA_LEN,
            "read_only": false,
            "verified_write_supported": true,
        })),
        "inspect_bin" => {
            let path = req
                .get("path")
                .and_then(Value::as_str)
                .ok_or("Missing path")?;
            let (ssa, source_kind) = read_ssa_from_file(Path::new(path))?;
            Ok(inspect_ssa_json(&ssa, source_kind))
        }
        "inspect_ssa" => {
            let b64 = req
                .get("ssa_base64")
                .and_then(Value::as_str)
                .ok_or("Missing ssa_base64")?;
            let raw = STANDARD
                .decode(b64.trim())
                .map_err(|_| "Invalid base64 SSA data")?;
            if raw.len() != SSA_LEN {
                return Err(format!("Expected {SSA_LEN} SSA bytes, got {}", raw.len()));
            }
            Ok(inspect_ssa_json(&raw, "ssa_base64"))
        }
        "validate_reply" => {
            let before_b64 = req
                .get("before_base64")
                .and_then(Value::as_str)
                .ok_or("Missing before_base64")?;
            let before = STANDARD
                .decode(before_b64.trim())
                .map_err(|_| "Invalid before_base64")?;
            let response = req
                .get("response")
                .and_then(Value::as_object)
                .ok_or("Missing response object")?;
            let after_b64 = response
                .get("SSA_DATA")
                .and_then(Value::as_str)
                .ok_or("Security service response missing SSA_DATA")?;
            let after = STANDARD
                .decode(after_b64.trim())
                .map_err(|_| "Security service returned invalid base64 SSA_DATA")?;
            security::validate_reply_allowing_post_auth(&before, &after)?;
            let mut out = inspect_ssa_json(&after, "processed_reply");
            if let Some(obj) = out.as_object_mut() {
                obj.insert("validated".into(), json!(true));
                obj.insert("before_sha256".into(), json!(security::hash(&before)));
            }
            Ok(out)
        }
        "read_posix_serial" => {
            #[cfg(unix)]
            {
                let port = req
                    .get("port")
                    .and_then(Value::as_str)
                    .ok_or("Missing serial port path")?;
                let output_path = req.get("output_path").and_then(Value::as_str);
                let hold_dl = req
                    .get("hold_download_mode")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                read_posix_serial(port, output_path, hold_dl)
            }
            #[cfg(not(unix))]
            {
                Err("POSIX serial read is only supported on Unix targets".into())
            }
        }
        "write_posix_serial" => {
            #[cfg(unix)]
            {
                let port = req
                    .get("port")
                    .and_then(Value::as_str)
                    .ok_or("Missing serial port path")?;
                let ssa_b64 = req
                    .get("ssa_base64")
                    .and_then(Value::as_str)
                    .ok_or("Missing ssa_base64")?;
                let expected_pre_b64 = req.get("expected_pre_base64").and_then(Value::as_str);
                let expected_target_b64 = req.get("expected_target_base64").and_then(Value::as_str);
                let restore_backup = req.get("restore_backup").and_then(Value::as_bool).unwrap_or(false);
                let backup_path = req.get("backup_path").and_then(Value::as_str);
                let wire_log = req.get("wire_log_path").and_then(Value::as_str);
                write_posix_serial(
                    port,
                    ssa_b64,
                    expected_pre_b64,
                    expected_target_b64,
                    restore_backup,
                    backup_path,
                    wire_log,
                )
            }
            #[cfg(not(unix))]
            {
                Err("POSIX serial write is only supported on Unix targets".into())
            }
        }
        "exit_posix_serial" => {
            #[cfg(unix)]
            {
                let port = req
                    .get("port")
                    .and_then(Value::as_str)
                    .ok_or("Missing serial port path")?;
                exit_posix_serial(port)
            }
            #[cfg(not(unix))]
            {
                Err("POSIX serial exit is only supported on Unix targets".into())
            }
        }
        _ => Err(format!("Unsupported op: {op}")),
    }
}

fn read_ssa_from_file(path: &Path) -> Result<(Vec<u8>, &'static str), String> {
    let meta = fs::metadata(path).map_err(|e| format!("Cannot read file metadata: {e}"))?;
    let len = meta.len() as usize;
    if len == SSA_LEN {
        let bytes = fs::read(path).map_err(|e| format!("Cannot read SSA file: {e}"))?;
        if bytes.len() != SSA_LEN {
            return Err("SSA file size changed during read".into());
        }
        Ok((bytes, "ssa_714"))
    } else if len == security::CARD_SIZE {
        let mut f = File::open(path).map_err(|e| format!("Cannot open master BIN: {e}"))?;
        f.seek(SeekFrom::Start(security::OFFSET as u64))
            .map_err(|e| format!("Cannot seek to SSA offset: {e}"))?;
        let mut sector = vec![0u8; 131_072];
        f.read_exact(&mut sector)
            .map_err(|e| format!("Cannot read sector 7 from master BIN: {e}"))?;
        if sector[SSA_LEN..].iter().any(|&b| b != 0xff) {
            return Err(
                "32 MB BIN is not a Saab SSA card (non-0xFF bytes found in sector 7 tail).".into(),
            );
        }
        Ok((sector[..SSA_LEN].to_vec(), "master_bin_32m"))
    } else {
        Err(format!(
            "Unsupported file size ({len} bytes). Expected 714-byte SSA .bin or 32 MB master BIN."
        ))
    }
}

fn inspect_ssa_json(ssa: &[u8], source_kind: &str) -> Value {
    let sha256 = security::hash(ssa);
    let ssa_base64 = STANDARD.encode(ssa);

    if ssa.len() != SSA_LEN {
        return json!({
            "status": "INVALID",
            "status_label": "[INVALID]",
            "reason": format!("Expected {SSA_LEN} bytes"),
            "vin": Value::Null,
            "immo_code": Value::Null,
            "info_code": Value::Null,
            "seed_records": 0,
            "filled_keys": 0,
            "ready_for_processing": false,
            "source_kind": source_kind,
            "sha256": sha256,
            "ssa_base64": ssa_base64,
        });
    }

    let all_ff = ssa.iter().all(|&b| b == 0xff);
    let all_00 = ssa.iter().all(|&b| b == 0x00);
    if all_ff || all_00 {
        return json!({
            "status": "INIT_AUTH",
            "status_label": "[INIT_AUTH]",
            "reason": "Cleared / uninitialized SSA region",
            "vin": Value::Null,
            "immo_code": Value::Null,
            "info_code": Value::Null,
            "seed_records": 0,
            "filled_keys": 0,
            "ready_for_processing": false,
            "source_kind": source_kind,
            "sha256": sha256,
            "ssa_base64": ssa_base64,
        });
    }

    let vin = security::vin(ssa).ok().map(str::to_string);
    let immo_slice = &ssa[0x26..0x2a];
    let info_slice = &ssa[0x2a..0x2e];
    let codes_erased = ssa[0x26..0x2e].iter().all(|&b| b == 0xff);
    let codes_all_zero = ssa[0x26..0x2e].iter().all(|&b| b == 0x00);
    let codes_printable = ssa[0x26..0x2e].iter().all(|&b| (32..=126).contains(&b));
    let decode_code_slice = |slice: &[u8]| -> Option<String> {
        let trimmed: Vec<u8> = slice
            .iter()
            .copied()
            .filter(|&b| b != 0x00 && b != 0xff)
            .collect();
        if trimmed.is_empty() || !trimmed.iter().all(|&b| (32..=126).contains(&b)) {
            return None;
        }
        let s = String::from_utf8(trimmed).ok()?.trim().to_string();
        if s.is_empty() { None } else { Some(s) }
    };
    let immo_code = decode_code_slice(immo_slice);
    let info_code = decode_code_slice(info_slice);

    let mut seed_records = 0usize;
    let mut filled_keys = 0usize;
    let mut invalid_records = false;
    for p in (0x132..=SSA_LEN - 8).step_by(8) {
        if ssa[p..p + 8].iter().all(|&x| x == 0xff) {
            continue;
        }
        let w0 = u16::from_be_bytes([ssa[p], ssa[p + 1]]);
        let w1 = u16::from_be_bytes([ssa[p + 2], ssa[p + 3]]);
        let w2 = u16::from_be_bytes([ssa[p + 4], ssa[p + 5]]);
        let key = u16::from_be_bytes([ssa[p + 6], ssa[p + 7]]);
        if w0 == 0xffff || (w1 >> 8) != 3 || w2 == 0xffff {
            invalid_records = true;
            break;
        }
        seed_records += 1;
        if key != 0xffff {
            filled_keys += 1;
        }
    }

    let (status, status_label, ready_for_processing, reason) = match security::validate_input(ssa) {
        Ok(n) => (
            "PRE_AUTH",
            "[PRE-AUTH]",
            true,
            format!("Valid pre-auth request with {n} unfilled seed records"),
        ),
        Err(_)
            if vin.is_some()
                && ssa[0] == 0xb1
                && codes_printable
                && !invalid_records
                && seed_records > 0
                && filled_keys == seed_records =>
        {
            (
                "POST_AUTH",
                "[POST-AUTH]",
                false,
                format!("Authorized card data ({filled_keys}/{seed_records} keys populated; card state only)"),
            )
        }
        Err(_) if vin.is_some() && ssa[0] == 0xb1 && !codes_erased && !codes_all_zero => (
            "POST_AUTH",
            "[POST-AUTH]",
            false,
            format!(
                "Populated security code on card ({filled_keys}/{seed_records} seed records; legacy/partial record layout — card state only)"
            ),
        ),
        Err(e) if codes_erased && vin.is_none() && seed_records == 0 => {
            ("INIT_AUTH", "[INIT-AUTH]", false, e)
        }
        Err(e) => ("INVALID", "[INVALID]", false, e),
    };

    json!({
        "status": status,
        "status_label": status_label,
        "reason": reason,
        "vin": vin,
        "immo_code": immo_code,
        "info_code": info_code,
        "seed_records": seed_records,
        "filled_keys": filled_keys,
        "ready_for_processing": ready_for_processing,
        "source_kind": source_kind,
        "offset_order": "big-endian (ROM-verified)",
        "sha256": sha256,
        "ssa_base64": ssa_base64,
    })
}

fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
        fs::create_dir_all(parent).map_err(|e| format!("Cannot create output folder: {e}"))?;
    }
    let tmp = path.with_extension("tmp");
    {
        let mut f = File::create(&tmp).map_err(|e| format!("Cannot create temporary file: {e}"))?;
        f.write_all(bytes)
            .map_err(|e| format!("Cannot write temporary file: {e}"))?;
        f.sync_all()
            .map_err(|e| format!("Cannot sync temporary file: {e}"))?;
    }
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(format!("Cannot finalize file atomically: {e}"));
    }
    if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
        let dir = File::open(parent)
            .map_err(|e| format!("Cannot open parent folder for fsync: {e}"))?;
        dir.sync_all()
            .map_err(|e| format!("Cannot sync parent folder: {e}"))?;
    }
    Ok(())
}

fn hex_encode(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write;
        let _ = write!(&mut s, "{b:02x}");
    }
    s
}

fn hex_decode(s: &str) -> Result<Vec<u8>, String> {
    let clean = s.trim();
    if clean.len() % 2 != 0 {
        return Err("Odd-length hex string".into());
    }
    let mut out = Vec::with_capacity(clean.len() / 2);
    let bytes = clean.as_bytes();
    for i in (0..bytes.len()).step_by(2) {
        let hi = (bytes[i] as char)
            .to_digit(16)
            .ok_or("Invalid hex digit")?;
        let lo = (bytes[i + 1] as char)
            .to_digit(16)
            .ok_or("Invalid hex digit")?;
        out.push(((hi << 4) | lo) as u8);
    }
    Ok(out)
}

fn emit_line(v: &Value) -> Result<(), String> {
    let mut out = io::stdout().lock();
    writeln!(out, "{v}").map_err(|e| format!("stdout write failed: {e}"))?;
    out.flush().map_err(|e| format!("stdout flush failed: {e}"))
}

fn read_event(lines: &mut io::Lines<BufReader<io::StdinLock<'_>>>) -> Result<Value, String> {
    let line = lines
        .next()
        .ok_or("Host closed Keyspan session")?
        .map_err(|e| format!("stdin read failed: {e}"))?;
    serde_json::from_str(&line).map_err(|e| format!("Invalid host event JSON: {e}"))
}

/// Interactive stdio bridge for thin OS Keyspan USA-19HS USB bulk transports
/// (macOS `IOUSBHost`, Android `UsbDeviceConnection`, etc.).
fn run_keyspan_stdio() -> Result<(), String> {
    let stdin = io::stdin();
    let mut lines = BufReader::new(stdin.lock()).lines();

    let start_event = read_event(&mut lines)?;
    let output_path = start_event
        .get("output_path")
        .and_then(Value::as_str)
        .map(str::to_string);
    let hold_download_mode = start_event
        .get("hold_download_mode")
        .and_then(Value::as_bool)
        .unwrap_or(false);

    let init_ctrl = keyspan_usa90::encode_control(PortConfig::tech2_default(true))
        .map_err(|e| format!("Keyspan control encode failed: {e:?}"))?;
    emit_line(&json!({
        "action": "ctrl_out",
        "hex": hex_encode(&init_ctrl),
        "read_status": true,
    }))?;
    let ctrl_reply = read_event(&mut lines)?;
    if ctrl_reply.get("event").and_then(Value::as_str) == Some("cancel") {
        return Err("Cancelled before opening Keyspan".into());
    }
    let port_status = ctrl_reply
        .get("status_hex")
        .and_then(Value::as_str)
        .and_then(|h| hex_decode(h).ok())
        .and_then(|b| PortStatus::decode(&b).ok());

    let started = Instant::now();
    let limits = Limits {
        enter_timeout_ms: 1_800,
        reply_timeout_ms: 3_500,
        total_timeout_ms: 45_000,
        max_receive_calls: 4_096,
    };

    let mut session = None;
    for attempt in 1..=ENTER_MAX_ATTEMPTS {
        let mut s = ReadOnlySession::new(BENCH_TECH2_MARKERS, limits)
            .map_err(|e| format!("Session init failed: {e:?}"))?;
        let now_ms = started.elapsed().as_millis() as u64;
        let cmd = s
            .begin(now_ms)
            .map_err(|e| format!("begin failed: {e:?}"))?;
        emit_line(&json!({
            "action": "tx",
            "hex": hex_encode(cmd.bytes()),
            "stage": "enter_download",
            "attempt": attempt,
            "max_attempts": ENTER_MAX_ATTEMPTS,
        }))?;

        let attempt_deadline = Instant::now() + Duration::from_millis(1_500);
        let mut entered = false;
        while Instant::now() < attempt_deadline {
            emit_line(&json!({"action": "rx", "timeout_ms": 200}))?;
            let ev = read_event(&mut lines)?;
            match ev.get("event").and_then(Value::as_str) {
                Some("cancel") => {
                    s.cancel();
                    let _ = send_keyspan_close(&mut lines);
                    return Err("Cancelled by user".into());
                }
                Some("rx") => {
                    let raw = hex_decode(ev.get("hex").and_then(Value::as_str).unwrap_or(""))?;
                    let uart = keyspan_usa90::decode_rx_packet(&raw);
                    if !uart.is_empty() {
                        let t = started.elapsed().as_millis() as u64;
                        if s.receive(&uart, t).is_ok() && s.state() == State::Ready {
                            entered = true;
                            break;
                        }
                    }
                }
                Some("rx_timeout") => {}
                Some("error") => {
                    let msg = ev
                        .get("error")
                        .and_then(Value::as_str)
                        .unwrap_or("USB transfer error");
                    let _ = send_keyspan_close(&mut lines);
                    return Err(msg.to_string());
                }
                _ => {}
            }
        }
        if entered {
            session = Some(s);
            break;
        }
    }

    let mut session = match session {
        Some(s) => s,
        None => {
            let _ = send_keyspan_close(&mut lines);
            return Err("Tech 2 did not acknowledge download mode over Keyspan USA-19HS. Ensure the Tech 2 is powered on and connected via RS-232.".into());
        }
    };

    let mut chunk_index = 1usize;
    let first_cmd = session
        .read_ssa(started.elapsed().as_millis() as u64)
        .map_err(|e| format!("read_ssa failed: {e:?}"))?;
    emit_line(&json!({
        "action": "tx",
        "hex": hex_encode(first_cmd.bytes()),
        "stage": "read_ssa",
        "chunk": chunk_index,
        "total_chunks": 18,
    }))?;

    while session.state() == State::AwaitChunk {
        emit_line(&json!({"action": "rx", "timeout_ms": 250}))?;
        let ev = read_event(&mut lines)?;
        match ev.get("event").and_then(Value::as_str) {
            Some("cancel") => {
                session.cancel();
                let _ = send_keyspan_close(&mut lines);
                return Err("Cancelled by user".into());
            }
            Some("rx") => {
                let raw = hex_decode(ev.get("hex").and_then(Value::as_str).unwrap_or(""))?;
                let uart = keyspan_usa90::decode_rx_packet(&raw);
                let t = started.elapsed().as_millis() as u64;
                if !uart.is_empty() {
                    if let Some(next_cmd) = session
                        .receive(&uart, t)
                        .map_err(|e| format!("SSA chunk {chunk_index} failed: {e:?}"))?
                    {
                        chunk_index += 1;
                        emit_line(&json!({
                            "action": "tx",
                            "hex": hex_encode(next_cmd.bytes()),
                            "stage": "read_ssa",
                            "chunk": chunk_index,
                            "total_chunks": 18,
                        }))?;
                    }
                } else {
                    session
                        .tick(t)
                        .map_err(|e| format!("SSA chunk {chunk_index} timed out: {e:?}"))?;
                }
            }
            Some("rx_timeout") => {
                let t = started.elapsed().as_millis() as u64;
                session
                    .tick(t)
                    .map_err(|e| format!("SSA chunk {chunk_index} timed out: {e:?}"))?;
            }
            Some("error") => {
                let msg = ev
                    .get("error")
                    .and_then(Value::as_str)
                    .unwrap_or("USB read error");
                let _ = send_keyspan_close(&mut lines);
                return Err(msg.to_string());
            }
            _ => {}
        }
    }

    let snapshot = session
        .snapshot()
        .ok_or("Read finished without a complete 714-byte SSA snapshot")?;
    let ssa = snapshot.bytes().to_vec();

    if !hold_download_mode {
        // Explicit warm exit (8B 56 01 1E -> ACK 8B 56 00 1F, ROM JMP $009018)
        let exit_cmd = session
            .stop(started.elapsed().as_millis() as u64)
            .map_err(|e| format!("stop() failed: {e:?}"))?;
        emit_line(&json!({
            "action": "tx",
            "hex": hex_encode(exit_cmd.bytes()),
            "stage": "exit_download",
        }))?;
        while session.state() == State::AwaitExit {
            emit_line(&json!({"action": "rx", "timeout_ms": 250}))?;
            let ev = read_event(&mut lines)?;
            match ev.get("event").and_then(Value::as_str) {
                Some("rx") => {
                    let raw = hex_decode(ev.get("hex").and_then(Value::as_str).unwrap_or(""))?;
                    let uart = keyspan_usa90::decode_rx_packet(&raw);
                    let t = started.elapsed().as_millis() as u64;
                    if !uart.is_empty() {
                        session
                            .receive(&uart, t)
                            .map_err(|e| format!("Exit ACK failed: {e:?}"))?;
                    } else {
                        session
                            .tick(t)
                            .map_err(|e| format!("Exit ACK timed out: {e:?}"))?;
                    }
                }
                Some("rx_timeout") => {
                    let t = started.elapsed().as_millis() as u64;
                    session
                        .tick(t)
                        .map_err(|e| format!("Exit ACK timed out: {e:?}"))?;
                }
                Some("cancel") => {
                    session.cancel();
                    break;
                }
                _ => break,
            }
        }
    }

    let _ = send_keyspan_close(&mut lines);

    if let Some(ref p) = output_path {
        write_atomic(Path::new(p), &ssa)?;
    }

    let mut result = inspect_ssa_json(&ssa, "keyspan_usa19hs");
    if let Some(obj) = result.as_object_mut() {
        obj.insert("elapsed_ms".into(), json!(started.elapsed().as_millis() as u64));
        obj.insert("holding_download_mode".into(), json!(hold_download_mode));
        obj.insert(
            "cleanup_confirmed".into(),
            json!(session.cleanup() == ProtocolCleanup::Confirmed),
        );
        obj.insert("transport".into(), json!("keyspan_usa19hs_iousbhost"));
        if let Some(st) = port_status {
            obj.insert(
                "modem_lines".into(),
                json!({
                    "cts": st.cts_asserted(),
                    "dsr": st.dsr_asserted(),
                    "port_state": format!("0x{:02X}", st.port_state),
                }),
            );
        }
    }
    emit_line(&json!({"action": "done", "ok": true, "result": result}))
}

/// Explicit warm exit from Download Mode (`8B 56 01 1E` -> ACK `8B 56 00 1F`, ROM `$009018`)
/// over Keyspan USA-19HS without sending a cold hardware fault (`0x00`).
fn run_keyspan_exit_stdio() -> Result<(), String> {
    let stdin = io::stdin();
    let mut lines = BufReader::new(stdin.lock()).lines();
    let _start = read_event(&mut lines)?;

    let init_ctrl = keyspan_usa90::encode_control(PortConfig::tech2_default(true))
        .map_err(|e| format!("Keyspan control encode failed: {e:?}"))?;
    emit_line(&json!({
        "action": "ctrl_out",
        "hex": hex_encode(&init_ctrl),
        "read_status": true,
    }))?;
    let ctrl_reply = read_event(&mut lines)?;
    if ctrl_reply.get("event").and_then(Value::as_str) == Some("cancel") {
        return Err("Cancelled".into());
    }

    let started = Instant::now();
    // Send warm exit 8B 56 01 1E directly; expects 4-byte ACK 8B 56 00 1F
    emit_line(&json!({
        "action": "tx",
        "hex": "8b56011e",
        "stage": "exit_download",
    }))?;
    let mut rx_buf = Vec::new();
    let deadline = Instant::now() + Duration::from_millis(3_500);
    let mut ack_ok = false;
    while Instant::now() < deadline {
        emit_line(&json!({"action": "rx", "timeout_ms": 250}))?;
        let ev = read_event(&mut lines)?;
        match ev.get("event").and_then(Value::as_str) {
            Some("rx") => {
                let raw = hex_decode(ev.get("hex").and_then(Value::as_str).unwrap_or(""))?;
                let uart = keyspan_usa90::decode_rx_packet(&raw);
                rx_buf.extend_from_slice(&uart);
                if rx_buf.windows(4).any(|w| w == opensaab_tech2_companion::EXIT_ACK) {
                    ack_ok = true;
                    break;
                }
            }
            Some("cancel") => break,
            _ => {}
        }
    }
    let _ = send_keyspan_close(&mut lines);
    emit_line(&json!({
        "action": "done",
        "ok": true,
        "result": {
            "exit_mode": "warm_restart_0x01",
            "command_hex": "8b56011e",
            "ack_confirmed": ack_ok,
            "elapsed_ms": started.elapsed().as_millis() as u64,
        }
    }))
}

fn send_keyspan_close(lines: &mut io::Lines<BufReader<io::StdinLock<'_>>>) -> Result<(), String> {
    if let Ok(close_ctrl) = keyspan_usa90::encode_control(PortConfig::tech2_close()) {
        emit_line(&json!({
            "action": "ctrl_out",
            "hex": hex_encode(&close_ctrl),
            "read_status": false,
        }))?;
        let _ = read_event(lines);
    }
    Ok(())
}

#[cfg(unix)]
fn read_posix_serial(
    port: &str,
    output_path: Option<&str>,
    hold_download_mode: bool,
) -> Result<Value, String> {
    use std::ffi::CString;
    use std::os::unix::io::RawFd;
    use std::thread;

    #[cfg(target_os = "macos")]
    const IOSSIOSPEED: libc::c_ulong = 0x8004_5402;
    #[cfg(target_os = "macos")]
    const IOSSDATALAT: libc::c_ulong = 0x8004_5400;

    struct PortGuard(RawFd);
    impl Drop for PortGuard {
        fn drop(&mut self) {
            if self.0 >= 0 {
                unsafe {
                    libc::close(self.0);
                }
            }
        }
    }

    let c_port = CString::new(port).map_err(|_| "Invalid serial port path")?;
    let fd = unsafe { libc::open(c_port.as_ptr(), libc::O_RDWR | libc::O_NOCTTY | libc::O_NONBLOCK) };
    if fd < 0 {
        return Err(format!(
            "Cannot open serial port {port}: {}",
            io::Error::last_os_error()
        ));
    }
    let _guard = PortGuard(fd);

    unsafe {
        let mut tio: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd, &mut tio) != 0 {
            return Err(format!("tcgetattr failed: {}", io::Error::last_os_error()));
        }
        libc::cfmakeraw(&mut tio);
        tio.c_cflag = (tio.c_cflag & !(libc::PARENB | libc::CSTOPB | libc::CSIZE | libc::CRTSCTS))
            | libc::CS8
            | libc::CREAD
            | libc::CLOCAL;
        tio.c_cflag &= !libc::HUPCL;
        tio.c_cc[libc::VMIN] = 0;
        tio.c_cc[libc::VTIME] = 0;
        libc::cfsetispeed(&mut tio, libc::B19200);
        libc::cfsetospeed(&mut tio, libc::B19200);
        if libc::tcsetattr(fd, libc::TCSANOW, &tio) != 0 {
            return Err(format!("tcsetattr failed: {}", io::Error::last_os_error()));
        }
        #[cfg(target_os = "macos")]
        {
            let speed: libc::speed_t = SERIAL_BAUD as libc::speed_t;
            let _ = libc::ioctl(fd, IOSSIOSPEED, &speed);
            let latency_us: libc::c_ulong = 1000;
            let _ = libc::ioctl(fd, IOSSDATALAT, &latency_us);
        }
        libc::tcflush(fd, libc::TCIOFLUSH);
    }

    let mut mstat: libc::c_int = 0;
    let modem_ok = unsafe { libc::ioctl(fd, libc::TIOCMGET as _, &mut mstat) == 0 };
    let cts = modem_ok && (mstat & libc::TIOCM_CTS) != 0;
    let dsr = modem_ok && (mstat & libc::TIOCM_DSR) != 0;

    fn write_all_fd(fd: RawFd, data: &[u8]) -> Result<(), String> {
        let mut off = 0;
        let deadline = Instant::now() + Duration::from_secs(2);
        while off < data.len() {
            let n = unsafe {
                libc::write(
                    fd,
                    data[off..].as_ptr() as *const libc::c_void,
                    data.len() - off,
                )
            };
            if n > 0 {
                off += n as usize;
            } else if n < 0 {
                let err = io::Error::last_os_error();
                if err.raw_os_error() == Some(libc::EAGAIN) && Instant::now() < deadline {
                    thread::sleep(Duration::from_millis(5));
                    continue;
                }
                return Err(format!("Serial write failed: {err}"));
            }
        }
        unsafe {
            libc::tcdrain(fd);
        }
        Ok(())
    }

    fn read_available(fd: RawFd, timeout_ms: u64) -> Result<Vec<u8>, String> {
        let mut pfd = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        let pr = unsafe { libc::poll(&mut pfd, 1, timeout_ms as libc::c_int) };
        if pr < 0 {
            return Err(format!("Serial poll failed: {}", io::Error::last_os_error()));
        }
        if pr == 0 {
            return Ok(Vec::new());
        }
        let mut buf = [0u8; 256];
        let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
        if n > 0 {
            Ok(buf[..n as usize].to_vec())
        } else {
            Ok(Vec::new())
        }
    }

    let started = Instant::now();
    let limits = Limits {
        enter_timeout_ms: 2_000,
        reply_timeout_ms: 4_000,
        total_timeout_ms: 45_000,
        max_receive_calls: 4_096,
    };

    let mut session = None;
    for _attempt in 1..=ENTER_MAX_ATTEMPTS {
        unsafe {
            libc::tcflush(fd, libc::TCIFLUSH);
        }
        let mut s = ReadOnlySession::new(BENCH_TECH2_MARKERS, limits)
            .map_err(|e| format!("Session init failed: {e:?}"))?;
        let cmd = s
            .begin(started.elapsed().as_millis() as u64)
            .map_err(|e| format!("begin failed: {e:?}"))?;
        write_all_fd(fd, cmd.bytes())?;
        let deadline = Instant::now() + Duration::from_millis(1_500);
        let mut entered = false;
        while Instant::now() < deadline {
            let chunk = read_available(fd, 150)?;
            if !chunk.is_empty() {
                let t = started.elapsed().as_millis() as u64;
                if s.receive(&chunk, t).is_ok() && s.state() == State::Ready {
                    entered = true;
                    break;
                }
            }
        }
        if entered {
            session = Some(s);
            break;
        }
    }

    let mut session = session.ok_or_else(|| {
        format!(
            "Tech 2 did not acknowledge download mode on {port} (CTS={cts}, DSR={dsr}). Verify cable chipset and Tech 2 power."
        )
    })?;

    let first_cmd = session
        .read_ssa(started.elapsed().as_millis() as u64)
        .map_err(|e| format!("read_ssa failed: {e:?}"))?;
    write_all_fd(fd, first_cmd.bytes())?;
    while session.state() == State::AwaitChunk {
        let chunk = read_available(fd, 200)?;
        let t = started.elapsed().as_millis() as u64;
        if !chunk.is_empty() {
            if let Some(next_cmd) = session
                .receive(&chunk, t)
                .map_err(|e| format!("SSA chunk receive failed: {e:?}"))?
            {
                write_all_fd(fd, next_cmd.bytes())?;
            }
        } else {
            session
                .tick(t)
                .map_err(|e| format!("SSA chunk timed out: {e:?}"))?;
        }
    }

    let snapshot = session
        .snapshot()
        .ok_or("Read finished without a complete 714-byte SSA snapshot")?;
    let ssa = snapshot.bytes().to_vec();

    if !hold_download_mode {
        let exit_cmd = session
            .stop(started.elapsed().as_millis() as u64)
            .map_err(|e| format!("stop() failed: {e:?}"))?;
        write_all_fd(fd, exit_cmd.bytes())?;
        while session.state() == State::AwaitExit {
            let chunk = read_available(fd, 200)?;
            let t = started.elapsed().as_millis() as u64;
            if !chunk.is_empty() {
                session
                    .receive(&chunk, t)
                    .map_err(|e| format!("Exit ACK failed: {e:?}"))?;
            } else {
                session
                    .tick(t)
                    .map_err(|e| format!("Exit ACK timed out: {e:?}"))?;
            }
        }
    }

    if let Some(p) = output_path {
        write_atomic(Path::new(p), &ssa)?;
    }

    let mut result = inspect_ssa_json(&ssa, "posix_serial");
    if let Some(obj) = result.as_object_mut() {
        obj.insert("elapsed_ms".into(), json!(started.elapsed().as_millis() as u64));
        obj.insert("holding_download_mode".into(), json!(hold_download_mode));
        obj.insert(
            "cleanup_confirmed".into(),
            json!(session.cleanup() == ProtocolCleanup::Confirmed),
        );
        obj.insert("transport".into(), json!("posix_serial"));
        obj.insert("port".into(), json!(port));
        obj.insert("modem_lines".into(), json!({"cts": cts, "dsr": dsr}));
    }
    Ok(result)
}

#[cfg(unix)]
fn exit_posix_serial(port: &str) -> Result<Value, String> {
    use std::ffi::CString;
    use std::os::unix::io::RawFd;
    use std::thread;

    #[cfg(target_os = "macos")]
    const IOSSIOSPEED: libc::c_ulong = 0x8004_5402;
    #[cfg(target_os = "macos")]
    const IOSSDATALAT: libc::c_ulong = 0x8004_5400;

    struct PortGuard(RawFd);
    impl Drop for PortGuard {
        fn drop(&mut self) {
            if self.0 >= 0 {
                unsafe {
                    libc::close(self.0);
                }
            }
        }
    }

    let c_port = CString::new(port).map_err(|_| "Invalid serial port path")?;
    let fd = unsafe { libc::open(c_port.as_ptr(), libc::O_RDWR | libc::O_NOCTTY | libc::O_NONBLOCK) };
    if fd < 0 {
        return Err(format!("Cannot open serial port {port}: {}", io::Error::last_os_error()));
    }
    let _guard = PortGuard(fd);
    unsafe {
        let mut tio: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd, &mut tio) != 0 {
            return Err(format!("tcgetattr failed: {}", io::Error::last_os_error()));
        }
        libc::cfmakeraw(&mut tio);
        tio.c_cflag = (tio.c_cflag & !(libc::PARENB | libc::CSTOPB | libc::CSIZE | libc::CRTSCTS))
            | libc::CS8
            | libc::CREAD
            | libc::CLOCAL;
        tio.c_cflag &= !libc::HUPCL;
        tio.c_cc[libc::VMIN] = 0;
        tio.c_cc[libc::VTIME] = 0;
        libc::cfsetispeed(&mut tio, libc::B19200);
        libc::cfsetospeed(&mut tio, libc::B19200);
        if libc::tcsetattr(fd, libc::TCSANOW, &tio) != 0 {
            return Err(format!("tcsetattr failed: {}", io::Error::last_os_error()));
        }
        #[cfg(target_os = "macos")]
        {
            let speed: libc::speed_t = SERIAL_BAUD as libc::speed_t;
            let _ = libc::ioctl(fd, IOSSIOSPEED, &speed);
            let latency_us: libc::c_ulong = 1000;
            let _ = libc::ioctl(fd, IOSSDATALAT, &latency_us);
        }
        libc::tcflush(fd, libc::TCIOFLUSH);
    }

    let started = Instant::now();
    let cmd = [0x8bu8, 0x56, 0x01, 0x1e];
    let mut off = 0;
    while off < cmd.len() {
        let n = unsafe { libc::write(fd, cmd[off..].as_ptr() as *const libc::c_void, cmd.len() - off) };
        if n > 0 {
            off += n as usize;
        } else {
            thread::sleep(Duration::from_millis(5));
        }
    }
    unsafe {
        libc::tcdrain(fd);
    }

    let mut rx_buf = Vec::new();
    let deadline = Instant::now() + Duration::from_millis(3_500);
    let mut ack_ok = false;
    while Instant::now() < deadline {
        let mut pfd = libc::pollfd { fd, events: libc::POLLIN, revents: 0 };
        let pr = unsafe { libc::poll(&mut pfd, 1, 200) };
        if pr > 0 {
            let mut buf = [0u8; 64];
            let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n > 0 {
                rx_buf.extend_from_slice(&buf[..n as usize]);
                if rx_buf.windows(4).any(|w| w == opensaab_tech2_companion::EXIT_ACK) {
                    ack_ok = true;
                    break;
                }
            }
        }
    }

    Ok(json!({
        "exit_mode": "warm_restart_0x01",
        "command_hex": "8b56011e",
        "ack_confirmed": ack_ok,
        "elapsed_ms": started.elapsed().as_millis() as u64,
        "port": port,
    }))
}

trait ByteLink {
    fn write_cmd(&mut self, bytes: &[u8], stage: &str, step: Option<(usize, usize)>) -> Result<(), String>;
    fn read_some(&mut self, timeout_ms: u64) -> Result<Vec<u8>, String>;
    fn drain_rx(&mut self);
}

fn append_wire_log(log: &mut Option<File>, started: Instant, dir: &str, bytes: &[u8]) {
    if let Some(f) = log.as_mut() {
        let _ = writeln!(f, "{}ms {} {}", started.elapsed().as_millis(), dir, hex_encode(bytes));
        let _ = f.flush();
    }
}

fn phase_stage_label(
    session: &VerifiedWriteSession,
    poll_count: &mut usize,
) -> (&'static str, Option<(usize, usize)>) {
    match session.phase() {
        WritePhase::AwaitEnter => ("enter_download", Some((session.enter_attempts() as usize, 6))),
        WritePhase::PreRead => ("backup_read", Some((session.current_chunk_index(), 18))),
        WritePhase::TailProbe => ("tail_probe", Some((session.tail_probe_index() + 1, 4))),
        WritePhase::EraseSettle => ("erase_sector", None),
        WritePhase::ErasePoll => {
            *poll_count += 1;
            ("poll_erase", Some((*poll_count, 0)))
        }
        WritePhase::PostEraseDrain | WritePhase::AwaitPrepareWriteAck => ("prepare_write", Some((1, 2))),
        WritePhase::AwaitPrepareChecksum => ("prepare_write", Some((2, 2))),
        WritePhase::WriteChunk(i) => ("write_ssa", Some((i as usize + 1, 18))),
        WritePhase::VerifyRead => ("verify_readback", Some((session.current_chunk_index(), 18))),
        WritePhase::AwaitExit => ("exit_download", None),
        _ => ("write_ssa", None),
    }
}

fn execute_verified_ssa_write<L: ByteLink>(
    link: &mut L,
    target_ssa: &[u8],
    expected_pre_ssa: Option<&[u8]>,
    expected_target_ssa: Option<&[u8]>,
    restore_backup: bool,
    backup_path: Option<&str>,
    wire_log_path: Option<&str>,
    transport_name: &str,
) -> Result<Value, String> {
    let backup_path = backup_path
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or("Durable backup_path is required before physical Tech 2 erase/write.")?;
    let journal_path = Path::new(backup_path).with_extension("journal.json");

    if target_ssa.len() != SSA_LEN {
        return Err(format!("Expected {SSA_LEN}-byte SSA, got {}", target_ssa.len()));
    }
    let target_arr: [u8; SSA_LEN] = target_ssa
        .try_into()
        .map_err(|_| format!("Expected {SSA_LEN}-byte SSA"))?;
    let all_ff = write_session::is_all_ff(&target_arr);
    if !all_ff {
        if target_arr[0] != 0xb1 {
            return Err("Refusing to write SSA without valid 0xB1 header or all-0xFF Init block.".into());
        }
        let _vin = security::vin(&target_arr)?;
    }

    let mode = if restore_backup {
        let pre_opt = match expected_pre_ssa {
            Some(p) => Some(
                p.try_into()
                    .map_err(|_| format!("Expected {SSA_LEN}-byte expected_pre_ssa"))?,
            ),
            None => None,
        };
        let tgt_opt = match expected_target_ssa {
            Some(t) => Some(
                t.try_into()
                    .map_err(|_| format!("Expected {SSA_LEN}-byte expected_target_ssa"))?,
            ),
            None => None,
        };
        WriteMode::RestoreBackup {
            backup: target_arr,
            expected_pre_erase: pre_opt,
            expected_target: tgt_opt,
        }
    } else if let Some(pre) = expected_pre_ssa {
        let pre_arr: [u8; SSA_LEN] = pre
            .try_into()
            .map_err(|_| format!("Expected {SSA_LEN}-byte expected_pre_ssa"))?;
        security::validate_reply_allowing_post_auth(&pre_arr, &target_arr)?;
        WriteMode::AutoSecurityAccess {
            expected_pre_auth: pre_arr,
            target_post_auth: target_arr,
        }
    } else if all_ff {
        WriteMode::InitBlank
    } else {
        WriteMode::InjectBinary {
            target: target_arr,
            skip_if_identical: true,
        }
    };

    let mut session = VerifiedWriteSession::new(mode, BENCH_TECH2_MARKERS, WriteLimits::default())
        .map_err(|e| format!("Cannot initialize VerifiedWriteSession: {e:?}"))?;

    let env_wire = env::var("OPENSAAB_TECH2_WIRE_LOG").ok();
    let wire_path = wire_log_path.or(env_wire.as_deref());
    let mut wire_log = wire_path.and_then(|p| File::create(p).ok());

    let started = Instant::now();
    let now_ms = || started.elapsed().as_millis() as u64;

    link.drain_rx();
    let enter_cmd = session
        .begin(now_ms())
        .map_err(|e| format!("Begin write session failed: {e:?}"))?;
    append_wire_log(&mut wire_log, started, "TX", &enter_cmd);
    link.write_cmd(&enter_cmd, "enter_download", Some((1, 6)))?;

    let mut pre_write_sha256 = String::new();
    let mut in_session_restored = false;
    let mut original_post_erase_error: Option<String> = None;
    let mut poll_count = 0usize;

    let try_warm_exit = |session: &mut VerifiedWriteSession, link: &mut L, wire_log: &mut Option<File>| {
        if let Ok(exit_cmd) = session.stop(started.elapsed().as_millis() as u64) {
            append_wire_log(wire_log, started, "TX", &exit_cmd);
            let _ = link.write_cmd(&exit_cmd, "exit_download", None);
            let _ = link.read_some(600);
        }
    };

    loop {
        match session.phase() {
            WritePhase::Closed => break,
            WritePhase::Cancelled => {
                try_warm_exit(&mut session, link, &mut wire_log);
                return Err("Cancelled by user before erase.".into());
            }
            WritePhase::Failed(err) => {
                try_warm_exit(&mut session, link, &mut wire_log);
                return Err(format!("Physical write failed: {err:?}"));
            }
            WritePhase::AwaitHostBackup => {
                if !restore_backup {
                    let snap = *session
                        .pre_write_snapshot()
                        .ok_or("Missing pre-write snapshot before erase")?;
                    pre_write_sha256 = security::hash(&snap);
                    // Atomically fsync backup (file + parent dir) AND verify readback BEFORE writing journal and arming erase.
                    if let Err(e) = write_atomic(Path::new(backup_path), &snap) {
                        try_warm_exit(&mut session, link, &mut wire_log);
                        return Err(e);
                    }
                    let reread = match fs::read(backup_path) {
                        Ok(bytes) => bytes,
                        Err(e) => {
                            try_warm_exit(&mut session, link, &mut wire_log);
                            return Err(format!("Backup readback check failed: {e}"));
                        }
                    };
                    if reread.as_slice() != snap.as_slice() {
                        try_warm_exit(&mut session, link, &mut wire_log);
                        return Err("Backup verification readback mismatch; erase aborted.".into());
                    }
                    let journal_json = json!({
                        "schema": 1,
                        "phase": "erase_armed",
                        "backup_path": backup_path,
                        "pre_erase_sha256": pre_write_sha256,
                        "target_sha256": security::hash(&target_arr),
                    });
                    if let Err(e) = write_atomic(
                        &journal_path,
                        serde_json::to_string_pretty(&journal_json)
                            .unwrap_or_default()
                            .as_bytes(),
                    ) {
                        try_warm_exit(&mut session, link, &mut wire_log);
                        return Err(e);
                    }
                }
                let erase_cmd = session
                    .confirm_backup_and_erase(now_ms())
                    .map_err(|e| format!("Erase arm failed: {e:?}"))?;
                append_wire_log(&mut wire_log, started, "TX", &erase_cmd);
                link.write_cmd(&erase_cmd, "erase_sector", None)?;
                continue;
            }
            WritePhase::VerifiedReady | WritePhase::SkippedIdentical => {
                let exit_cmd = session
                    .stop(now_ms())
                    .map_err(|e| format!("Warm exit failed: {e:?}"))?;
                append_wire_log(&mut wire_log, started, "TX", &exit_cmd);
                link.write_cmd(&exit_cmd, "exit_download", None)?;
                continue;
            }
            WritePhase::RecoverableInSession(err) => {
                if !in_session_restored {
                    in_session_restored = true;
                    original_post_erase_error = Some(format!("{err:?}"));
                    if let Ok(restore_cmd) = session.begin_in_session_restore(now_ms()) {
                        append_wire_log(&mut wire_log, started, "TX", &restore_cmd);
                        link.write_cmd(&restore_cmd, "restore_backup", None)?;
                        continue;
                    }
                }
                try_warm_exit(&mut session, link, &mut wire_log);
                return Err(format!(
                    "Post-erase write failure ({err:?}); in-session restore did not complete. Recovery journal retained at {}.",
                    journal_path.display()
                ));
            }
            _ => {}
        }

        let rx = match link.read_some(60) {
            Ok(bytes) => bytes,
            Err(e) if e == "Cancelled by user" => {
                if session.outcome().erase_sent || session.cancel().is_err() {
                    // Once erase has been sent, never abort transport before verified readback + warm exit.
                    Vec::new()
                } else {
                    try_warm_exit(&mut session, link, &mut wire_log);
                    return Err("Cancelled by user before erase.".into());
                }
            }
            Err(e) => {
                session.transport_lost();
                return Err(e);
            }
        };
        if !rx.is_empty() {
            append_wire_log(&mut wire_log, started, "RX", &rx);
        }
        let step_res = if rx.is_empty() {
            session.tick(now_ms())
        } else {
            session.receive(&rx, now_ms())
        };
        match step_res {
            Ok(WriteStep::None) => {}
            Ok(WriteStep::Send(cmd)) => {
                let (stage, step) = phase_stage_label(&session, &mut poll_count);
                append_wire_log(&mut wire_log, started, "TX", &cmd);
                link.write_cmd(&cmd, stage, step)?;
            }
            Err(err) => {
                if !matches!(session.phase(), WritePhase::RecoverableInSession(_)) {
                    try_warm_exit(&mut session, link, &mut wire_log);
                    return Err(format!("Physical Tech 2 write error: {err:?}"));
                }
            }
        }
    }

    let outcome = session.outcome();
    if outcome.exit_confirmed && (outcome.readback_exact_match || outcome.skipped_identical) {
        let _ = fs::remove_file(&journal_path);
    }
    if in_session_restored {
        return Err(format!(
            "Write failed ({}) but backup was restored and verified 714/714 (exit_confirmed={}).",
            original_post_erase_error.unwrap_or_else(|| "post_erase_error".into()),
            outcome.exit_confirmed
        ));
    }
    let verified = session
        .verified_snapshot()
        .or_else(|| session.pre_write_snapshot())
        .ok_or("No verified snapshot available after write")?;
    let mut result = inspect_ssa_json(verified, transport_name);
    if let Some(obj) = result.as_object_mut() {
        obj.insert("write_verified".into(), json!(outcome.readback_exact_match));
        obj.insert("readback_exact_match".into(), json!(outcome.readback_exact_match));
        obj.insert("skipped_identical".into(), json!(outcome.skipped_identical));
        obj.insert("sector_tail_blank".into(), json!(outcome.sector_tail_blank));
        obj.insert("erase_confirmed".into(), json!(outcome.erase_confirmed));
        obj.insert("prepare_checksum_u16".into(), json!(outcome.prepare_checksum_u16));
        obj.insert("write_chunks_acked".into(), json!(outcome.write_chunks_acked));
        obj.insert("garbled_erase_replies".into(), json!(outcome.garbled_erase_replies));
        obj.insert("unsolicited_erase_bytes_drained".into(), json!(outcome.unsolicited_erase_bytes_drained));
        obj.insert("cancel_deferred".into(), json!(outcome.cancel_deferred));
        obj.insert("pre_write_backup_sha256".into(), json!(pre_write_sha256));
        obj.insert("backup_path".into(), json!(backup_path));
        obj.insert("cleanup_confirmed".into(), json!(outcome.exit_confirmed));
        obj.insert("holding_download_mode".into(), json!(false));
        obj.insert("elapsed_ms".into(), json!(started.elapsed().as_millis() as u64));
        obj.insert("transport".into(), json!(transport_name));
    }
    Ok(result)
}

struct KeyspanStdioLink<'a, 'b> {
    lines: &'a mut io::Lines<BufReader<io::StdinLock<'b>>>,
}

impl<'a, 'b> ByteLink for KeyspanStdioLink<'a, 'b> {
    fn write_cmd(&mut self, bytes: &[u8], stage: &str, step: Option<(usize, usize)>) -> Result<(), String> {
        let mut msg = json!({
            "action": "tx",
            "hex": hex_encode(bytes),
            "stage": stage,
        });
        if let (Some((cur, tot)), Some(obj)) = (step, msg.as_object_mut()) {
            obj.insert("chunk".into(), json!(cur));
            obj.insert("total_chunks".into(), json!(tot));
        }
        emit_line(&msg)
    }

    fn read_some(&mut self, timeout_ms: u64) -> Result<Vec<u8>, String> {
        emit_line(&json!({"action": "rx", "timeout_ms": timeout_ms}))?;
        let ev = read_event(self.lines)?;
        match ev.get("event").and_then(Value::as_str) {
            Some("cancel") => Err("Cancelled by user".into()),
            Some("rx") => {
                let raw = hex_decode(ev.get("hex").and_then(Value::as_str).unwrap_or(""))?;
                Ok(keyspan_usa90::decode_rx_packet(&raw))
            }
            Some("rx_timeout") => Ok(Vec::new()),
            Some("error") => Err(ev
                .get("error")
                .and_then(Value::as_str)
                .unwrap_or("USB read error")
                .to_string()),
            _ => Ok(Vec::new()),
        }
    }

    fn drain_rx(&mut self) {
        let _ = self.read_some(30);
    }
}

fn run_keyspan_write_stdio() -> Result<(), String> {
    let stdin = io::stdin();
    let mut lines = BufReader::new(stdin.lock()).lines();

    let start_event = read_event(&mut lines)?;
    let ssa_b64 = start_event
        .get("ssa_base64")
        .and_then(Value::as_str)
        .ok_or("Missing ssa_base64")?
        .to_string();
    let backup_path = start_event
        .get("backup_path")
        .and_then(Value::as_str)
        .map(str::to_string);
    let wire_log_path = start_event
        .get("wire_log_path")
        .and_then(Value::as_str)
        .map(str::to_string);
    let expected_pre_ssa = match start_event.get("expected_pre_base64").and_then(Value::as_str) {
        Some(b64) if !b64.trim().is_empty() => Some(
            STANDARD
                .decode(b64.trim())
                .map_err(|_| "Invalid base64 expected_pre_base64")?,
        ),
        _ => None,
    };
    let expected_target_ssa = match start_event.get("expected_target_base64").and_then(Value::as_str) {
        Some(b64) if !b64.trim().is_empty() => Some(
            STANDARD
                .decode(b64.trim())
                .map_err(|_| "Invalid base64 expected_target_base64")?,
        ),
        _ => None,
    };
    let restore_backup = start_event
        .get("restore_backup")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let target_ssa = STANDARD
        .decode(ssa_b64.trim())
        .map_err(|_| "Invalid base64 ssa_base64")?;

    let init_ctrl = keyspan_usa90::encode_control(PortConfig::tech2_default(true))
        .map_err(|e| format!("Keyspan control encode failed: {e:?}"))?;
    emit_line(&json!({
        "action": "ctrl_out",
        "hex": hex_encode(&init_ctrl),
        "read_status": true,
    }))?;
    let ctrl_reply = read_event(&mut lines)?;
    if ctrl_reply.get("event").and_then(Value::as_str) == Some("cancel") {
        return Err("Cancelled before opening Keyspan".into());
    }

    let write_res = {
        let mut link = KeyspanStdioLink { lines: &mut lines };
        execute_verified_ssa_write(
            &mut link,
            &target_ssa,
            expected_pre_ssa.as_deref(),
            expected_target_ssa.as_deref(),
            restore_backup,
            backup_path.as_deref(),
            wire_log_path.as_deref(),
            "keyspan_usa19hs_iousbhost",
        )
    };
    let _ = send_keyspan_close(&mut lines);
    let result = write_res?;
    emit_line(&json!({"action": "done", "ok": true, "result": result}))
}

#[cfg(unix)]
fn write_posix_serial(
    port: &str,
    ssa_b64: &str,
    expected_pre_b64: Option<&str>,
    expected_target_b64: Option<&str>,
    restore_backup: bool,
    backup_path: Option<&str>,
    wire_log_path: Option<&str>,
) -> Result<Value, String> {
    use std::ffi::CString;
    use std::os::unix::io::RawFd;
    use std::thread;

    #[cfg(target_os = "macos")]
    const IOSSIOSPEED: libc::c_ulong = 0x8004_5402;
    #[cfg(target_os = "macos")]
    const IOSSDATALAT: libc::c_ulong = 0x8004_5400;

    struct PosixLink(RawFd);
    impl Drop for PosixLink {
        fn drop(&mut self) {
            if self.0 >= 0 {
                unsafe {
                    libc::close(self.0);
                }
            }
        }
    }
    impl ByteLink for PosixLink {
        fn write_cmd(&mut self, bytes: &[u8], _stage: &str, _step: Option<(usize, usize)>) -> Result<(), String> {
            let mut off = 0;
            let deadline = Instant::now() + Duration::from_secs(2);
            while off < bytes.len() {
                let n = unsafe {
                    libc::write(
                        self.0,
                        bytes[off..].as_ptr() as *const libc::c_void,
                        bytes.len() - off,
                    )
                };
                if n > 0 {
                    off += n as usize;
                } else if n < 0 {
                    let err = io::Error::last_os_error();
                    if err.raw_os_error() == Some(libc::EAGAIN) && Instant::now() < deadline {
                        thread::sleep(Duration::from_millis(5));
                        continue;
                    }
                    return Err(format!("Serial write failed: {err}"));
                }
            }
            unsafe {
                libc::tcdrain(self.0);
            }
            Ok(())
        }
        fn read_some(&mut self, timeout_ms: u64) -> Result<Vec<u8>, String> {
            let mut pfd = libc::pollfd {
                fd: self.0,
                events: libc::POLLIN,
                revents: 0,
            };
            let pr = unsafe { libc::poll(&mut pfd, 1, timeout_ms as libc::c_int) };
            if pr < 0 {
                return Err(format!("Serial poll failed: {}", io::Error::last_os_error()));
            }
            if pr == 0 {
                return Ok(Vec::new());
            }
            let mut buf = [0u8; 256];
            let n = unsafe { libc::read(self.0, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n > 0 {
                Ok(buf[..n as usize].to_vec())
            } else {
                Ok(Vec::new())
            }
        }
        fn drain_rx(&mut self) {
            unsafe {
                libc::tcflush(self.0, libc::TCIFLUSH);
            }
        }
    }

    let target_ssa = STANDARD
        .decode(ssa_b64.trim())
        .map_err(|_| "Invalid base64 ssa_base64")?;
    let expected_pre_ssa = match expected_pre_b64 {
        Some(b64) if !b64.trim().is_empty() => Some(
            STANDARD
                .decode(b64.trim())
                .map_err(|_| "Invalid base64 expected_pre_base64")?,
        ),
        _ => None,
    };
    let expected_target_ssa = match expected_target_b64 {
        Some(b64) if !b64.trim().is_empty() => Some(
            STANDARD
                .decode(b64.trim())
                .map_err(|_| "Invalid base64 expected_target_base64")?,
        ),
        _ => None,
    };

    let c_port = CString::new(port).map_err(|_| "Invalid serial port path")?;
    let fd = unsafe { libc::open(c_port.as_ptr(), libc::O_RDWR | libc::O_NOCTTY | libc::O_NONBLOCK) };
    if fd < 0 {
        return Err(format!("Cannot open serial port {port}: {}", io::Error::last_os_error()));
    }
    let mut link = PosixLink(fd);
    unsafe {
        let mut tio: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd, &mut tio) != 0 {
            return Err(format!("tcgetattr failed: {}", io::Error::last_os_error()));
        }
        libc::cfmakeraw(&mut tio);
        tio.c_cflag = (tio.c_cflag & !(libc::PARENB | libc::CSTOPB | libc::CSIZE | libc::CRTSCTS))
            | libc::CS8
            | libc::CREAD
            | libc::CLOCAL;
        tio.c_cflag &= !libc::HUPCL;
        tio.c_cc[libc::VMIN] = 0;
        tio.c_cc[libc::VTIME] = 0;
        libc::cfsetispeed(&mut tio, libc::B19200);
        libc::cfsetospeed(&mut tio, libc::B19200);
        if libc::tcsetattr(fd, libc::TCSANOW, &tio) != 0 {
            return Err(format!("tcsetattr failed: {}", io::Error::last_os_error()));
        }
        #[cfg(target_os = "macos")]
        {
            let speed: libc::speed_t = SERIAL_BAUD as libc::speed_t;
            let _ = libc::ioctl(fd, IOSSIOSPEED, &speed);
            let latency_us: libc::c_ulong = 1000;
            let _ = libc::ioctl(fd, IOSSDATALAT, &latency_us);
        }
        libc::tcflush(fd, libc::TCIOFLUSH);
    }

    execute_verified_ssa_write(
        &mut link,
        &target_ssa,
        expected_pre_ssa.as_deref(),
        expected_target_ssa.as_deref(),
        restore_backup,
        backup_path,
        wire_log_path,
        "posix_serial",
    )
}
