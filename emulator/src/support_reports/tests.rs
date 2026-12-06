use super::*;
fn fixture() -> PathBuf {
    let root = std::env::temp_dir().join(format!("support-test-{}", unique()));
    fs::create_dir_all(root.join("runs")).unwrap();
    root
}
fn mac() -> Value {
    json!({"platform":"macos","arch":"arm64","version":"0.2.18","build":"abc1234","os_version":"Version 15.1",
        "ram_total_bytes":17179869184u64,"storage_free_bytes":1u64<<35,"runtime_cpu_count":10,"extra":"dropped"})
}
const VIN: &str = "YS3FD49Y141012345";

#[test]
fn vin_redaction_is_bounded_to_vin_shaped_tokens() {
    assert_eq!(
        redact_vins(&format!("car {VIN} failed")),
        "car [VIN removed] failed"
    );
    assert_eq!(redact_vins(&format!("VIN={VIN}")), "VIN=[VIN removed]");
    for keep in [
        "ABCDEFGHJKLMNPRST",
        "12345678901234567",
        "YS3FD49Y1410123456",
        "ys3fd49y141012345",
        "0x00000100",
    ] {
        assert_eq!(redact_vins(keep), keep);
    }
}

#[test]
fn collects_bounded_session_summary_without_raw_content() {
    let root = fixture();
    let run = root.join("runs/2026-09-24T10-00-00Z-abcd1234");
    fs::create_dir_all(&run).unwrap();
    fs::write(
        run.join("console.log"),
        format!("VIN={VIN}\nUSB_TX 01 02\nCAN_RX data=[1A 90]\nTIMEOUT waiting\nsecret payload\n"),
    )
    .unwrap();
    fs::write(
        run.join("dtc-context.json"),
        json!({"adapter":"Chipsoft Pro","vin":VIN}).to_string(),
    )
    .unwrap();
    fs::write(run.join("report.json"), json!({"status":"incomplete","exit_code":3,"instructions":42,"pc":1,"reason":VIN,"card_image":"/Users/x/card.bin","adapter_failure":{"kind":"single_wire_wake_failed","adapter_error":"Chipsoft opcode=000F status=001D","message":"secret detail"}}).to_string()).unwrap();
    fs::write(
        run.join("session-end.json"),
        json!({"reason":"adapter_stopped","exit_code":3,"elapsed_ms":900,"console":"x"})
            .to_string(),
    )
    .unwrap();
    fs::write(run.join("crash.json"), "{}").unwrap();
    fs::write(
        run.join("host-performance.json"),
        json!({"performance_schema":1,"sample_count":2,"complete":true,
        "samples":[{"elapsed_ms":5000,"cpu_ms":10,"rss_kib":100,"argv":"x"}]})
        .to_string(),
    )
    .unwrap();
    fs::write(root.join("last-app-error.json"), json!({"utc":"2026-09-24T10:00:00Z","kind":"session_error","message":format!("No reply from {VIN}")}).to_string()).unwrap();
    let report = collect(&root, &format!("It froze on {VIN}"), &mac()).unwrap();
    let text = report.to_string();
    assert!(!text.contains(VIN), "{text}");
    assert!(!text.contains("secret detail") && !text.contains("001D"), "adapter text must not leak into reports");
    assert!(
        !text.contains("secret")
            && !text.contains("1A 90")
            && !text.contains("card.bin")
            && !text.contains("extra")
    );
    assert_eq!(report["app"], APP);
    assert_eq!(report["platform"], "macos");
    let s = &report["recent_sessions"][0];
    assert_eq!(s["adapter"], "chipsoft");
    assert_eq!(
        s["emulator_outcome"],
        json!({"status":"incomplete","exit_code":3,"instructions":42,"pc":1,"reason":"single_wire_wake_failed"})
    );
    assert_eq!(
        s["session_end"],
        json!({"reason":"adapter_stopped","exit_code":3,"elapsed_ms":900})
    );
    assert_eq!(s["guest_crash"], true);
    assert_eq!(
        s["native_performance"]["samples"][0],
        json!({"elapsed_ms":5000,"cpu_ms":10,"rss_kib":100})
    );
    let counts = &s["logs"][0]["event_counts"];
    assert_eq!(
        (
            counts["USB_TX"].as_u64(),
            counts["CAN_RX"].as_u64(),
            counts["TIMEOUT"].as_u64()
        ),
        (Some(1), Some(1), Some(1))
    );
    assert_eq!(
        report["last-app-error.json"]["message"],
        "No reply from [VIN removed]"
    );
}

