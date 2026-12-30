// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

/** Fixed diagnostic labels only. Never return a substring of a log or exception. */
public final class DiagnosticFailure {
    public static String classify(String text) {
        if(text==null)return "unclassified";
        String lower=text.toLowerCase(java.util.Locale.ROOT);
        if(lower.contains("mdi serial retrieval timed out")||lower.contains("mdi serial discovery timed out"))return "mdi_discovery_timeout";
        if(lower.contains("mdi identity transport ended"))return "mdi_discovery_transport_ended";
        if(lower.contains("mdi management")&&(lower.contains("failed")||lower.contains("mismatch")))return "mdi_management_bootstrap_failed";
        if(lower.contains("mdi vehicle vin read failed"))return "mdi_vin_read_failed";
        if(lower.contains("mdi firmware process failed"))return "mdi_firmware_exit";
        if(lower.contains("mdi transport timed out"))return "mdi_transport_timeout";
        if(lower.contains("mdi usb configuration")||lower.contains("unsupported mdi usb"))return "mdi_usb_config_failed";
        if(lower.contains("mdi control interface unavailable")||lower.contains("mdi data interface unavailable"))return "mdi_interface_claim_failed";
        if(lower.contains("mdi rndis"))return "mdi_rndis_failed";
        if(lower.contains("mdi transport or startup failed"))return "mdi_transport_error";
        if(lower.contains("nano serial device disconnected"))return "nano_serial_disconnected";
        if(lower.contains("unexpected 1-byte")||lower.contains("nano adapter status"))return "nano_rx_status_frame";
        if(lower.contains("unverified nano rx flags or extended identifier"))return "nano_rx_unverified";
        if(lower.contains("command guard blocked before usb")||text.contains("Chipsoft command gate rejected request")||text.contains("Chipsoft command guard blocked"))return "command_policy_rejected";
        if(lower.contains("programming safety pause blocked"))return "programming_safety_paused";
        if(lower.contains("unverified chipsoft rx flags"))return "chipsoft_rx_flags_unverified";
        if(lower.contains("chipsoft receive queue full"))return "chipsoft_rx_queue_full";
        if(lower.contains("chipsoft transmit queue full"))return "chipsoft_tx_queue_full";
        if(lower.contains("chipsoft completion queue full"))return "chipsoft_completion_queue_full";
        if(lower.contains("live candi receive staging queue full"))return "candi_receive_staging_full";
        if(lower.contains("unexpected chipsoft transmit result"))return "chipsoft_tx_reply_unexpected";
        if(lower.contains("unsupported native can controller")||lower.contains("unverified swcan electrical"))return "candi_electrical_route_unsupported";
        if(lower.contains("chipsoft receive budget exceeded"))return "chipsoft_rx_budget_exceeded";
        if(lower.contains("chipsoft worker ended"))return "chipsoft_worker_ended";
        if(lower.contains("unexpected chipsoft reply sequence"))return "chipsoft_reply_sequence_unexpected";
        if(text.contains("Chipsoft opcode="))return "adapter_status_error";
        if(text.contains("Chipsoft deadline")||text.contains("Chipsoft identification deadline expired"))return "adapter_deadline";
        if(text.contains("Chipsoft stream requires reopening"))return "adapter_reopen_required";
        if(text.contains("Chipsoft native session expired"))return "session_time_limit";
        if(text.contains("Chipsoft cleanup incomplete"))return "adapter_cleanup_incomplete";
        if(text.contains("Chipsoft startup failed"))return "adapter_startup_failed";
        if(lower.contains("non-zero rx flag"))return "nano_rx_flags_error";
        if(lower.contains("29-bit")||lower.contains("29 bits")||lower.contains("extended can id"))return "nano_extended_can_id";
        if(lower.contains("nano")&&(lower.contains("session budget")||lower.contains("1,000,000")))return "nano_session_budget";
        if(lower.contains("native adapter stopped"))return "nano_native_stopped";
        if(text.contains("Unvalidated Chipsoft firmware version"))return "adapter_firmware_not_validated";
        if(text.contains("App not in Chipsoft native mode"))return "native_mode_mismatch";
        if(text.contains("Unverified Chipsoft CDC layout"))return "usb_layout_not_validated";
        if(text.contains("USB open denied"))return "usb_open_denied";
        if(text.contains("USB interface claim failed"))return "usb_interface_claim_failed";
        if(text.contains("Adapter did not settle"))return "usb_startup_drain_failed";
        if(text.contains("Session authentication failed"))return "local_bridge_auth_failed";
        if(text.contains("Incomplete USB write"))return "usb_write_incomplete";
        if(text.contains("USB request failed/detached"))return "usb_read_detached";
        if(text.contains("Controller disconnected"))return "local_bridge_disconnected";
        if(text.contains("Missing original firmware:")||text.contains("Firmware setup needed:"))return "firmware_missing";
        return "unclassified";
    }
    private DiagnosticFailure(){}
}
