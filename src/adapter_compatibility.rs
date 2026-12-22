// SPDX-License-Identifier: MPL-2.0
//! Advice from bounded observed identity only. Never changes adapter permission.
use serde_json::{json, Value};
pub const CHIPSOFT_INFO: &str = "https://www.chipsoft.com.ua/2021/01/13/chipsoft-j2534-152.html";
pub const TESTED_FIRMWARE: &str = "1.5.2";
pub fn chipsoft(v: &Value) -> Option<Value> {
    if v["family"] != "chipsoft" { return None; }
    let model = v["model"].as_str().filter(|s| ["Chipsoft J2534 Pro", "Chipsoft J2534 Mid", "Chipsoft J2534 Lite"].contains(s));
    let firmware = v["firmware_version"].as_str().filter(|s| crate::adapter_diagnostics::version(s));
    if v["failed_step"] == "swcan_connect" && v["failed_opcode"] == "0x0004" && v["failed_protocol"] == "0x8008" {
        let Some(status) = v["failed_status"]
            .as_str()
            .filter(|s| s.starts_with("0x") && s.len() >= 4 && s.len() <= 10 && s[2..].bytes().all(|b| b.is_ascii_hexdigit()))
        else {
            return None;
        };
        let release_note = if v["protocol_cleanup"] == "succeeded" {
            "High-speed CAN works (which is why VIN read can succeed), and the adapter released cleanly."
        } else {
            "High-speed CAN works (which is why VIN read can succeed). Check cleanup status in Console."
        };
        return Some(json!({
            "code": "swcan_not_supported",
            "title": "Chipsoft adapter rejected SW-CAN (I-bus)",
            "message": format!(
                "Detected: {} | firmware {}.\nRejected command: SW-CAN CONNECT (protocol 0x8008, opcode 0x0004, status {}).\n\n{release_note} Full Tech 2 emulation requires Single-Wire CAN (pin 1 / I-bus) support on the adapter.\n\nCheck that the adapter supports SW-CAN (J2534 Pro pin 1 transceiver) and check OBD pin 1 wiring. Leave clone firmware unchanged. Review the issue report to share this diagnostic code.",
                model.unwrap_or("unavailable"), firmware.unwrap_or("unavailable"), status
            ),
            "url": CHIPSOFT_INFO
        }));
    }
    if v["compatibility"] != "rejected" || !matches!(v["failure_kind"].as_str(), Some("adapter_firmware_not_validated" | "adapter_startup_failed")) { return None; }
    let (code, title, explanation, url) = match model {
        Some("Chipsoft J2534 Mid" | "Chipsoft J2534 Lite") => (
            "model_not_validated", "Chipsoft model not validated",
            "This native mode does not enable Mid/Lite. A firmware update does not add support for another model. Send a reviewed issue report with CRASH DETAILS.", CHIPSOFT_INFO),
        Some("Chipsoft J2534 Pro") => (
            "identity_not_validated", "Chipsoft identification failed",
            "OpenSAAB could not verify the complete adapter reply. The firmware number alone does not block a session. Leave firmware unchanged, especially on a clone. Review the issue report and include the adapter model.", CHIPSOFT_INFO),
        _ => (
            "identity_unknown", "Chipsoft identification not validated",
            "The adapter model or firmware could not be verified. This does not establish outdated firmware. Send a reviewed issue report with CRASH DETAILS and confirm the exact adapter model.", CHIPSOFT_INFO),
    };
    Some(json!({"code":code, "title":title, "message":format!(
        "Detected: {} | firmware {}.\nTested reference: Chipsoft J2534 Pro firmware {TESTED_FIRMWARE} (optional).\n\n{explanation}\n\nAndroid connects directly over USB; it does not use the Windows J2534 driver.",
        model.unwrap_or("unavailable"),firmware.unwrap_or("unavailable")), "url":url}))
}
#[cfg(test)]
mod tests {
    use super::*;
    fn rejected(model: &str, fw: &str) -> Value { json!({"family":"chipsoft","compatibility":"rejected","failure_kind":"adapter_firmware_not_validated","model":model,"firmware_version":fw}) }
    #[test]
    fn identity_rejection_does_not_prescribe_a_version() {
        for fw in ["1.4", "1.5.1", "1.5.2", "1.5.3", "1.97.7", "1.5.2-test"] {
            let mut v = rejected("Chipsoft J2534 Pro", fw);
            for kind in ["adapter_firmware_not_validated", "adapter_startup_failed"] {
                v["failure_kind"] = json!(kind);
                let advice = chipsoft(&v).unwrap();
                assert_eq!(advice["code"], "identity_not_validated");
                assert_eq!(advice["url"], CHIPSOFT_INFO);
                assert!(advice["message"].as_str().unwrap().contains("number alone does not block"));
            }
            v["compatibility"] = json!("accepted");
            assert!(chipsoft(&v).is_none());
        }
    }
    #[test]
    fn mid_lite_unknown_and_accepted_are_not_update_cases() {
        for model in ["Chipsoft J2534 Mid","Chipsoft J2534 Lite"] { let advice=chipsoft(&rejected(model,"1.5.1")).unwrap(); assert_eq!(advice["code"],"model_not_validated"); assert_eq!(advice["url"],CHIPSOFT_INFO); }
        let mut v=rejected("RAW_PRIVATE_ID","PRIVATE_SERIAL"); let advice=chipsoft(&v).unwrap(); assert_eq!(advice["code"],"identity_unknown"); assert!(!advice.to_string().contains("PRIVATE"));
        v["compatibility"]=json!("accepted"); assert!(chipsoft(&v).is_none()); v["compatibility"]=json!("rejected"); v["family"]=json!("nano"); assert!(chipsoft(&v).is_none());
    }
    #[test]
    fn channel_failure_is_not_an_identity_refusal() {
        let mut v = rejected("Chipsoft J2534 Pro","1.5.1");
        v["compatibility"] = json!("accepted");
        v["failure_kind"] = json!("adapter_startup_failed");
        assert!(chipsoft(&v).is_none());
    }
    #[test]
    fn swcan_connect_rejection_explains_ibus_requirement() {
        let mut v = json!({
            "family": "chipsoft",
            "compatibility": "accepted",
            "model": "Chipsoft J2534 Pro",
            "firmware_version": "1.5.2",
            "protocol_cleanup": "succeeded",
            "failed_step": "swcan_connect",
            "failed_opcode": "0x0004",
            "failed_protocol": "0x8008",
            "failed_status": "0x0007"
        });
        let advice = chipsoft(&v).unwrap();
        assert_eq!(advice["code"], "swcan_not_supported");
        assert_eq!(advice["url"], CHIPSOFT_INFO);
        let msg = advice["message"].as_str().unwrap();
        assert!(msg.contains("0x8008"));
        assert!(msg.contains("0x0007"));
        assert!(msg.contains("Single-Wire CAN"));
        assert!(msg.contains("released cleanly"));

        v["protocol_cleanup"] = json!("failed");
        let failed_msg = chipsoft(&v).unwrap()["message"].as_str().unwrap().to_owned();
        assert!(!failed_msg.contains("released cleanly"));
        assert!(failed_msg.contains("Check cleanup status"));

        // Uncertain transport error (missing failed_status) must NOT claim swcan_not_supported.
        v["failed_status"] = Value::Null;
        assert!(chipsoft(&v).is_none());
    }
}
