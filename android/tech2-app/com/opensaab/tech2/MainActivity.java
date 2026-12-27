// SPDX-License-Identifier: MPL-2.0
package com.opensaab.tech2;

import android.app.Activity;
import com.opensaab.usb.Tech2Companion;
import com.opensaab.usb.SessionSheet;
import com.opensaab.usb.SessionStyle;
import android.os.Bundle;
import android.os.Handler;
import android.graphics.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Displays original guest VRAM. No synthetic menu or vehicle transport. */
public final class MainActivity extends Activity {
    private final Handler ui = new Handler();
    private volatile com.opensaab.usb.InteractiveKeyPump keyPump;
    private com.opensaab.usb.NativeLcdPump lcdPump;
    private com.opensaab.usb.EmulatorHealthMonitor health;
    private boolean consoleDirty;
    private final Runnable consoleRefresh=new Runnable(){public void run(){
        if(consoleDirty && slimConsole!=null && slimConsole.isShown()){consoleDirty=false;slimConsole.refresh();}
        else if(consoleDirty && console.isShown()){consoleDirty=false;console.setText(logs.toString());consoleScroll.post(()->consoleScroll.fullScroll(View.FOCUS_DOWN));}
        if(mxSecurityAccess!=null){mxSecurityAccess.refresh();long now=android.os.SystemClock.elapsedRealtime();if(now-mxSecurityUiAt>=1000){mxSecurityUiAt=now;updateWorkspace();}}
        if(foreground)ui.postDelayed(this,150);
    }};
    private final AtomicBoolean stopping = new AtomicBoolean();
    private volatile java.lang.Process process;
    private volatile boolean running;
    private volatile boolean foreground;
    private boolean resumed,previewContinued;
    private com.opensaab.usb.StartupMeasurement startup;
    private long launchOrigin;
    private boolean autoStarted;
    private volatile File session;
    private android.bluetooth.BluetoothDevice mxDevice;
    private boolean mxCompatibility;
    private com.opensaab.usb.SessionModes.Mode mxMode=com.opensaab.usb.SessionModes.Mode.FULL;
    private com.opensaab.usb.VehicleIdentity mxVehicle;
    private com.opensaab.usb.SecurityAccessView mxSecurityAccess;
    private boolean mxCleanupConfirmed;
    private String mxExpectedVin;
    private final com.opensaab.usb.MxWriteAccess mxWriteAccess=new com.opensaab.usb.MxWriteAccess();
    private android.app.AlertDialog mxWriteDialog;
    private android.app.AlertDialog sessionModeDialog;
    private String mxPendingConsentUtc,mxConsentUtc;
    private long mxChoiceGeneration;
    private final com.opensaab.usb.BluetoothFirmwareHandoff bluetoothHandoff=new com.opensaab.usb.BluetoothFirmwareHandoff();
    private volatile com.opensaab.usb.MxNativeBridge mxBridge;
    private volatile com.opensaab.usb.MxNativeBridge.PreparedTransport mxPreparedTransport;
    private final Object mxSecurityLock=new Object();
    private volatile com.opensaab.usb.MxSecurityTransport.Binding mxSecurityBinding;
    private volatile com.opensaab.usb.MxSecurityTransport mxSecurityTransport;
    private volatile boolean mxResumePending;
    private long mxSecurityGeneration;
    private long sessionStarted,beatStamp,beatObserved,mxSecurityUiAt;
    private final com.opensaab.usb.McpMenuCache mcpMenuCache=new com.opensaab.usb.McpMenuCache();
    private final com.opensaab.usb.AndroidMcp.Owner mcpOwner=new com.opensaab.usb.AndroidMcp.Owner(){
        public org.json.JSONObject state()throws Exception{return mcpState(true);}
        public org.json.JSONObject inspect()throws Exception{return mcpState(false);}
        public void close(){mcpMenuCache.close();}
        public boolean key(int code){if(mxSecurityAccess!=null)mxSecurityAccess.manualNavigation();com.opensaab.usb.InteractiveKeyPump p=keyPump;boolean accepted=running&&!stopping.get()&&p!=null&&permitMxKey(code)&&p.offer(String.format(Locale.ROOT,"0x%02x",code));if(accepted)offlineEvidence.input();return accepted;}
        public void startOffline(){if(!modeSelectionReady())return;cancelMxSecurityTransport();mxDevice=null;startSession();}
        public void stop(){stopSession("Stopped by AI control");}
    };
    private org.json.JSONObject mcpState(boolean fresh)throws Exception {
        org.json.JSONObject j=new org.json.JSONObject().put("session",running&&session!=null?session.getName():"").put("session_running",running).put("emulator_alive",process!=null&&process.isAlive()).put("mx_transport_retained",mxSecurityTransport!=null&&mxSecurityTransport.available()).put("busy",Tech2Companion.busy()||mxResumePending||(simulatorConnection!=null&&simulatorConnection.busy)||(hscanProbe!=null&&hscanProbe.busy)||com.opensaab.usb.FirmwareGate.busy()||com.opensaab.usb.SecurityAccessView.workflowBusy()).put("mode",mxDevice==null?"offline":mxModeName()).put("write_prompt_pending",mxWriteDialog!=null&&mxWriteDialog.isShowing()).put("input_idle",keyPump!=null&&keyPump.idle()).put("session_age_ms",running?android.os.SystemClock.elapsedRealtime()-sessionStarted:0);
        org.json.JSONObject cachedMenu=mcpMenuCache.get(running?session:null,fresh);
        if(running&&session!=null){
            File beat=new File(session,"emulator-heartbeat");if(beat.lastModified()!=beatStamp){beatStamp=beat.lastModified();beatObserved=android.os.SystemClock.elapsedRealtime();}
            j.put("emulator_heartbeat_age_ms",beatStamp==0?org.json.JSONObject.NULL:android.os.SystemClock.elapsedRealtime()-beatObserved);
            if(cachedMenu!=null)j.put("menu",cachedMenu);
            File statusFile=new File(session,"connection-status.json");if(statusFile.isFile()&&statusFile.length()<16384)j.put("connection",com.opensaab.usb.FirmwareStore.json(statusFile));
        }
        return j;
    }
    private void startMx(){startMx(false);}
    private void startMx(boolean resetCounters){if(!idleTool())return;selectVlinker((device,compatibility)->{try{if(device.getName()==null||!device.getName().startsWith("OBDLink MX")){status.setText("Select the OBDLink MX+ for original firmware diagnostics");return;}if(!resetCounters){chooseBluetoothMode(device,compatibility);return;}beginBluetoothStartup(device,compatibility,com.opensaab.usb.SessionModes.Mode.RESET);}catch(SecurityException denied){status.setText("Allow Nearby devices before connecting MX+");}});}