#[test]
fn rejects_unknown_platform_and_bounds_sessions_and_attempts() {
    let root = fixture();
    assert!(collect(&root, "", &json!({"platform":"android","arch":"arm64"})).is_err());
    for i in 0..9 {
        fs::create_dir_all(root.join(format!("runs/r{i}"))).unwrap();
    }
    let dir = root.join("connection-attempts");
    fs::create_dir_all(&dir).unwrap();
    for i in 0..25 {
        let id = format!("00000000-0000-0000-0000-{i:012}");
        fs::write(dir.join(format!("{id}.json")), json!({"attempt_id":id,"adapter":"CHIPSOFT","stage":"VIN_REQUEST","outcome":"FAILED","reason":"VIN_UNAVAILABLE","elapsed_ms":7,"port":"/dev/cu.usbmodem1","stages":[{"stage":"DETECTION","elapsed_ms":0},{"stage":"BOGUS"}]}).to_string()).unwrap();
    }
    fs::write(
        dir.join("bad.json"),
        json!({"attempt_id":"x","stage":"SESSION","outcome":"FAILED"}).to_string(),
    )
    .unwrap();
    let r = collect(&root, &"x".repeat(5000), &mac()).unwrap();
    assert_eq!(r["recent_sessions"].as_array().unwrap().len(), 5);
    let a = r["connection_attempts"].as_array().unwrap();
    assert_eq!(a.len(), 20);
    assert!(!r.to_string().contains("usbmodem"));
    assert_eq!(a[0]["stages"].as_array().unwrap().len(), 1);
    assert_eq!(r["description"].as_str().unwrap().len(), 2000);
    assert!(serde_json::to_vec_pretty(&r).unwrap().len() < MAX_UPLOAD);
}

#[test]
fn save_is_frozen_and_rotates() {
    let root = fixture();
    let r = collect(&root, "hello", &mac()).unwrap();
    let mut last = Value::Null;
    for _ in 0..10 {
        last = save(&root, &r).unwrap();
    }
    let text = fs::read_to_string(last["path"].as_str().unwrap()).unwrap();
    assert_eq!(text, last["text"].as_str().unwrap());
    let n = fs::read_dir(root.join("support-reports")).unwrap().count();
    assert_eq!(n, 8);
}

