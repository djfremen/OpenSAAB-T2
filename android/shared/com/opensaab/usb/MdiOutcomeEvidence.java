// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;
import java.util.Arrays;
import org.json.JSONObject;

/** Revalidate every field; never copy an arbitrary native JSON object into upload. */
public final class MdiOutcomeEvidence {
    public static final String[] STAGES={"adapter_identity","firmware_setup","handshake","identifying","firmware","transport_loop"};
    public static final String[] CATEGORIES={"none","mdi_discovery_timeout","mdi_discovery_transport_ended","mdi_firmware_setup_needed","mdi_management_bootstrap_failed","mdi_vin_read_failed","mdi_firmware_exit","mdi_transport_timeout","mdi_transport_error","operator_stop"};
    public static final String[] MANAGEMENT_REASONS={"tcp_connect","io_or_timeout","reply_decode","pdu_absent","pdu_version_mismatch","pdu_already_running","registration_rejected","start_rejected","release_failed","other"};
    public static JSONObject safe(JSONObject raw)throws org.json.JSONException {
        if(raw.optInt("schema")!=1||!Arrays.asList(STAGES).contains(raw.optString("stage"))||!Arrays.asList(CATEGORIES).contains(raw.optString("failure_category")))return null;
        JSONObject out=new JSONObject().put("schema",1).put("stage",raw.getString("stage")).put("failure_category",raw.getString("failure_category"));
        for(String k:new String[]{"native_launched","transport_cleanup_ok","management_acknowledged"})if(raw.opt(k) instanceof Boolean)out.put(k,raw.getBoolean(k));
        for(String k:new String[]{"child_exit_code","discovery_elapsed_ms"}){
            Object n=raw.opt(k);if(n instanceof Integer||n instanceof Long){long v=((Number)n).longValue();if(v>=0&&v<=(k.equals("child_exit_code")?255:60000))out.put(k,v);}
        }
        String reason=raw.optString("management_reason","");
        if(Arrays.asList(MANAGEMENT_REASONS).contains(reason))out.put("management_reason",reason);
        String pduVersion=raw.optString("pdu_version","");
        if(pduVersion.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){1,3}"))out.put("pdu_version",pduVersion);
        return out;
    }
    private MdiOutcomeEvidence(){}
}
