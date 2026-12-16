// SPDX-License-Identifier: MPL-2.0
//! Advice from bounded observed identity only. Never changes adapter permission.
use serde_json::{json, Value};
pub const CHIPSOFT_INFO: &str = "https://www.chipsoft.com.ua/2021/01/13/chipsoft-j2534-152.html";
pub const TESTED_FIRMWARE: &str = "1.5.2";
pub fn chipsoft(v: &Value) -> Option<Value> {
    if v["family"] != "chipsoft" || v["compatibility"] != "rejected" || !matches!(v["failure_kind"].as_str(), Some("adapter_firmware_not_validated" | "adapter_startup_failed")) { return None; }
    let model = v["model"].as_str().filter(|s| ["Chipsoft J2534 Pro", "Chipsoft J2534 Mid", "Chipsoft J2534 Lite"].contains(s));
    let firmware = v["firmware_version"].as_str().filter(|s| crate::adapter_diagnostics::version(s));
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
}