#[test]
fn receipt_matches_android_upload_rules() {
    let ok = r#"{"report_id":"OS-0123456789abcdef01234567","stored":true}"#;
    assert_eq!(receipt(201, ok, "")["stored"], true);
    assert_eq!(receipt(200, ok, "")["stored"], false);
    assert_eq!(
        receipt(201, r#"{"report_id":"OS-XYZ","stored":true}"#, "")["stored"],
        false
    );
    assert_eq!(
        receipt(
            201,
            r#"{"report_id":"OS-0123456789abcdef01234567","stored":false}"#,
            ""
        )["stored"],
        false
    );
    assert_eq!(receipt(201, &"x".repeat(5000), "")["stored"], false);
    assert_eq!(receipt(429, "", "")["retry"], true);
    assert_eq!(receipt(400, "", "")["retry"], false);
    assert_eq!(receipt(0, "", "offline")["stored"], false);
    let root = fixture();
    let d =
        dispatch(&json!({"schema":1,"op":"support_receipt","root":root,"status":201,"body":ok}))
            .unwrap();
    assert_eq!(d["report_id"], "OS-0123456789abcdef01234567");
    assert_eq!(
        dispatch(&json!({"schema":1,"op":"support_last","root":root})).unwrap()["report_id"],
        "OS-0123456789abcdef01234567"
    );
}

#[test]
fn adapter_names_evidence_and_privacy_survive_collection() {
    let root=fixture();let run=root.join("runs/2026-10-13T01-00-00Z-abcd1234");fs::create_dir_all(&run).unwrap();
    for (name,label) in [("Chipsoft Pro","chipsoft"),("VCX Nano","nano"),("MDI","mdi"),("Mongoose","mongoose"),("unrecognized private serial","unknown"),("offline (no vehicle connected)","offline")] {
        fs::write(run.join("dtc-context.json"),json!({"adapter":name,"vin":VIN}).to_string()).unwrap();
        assert_eq!(session(&run)["adapter"],label);
    }
    fs::write(run.join("report.json"),json!({"status":"guest_failure","reason":"guest reported processor halt or pSOS bootstrap failure","pc":94662,"candi":{"reason":"CPU stop: private secret","pc":42}}).to_string()).unwrap();
    fs::write(run.join("crash.json"),json!({"pc":94662,"recent_pcs":(0..100).collect::<Vec<_>>(),"stack_bytes":[1,2],"screen":VIN,"d_registers":[123],"secret":"hidden"}).to_string()).unwrap();
    fs::write(run.join("connection-evidence.json"),json!({"attempt_id":"00000000-0000-0000-0000-000000000001","session_mode":"read_only","last_operation":"dtc_read","private":"hidden"}).to_string()).unwrap();
    let r=session(&run);let e=&r["diagnostic_evidence"];
    assert_eq!(e["terminal_fault"]["recent_pcs"].as_array().unwrap().len(),32);
    assert_eq!(e["artifacts"]["session-end.json"],"missing");
    assert_eq!(r["emulation_evidence"]["reason"],"guest_bootstrap_failure");
    assert_eq!(r["emulation_evidence"]["candi"]["reason"],"cpu_fault");
    assert!(!r.to_string().contains(VIN)&&!r.to_string().contains("hidden")&&!r.to_string().contains("stack_bytes"));
    fs::write(run.join("crash.json"),"not json").unwrap();assert_eq!(session(&run)["diagnostic_evidence"]["artifacts"]["crash.json"],"invalid");
    let raw=json!({"attempt_id":"00000000-0000-0000-0000-000000000001","adapter":"NANO","stage":"SESSION","outcome":"FAILED"});
    assert_eq!(attempt(&raw).unwrap()["adapter"],"NANO");
    let mut unknown=raw;unknown["adapter"]=json!("secret serial");assert_eq!(attempt(&unknown).unwrap()["adapter"],"UNKNOWN");
}

#[test]
fn triggering_session_is_retained_and_sampling_is_explicit() {
    let root=fixture();let incident=root.join("runs/incident");fs::create_dir_all(&incident).unwrap();
    for i in 0..9 {fs::create_dir_all(root.join(format!("runs/new{i}"))).unwrap();}
    fs::write(root.join("last-app-error.json"),json!({"run_name":"incident"}).to_string()).unwrap();
    assert_eq!(sessions(&root)[0],incident);
    fs::write(incident.join("host-performance.json"),json!({"performance_schema":1,"sample_count":71,"max_frame_age_ms":52000,"samples":[{"elapsed_ms":1},{"elapsed_ms":2}]}).to_string()).unwrap();
    let p=performance(&incident);assert_eq!(p["retained_sample_count"],2);assert_eq!(p["samples_truncated"],true);assert_eq!(p["max_frame_age_ms"],52000);
}

#[test]
fn first_adapter_failure_survives_upload_and_later_operator_stop_without_raw_secrets() {
    let root=fixture();let run=root.join("runs/incident");fs::create_dir(&run).unwrap();
    let mut failure=crate::adapter_failure::classify("Nano opcode 48: status 96 PRIVATE-VIN-KEY",None);
    failure["request_progress"]=json!({"request_intents":4,"requests_queued":3,"potential_change_intents":2,"security_key_intents":1,"last_request":"security_key","raw":"PRIVATE-VIN-KEY"});
    fs::write(run.join("report.json"),json!({"status":"incomplete","exit_code":3,"adapter_failure":failure}).to_string()).unwrap();
    fs::write(run.join("session-end.json"),json!({"reason":"user_stop","exit_code":3}).to_string()).unwrap();
    let report=collect(&root,"",&mac()).unwrap();
    let message=report["recent_sessions"][0]["emulator_outcome"]["message"].as_str().unwrap();
    assert!(message.contains("cause=nano_adapter_status") && message.contains("adapter_status=96") && message.contains("potential_change_intents=2") && message.contains("vehicle_state=unknown"));
    assert!(!report.to_string().contains("PRIVATE"));
    assert_eq!(report["recent_sessions"][0]["session_end"]["reason"],"user_stop");
}

#[test]
fn prompt_only_descriptions_are_not_submitter_notes() {
    assert!(!super::notes_provided("Emulation stopped or appeared unresponsive. What I was doing: "));
    assert!(!super::notes_provided("The session stopped: exit 3\nWhat I was doing: "));
    assert!(super::notes_provided("The session stopped: exit 3\nWhat I was doing: reading values"));
    assert!(super::notes_provided("What I was doing: user-written sentence"));
}

#[test]
fn native_cleanup_and_historical_builds_remain_separate_facts() {
    let root=fixture();
    for (name,version) in [("old-run","0.2.29-ecm-preview.2"),("current-run","0.2.29-ecm-preview.6")] {
        let run=root.join("runs").join(name);fs::create_dir_all(&run).unwrap();
        fs::write(run.join("connection-evidence.json"),json!({"app_version":version}).to_string()).unwrap();
    }
    let current=root.join("runs/current-run");
    fs::write(current.join("native-nano-cleanup.json"),json!({"schema":1,"cleanup_zero_status_reply_count":6,"cleanup_request_count":6,"serial_closed":true,"cleanup_confirmed":true,"operation_error":"PRIVATE_PAYLOAD"}).to_string()).unwrap();
    fs::write(root.join("last-app-error.json"),json!({"run_name":"current-run","utc":"2026-12-06T12:00:00Z","kind":"session_error"}).to_string()).unwrap();
    let report=collect(&root,"",&mac()).unwrap();let runs=report["recent_sessions"].as_array().unwrap();
    assert_eq!(runs[0]["version"],"0.2.29-ecm-preview.6");
    assert_eq!(runs[0]["incident_relation"],"same_session");
    assert_eq!(runs[1]["incident_relation"],"different_session");
    assert_eq!(runs[1]["version"],"0.2.29-ecm-preview.2");
    assert_eq!(runs[0]["native_cleanup"]["cleanup_replies_ok"],6);
    assert!(runs[0]["diagnostic_evidence"].get("cleanup").is_none(),"Native evidence must not invent host cleanup");
    assert!(!report.to_string().contains("PRIVATE_PAYLOAD"));
    fs::remove_dir_all(root).unwrap();
}
