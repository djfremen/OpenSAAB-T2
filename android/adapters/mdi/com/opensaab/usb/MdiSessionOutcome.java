// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import org.json.JSONObject;

/** The JNI carrier's success cannot replace the actual firmware process result. */
public final class MdiSessionOutcome {
    public final Integer exitCode;
    public final boolean forced,failed;
    public final boolean nativeLaunched;
    public final String stage,failureCategory,managementReason;
    public MdiSessionOutcome(int carrierResult,JSONObject nativeResult){
        this(carrierResult,nativeResult,null);
    }
    public MdiSessionOutcome(int carrierResult,JSONObject nativeResult,JSONObject workflow){
        Integer exit=null;
        if(nativeResult!=null&&!nativeResult.isNull("process_exit"))try{exit=nativeResult.getInt("process_exit");}catch(Exception invalid){}
        exitCode=exit;forced=nativeResult!=null&&nativeResult.optBoolean("forced_kill");
        failed=carrierResult!=0||forced||nativeResult!=null&&(exit==null||exit!=0);
        nativeLaunched=nativeResult!=null||workflow!=null&&workflow.optBoolean("native_launched");
        stage=workflow==null?"transport_loop":workflow.optString("stage","transport_loop");
        failureCategory=workflow==null?"mdi_transport_error":workflow.optString("failure_category","mdi_transport_error");
        managementReason=workflow==null?"":workflow.optString("management_reason","");
    }
    public static String failureMessage(String category){
        return failureMessage(category,"");
    }
    public static String failureMessage(String category,String managementReason){
        switch(category){
            case "mdi_discovery_timeout":return "MDI serial discovery timed out";
            case "mdi_discovery_transport_ended":return "MDI identity transport ended";
            case "mdi_firmware_setup_needed":return "MDI firmware setup needed";
            case "mdi_management_bootstrap_failed":return managementMessage(managementReason);
            case "mdi_vin_read_failed":return "MDI vehicle VIN read failed";
            case "mdi_firmware_exit":return "MDI firmware process failed";
            case "mdi_transport_timeout":return "MDI transport timed out";
            case "operator_stop":return "MDI startup stopped by operator";
            default:return "MDI transport or startup failed";
        }
    }
    private static String managementMessage(String reason){
        if(reason==null)return "MDI management handshake failed";
        switch(reason){
            case "tcp_connect":
            case "io_or_timeout":return "MDI management handshake failed (management port timeout)";
            case "reply_decode":
            case "pdu_absent":return "MDI management handshake failed (inventory check failed)";
            case "pdu_version_mismatch":return "MDI management handshake failed (unsupported PDU version)";
            case "pdu_already_running":return "MDI management handshake failed (PDU already running — power-cycle MDI)";
            case "registration_rejected":return "MDI management handshake failed (ownership registration rejected)";
            case "start_rejected":return "MDI management handshake failed (PDU start rejected)";
            case "release_failed":return "MDI management handshake failed (management release failed)";
            default:return "MDI management handshake failed";
        }
    }
}
