// SPDX-License-Identifier: MPL-2.0
//! Fixed vocabulary only. Private workflow errors and identity never leave here.
use serde_json::{json, Value};

fn valid_pdu_version(s: &str) -> bool {
    let parts: Vec<&str> = s.split('.').collect();
    (2..=4).contains(&parts.len())
        && parts
            .iter()
            .all(|p| !p.is_empty() && p.len() <= 3 && p.bytes().all(|b| b.is_ascii_digit()))
}

fn pdu_version(management: &Value) -> Option<&str> {
    management["applications"]
        .as_array()?
        .iter()
        .find(|app| app["name"] == "PDU")?
        .get("version")?
        .as_str()
        .filter(|v| valid_pdu_version(v))
}

fn classify_management_reason(management: &Value) -> &'static str {
    let errors: Vec<&str> = management["errors"]
        .as_array()
        .map(|items| items.iter().filter_map(Value::as_str).collect())
        .unwrap_or_default();
    let first = errors.first().copied().unwrap_or("");
    let last_op = management["operations"]
        .as_array()
        .and_then(|ops| ops.last())
        .and_then(|op| op["request"].as_u64());
    if first.starts_with("Management release:")
        || (management["acknowledged"] == true && errors.iter().any(|e| e.starts_with("Management release:")))
    {
        "release_failed"
    } else if first.starts_with("Management TCP ") {
        "tcp_connect"
    } else if first.contains("deadline")
        || first.starts_with("Management reply:")
        || first.contains("peer closed")
    {
        "io_or_timeout"
    } else if first == "PDU application absent" {
        "pdu_absent"
    } else if first == "Unqualified PDU profile" {
        "pdu_version_mismatch"
    } else if first.starts_with("PDU was already running") {
        "pdu_already_running"
    } else if first.starts_with("Start acknowledgement") || last_op == Some(0x830) {
        "start_rejected"
    } else if first.contains("handle") || last_op == Some(0x834) {
        "registration_rejected"
    } else if last_op == Some(0x836) {
        "release_failed"
    } else if last_op == Some(0x82e)
        || first.contains("framing")
        || first.contains("discriminator")
        || first.contains("padding")
        || first.contains("Truncated management")
        || first.contains("Application count")
        || first.contains("Management string bound")
        || first.contains("record bound")
    {
        "reply_decode"
    } else {
        "other"
    }
}

pub fn summary(report: &Value, phase: &str, launched: bool, discovery_ms: Option<u64>) -> Value {
    let workflow = &report["workflow"];
    let native = &workflow["native_firmware"];
    let management = &workflow["management"];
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
    let mut out = json!({"schema":1,"stage":stage,"failure_category":category,"native_launched":launched,
        "discovery_elapsed_ms":discovery_ms,"child_exit_code":native["process_exit"].as_i64(),"transport_cleanup_ok":clean});
    if category == "mdi_management_bootstrap_failed" {
        out["management_reason"] = json!(classify_management_reason(management));
        if let Some(last) = management["operations"].as_array().and_then(|ops| ops.last()) {
            if let Some(req) = last["request"].as_u64() {
                out["last_request_opcode"] = json!(req);
            }
            if let Some(rep) = last["reply"].as_u64() {
                out["last_reply_opcode"] = json!(rep);
            }
        }
        if let Some(apps) = management["applications"].as_array() {
            out["application_count"] = json!(apps.len());
            if let Some(pdu) = apps.iter().find(|a| a["name"] == "PDU") {
                if let Some(running) = pdu["running"].as_str() {
                    if running == "true" || running == "false" {
                        out["pdu_running"] = json!(running == "true");
                    }
                }
            }
        }
    }
    if let Some(conns) = report["tcp_connections"].as_u64() {
        out["tcp_connections"] = json!(conns);
    }
    if let Some(est) = report["tcp_established"].as_u64() {
        out["tcp_established"] = json!(est);
    }
    if let Some(ack) = management["acknowledged"].as_bool() {
        out["management_acknowledged"] = json!(ack);
    }
    if let Some(version) = pdu_version(management) {
        out["pdu_version"] = json!(version);
    }
    out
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
                json!({"management":{"serial":"SECRET","errors":["PDU was already running; first-start witness required"],"applications":[{"name":"PDU","version":"2.5.33.154"}],"acknowledged":false}}),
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
    fn management_subreasons_and_bounded_pdu_version_are_classified() {
        for (mgmt, expected_reason, expected_ver) in [
            (
                json!({"errors":["Management TCP 9000: timed out"],"operations":[],"acknowledged":false}),
                "tcp_connect",
                None,
            ),
            (
                json!({"errors":["PDU was already running; first-start witness required"],"applications":[{"name":"PDU","version":"2.5.33.154"}],"acknowledged":false}),
                "pdu_already_running",
                Some("2.5.33.154"),
            ),
            (
                json!({"errors":["Unqualified PDU profile"],"applications":[{"name":"PDU","version":"8.5.33.160"}],"acknowledged":false}),
                "pdu_version_mismatch",
                Some("8.5.33.160"),
            ),
            (
                json!({"errors":["Management discriminator mismatch"],"operations":[{"request":0x834}],"applications":[{"name":"PDU","version":"2.5.33.154 SN_SECRET"}],"acknowledged":false}),
                "registration_rejected",
                None,
            ),
            (
                json!({"errors":["Start acknowledgement/properties differ"],"operations":[{"request":0x830}],"acknowledged":false}),
                "start_rejected",
                None,
            ),
            (
                json!({"errors":["Management release: Management reply deadline"],"operations":[{"request":0x836}],"acknowledged":true}),
                "release_failed",
                None,
            ),
            (
                json!({"errors":["Management reply deadline"],"operations":[{"request":0x82e}],"acknowledged":false}),
                "io_or_timeout",
                None,
            ),
            (
                json!({"errors":["Management padding differs"],"operations":[{"request":0x82e}],"acknowledged":false}),
                "reply_decode",
                None,
            ),
        ] {
            let s = summary(
                &json!({"success":false,"workflow":{"management":mgmt}}),
                "handshake",
                false,
                Some(500),
            );
            assert_eq!(s["failure_category"], "mdi_management_bootstrap_failed");
            assert_eq!(s["management_reason"], expected_reason);
            assert_eq!(s["pdu_version"].as_str(), expected_ver);
            assert!(!s.to_string().contains("SN_SECRET"));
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
