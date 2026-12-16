// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.*;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;
import org.json.JSONObject;

/** Explicit operator workflow around original firmware collection; never an ECU client. */
public final class SecurityAccessView extends LinearLayout implements AutoCloseable {
    private static final AtomicBoolean WORKFLOW_BUSY=new AtomicBoolean();
    public static boolean workflowBusy(){return WORKFLOW_BUSY.get();}
    private static final String INTERNET_REQUIRED="Security access requires internet. OpenSAAB is contacted first; you can allow Bojer as a fallback if OpenSAAB is unavailable. It cannot be processed offline.";
    private final Activity activity;
    private boolean collection;
    private long refreshGeneration;
    public void returnedToFirmware(){refreshGeneration++;manualCollection=false;collection=false;navigator=null;manualNavigation=true;transferSeen=false;}
    private final Supplier<File> session;
    private final BooleanSupplier running;
    private BooleanSupplier firmwareRunning;
    private final Runnable stop,collect,resume;
    public interface ProcessingLifecycle {
        void stopping(File run)throws Exception;
        void imported(File run,String beforeHash,String afterHash)throws Exception;
        void failed();
        String continuationMessage();
    }
    private ProcessingLifecycle processingLifecycle;
    private String importedBeforeHash,importedAfterHash;
    public void setProcessingLifecycle(ProcessingLifecycle lifecycle){processingLifecycle=lifecycle;}
    private IntPredicate menuKey;
    private SecurityMenuNavigator navigator;
    private boolean manualNavigation,manualCollection;
    public void setMenuKey(IntPredicate key){menuKey=key;}
    public void manualNavigation(){manualNavigation=true;if(navigator!=null)navigator.cancel();}
    private final TextView message, stateLabel;
    private final LinearLayout buttons;
    private SsaState cardState=SsaState.UNAVAILABLE;
    private final Button action;
    private byte[] selectedSsa;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final AtomicBoolean polling=new AtomicBoolean();
    private volatile boolean busy,closed;
    private volatile SecurityHttpTransport activeTransport;
    private File observed;
    private boolean transferSeen,imported,navigationWaitingLogged;
    private String failure;
    private SecurityAccessStatus receipt;
    private boolean receiptCardMatches,detailsAction;
    private File receiptFile(){return new File(activity.getNoBackupFilesDir(),"security-processing-status.properties");}

