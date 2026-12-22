// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import org.json.JSONObject;

/** The JNI carrier's success cannot replace the actual firmware process result. */
public final class MdiSessionOutcome {
    public static final String TESTED_PDU_VERSION="2.5.33.154";
    public final Integer exitCode;
    public final boolean forced,failed;
    public final boolean nativeLaunched;
    public final String stage,failureCategory,managementReason,pduVersion;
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
        String ver=workflow==null?"":workflow.optString("pdu_version","");
        pduVersion=ver.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){1,3}")?ver:"";
    }
    public static String failureMessage(String category){
        return failureMessage(category,"","");
    }
    public static String failureMessage(String category,String managementReason){
        return failureMessage(category,managementReason,"");
    }
    public static String failureMessage(String category,String managementReason,String pduVersion){
        switch(category){
            case "mdi_discovery_timeout":return "MDI serial discovery timed out";
            case "mdi_discovery_transport_ended":return "MDI identity transport ended";
            case "mdi_firmware_setup_needed":return "MDI firmware setup needed";
            case "mdi_management_bootstrap_failed":return managementMessage(managementReason,pduVersion);
            case "mdi_vin_read_failed":return "MDI vehicle VIN read failed";
            case "mdi_firmware_exit":return "MDI firmware process failed";
            case "mdi_transport_timeout":return "MDI transport timed out";
            case "operator_stop":return "MDI startup stopped by operator";
            default:return "MDI transport or startup failed";
        }
    }
    public static String pduNotice(String pduVersion){
        if(pduVersion==null||!pduVersion.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){1,3}"))return "";
        if(TESTED_PDU_VERSION.equals(pduVersion))return "MDI PDU: "+pduVersion;
        return "MDI PDU: "+pduVersion+" (unverified · tested with "+TESTED_PDU_VERSION+" — continuing)";
    }
    private static String managementMessage(String reason,String pduVersion){
        String detail;
        if(reason==null)detail="";
        else switch(reason){
            case "tcp_connect":
            case "io_or_timeout":detail="management port timeout";break;
            case "reply_decode":
            case "pdu_absent":detail="inventory check failed";break;
            case "pdu_version_mismatch":detail="unrecognized PDU profile";break;
            case "pdu_already_running":detail="PDU already running — power-cycle MDI";break;
            case "registration_rejected":detail="ownership registration rejected";break;
            case "start_rejected":detail="PDU start rejected";break;
            case "release_failed":detail="management release failed";break;
            default:detail="";break;
        }
        String ver=pduVersion!=null&&pduVersion.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){1,3}")?pduVersion:"";
        String verNote=ver.isEmpty()?"":(TESTED_PDU_VERSION.equals(ver)?"PDU "+ver:"PDU "+ver+", tested with "+TESTED_PDU_VERSION);
        if(detail.isEmpty()&&verNote.isEmpty())return "MDI management handshake failed";
        if(detail.isEmpty())return "MDI management handshake failed ("+verNote+")";
        if(verNote.isEmpty())return "MDI management handshake failed ("+detail+")";
        return "MDI management handshake failed ("+detail+" · "+verNote+")";
    }
}
