use super::*;
use std::fs;
fn temp() -> std::path::PathBuf {
    let d = std::env::temp_dir().join(f::unique());
    fs::create_dir_all(&d).unwrap();
    d
}
#[test]
fn sent_report_restores_as_sent_with_its_bound_receipt() {
    let d = temp();
    let prepared = dispatch(&json!({"schema":1,"root":d,"op":"support","action":"support_collect","description":"Synthetic sent-report restoration test","host":{"platform":"ios","arch":"arm64","version":"0.1.1","build":"8"}})).unwrap();
    let stored = dispatch(&json!({"schema":1,"root":d,"op":"support","action":"support_receipt","saved_id":prepared["id"],"reviewed_text":prepared["text"],"status":201,"body":"{\"stored\":true,\"report_id\":\"OS-000000000000000000000000\"}"})).unwrap();
    assert_eq!(stored["stored"], true);
    let restored = dispatch(&json!({"schema":1,"root":d,"op":"support_resume"})).unwrap();
    assert_eq!(restored["id"], prepared["id"]);
    assert_eq!(restored["text"], prepared["text"]);
    assert_eq!(restored["stored"], true);
    assert_eq!(restored["report_id"], "OS-000000000000000000000000");
    // A changed file cannot inherit the old receipt, even under the same local name.
    let path = d.join("support-reports").join(format!("{}.json", prepared["id"].as_str().unwrap()));
    let mut changed: Value = serde_json::from_str(prepared["text"].as_str().unwrap()).unwrap();
    changed["description"] = json!("Changed local review");
    fs::write(&path, changed.to_string()).unwrap();
    let changed_resume = dispatch(&json!({"schema":1,"root":d,"op":"support_resume"})).unwrap();
    assert_eq!(changed_resume["stored"], false);
    assert!(changed_resume["report_id"].is_null());
    // Preparing another incident never associates it with a different sent report.
    let fresh = dispatch(&json!({"schema":1,"root":d,"op":"support","action":"support_collect","description":"New synthetic incident","host":{"platform":"ios","arch":"arm64"}})).unwrap();
    let failed = dispatch(&json!({"schema":1,"root":d,"op":"support","action":"support_receipt","saved_id":fresh["id"],"reviewed_text":fresh["text"],"status":500})).unwrap();
    assert_eq!(failed["stored"], false);
    let unsent = dispatch(&json!({"schema":1,"root":d,"op":"support_resume"})).unwrap();
    assert_eq!(unsent["id"], fresh["id"]);
    assert_eq!(unsent["stored"], false);
    fs::remove_dir_all(d).unwrap();
}
fn pre() -> Vec<u8> {
    let mut b = vec![255; SIZE];
    b[20..37].copy_from_slice(b"YS3FF49Y541000000");
    b
}
#[test]
fn android_state_equivalence() {
    assert_eq!(classify(&[]), "[N/A]");
    assert_eq!(classify(&[255; SIZE]), "[INIT_AUTH]");
    let mut b = pre();
    assert_eq!(classify(&b), "[PRE-AUTH]");
    b[0x26..0x2e].fill(b'1');
    assert_eq!(classify(&b), "[POST-AUTH]");
    b[0x26..0x2e].fill(0);
    assert_eq!(classify(&b), "[INVALID]");
    b[20] = b'I';
    assert_eq!(classify(&b), "[INVALID]");
}
#[test]
fn reset_modifies_exactly_714_bytes_preserves_backup_and_invalidates_receipt() {
    let d = temp();
    let mut b = vec![42; CARD_SIZE];
    b[..4].copy_from_slice(b"T2  ");
    b[OFFSET..OFFSET + SIZE].copy_from_slice(&pre());
    f::atomic(&d.join("firmware/card.bin"), &b).unwrap();
    f::write_json(
        &d.join("security-status.json"),
        &json!({"stage":"imported"}),
    )
    .unwrap();
    let r = reset(&d).unwrap();
    assert_eq!(r["status"]["auth_status"], "[INIT_AUTH]");
    assert_eq!(r["status"]["vehicle_access_verified"], false);
    let after = f::read(&d.join("firmware/card.bin"), CARD_SIZE).unwrap();
    assert_eq!(after[..OFFSET], b[..OFFSET]);
    assert_eq!(after[OFFSET + SIZE..], b[OFFSET + SIZE..]);
    assert_eq!(&after[OFFSET..OFFSET + SIZE], &[255; SIZE]);
    assert!(!d.join("security-status.json").exists());
    let dir = fs::read_dir(d.join("security-resets"))
        .unwrap()
        .next()
        .unwrap()
        .unwrap()
        .path();
    assert_eq!(f::read(&dir.join("card.bin"), CARD_SIZE).unwrap(), b);
    fs::remove_dir_all(d).unwrap();
}
#[test]
fn freshness_requires_matching_receipt_and_never_changes_timestamp() {
    let d = temp();
    let mut b = vec![0; CARD_SIZE];
    let mut s = pre();
    s[0x26..0x2e].fill(b'1');
    b[OFFSET..OFFSET + SIZE].copy_from_slice(&s);
    f::atomic(&d.join("firmware/card.bin"), &b).unwrap();
    let now = time::OffsetDateTime::now_utc();
    for (seconds, expected) in [(0, "Fresh"), (10800, "Stale"), (-600, "Age unknown")] {
        let stamp = (now - time::Duration::seconds(seconds))
            .format(&time::format_description::well_known::Rfc3339)
            .unwrap();
        let receipt = json!({"schema":1,"stage":"imported","processed_utc":stamp,"imported_utc":stamp,"ssa_hash":hash(&s),"vehicle_hash":hash(b"YS3FF49Y541000000")});
        f::write_json(&d.join("security-status.json"), &receipt).unwrap();
        assert_eq!(status(&d)["freshness"], expected);
        assert_eq!(
            f::read_json(&d.join("security-status.json")).unwrap(),
            receipt
        );
    }
    s[40] = b'2';
    b[OFFSET..OFFSET + SIZE].copy_from_slice(&s);
    f::atomic(&d.join("firmware/card.bin"), &b).unwrap();
    assert_eq!(status(&d)["freshness"], "Age unknown");
    fs::remove_dir_all(d).unwrap();
}
#[test]
fn android_or_desktop_updates_are_never_offered_to_ios() {
    let req = json!({"installed_build":1,"catalog":{"schema":1,"releases":[{"package":"com.opensaab.tech2","abi":"arm64-v8a","version_code":999}]}});
    assert_eq!(update_selection(&req)["available"], false);
    let good = json!({"installed_build":1,"catalog":{"schema":1,"releases":[{"platform":"ios","package":"com.opensaab.t2.ios.preview","abi":"arm64","version_code":2,"version":"0.1.1","url":"https://github.com/djfremen/OpenSAAB-iOS/releases/tag/ios-v0.1.1"}]}});
    assert_eq!(update_selection(&good)["available"], true);
    let mut evil = good;
    evil["catalog"]["releases"][0]["url"] = json!("https://evil.example/app");
    assert_eq!(update_selection(&evil)["available"], false);
}
#[test]
fn ios_reports_preserve_platform_and_privacy() {
    let d = temp();
    let r = crate::support_reports::collect(
        &d,
        "VIN YS3FF49Y541000000. Failed on first start.",
        &json!({"platform":"ios","arch":"arm64","version":"0.1.1","os_version":"27.0"}),
    )
    .unwrap();
    assert_eq!(r["platform"], "ios");
    assert_eq!(r["app"], "com.opensaab.t2.ios.preview");
    assert!(!r.to_string().contains("YS3FF49Y541000000"));
    fs::remove_dir_all(d).unwrap();
}

