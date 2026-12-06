// SPDX-License-Identifier: MPL-2.0
//! Fixed vocabulary only. Private workflow errors and identity never leave here.
use serde_json::{json, Value};

pub fn summary(report: &Value, phase: &str, launched: bool, discovery_ms: Option<u64>) -> Value {
    let workflow = &report["workflow"];
    let native = &workflow["native_firmware"];
    let error = report["error"]
        .as_str()
        .or_else(|| workflow["error"].as_str())
        .unwrap_or("");
    let stage = if report["carrier_error"].is_string() {
        "transport_loop"
    } else {
        match phase {
            "adapter_identity" | "firmware_setup" | "handshake" | "identifying" | "firmware" => {
                phase
            }
            _ => "transport_loop",
        }
    };
    let category = if let Some(error) = report["carrier_error"].as_str() {
        if error.contains("deadline") {
            "mdi_transport_timeout"
        } else {
            "mdi_transport_error"
        }
    } else if error.starts_with("Stopped ") {
        "operator_stop"
    } else if error.starts_with("MDI serial retrieval timed out") {
        "mdi_discovery_timeout"
    } else if error.starts_with("MDI identity transport ended") {
        "mdi_discovery_transport_ended"
    } else if workflow["setup_needed"] == "firmware" {
        "mdi_firmware_setup_needed"
    } else if stage == "handshake" && report["success"] != true {
        "mdi_management_bootstrap_failed"
    } else if stage == "identifying" && report["success"] != true {
        "mdi_vin_read_failed"
    } else if launched && (native["session_end_ok"] != true || native["forced_kill"] == true) {
        "mdi_firmware_exit"
    } else if report["success"] == true {
        if native["expected_stop_observed"] == true {
            "operator_stop"
        } else {
            "none"
        }
    } else {
        "mdi_transport_error"
    };
    let clean = report["filter_disabled"] == true
        && report["halt_sent"] == true
        && report["USB_IN_cancel_reaped"] == true
        && report["discovery_multicast_left"] == true
        && (!launched || native["transport_cleanup_ok"] == true);
    json!({"schema":1,"stage":stage,"failure_category":category,"native_launched":launched,
        "discovery_elapsed_ms":discovery_ms,"child_exit_code":native["process_exit"].as_i64(),"transport_cleanup_ok":clean})
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pre_firmware_failures_remain_distinct_and_private() {
        for (phase, workflow, expected) in [
            (
                "adapter_identity",
                json!({"error":"MDI serial retrieval timed out; SECRET"}),
                "mdi_discovery_timeout",
            ),
            (
                "handshake",
                json!({"management":{"serial":"SECRET"}}),
                "mdi_management_bootstrap_failed",
            ),
            (
                "identifying",
                json!({"vin":{"raw":"SECRET"}}),
                "mdi_vin_read_failed",
            ),
            (
                "firmware_setup",
                json!({"setup_needed":"firmware","error":"/private/SECRET"}),
                "mdi_firmware_setup_needed",
            ),
        ] {
            let s = summary(
                &json!({"success":false,"workflow":workflow}),
                phase,
                false,
                Some(8000),
            );
            assert_eq!(s["failure_category"], expected);
            assert_eq!(s["native_launched"], false);
            assert!(s["child_exit_code"].is_null());
            assert!(!s.to_string().contains("SECRET"));
        }
    }
    #[test]
    fn child_failure_and_cleanup_are_independent() {
        let r = json!({"success":false,"filter_disabled":true,"halt_sent":true,"USB_IN_cancel_reaped":true,
            "discovery_multicast_left":true,"workflow":{"native_firmware":{"process_exit":3,"session_end_ok":false,"transport_cleanup_ok":true}}});
        let s = summary(&r, "firmware", true, None);
        assert_eq!(s["failure_category"], "mdi_firmware_exit");
        assert_eq!(s["child_exit_code"], 3);
        assert_eq!(s["transport_cleanup_ok"], true);
        assert_eq!(
            summary(
                &json!({"error":"private arbitrary error"}),
                "private",
                false,
                None
            )["stage"],
            "transport_loop"
        );
    }
}