    public SecurityAccessView(Activity activity,boolean collection,Supplier<File> session,
            BooleanSupplier running,Runnable stop,Runnable collect,Runnable resume){
        super(activity);this.activity=activity;this.collection=collection;this.session=session;
        this.running=running;this.firmwareRunning=running;this.stop=stop;this.collect=collect;this.resume=resume;
        manualNavigation=SecurityCollectionMode.MANUAL.equals(SecurityCollectionMode.from(activity.getIntent()));
        setOrientation(VERTICAL);
        setPadding(SessionStyle.dp(activity,10),SessionStyle.dp(activity,10),SessionStyle.dp(activity,10),SessionStyle.dp(activity,10));
        android.graphics.drawable.GradientDrawable panel=new android.graphics.drawable.GradientDrawable();
        panel.setColor(0xff152432);panel.setCornerRadius(SessionStyle.dp(activity,8));setBackground(panel);
        stateLabel=new TextView(activity);stateLabel.setTag("security-state");stateLabel.setTextSize(14);stateLabel.setTypeface(null,android.graphics.Typeface.BOLD);addView(stateLabel);
        message=new TextView(activity);message.setTag("security-message");message.setTextSize(13);message.setTextColor(0xffbdcbd8);
        LinearLayout.LayoutParams messageParams=new LinearLayout.LayoutParams(-1,-2);messageParams.topMargin=SessionStyle.dp(activity,4);addView(message,messageParams);
        buttons=new LinearLayout(activity);LinearLayout.LayoutParams buttonParams=new LinearLayout.LayoutParams(-1,SessionStyle.dp(activity,48));buttonParams.topMargin=SessionStyle.dp(activity,8);addView(buttons,buttonParams);
        action=new Button(activity);action.setTag("security-action");action.setOnClickListener(v->activate());buttons.addView(action,new LinearLayout.LayoutParams(0,-1,1));SessionStyle.row(buttons);
        Button fresh=new Button(activity);fresh.setText("Collect fresh data");fresh.setTag("security-fresh");fresh.setOnClickListener(v->confirmCollection());buttons.addView(fresh,new LinearLayout.LayoutParams(0,-1,1));SessionStyle.row(buttons);
        // Every adapter screen gets the same stopped-session reset to INIT_AUTH (NoMoreGlobal clear).
        addResetAction(()->SecurityReset.show(activity,running));
        setVisibility(GONE);
    }
    public void addResetAction(Runnable reset){
        Button clear=new Button(activity);clear.setText("Reset to INIT_AUTH");clear.setTag("security-reset");clear.setOnClickListener(v->reset.run());
        clear.setContentDescription("Reset saved security data to INIT_AUTH before a fresh collection");buttons.addView(clear,new LinearLayout.LayoutParams(0,-1,1));SessionStyle.row(buttons);
    }
    private boolean autoResume=true;
    /** Bluetooth: never reconnect automatically after import; the operator taps Continue firmware. */
    public void manualResume(){autoResume=false;}
    /** A binding may retain cleanup ownership after the firmware process has stopped. */
    public void setFirmwareRunning(BooleanSupplier active){firmwareRunning=active;}
    public boolean busy(){return busy;}
    public boolean readyToProcess(){return collection&&transferSeen&&!imported&&!busy&&seedsReady();}
    private boolean seedsReady(){try{SsaData.validateInput(selectedSsa);return true;}catch(Exception invalid){return false;}}
    public void processCollected(){if(readyToProcess())activate();}
    public boolean collecting(){return collection&&!imported;}
    /** Follow collection in this full-control session without rebooting or re-selecting menus. */
    public void collectInCurrentSession(){
        refreshGeneration++;
        observed=session.get();collection=true;manualCollection=true;manualNavigation=true;navigator=null;transferSeen=false;imported=false;failure=null;
    }
    public boolean navigating(){return collection&&!busy&&navigator!=null&&navigator.active();}
    public void refresh(){
        if(closed||busy||!polling.compareAndSet(false,true))return;
        final File run=session.get();
        final long generation=refreshGeneration;
        try{worker.execute(()->{
            String text="";
            try{if(run!=null){File f=new File(run,"screen.txt");if(!f.isFile())f=new File(run,"native-dtc-screen.txt");if(f.isFile()&&f.length()<8192)text=new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8);}}catch(IOException ignored){}
            SecurityAccessStatus saved=SecurityAccessStatus.read(receiptFile());
            VehicleIdentity identity=run==null?null:VehicleSession.read(new File(run,VehicleSession.FILE));
            try{if(identity==null||saved==null||!saved.matches(identity.vin))saved=null;}catch(Exception invalid){saved=null;}
            final SecurityAccessStatus current=saved;
            final VehicleIdentity currentIdentity=identity;
            final File selectedCard=new File(activity.getFilesDir(),"firmware/card.bin");
            // Explicit fresh collection keeps priority over an older import. Once this
            // collection imports, its historical PRE snapshot is evidence, not current data.
            SecuritySessionData processed=(!collection||imported)?SecuritySessionData.imported(run,selectedCard,identity,saved):null;
            final SecuritySessionData working=processed!=null?processed:SecuritySessionData.load(run,selectedCard,identity);
            final boolean cardMatches=current!=null&&current.ssaMatches(working.bytes);
            final String screen=text;
            final SsaState currentState=working.state;
            if(running.getAsBoolean()&&firmwareRunning.getAsBoolean()&&run!=null&&current!=null&&current.imported()&&cardMatches
                    &&!collection&&!manualCollection&&currentState==SsaState.POST_AUTH
                    &&!current.granted()&&SsaData.accessGranted(screen)){
                java.time.Instant grantedAt=java.time.Instant.now();
                try{
                    current.granted(run,grantedAt);
                    current.save(receiptFile());
                    markEvidenceGranted(current,run,grantedAt);
                    android.util.Log.i("OpenSaabSecurity","Live vehicle security access granted observed in firmware");
                }catch(Exception ignored){}
            }
            activity.runOnUiThread(()->{
                polling.set(false);if(closed||busy||session.get()!=run||generation!=refreshGeneration)return;
                if(observed!=run){if(manualCollection)collection=false;observed=run;manualCollection=false;transferSeen=false;imported=false;failure=null;
                    navigator=null;navigationWaitingLogged=false;}
                // A new native directory can appear before card preparation/VIN publication ends.
                // Missing context is pending, not a permanent cancellation for this session.
                if(collection&&!manualCollection&&!manualNavigation&&navigator==null&&run!=null){
                    if(currentIdentity==null){
                        if(!navigationWaitingLogged){android.util.Log.i("OpenSaabSecurity","GUIDED_NAV waiting_context=true");navigationWaitingLogged=true;}
                    }else{
                        VehicleIdentity target=SecurityCollectionMode.navigationIdentity(activity,currentIdentity);
                        navigator=new SecurityMenuNavigator(target);
                        boolean english=new FirmwareStore(activity.getFilesDir()).englishNavigation();
                        if(!english)navigator.cancel();
                        android.util.Log.i("OpenSaabSecurity","GUIDED_NAV ready="+navigator.active()+" year="+target.modelYear+" english="+english);
                    }
                }
                receipt=current;receiptCardMatches=cardMatches;detailsAction=false;
                cardState=currentState;selectedSsa=working.bytes;
                String age=receipt==null?"Age unknown":receipt.freshness(cardMatches,java.time.Instant.now());
                boolean accessGranted=cardState==SsaState.POST_AUTH&&receipt!=null&&receipt.granted()&&cardMatches;
                stateLabel.setText("Security status  "+cardState.label+(accessGranted?" · Access granted":cardState==SsaState.POST_AUTH?" · "+age:""));
                stateLabel.setTextColor(accessGranted?0xff7ee0a8:cardState==SsaState.POST_AUTH&&"Stale".equals(age)?0xffffd77c:cardState.color);
                boolean prompt=SsaData.needsAccess(screen,run);
                if(!collection&&run!=null&&running.getAsBoolean()&&(SsaData.collectingAccess(screen)||prompt)){
                    collectInCurrentSession();android.util.Log.i("OpenSaabSecurity","Manual security collection detected in current firmware session");
                }
                if(collection&&!transferSeen){
                    stateLabel.setText("Security status · Collecting fresh data");stateLabel.setTextColor(SsaState.PRE_AUTH.color);
                }
                if(collection&&!transferSeen&&SsaData.collectingAccess(screen)){
                    stateLabel.setText("Security status · Collecting pre-auth");stateLabel.setTextColor(SsaState.PRE_AUTH.color);
                }
                if(run!=null&&working.completed&&currentState==SsaState.PRE_AUTH){collection=true;manualCollection=true;transferSeen=true;}
                if(collection&&prompt&&running.getAsBoolean()&&seedsReady())transferSeen=true;
                if(!seedsReady())transferSeen=false;
                if(collection&&transferSeen){stateLabel.setText("Security status · Ready to process");stateLabel.setTextColor(SsaState.PRE_AUTH.color);}
                setVisibility(VISIBLE);
                imported=!collection&&!manualCollection&&cardState==SsaState.POST_AUTH&&receipt!=null&&receipt.imported()&&cardMatches;
                if(imported){showImported(receipt==null?"Security data loaded.":receipt.summary(true,running.getAsBoolean(),cardMatches));message.setOnClickListener(v->showReceipt());return;}
                if(failure!=null){show(failure,collection&&transferSeen?"Retry processing":"Retry collection");return;}
                if(!collection&&!prompt&&cardState==SsaState.POST_AUTH){showImported(cardState.explanation+("Stale".equals(age)?"\nData age is a reminder; fresh collection remains available.":""));imported=true;return;}
                if(!collection&&!prompt&&receipt!=null){
                    show(receipt.summary(receipt.sameSession(run),running.getAsBoolean(),cardMatches),"Details");
                    detailsAction=true;return;
                }
                if(!collection&&!prompt){show(cardState.explanation,"Details");detailsAction=true;return;}
                if(!collection){show("This task needs security access. Collect fresh data using the original firmware.\n\n"+INTERNET_REQUIRED,"Get security access");return;}
                if(transferSeen){show("Firmware completed security collection. Send the collected security data to OpenSAAB for processing.\n\n"+INTERNET_REQUIRED,running.getAsBoolean()?"Process security data":"Process existing data");return;}
                String hint=manualNavigation&&manualCollection?"Security collection detected in this session. Follow the firmware’s ignition-key prompts.":"Select Diagnostics → All → Get Security Access. Follow the original key-position prompts.";
                if(!manualNavigation&&navigator==null)hint="Waiting for verified vehicle details before selecting the security menu.";
                if(navigator!=null){
                    long now=SystemClock.elapsedRealtime();
                    if(running.getAsBoolean()&&menuKey!=null){Integer key=navigator.next(screen,now);if(key!=null&&menuKey.test(key))navigator.sent(now);}
                    hint=navigator.hint();
                }
                if(screen.contains("LOCK position"))hint="Follow the firmware prompt to turn the key to LOCK.";
                if(screen.contains("Remove Ignition"))hint="Follow the firmware prompt to remove the key.";
                show(hint+"\n\nInternet is needed only after collection, when you choose Process security data.","Waiting for collection");action.setEnabled(false);
            });
        });}catch(RejectedExecutionException e){polling.set(false);}
    }
    private void show(String text,String label){message.setText(text);message.setOnClickListener(null);action.setText(label);action.setEnabled(true);}
    private void showImported(String text){
        if(firmwareRunning.getAsBoolean()){
            show(text+"\nFirmware is already running. Use Done to return to its original controls.","Firmware running");action.setEnabled(false);
        }else if(running.getAsBoolean()){
            show(text+"\nWaiting for the previous session to release its adapter.","Waiting for cleanup");action.setEnabled(false);
        }else show(text,"Continue firmware");
    }
    private void showReceipt(){new AlertDialog.Builder(activity).setTitle("Security status · "+cardState.label)
        .setMessage(cardState.explanation+"\n\n"+(receipt==null?"No processing history for this vehicle. Data age is unknown.":receipt.details(running.getAsBoolean(),receiptCardMatches)))
        .setPositiveButton("Done",null).show();}
    /** Actions opens the workflow even when the startup card contains old POST-AUTH. */
    public void requestAccess(){
        if(closed||busy)return;
        if(readyToProcess()){detailsAction=false;activate();}else confirmCollection();
    }
    private void confirmCollection(){
        if(closed||busy)return;
        SecurityCollectionMode.choose(activity,mode->{
            activity.getIntent().putExtra(SecurityCollectionMode.EXTRA,mode);
            manualNavigation=SecurityCollectionMode.MANUAL.equals(mode);
            begin(false,false);
        });
    }
    private void activate(){
        if(closed||busy)return;
        if(detailsAction){showReceipt();return;}
        if(imported){if(!running.getAsBoolean())resume.run();return;}
        if(!collection||!transferSeen){
            confirmCollection();
        }else{
            new AlertDialog.Builder(activity).setTitle("Share VIN and process security data")
                .setMessage("Your VIN will be shared with OpenSAAB along with the collected 714-byte security file. It is stored privately for processing and troubleshooting, with deletion scheduled after one day. Only authorized OpenSAAB operators can access it. Contact OpenSAAB for deletion. Request outcome/timing records are kept for seven days. No processed response is archived by this service. If OpenSAAB is unavailable, Allow fallback also permits sending the same data to Bojer at sas.mysaab.info, a separate service.\n\n")
                .setNegativeButton("Cancel",null)
                .setNeutralButton("OpenSAAB only",(d,w)->begin(true,false))
                .setPositiveButton("Allow fallback",(d,w)->begin(true,true)).show();
        }
    }
    private void begin(boolean process,boolean allowFallback){
        if(!WORKFLOW_BUSY.compareAndSet(false,true))return;
        final File run=session.get();final byte[] selection=selectedSsa==null?null:selectedSsa.clone();busy=true;failure=null;action.setEnabled(false);
        SessionDiagnostics.record(run,process?SessionDiagnostics.Event.SECURITY_PROCESS_REQUESTED:SessionDiagnostics.Event.SECURITY_COLLECTION_REQUESTED);
        if(processingLifecycle!=null){
            if(process)try{processingLifecycle.stopping(run);}catch(Exception error){processingLifecycle.failed();}
            else processingLifecycle.failed();
        }
        message.setText("Closing the firmware session…");stop.run();
        worker.execute(()->{
            boolean released=false;
            try{
                long deadline=SystemClock.elapsedRealtime()+15000;
                while(running.getAsBoolean()&&SystemClock.elapsedRealtime()<deadline&&!closed)Thread.sleep(50);
                if(closed)return;
                if(running.getAsBoolean())throw new IOException("Firmware shutdown or adapter cleanup was not confirmed. Preserve the session logs before recovery.");
                if(session.get()!=run)throw new IOException("Session changed; collect again.");
                if(!process){WORKFLOW_BUSY.set(false);released=true;activity.runOnUiThread(()->{busy=false;if(!closed)collect.run();});return;}
                if(run==null)throw new IOException("No collected session");
                try(FirmwareGate.Lease lease=FirmwareGate.change()){process(run,allowFallback,selection);}
                if(processingLifecycle!=null)processingLifecycle.imported(run,importedBeforeHash,importedAfterHash);
                SessionDiagnostics.record(run,SessionDiagnostics.Event.SECURITY_IMPORTED);
                // Release the image lease and workflow gate before the new emulator opens the card.
                WORKFLOW_BUSY.set(false);released=true;
                activity.runOnUiThread(()->{
                    refreshGeneration++;busy=false;manualCollection=false;collection=false;transferSeen=false;navigator=null;imported=true;
                    if(!closed&&session.get()==run){
                        if(autoResume){
                            SessionDiagnostics.record(run,SessionDiagnostics.Event.RESTART_REQUESTED);
                            show("[POST-AUTH] — restarting firmware…","Restarting firmware");action.setEnabled(false);
                            android.widget.Toast.makeText(activity,"[POST-AUTH] — restarting firmware",android.widget.Toast.LENGTH_LONG).show();
                            resume.run();
                        }else show(processingLifecycle==null?"[POST-AUTH] Security data imported. Tap Continue firmware to reconnect and return to the original firmware in Full session. The VIN is checked again.":processingLifecycle.continuationMessage(),"Continue firmware");
                    }
                });
            }catch(Exception e){
                if(processingLifecycle!=null)processingLifecycle.failed();
                SupportReports.recordError(activity,e,false);
                String reason=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
                android.util.Log.w("OpenSaabSecurity","Security workflow stopped: "+reason);
                activity.runOnUiThread(()->{busy=false;failure=reason;if(!closed){show(reason,process?"Retry processing":"Retry collection");}});
            }finally{if(!released)WORKFLOW_BUSY.set(false);}
        });
    }
    private void process(File run,boolean allowFallback,byte[] selection)throws Exception{
        VehicleIdentity identity=VehicleSession.read(new File(run,VehicleSession.FILE));
        if(identity==null)throw new IOException("No verified vehicle identity; collect again.");
        SecurityAccessStatus attempt=new SecurityAccessStatus(identity.vin,SecurityAccessStatus.sessionId(run),java.time.Instant.now());
        attempt.save(receiptFile());
        try{processAttempt(run,allowFallback,identity,attempt,selection);}
        catch(Exception failure){
            attempt.failed(java.time.Instant.now());
            try{attempt.save(receiptFile());}catch(Exception persistence){failure.addSuppressed(persistence);}
            throw failure;
        }
    }
    private void processAttempt(File run,boolean allowFallback,VehicleIdentity identity,SecurityAccessStatus attempt,byte[] selection)throws Exception{
        SecurityAuthorization.bearer(activity);
        File card=new File(activity.getFilesDir(),"firmware/card.bin");
        byte[] input=SecuritySessionData.processingInput(run,card,identity,selection);
        byte[] before=SecurityCollectionCard.beforeImport(run);
        attempt.collected(java.time.Instant.now());attempt.save(receiptFile());
        String originalHash=SsaCardImport.hash(card);
        File evidence=new File(run,"security-api-"+UUID.randomUUID());if(!evidence.mkdir())throw new IOException("Cannot save security evidence");
        Files.write(new File(evidence,"pre-auth.bin").toPath(),input);
        JSONObject request=new JSONObject().put("REQUEST_VERSION",1).put("SSA_DATA",Base64.getEncoder().encodeToString(input));
        byte[] payload=request.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(new File(evidence,"request.json").toPath(),payload);
        SecurityApiClient.Result result=SecurityApiClient.process(payload,allowFallback,
            ()->closed||session.get()!=run,this::postSecurityData);
        byte[] raw=result.body;
        Files.write(new File(evidence,"response.json").toPath(),raw);
        JSONObject reply=new JSONObject(new String(raw,StandardCharsets.UTF_8));
        byte[] after=Base64.getDecoder().decode(reply.getString("SSA_DATA"));SsaData.validateReply(input,after);
        attempt.processed(SecurityApiClient.FALLBACK.equals(result.endpoint)?"Bojer":"OpenSAAB",reply.optString("request_id",""),java.time.Instant.now());
        attempt.save(receiptFile());
        Files.write(new File(evidence,"post-auth.bin").toPath(),after);
        // Only the original guest SSA data region changes, with a verified backup.
        SecurityAuthorization.bearer(activity);
        String updatedHash=SsaCardImport.apply(card,before,after,originalHash,evidence,
            ()->!closed&&!running.getAsBoolean()&&session.get()==run);
        importedBeforeHash=originalHash;importedAfterHash=updatedHash;
        File resultFile=new File(evidence,"result.json");
        try{
            Path base=activity.getFilesDir().toPath().toRealPath();
            Path rel=base.relativize(resultFile.getParentFile().toPath().toRealPath()).resolve("result.json");
            attempt.evidenceResult(rel.toString());
        }catch(Exception ignored){}
        attempt.imported(after,java.time.Instant.now());attempt.save(receiptFile());
        JSONObject report=new JSONObject().put("started_utc",attempt.data.getProperty("started_utc"))
            .put("server_reply_validated_utc",attempt.data.getProperty("processed_utc"))
            .put("imported_utc",attempt.data.getProperty("imported_utc"))
            .put("request_id",attempt.data.getProperty("request_id",""))
            .put("vehicle_access_granted_utc",JSONObject.NULL)
            .put("status","security_data_imported").put("endpoint",result.endpoint)
            .put("fallback_allowed",allowFallback).put("fallback_reason",result.fallbackReason).put("bytes",SsaData.SIZE)
            .put("source_session",run.getName()).put("original_card_sha256",originalHash).put("working_card_sha256",updatedHash)
            .put("ssa_input_sha256",sha(input)).put("ssa_output_sha256",sha(after)).put("vehicle_access_verified",false);
        Files.write(resultFile.toPath(),report.toString(2).getBytes(StandardCharsets.UTF_8));
    }
    private void markEvidenceGranted(SecurityAccessStatus status,File run,java.time.Instant grantedAt){
        String rel=status.data.getProperty("evidence_result","");
        if(rel.isEmpty()||rel.contains("..")||rel.startsWith("/"))return;
        try{
            File base=activity.getFilesDir().getCanonicalFile();
            File target=new File(base,rel).getCanonicalFile();
            if(!target.getPath().startsWith(base.getPath()+File.separator)||!target.isFile()||target.length()>32768)return;
            JSONObject report=new JSONObject(new String(Files.readAllBytes(target.toPath()),StandardCharsets.UTF_8));
            report.put("vehicle_access_granted_utc",grantedAt.toString());
            report.put("vehicle_access_verified",true);
            report.put("vehicle_access_session",SecurityAccessStatus.sessionId(run));
            report.put("status","vehicle_access_granted");
            File tmp=new File(target.getParentFile(),target.getName()+".tmp");
            try(FileOutputStream out=new FileOutputStream(tmp)){
                out.write(report.toString(2).getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }catch(Exception ignored){}
    }
    private SecurityApiClient.Response postSecurityData(String endpoint,byte[] payload)throws IOException{
        SecurityHttpTransport transport=new SecurityHttpTransport(activity,()->closed,text->activity.runOnUiThread(()->{if(!closed)message.setText(text);}));
        activeTransport=transport;
        try{return transport.post(endpoint,payload);}finally{activeTransport=null;}
    }
    private static byte[] readBounded(File file,int maximum)throws IOException{
        try(InputStream in=new FileInputStream(file)){return bounded(in,maximum);}
    }
    private static byte[] bounded(InputStream in,int maximum)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
        while((n=in.read(b))!=-1){if(out.size()+n>maximum)throw new IOException("Unexpected file/response size");out.write(b,0,n);}return out.toByteArray();
    }
    private static String sha(byte[] bytes)throws Exception{
        StringBuilder s=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(bytes))s.append(String.format(Locale.ROOT,"%02x",b&255));return s.toString();
    }
    @Override public void close(){closed=true;if(processingLifecycle!=null)processingLifecycle.failed();SecurityHttpTransport active=activeTransport;if(active!=null)active.disconnectActive();worker.shutdown();}
}