#[test]
fn health_policy_matches_android_and_static_screen_is_not_failure() {
    let mut v = json!({"now_ms":60000,"foreground":true,"running":true,"ui_ms":60000,"heartbeat_ms":59000,"seen_heartbeat":true,"input_ms":null});
    assert!(health_reason(&v)["reason"].is_null());
    v["heartbeat_ms"] = json!(30000);
    assert_eq!(health_reason(&v)["reason"], "emulator_heartbeat_missing");
    v["foreground"] = json!(false);
    assert!(health_reason(&v)["reason"].is_null());
    v["foreground"] = json!(true);
    v["heartbeat_ms"] = json!(60000);
    v["input_ms"] = json!(30000);
    assert_eq!(
        health_reason(&v)["reason"],
        "input_without_display_response"
    );
    v["input_ms"] = Value::Null;
    v["ui_ms"] = json!(40000);
    assert_eq!(health_reason(&v)["reason"], "ui_unresponsive");
    v["alerted"] = json!(true);
    assert!(health_reason(&v)["reason"].is_null());
}

#[test]
fn update_policy_handles_idle_windows_cache_snooze_and_clock_reversal() {
    let mut v = json!({"now_ms":1000000000u64,"foreground":true,"automatic":true,"last_attempt_ms":999999000u64,"cache_ms":999000000u64,"snooze_ms":1001000000u64});
    assert_eq!(update_policy(&v)["should_check"], false);
    assert_eq!(update_policy(&v)["use_cache"], false);
    v["manual"] = json!(true);
    assert_eq!(update_policy(&v)["should_check"], true);
    assert_eq!(update_policy(&v)["use_cache"], true);
    v["running"] = json!(true);
    assert_eq!(update_policy(&v)["should_check"], false);
    assert_eq!(update_policy(&v)["allow_offer"], false);
    v["running"] = json!(false);
    v["manual"] = json!(false);
    v["now_ms"] = json!(998000000);
    assert_eq!(update_policy(&v)["should_check"], true);
    assert_eq!(update_policy(&v)["use_cache"], false);
}

#[test]
fn embedded_contract_preserves_reference_keys_and_labels() {
    let pointer = opensaab_interface_contract();
    assert!(!pointer.is_null());
    let raw = unsafe { std::ffi::CStr::from_ptr(pointer) }
        .to_str()
        .unwrap();
    let value: Value = serde_json::from_str(raw).unwrap();
    assert_eq!(value["schema_version"], 1);
    assert_eq!(value["labels"]["offline"], "Run without an adapter");
    assert_eq!(value["key_encoders"]["ENTER"], 16);
    assert_eq!(raw, include_str!("../../ui/interface-contract.json"));
    unsafe { drop(std::ffi::CString::from_raw(pointer)) };
}
