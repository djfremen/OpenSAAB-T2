// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Direct Chipsoft USB transport for identity, receive capture and original firmware. */
public final class ChipsoftUsbActivity extends Activity {
    volatile ConnectionAttempt connectionAttempt;
    Button reportConnection;
    TextView vinSummary,modeLabel,adapterSummary;
    String adapterVersion;
    volatile VehicleIdentity vehicle;
    volatile long vehicleGeneration;
    Runnable pendingVehicleStart;
    boolean onlineDetails;
    final Object identityLock=new Object();
    AlertDialog vehicleStartPrompt;
    private volatile java.lang.Process mcpProcess;
    private final AndroidMcp.Owner mcpOwner=new AndroidMcpSession(()->this.nativeDirectory,()->this.running.get(),()->!this.nativeStop.pending()&&!this.cancelled&&!this.keyPending.get()&&this.nativeDirectory!=null&&!new File(this.nativeDirectory,"native-key.txt").exists(),()->this.mcpProcess!=null&&this.mcpProcess.isAlive(),this::sendMenuKey,this::stop,"chipsoft");
    NativeLcdPump lcdPump;
    EmulatorHealthMonitor health;
    SecurityAccessView securityAccess;
    FirmwareMenuController menuShortcut;
    SessionWorkspace workspace;
    Tech2Controls controls;
    LinearLayout sessionDetails;
    Button launchFirmware;
    DtcReportView dtcReport;
    final java.util.concurrent.ExecutorService keyWorker=java.util.concurrent.Executors.newSingleThreadExecutor(r->new Thread(r,"chipsoft-keys"));
    final AtomicBoolean keyPending=new AtomicBoolean();
    IgnitionStatusView ignitionStatus;
    UsbManager manager; UsbDevice selected; TextView status,console;
    final AtomicBoolean running=new AtomicBoolean();
    final ChipsoftNativeStopGate nativeStop=new ChipsoftNativeStopGate();
    volatile boolean sessionCleanupConfirmed;
    boolean dtcRead;
    TextView engineCodes;
    Button continueDiagnostics;
    boolean fullNative,keyStatus,audible,seeds,vinCheck,symbolOnly,nativeFirmware,receiveTest;volatile File nativeDirectory;ImageView nativeLcd;final Handler lcdHandler=new Handler(Looper.getMainLooper());volatile boolean cancelled;
    // Set when Security Access processing closes the firmware on purpose; its non-zero exit is expected.
    volatile boolean securityHandoff; boolean pending,foreground;
    volatile ServerSocket server; volatile Socket client;
    volatile boolean unexpectedDisconnect;
    private volatile PolicyBlock pausedProgramming;
    final RequestGate requests=new RequestGate(); String permission;long permissionEpoch;
    final BroadcastReceiver receiver=new BroadcastReceiver(){
        public void onReceive(Context c,Intent i){
            if(permission.equals(i.getAction())){
                long epoch=i.getLongExtra("epoch",-1);if(!requests.pending(epoch))return;
                UsbDevice current=selected==null?null:manager.getDeviceList().get(selected.getDeviceName());
                if(current!=null && manager.hasPermission(current)){
                    if(foreground){pending=false;start(current,epoch);}
                    else log("USB permission granted; waiting for app to resume");
                }else {pending=false;requests.cancel();connectionFailure(ConnectionAttempt.Reason.PERMISSION_DENIED);log("USB permission denied; tap Identify to retry.");}
            }else if(UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction())){
                UsbDevice d=i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if(selected!=null && selected.equals(d)){adapterDisconnected();}
            }
        }
    };
    public void onCreate(Bundle state){
        super.onCreate(state);dtcRead=getIntent().getBooleanExtra("dtc_read",false);fullNative=getIntent().getBooleanExtra("full_native",false);keyStatus=getIntent().getBooleanExtra("key_status",false);audible=getIntent().getBooleanExtra("audible",false);seeds=getIntent().getBooleanExtra("native_seeds",false);if((fullNative?1:0)+(keyStatus?1:0)+(seeds?1:0)+(audible?1:0)+(getIntent().getBooleanExtra("symbol_only",false)?1:0)>1){finish();return;}getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);vinCheck=getIntent().getBooleanExtra("vin_check",false);symbolOnly=getIntent().getBooleanExtra("symbol_only",false);nativeFirmware=fullNative || keyStatus || audible || seeds || symbolOnly || getIntent().getBooleanExtra("native_firmware",false);if(dtcRead && (vinCheck || nativeFirmware)){finish();return;}receiveTest=dtcRead || vinCheck || nativeFirmware || getIntent().getBooleanExtra("receive_test",false);manager=(UsbManager)getSystemService(USB_SERVICE);permission=getPackageName()+".CHIPSOFT_USB_PERMISSION";
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(12,12,12,12);root.setBackgroundColor(0xff101922);
        root.setOnApplyWindowInsetsListener((v,i)->{v.setPadding(SessionStyle.dp(this,12),i.getSystemWindowInsetTop()+SessionStyle.dp(this,8),SessionStyle.dp(this,12),i.getSystemWindowInsetBottom()+SessionStyle.dp(this,8));return i;});
        root.addView(new BrandHeader(this,"OpenSAAB T2 · Chipsoft"));
        if(nativeFirmware){
            modeLabel=new TextView(this);modeLabel.setTag(SessionModeBadge.TAG);applyModeLabel();
            root.addView(modeLabel);
        }
        TextView appIdentity=new TextView(this);appIdentity.setText(AppUpdates.identity(this));root.addView(appIdentity);
        status=new TextView(this);status.setMaxLines(2);status.setEllipsize(android.text.TextUtils.TruncateAt.END);status.setText(fullNative?"Original Tech2 + CANdi · Full native control":keyStatus?"Original firmware · CIM key-status diagnostic test":vinCheck?"Read VIN / model year · startup discovery":audible?"Original firmware · BCM audible reminder":symbolOnly?"Original firmware · BCM Symbol Only operation":seeds?"Original firmware · collect security data":nativeFirmware?"Original Tech2 + CANdi · Chipsoft · read-only":receiveTest?"Raw P-bus / I-bus receive test · no diagnostic requests":"Identify adapter · no vehicle commands");root.addView(status);
        TextView coverage=new TextView(this);coverage.setText(VehicleCoverage.CHIPSOFT);root.addView(coverage);
        adapterSummary=new TextView(this);adapterSummary.setTextSize(14);adapterSummary.setText("Chipsoft Pro firmware: not detected");root.addView(adapterSummary);
        if(dtcRead || vinCheck || nativeFirmware){vinSummary=new TextView(this);vinSummary.setTextSize(14);vinSummary.setTextIsSelectable(true);vinSummary.setText("VIN: connect to identify vehicle");root.addView(vinSummary);}
        if(nativeFirmware){ignitionStatus=new IgnitionStatusView(this);root.addView(ignitionStatus);}
        LinearLayout actions=new LinearLayout(this);root.addView(actions,new LinearLayout.LayoutParams(-1,SessionStyle.dp(this,56)));
        Button identify=new Button(this);identify.setText(dtcRead?"Read engine codes — HS-CAN":vinCheck?"Read vehicle VIN":nativeFirmware?"Connect and start":receiveTest?"Receive P-bus / I-bus · 8 seconds":"Identify connected Chipsoft");identify.setOnClickListener(v->requestVehicleStart());actions.addView(identify,new LinearLayout.LayoutParams(0,-2,1));
        Button stop=new Button(this);stop.setText("Stop USB");stop.setOnClickListener(v->stop());actions.addView(stop,new LinearLayout.LayoutParams(0,-2,1));
        Button back=new Button(this);back.setText("Back");back.setOnClickListener(v->{stop();finish();});actions.addView(back,new LinearLayout.LayoutParams(0,-2,1));
        SessionStyle.row(actions);SessionStyle.button(identify,true);
        reportConnection=new Button(this);reportConnection.setText("Report connection problem");reportConnection.setVisibility(android.view.View.GONE);
        reportConnection.setOnClickListener(v->{if(running.get()){status.setText("Waiting for USB cleanup — try again shortly");return;}startActivity(new Intent(this,SupportReportActivity.class));});root.addView(reportConnection);
        if(fullNative||seeds){
            securityAccess=new SecurityAccessView(this,seeds,()->nativeDirectory,()->running.get(),this::stopForSecurityHandoff,
                ()->openSecuritySession(true),this::resumeSecurityFirmware);
            securityAccess.setMenuKey(this::sendMenuKey);
            root.addView(securityAccess);

        }
        if(nativeFirmware){
            FirmwareMenuNavigator.Target target=FirmwareMenuNavigator.Target.fromShortcut(getIntent().getStringExtra("menu_shortcut"));
            menuShortcut=new FirmwareMenuController(this,target,()->nativeDirectory,()->foreground&&running.get()&&!cancelled,this::sendMenuKey);
            root.addView(menuShortcut);
            dtcReport=new DtcReportView(this,"chipsoft",()->nativeDirectory);root.addView(dtcReport);
            nativeLcd=new ImageView(this);nativeLcd.setContentDescription("Original Tech2 firmware LCD");
            health=new EmulatorHealthMonitor(this,this::stop);
            lcdPump=new NativeLcdPump(frame->{if(frame!=null){if(!running.get()||cancelled)return;health.frame();if(controls!=null)controls.showFirstUseGuide();}if(frame==null)nativeLcd.setImageDrawable(null);else nativeLcd.setImageBitmap(frame);});
            lcdHandler.postDelayed(new Runnable(){public void run(){if(securityAccess!=null)securityAccess.refresh();if(menuShortcut!=null)menuShortcut.refresh();if(ignitionStatus!=null)ignitionStatus.refresh(nativeDirectory,running.get() && !cancelled);updateWorkspace();if(!isFinishing())lcdHandler.postDelayed(this,(securityAccess!=null&&securityAccess.navigating())||(menuShortcut!=null&&menuShortcut.active())?100:1000);}},1000);
        }
        if(dtcRead){
            status.setText("Startup check · VIN and Trionic 8 engine codes · HS-CAN");
            continueDiagnostics=new Button(this);continueDiagnostics.setText("Continue to diagnostic menus");continueDiagnostics.setEnabled(false);
            continueDiagnostics.setOnClickListener(v->{
                if(running.get() || cancelled || vehicle==null)return;
                boolean restricted=getSharedPreferences("adapter_settings",MODE_PRIVATE).getBoolean("chipsoft_restricted",false);
                Intent next=new Intent(this,ChipsoftUsbActivity.class).putExtra(restricted?"native_firmware":"full_native",true).putExtra("auto_start",true);
                if(selected!=null)next.putExtra("usb_device_name",selected.getDeviceName());
                startActivity(next);finish();
            });root.addView(continueDiagnostics);
            Button saved=new Button(this);saved.setText("Saved DTC reports");saved.setOnClickListener(v->DtcReportView.showSavedReports(this));root.addView(saved);
        }
        ScrollView scroll=new ScrollView(this);console=new TextView(this);console.setTextSize(13);console.setTypeface(android.graphics.Typeface.MONOSPACE);scroll.addView(console);
        if(nativeFirmware){
            root.removeViewAt(0);root.removeView(actions);actions.removeAllViews();
            sessionDetails=root;SessionStyle.stack(sessionDetails);sessionDetails.setPadding(0,0,0,0);sessionDetails.setOnApplyWindowInsetsListener(null);
            controls=new Tech2Controls(this,nativeLcd,scroll,code->{AndroidMcp.manual();if(menuShortcut!=null)menuShortcut.cancel();if(securityAccess!=null)securityAccess.manualNavigation();nativeKey(String.format(java.util.Locale.ROOT,"0x%02x",code));});
            controls.setActions(this::showActions);
            workspace=new SessionWorkspace(this,AppBuildProfile.programName(this)+" · Chipsoft",controls,this::showAppMenu,()->SessionSheet.show(this,"Vehicle and security details",sessionDetails));
            launchFirmware=identify;workspace.addLaunch(identify);updateWorkspace();setContentView(workspace);
        }else{
            if(dtcRead){engineCodes=new TextView(this);engineCodes.setTextSize(16);engineCodes.setTextIsSelectable(true);engineCodes.setText("Connect Chipsoft to the powered Trionic 8 ECM. Reads current/history engine codes over HS-CAN; does not clear codes.");scroll.removeAllViews();scroll.addView(engineCodes);}
            root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));SessionStyle.stack(root);setContentView(root);
        }
        IntentFilter f=new IntentFilter(permission);f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if(Build.VERSION.SDK_INT>=33)registerReceiver(receiver,f,Context.RECEIVER_NOT_EXPORTED);else registerReceiver(receiver,f);
        if(state==null && getIntent().getBooleanExtra("auto_start",false))new Handler(Looper.getMainLooper()).post(this::requestVehicleStart);
    }
    void runShortcut(FirmwareMenuNavigator.Target target){
            if(target==FirmwareMenuNavigator.Target.SECURITY&&securityAccess!=null&&securityAccess.readyToProcess()){securityAccess.processCollected();return;}
            if(!running.get()||nativeDirectory==null||cancelled||nativeStop.pending()){status.setText("Start firmware before choosing a shortcut");Toast.makeText(this,"Start firmware before choosing a shortcut",Toast.LENGTH_LONG).show();return;}
            if(securityAccess!=null&&(securityAccess.busy()||securityAccess.collecting())){
                Toast.makeText(this,"Finish security collection first; the firmware controls remain available",Toast.LENGTH_LONG).show();return;
            }
            if(!fullNative&&(target==FirmwareMenuNavigator.Target.SECURITY||target==FirmwareMenuNavigator.Target.CLEAR_DTC)){
                Toast.makeText(this,"This connection is read-only. Start a full-control session for this task.",Toast.LENGTH_LONG).show();return;
            }
            if(securityAccess!=null)securityAccess.manualNavigation();
            menuShortcut.select(target);
    }
    void updateWorkspace(){
        if(workspace==null)return;
        if(keyStatus)workspace.mode("KEY-STATUS TEST · Ignition key check only",false);
        else if(symbolOnly||audible)workspace.mode("BCM REMINDER OPERATION · One original reset only",true);
        else workspace.mode(seeds?SessionModes.Mode.SEEDS:fullNative?SessionModes.Mode.FULL:SessionModes.Mode.READ,false,true);
        String heading=vehicle==null?"Chipsoft · no vehicle identified":(running.get()?"Vehicle · ":"Last vehicle · ")+vehicle.modelYear+" · "+vehicle.platform;
        String security="";
        if(securityAccess!=null){TextView state=securityAccess.findViewWithTag("security-state");security=securityAccess.busy()?"Security: processing · details":state.getText().toString();}
        String progress=menuShortcut!=null&&menuShortcut.active()?menuShortcut.getText().toString():running.get()?"Session active · details":"Session stopped · details";
        workspace.summary(running.get()?heading+"\n"+(security.isEmpty()?progress:security+"\n"+progress):status.getText()+"\n"+heading+(security.isEmpty()?"":"\n"+security));
        launchFirmware.setVisibility(running.get()?android.view.View.GONE:android.view.View.VISIBLE);
    }
    public Dialog showActions(){
        return new SessionSheet.Menu(this)
            .add(securityAccess!=null&&securityAccess.readyToProcess()?"Process security data":"Get security access",()->{if(securityAccess!=null)securityAccess.requestAccess();else runShortcut(FirmwareMenuNavigator.Target.SECURITY);})
            .add("ECU information",()->runShortcut(FirmwareMenuNavigator.Target.ECU_INFO))
            .add("Original menus",()->{if(menuShortcut!=null)menuShortcut.cancel();})
            .add("Read engine codes — HS-CAN",this::openEngineCodes)
            .add("Read DTC",()->runShortcut(FirmwareMenuNavigator.Target.READ_DTC))
            .add("Clear DTC",()->SessionSheet.confirmClear(this,()->runShortcut(FirmwareMenuNavigator.Target.CLEAR_DTC)))
            .add("Engine Data",()->runShortcut(FirmwareMenuNavigator.Target.ENGINE_DATA))
            .add("Saved DTC reports",()->DtcReportView.showSavedReports(this))
            .add("Vehicle and security details",()->SessionSheet.show(this,"Vehicle and security details",sessionDetails))
            .add(workspace.expanded()?"Show header":"Expand screen",workspace::toggleExpanded)
            .add("App menu",this::showAppMenu).show("Actions");
    }
    void openEngineCodes(){
        if(SecurityAccessView.workflowBusy()){Toast.makeText(this,"Finish the current security task first",Toast.LENGTH_LONG).show();return;}
        stop();
        final long until=SystemClock.elapsedRealtime()+10000;
        lcdHandler.post(new Runnable(){public void run(){
            if(isFinishing()||isDestroyed()||!foreground)return;
            if(running.get()){
                if(SystemClock.elapsedRealtime()<until)lcdHandler.postDelayed(this,100);
                else Toast.makeText(ChipsoftUsbActivity.this,"USB is still closing. Retry when the session stops.",Toast.LENGTH_LONG).show();
                return;
            }
            Intent next=new Intent(ChipsoftUsbActivity.this,ChipsoftUsbActivity.class).putExtra("dtc_read",true).putExtra("auto_start",true);
            if(selected!=null)next.putExtra("usb_device_name",selected.getDeviceName());
            startActivity(next);finish();
        }});
    }
    void showAppMenu(){
        SessionSheet.Menu menu=new SessionSheet.Menu(this);
        menu.add("AI control (MCP)",()->AndroidMcp.show(this));
        if(running.get())menu.add("Stop emulation / USB",this::stop);
        menu.add("Return to home",()->{stop();finish();})
            .add("Firmware selection",()->{if(idleTool())startActivity(new Intent(this,FirmwareActivity.class));})
            .add("Preferences",controls::showPreferences)
            .add("Adapter & advanced tools",()->AdvancedFeatures.show(this,()->running.get()))
            .add("Report issue",()->{if(idleTool())startActivity(new Intent(this,SupportReportActivity.class));})
            .add("Console",controls::showConsole)
            .add("Check for updates",()->{if(idleTool())AppUpdates.show(this);})
            .add("About / Support",()->{if(idleTool())ProjectSupport.show(this);})
            .add("Firmware controls help",controls::showHelp).show("App menu");
    }
    boolean idleTool(){
        if(!running.get()&&!FirmwareGate.busy()&&!SecurityAccessView.workflowBusy())return true;
        Toast.makeText(this,"Stop the current session before opening this tool",Toast.LENGTH_LONG).show();return false;
    }
    boolean sendMenuKey(int code){
        File run=nativeDirectory;
        if(!foreground||!running.get()||cancelled||nativeStop.pending()||run==null||keyPending.get()||new File(run,"native-key.txt").exists())return false;
        nativeKey(String.format(java.util.Locale.ROOT,"0x%02x",code));return true;
    }
    void openSecuritySession(boolean collect){
        if(running.get())return;
        Intent next=new Intent(this,ChipsoftUsbActivity.class).putExtra(collect?"native_seeds":"full_native",true).putExtra("auto_start",true).putExtra(SecurityCollectionMode.EXTRA,SecurityCollectionMode.from(getIntent())).putExtra(SecurityCollectionMode.PLATFORM_EXTRA,getIntent().getStringExtra(SecurityCollectionMode.PLATFORM_EXTRA));
        if(selected!=null)next.putExtra("usb_device_name",selected.getDeviceName());
        startActivity(next);finish();
    }
    /** Same adapter, new Full-session screen; the vehicle VIN is identified again. */
    void restartInFullSession(){
        if(running.get()){Toast.makeText(this,"USB is still closing. Retry when the session stops.",Toast.LENGTH_LONG).show();return;}
        getSharedPreferences("adapter_settings",MODE_PRIVATE).edit().putBoolean("chipsoft_restricted",false).apply();
        Intent next=new Intent(this,ChipsoftUsbActivity.class).putExtra("full_native",true).putExtra("auto_start",true)
            .putExtra(SecurityCollectionMode.EXTRA,SecurityCollectionMode.from(getIntent())).putExtra(SecurityCollectionMode.PLATFORM_EXTRA,getIntent().getStringExtra(SecurityCollectionMode.PLATFORM_EXTRA));
        if(selected!=null)next.putExtra("usb_device_name",selected.getDeviceName());
        startActivity(next);finish();
    }
    void applyModeLabel(){
        if(modeLabel==null)return;
        if(keyStatus)SessionModeBadge.applyCustom(modeLabel,"KEY-STATUS TEST · Ignition key check only",false);
        else if(symbolOnly||audible)SessionModeBadge.applyCustom(modeLabel,"BCM REMINDER OPERATION · One original reset only",true);
        else SessionModeBadge.apply(modeLabel,fullNative?SessionModes.Mode.FULL:seeds?SessionModes.Mode.SEEDS:SessionModes.Mode.READ,false);
    }
    void resumeSecurityFirmware(){
        if(running.get()||isFinishing()||isDestroyed())return;
        if(cancelled||!sessionCleanupConfirmed){
            status.setText("Security data imported · previous Chipsoft cleanup not confirmed");
            if(foreground)new AlertDialog.Builder(this).setTitle("Connect again in Full session?")
                .setMessage("The previous session cannot be continued. Start a new Full session and identify the VIN again. Vehicle changes are possible; follow the original confirmations. If the adapter stays busy, reconnect it first.")
                .setNegativeButton("Not now",null).setPositiveButton("Connect in Full session",(d,w)->restartInFullSession()).show();
            return;
        }
        final UsbDevice device=selected;
        final VehicleIdentity identity=vehicle;
        final long generation=vehicleGeneration;
        if(device==null||identity==null){status.setText("Security access ready · reconnect your adapter to continue");return;}
        Runnable restart=()->{
            if(cancelled||generation!=vehicleGeneration||running.get()||isFinishing()||isDestroyed())return;
            if(FirmwareGate.sessionActive()||SecurityAccessView.workflowBusy()){
                status.setText("Security access ready · firmware is busy. Tap Return to firmware to retry");return;
            }
            UsbDevice attached=manager.getDeviceList().get(device.getDeviceName());
            if(attached==null||attached.getDeviceId()!=device.getDeviceId()||!manager.hasPermission(attached)){
                status.setText("Security access ready · reconnect your adapter to continue");return;
            }
            // Continue this identified connection without another VIN/start dialog.
            seeds=false;fullNative=true;
            getIntent().removeExtra("native_seeds");getIntent().putExtra("full_native",true);
            securityAccess.returnedToFirmware();
            applyModeLabel();if(workspace!=null)workspace.mode(SessionModes.Mode.FULL,false,true);
            adapterVersion=null;adapterSummary.setText("Chipsoft Pro firmware: not detected");
            connectionAttempt=new ConnectionAttempt(this,ConnectionAttempt.Adapter.CHIPSOFT);
            connectionAttempt.device(attached.getVendorId(),attached.getProductId());
            reportConnection.setVisibility(android.view.View.GONE);
            nativeDirectory=null;lcdPump.setDirectory(null);nativeLcd.setImageDrawable(null);
            status.setText("Security access ready · restarting firmware…");
            startIdentified(attached,identity,generation);
        };
        if(foreground)restart.run();
        else {pendingVehicleStart=restart;status.setText("Security access ready · firmware will restart when you return");}
    }
    void log(String s){android.util.Log.i("OpenSaabChipsoft",s);runOnUiThread(()->{if(console.length()>24000)console.setText("");console.append(s+"\n");if(s.startsWith("NATIVE_SESSION"))status.setText(audible?"Original firmware · BCM audible reminder":symbolOnly?"Original firmware · BCM Symbol Only operation":"Original firmware active · direct Chipsoft USB");else if(s.startsWith("USB_CLOSED"))status.setText(s.contains("cleanup_ok=true")?"Session ended · USB released":"Session ended · check cleanup log");else if(!s.startsWith("NATIVE_USB_TX"))status.setText(s);});}
    void adapterDisconnected(){
        unexpectedDisconnect=true;connectionFailure(ConnectionAttempt.Reason.DISCONNECTED);
        log("Chipsoft disconnected · last firmware screen retained in session evidence");stop();
        status.setText("Chipsoft disconnected · operation interrupted; last screen saved");updateWorkspace();
    }
    void connectionFailure(ConnectionAttempt.Reason reason){
        ConnectionAttempt attempt=connectionAttempt;
        if(attempt!=null)attempt.finish(ConnectionAttempt.Outcome.FAILED,reason);
        showConnectionReport();
    }
    void showConnectionReport(){runOnUiThread(()->{if(!isFinishing() && reportConnection!=null)reportConnection.setVisibility(android.view.View.VISIBLE);});}
    void requestVehicleStart(){
        if(continueDiagnostics!=null)continueDiagnostics.setEnabled(false);
        if(running.get()||pending||(vehicleStartPrompt!=null&&vehicleStartPrompt.isShowing()))return;
        if(!vinCheck&&!nativeFirmware&&!dtcRead){discover();return;}
        LinearLayout prompt=new LinearLayout(this);prompt.setOrientation(LinearLayout.VERTICAL);int pad=SessionStyle.dp(this,20);prompt.setPadding(pad,pad,pad,0);
        TextView instructions=new TextView(this);instructions.setText(dtcRead?"Power the bench ECM or turn the vehicle ignition ON. OpenSAAB will read a fresh VIN, then current/history Trionic 8 engine codes over HS-CAN. Codes will not be cleared.":"Connect the adapter and turn the ignition key to ON (dashboard lights on; engine does not need to run). ACC/accessory is not enough. A fresh VIN will be read before firmware starts.");prompt.addView(instructions);
        CheckBox details=new CheckBox(this);details.setText("Look up engine and color online (optional)");details.setChecked(getSharedPreferences("adapter_settings",MODE_PRIVATE).getBoolean("online_vehicle_details",false));prompt.addView(details);
        TextView disclosure=new TextView(this);disclosure.setText("If selected, your VIN is sent to OpenSAAB and its vehicle-data provider. Details load in the background; diagnostics do not wait for internet.");prompt.addView(disclosure);
        vehicleStartPrompt=new AlertDialog.Builder(this).setTitle("Turn the key to ON").setView(prompt)
            .setNegativeButton("Cancel",null).setPositiveButton(dtcRead?"Read engine codes":nativeFirmware?"Key is ON · Connect and start":"Key is ON · Read VIN",(d,w)->{
                onlineDetails=details.isChecked();getSharedPreferences("adapter_settings",MODE_PRIVATE).edit().putBoolean("online_vehicle_details",onlineDetails).apply();discover();
            }).show();
    }

    void discover(){
        if(dtcRead && FirmwareGate.sessionActive()){log("Stop the other session before reading engine codes");return;}
        if(FirmwareGate.busy()){log("Finish firmware installation first");return;}
        if(nativeFirmware){String missing=new FirmwareStore(getFilesDir()).missing();if(!missing.isEmpty()){log("Firmware setup needed: "+missing);startActivity(new Intent(this,FirmwareActivity.class));return;}}
        if(SecurityAccessView.workflowBusy()){log("Finish security processing before starting another session");return;}
        if(!foreground || running.get() || pending)return;selected=null;vehicle=null;pendingVehicleStart=null;vehicleGeneration++;nativeDirectory=null;
        adapterVersion=null;adapterSummary.setText("Chipsoft Pro firmware: not detected");
        connectionAttempt=new ConnectionAttempt(this,ConnectionAttempt.Adapter.CHIPSOFT);reportConnection.setVisibility(android.view.View.GONE);
        if(lcdPump!=null){lcdPump.setDirectory(null);nativeLcd.setImageDrawable(null);}
        if(vinSummary!=null)vinSummary.setText("VIN: waiting for adapter");
        String chosenPath=getIntent().getStringExtra("usb_device_name");
        for(UsbDevice d:manager.getDeviceList().values())if((chosenPath==null || chosenPath.equals(d.getDeviceName())) && ChipsoftProfile.PROFILE.matches(d.getVendorId(),d.getProductId())){if(selected!=null){selected=null;connectionFailure(ConnectionAttempt.Reason.MULTIPLE_ADAPTERS);log("Multiple candidates; connect one Chipsoft.");return;}selected=d;}
        if(selected==null){connectionFailure(ConnectionAttempt.Reason.NO_ADAPTER);log("Chipsoft not detected; no session opened.");return;}
        connectionAttempt.device(selected.getVendorId(),selected.getProductId());connectionAttempt.stage(ConnectionAttempt.Stage.PERMISSION);
        long epoch=requests.begin();if(manager.hasPermission(selected))start(selected,epoch);
        else {pending=true;permissionEpoch=epoch;Intent i=new Intent(permission).setPackage(getPackageName()).putExtra("epoch",epoch);manager.requestPermission(selected,PendingIntent.getBroadcast(this,(int)epoch,i,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT));log("Waiting for Android USB permission");}
    }
    void start(UsbDevice d,long epoch){if(!foreground || !requests.consume(epoch) || !running.compareAndSet(false,true))return;cancelled=false;mcpProcess=null;nativeDirectory=null;nativeStop.reset();sessionCleanupConfirmed=false;securityHandoff=false;unexpectedDisconnect=false;pausedProgramming=null;long generation=vehicleGeneration;
        if(vinSummary!=null)vinSummary.setText("Reading VIN from vehicle…");
        if(engineCodes!=null)engineCodes.setText("Reading fresh VIN, then engine codes…");
        new Thread(()->probe(d,nativeFirmware || dtcRead,null,generation),"chipsoft-usb").start();}
    void probe(UsbDevice d,boolean identifyFirst,VehicleIdentity identity,long generation){
        // Finish the existing bounded VIN probe and release USB before firmware opens it.
        final boolean dtcRead=this.dtcRead && !identifyFirst;
        final boolean nativeFirmware=this.nativeFirmware && !identifyFirst;
        final boolean vinCheck=this.vinCheck || identifyFirst;
        final boolean receiveTest=this.receiveTest || identifyFirst;
        final boolean fullNative=this.fullNative && !identifyFirst;
        final boolean keyStatus=this.keyStatus && !identifyFirst;
        final boolean audible=this.audible && !identifyFirst;
        final boolean seeds=this.seeds && !identifyFirst;
        final boolean symbolOnly=this.symbolOnly && !identifyFirst;
        final ConnectionAttempt progress=connectionAttempt;
        VehicleIdentity identified=null;
        ChipsoftIdentity adapterIdentity=new ChipsoftIdentity();
        UsbDeviceConnection conn=null;UsbInterface ctl=null,data=null;UsbEndpoint rx=null,tx=null;
        boolean ctlClaim=false,dataClaim=false,quit=false,abort=false,clean=true; boolean forcedTermination=false; Integer childExit=null; String usbRelease="not_attempted",protocolCleanup="unknown";
        UsbRequest read=null;boolean queued=false;PrintWriter out=null;java.lang.Process child=null;
        File run=new File(getFilesDir(),"chipsoft-"+java.util.UUID.randomUUID());
        FirmwareGate.Lease firmwareLease=null;
        try{
            firmwareLease=FirmwareGate.use();
            if(nativeFirmware){String missing=new FirmwareStore(getFilesDir()).missing();if(!missing.isEmpty())throw new IOException("Firmware setup needed: "+missing);}
            if((symbolOnly || audible) && (!new File(getFilesDir(),audible?"chipsoft-audible-authority.json":"chipsoft-symbol-authority.json").isFile() || new File(getFilesDir(),"firmware/card-authorized.bin").length()!=33554432))throw new IOException("Load a validated SSA card and fresh Symbol Only authority before opening USB");
            if(!run.mkdir())throw new IOException("Cannot create session directory");
            progress.bind(run,fullNative?"full_native":symbolOnly?"security_seeds":"read_only",vinCheck?"vin":dtcRead?"dtc_read":nativeFirmware?"original_menus":"connection");
            try(BufferedWriter capture=new BufferedWriter(new FileWriter(new File(run,"usb.log")))){
                for(int i=0;i<d.getInterfaceCount();i++){
                    UsbInterface iface=d.getInterface(i);if(iface.getInterfaceClass()==2 && iface.getInterfaceSubclass()==2)ctl=iface;
                    if(iface.getInterfaceClass()==10 && iface.getAlternateSetting()==0){data=iface;for(int j=0;j<iface.getEndpointCount();j++){UsbEndpoint ep=iface.getEndpoint(j);if(ep.getType()==2){if(ep.getDirection()==128)rx=ep;else tx=ep;}}}
                }
                if(ctl==null || data==null || rx==null || tx==null || rx.getMaxPacketSize()!=64)throw new IOException("Unverified Chipsoft CDC layout");
                checkStartupCancellation(generation);
                progress.stage(ConnectionAttempt.Stage.USB_OPEN);
                conn=manager.openDevice(d);if(conn==null)throw new IOException("USB open denied");
                checkStartupCancellation(generation);
                progress.stage(ConnectionAttempt.Stage.INTERFACE_CLAIM);
                ctlClaim=conn.claimInterface(ctl,true);
                checkStartupCancellation(generation);
                dataClaim=conn.claimInterface(data,true);if(!ctlClaim || !dataClaim)throw new IOException("USB interface claim failed");
                // STM CDC reference skips line coding and DTR/RTS to avoid resetting it.
                log("USB_OPEN "+d.getDeviceName()+" CDC; no line/control changes");
                read=new UsbRequest();if(!read.initialize(conn,rx))throw new IOException("USB read initialization failed");ByteBuffer buffer=ByteBuffer.allocateDirect(64);
                long drainEnd=SystemClock.elapsedRealtime()+1500;int discarded=0;
                while(!cancelled){
                    if(!queued){buffer.clear();if(!read.queue(buffer))throw new IOException("USB read queue failed");queued=true;}
                    try{UsbRequest done=conn.requestWait(100);if(done!=read)throw new IOException("Unexpected USB request");queued=false;discarded+=buffer.position();if(discarded>65536 || SystemClock.elapsedRealtime()>=drainEnd)throw new IOException("Adapter did not settle");}
                    catch(java.util.concurrent.TimeoutException quiet){break;}
                }
                if(cancelled)throw new IOException("Cancelled");log("STARTUP_DISCARD bytes="+discarded);
                progress.stage(ConnectionAttempt.Stage.TRANSPORT_START);
                server=new ServerSocket();server.bind(new InetSocketAddress("127.0.0.1",35674),1);server.setSoTimeout(5000);
                String token=java.util.UUID.randomUUID().toString().replace("-","");
                ProcessBuilder builder=new ProcessBuilder(getApplicationInfo().nativeLibraryDir+"/"+ChipsoftProfile.PROFILE.probeExecutable,token,new File(run,"result.json").getPath());if(receiveTest)builder.command().add(dtcRead?"--dtc-read":vinCheck?"--vin-check":"--receive-test");
                if(nativeFirmware){
                    if(identity==null)throw new IOException("Read a fresh vehicle VIN before starting firmware");
                    synchronized(identityLock){
                        VehicleIdentity latest=vehicle;
                        VehicleSession.save(new File(run,VehicleSession.FILE),latest!=null&&latest.vin.equals(identity.vin)&&latest.observedUtc.equals(identity.observedUtc)?latest:identity);
                        nativeDirectory=run;
                    }
                    nativeDirectory=run;health.begin(run);lcdPump.setDirectory(run);File f=new File(getFilesDir(),"firmware");
                    SecuritySessionData.recordBaseline(run,new File(f,"card.bin"));
                    File sessionCard=seeds?SecurityCollectionCard.prepare(new File(f,"card.bin"),run):new File(f,(symbolOnly || audible)?"card-authorized.bin":"card.bin");
                    if(seeds)SecurityCollectionMode.record(this,run);
                    for(String name:new String[]{"eprom.bin","opsys.dwn","card.bin","candi.bin"})if(!new File(f,name).isFile())throw new IOException("Missing original firmware: "+name);
                    builder=new ProcessBuilder(getApplicationInfo().nativeLibraryDir+"/libtech2_emu.so","--test-harness","--harness-target",symbolOnly?"dtc-link-1367":"native-manual","--candi-native-link","--candi-chipsoft-usb-token",token,"--candi-firmware",new File(f,"candi.bin").getPath(),"--boot",new File(f,"eprom.bin").getPath(),"--opsys",new File(f,"opsys.dwn").getPath(),"--max-insns","50000000000","--output-dir",run.getPath(),sessionCard.getPath());if(symbolOnly)builder.command().add("--candi-chipsoft-symbol-only");if(seeds)builder.command().add("--candi-chipsoft-seeds");if(audible)builder.command().add("--candi-chipsoft-audible");
                    log("NATIVE_SESSION "+run.getName()+" requests=original-firmware command_policy="+(fullNative?"full-native":"restricted"));
                }
                if(fullNative)builder.environment().put("TECH2_CHIPSOFT_FULL_NATIVE","1");
                if(keyStatus)builder.environment().put("TECH2_CHIPSOFT_KEY_STATUS","1");
                if(nativeFirmware){progress.stage(ConnectionAttempt.Stage.FIRMWARE_START);builder.environment().put("OPENSAAB_PERFORMANCE_DIR",run.getAbsolutePath());}
                DemandStartup.configure(this,builder);
                checkStartupCancellation(generation);
                child=builder.redirectErrorStream(true).redirectOutput(new File(run,"rust.log")).start();mcpProcess=child;VinPrivacy.watchLog(new File(run,"rust.log"));
                client=DemandStartup.accept(this,server,builder,child,()->cancelled);client.setSoTimeout(4000);client.setTcpNoDelay(true);InputStream in=client.getInputStream();out=new PrintWriter(new OutputStreamWriter(client.getOutputStream(),StandardCharsets.US_ASCII),true);
                if(!UsbBridgeCodec.readLine(in).equals("HELLO "+token))throw new IOException("Session authentication failed");out.println(dtcRead?"READY chipsoft-dtc":fullNative?"READY chipsoft-full-native":keyStatus?"READY chipsoft-key-status":vinCheck?"READY chipsoft-vin":audible?"READY chipsoft-audible":symbolOnly?"READY chipsoft-symbol-only":seeds?"READY chipsoft-seeds":nativeFirmware?"READY chipsoft-native":receiveTest?"READY chipsoft-receive":"READY chipsoft-identity");
                long until=fullNative?Long.MAX_VALUE:SystemClock.elapsedRealtime()+(nativeFirmware?330000:receiveTest?45000:8000);boolean sent=false;long received=0,transmits=0,diagnosticTransmits=0;
                while(!cancelled && SystemClock.elapsedRealtime()<until){
                    String cmd=UsbBridgeCodec.readLine(in);if(cmd.equals("QUIT")){quit=true;nativeStop.quitReceived();break;}
                    if(cmd.equals("ABORT")){abort=true;clean=false;nativeStop.quitReceived();log("NATIVE_ABORT protocol_cleanup_failed=true");break;}
                    if(cmd.startsWith("TX ")){
                        boolean stopping=nativeStop.pending();
                        if(stopping&&!nativeStop.cleanupAllowed(cmd.substring(3),SystemClock.elapsedRealtime())){
                            if(!nativeStop.rejectQueued(SystemClock.elapsedRealtime()))throw new IOException("Native Stop rejection/deadline budget exceeded");
                            out.println("ERROR stopped");if(out.checkError())throw new IOException("Stop controller disconnected");
                            log("NATIVE_STOP_REJECTED queued_request=true usb_write=false");continue;
                        }
                        byte[] bytes=UsbBridgeCodec.unhex(cmd.substring(3));
                        if(++transmits>(nativeFirmware?250000:5000) && !fullNative)throw new IOException("USB command budget exhausted (includes receive polling)");
                        if(bytes.length>1 && bytes[0]==15 && bytes[1]==0 && ++diagnosticTransmits>5000 && !fullNative)throw new IOException("Diagnostic transmission budget exhausted");
                        int programming=ChipsoftCommandGate.programmingService(bytes);
                        if(programming>=0){
                            // Backstop for the Rust guard: no USB write, but let its worker close the adapter.
                            pausedProgramming=PolicyBlock.fromLine(ProgrammingGuard.refusal("chipsoft",programming));
                            log(ProgrammingGuard.refusal("chipsoft",programming));
                            out.println(ProgrammingGuard.REPLY);if(out.checkError())throw new IOException("Programming pause controller disconnected");continue;
                        }
                        if(!(dtcRead?ChipsoftCommandGate.engineDtc(bytes):fullNative?ChipsoftCommandGate.fullNative(bytes):vinCheck?ChipsoftCommandGate.vinProbe(bytes):audible?ChipsoftCommandGate.audible(bytes):symbolOnly?ChipsoftCommandGate.symbolOnly(bytes):seeds?ChipsoftCommandGate.seeds(bytes):keyStatus?ChipsoftCommandGate.keyStatus(bytes):nativeFirmware?ChipsoftCommandGate.nativeRead(bytes):receiveTest?ChipsoftCommandGate.receive(bytes):cmd.equals("TX 0100000000000000")&&!sent))throw new IOException("Chipsoft command gate rejected request");
                        if(dtcRead && bytes[0]==15 && diagnosticTransmits>3)throw new IOException("Engine DTC request budget exceeded");
                        if(vinCheck && bytes[0]==15 && (diagnosticTransmits>2 || (bytes[32]&255)!=(diagnosticTransmits==1?2:0x30)))throw new IOException("VIN request/flow-control budget exceeded");
                        int opcode=(bytes[0]&255)|((bytes[1]&255)<<8);
                        if(opcode==1)progress.stage(ConnectionAttempt.Stage.IDENTIFICATION);
                        else if(opcode==4)progress.stage(ConnectionAttempt.Stage.CHANNEL_OPEN);
                        else if(opcode==15)progress.stage(vinCheck?ConnectionAttempt.Stage.VIN_REQUEST:ConnectionAttempt.Stage.SESSION);
                        adapterIdentity.request(bytes);
                        sent=true;int n=conn.bulkTransfer(tx,bytes,bytes.length,500);if(nativeFirmware && bytes[0]==15)log(bytes.length==40 && bytes[33]==0x27 && bytes[34]==2?"NATIVE_USB_TX BCM security key (redacted)":"NATIVE_USB_TX "+cmd.substring(3));
                        capture.write(SystemClock.elapsedRealtime()+" TX "+cmd.substring(3)+" transferred="+n+"\n");capture.flush();if(!receiveTest)log("GET_INFO TX bytes="+n);if(n!=bytes.length)throw new IOException("Incomplete USB write");out.println("TXOK");
                    }else if(cmd.equals("READ") && sent){
                        if(!queued){buffer.clear();if(!read.queue(buffer))throw new IOException("USB read queue failed");queued=true;}
                        try{
                            UsbRequest done=conn.requestWait(20);if(done!=read)throw new IOException("USB request failed/detached");queued=false;
                            int n=buffer.position();byte[] bytes=new byte[n];buffer.flip();buffer.get(bytes);received+=n;if(received>(nativeFirmware?64*1024*1024:receiveTest?4*1024*1024:4096) && !fullNative)throw new IOException("USB receive byte budget exhausted");
                            String version=adapterIdentity.receive(bytes);
                            if(version!=null){
                                try{FirmwareStore.writeJson(new File(run,"adapter-identity.json"),new org.json.JSONObject().put("firmware_version",version));}catch(Exception ignored){}
                                if(!"1.5.2".equals(version))log("ADAPTER_VERSION_NOTICE adapter=chipsoft firmware="+version+" tested=1.5.2 enforced=false");
                                runOnUiThread(()->{if(!cancelled && generation==vehicleGeneration && !isDestroyed()){adapterVersion=version;adapterSummary.setText(adapterVersionSummary(version,false));}});
                            }
                            String hex=UsbBridgeCodec.hex(bytes,n);capture.write(SystemClock.elapsedRealtime()+" RX "+hex+"\n");capture.flush();if(!receiveTest)log("USB_RX "+hex);out.println(n==0?"EMPTY":"RX "+hex);
                        }catch(java.util.concurrent.TimeoutException e){out.println("EMPTY");}
                    }else throw new IOException("Identity-only command gate rejected request");
                    if(out.checkError())throw new IOException("Controller disconnected");
                }
                if(!quit && !abort)throw new IOException("Session cancelled or expired");
            }
        }catch(Exception e){if(cancelled||nativeStop.pending())progress.finish(ConnectionAttempt.Outcome.CANCELLED,ConnectionAttempt.Reason.USER_STOP);else {progress.failure(e);showConnectionReport();}if(!cancelled && !nativeStop.pending())SupportReports.recordError(this,e,false,run);log("ERROR "+e.getMessage());}
        finally{
            if(conn!=null){
                boolean usbClean=true;
                if(read!=null && queued){try{if(!read.cancel())usbClean=false;UsbRequest done=conn.requestWait(300);if(done!=read)usbClean=false;}catch(Exception e){usbClean=false;}}
                if((receiveTest || abort) && !quit && tx!=null && child!=null){
                    clean=false;
                    StringBuilder emergencyLines=new StringBuilder();
                    for(String hex:new String[]{"050004000000880008800000","050004000000050005000000","2000000000000000"}){
                        int transferred=-1;
                        try{byte[] b=UsbBridgeCodec.unhex(hex);transferred=conn.bulkTransfer(tx,b,b.length,200);}catch(Exception ignored){}
                        emergencyLines.append(SystemClock.elapsedRealtime()).append(" EMERGENCY_TX ").append(hex).append(" transferred=").append(transferred).append('\n');
                    }
                    try(BufferedWriter emergencyLog=new BufferedWriter(new FileWriter(new File(run,"usb.log"),true))){
                        emergencyLog.write(emergencyLines.toString());emergencyLog.flush();
                    }catch(Exception ignored){}
                    log("Emergency channel close sent; replies unverified");
                }
                if(dataClaim)usbClean&=conn.releaseInterface(data);if(ctlClaim)usbClean&=conn.releaseInterface(ctl);conn.close();if(read!=null)read.close();usbRelease=usbClean?"succeeded":"failed";clean&=usbClean;
            }
            if(out!=null && quit)out.println(clean?"CLOSED":"ERROR cleanup");
            else if(out!=null && abort)out.println("ERROR cleanup");
            NativeProcessExit.Result ended=NativeProcessExit.await(child,2000);
            childExit=ended.exitCode;forcedTermination=ended.forced;
            if(childExit!=null)log("RUST_EXIT "+childExit);
            if(forcedTermination||childExit!=null&&childExit!=0){clean=false;if(!cancelled&&!securityHandoff&&!nativeStop.pending())progress.finish(ConnectionAttempt.Outcome.FAILED,forcedTermination?ConnectionAttempt.Reason.TIMEOUT:ConnectionAttempt.Reason.PROTOCOL_OR_PROCESS_ERROR);}
            if(nativeFirmware)protocolCleanup=NativeCleanupEvidence.protocol(run);
            if(nativeFirmware&&!"succeeded".equals(protocolCleanup))clean=false;
            try{File result=new File(run,"result.json");if(quit && clean && result.length()>0){String report=new String(java.nio.file.Files.readAllBytes(result.toPath()),StandardCharsets.UTF_8);log(report);if(dtcRead && !cancelled)saveEngineCodes(report,identity,run);if(vinCheck){identified=VehicleSession.fromProbe(new org.json.JSONObject(report));}}}catch(Exception e){if(dtcRead)clean=false;log("Result read failed: "+e.getMessage());}
            if(symbolOnly || audible){new File(getFilesDir(),audible?"chipsoft-audible-authority.json":"chipsoft-symbol-authority.json").delete();new File(getFilesDir(),"firmware/card-authorized.bin").delete();}
            sessionCleanupConfirmed=nativeFirmware&&quit&&!forcedTermination&&"succeeded".equals(usbRelease)&&"succeeded".equals(protocolCleanup);
            boolean cleanUserStop=nativeFirmware&&!vinCheck&&(cancelled||nativeStop.pending())&&!unexpectedDisconnect
                &&sessionCleanupConfirmed&&Integer.valueOf(3).equals(childExit)&&TransportFailure.from(run)==null;
            progress.cleanup(childExit,forcedTermination,usbRelease,protocolCleanup,cleanUserStop);
            // Read-only refusals end the native run; explain them and offer Full instead of a generic stop.
            // Offer the restart only after a confirmed USB release and a normal child exit.
            final boolean normalEnd=nativeFirmware&&!cancelled&&!unexpectedDisconnect&&!forcedTermination&&"succeeded".equals(usbRelease);
            if(normalEnd&&pausedProgramming==null)pausedProgramming=PolicyBlock.scanProgramming(new File(run,"rust.log"));
            final PolicyBlock blocked=normalEnd&&pausedProgramming!=null?pausedProgramming:nativeFirmware&&!vinCheck&&!fullNative&&!seeds&&!keyStatus&&!symbolOnly&&!audible&&!cancelled&&!unexpectedDisconnect&&!forcedTermination&&"succeeded".equals(usbRelease)?PolicyBlock.scan(new File(run,"rust.log")):null;
            if(blocked!=null)log("POLICY_BLOCKED adapter=chipsoft service="+blocked.service+" can_id="+blocked.canId+" profile="+(blocked.programming?"any":"Read")+" vehicle_tx=false");
            // A policy stop or clean compatibility rejection already recorded the process exit; don't overwrite with CLEANUP_FAILED.
            if(!clean && !cancelled && !nativeStop.pending() && blocked==null && !sessionCleanupConfirmed){progress.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.CLEANUP_FAILED);}
            if(vinCheck && identified==null && !cancelled){progress.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.VIN_UNAVAILABLE);}
            if(quit && clean && !nativeStop.pending() && !identifyFirst && (!vinCheck || identified!=null))progress.finish(ConnectionAttempt.Outcome.COMPLETED,ConnectionAttempt.Reason.NONE);
            closeSockets();if(firmwareLease!=null)firmwareLease.close();
            log("USB_CLOSED cleanup_ok="+(nativeFirmware?sessionCleanupConfirmed:clean)+" usb_release="+usbRelease+" protocol_cleanup="+protocolCleanup+" session="+run.getName());
            if(progress.failed())log(ConnectionAttempt.failureSummary(this,run));
            final AdapterCompatibilityNotice.Notice compatibilityNotice=progress.failed()?AdapterCompatibilityNotice.read(run):null;
            if(vinCheck && identified!=null && !cancelled && generation==vehicleGeneration){
                if(!onlineDetails)identified=VehicleSession.unavailable(identified,"not_requested");
                try{synchronized(identityLock){if(!cancelled&&generation==vehicleGeneration){VehicleSession.save(new File(run,VehicleSession.FILE),identified);VehicleSession.save(new File(getFilesDir(),"last-vehicle.json"),identified);}}}
                catch(Exception e){log("Could not save vehicle identity");identified=null;}
            }
            boolean cleanRejection=compatibilityNotice!=null&&!cancelled&&!unexpectedDisconnect
                &&sessionCleanupConfirmed&&(Integer.valueOf(2).equals(childExit)||Integer.valueOf(1).equals(childExit))&&blocked==null;
            if(!cleanRejection&&((!clean&&!cancelled&&!nativeStop.pending()&&blocked==null)||(vinCheck&&identified==null&&!cancelled)))showConnectionReport();
            if(nativeFirmware&&!vinCheck&&health!=null){
                if(cleanRejection)health.endedCompatibility(compatibilityNotice);
                else if(cleanUserStop)health.expectedStop();
                else if(securityHandoff&&!unexpectedDisconnect&&!forcedTermination&&sessionCleanupConfirmed)health.expectedStop();
                else if(unexpectedDisconnect||forcedTermination||!sessionCleanupConfirmed||childExit!=null&&childExit!=0&&blocked==null){String explanation=TransportFailure.from(run);boolean cleanupOnly=!unexpectedDisconnect&&(abort||!sessionCleanupConfirmed||Integer.valueOf(5).equals(childExit));health.endedFailure(run,cleanupOnly?"adapter_cleanup_failure":"vehicle_network_failure",unexpectedDisconnect?"Chipsoft USB disconnected. Changes not verified; check saved session.":explanation==null?"The native process or adapter cleanup did not finish successfully. Changes not verified; check saved session.":explanation,unexpectedDisconnect?"Chipsoft disconnected":cleanupOnly?"Adapter cleanup incomplete":"Session ended with a problem");}
                else if(blocked!=null)health.expectedStop();
                else health.expectedStop();
            }
            running.set(false);
            final String endedMessage=cleanRejection?compatibilityNotice.title:blocked!=null?blocked.status():unexpectedDisconnect?"Chipsoft disconnected · Changes not verified; check saved session":(securityHandoff&&!unexpectedDisconnect&&!forcedTermination&&sessionCleanupConfirmed?"Chipsoft firmware closed for Security Access processing"+NativeSessionEnd.cleanupSuffix(usbRelease,protocolCleanup):NativeSessionEnd.message("Chipsoft",cleanUserStop?Integer.valueOf(0):childExit,forcedTermination,cancelled||nativeStop.pending(),usbRelease,protocolCleanup));
            if(lcdPump!=null)lcdPump.clearDirectory(run);
            runOnUiThread(()->{if(nativeFirmware&&!vinCheck&&!isDestroyed())finishNativePresentation(run,endedMessage);});
            if(blocked!=null)runOnUiThread(()->{if(!isDestroyed()&&!isFinishing()&&generation==vehicleGeneration)FullSessionPrompt.offer(this,blocked,this::restartInFullSession);});
            runOnUiThread(()->{if(!isDestroyed()&&!isFinishing()&&generation==vehicleGeneration){if(compatibilityNotice!=null&&!cancelled&&(!nativeFirmware||vinCheck||cleanRejection)){adapterSummary.setText(compatibilityNotice.title+" · details in Console");if(foreground&&!running.get()&&(!nativeFirmware||vinCheck))AdapterCompatibilityNotice.show(this,compatibilityNotice);}else if(adapterVersion!=null)adapterSummary.setText(adapterVersionSummary(adapterVersion,true));}});
            if(dtcRead && (!quit || !clean) && !cancelled)runOnUiThread(()->{if(engineCodes!=null)engineCodes.setText("Engine-code read failed or report incomplete. No confirmed code list. Retry or use Report connection problem.");});
            if(dtcRead && quit && clean && !cancelled && generation==vehicleGeneration)runOnUiThread(()->{if(!cancelled && generation==vehicleGeneration && !isDestroyed() && continueDiagnostics!=null)continueDiagnostics.setEnabled(true);});
            final VehicleIdentity ready=identified;
            if(vinCheck)runOnUiThread(vinResultCallback(ready,generation,identifyFirst,run,compatibilityNotice,()->startIdentified(d,ready,generation)));
        }
    }
    /** The actual queued VIN result: generation admission applies before creating a handoff. */
    Runnable vinResultCallback(VehicleIdentity ready,long generation,boolean identifyFirst,File run,AdapterCompatibilityNotice.Notice compatibilityNotice,Runnable launchFirmware){
        return ()->{
            if(cancelled || generation!=vehicleGeneration || isFinishing() || isDestroyed())return;
            if(ready==null){
                vinSummary.setText("VIN unavailable · no vehicle session started");
                if(compatibilityNotice!=null)return;
                new AlertDialog.Builder(this).setTitle("Could not identify vehicle")
                    .setMessage("For a supported NG 9-3 (9440 / YS3F), check the adapter connection and ignition. "+VehicleCoverage.CHIPSOFT+" A fresh VIN is needed to keep this session and its reports attached to the correct vehicle.")
                    .setNeutralButton("Report problem",(dialog,which)->startActivity(new Intent(this,SupportReportActivity.class)))
                    .setPositiveButton("Retry",(dialog,which)->discover()).setNegativeButton("Back",(dialog,which)->{stop();finish();}).show();return;
            }
            vehicle=ready;showVehicle(false);
            if(identifyFirst){pendingVehicleStart=launchFirmware;if(foreground){Runnable launch=pendingVehicleStart;pendingVehicleStart=null;launch.run();}}
            if(onlineDetails)enrichVehicle(ready,run,generation);
        };
    }
    void checkStartupCancellation(long generation)throws IOException{
        if(cancelled||nativeStop.pending()||generation!=vehicleGeneration)throw new IOException("Startup cancelled");
    }
    void saveEngineCodes(String report,VehicleIdentity identity,File run)throws Exception{
        org.json.JSONObject result=new org.json.JSONObject(report);
        if(!"dtc_complete".equals(result.getString("status")) || !result.getBoolean("usb_closed") || identity==null)throw new IOException("Unverified engine report");
        org.json.JSONArray codes=result.getJSONArray("dtcs");
        String observed=java.time.Instant.now().toString();
        StringBuilder text=new StringBuilder("Trionic 8 engine codes — HS-CAN\nVIN: ").append(identity.vin).append("\nRead: ").append(observed).append("\nChipsoft · 500 kbit/s · current/history\nComplete report · codes not cleared\n\n");
        if(codes.length()==0)text.append("No current/history engine codes reported.\n");
        for(int i=0;i<codes.length();i++){
            org.json.JSONObject code=codes.getJSONObject(i);int flags=code.getInt("status");
            text.append(code.getString("code")).append((flags&2)!=0?" · Current":"").append((flags&16)!=0?" · History":"")
                .append(String.format(java.util.Locale.ROOT," · failure %02X · status %02X\n",code.getInt("failure_type"),flags));
        }
        result.put("vin",identity.vin);result.put("observed_utc",observed);result.put("scope","Trionic 8 ECM HS-CAN current/history");
        File reports=new File(getFilesDir(),"dtc-reports");java.nio.file.Files.createDirectories(reports.toPath());
        String name="android_chipsoft_dtc_"+observed.replaceAll("[^0-9TZ]","")+"_"+java.util.UUID.randomUUID();
        java.nio.file.Files.write(new File(reports,name+".json").toPath(),result.toString(2).getBytes(StandardCharsets.UTF_8));
        java.nio.file.Files.write(new File(reports,name+".txt").toPath(),text.toString().getBytes(StandardCharsets.UTF_8));
        VehicleSession.save(new File(run,VehicleSession.FILE),identity);
        log("ENGINE_DTC_REPORT records="+codes.length()+" complete=true saved="+name);
        runOnUiThread(()->{if(!isDestroyed()&&engineCodes!=null)engineCodes.setText(text.toString());});
    }
    void showVehicle(boolean disconnected){
        if(vinSummary==null || vehicle==null)return;
        VinPrivacy.text(vinSummary,(disconnected?"Last vehicle VIN: ":"VIN: ")+vehicle.vin+"\n"+vehicle.description()
            +("available".equals(vehicle.lookupStatus)?"":"pending".equals(vehicle.lookupStatus)?"\nOnline details loading · diagnostics can continue":"not_requested".equals(vehicle.lookupStatus)?"\nOnline details off · VIN saved":"\nOnline details unavailable · VIN saved"));
    }
    void enrichVehicle(VehicleIdentity fresh,File vinRun,long generation){
        new Thread(()->{
            VehicleIdentity enriched=VehicleSession.lookup(fresh,()->cancelled||generation!=vehicleGeneration);
            synchronized(identityLock){
                if(cancelled||generation!=vehicleGeneration)return;
                vehicle=enriched;
                try{
                    VehicleSession.save(new File(vinRun,VehicleSession.FILE),enriched);
                    VehicleSession.save(new File(getFilesDir(),"last-vehicle.json"),enriched);
                    File nativeRun=nativeDirectory;
                    if(nativeRun!=null)VehicleSession.save(new File(nativeRun,VehicleSession.FILE),enriched);
                }catch(Exception e){android.util.Log.w("OpenSaabChipsoft","Could not save optional vehicle details",e);}
            }
            runOnUiThread(()->{if(!cancelled&&generation==vehicleGeneration&&!isDestroyed()){showVehicle(false);updateWorkspace();}});
        },"vehicle-details").start();
    }
    void startIdentified(UsbDevice d,VehicleIdentity identity,long generation){
        if(cancelled || generation!=vehicleGeneration || !foreground || isFinishing())return;
        UsbDevice attached=manager.getDeviceList().get(d.getDeviceName());
        if(attached==null || attached.getDeviceId()!=d.getDeviceId() || attached.getVendorId()!=d.getVendorId() || attached.getProductId()!=d.getProductId() || !manager.hasPermission(attached)){
            connectionFailure(ConnectionAttempt.Reason.DISCONNECTED);stop();status.setText("Adapter changed · reconnect to identify vehicle");return;
        }
        if(!running.compareAndSet(false,true))return;
        mcpProcess=null;nativeDirectory=null;nativeStop.reset();sessionCleanupConfirmed=false;securityHandoff=false;
        new Thread(()->probe(attached,false,identity,generation),"chipsoft-firmware").start();
    }
    void stopForSecurityHandoff(){
        // Existing, clean saved-data processing must not revoke its identified continuation.
        if(!running.get()&&!pending)return;
        securityHandoff=true;
        stop();
    }
    void nativeKey(String code){
        File run=nativeDirectory;
        if(!running.get() || cancelled || nativeStop.pending() || run==null)return;
        android.util.Log.i("OpenSaabPerf","KEY code="+code+" unix_ms="+System.currentTimeMillis());
        // Do not queue up delayed vehicle-menu actions behind a stalled guest.
        if(!keyPending.compareAndSet(false,true)){log("Wait for previous key");return;}
        try{keyWorker.execute(()->{
            try{
                if(!running.get() || cancelled || nativeStop.pending() || nativeDirectory!=run)return;
                if(health!=null)health.input();
                File dest=new File(run,"native-key.txt");
                if(dest.exists()){log("Wait for previous key");return;}
                File pending=new File(run,"native-key.tmp");
                java.nio.file.Files.write(pending.toPath(),(code+"\n").getBytes(StandardCharsets.US_ASCII));
                if(!running.get() || cancelled || nativeStop.pending() || nativeDirectory!=run){pending.delete();return;}
                java.nio.file.Files.move(pending.toPath(),dest.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                android.util.Log.i("OpenSaabPerf","KEY_PUBLISHED code="+code+" unix_ms="+System.currentTimeMillis());
            }catch(Exception e){log("Key input failed: "+e.getMessage());}
            finally{keyPending.set(false);}
        });}catch(java.util.concurrent.RejectedExecutionException stopped){keyPending.set(false);}
    }
    void finishNativePresentation(File ended,String reason){
        if(nativeDirectory!=ended)return;
        if(lcdPump!=null)lcdPump.clearDirectory(ended);
        if(nativeLcd!=null)nativeLcd.setImageDrawable(null);
        status.setText(reason);showVehicle(true);updateWorkspace();
    }
    static String adapterVersionSummary(String version,boolean lastDetected){
        if(version==null||version.isEmpty())return "Chipsoft Pro firmware: unavailable";
        if("1.5.2".equals(version))return lastDetected?"Chipsoft Pro firmware: 1.5.2 · last detected":"Chipsoft Pro firmware: 1.5.2";
        return lastDetected
            ?"Chipsoft Pro firmware: "+version+" (unverified · tested with 1.5.2)"
            :"Chipsoft Pro firmware: "+version+" (unverified · tested with 1.5.2 — continuing)";
    }
    void closeSockets(){try{if(client!=null)client.close();}catch(IOException ignored){}try{if(server!=null)server.close();}catch(IOException ignored){}}
    void stop(){
        // Revoke queued startup effects even in the gap after VIN cleanup set running=false.
        vehicleGeneration++;pendingVehicleStart=null;requests.cancel();pending=false;
        // A late Stop must not replace an already-ended worker's real failure.
        if(running.get()&&mcpProcess!=null&&!mcpProcess.isAlive()){requests.cancel();pending=false;pendingVehicleStart=null;return;}
        if(adapterSummary!=null&&adapterVersion!=null)adapterSummary.setText(adapterVersionSummary(adapterVersion,true));
        if(continueDiagnostics!=null)continueDiagnostics.setEnabled(false);
        if(health!=null&&!unexpectedDisconnect)health.expectedStop();
        if(menuShortcut!=null)menuShortcut.cancel();
        if(vehicleStartPrompt!=null){vehicleStartPrompt.dismiss();vehicleStartPrompt=null;}
        if(connectionAttempt!=null)connectionAttempt.finish(ConnectionAttempt.Outcome.CANCELLED,ConnectionAttempt.Reason.USER_STOP);
        requests.cancel();pending=false;pendingVehicleStart=null;showVehicle(true);
        final File run=nativeDirectory;
        if(running.get()&&run!=null&&!cancelled&&!unexpectedDisconnect){
            if(nativeStop.pending())return;
            try{
                nativeStop.begin(SystemClock.elapsedRealtime());
                File marker=new File(run,"native-stop.tmp");java.nio.file.Files.write(marker.toPath(),new byte[0]);
                java.nio.file.Files.move(marker.toPath(),new File(run,"native-stop").toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                status.setText("Stopping original firmware · waiting for Chipsoft cleanup");
                log("NATIVE_STOP_REQUEST grace_ms="+ChipsoftNativeStopGate.GRACE_MS+" bridge_kept_open=true");
                Thread guard=new Thread(()->{
                    try{Thread.sleep(ChipsoftNativeStopGate.GRACE_MS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                    if(nativeDirectory==run&&running.get()&&nativeStop.awaitingQuit()&&nativeStop.expired(SystemClock.elapsedRealtime())){
                        log("NATIVE_STOP_TIMEOUT protocol_cleanup_unconfirmed=true");cancelled=true;closeSockets();
                    }
                },"chipsoft-native-stop-deadline");guard.setDaemon(true);guard.start();return;
            }catch(IOException e){log("Native Stop command failed: "+e.getMessage());}
        }
        // An idle stop must preserve the identified, clean continuation after import.
        if(running.get()){cancelled=true;closeSockets();}
    }
    protected void onResume(){super.onResume();AndroidMcp.bind(this,mcpOwner);foreground=true;
        if(pendingVehicleStart!=null){Runnable launch=pendingVehicleStart;pendingVehicleStart=null;launch.run();}
        if(pending && requests.pending(permissionEpoch) && selected!=null){
            UsbDevice current=manager.getDeviceList().get(selected.getDeviceName());
            if(current!=null && manager.hasPermission(current)){pending=false;start(current,permissionEpoch);}
        }
    }
    protected void onPause(){AndroidMcp.unbind(this);foreground=false;super.onPause();}
    protected void onDestroy(){if(menuShortcut!=null)menuShortcut.close();if(dtcReport!=null)dtcReport.close();if(securityAccess!=null)securityAccess.close();stop();keyWorker.shutdownNow();if(lcdPump!=null)lcdPump.close();lcdHandler.removeCallbacksAndMessages(null);unregisterReceiver(receiver);super.onDestroy();}
}
