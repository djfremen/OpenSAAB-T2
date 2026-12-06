// SPDX-License-Identifier: MPL-2.0
//! In-process product boundary for iOS; no adapter transport or subprocess.
use crate::{
    firmware_store as f,
    security::{hash, CARD_SIZE, OFFSET, SIZE},
};
use serde_json::{json, Value};
use std::{
    ffi::{c_char, CStr, CString},
    panic::{catch_unwind, AssertUnwindSafe},
    path::Path,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Mutex,
    },
};
pub static GATE: Mutex<()> = Mutex::new(());
pub static LIVE: AtomicUsize = AtomicUsize::new(0);
fn idle() -> Result<(), String> {
    if LIVE.load(Ordering::SeqCst) != 0 || crate::connection_startup::active() {
        Err("Stop the active connection or emulation before changing saved files".into())
    } else {
        Ok(())
    }
}
pub fn classify(b: &[u8]) -> &'static str {
    if b.len() < SIZE {
        return "[N/A]";
    }
    let all = |start, n, v| b[start..start + n].iter().all(|c| *c == v);
    let seed = u16::from_be_bytes([b[0x30], b[0x31]]);
    if all(0x14, 17, 255) && all(0x26, 8, 255) && (seed == 65535 || seed == 0) {
        return "[INIT_AUTH]";
    }
    let v = &b[0x14..0x25];
    let chars: Vec<_> = v.iter().filter(|c| **c != 0 && **c != 255).collect();
    if !chars.is_empty()
        && chars
            .iter()
            .all(|c| c.is_ascii_digit() || c.is_ascii_uppercase() && !b"IOQ".contains(c))
    {
        if all(0x26, 8, 255) {
            return "[PRE-AUTH]";
        }
        if !all(0x26, 8, 0) {
            return "[POST-AUTH]";
        }
    }
    "[INVALID]"
}
pub fn status(root: &Path) -> Value {
    let card = f::read(&root.join("firmware/card.bin"), CARD_SIZE).ok();
    let b = card.as_ref().and_then(|c| c.get(OFFSET..OFFSET + SIZE));
    let label = b.map(classify).unwrap_or("[N/A]");
    let r = f::read_json(&root.join("security-status.json")).unwrap_or(json!({}));
    let matched = b.is_some_and(|b| {
        r["schema"] == 1
            && r["stage"] == "imported"
            && r["ssa_hash"] == hash(b)
            && crate::security::vin(b)
                .ok()
                .is_some_and(|v| r["vehicle_hash"] == hash(v.as_bytes()))
            && r["processed_utc"].as_str().is_some()
    });
    let age = if matched {
        r["imported_utc"]
            .as_str()
            .and_then(|s| {
                time::OffsetDateTime::parse(s, &time::format_description::well_known::Rfc3339).ok()
            })
            .map(|t| time::OffsetDateTime::now_utc().unix_timestamp() - t.unix_timestamp())
            .filter(|n| *n >= 0)
    } else {
        None
    };
    json!({"auth_status":label,"freshness":age.map(|s|if s<10800{"Fresh"}else{"Stale"}).unwrap_or("Age unknown"),"status_utc":if age.is_some(){r["imported_utc"].clone()}else{Value::Null},"observed_utc":f::utc(),"vehicle_access_verified":false,"description":match label{"[INIT_AUTH]"=>"Security data cleared. Collect fresh data from the vehicle.","[PRE-AUTH]"=>"Vehicle data collected. Security response has not been written.","[POST-AUTH]"=>"Processed security data is present. Continue in the firmware.","[INVALID]"=>"Security data does not match a recognized state.",_=>"No readable security data yet."},"details":"Fresh means imported less than 3 hours ago; Stale means 3 hours or older. Imported data age is advisory, not an ECU authorization expiry. Offline card data does not establish a vehicle connection or grant.","processing_available":false,"processing_limit":"Fresh security collection and vehicle authorization are unavailable in this preview. Reading a VIN or importing a PRE-AUTH card alone cannot enable a service request."})
}
pub fn reset(root: &Path) -> Result<Value, String> {
    idle()?;
    f::require_space(root)?;
    let p = root.join("firmware/card.bin");
    let before = f::read(&p, CARD_SIZE)?;
    f::validate_card(&before)?;
    let backup = root.join("security-resets").join(f::unique());
    f::atomic(&backup.join("card.bin"), &before)?;
    if f::read(&backup.join("card.bin"), CARD_SIZE)? != before {
        return Err("Security backup verification failed".into());
    }
    let mut after = before.clone();
    after[OFFSET..OFFSET + SIZE].fill(255);
    f::atomic(&p, &after)?;
    let readback = f::read(&p, CARD_SIZE)?;
    if readback != after
        || readback[..OFFSET] != before[..OFFSET]
        || readback[OFFSET + SIZE..] != before[OFFSET + SIZE..]
    {
        return Err("Reset verification failed; preserved backup available".into());
    }
    let _ = std::fs::remove_file(root.join("security-status.json"));
    let receipt = json!({"status":"security_data_cleared","cleared_utc":f::utc(),"offset":OFFSET,"bytes":SIZE,"fill":255,"vehicle_command_sent":false});
    f::write_json(&backup.join("result.json"), &receipt)?;
    f::write_json(&root.join("security-reset.json"), &receipt)?;
    Ok(
        json!({"message":"Saved security data cleared and verified. No vehicle command sent. Collect fresh data with a supported platform before processing; do not clear after importing a response.","status":status(root)}),
    )
}
pub fn update_selection(v: &Value) -> Value {
    // Strict iOS-only schema extension: never select an Android APK or desktop build.
    let mut best = json!({"available":false,"message":"No matching iOS release is published in this catalog. Your app and files are unchanged."});
    if v["catalog"]["schema"] != 1 {
        return best;
    }
    let installed = v["installed_build"].as_u64().unwrap_or(u64::MAX);
    for e in v["catalog"]["releases"].as_array().into_iter().flatten() {
        let code = e["version_code"].as_u64().unwrap_or(0);
        let version = e["version"].as_str().unwrap_or("");
        let url = e["url"].as_str().unwrap_or("");
        if e["platform"] != "ios"
            || e["abi"] != "arm64"
            || e["package"] != "com.opensaab.t2.ios.preview"
            || code <= installed
            || code <= best["version_code"].as_u64().unwrap_or(0)
        {
            continue;
        }
        if version.is_empty()
            || version.len() > 64
            || !version
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b".-".contains(&b))
        {
            continue;
        }
        let expected =
            format!("https://github.com/djfremen/OpenSAAB-iOS/releases/tag/ios-v{version}");
        if url != expected {
            continue;
        }
        best = json!({"available":true,"version_code":code,"version":version,"url":url});
    }
    best
}
pub fn update_policy(v: &Value) -> Value {
    let now = v["now_ms"].as_u64().unwrap_or(0);
    let manual = v["manual"] == true;
    let recent = v["last_attempt_ms"]
        .as_u64()
        .is_some_and(|t| now >= t && now - t < 86400000);
    let cache = v["cache_ms"]
        .as_u64()
        .is_some_and(|t| now >= t && now - t < 7 * 86400000);
    let snoozed = v["snooze_ms"].as_u64().is_some_and(|t| t > now);
    let idle = v["foreground"] == true && v["running"] != true && v["busy"] != true;
    json!({"should_check":idle && (manual || v["automatic"]==true && !recent),"use_cache":idle && cache && (manual || !snoozed),"allow_offer":idle && (manual || !snoozed)})
}
pub fn health_reason(v: &Value) -> Value {
    let now = v["now_ms"].as_u64().unwrap_or(0);
    let age = |k: &str| now.saturating_sub(v[k].as_u64().unwrap_or(now));
    let reason = if v["foreground"] != true || v["running"] != true || v["alerted"] == true {
        None
    } else if age("ui_ms") >= 20000 {
        Some("ui_unresponsive")
    } else if age("heartbeat_ms")
        >= if v["seen_heartbeat"] == true {
            30000
        } else {
            180000
        }
    {
        Some("emulator_heartbeat_missing")
    } else if v["input_ms"].as_u64().is_some() && age("input_ms") >= 30000 {
        Some("input_without_display_response")
    } else {
        None
    };
    json!({"reason":reason})
}
pub fn dispatch(v: &Value) -> Result<Value, String> {
    if v["schema"] != 1 {
        return Err("Unsupported native product schema".into());
    }
    let root = Path::new(v["root"].as_str().ok_or("Missing private app directory")?);
    match v["op"].as_str().unwrap_or("") {
        "navigation" => crate::menu_navigation::dispatch(v),
        "state" => Ok(json!({"firmware":f::state(root)?,"security":status(root)})),
        "install" => {
            idle()?;
            f::install(
                root,
                Path::new(v["input"].as_str().ok_or("Missing import")?),
                v["component"].as_str().unwrap_or("card.bin"),
                v["selection"].as_str(),
                v["cancel"].as_str().map(Path::new),
            )
        }
        "activate" => {
            idle()?;
            f::activate(
                root,
                v["id"].as_str().ok_or("Missing image selection")?,
                v["cancel"].as_str().map(Path::new),
            )
        }
        "security_status" => Ok(status(root)),
        "security_reset" => reset(root),
        "reports" => {
            let mut req = v.clone();
            req["op"] = v["action"].clone();
            crate::dtc_reports::dispatch(&req)
        }
        "support_resume" => {
            let dir = root.join("support-reports");
            let mut files = std::fs::read_dir(&dir)
                .into_iter()
                .flatten()
                .flatten()
                .filter(|e| {
                    e.file_name()
                        .to_str()
                        .is_some_and(|s| s.starts_with("desktop_support_") && s.ends_with(".json"))
                })
                .collect::<Vec<_>>();
            files.sort_by_key(|e| e.metadata().and_then(|m| m.modified()).ok());
            if let Some(file) = files.last() {
                let data = f::read(&file.path(), 65536)?;
                let parsed: Value =
                    serde_json::from_slice(&data).map_err(|_| "Saved report is not readable")?;
                if parsed["app"] != "com.opensaab.t2.ios.preview" {
                    return Ok(json!({}));
                }
                let id = file
                    .file_name()
                    .to_string_lossy()
                    .trim_end_matches(".json")
                    .to_owned();
                let receipt = crate::support_reports::saved_receipt(root, &id, &data);
                Ok(
                    json!({"id":id,"text":String::from_utf8(data).map_err(|_|"Saved report encoding is invalid")?,
                    "stored":receipt["report_id"].is_string(),"report_id":receipt["report_id"]}),
                )
            } else {
                Ok(json!({}))
            }
        }
        "support" => {
            let mut req = v.clone();
            req["op"] = v["action"].clone();
            crate::support_reports::dispatch(&req)
        }
        "update_selection" => Ok(update_selection(v)),
        "update_policy" => Ok(update_policy(v)),
        "health_reason" => Ok(health_reason(v)),
        "record_event" => {
            let kind = v["kind"]
                .as_str()
                .filter(|s| {
                    [
                        "unexpected_emulator_exit",
                        "emulator_heartbeat_missing",
                        "input_without_display_response",
                        "ui_unresponsive",
                        "session_interrupted",
                        "normal_stop",
                        "background",
                        "foreground",
                    ]
                    .contains(s)
                })
                .ok_or("Unknown lifecycle event")?;
            let dir = root.join("health-events");
            f::write_json(
                &dir.join(format!("{}.json", f::unique())),
                &json!({"kind":kind,"utc":f::utc()}),
            )?;
            let mut files = std::fs::read_dir(&dir)
                .into_iter()
                .flatten()
                .flatten()
                .collect::<Vec<_>>();
            files.sort_by_key(|e| e.file_name());
            for entry in files.iter().take(files.len().saturating_sub(32)) {
                let _ = std::fs::remove_file(entry.path());
            }
            if [
                "unexpected_emulator_exit",
                "emulator_heartbeat_missing",
                "input_without_display_response",
                "ui_unresponsive",
                "session_interrupted",
            ]
            .contains(&kind)
            {
                f::write_json(
                    &root.join("last-app-error.json"),
                    &json!({"kind":"session_error","utc":f::utc(),"failure_stage":kind,"message":"Emulator session requires review; see selected session outcome. No vehicle connected."}),
                )?;
            }
            Ok(json!({"recorded":true}))
        }
        _ => Err("Unsupported native product action".into()),
    }
}
#[no_mangle]
pub unsafe extern "C" fn opensaab_product_json(input: *const c_char) -> *mut c_char {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value, String> {
        if input.is_null() {
            return Err("Missing native request".into());
        }
        let text = CStr::from_ptr(input)
            .to_str()
            .map_err(|_| "Invalid native request")?;
        if text.len() > 131072 {
            return Err("Native request exceeds limits".into());
        }
        let v: Value = serde_json::from_str(text).map_err(|_| "Invalid native JSON")?;
        if ["health_reason", "update_selection", "update_policy"]
            .contains(&v["op"].as_str().unwrap_or(""))
        {
            return dispatch(&v);
        }
        let _guard = GATE
            .lock()
            .map_err(|_| "Native product state unavailable")?;
        dispatch(&v)
    }));
    let body = match result {
        Ok(Ok(v)) => json!({"ok":true,"value":v}),
        Ok(Err(e)) => json!({"ok":false,"error":e}),
        Err(_) => json!({"ok":false,"error":"Native product operation failed safely"}),
    };
    CString::new(body.to_string())
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}
#[cfg(test)]
mod tests;

