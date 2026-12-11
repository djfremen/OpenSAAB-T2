// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;
import android.app.Instrumentation;
import android.os.Bundle;
import java.io.*;
import java.nio.file.Files;
import org.json.*;

/** Synthetic cold USB and process-restart evidence. No adapter access or upload. */
public final class UsbTrackingInstrumentedTest extends Instrumentation {
    static void check(boolean b,String why){if(!b)throw new AssertionError(why);}
    static JSONObject row(String event,int elapsed)throws Exception{return new JSONObject().put("usb_event",event).put("elapsed_ms",elapsed);}
    public void onCreate(Bundle b){super.onCreate(b);start();}
    public void onStart(){Bundle result=new Bundle();int code=-1;try{
        check(getTargetContext().getPackageName().equals("com.opensaab.beta.diagnostics"),"Disposable fixture required");
        File root=new File(getTargetContext().getCacheDir(),"usb-fixture-"+java.util.UUID.randomUUID());
        UsbStartupTracking.Journal first=new UsbStartupTracking.Journal(root,"0.3.0-dev.usbtrace.1");
        first.append(row("PROCESS_START",0));first.append(row("INVENTORY",1).put("device_count",0).put("candidate_count",0));
        String attempt="00000000-0000-0000-0000-000000000081";
        first.append(row("ATTACHED",1000).put("device_slot",1).put("usb_vendor_id",1317).put("usb_product_id",42146));
        first.append(row("CONFIG_SELECT",1100).put("attempt_id",attempt).put("requested_configuration",2).put("result_code",1).put("serial","PRIVATE_USB_SECRET").put("raw_payload","PRIVATE_USB_SECRET"));
        JSONObject cold=first.collect(16000);JSONArray coldRows=cold.getJSONArray("tracking_runs").getJSONObject(0).getJSONArray("usb_events");
        check(coldRows.getJSONObject(1).getInt("device_count")==0,"Missing no-device period");
        check(coldRows.getJSONObject(3).getInt("result_code")==1,"Configuration errno lost");
        check(coldRows.getJSONObject(3).getString("attempt_id").equals(attempt),"Attempt correlation lost");
        check(!cold.toString().contains("PRIVATE_USB_SECRET"),"Private data escaped sanitization");
        UsbStartupTracking.Journal second=new UsbStartupTracking.Journal(root,"0.3.0-dev.usbtrace.1");second.append(row("PROCESS_START",0));
        JSONObject restarted=second.collect(16000);JSONArray runs=restarted.getJSONArray("tracking_runs");
        check(runs.length()==2&&!runs.getJSONObject(0).getString("tracking_id").equals(runs.getJSONObject(1).getString("tracking_id")),"Process boundary lost");
        check(runs.getJSONObject(1).getJSONArray("usb_events").getJSONObject(3).getInt("result_code")==1,"Previous failure lost on restart");
        for(int i=0;i<100;i++)second.append(row("INVENTORY",i+1).put("device_count",0).put("candidate_count",0));
        JSONObject bounded=second.collect(16000).getJSONArray("tracking_runs").getJSONObject(0);
        check(bounded.getJSONArray("usb_events").length()==64&&bounded.getInt("dropped_events")==37,"Ring truncation not explicit");
        check(second.collect(1000).toString().getBytes("UTF-8").length<=1000,"Report budget exceeded");
        check(second.collect(1)==null,"Insufficient budget not handled");
        try{UsbStartupTracking.safeEvent(row("PRIVATE_USB_SECRET",0));throw new AssertionError("Arbitrary event accepted");}catch(IllegalArgumentException expected){}
        File fixture=new File(getTargetContext().getFilesDir(),"usb-tracking-fixture.json");Files.write(fixture.toPath(),cold.toString().getBytes("UTF-8"));
        JSONObject report=SupportReports.collect(getTargetContext(),"Synthetic USB tracking fixture");
        check(report.has("usb_tracking"),"Actual serializer omitted passive pre-session evidence");
        Files.write(new File(getTargetContext().getFilesDir(),"usb-report-fixture.json").toPath(),report.toString().getBytes("UTF-8"));
        result.putString("stream","PASS: pre-detection history, exact configuration errno, attempt binding, process restart, bounded retention, report budget, privacy filtering, and actual report inclusion. No USB opens or upload.\n");
    }catch(Throwable e){code=0;result.putString("stream","FAIL: "+e+"\n");}finish(code,result);}
}