    private TextView status, console;
    private TextView vehicleSummary,connectionDate,authStatus,authDate;
    private String vehicleDetails="No saved vehicle connection";
    private final ExecutorService historyWorker=Executors.newSingleThreadExecutor();
    private final AtomicBoolean historyPending=new AtomicBoolean();
    private final Runnable historyRefresh=new Runnable(){public void run(){if(foreground){refreshVehicleHistory();ui.postDelayed(this,60000);}}};
    private ScrollView consoleScroll;
    private LcdView lcd;
    private Button start, offline;
    private View home, navigation;
    private SessionSheet.Console slimConsole;
    private com.opensaab.usb.SessionModeControl sessionMode;
    private com.opensaab.usb.VlinkerVehicleConnection simulatorConnection;
    private com.opensaab.usb.VlinkerDevicePicker bluetoothPicker;
    private com.opensaab.usb.VlinkerVehicleConnection hscanProbe;
    public android.app.Dialog hscanDialog;
    private org.json.JSONObject simulatorSnapshot;
    private TextView connectionStatus;
    private volatile com.opensaab.usb.PolicyBlock mxProgrammingPause;
    private String mxVersionNotice="";
    private Button cancelConnection;
    public android.app.AlertDialog adapterPicker;
    private com.opensaab.usb.AppUpdates.Reminder updateReminder;
    private com.opensaab.usb.SessionWorkspace workspace;
    private com.opensaab.usb.Tech2Controls controls;
    private LinearLayout details;
    private String compactVehicle="No vehicle connected", compactSecurity="";
    private final StringBuilder logs = new StringBuilder();
    private static final int[] DIGITS = {0x18,0x04,0x13,0x17,0x03,0x12,0x16,0x02,0x11,0x15};
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);launchOrigin=getIntent().getLongExtra("launch_origin_elapsed_ms",android.os.SystemClock.elapsedRealtime());com.opensaab.usb.BackNavigation.install(this,()->{if(!navigateBack())finish();});
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        previewContinued=state!=null&&state.getBoolean("preview_continued",false);
        if(!previewContinued){
            com.opensaab.usb.PreviewWelcome.show(this,()->{
                previewContinued=true;initializeWorkspace(null);
                if(foreground)startWorkspace();
                if(resumed){com.opensaab.usb.AndroidMcp.bind(this,mcpOwner);updateReminder.resume();}
                com.opensaab.usb.EmulatorHealthMonitor.offerPreviousCrash(this);
            });return;
        }
        initializeWorkspace(state);
    }
    private void initializeWorkspace(Bundle state) {
        details=new LinearLayout(this);details.setOrientation(LinearLayout.VERTICAL);
        vehicleSummary=label("Connect an adapter to identify your vehicle",14);details.addView(vehicleSummary);
        vehicleSummary.setOnClickListener(v->new android.app.AlertDialog.Builder(this).setTitle("Last vehicle").setMessage(vehicleDetails).setPositiveButton("Done",null).show());
        connectionDate=label("Last connection · Date unknown",13);details.addView(connectionDate);
        authStatus=label("auth_status: [N/A]",14);details.addView(authStatus);
        authDate=label("Timestamp unavailable",13);details.addView(authDate);
        status=label("Ready — connect an adapter or explore offline",13);details.addView(status);
        status.addTextChangedListener(new android.text.TextWatcher(){public void beforeTextChanged(CharSequence t,int a,int c,int f){}public void onTextChanged(CharSequence t,int a,int b,int c){updateWorkspace();}public void afterTextChanged(android.text.Editable e){}});
        lcd=new LcdView();console=label("Console: waiting for firmware",11);console.setTypeface(Typeface.MONOSPACE);
        consoleScroll=new ScrollView(this);consoleScroll.addView(console);
        controls=new com.opensaab.usb.Tech2Controls(this,lcd,consoleScroll,code->{if(code==0x10&&mxDevice==null)enqueue("enter");else key(code);});
        controls.setActions(this::showActions);
        health=new com.opensaab.usb.EmulatorHealthMonitor(this,()->stopSession("Preparing report"));
        lcdPump=new com.opensaab.usb.NativeLcdPump(frame->{if(frame!=null){if(!running||stopping.get())return;health.frame();offlineEvidence.frame();controls.showFirstUseGuide();}lcd.frame=frame;lcd.invalidate();});
        workspace=new com.opensaab.usb.SessionWorkspace(this,getApplicationInfo().loadLabel(getPackageManager()).toString(),controls,this::showAppMenu,()->com.opensaab.usb.SessionSheet.show(this,"Vehicle and security details",details));
        home = Tech2Companion.home(this, this::showEmulator, this::showReader, this::showActions, this::showAppMenu);
        if (home != null) {
            navigation = emulatorNavigation();
            workspace.addLaunchContent(navigation);
            workspace.findViewWithTag("session-menu").setContentDescription("Settings");
        }
        simulatorConnection=new com.opensaab.usb.SimulatorVehicleConnection(this,this::simulatorChanged);
        connectionStatus=label("",12);connectionStatus.setTag("connection-status");connectionStatus.setVisibility(View.GONE);workspace.addLaunch(connectionStatus);
        cancelConnection=new Button(this);cancelConnection.setText("Cancel");cancelConnection.setTag("cancel-connection");com.opensaab.usb.SessionStyle.button(cancelConnection,false);cancelConnection.setOnClickListener(v->{bluetoothHandoff.cancel();status.setText("Connection cancelled · Releasing adapter…");simulatorConnection.stop();});cancelConnection.setVisibility(View.GONE);workspace.addLaunch(cancelConnection);
        sessionMode=new com.opensaab.usb.SessionModeControl(this);workspace.addLaunchContent(sessionMode);
        TextView safety=label(com.opensaab.usb.ProgrammingGuard.NOTICE,13);safety.setTag("programming-safety");workspace.addLaunchContent(safety);
        start=new Button(this);start.setText("Connect and start");com.opensaab.usb.SessionStyle.button(start,true);start.setOnClickListener(v->selectAdapter("native_dtc",true));workspace.addLaunch(start);
        start.setTag("connect-start");
        sessionMode.onChange(this::refreshAdapterLabel);
        if (home == null) {
            Button securityStart=new Button(this);securityStart.setText("Get security access");securityStart.setTag("security-start");SessionStyle.button(securityStart,false);securityStart.setOnClickListener(v->chooseSecurityCollection());workspace.addLaunch(securityStart);
        }
        offline=new Button(this);offline.setText("Run without an adapter");offline.setTag("start-offline");com.opensaab.usb.SessionStyle.button(offline,false);offline.setOnClickListener(v->{if(idleTool()){mxDevice=null;startSession();}});workspace.addLaunch(offline);
        workspace.addLaunchContent(Tech2Companion.recordings(this));
        details.addView(label(com.opensaab.usb.AppUpdates.identity(this),13));
        updateReminder=new com.opensaab.usb.AppUpdates.Reminder(this,()->!running&&!Tech2Companion.busy());workspace.addLaunch(updateReminder.view());
        SessionStyle.stack(details);
        updateWorkspace();
        if (home == null) setContentView(workspace);
        else {
            FrameLayout pages = new FrameLayout(this);
            pages.addView(workspace);
            pages.addView(home);
            setContentView(pages);
            setEmulatorPage(state != null && state.getBoolean("slim_emulator"));
        }
        com.opensaab.usb.ProjectSupport.attachFooter(this);
        if(home==null && state==null && (getIntent().hasCategory(android.content.Intent.CATEGORY_LAUNCHER)||getIntent().getExtras()==null) && android.content.Intent.ACTION_MAIN.equals(getIntent().getAction()) && !new com.opensaab.usb.FirmwareStore(getFilesDir()).missing().isEmpty()){
            ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.FirmwareActivity.class)));return;
        }
        // Keep external launch extras out of the serial bench. Every read needs a visible action.
        if (home != null) return;
        // Public builds use visible user actions; legacy ADB auto-start hooks are development-only.
        if((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)==0)return;
        if(getIntent().getBooleanExtra("mdi_native",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.MdiUsbActivity.class).putExtras(getIntent()).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("nano_security_collect",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtras(getIntent()).putExtra("nano_security_collect",true).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("nano_full_native",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtras(getIntent()).putExtra("nano_full_native",true).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("native_key_status",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtras(getIntent()).putExtra("native_key_status",true).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("chipsoft_vin",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("vin_check",true)));
        else if(getIntent().getBooleanExtra("chipsoft_audible",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("audible",true)));
        else if(getIntent().getBooleanExtra("chipsoft_seeds",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("native_seeds",true)));
        else if(getIntent().getBooleanExtra("chipsoft_symbol_only",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("symbol_only",true)));
        else if(getIntent().getBooleanExtra("chipsoft_key_status",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("key_status",true)));
        else if(getIntent().getBooleanExtra("chipsoft_full_native",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("full_native",true)));
        else if(getIntent().getBooleanExtra("chipsoft_native",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("native_firmware",true)));
        else if(getIntent().getBooleanExtra("chipsoft_receive",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true).putExtra("receive_test",true)));
        else if(getIntent().getBooleanExtra("chipsoft_identity",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("auto_start",true)));
        else if(getIntent().getBooleanExtra("adapter_detector",false))ui.post(()->startActivity(new android.content.Intent(this,com.opensaab.usb.AdapterDetectorActivity.class)));
        else if(getIntent().hasExtra("nano_probe_mode")){
            // Bounded ADB harness inside the existing app, never a second APK.
            String mode=getIntent().getStringExtra("nano_probe_mode");
            if(Arrays.asList("identity","channel","channel-sw","channel-control","receive","voltage","vin","init","reboot").contains(mode)){
                android.content.Intent probe=new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtra("auto_start",true);
                if(mode.equals("channel") || mode.equals("channel-sw") || mode.equals("channel-control"))probe.putExtra("channel_test",true);
                if(mode.equals("channel-control"))probe.putExtra("skip_init",true);
                if(mode.equals("channel-sw"))probe.putExtra("channel_test_sw",true);
                if(mode.equals("receive"))probe.putExtra("receive_test",true);
                if(mode.equals("voltage"))probe.putExtra("dlc_voltage",true);
                if(mode.equals("vin"))probe.putExtra("hs_vin_check",true);
                if(mode.equals("init"))probe.putExtra("init_handshake",true);
                if(mode.equals("reboot"))probe.putExtra("reboot_nano",true);
                ui.post(()->startActivityForResult(probe,27));
            }else status.setText("Unknown Nano probe mode — no session started");
        }
        else if(getIntent().getBooleanExtra("native_engine_data",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtra("native_engine_data",true).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("native_clear_dtc",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtra("native_clear_dtc",true).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("native_dtc",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtra("native_dtc",true).putExtra("auto_start",true),27));
        else if(getIntent().getBooleanExtra("native_seed",false))ui.post(()->startActivityForResult(new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtra("native_seed",true).putExtra("auto_start",true),27));
    }
    private View emulatorNavigation() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        Button modes = new Button(this);
        modes.setText("Modes");
        modes.setTag("choose-mode");
        SessionStyle.button(modes, false);
        modes.setOnClickListener(v -> showModes());
        row.addView(modes, new LinearLayout.LayoutParams(-2, -2));
        TextView title = label("Tech 2 Emulator", 16);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(6), 0, dp(6), 0);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button diagnostics = new Button(this);
        diagnostics.setText("Diagnostics");
        SessionStyle.button(diagnostics, false);
        diagnostics.setOnClickListener(v -> showActions());
        row.addView(diagnostics, new LinearLayout.LayoutParams(-2, -2));
        return row;
    }

    private boolean atHome() { return home != null && home.getVisibility() == View.VISIBLE; }

    private void setEmulatorPage(boolean emulator) {
        if (home == null) return;
        home.setVisibility(emulator ? View.GONE : View.VISIBLE);
        workspace.setVisibility(emulator ? View.VISIBLE : View.GONE);
    }

    private boolean canSwitchMode() {
        if (modeSelectionReady() && idleTool() && mxSecurityTransport == null) return true;
        Toast.makeText(this, "Finish the current session first", Toast.LENGTH_SHORT).show();
        return false;
    }

    private void showModes() {
        if (canSwitchMode()) setEmulatorPage(false);
    }

    private void showEmulator() {
        if (!atHome() || !canSwitchMode()) return;
        setEmulatorPage(true);
        refreshAdapterLabel();
    }

    private void showReader() {
        if (atHome() && canSwitchMode()) Tech2Companion.show(this);
    }

    private boolean navigateBack() {
        if (running) { key(0x01); return true; }
        if (home == null || atHome()) return false;
        showModes();
        return true;
    }

    @Override protected void onActivityResult(int request,int result,android.content.Intent data) {
        super.onActivityResult(request,result,data);
        if (Tech2Companion.documentResult(this, request, result, data)) return;
        if(request==com.opensaab.usb.VlinkerDevicePicker.PERMISSION_REQUEST+1&&bluetoothPicker!=null)bluetoothPicker.refresh();
        if(request==27 && data!=null){String message=data.getStringExtra("summary");if(message!=null){append(message);status.setText(message);}}
    }
    private TextView label(String text, int size) {
        TextView t=new TextView(this); t.setText(text); t.setTextSize(size); t.setTextColor(0xffdce9f2); return t;
    }
    private void updateWorkspace(){
        if(workspace==null)return;
        workspace.mode(mxMode,mxDevice==null,running);
        if(updateReminder!=null)updateReminder.refresh();
        workspace.summary(running?status.getText().toString().replace("Emulation mode • Offline • No vehicle connection","Offline emulation · no vehicle connection"):status.getText()+"\n"+compactVehicle+(compactSecurity.isEmpty()?"":"\n"+compactSecurity));
        if(running&&mxDevice!=null&&mxVehicle!=null){
            android.widget.TextView security=mxSecurityAccess==null?null:mxSecurityAccess.findViewWithTag("security-state");
            workspace.summary(mxVehicle.description()+" · MX+\n"+mxMode.label+(mxVersionNotice.isEmpty()?"":" · Untested MX+ version (see Console)")+(security==null?"":"\n"+security.getText()));
        }
        if(!running&&simulatorSnapshot!=null&&simulatorSnapshot.optJSONObject("vehicle")!=null){
            org.json.JSONObject vehicle=simulatorSnapshot.optJSONObject("vehicle");
            workspace.summary((simulatorSnapshot.optBoolean("transport_retained_for_native")?"Vehicle identified · Preparing native session":"Vehicle identified · Adapter connection closed")+"\nVIN: "+vehicle.optString("vin")+"\n"+(vehicle.optString("adapter_label").isEmpty()?simulatorSnapshot.optString("description"):vehicle.optString("adapter_label")+" · "+vehicle.optString("adapter_voltage")));
        }
        if(sessionMode!=null){sessionMode.setVisibility(running?View.GONE:View.VISIBLE);sessionMode.available(!running&&!com.opensaab.usb.VlinkerVehicleConnection.active()&&!com.opensaab.usb.FirmwareGate.busy()&&!com.opensaab.usb.SecurityAccessView.workflowBusy());}
        if (home != null) {
            if (running && atHome()) setEmulatorPage(true);
            workspace.showSetup(!running);
            navigation.setVisibility(running ? View.GONE : View.VISIBLE);
        }
        if(start!=null)start.setVisibility(running?View.GONE:View.VISIBLE);
        if(offline!=null)offline.setVisibility(running?View.GONE:View.VISIBLE);
        if(start!=null&&simulatorConnection!=null)start.setEnabled(!com.opensaab.usb.VlinkerVehicleConnection.active());
        if(offline!=null&&simulatorConnection!=null)offline.setEnabled(!com.opensaab.usb.VlinkerVehicleConnection.active());
        if(cancelConnection!=null)cancelConnection.setVisibility(simulatorConnection.busy?View.VISIBLE:View.GONE);
    }
    private void simulatorChanged(org.json.JSONObject snapshot){
        if(!foreground||isDestroyed())return;
        simulatorSnapshot=snapshot;
        status.setText(snapshot.optString("message"));
        org.json.JSONObject vehicle=snapshot.optJSONObject("vehicle");
        if(vehicle==null){clearSimulatorIdentity();simulatorSnapshot=snapshot;status.setText(snapshot.optString("message"));}
        connectionStatus.setText(snapshot.optString("message"));connectionStatus.setVisibility(vehicle==null?View.GONE:View.VISIBLE);
        if(vehicle!=null){
            String description=snapshot.optString("description");
            String extra="";for(String field:new String[]{"gearbox","body"})if(!vehicle.optString(field).isEmpty())extra+="\n"+vehicle.optString(field);
            com.opensaab.usb.VinPrivacy.text(vehicleSummary,"VIN: "+vehicle.optString("vin")+"\n"+description+extra+"\n"+vehicle.optString("adapter_label")+" · "+vehicle.optString("adapter_voltage"));
            connectionDate.setText("Observed connection · "+vehicle.optString("observed_utc"));
            com.opensaab.usb.VehicleIdentity last=com.opensaab.usb.VehicleSession.read(new File(getFilesDir(),"last-vehicle.json"));
            com.opensaab.usb.VehicleHistoryStatus history=com.opensaab.usb.VehicleHistoryStatus.working(last,com.opensaab.usb.SecurityAccessStatus.read(new File(getNoBackupFilesDir(),"security-processing-status.properties")),com.opensaab.usb.SecuritySessionData.savedBytes(getFilesDir(),last),java.time.Instant.now());
            authStatus.setText(history.auth);authDate.setText(history.timestamp+"\nSaved emulator data · Vehicle access not verified");
            vehicleDetails=vehicleSummary.getText()+"\n"+connectionDate.getText()+"\n"+snapshot.optString("message");
        }
        updateWorkspace();
    }
    private void clearSimulatorIdentity(){
        simulatorSnapshot=null;if(connectionStatus!=null)connectionStatus.setVisibility(View.GONE);
        compactVehicle="No vehicle connected · tap for details";compactSecurity="";
        if(vehicleSummary!=null){vehicleSummary.setText("No current vehicle connection");connectionDate.setText("Last vehicle is saved history");authStatus.setText("auth_status: [N/A]");authDate.setText("Vehicle access not verified");vehicleDetails="No current vehicle connection. Last vehicle is saved history only.";}
        if(status!=null&&!running)status.setText("Ready — connect an adapter or explore offline");
    }
    private void chooseSecurityCollection(){
        if (Tech2Companion.busy()) return;
        if(mxSecurityAccess!=null&&mxDevice!=null&&(running||mxSecurityAccess.readyToProcess())){mxSecurityAccess.requestAccess();com.opensaab.usb.SessionSheet.show(this,"Vehicle and security details",details);return;}
        com.opensaab.usb.SecurityCollectionMode.choose(this,mode->{getIntent().putExtra(com.opensaab.usb.SecurityCollectionMode.EXTRA,mode);selectAdapter("native_seed",false);});
    }
    public android.app.Dialog showActions(){
        com.opensaab.usb.SessionSheet.Menu menu=new com.opensaab.usb.SessionSheet.Menu(this);
        if(home == null) addNanoAction(menu);
        menu.add("Get security access",this::chooseSecurityCollection);
        if(!running)menu.add("Read engine codes — HS-CAN",()->selectAdapter("dtc_read",false))
            .add("ECU information",()->selectAdapter("native_ecu_info",false))
            .add("Read DTC",()->selectAdapter("native_dtc",false))
            .add("Clear DTC",()->com.opensaab.usb.SessionSheet.confirmClear(this,()->selectAdapter("native_clear_dtc",false)))
            .add("Engine Data",()->selectAdapter("native_engine_data",false))
            .add("Reset misfire and knock counters",()->com.opensaab.usb.SessionSheet.confirmResetCounters(this,()->selectAdapter("native_reset_counters",false)));
        menu.add("Saved DTC reports",()->com.opensaab.usb.DtcReportView.showSavedReports(this));
        if (home != null) menu.add("Console", this::showEmulatorConsole);
        if (home == null || running) {
            menu.add(workspace.expanded()?"Show header":"Expand screen",workspace::toggleExpanded)
                .add(home==null?"App menu":"Settings",this::showAppMenu);
        }
        return menu.show(home != null && !running ? "Diagnostics" : "Actions");
    }

    private void addNanoAction(SessionSheet.Menu menu) {
        if(com.opensaab.usb.NanoRebootAction.available(this))menu.add("Reboot Nano",()->{if(idleTool())com.opensaab.usb.NanoRebootAction.choose(this);});
    }

    private void showEmulatorConsole() {
        slimConsole = new SessionSheet.Console(this, "Tech 2 Emulator",
                limit -> logs.length() == 0 ? "No emulator messages." : SessionSheet.latestLines(logs, limit),
                () -> logs.setLength(0));
        SessionSheet.show(this, "Console", slimConsole);
    }
    public android.app.Dialog showHscanProbe(){
        if (Tech2Companion.busy()) return null;
        if(com.opensaab.usb.MdiUsbActivity.sessionActive()||running||simulatorConnection.busy||(hscanProbe!=null&&hscanProbe.busy))return null;
        LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        content.addView(label("ECM-only reads · 500 kbit/s · fresh VIN per probe. Software identifiers are separate from adapter firmware. Codes retain raw status and are not cleared.",13));
        TextView result=label("No HS-CAN probe started.",13);result.setTag("hscan-result");result.setTypeface(android.graphics.Typeface.MONOSPACE);
        Button info=new Button(this);info.setText("Read ECM information — HS-CAN");info.setTag("hscan-read-info");com.opensaab.usb.SessionStyle.button(info,true);
        Button codes=new Button(this);codes.setText("Read engine codes — HS-CAN");codes.setTag("hscan-read-codes");com.opensaab.usb.SessionStyle.button(codes,false);
        Button cancel=new Button(this);cancel.setText("Stop test");com.opensaab.usb.SessionStyle.button(cancel,false);cancel.setEnabled(false);
        com.opensaab.usb.VlinkerVehicleConnection.Listener changed=snapshot->{if(!foreground||isDestroyed())return;result.setText(snapshot.optString("message"));boolean busy=hscanProbe!=null&&hscanProbe.busy;info.setEnabled(!busy);codes.setEnabled(!busy);cancel.setEnabled(busy);updateWorkspace();};
        hscanProbe=new com.opensaab.usb.SimulatorVehicleConnection(this,changed);
        java.util.function.Consumer<String> read=mode->{
            if(com.opensaab.usb.VlinkerVehicleConnection.active())return;
            Runnable begin=()->{hscanProbe.startProbe(mode);info.setEnabled(!hscanProbe.busy);codes.setEnabled(!hscanProbe.busy);cancel.setEnabled(hscanProbe.busy);updateWorkspace();};
            if(com.opensaab.usb.SimulatorVehicleConnection.available(this))begin.run();
            else selectVlinker((device,compatibility)->{hscanProbe=com.opensaab.usb.VlinkerVehicleConnection.direct(this,changed,device,compatibility);begin.run();});
        };
        info.setOnClickListener(v->read.accept("ecm_info"));codes.setOnClickListener(v->read.accept("ecm_dtc"));cancel.setOnClickListener(v->{if(hscanProbe!=null)hscanProbe.stop();});
        content.addView(info);content.addView(codes);content.addView(cancel);content.addView(result);
        Button saved=new Button(this);saved.setText("Saved DTC reports");saved.setTag("hscan-saved-reports");saved.setOnClickListener(v->{if(hscanProbe==null||!hscanProbe.busy)com.opensaab.usb.DtcReportView.showSavedReports(this);});content.addView(saved);
        com.opensaab.usb.SessionStyle.stack(content);com.opensaab.usb.SessionStyle.button(info,true);
        hscanDialog=com.opensaab.usb.SessionSheet.show(this,"HS-CAN ECM probe",content);hscanDialog.setOnDismissListener(dialog->{if(hscanProbe!=null)hscanProbe.stop();if(bluetoothPicker!=null)bluetoothPicker.close();});return hscanDialog;
    }
    private void showAppMenu(){
        com.opensaab.usb.SessionSheet.Menu menu=new com.opensaab.usb.SessionSheet.Menu(this);
        if(home==null && com.opensaab.usb.VlinkerVehicleConnection.available(this))menu.add("HS-CAN ECM probe",this::showHscanProbe);
        if(running&&mxDevice!=null&&!(mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR)&&!(mxMode==com.opensaab.usb.SessionModes.Mode.RESET))menu.add("Enable code clearing…",this::showMxWritePrompt);
        if(running)menu.add("Stop emulation",()->stopSession("Stopped by operator"));
        if (home == null) {
            addDeveloperTools(menu);
            menu.add("Run without an adapter",()->{if(idleTool()){mxDevice=null;startSession();}});
        }
        menu.add("Firmware selection",()->{if(idleTool())startActivity(new android.content.Intent(this,com.opensaab.usb.FirmwareActivity.class));})
            .add("Preferences",controls::showPreferences)
            .add("Adapter & advanced tools",this::showAdvanced)
            .add("Report issue",()->{if(idleTool())startActivity(new android.content.Intent(this,com.opensaab.usb.SupportReportActivity.class));});
        if (home == null) menu.add("Console",controls::showConsole);
        menu.add("Check for updates",()->{if(idleTool())com.opensaab.usb.AppUpdates.show(this);})
            .add("About / Support",()->{if(idleTool())com.opensaab.usb.ProjectSupport.show(this);})
            .add("Firmware controls help",controls::showHelp).show(home==null?"App menu":"Settings");
    }

    private void showAdvanced() {
        Runnable checks = () -> com.opensaab.usb.AdvancedFeatures.show(this,()->running||Tech2Companion.busy());
        if (home == null) { checks.run(); return; }
        SessionSheet.Menu menu = new SessionSheet.Menu(this);
        menu.add("Adapter setup and USB tests", checks);
        if (com.opensaab.usb.VlinkerVehicleConnection.available(this)) menu.add("HS-CAN ECM probe", this::showHscanProbe);
        addNanoAction(menu);
        addDeveloperTools(menu);
        menu.show("Adapter & advanced tools");
    }

    private void addDeveloperTools(SessionSheet.Menu menu) {
        if(com.opensaab.usb.SetupCleanup.available(this))menu.add("Remove installer",()->{if(idleTool())com.opensaab.usb.SetupCleanup.remove(this);});
        menu.add("AI control (MCP)",()->com.opensaab.usb.AndroidMcp.show(this));
        menu.add("MX+ firmware session…",()->{ if (atHome()) setEmulatorPage(true); startMx(); });
        menu.add("MX+ reset misfire and knock counters",()->new android.app.AlertDialog.Builder(this)
            .setTitle("Reset misfire and knock counters?")
            .setMessage("Start a T8 counter-reset session with MX+. Read the existing values first and keep the engine stopped. Only the original Reset Misfire and Knock Counters request is added to the read profile. Follow the firmware confirmation.")
            .setNegativeButton("Cancel",null).setPositiveButton("Continue",(d,w)->{if (atHome()) setEmulatorPage(true); startMx(true);}).show());
    }
    private boolean idleTool(){
        if (Tech2Companion.busy()) return false;
        if(com.opensaab.usb.MdiUsbActivity.sessionActive())return false;
        if((simulatorConnection!=null&&simulatorConnection.busy)||(hscanProbe!=null&&hscanProbe.busy))return false;
        if(!running&&!com.opensaab.usb.FirmwareGate.busy()&&!com.opensaab.usb.SecurityAccessView.workflowBusy())return true;
        Toast.makeText(this,"Stop the current session before opening this tool",Toast.LENGTH_LONG).show();return false;
    }
    private void key(int code) {
        if(mxSecurityAccess!=null)mxSecurityAccess.manualNavigation(); enqueue(String.format(Locale.ROOT,"0x%02x",code)); }
    /** The primary button always names the mode it will start. */
    private String modeSuffix(){
        return " · Full session";
    }
    private void refreshAdapterLabel(){
        if(start==null||running||atHome())return;
        android.hardware.usb.UsbManager usb=(android.hardware.usb.UsbManager)getSystemService(USB_SERVICE);
        List<android.hardware.usb.UsbDevice> found=new ArrayList<>();
        for(android.hardware.usb.UsbDevice d:usb.getDeviceList().values())if(com.opensaab.usb.AdapterCatalog.adapterCandidate(com.opensaab.usb.AdapterCatalog.identify(d.getVendorId(),d.getProductId())))found.add(d);
        String label="Connect and start";
        if(found.size()==1){com.opensaab.usb.AdapterProfile profile=com.opensaab.usb.AdapterCatalog.identify(found.get(0).getVendorId(),found.get(0).getProductId()).profile;
            if(profile!=null)label=profile.candidateLabel()+" · Connect and start";}
        start.setText(label+modeSuffix());
    }
    private void selectAdapter(String mode,boolean allowEmulation) {
        if (Tech2Companion.busy()) return;
        if (atHome()) setEmulatorPage(true);
        if(mxResumePending){status.setText("Preparing the retained MX+ connection…");return;}
        if(!com.opensaab.usb.SecurityAccessView.workflowBusy())cancelMxSecurityTransport();
        if(com.opensaab.usb.MdiUsbActivity.sessionActive()||com.opensaab.usb.VlinkerVehicleConnection.active()){status.setText("Finish the current connection first");return;}
        if(com.opensaab.usb.FirmwareGate.busy()){status.setText("Finish firmware installation first");return;}
        String missing=new com.opensaab.usb.FirmwareStore(getFilesDir()).missing();
        if(!missing.isEmpty()){status.setText("Firmware setup needed: "+missing);startActivity(new android.content.Intent(this,com.opensaab.usb.FirmwareActivity.class));return;}
        if(com.opensaab.usb.SecurityAccessView.workflowBusy()){status.setText("Finish security processing before starting another session");return;}
        if(running){status.setText(allowEmulation?"Stop the current session before starting another connection":com.opensaab.usb.DiagnosticPrerequisites.OFFLINE);return;}
        android.hardware.usb.UsbManager usb=(android.hardware.usb.UsbManager)getSystemService(USB_SERVICE);
        List<android.hardware.usb.UsbDevice> devices=new ArrayList<>();
        List<String> labels=new ArrayList<>();
        List<android.hardware.usb.UsbDevice> attached=new ArrayList<>(usb.getDeviceList().values());
        attached.sort(Comparator.comparing(android.hardware.usb.UsbDevice::getDeviceName));
        for(android.hardware.usb.UsbDevice device:attached){
            com.opensaab.usb.AdapterCatalog.Match match=com.opensaab.usb.AdapterCatalog.identify(device.getVendorId(),device.getProductId());
            if(!com.opensaab.usb.AdapterCatalog.adapterCandidate(match))continue;
            devices.add(device);
            String label=match.profile!=null?match.profile.candidateLabel():match.family.equals("generic_rndis")?match.label+" · identity unverified":match.label+" — not supported yet";
            labels.add(label+"\nUSB "+device.getDeviceName());
        }
        boolean localMac=allowEmulation&&com.opensaab.usb.SimulatorVehicleConnection.available(this);
        boolean bluetooth=com.opensaab.usb.VlinkerVehicleConnection.available(this)&&com.opensaab.usb.SessionModes.bluetoothActionAvailable(mode,allowEmulation);
        if(bluetooth){clearSimulatorIdentity();labels.add(0,"Bluetooth adapters");}
        if(!bluetooth&&devices.size()==1&&com.opensaab.usb.AdapterCatalog.supported(com.opensaab.usb.AdapterCatalog.identify(devices.get(0).getVendorId(),devices.get(0).getProductId()))){
            connectAdapter(devices.get(0),mode,!allowEmulation);return;
        }
        android.app.AlertDialog.Builder picker=new android.app.AlertDialog.Builder(this).setTitle("Select adapter");
        if(devices.isEmpty()&&!bluetooth){
            new com.opensaab.usb.ConnectionAttempt(this,com.opensaab.usb.ConnectionAttempt.Adapter.SELECTION)
                .finish(com.opensaab.usb.ConnectionAttempt.Outcome.FAILED,com.opensaab.usb.ConnectionAttempt.Reason.NO_ADAPTER);
            picker.setMessage((allowEmulation?"No supported adapter detected.":com.opensaab.usb.DiagnosticPrerequisites.OFFLINE)+" Connect a USB adapter, then tap Refresh. If this keeps happening, use "+(home==null?"App menu":"Settings")+" → Report issue.");
        }
        else picker.setItems(labels.toArray(new String[0]),(dialog,index)->{
            if(bluetooth&&index==0){
                if(!allowEmulation&&(mode.equals("dtc_read")||mode.equals("native_ecu_info"))){showHscanProbe();return;}
                if(com.opensaab.usb.SessionModes.bluetoothAction(mode)!=null){
                    final com.opensaab.usb.SessionModes.Mode requested=com.opensaab.usb.SessionModes.bluetoothAction(mode);
                    selectVlinker((device,compatibility)->beginBluetoothStartup(device,compatibility,requested));return;
                }
                Runnable begin=()->{clearSimulatorIdentity();status.setText("Opening selected adapter · Reading a fresh vehicle VIN…");simulatorConnection.start();updateWorkspace();};
                if(localMac)begin.run();else selectVlinker(this::chooseBluetoothMode);
            }else connectAdapter(devices.get(index-(bluetooth?1:0)),mode,!allowEmulation);
        });
        picker.setPositiveButton("Refresh",(dialog,which)->selectAdapter(mode,allowEmulation));
        picker.setNegativeButton("Cancel",null);
        if(allowEmulation)picker.setNeutralButton(home==null?"Run in emulation mode":"Run without an adapter",(dialog,which)->{mxDevice=null;startSession();});
        adapterPicker=picker.show();
    }
    private boolean modeSelectionReady(){return !Tech2Companion.busy()&&foreground&&resumed&&!isDestroyed()&&!running&&!mxResumePending&&!com.opensaab.usb.FirmwareGate.busy()&&!com.opensaab.usb.SecurityAccessView.workflowBusy()&&!com.opensaab.usb.VlinkerVehicleConnection.active();}
    private com.opensaab.usb.SessionModes.Mode selectedSessionMode(com.opensaab.usb.SessionModes.Capabilities caps){
        if(!modeSelectionReady())return null;
        com.opensaab.usb.SessionModes.Mode selected=com.opensaab.usb.SessionModes.normalConnectionMode(caps);
        if(selected==null){
            status.setText("Full firmware sessions are unavailable for "+caps.adapter+". "+caps.explanation);
            return null;
        }
        return selected;
    }
    private void chooseBluetoothMode(android.bluetooth.BluetoothDevice device,boolean compatibility){
        String family="bluetooth";try{if(device.getName()!=null&&device.getName().startsWith("OBDLink MX"))family="mxplus";}catch(SecurityException denied){status.setText("Allow Nearby devices before connecting");return;}
        com.opensaab.usb.SessionModes.Capabilities caps=com.opensaab.usb.SessionModes.forAdapter(family,false);
        com.opensaab.usb.SessionModes.Mode selected=selectedSessionMode(caps);
        if(selected!=null)beginBluetoothStartup(device,compatibility,selected);
    }
    private void beginBluetoothStartup(android.bluetooth.BluetoothDevice device,boolean compatibility,com.opensaab.usb.SessionModes.Mode selectedMode){
        beginBluetoothStartup(device,compatibility,selectedMode,null);
    }
    private void beginBluetoothStartup(android.bluetooth.BluetoothDevice device,boolean compatibility,com.opensaab.usb.SessionModes.Mode selectedMode,com.opensaab.usb.MxNativeBridge.PreparedTransport retained){
        if(!modeSelectionReady()){if(retained!=null)retained.close();return;}
        if(selectedMode==null){if(retained!=null)retained.close();status.setText("Choose a session mode before connecting");return;}
        if(retained==null&&mxSecurityTransport!=null)cancelMxSecurityTransport();
        final String consent=selectedMode!=com.opensaab.usb.SessionModes.Mode.READ?java.time.Instant.now().toString():null;
        final long attempt=bluetoothHandoff.begin();
        simulatorConnection=com.opensaab.usb.VlinkerVehicleConnection.directForNative(this,snapshot->{
            if(!bluetoothHandoff.current(attempt)){if(!running&&!com.opensaab.usb.VlinkerVehicleConnection.active())updateWorkspace();return;}
            if(!snapshot.optBoolean("startup_terminal")){simulatorChanged(snapshot);return;}
            org.json.JSONObject receipt=snapshot.optJSONObject("startup_report"),vehicle=snapshot.optJSONObject("vehicle");
            String transportAttempt=snapshot.optString("attempt_id");
            boolean nativeReady=simulatorConnection.nativeTransportReady(transportAttempt);
            org.json.JSONObject handoff=receipt==null?null:receipt.optJSONObject("native_transport_handoff");
            boolean verified=receipt!=null&&vehicle!=null&&receipt.optString("status").equals("vin_received")
                &&nativeReady&&!receipt.optBoolean("bluetooth_closed",true)&&handoff!=null&&handoff.optBoolean("retained")
                &&handoff.optString("target").equals("mxplus-native")&&handoff.optString("attempt_id").equals(transportAttempt)&&!transportAttempt.isEmpty()
                &&!receipt.optBoolean("automatic_replay",true)
                &&receipt.optInt("host_vehicle_request_attempts")==1&&receipt.optInt("host_vehicle_requests_written")==1
                &&receipt.optJSONObject("result")!=null&&receipt.optJSONObject("result").optString("adapter_model").equals(vehicle.optString("adapter_model"));
            boolean available=new File(getApplicationInfo().nativeLibraryDir,com.opensaab.usb.AppBuildProfile.mxWorker(MainActivity.this)).canExecute();
            boolean ready=bluetoothHandoff.finish(attempt,foreground&&!isDestroyed()&&!running&&available
                &&!com.opensaab.usb.FirmwareGate.busy()&&!com.opensaab.usb.SecurityAccessView.workflowBusy(),
                !simulatorConnection.busy&&nativeReady,snapshot.optString("state"),
                vehicle==null?"":vehicle.optString("adapter_model"),verified);
            if(ready){
                // Consume this exact verified socket once; never close/reconnect
                // between discovery and native firmware or replay a VIN request.
                mxDevice=device;mxCompatibility=compatibility;mxMode=selectedMode;mxConsentUtc=consent;
                org.json.JSONObject identified=receipt.optJSONObject("result");
                mxVersionNotice=identified==null||identified.isNull("firmware_notice")?"":identified.optString("firmware_notice");
                mxVehicle=com.opensaab.usb.VehicleSession.read(new File(getFilesDir(),"last-vehicle.json"));
                if(mxVehicle==null||!mxVehicle.vin.equals(vehicle.optString("vin"))||!mxVehicle.observedUtc.equals(vehicle.optString("observed_utc"))||(mxExpectedVin!=null&&!mxExpectedVin.equals(mxVehicle.vin))){simulatorConnection.discardNativeTransport();mxExpectedVin=null;status.setText("Vehicle changed or verified identity missing · reconnect and collect again");return;}
                mxPreparedTransport=simulatorConnection.takeNativeTransport(transportAttempt);
                mxExpectedVin=null;
                status.setText("Vehicle identified · Starting original firmware…");startSession();
                if(!running&&mxPreparedTransport!=null){mxPreparedTransport.close();mxPreparedTransport=null;}
            }else{simulatorConnection.discardNativeTransport();simulatorChanged(snapshot);}
        },device,compatibility,retained);
        clearSimulatorIdentity();status.setText("Opening selected adapter · Reading a fresh vehicle VIN…");
        simulatorConnection.start();updateWorkspace();
    }
    private void selectVlinker(com.opensaab.usb.VlinkerDevicePicker.Selection selected){
        if(bluetoothPicker!=null)bluetoothPicker.close();
        bluetoothPicker=new com.opensaab.usb.VlinkerDevicePicker(this,(device,compatibility)->{if(foreground&&!isDestroyed()&&!running&&!com.opensaab.usb.VlinkerVehicleConnection.active())selected.selected(device,compatibility);});bluetoothPicker.show();
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);if(foreground&&bluetoothPicker!=null)bluetoothPicker.permissionsResult(request);
    }
    private void connectAdapter(android.hardware.usb.UsbDevice chosen,String mode,boolean shortcut){
        if(!mode.equals("native_dtc")){connectAdapterInMode(chosen,mode,shortcut,null);return;}
        com.opensaab.usb.AdapterCatalog.Match match=com.opensaab.usb.AdapterCatalog.identify(chosen.getVendorId(),chosen.getProductId());
        String family=com.opensaab.usb.MdiAdapter.candidate(match)?"mdi":match.backend()==com.opensaab.usb.AdapterProfile.Backend.CHIPSOFT_PRO?"chipsoft":match.backend()==com.opensaab.usb.AdapterProfile.Backend.VCX_NANO?"nano":"unsupported";
        if(family.equals("unsupported")){status.setText("This adapter's firmware connection is unavailable");return;}
        boolean privateBuild=(getApplicationInfo().flags&android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0;
        com.opensaab.usb.SessionModes.Mode selected=selectedSessionMode(com.opensaab.usb.SessionModes.forAdapter(family,privateBuild));
        if(selected!=null)connectAdapterInMode(chosen,mode,shortcut,selected);
    }
    private void connectAdapterInMode(android.hardware.usb.UsbDevice chosen,String mode,boolean shortcut,com.opensaab.usb.SessionModes.Mode selectedMode){
        android.hardware.usb.UsbManager usb=(android.hardware.usb.UsbManager)getSystemService(USB_SERVICE);
        android.hardware.usb.UsbDevice current=usb.getDeviceList().get(chosen.getDeviceName());
        if(current==null || current.getDeviceId()!=chosen.getDeviceId()
            || current.getVendorId()!=chosen.getVendorId() || current.getProductId()!=chosen.getProductId()){
            status.setText("Selected adapter disconnected — select again");return;
        }
        com.opensaab.usb.AdapterCatalog.Match match=com.opensaab.usb.AdapterCatalog.identify(current.getVendorId(),current.getProductId());
        if(com.opensaab.usb.MdiAdapter.candidate(match)){
            if(!com.opensaab.usb.MdiAdapter.packaged(this)){status.setText("MDI support is unavailable for this app architecture");return;}
            android.content.Intent mdi=new android.content.Intent(this,com.opensaab.usb.MdiUsbActivity.class)
                .putExtra("mdi_security_request",mode.equals("native_seed"))
                .putExtra("mdi_security_collect",mode.equals("native_seed"))
                .putExtra(com.opensaab.usb.SecurityCollectionMode.EXTRA,com.opensaab.usb.SecurityCollectionMode.from(getIntent())).putExtra(com.opensaab.usb.SecurityCollectionMode.PLATFORM_EXTRA,getIntent().getStringExtra(com.opensaab.usb.SecurityCollectionMode.PLATFORM_EXTRA))
                .putExtra("usb_device_name",current.getDeviceName()).putExtra("auto_start",true);
            Runnable begin=()->{clearSimulatorIdentity();status.setText("Opening selected MDI USB adapter…");startActivityForResult(mdi,27);};
            if(shortcut&&!mode.equals("native_seed"))new android.app.AlertDialog.Builder(this).setTitle("MDI original firmware")
                .setMessage("Use the original firmware menus for this MDI operation. Automatic menu shortcuts are not available yet.")
                .setNegativeButton("Cancel",null).setPositiveButton("Connect and start",(dialog,which)->begin.run()).show();
            else begin.run();
            return;
        }
        android.content.Intent launch;
        if(selectedMode==null&&(mode.equals("dtc_read") || (!shortcut && mode.equals("native_dtc") && match.backend()==com.opensaab.usb.AdapterProfile.Backend.CHIPSOFT_PRO))){
            if(match.backend()!=com.opensaab.usb.AdapterProfile.Backend.CHIPSOFT_PRO){android.widget.Toast.makeText(this,"Direct HS-CAN engine-code reading currently requires Chipsoft",android.widget.Toast.LENGTH_LONG).show();return;}
            launch=new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class).putExtra("dtc_read",true);
        }else if(match.backend()==com.opensaab.usb.AdapterProfile.Backend.VCX_NANO){
            if(mode.equals("native_ecu_info")){status.setText("ECU information shortcut is not supported for VCX Nano yet");return;}
            String nanoMode=selectedMode!=null?com.opensaab.usb.SessionModes.usbFlag("nano",selectedMode,(getApplicationInfo().flags&android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0):mode.equals("native_seed")?"nano_security_collect":mode;
            launch=new android.content.Intent(this,com.opensaab.usb.NanoProbeActivity.class).putExtra(nanoMode,true);
        }else if(match.backend()==com.opensaab.usb.AdapterProfile.Backend.CHIPSOFT_PRO){
            boolean restricted=selectedMode==null?getSharedPreferences("adapter_settings",MODE_PRIVATE).getBoolean("chipsoft_restricted",false):selectedMode==com.opensaab.usb.SessionModes.Mode.READ;
            if(selectedMode!=null)getSharedPreferences("adapter_settings",MODE_PRIVATE).edit().putBoolean("chipsoft_restricted",restricted).apply();
            if(restricted && (mode.equals("native_seed") || mode.equals("native_clear_dtc") || mode.equals("native_reset_counters"))){
                status.setText("Connect again and choose Full session for this operation");
                android.widget.Toast.makeText(this,"This session is read-only. Connect again and choose Full session for this operation.",android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            launch=new android.content.Intent(this,com.opensaab.usb.ChipsoftUsbActivity.class)
                // Bind the explicit choice; legacy operation-specific callers retain their existing authority.
                // ADB automation profiles remain independent of this UI setting.
                .putExtra(selectedMode!=null?com.opensaab.usb.SessionModes.usbFlag("chipsoft",selectedMode,false):restricted?"native_firmware":mode.equals("native_seed")?"native_seeds":"full_native",true);
            if(shortcut&&!mode.equals("native_seed"))launch.putExtra("menu_shortcut",mode);
        }else{status.setText("This adapter is detected, but its Android driver is not ready");return;}
        status.setText(match.profile.openingMessage());
        android.util.Log.i("OpenSaabAdapters","BACKEND_SELECTED backend="+match.backend()+" identity_verified=false probe="+match.profile.probeExecutable);
        startActivityForResult(launch.putExtra("usb_device_name",chosen.getDeviceName()).putExtra("auto_start",true).putExtra(com.opensaab.usb.SecurityCollectionMode.EXTRA,com.opensaab.usb.SecurityCollectionMode.from(getIntent())).putExtra(com.opensaab.usb.SecurityCollectionMode.PLATFORM_EXTRA,getIntent().getStringExtra(com.opensaab.usb.SecurityCollectionMode.PLATFORM_EXTRA)),27);
    }
    private String mxModeName(){return mxMode==com.opensaab.usb.SessionModes.Mode.FULL?"mxp_full_native":mxMode==com.opensaab.usb.SessionModes.Mode.SEEDS?"mxp_seeds":mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR?"mxp_clear_dtc":mxMode==com.opensaab.usb.SessionModes.Mode.RESET?"mxp_reset_counters":"mxp_read";}
    private String mxSummary(){return "MX+ · "+mxMode.badge();}
    private void configureMxSecurity(){
        if(mxSecurityAccess!=null){mxSecurityAccess.close();details.removeView(mxSecurityAccess);mxSecurityAccess=null;}
        if(mxDevice==null)return;
        mxSecurityAccess=new com.opensaab.usb.SecurityAccessView(this,mxMode==com.opensaab.usb.SessionModes.Mode.SEEDS,()->session,
            ()->running||!mxCleanupConfirmed,()->stopSession("Closing for security workflow"),
            ()->{if(modeSelectionReady()&&mxCleanupConfirmed){mxExpectedVin=mxVehicle==null?null:mxVehicle.vin;beginBluetoothStartup(mxDevice,mxCompatibility,com.opensaab.usb.SessionModes.Mode.SEEDS);}},this::resumeMxSecurity);
        mxSecurityAccess.manualResume();
        mxSecurityAccess.setProcessingLifecycle(new com.opensaab.usb.SecurityAccessView.ProcessingLifecycle(){
            public void stopping(File run)throws Exception{prepareMxSecurityTransport(run);}
            public void imported(File run,String beforeHash,String afterHash){confirmMxSecurityImport(run,beforeHash,afterHash);}
            public void failed(){cancelMxSecurityTransport();}
            public String continuationMessage(){return mxSecurityTransport!=null&&mxSecurityTransport.available()
                ?"[POST-AUTH] Security data imported. MX+ connection retained. Tap Continue firmware; the VIN is checked again before the original firmware starts."
                :"[POST-AUTH] Security data imported. Tap Continue firmware to reconnect; the VIN is checked again.";}
        });
        mxSecurityAccess.setFirmwareRunning(()->running);
        mxSecurityAccess.setMenuKey(code->{com.opensaab.usb.InteractiveKeyPump pump=keyPump;return foreground&&running&&!stopping.get()&&pump!=null&&pump.offer(String.format(Locale.ROOT,"0x%02x",code));});
        details.addView(mxSecurityAccess);
    }
    private void prepareMxSecurityTransport(File run)throws Exception{
        cancelMxSecurityTransport();
        com.opensaab.usb.MxNativeBridge bridge=mxBridge;
        if(run==null||run!=session||!running||stopping.get()||bridge==null||mxDevice==null||mxVehicle==null)return;
        com.opensaab.usb.MxSecurityTransport.Binding binding=new com.opensaab.usb.MxSecurityTransport.Binding(run,new File(getFilesDir(),"firmware/card.bin"),mxDevice.getAddress(),mxCompatibility,mxVehicle.vin);
        synchronized(mxSecurityLock){bridge.armSecurityHandoff();mxSecurityBinding=binding;}
    }
    private void cancelMxSecurityTransport(){
        com.opensaab.usb.MxSecurityTransport retained;com.opensaab.usb.MxNativeBridge bridge;
        synchronized(mxSecurityLock){mxSecurityGeneration++;mxResumePending=false;mxSecurityBinding=null;retained=mxSecurityTransport;mxSecurityTransport=null;bridge=mxBridge;}
        if(bridge!=null)bridge.cancelSecurityHandoff();if(retained!=null)retained.close();
    }
    private void confirmMxSecurityImport(File run,String beforeHash,String afterHash){
        com.opensaab.usb.MxSecurityTransport retained=mxSecurityTransport;com.opensaab.usb.MxSecurityTransport.Binding binding=mxSecurityBinding;
        if(retained==null||binding==null)return;
        try{
            if(run!=session||!binding.run.equals(run.getCanonicalFile())||com.opensaab.usb.FirmwareGate.sessionActive()
                ||!com.opensaab.usb.SsaCardImport.hash(binding.card).equals(afterHash))throw new IOException("Security working card changed after import");
            retained.imported(run,binding.card,beforeHash,afterHash);
        }catch(Exception lost){cancelMxSecurityTransport();android.util.Log.w("OpenSaabMx","Imported data retained; Bluetooth handoff unavailable");}
    }
    private void resumeMxSecurity(){
        if(mxDevice==null||mxVehicle==null){status.setText("Security data imported · Connect and start to reconnect MX+. Vehicle identity will be checked again.");return;}
        if(!modeSelectionReady()||!mxCleanupConfirmed){status.setText("Security data imported · MX+ is still closing. Tap Continue firmware again in a moment.");return;}
        // Same adapter, same pairing choice; a security task continues in Full unless a narrower write mode was running.
        com.opensaab.usb.SessionModes.Mode resume=(mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR||mxMode==com.opensaab.usb.SessionModes.Mode.RESET)?mxMode:com.opensaab.usb.SessionModes.Mode.FULL;
        Runnable go=()->{
            if(!modeSelectionReady()||!mxCleanupConfirmed||mxDevice==null||mxVehicle==null)return;
            if(resume==com.opensaab.usb.SessionModes.Mode.FULL){com.opensaab.usb.SessionModeControl.remember(this,resume);if(sessionMode!=null)sessionMode.reload();}
            mxExpectedVin=mxVehicle.vin;
            com.opensaab.usb.MxSecurityTransport retained=mxSecurityTransport;com.opensaab.usb.MxSecurityTransport.Binding binding=mxSecurityBinding;
            if(retained==null||binding==null||!retained.available()){
                cancelMxSecurityTransport();status.setText("Security data imported · Reconnecting MX+ in "+resume.label+" · re-reading VIN…");
                beginBluetoothStartup(mxDevice,mxCompatibility,resume);return;
            }
            final long generation;synchronized(mxSecurityLock){mxResumePending=true;generation=mxSecurityGeneration;}
            status.setText("Security data imported · Preparing retained MX+ connection…");
            new Thread(()->{
                com.opensaab.usb.MxNativeBridge.PreparedTransport prepared=null;String error=null;
                try(com.opensaab.usb.FirmwareGate.Lease lease=com.opensaab.usb.FirmwareGate.use()){
                    prepared=retained.claim(session,binding.card,mxDevice.getAddress(),mxCompatibility,mxExpectedVin,com.opensaab.usb.SsaCardImport.hash(binding.card));
                }catch(Exception failed){error=failed.getMessage();retained.close();}
                final com.opensaab.usb.MxNativeBridge.PreparedTransport ready=prepared;final String failure=error;
                ui.post(()->{
                    synchronized(mxSecurityLock){if(generation!=mxSecurityGeneration||!foreground||isDestroyed()||session==null||!sameFile(session,binding.run)){
                        if(ready!=null)ready.close();return;}mxResumePending=false;mxSecurityTransport=null;mxSecurityBinding=null;}
                    if(ready==null){status.setText("Security data preserved · "+failure+". Tap Continue firmware to reconnect.");return;}
                    status.setText("MX+ connection retained · Re-reading the vehicle VIN…");beginBluetoothStartup(mxDevice,mxCompatibility,resume,ready);
                });
            },"mx-security-resume").start();
        };
        if(resume==mxMode){go.run();return;}
        // Moving from Read/collection to Full is always an explicit, named choice.
        new android.app.AlertDialog.Builder(this).setTitle("Continue in Full session?")
            .setMessage(com.opensaab.usb.SessionModes.headline(resume)+"\n"+com.opensaab.usb.SessionModes.detail(resume)+"\n\nThe MX+ connection is checked and the VIN is read again.")
            .setNegativeButton("Cancel",null).setPositiveButton("Continue in Full session",(d,w)->go.run()).show();
    }
    private boolean permitMxKey(int code){
        if(mxDevice==null)return true;
        if(mxWriteDialog!=null&&mxWriteDialog.isShowing())return false;
        if((mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR)||mxMode==com.opensaab.usb.SessionModes.Mode.FULL)return true;
        try{
            org.json.JSONObject menu=mcpMenuCache.get(session,true);if(menu==null)return false;
            org.json.JSONObject selected=menu.optJSONObject("selection");String selectedText=selected==null?"":selected.optString("text");
            org.json.JSONArray entries=menu.optJSONArray("entries");
            if(entries!=null)for(int i=0;i<entries.length();i++){
                org.json.JSONObject entry=entries.getJSONObject(i);String label=entry.optString("label");
                boolean active=entry.optBoolean("selected")||(!selectedText.isEmpty()&&selectedText.endsWith(label));
                if(com.opensaab.usb.MxWriteAccess.clearEntry(label,entry.optInt("encoder",-1),active,code)){showMxWritePrompt();return false;}
            }
            // Also cover a previously reached original confirmation. No/EXIT remain read-only.
            String title=menu.optString("text").split("\n",2)[0].trim();
            if(com.opensaab.usb.MxWriteAccess.clearEntry(title,8,false,code)){showMxWritePrompt();return false;}
            return true;
        }catch(Exception unavailable){status.setText("Wait for a current firmware menu before sending a key");return false;}
    }
    private void showMxWritePrompt(){
        if(!running||stopping.get()||mxDevice==null||(mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR)||mxMode==com.opensaab.usb.SessionModes.Mode.FULL||mxWriteDialog!=null)return;
        final File current=session;final long generation=++mxChoiceGeneration;
        com.opensaab.usb.SessionDiagnostics.record(current,com.opensaab.usb.SessionDiagnostics.Event.WRITE_ACCESS_REQUESTED);
        mxWriteDialog=new android.app.AlertDialog.Builder(this).setTitle("Enable code clearing?")
            .setMessage(((mxMode==com.opensaab.usb.SessionModes.Mode.RESET)?"This counter-reset session does not allow code clearing. ":"This session is read-only. ")+"Clearing codes erases stored diagnostic information and may reset readiness monitors. Proceed starts a code-clearing session after the adapter is released and restarts the firmware menus. You must choose Clear Codes and confirm again there. No command is replayed automatically.")
            .setNegativeButton((mxMode==com.opensaab.usb.SessionModes.Mode.RESET)?"Keep current session":"Stay read-only",(d,which)->{
                com.opensaab.usb.AndroidMcp.manual();com.opensaab.usb.SessionDiagnostics.record(current,com.opensaab.usb.SessionDiagnostics.Event.WRITE_ACCESS_DECLINED);
            })
            .setPositiveButton("Proceed",(d,which)->{
                com.opensaab.usb.AndroidMcp.manual();
                if(generation!=mxChoiceGeneration||!foreground||isDestroyed()||!running||stopping.get()||session!=current)return;
                if(!mxWriteAccess.begin(current.getName()))return;
                mxPendingConsentUtc=java.time.Instant.now().toString();
                com.opensaab.usb.SessionDiagnostics.record(current,com.opensaab.usb.SessionDiagnostics.Event.WRITE_ACCESS_CONSENTED);
                stopSession("Switching to code-clearing session");
            }).create();
        mxWriteDialog.setOnCancelListener(d->{com.opensaab.usb.AndroidMcp.manual();com.opensaab.usb.SessionDiagnostics.record(current,com.opensaab.usb.SessionDiagnostics.Event.WRITE_ACCESS_DECLINED);});
        mxWriteDialog.setOnDismissListener(d->{mxWriteDialog=null;});mxWriteDialog.show();
    }
    private static boolean sameFile(File a,File b){try{return a!=null&&b!=null&&a.getCanonicalFile().equals(b.getCanonicalFile());}catch(IOException unavailable){return false;}}
    private static boolean mxProtocolCleanupConfirmed(File run){
        try{
            File trace=new File(run,"obdlink-native-transcript-private.jsonl");
            try(java.io.RandomAccessFile input=new java.io.RandomAccessFile(trace,"r")){
                input.seek(Math.max(0,input.length()-4096));byte[] tail=new byte[(int)(input.length()-input.getFilePointer())];input.readFully(tail);
                String[] lines=new String(tail,StandardCharsets.UTF_8).trim().split("\n");
                org.json.JSONObject event=new org.json.JSONObject(lines[lines.length-1]).optJSONObject("event");return event!=null&&event.optString("cleanup").equals("confirmed")&&event.optString("protocol_cleanup").equals("succeeded");
            }
        }catch(Exception unconfirmed){return false;}
    }
    private void enqueue(String command) {
        if (!running || stopping.get()) { status.setText("Tap Start to select an adapter or emulation mode"); return; }
        if(mxDevice!=null&&command.equals("enter"))command="0x10";
        if(mxDevice!=null&&!permitMxKey(Integer.parseInt(command.substring(2),16)))return;
        com.opensaab.usb.AndroidMcp.manual();
        health.input();
        com.opensaab.usb.InteractiveKeyPump pump=keyPump;
        if(pump==null || !pump.offer(command)) status.setText("Key queue full or firmware starting — wait for the menu");
        else offlineEvidence.input();
    }
    private void append(String line) {
        // Called on the UI thread; bound both the retained and visible console.
        logs.append(line.replaceAll("\\x1b\\[[0-9;]*m", "")).append('\n');
        if(logs.length()>12000) logs.delete(0,logs.length()-8000);
        consoleDirty=true;
        if(line.startsWith("SESSION:")) status.setText(line.substring(8).trim());
    }
    private void startSession() {
        if(!previewContinued || Tech2Companion.busy())return;
        if(com.opensaab.usb.MdiUsbActivity.sessionActive()||com.opensaab.usb.VlinkerVehicleConnection.active())return;
        bluetoothHandoff.cancel();clearSimulatorIdentity();
        if(running || !foreground || com.opensaab.usb.SecurityAccessView.workflowBusy()) return;
        if(com.opensaab.usb.FirmwareGate.busy()){status.setText("Finish firmware installation first");return;}
        String missing=new com.opensaab.usb.FirmwareStore(getFilesDir()).missing();
        if(!missing.isEmpty()){status.setText("Firmware setup needed: "+missing);startActivity(new android.content.Intent(this,com.opensaab.usb.FirmwareActivity.class));return;}
        File firmware=new File(getFilesDir(),"firmware");
        if(getFilesDir().getUsableSpace()<64L*1024*1024) { status.setText("Need 64 MB free for session logs"); return; }
        configureMxSecurity();mxCleanupConfirmed=false;
        if(com.opensaab.usb.DemandStartup.enabled(this)){startup=new com.opensaab.usb.StartupMeasurement(this,autoStarted?android.os.SystemClock.elapsedRealtime():launchOrigin);autoStarted=true;}
        mxProgrammingPause=null;offlineBackgroundStop=null;running=true; stopping.set(false); logs.setLength(0);consoleDirty=true;
        start.setEnabled(false); lcd.frame=null; lcd.invalidate();
        status.setText(mxDevice==null?"Emulation mode • Offline • No vehicle connection":((mxMode==com.opensaab.usb.SessionModes.Mode.RESET)?"MX+ counter-reset session • Starting original firmware":mxSummary()+" · Starting original firmware"));
        if(mxDevice!=null&&mxVehicle!=null){com.opensaab.usb.VinPrivacy.text(vehicleSummary,"VIN: "+mxVehicle.vin+"\n"+mxVehicle.description()+"\nOBDLink MX+ · fresh native connection");connectionDate.setText("Observed connection · "+mxVehicle.observedUtc);vehicleDetails=vehicleSummary.getText().toString();}
        updateWorkspace();
        if(mxDevice!=null&&!mxVersionNotice.isEmpty()){append(mxVersionNotice);Toast.makeText(this,mxVersionNotice,Toast.LENGTH_LONG).show();}
        new Thread(()->runSession(firmware),"tech2-session").start();
    }
    private volatile Boolean offlineBackgroundStop;
    private final com.opensaab.usb.OfflineSessionEvidence offlineEvidence=new com.opensaab.usb.OfflineSessionEvidence();
    private void runSession(File firmware) {
        String end="Emulator stopped",launchStage="firmware_prepare";boolean completed=false,hostDeadline=false,forced=false,launchFailed=true;Integer exitCode=null;
        final boolean mxSession=mxDevice!=null;final AtomicBoolean policyRejected=new AtomicBoolean();
        File launchDirectory=null;
        com.opensaab.usb.FirmwareGate.Lease firmwareLease=null;
        try {
            firmwareLease=com.opensaab.usb.FirmwareGate.use();
            String missing=new com.opensaab.usb.FirmwareStore(getFilesDir()).missing();if(!missing.isEmpty())throw new IOException("Firmware setup needed: "+missing);
            File runs=new File(getFilesDir(),"sessions"); runs.mkdirs();
            File[] old=runs.listFiles();
            if(old!=null) { Arrays.sort(old,Comparator.comparingLong(File::lastModified));
                for(int i=0;i<old.length-2;i++) remove(old[i]); }
            session=new File(runs,UUID.randomUUID().toString());
            if(!session.mkdir()) throw new IOException("Cannot create session directory");
            launchDirectory=session;
            String engine=mxDevice==null?"libtech2_recovered.so":com.opensaab.usb.AppBuildProfile.mxWorker(MainActivity.this);
            offlineEvidence.begin(session,new File(getApplicationInfo().nativeLibraryDir,engine),firmware,mxDevice==null?"offline_native":com.opensaab.usb.SessionModes.emulationProfile(mxMode));
            if(mxDevice!=null){
                publish(new File(session,"mx-session-access.json"),new org.json.JSONObject().put("schema",1).put("code_clearing_enabled",(mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR)).put("counter_reset_enabled",(mxMode==com.opensaab.usb.SessionModes.Mode.RESET)).put("full_native_enabled",mxMode==com.opensaab.usb.SessionModes.Mode.FULL).put("security_collection",mxMode==com.opensaab.usb.SessionModes.Mode.SEEDS).put("mode",mxModeName()).put("consent_utc",mxConsentUtc==null?org.json.JSONObject.NULL:mxConsentUtc).put("automatic_request_replay",false).toString()+"\n");
                if((mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR))com.opensaab.usb.SessionDiagnostics.record(session,com.opensaab.usb.SessionDiagnostics.Event.WRITE_SESSION_STARTED);
            }
            File sessionCard=new File(firmware,"card.bin");
            if(mxSession){
                if(mxVehicle==null)throw new IOException("Fresh MX+ vehicle identity required");
                com.opensaab.usb.VehicleSession.save(new File(session,com.opensaab.usb.VehicleSession.FILE),mxVehicle);
                com.opensaab.usb.SecuritySessionData.recordBaseline(session,sessionCard);
                if(mxMode==com.opensaab.usb.SessionModes.Mode.SEEDS){sessionCard=com.opensaab.usb.SecurityCollectionCard.prepare(sessionCard,session);com.opensaab.usb.SecurityCollectionMode.record(this,session);}
            }
            sessionStarted=android.os.SystemClock.elapsedRealtime();beatStamp=beatObserved=0;
            if(offlineBackgroundStop!=null)offlineEvidence.requestStop(offlineBackgroundStop);
            List<String> args=new ArrayList<>(Arrays.asList(
                getApplicationInfo().nativeLibraryDir+"/"+engine,
                mxDevice==null?"--interactive-headless":"--test-harness",
                "--boot",new File(firmware,"eprom.bin").toString(),
                "--max-insns",Long.toString(com.opensaab.usb.SessionModes.nativeInstructionLimit(mxDevice==null?null:mxMode,com.opensaab.usb.OfflineSessionEvidence.INSTRUCTION_LIMIT)),"--output-dir",session.toString(),
                sessionCard.toString()));
            if(mxDevice==null){
            File captures=new File(getFilesDir(),"captures");if(!captures.isDirectory()&&!captures.mkdirs())throw new IOException("Cannot prepare capture storage");
            args.add(args.size()-1,"--data-display");args.add(args.size()-1,"--capture-allow-empty");args.add(args.size()-1,"--capture-directory");args.add(args.size()-1,captures.toString());
            }
            if(mxDevice!=null){
                args.add(args.size()-1,"--candi-native-link");
                args.add(args.size()-1,"--candi-firmware");args.add(args.size()-1,new File(firmware,"candi.bin").toString());
                args.add(args.size()-1,"--opsys");args.add(args.size()-1,new File(firmware,"opsys.dwn").toString());
                if(stopping.get())throw new IOException("Native startup cancelled");
                launchStage=mxPreparedTransport==null?"native_bluetooth_open":"native_transport_handoff";
                mxBridge=new com.opensaab.usb.MxNativeBridge(this,mxDevice,mxCompatibility,mxMode,mxPreparedTransport);mxPreparedTransport=null;args.add(args.size()-1,"--candi-obdlink-token");args.add(args.size()-1,mxBridge.token());args.add(args.size()-1,"--harness-target");args.add(args.size()-1,"native-manual");
                if((mxMode==com.opensaab.usb.SessionModes.Mode.RESET))args.add(args.size()-1,"--candi-obdlink-reset-engine-counters");
                if((mxMode==com.opensaab.usb.SessionModes.Mode.CLEAR))args.add(args.size()-1,"--candi-obdlink-clear-dtc");
                if(mxMode==com.opensaab.usb.SessionModes.Mode.FULL)args.add(args.size()-1,"--candi-obdlink-full-native");
                if(mxMode==com.opensaab.usb.SessionModes.Mode.SEEDS)args.add(args.size()-1,"--candi-obdlink-seeds");
            }
            ProcessBuilder builder=new ProcessBuilder(args).directory(session).redirectErrorStream(true);
            com.opensaab.usb.DemandStartup.configure(this,builder);
            if(startup!=null)startup.session(session);
            builder.environment().put("OPENSAAB_PERFORMANCE_DIR",session.getAbsolutePath());
            launchStage="native_process_start";java.lang.Process child=builder.start();
            process=child;launchFailed=false;
            // The UI cannot be trapped by a blocked native process or lost ADB connection.
            if(stopping.get()) child.destroy();
            Thread reader=new Thread(()->readLogs(child,mxSession,policyRejected),"tech2-console"); reader.start();
            long deadline=com.opensaab.usb.SessionModes.nativeDeadline(mxDevice==null?null:mxMode,System.nanoTime(),TimeUnit.MILLISECONDS.toNanos(com.opensaab.usb.OfflineSessionEvidence.DEADLINE_MS));
            File mailbox=new File(session,mxDevice==null?"interactive-key.txt":"native-key.txt");
            keyPump=new com.opensaab.usb.InteractiveKeyPump(mailbox,e->ui.post(()->append("Input stopped: "+e)));
            health.begin(session);
            lcdPump.setDirectory(session);
            while(child.isAlive() && !stopping.get() && System.nanoTime()<deadline) {
                Thread.sleep(50); // Lifecycle only; input and changed-frame delivery are independent.
            }
            hostDeadline=child.isAlive()&&!stopping.get()&&System.nanoTime()>=deadline;
            keyPump.close();keyPump=null;
            if(child.isAlive()) {
                publish(mailbox,"stop\n");
                forced=com.opensaab.usb.NativeProcessExit.await(child,1000L*com.opensaab.usb.SessionModes.stopGraceSeconds(mxDevice==null?null:mxMode)).forced;
            }
            reader.join(2000);
            // NativeLcdPump observes final frame publication as well.
            exitCode=child.exitValue();completed=exitCode==0;
            boolean cleanOfflineStop=!mxSession&&stopping.get()&&!forced&&!launchFailed&&!hostDeadline&&(exitCode==0||exitCode==3);
            end=com.opensaab.usb.MxSessionOutcome.unsupported(mxSession,policyRejected.get(),forced,launchFailed)?(mxProgrammingPause!=null?mxProgrammingPause.status():com.opensaab.usb.MxSessionOutcome.unavailableMessage()):cleanOfflineStop?"Offline menus stopped":stopping.get()&&exitCode==0?"MX+ session stopped · Changes not verified; check saved session":completed?"Firmware session ended":"Emulation stopped unexpectedly (exit "+child.exitValue()+")";
        } catch(Exception e) {
            end="Cannot run firmware: "+e.getMessage();
            if(launchFailed&&launchDirectory!=null)try{String detail=String.valueOf(e.getMessage());if(detail.length()>512)detail=detail.substring(0,512);publish(new File(launchDirectory,"startup-failure.json"),new org.json.JSONObject().put("schema",1).put("stage",launchStage).put("exception",e.getClass().getSimpleName()).put("message",detail).toString(2)+"\n");}catch(Exception ignored){}
        } finally {
            com.opensaab.usb.InteractiveKeyPump pump=keyPump;if(pump!=null)pump.close();keyPump=null;
            java.lang.Process child=process;
            if(child!=null && child.isAlive())forced|=com.opensaab.usb.NativeProcessExit.await(child,0).forced;
            if(exitCode==null&&child!=null&&!child.isAlive())exitCode=child.exitValue();
            boolean unsupported=com.opensaab.usb.MxSessionOutcome.unsupported(mxSession,policyRejected.get(),forced,launchFailed);
            offlineEvidence.ended(exitCode,hostDeadline,forced,launchFailed,unsupported);
            boolean cleanRelease=false,bluetoothReleased=false,protocolReleased=false,retainedForSecurity=false;
            org.json.JSONObject transportEvidence=null;String retentionFailure=null;
            if(mxPreparedTransport!=null){mxPreparedTransport.close();mxPreparedTransport=null;}
            com.opensaab.usb.MxNativeBridge endingBridge=mxBridge;
            if(endingBridge!=null){
                protocolReleased=mxProtocolCleanupConfirmed(session);
                com.opensaab.usb.MxSecurityTransport.Binding requested=mxSecurityBinding;
                boolean cleanChild=child!=null&&!child.isAlive()&&!forced&&!launchFailed&&!hostDeadline&&!unsupported&&exitCode!=null&&exitCode==0;
                if(requested!=null&&sameFile(requested.run,session)&&foreground&&stopping.get()&&cleanChild&&protocolReleased&&com.opensaab.usb.SecurityAccessView.workflowBusy()){
                    com.opensaab.usb.MxSecurityTransport retained=null;
                    try{
                        // Snapshot the stopped working card, rather than inheriting a pre-run hash.
                        com.opensaab.usb.MxSecurityTransport.Binding stoppedBinding=requested.stoppedCard();
                        retained=endingBridge.takeSecurityTransport(this,stoppedBinding,true,true,true);
                        synchronized(mxSecurityLock){
                            if(mxSecurityBinding==requested&&mxBridge==endingBridge&&foreground&&com.opensaab.usb.SecurityAccessView.workflowBusy()){
                                mxSecurityBinding=stoppedBinding;mxSecurityTransport=retained;retained=null;retainedForSecurity=true;
                            }
                        }
                    }catch(Exception failed){retentionFailure=failed.getMessage();}
                    finally{if(retained!=null)retained.close();}
                }
                endingBridge.close();bluetoothReleased=endingBridge.bluetoothClosed();try{transportEvidence=endingBridge.connectionEvidence();}catch(Exception unavailable){}mxBridge=null;
                cleanRelease=cleanChild&&protocolReleased&&(bluetoothReleased||retainedForSecurity);
                if(!retainedForSecurity){synchronized(mxSecurityLock){mxSecurityBinding=null;}}
            }
            if(mxSession){
                try{if(session!=null)publish(new File(session,"host-release.json"),new org.json.JSONObject().put("schema",2).put("adapter","mxplus").put("process_dead",child==null||!child.isAlive()).put("forced_termination",forced).put("child_exit_code",exitCode==null?org.json.JSONObject.NULL:exitCode).put("bluetooth_release",retainedForSecurity?"retained_for_security":bluetoothReleased?"succeeded":"unknown").put("protocol_cleanup",protocolReleased?"succeeded":"unknown").put("security_transport_retained",retainedForSecurity).put("retention_error",retentionFailure==null?org.json.JSONObject.NULL:retentionFailure).put("transport_evidence",transportEvidence==null?org.json.JSONObject.NULL:transportEvidence).put("workflow_qualified",false).toString(2)+"\n");}catch(Exception ignored){}
                if(!end.contains("Changes not verified"))end+=" · Changes not verified; check saved session";
                end+=retainedForSecurity?" · Bluetooth retained for security processing":" · Bluetooth release "+(bluetoothReleased?"confirmed":"unconfirmed");
                end+=" · Protocol cleanup "+(protocolReleased?"confirmed":"unconfirmed");
            }
            process=null;
            boolean cleanOfflineStop=!mxSession&&stopping.get()&&!forced&&!launchFailed&&!hostDeadline&&(Integer.valueOf(0).equals(exitCode)||Integer.valueOf(3).equals(exitCode));
            if(unsupported)health.unsupportedOperation();
            else if(cleanOfflineStop)health.expectedStop();
            else if(forced||launchFailed||exitCode!=null&&exitCode!=0||mxSession&&!cleanRelease)health.endedFailure(launchDirectory,mxSession?"vehicle_network_failure":"offline_session_failure",end,"Session ended with a problem");
            else if(stopping.get()||completed)health.expectedStop();else health.ended();
            if(firmwareLease!=null)firmwareLease.close();
            final String message=end;final boolean releaseVerified=cleanRelease;
            ui.post(()->finishSession(message,releaseVerified));
        }
    }
    private void finishSession(String message,boolean cleanupConfirmed){
        mxCleanupConfirmed=cleanupConfirmed;running=false;lcdPump.clear();start.setText("Connect and start"+modeSuffix());start.setEnabled(true);status.setText(message);append(message);updateWorkspace();
        boolean requested=mxWriteAccess.pending();
        if(mxWriteAccess.consume(session==null?"":session.getName(),cleanupConfirmed,foreground&&!isDestroyed())){
            mxMode=com.opensaab.usb.SessionModes.Mode.CLEAR;mxConsentUtc=mxPendingConsentUtc;mxPendingConsentUtc=null;startSession();
        }else if(requested){mxPendingConsentUtc=null;status.setText("Code-clearing session not started · Adapter cleanup or foreground ownership was not confirmed");}
        com.opensaab.usb.PolicyBlock paused=mxProgrammingPause;mxProgrammingPause=null;
        if(paused!=null&&foreground&&!stopping.get()&&!isDestroyed())com.opensaab.usb.FullSessionPrompt.offer(this,paused,null);
    }
    private void readLogs(java.lang.Process child,boolean mxSession,AtomicBoolean policyRejected) {
        try(BufferedReader in=new BufferedReader(new InputStreamReader(child.getInputStream()));
            FileOutputStream output=new FileOutputStream(new File(session,"console.log"))) {
            String line; long saved=0;
            while((line=in.readLine())!=null) {
                if(line.length()>4096) line=line.substring(0,4096);
                if(mxSession&&com.opensaab.usb.MxSessionOutcome.rejectedLine(line)){
                    if(com.opensaab.usb.MxSessionOutcome.programmingPaused(line))mxProgrammingPause=com.opensaab.usb.PolicyBlock.fromLine(line);
                    policyRejected.set(true);
                }
                if(com.opensaab.usb.SupportReports.retainProcessLogLine(saved,line)) { byte[] bytes=(line+"\n").getBytes(StandardCharsets.UTF_8);output.write(bytes);saved+=bytes.length; }
                if(startup!=null && line.startsWith("STARTUP_READY:")) {
                    startup.ready(line.substring("STARTUP_READY:".length()));
                    ui.post(()->{if(process==child&&running&&!stopping.get()){status.setText("Ready · CANdi starts when needed · offline test");lcd.invalidate();}});
                }
                if(line.startsWith("CANDI_STARTING:"))ui.post(()->{if(process==child&&running&&!stopping.get())status.setText("Starting CANdi…");});
                if(line.startsWith("CANDI_INITIALIZED:")) {
                    final boolean failed=line.contains("\"status\":\"failed\"");
                    ui.post(()->{if(process==child&&running&&!stopping.get())status.setText(failed?"CANdi initialization failed":"Preparing CANdi firmware…");});
                }
                if(line.startsWith("CANDI_GUEST_INITIALIZED:"))ui.post(()->{if(process==child&&running&&!stopping.get())status.setText("CANdi firmware initialized · no adapter connected");});
                final String text=line;
                // Avoid thousands of pending UI callbacks from boot diagnostics.
                if(text.startsWith("LCD:"))com.opensaab.usb.VinPrivacy.lcd(text);
                if(text.startsWith("LCD:") || text.startsWith("KEYPAD:") || text.startsWith("SESSION:") || text.contains("ERROR") || text.contains("CRASH") || text.contains("| CANDI]")) {
                    ui.post(()->{append(text);if(text.startsWith("LCD:") && process==child && running && !stopping.get())status.setText(mxDevice==null?"Emulation mode • Offline • No vehicle connection":(mxMode==com.opensaab.usb.SessionModes.Mode.RESET)?"MX+ counter-reset session":mxSummary());});
                }
            }
        } catch(IOException e) { ui.post(()->append("Console closed: "+e.getMessage())); }
    }
    private static void publish(File target,String text) throws IOException {
        File tmp=new File(target.toString()+".tmp");
        Files.write(tmp.toPath(),text.getBytes(StandardCharsets.US_ASCII));
        Files.move(tmp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
    private static void remove(File file) { File[] children=file.listFiles(); if(children!=null)for(File child:children)remove(child);file.delete(); }
    private void stopSession(String reason) {
        // Android's document picker backgrounds the activity. Only an idle simulator can own it.
        if (!"Stopped in background".equals(reason) || !Tech2Companion.pickingDocument(this))
            Tech2Companion.stop(this);
        if(!reason.equals("Closing for security workflow")){cancelMxSecurityTransport();bluetoothHandoff.cancel();if(simulatorConnection!=null)simulatorConnection.stop();if(hscanProbe!=null)hscanProbe.stop();} if(!reason.equals("Switching to code-clearing session")){mxWriteAccess.cancel();mxPendingConsentUtc=null;mxChoiceGeneration++;if(mxWriteDialog!=null)mxWriteDialog.dismiss();} if(running&&offlineBackgroundStop==null)offlineBackgroundStop="Stopped in background".equals(reason);offlineEvidence.requestStop("Stopped in background".equals(reason));if(health!=null)health.expectedStop();if(running) { stopping.set(true);com.opensaab.usb.InteractiveKeyPump pump=keyPump;if(pump!=null)pump.cancel();status.setText(reason+"…"); } }
    @Override protected void onStart() { super.onStart();foreground=true;
        if(!previewContinued)return;
        startWorkspace();
    }
    private void startWorkspace(){
        ui.removeCallbacks(consoleRefresh);ui.post(consoleRefresh);
        ui.removeCallbacks(historyRefresh);ui.post(historyRefresh);
        refreshAdapterLabel();
        if(!running){String missing=new com.opensaab.usb.FirmwareStore(getFilesDir()).missing();if(!missing.isEmpty())status.setText(home == null ? "Firmware setup needed — tap Firmware" : "Firmware setup needed · Settings → Firmware selection");else if(status.getText().toString().startsWith("Firmware setup needed"))status.setText("Ready — connect an adapter or explore offline");}
    }
    @Override protected void onResume(){resumed=true;Tech2Companion.videoResume(this);if(previewContinued)com.opensaab.usb.AndroidMcp.bind(this,mcpOwner);super.onResume();if(updateReminder!=null)updateReminder.resume();if(sessionMode!=null&&!running)sessionMode.reload();}
    @Override protected void onPause(){resumed=false;if(updateReminder!=null)updateReminder.pause();super.onPause();}
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        Tech2Companion.videoTouch(this, event);
        return super.dispatchTouchEvent(event);
    }
    @Override protected void onStop() { Tech2Companion.videoStop(this); com.opensaab.usb.AndroidMcp.unbind(this); foreground=false;if(sessionModeDialog!=null)sessionModeDialog.dismiss();bluetoothHandoff.cancel();if(!previewContinued){super.onStop();return;}if(bluetoothPicker!=null)bluetoothPicker.close();if(simulatorConnection!=null)simulatorConnection.stop();if(hscanProbe!=null)hscanProbe.stop();clearSimulatorIdentity();ui.removeCallbacks(consoleRefresh);ui.removeCallbacks(historyRefresh);stopSession("Stopped in background");super.onStop(); }
    @Override protected void onSaveInstanceState(Bundle state){
        state.putBoolean("preview_continued",previewContinued);
        if (home != null) state.putBoolean("slim_emulator", !atHome());
        super.onSaveInstanceState(state);
    }
    private void refreshVehicleHistory(){
        if(!foreground||isDestroyed()||!historyPending.compareAndSet(false,true))return;
        try{historyWorker.execute(()->{
            com.opensaab.usb.VehicleIdentity last=com.opensaab.usb.VehicleSession.read(new File(getFilesDir(),"last-vehicle.json"));
            com.opensaab.usb.SecurityAccessStatus receipt=com.opensaab.usb.SecurityAccessStatus.read(new File(getNoBackupFilesDir(),"security-processing-status.properties"));
            com.opensaab.usb.VehicleHistoryStatus history=com.opensaab.usb.VehicleHistoryStatus.working(last,receipt,com.opensaab.usb.SecuritySessionData.savedBytes(getFilesDir(),last),java.time.Instant.now());
            ui.post(()->{
                historyPending.set(false);if(!foreground||isDestroyed()||(simulatorConnection!=null&&simulatorConnection.busy)||(simulatorSnapshot!=null&&simulatorSnapshot.optJSONObject("vehicle")!=null))return;
                vehicleSummary.setText(last==null?"Connect an adapter to identify your vehicle":"Last vehicle · "+last.description());
                connectionDate.setText(history.connection);authStatus.setText(history.auth);authStatus.setTextColor(history.color);authDate.setText(history.timestamp);
                compactVehicle=last==null?"No vehicle connected · tap for details":"Last vehicle · "+last.modelYear+" · "+last.platform;
                compactSecurity=last==null?"":history.auth.replace("auth_status:","Security:");updateWorkspace();
                vehicleDetails=(last==null?"No saved vehicle connection":last.description()+"\nVIN: "+last.vin)+"\n\n"+history.connection+"\n"+history.auth+"\n"+history.timestamp+
                    "\n\nSecurity status describes the saved emulator data. Fresh/Stale is an age reminder, not a vehicle-access expiry.";
            });
        });}catch(RejectedExecutionException stopped){historyPending.set(false);}
    }
    @Override public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);if(focus&&connectionDate!=null)refreshVehicleHistory();}
    @Override protected void onDestroy(){Tech2Companion.videoDestroy(this);Tech2Companion.stop(this);cancelMxSecurityTransport();if(mxSecurityAccess!=null)mxSecurityAccess.close();ui.removeCallbacks(consoleRefresh);if(lcdPump!=null)lcdPump.close();ui.removeCallbacks(historyRefresh);historyWorker.shutdownNow();super.onDestroy();}
    @android.annotation.SuppressLint("GestureBackNavigation") // API 33+ uses BackNavigation; this handles older Android.
    @Override public void onBackPressed() { if(!navigateBack())super.onBackPressed(); }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code=event.getKeyCode();
        boolean digit=code>=KeyEvent.KEYCODE_0 && code<=KeyEvent.KEYCODE_9;
        boolean function=code>=KeyEvent.KEYCODE_F1 && code<=KeyEvent.KEYCODE_F10;
        boolean mapped=digit || function || code==KeyEvent.KEYCODE_DPAD_UP
            || code==KeyEvent.KEYCODE_DPAD_DOWN || code==KeyEvent.KEYCODE_ENTER
            || code==KeyEvent.KEYCODE_NUMPAD_ENTER || code==KeyEvent.KEYCODE_DPAD_CENTER
            || code==KeyEvent.KEYCODE_ESCAPE;
        if(!mapped || !running) return super.dispatchKeyEvent(event);
        // Intercept before focused Android buttons consume Enter/arrow keys.
        // Consume the matching key-up too, avoiding a second host button click.
        if(event.getAction()!=KeyEvent.ACTION_DOWN || event.getRepeatCount()>0)return true;
        if(digit)key(DIGITS[code-KeyEvent.KEYCODE_0]);
        else if(function)key(DIGITS[code-KeyEvent.KEYCODE_F1]);
        else switch(code) {
            case KeyEvent.KEYCODE_DPAD_UP:key(0x09);break;
            case KeyEvent.KEYCODE_DPAD_DOWN:key(0x0c);break;
            case KeyEvent.KEYCODE_ESCAPE:key(0x01);break;
            default:enqueue("enter");break;
        }
        return true;
    }
    private final class LcdView extends View {
        Bitmap frame; final Paint paint=new Paint();
        LcdView() {super(MainActivity.this);setContentDescription("Original Tech2 firmware LCD");paint.setFilterBitmap(false);}
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);canvas.drawColor(0xff04090e);
            if(frame==null&&!running){
                android.text.TextPaint p=new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);p.setColor(0xffedf4fa);p.setTextSize(dp(16));
                String text="Original Tech 2 menus\n\nChoose Connect and start to identify the vehicle, or Run without an adapter to explore the menus.";
                android.text.StaticLayout layout=android.text.StaticLayout.Builder.obtain(text,0,text.length(),p,Math.max(1,getWidth()-dp(32))).setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).build();
                canvas.save();canvas.translate(dp(16),(getHeight()-layout.getHeight())/2f);layout.draw(canvas);canvas.restore();
            }
            if(frame!=null) {float scale=Math.min(getWidth()/320f,getHeight()/240f);float w=320*scale,h=240*scale;
                canvas.drawBitmap(frame,null,new RectF((getWidth()-w)/2,(getHeight()-h)/2,(getWidth()+w)/2,(getHeight()+h)/2),paint);
                if(startup!=null)startup.drawn(frame);}
        }
    }
}