/// The same build-pinned UI contract as the bundled resource; survives missing
/// resources in relocated XCTest hosts. Caller releases with opensaab_free_string.
#[no_mangle]
pub extern "C" fn opensaab_interface_contract() -> *mut c_char {
    CString::new(include_str!("../ui/interface-contract.json"))
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

// Thin native ownership boundary around the shared adapter startup workflow.
#[no_mangle]
pub unsafe extern "C" fn opensaab_connection_create(root: *const c_char) -> *mut crate::connection_startup::Session {
    if root.is_null() {return std::ptr::null_mut();}
    let Ok(path)=CStr::from_ptr(root).to_str() else{return std::ptr::null_mut();};
    if path.len()>16384 || !Path::new(path).is_absolute(){return std::ptr::null_mut();}
    Box::into_raw(Box::new(crate::connection_startup::Session::new(path.into())))
}
#[no_mangle]
pub unsafe extern "C" fn opensaab_connection_event(session: *mut crate::connection_startup::Session, input: *const c_char) -> *mut c_char {
    let value=catch_unwind(AssertUnwindSafe(|| -> Result<Value,String> {
        let _guard=GATE.lock().map_err(|_|"Connection state unavailable")?;
        let s=session.as_mut().ok_or("Missing connection handle")?;
        if input.is_null(){return Err("Missing connection event".into());}
        let bytes=CStr::from_ptr(input).to_bytes();
        if bytes.len()>2*1024*1024 {return Err("Connection event exceeds limit".into());}
        let mut event:Value=serde_json::from_slice(bytes).map_err(|_|"Invalid connection event")?;
        if event["op"]=="begin" {event["other_workflow_running"]=json!(LIVE.load(Ordering::SeqCst)!=0);}
        Ok(s.event(&event))
    }));
    let body=match value {Ok(Ok(v))=>v,_=>{if let Some(s)=session.as_mut(){s.event(&json!({"op":"cancel"}))}else{json!({"state":"failed","busy":false,"effect":"cancel_transport","vehicle":null,"message":"Connection workflow failed safely"})}}};
    CString::new(body.to_string()).map(CString::into_raw).unwrap_or(std::ptr::null_mut())
}
#[no_mangle]
pub unsafe extern "C" fn opensaab_connection_destroy(session: *mut crate::connection_startup::Session) {if !session.is_null(){drop(Box::from_raw(session));}}
