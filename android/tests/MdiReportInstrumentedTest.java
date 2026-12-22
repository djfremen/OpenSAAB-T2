// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;
import android.app.Instrumentation;
import android.os.Bundle;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import org.json.*;

/** Synthetic MDI layout and upload replies. No adapter, firmware, or network. */
public final class MdiReportInstrumentedTest extends Instrumentation {
    static void check(boolean value,String why){if(!value)throw new AssertionError(why);}
    public void onCreate(Bundle b){super.onCreate(b);start();}
    static class Reply extends HttpURLConnection {
        int status=201;boolean timeout;final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        Reply()throws Exception{super(new URL(SupportUpload.ENDPOINT));}
        public void connect(){}public boolean usingProxy(){return false;}public void disconnect(){}
        public OutputStream getOutputStream()throws IOException{return bytes;}
        public int getResponseCode(){return status;}
        public InputStream getInputStream()throws IOException{if(timeout)throw new SocketTimeoutException();return new ByteArrayInputStream("{\"stored\":true,\"report_id\":\"OS-000000000000000000000001\"}".getBytes("UTF-8"));}
    }
    public void onStart(){Bundle result=new Bundle();int code=-1;
        try{
            check(getTargetContext().getPackageName().equals("com.opensaab.beta.diagnostics"),"Disposable fixture required");
            File root=new File(getTargetContext().getFilesDir(),"mdi-sessions/00000000-0000-0000-0000-000000000051"),nativeDir=new File(root,"native");nativeDir.mkdirs();
            String id="mdi-"+root.getName(),secret="PRIVATE_TEST_PAYLOAD";
            check(OfflineSessionEvidence.id(root).equals(id)&&OfflineSessionEvidence.id(nativeDir).equals(id),"MDI child lost session identity");
            Files.write(new File(nativeDir,"report.json").toPath(),("{\"status\":\"incomplete\",\"exit_code\":3,\"reason\":\""+secret+"\"}").getBytes("UTF-8"));
            Files.write(new File(root,"native-process-private.log").toPath(),("ERROR MDI serial discovery timed out "+secret+"\n").getBytes("UTF-8"));
            Files.write(new File(nativeDir,"tech2.log").toPath(),("ERROR "+secret+"\n").getBytes("UTF-8"));
            JSONObject safe=new JSONObject().put("schema",1).put("stage","handshake").put("failure_category","mdi_management_bootstrap_failed").put("management_reason","pdu_already_running").put("management_acknowledged",false).put("pdu_version","2.5.33.154").put("native_launched",false).put("discovery_elapsed_ms",800).put("child_exit_code",JSONObject.NULL).put("transport_cleanup_ok",true).put("serial",secret);
            FirmwareStore.writeJson(new File(root,"mdi-outcome.json"),safe);
            FirmwareStore.writeJson(new File(root,"host-release.json"),new JSONObject().put("schema",1).put("adapter","mdi").put("usb_release","succeeded").put("protocol_cleanup","succeeded"));
            FirmwareStore.writeJson(new File(getTargetContext().getFilesDir(),"last-emulator-health.json"),new JSONObject().put("reason","vehicle_network_failure").put("utc","2026-12-06T00:00:00Z").put("session_id",id));
            SessionDiagnostics.record(root,SessionDiagnostics.Event.START);SessionDiagnostics.record(nativeDir,SessionDiagnostics.Event.EXPECTED_STOP);
            JSONObject report=SupportReports.collect(getTargetContext(),"Synthetic MDI evidence test");
            check(!report.toString().contains(secret),"Private native evidence escaped into report");
            check(report.getJSONObject("emulator_health").getString("session_id").equals(id),"Health session ID filtered out");
            JSONObject session=null;JSONArray runs=report.getJSONArray("recent_sessions");for(int i=0;i<runs.length();i++)if(runs.getJSONObject(i).optString("session_id").equals(id))session=runs.getJSONObject(i);
            check(session!=null,"MDI session missing");
            check(session.getJSONObject("emulator_outcome").getInt("exit_code")==3,"Native outcome not found in child directory");
            JSONObject mdiOut=session.getJSONObject("mdi_outcome");
            check(mdiOut.getString("failure_category").equals("mdi_management_bootstrap_failed"),"MDI stage summary missing");
            check(mdiOut.getString("management_reason").equals("pdu_already_running"),"MDI management subreason missing");
            check(mdiOut.getString("pdu_version").equals("2.5.33.154"),"MDI PDU version missing");
            check(!mdiOut.getBoolean("management_acknowledged"),"MDI management ack flag missing");
            check(session.getJSONArray("diagnostic_events").length()>=2,"Root/child lifecycle events not merged");
            check(session.getJSONObject("diagnostic_evidence").getJSONObject("artifacts").getString("report.json").equals("available"),"Native artifact availability lost");
            check(session.getJSONObject("diagnostic_evidence").getJSONObject("artifacts").getString("host-release.json").equals("available"),"Host release artifact availability lost");
            check(session.getJSONArray("logs").length()==2,"Root/private and native logs not both summarized");
            check(DiagnosticEvidence.outputDirectory(root).equals(nativeDir),"Health heartbeat path must still resolve native output");
            MdiSessionOutcome pre=new MdiSessionOutcome(1,null,safe),child=new MdiSessionOutcome(1,new JSONObject().put("process_exit",3));
            check(!pre.nativeLaunched&&pre.exitCode==null&&pre.failed,"Carrier exit fabricated a child exit");
            check(pre.managementReason.equals("pdu_already_running"),"Management subreason not propagated to outcome");
            check(MdiSessionOutcome.failureMessage(pre.failureCategory,pre.managementReason).contains("PDU already running"),"Management subreason not shown in UI headline");
            check(MdiSessionOutcome.failureMessage(pre.failureCategory,pre.managementReason,"2.1.135.13").contains("PDU 2.1.135.13"),"Observed PDU version not shown in UI failure headline");
            check(MdiSessionOutcome.pduNotice("2.1.135.13").contains("unverified")&&MdiSessionOutcome.pduNotice("2.1.135.13").contains("2.5.33.154"),"Unverified PDU notice missing");
            check(MdiSessionOutcome.pduNotice("2.5.33.154").equals("MDI PDU: 2.5.33.154"),"Verified PDU notice wrong");
            check(child.nativeLaunched&&child.exitCode==3&&child.failed,"Firmware child exit lost");
            check(!MdiSessionOutcome.failureMessage(secret,secret).contains(secret),"Arbitrary native message escaped into UI");
            for(int status:new int[]{400,413,429,500,503}){
                Reply reply=new Reply();reply.status=status;
                try{SupportUpload.send("{}",reply);throw new AssertionError("HTTP error accepted");}
                catch(SupportUpload.UploadFailure expected){check(expected.receiptUnconfirmed==(status>=500),"Definite/ambiguous HTTP result confused");}
            }
            Reply lost=new Reply();lost.timeout=true;
            try{SupportUpload.send("{}",lost);throw new AssertionError("Lost reply accepted");}catch(SupportUpload.UploadFailure expected){check(expected.receiptUnconfirmed&&lost.bytes.size()==2,"Post-write timeout claimed unsent");}
            Reply offline=new Reply(){public OutputStream getOutputStream()throws IOException{throw new UnknownHostException();}};
            try{SupportUpload.send("{}",offline);throw new AssertionError("DNS failure accepted");}catch(SupportUpload.UploadFailure expected){check(!expected.receiptUnconfirmed&&offline.bytes.size()==0,"DNS failure not distinguished");}
            result.putString("stream","PASS: MDI root/native correlation, bounded private-log summaries, sanitized stage evidence, lifecycle merge, child versus carrier exit, and definite versus uncertain HTTP outcomes. No transport or upload.\n");
        }catch(Throwable error){code=0;result.putString("stream","FAIL: "+error+"\n");}finish(code,result);
    }
}
