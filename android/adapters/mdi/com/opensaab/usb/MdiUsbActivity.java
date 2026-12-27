// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Thin Android binding around the MDI module and the common OpenSAAB workspace. */
public final class MdiUsbActivity extends Activity {
    private static final AtomicBoolean OWNED=new AtomicBoolean();
    public static boolean sessionActive(){return OWNED.get();}
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final RequestGate requests=new RequestGate();
    private final AtomicBoolean running=new AtomicBoolean();
    private final ExecutorService observer=Executors.newSingleThreadExecutor();
    private final AtomicBoolean observing=new AtomicBoolean();
    private UsbManager manager;
    private volatile UsbDevice selected;
    private volatile File directory,nativeDirectory;
    private volatile VehicleIdentity identity;
    private volatile boolean stopping;
    private volatile boolean detached;
    private volatile boolean settlingUsb;
    private static final long PERMISSION_TIMEOUT_MS=15000;
    private static final class StartupGrant {final CountDownLatch done=new CountDownLatch(1);volatile boolean allowed;}
    private StartupGrant startupGrant;
    private boolean foreground,permissionPending,frameSeen,closed;
    private String permission,message="Ready · MDI USB adapter selected",authority;
    private SessionWorkspace workspace;
    private Tech2Controls controls;
    private NativeLcdPump lcdPump;
    private volatile InteractiveKeyPump keyPump;
    private final AndroidMcp.Owner mcpOwner=new AndroidMcpSession(()->this.nativeDirectory,()->this.running.get()&&!this.stopping,
        ()->this.keyPump!=null&&this.keyPump.idle(),this::nativeWorkerAlive,this::key,()->stop("Stopped through AI control"),"mdi",()->this.directory);
    private EmulatorHealthMonitor health;
    private SecurityAccessView security;
    private DtcReportView reports;
    private IgnitionStatusView ignition;
    private LinearLayout details;
    private TextView console;
    private Button connect,cancel;
    private ConnectionAttempt attempt;
    private String observedPhase="";
    private volatile String pduVersion="";
    private Runnable pendingTool;
    private final Runnable poll=new Runnable(){public void run(){observe();if(!closed)ui.postDelayed(this,500);}};
    private final BroadcastReceiver receiver=new BroadcastReceiver(){public void onReceive(Context c,Intent i){
        UsbDevice device=i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if(permission.equals(i.getAction())){
            long epoch=i.getLongExtra("request_epoch",-1);
            if(!requests.pending(epoch))return;
            permissionPending=false;
            // Immutable pending intents may carry no framework device extra.
            UsbDevice current=attached();
            boolean permitted=current!=null&&manager.hasPermission(current);
            UsbStartupTracking.permission(UsbStartupTracking.Event.PERMISSION_RESULT,current,trackingAttempt(),permitted);
            if(startupGrant!=null){
                requests.consume(epoch);
                startupGrant.allowed=!stopping&&!closed&&foreground&&permitted;
                startupGrant.done.countDown();return;
            }
            if(foreground&&permitted)begin(current,epoch);
            else {
                requests.cancel();
                track(UsbStartupTracking.Event.INITIALIZATION_FAILED,selected);
                setMessage("USB permission unavailable · Connect and start to retry");
                if(current==null)attempt.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.DISCONNECTED);
                else attempt.finish(ConnectionAttempt.Outcome.CANCELLED,ConnectionAttempt.Reason.PERMISSION_DENIED);
            }
        }else if(UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction())&&selected!=null&&selected.equals(device)){
            // A cold MDI may replace its USB device after configuration change.
            // During this USB-only handoff no RNDIS/management/vehicle work exists.
            if(settlingUsb){setMessage("MDI USB is restarting · waiting for the adapter");return;}
            detached=true;stop("MDI disconnected · releasing the session");
        }
    }};

    @Override public void onCreate(Bundle state){
        super.onCreate(state);BackNavigation.install(this,()->{if(running.get()){AndroidMcp.manual();security.manualNavigation();key(1);}else finish();});
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        manager=(UsbManager)getSystemService(USB_SERVICE);permission=getPackageName()+".MDI_USB_PERMISSION";
        authority=getIntent().getBooleanExtra("mdi_security_collect",false)?"seeds":"full";
        details=new LinearLayout(this);details.setOrientation(LinearLayout.VERTICAL);
        TextView description=new TextView(this);description.setText("Classic MDI · USB\nOriginal firmware owns diagnostic commands. Follow its physical ignition-key prompts.");details.addView(description);
        details.addView(VinPrivacy.toggle(this));
        ignition=new IgnitionStatusView(this);details.addView(ignition);
        security=new SecurityAccessView(this,authority.equals("seeds"),()->nativeDirectory,()->running.get(),
            ()->stop("Closing firmware for security processing"),()->restart(true),()->restart(false));
        security.setMenuKey(this::key);details.addView(security);
        reports=new DtcReportView(this,"mdi",()->nativeDirectory);details.addView(reports);
        ImageView lcd=new ImageView(this);lcd.setContentDescription("Original Tech2 firmware LCD");lcd.setScaleType(ImageView.ScaleType.FIT_CENTER);
        console=new TextView(this);console.setTypeface(android.graphics.Typeface.MONOSPACE);console.setTextSize(11);
        console.setText("MDI session log stays on this device.");ScrollView scroll=new ScrollView(this);scroll.addView(console);
        controls=new Tech2Controls(this,lcd,scroll,code->{AndroidMcp.manual();security.manualNavigation();key(code);});controls.setActions(this::actions);
        health=new EmulatorHealthMonitor(this,()->{if(running.get()||permissionPending)stop("Preparing report");});
        lcdPump=new NativeLcdPump(bitmap->{
            if(bitmap==null){lcd.setImageDrawable(null);return;}
            if(!running.get()||stopping)return;
            lcd.setImageBitmap(bitmap);health.frame();controls.showFirstUseGuide();
            if(!frameSeen){frameSeen=true;setMessage("Original firmware active · MDI USB");if(attempt!=null)attempt.stage(ConnectionAttempt.Stage.SESSION);}
        });
        workspace=new SessionWorkspace(this,"OpenSAAB T2",controls,this::appMenu,
            ()->{security.refresh();SessionSheet.show(this,"Vehicle and security details",details);});
        connect=new Button(this);connect.setText("Connect and start");connect.setTag("mdi-connect-start");SessionStyle.button(connect,true);connect.setOnClickListener(v->discover());workspace.addLaunch(connect);
        cancel=new Button(this);cancel.setText("Cancel");cancel.setTag("mdi-cancel");SessionStyle.button(cancel,false);cancel.setOnClickListener(v->stop("Stopped by operator"));workspace.addLaunch(cancel);
        SessionStyle.stack(details);update();setContentView(workspace);
        IntentFilter filter=new IntentFilter(permission);filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if(Build.VERSION.SDK_INT>=33)registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);else registerReceiver(receiver,filter);
        ui.post(poll);
        boolean auto=state==null&&getIntent().getBooleanExtra("auto_start",false);
        if(authority.equals("seeds")){if(auto)ui.post(this::discover);}else restoreCollectedSession(auto);
    }
    private void restoreCollectedSession(boolean auto){
        observer.execute(()->{
            File restoredRoot=null,restoredOutput=null;VehicleIdentity restoredVehicle=null;
            try{
                File[] runs=new File(getFilesDir(),"mdi-sessions").listFiles(File::isDirectory);
                if(runs!=null&&runs.length>0){
                    Arrays.sort(runs,Comparator.comparingLong(File::lastModified).reversed());
                    File card=new File(getFilesDir(),"firmware/card.bin"),root=runs[0],output=new File(root,"native");
                    VehicleIdentity vehicle=VehicleSession.read(new File(output,VehicleSession.FILE));
                    SecuritySessionData data=SecuritySessionData.load(output,card,vehicle);
                    // Only the most recent session; never substitute earlier history.
                    if(data.completed&&data.state==SsaState.PRE_AUTH){
                        SecuritySessionData.processingInput(output,card,vehicle,data.bytes);
                        restoredRoot=root;restoredOutput=output;restoredVehicle=vehicle;
                    }
                }
            }catch(Exception changed){}
            final File root=restoredRoot,output=restoredOutput;final VehicleIdentity vehicle=restoredVehicle;
            ui.post(()->{if(closed||running.get()||directory!=null)return;
                if(root!=null){directory=root;nativeDirectory=output;identity=vehicle;
                    setMessage("Collected security data restored · Process existing data");security.refresh();update();
                    if(getIntent().getBooleanExtra("mdi_security_request",false))SessionSheet.show(this,"Vehicle and security details",details);
                }else if(getIntent().getBooleanExtra("mdi_security_request",false)){SessionSheet.show(this,"Vehicle and security details",details);security.requestAccess();}
                else if(auto)discover();
            });
        });
    }
    private UsbDevice attached(){
        if(selected==null)return null;
        UsbDevice d=manager.getDeviceList().get(selected.getDeviceName());
        return d!=null&&d.getDeviceId()==selected.getDeviceId()&&d.getVendorId()==selected.getVendorId()&&d.getProductId()==selected.getProductId()?d:null;
    }
    private void update(){
        if(workspace==null)return;
        TextView auth=security==null?null:security.findViewWithTag("security-state");
        // MDI has no read-only enforcement in this build, so every non-collection session is Full.
        if(authority.equals("seeds"))workspace.mode("SECURITY COLLECTION · MDI has no read-only guard",true);
        else workspace.mode(SessionModes.Mode.FULL,false,true);
        String pduLine=MdiSessionOutcome.pduNotice(pduVersion);
        workspace.summary(message+(pduLine.isEmpty()?"":"\n"+pduLine)+(auth==null?"":"\n"+auth.getText())+(identity==null?"\nVehicle access not verified":(running.get()&&!stopping?"\nVIN: ":"\nLast session VIN: ")+identity.vin+"\nVehicle access not verified"));
        connect.setVisibility(running.get()||permissionPending?View.GONE:View.VISIBLE);
        cancel.setVisibility(running.get()||permissionPending?View.VISIBLE:View.GONE);
    }
    private void setMessage(String text){message=text;update();}
    private void discover(){
        if(!foreground||closed||running.get()||permissionPending)return;
        if(SecurityAccessView.workflowBusy()||FirmwareGate.sessionActive()||VlinkerVehicleConnection.active()||sessionActive()){
            setMessage("Finish the current session before connecting MDI");return;
        }
        if(!MdiAdapter.packaged(this)){setMessage("MDI support is unavailable for this app architecture");return;}
        String path=getIntent().getStringExtra("usb_device_name");selected=null;
        for(UsbDevice d:manager.getDeviceList().values()){
            if(path!=null&&!path.equals(d.getDeviceName()))continue;
            if(!MdiAdapter.candidate(AdapterCatalog.identify(d.getVendorId(),d.getProductId())))continue;
            if(selected!=null){setMessage("Multiple MDI candidates · select one adapter");selected=null;return;}selected=d;
        }
        if(selected==null){setMessage("Selected adapter disconnected · return and Refresh");return;}
        identity=null;frameSeen=false;stopping=false;detached=false;observedPhase="";
        attempt=new ConnectionAttempt(this,ConnectionAttempt.Adapter.MDI);attempt.device(selected.getVendorId(),selected.getProductId());
        track(UsbStartupTracking.Event.ATTEMPT_START,selected);
        UsbStartupTracking.permission(UsbStartupTracking.Event.PERMISSION_CHECK,selected,trackingAttempt(),manager.hasPermission(selected));
        long epoch=requests.begin();
        if(manager.hasPermission(selected)){begin(selected,epoch);return;}
        permissionPending=true;attempt.stage(ConnectionAttempt.Stage.PERMISSION);setMessage("Allow OpenSAAB to access the MDI USB adapter");
        Intent grant=new Intent(permission).setPackage(getPackageName()).putExtra("request_epoch",epoch);
        PendingIntent pending=PendingIntent.getBroadcast(this,(int)epoch,grant,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        track(UsbStartupTracking.Event.PERMISSION_REQUEST,selected);
        try {
            manager.requestPermission(selected,pending);
            ui.postDelayed(()->{
                // Only the original, still-pending request may time out.
                if(!requests.consume(epoch))return;
                permissionPending=false;
                track(UsbStartupTracking.Event.INITIALIZATION_FAILED,selected);
                attempt.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.TIMEOUT);
                setMessage("MDI USB permission timed out · Connect and start to retry");
            },PERMISSION_TIMEOUT_MS);
        } catch(RuntimeException unavailable) {
            requests.cancel();
            permissionPending=false;
            track(UsbStartupTracking.Event.INITIALIZATION_FAILED,selected);
            attempt.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.PERMISSION_DENIED);
            setMessage("USB permission unavailable · Connect and start to retry");
        }
    }
    private void begin(UsbDevice device,long epoch){
        if(!foreground||closed||!requests.consume(epoch))return;
        if(!OWNED.compareAndSet(false,true)){
            attempt.finish(ConnectionAttempt.Outcome.CANCELLED,ConnectionAttempt.Reason.USER_STOP);
            setMessage("Finish the current session before connecting MDI");
            return;
        }
        directory=null;
        nativeDirectory=null;
        pduVersion="";
        running.set(true);stopping=false;detached=false;setMessage("Opening selected MDI USB adapter");
        final ConnectionAttempt session=attempt;
        new Thread(()->{
            Runnable completion;
            try {
                completion=execute(device,session);
            } finally {
                OWNED.set(false);
                running.set(false);
            }
            ui.post(completion);
        },"opensaab-mdi-session").start();
    }
    private static MdiUsbStartup.Device usbKey(UsbDevice d){return new MdiUsbStartup.Device(d.getDeviceName(),d.getDeviceId(),d.getVendorId(),d.getProductId());}
    private static void checkDataEndpoints(UsbInterface data)throws IOException {
        boolean in=false,out=false;
        for(int n=0;n<data.getEndpointCount();n++){UsbEndpoint ep=data.getEndpoint(n);if(ep.getType()==UsbConstants.USB_ENDPOINT_XFER_BULK){
            if(ep.getMaxPacketSize()!=64)throw new IOException("MDI USB profile is not qualified");in|=ep.getAddress()==0x81;out|=ep.getAddress()==0x02;}}
        if(!in||!out)throw new IOException("Unsupported MDI USB endpoints");
    }
    private void awaitStartupPermission(UsbDevice device)throws Exception {
        UsbStartupTracking.permission(UsbStartupTracking.Event.PERMISSION_CHECK,device,trackingAttempt(),manager.hasPermission(device));
        if(manager.hasPermission(device))return;
        StartupGrant grant=new StartupGrant();
        ui.post(()->{
            if(stopping||closed||!foreground){grant.done.countDown();return;}
            startupGrant=grant;permissionPending=true;
            long epoch=requests.begin();
            Intent intent=new Intent(permission).setPackage(getPackageName()).putExtra("request_epoch",epoch);
            setMessage("Allow OpenSAAB to access the restarted MDI USB adapter");
            try{track(UsbStartupTracking.Event.PERMISSION_REQUEST,device);manager.requestPermission(device,PendingIntent.getBroadcast(this,(int)epoch,intent,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT));}
            catch(Exception unavailable){grant.done.countDown();}
        });
        try{
            long until=SystemClock.elapsedRealtime()+PERMISSION_TIMEOUT_MS;
            while(!grant.done.await(100,TimeUnit.MILLISECONDS)){
                if(stopping||closed)throw new IOException("Stopped while awaiting MDI USB permission");
                if(SystemClock.elapsedRealtime()>=until)
                    throw new java.net.SocketTimeoutException("MDI USB permission was not confirmed after restart");
            }
            if(!grant.allowed&&!stopping&&!closed){
                attempt.finish(ConnectionAttempt.Outcome.FAILED,attached()==null?ConnectionAttempt.Reason.DISCONNECTED:ConnectionAttempt.Reason.PERMISSION_DENIED);
            }
            if(!grant.allowed||stopping||closed)throw new IOException("MDI USB permission unavailable after restart");
        }finally{ui.post(()->{if(startupGrant==grant){requests.cancel();startupGrant=null;permissionPending=false;update();}});}
    }
    private String trackingAttempt(){return attempt==null?null:attempt.id();}
    private void track(UsbStartupTracking.Event event,UsbDevice device){UsbStartupTracking.record(event,device,trackingAttempt(),null);}
    private boolean selectConfiguration(UsbDevice device,UsbDeviceConnection opened,MdiUsbConfiguration.Trace configuration,int switches)throws IOException {
        boolean reinitialize=switches==0&&MdiUsbConfiguration.reinitializeActive(Build.VERSION.SDK_INT,Build.MANUFACTURER,Build.MODEL);
        return MdiUsbConfiguration.selectForStartup(new MdiUsbConfiguration.Port(){
            public int configuration()throws IOException{
                track(UsbStartupTracking.Event.CONFIG_READ,device);byte[] value=new byte[1];int count=opened.controlTransfer(0x80,8,0,0,value,1,1000);
                UsbStartupTracking.operation(UsbStartupTracking.Event.CONFIG_READ,device,trackingAttempt(),"configuration_value",count==1?value[0]&255:-1,count);
                if(count!=1)throw new IOException("MDI USB configuration read unavailable");return value[0]&255;
            }
            private UsbConfiguration configuration(int id){for(int n=0;n<device.getConfigurationCount();n++)if(device.getConfiguration(n).getId()==id)return device.getConfiguration(n);return null;}
            private UsbInterface usbInterface(int id){UsbConfiguration active=configuration(configuration.before);if(active!=null)for(int n=0;n<active.getInterfaceCount();n++)if(active.getInterface(n).getId()==id)return active.getInterface(n);return null;}
            public int select(int id){UsbStartupTracking.result(UsbStartupTracking.Event.CONFIG_SELECT,device,trackingAttempt(),"requested_configuration",id);int error=configuration(id)==null?22:MdiNative.nativeSelectConfiguration(opened.getFileDescriptor(),id);UsbStartupTracking.operation(UsbStartupTracking.Event.CONFIG_SELECT,device,trackingAttempt(),"requested_configuration",id,error);return error;}
            public int[] interfaces(int id)throws IOException{UsbConfiguration active=configuration(id);if(active==null)throw new IOException("MDI active USB configuration unavailable");int[] ids=new int[active.getInterfaceCount()];for(int n=0;n<ids.length;n++)ids[n]=active.getInterface(n).getId();return ids;}
            public boolean claim(int id){UsbStartupTracking.result(UsbStartupTracking.Event.CONFIG_INTERFACE_CLAIM,device,trackingAttempt(),"interface_id",id);UsbInterface x=usbInterface(id);boolean ok=x!=null&&opened.claimInterface(x,true);UsbStartupTracking.operation(UsbStartupTracking.Event.CONFIG_INTERFACE_CLAIM,device,trackingAttempt(),"interface_id",id,ok?0:-1);return ok;}
            public int release(int id){UsbStartupTracking.result(UsbStartupTracking.Event.CONFIG_INTERFACE_RELEASE,device,trackingAttempt(),"interface_id",id);int error=usbInterface(id)==null?22:MdiNative.nativeReleaseForConfiguration(opened.getFileDescriptor(),id);UsbStartupTracking.operation(UsbStartupTracking.Event.CONFIG_INTERFACE_RELEASE,device,trackingAttempt(),"interface_id",id,error);return error;}
            public boolean stopped(){return stopping||closed;}
        },configuration,reinitialize,switches);
    }
    private static boolean releaseClaim(UsbDeviceConnection connection,UsbInterface claimed){
        try {return connection.releaseInterface(claimed);}
        catch(RuntimeException unavailable){return false;}
    }
    private Runnable execute(UsbDevice device,ConnectionAttempt attempt){
        Runnable completion;
        UsbDeviceConnection connection=null;UsbInterface control=null,data=null;boolean cc=false,dc=false;
        MdiUsbConfiguration.Trace configuration=new MdiUsbConfiguration.Trace();
        MdiUsbConfiguration.Trace activeTrace=configuration;
        MdiUsbStartup.Result startup=null;
        boolean usbOpened=false,closeFailed=false,transportStarted=false;
        int switches=0;
        FirmwareGate.Lease lease=null;boolean transportClean=false,usbClean=true,workflowSucceeded=false,executionFailed=false,forcedNative=false,nativeLaunched=false;Integer carrierResult=null,nativeExit=null;String end="MDI connection failed",setup="";
        try{
            lease=FirmwareGate.use();
            directory=new File(getFilesDir(),"mdi-sessions/"+UUID.randomUUID());Files.createDirectories(directory.toPath());attempt.bind(directory,authority.equals("seeds")?"security_seeds":"full_native","connection");
            nativeDirectory=new File(directory,"native");Files.createDirectories(nativeDirectory.toPath());
            File card=new File(getFilesDir(),"firmware/card.bin");
            if(card.isFile())SecuritySessionData.recordBaseline(nativeDirectory,card);
            File sessionFirmware=new File(getFilesDir(),"firmware");
            if(authority.equals("seeds")){
                File fresh=SecurityCollectionCard.prepare(card,nativeDirectory);SecurityCollectionMode.record(this,nativeDirectory);
                sessionFirmware=new File(directory,"collection-firmware");Files.createDirectory(sessionFirmware.toPath());
                Files.move(fresh.toPath(),new File(sessionFirmware,"card.bin").toPath());
                for(String name:new String[]{"eprom.bin","opsys.dwn","candi.bin"})
                    Files.copy(new File(getFilesDir(),"firmware/"+name).toPath(),new File(sessionFirmware,name).toPath());
            }
            if(stopping)Files.write(new File(directory,"session-stop").toPath(),new byte[]{1});
            keyPump=new InteractiveKeyPump(new File(nativeDirectory,"native-key.txt"),e->ui.post(()->setMessage("Firmware input unavailable")));
            if(stopping)keyPump.cancel();
            File output=nativeDirectory,sessionRoot=directory;ui.post(()->{if(!closed){health.begin(sessionRoot);lcdPump.setDirectory(output);}});
            track(UsbStartupTracking.Event.PROFILE_CHECK,device);
            UsbConfiguration cfg=null;
            for(int n=0;n<device.getConfigurationCount();n++)if(device.getConfiguration(n).getId()==2)cfg=device.getConfiguration(n);
            if(cfg==null)throw new IOException("Unsupported MDI USB configuration");
            for(int n=0;n<cfg.getInterfaceCount();n++){
                UsbInterface x=cfg.getInterface(n);
                if(x.getId()==0&&x.getInterfaceClass()==2&&x.getInterfaceSubclass()==2&&x.getInterfaceProtocol()==255)control=x;
                if(x.getId()==1&&x.getInterfaceClass()==10)data=x;
            }
            if(control==null||data==null)throw new IOException("Unsupported MDI USB interface profile");
            checkDataEndpoints(data);
            if(stopping)throw new IOException("Stopped before USB open");
            attempt.stage(ConnectionAttempt.Stage.USB_OPEN);track(UsbStartupTracking.Event.USB_OPEN,device);connection=manager.openDevice(device);
            UsbStartupTracking.result(UsbStartupTracking.Event.USB_OPEN,device,trackingAttempt(),"result_code",connection==null?-1:0);
            if(connection==null)throw new IOException("MDI USB open failed");
            usbOpened=true;
            attempt.stage(ConnectionAttempt.Stage.USB_CONFIGURATION);
            settlingUsb=true;
            while(selectConfiguration(device,connection,activeTrace,switches)){
                switches++;
                usbClean&=activeTrace.releasesOk;
                // Release the pre-switch descriptor before waiting. The replacement
                // must be unique, same VID/PID, stable, and independently permitted.
                connection.close();connection=null;track(UsbStartupTracking.Event.USB_CLOSED,device);track(UsbStartupTracking.Event.STARTUP_WAIT,device);
                ui.post(()->setMessage("Waiting for MDI USB startup to settle"));
                startup=MdiUsbStartup.await(new MdiUsbStartup.Port(){
                    public long now(){return SystemClock.elapsedRealtime();}
                    public boolean stopped(){return stopping||closed;}
                    public java.util.List<MdiUsbStartup.Device> devices(){java.util.ArrayList<MdiUsbStartup.Device> list=new java.util.ArrayList<>();for(UsbDevice d:manager.getDeviceList().values())if(MdiAdapter.candidate(AdapterCatalog.identify(d.getVendorId(),d.getProductId())))list.add(usbKey(d));return list;}
                    public void pause()throws InterruptedException{Thread.sleep(50);}
                },usbKey(device),startup);
                device=manager.getDeviceList().get(startup.device.name);
                if(device==null||!usbKey(device).same(startup.device))throw new IOException("MDI USB changed after startup settling");
                selected=device;track(UsbStartupTracking.Event.STARTUP_READY,device);
                final String settledName=device.getDeviceName();ui.post(()->getIntent().putExtra("usb_device_name",settledName));
                if(stopping||closed)throw new IOException("Stopped before restarted MDI permission");
                awaitStartupPermission(device);
                if(stopping||closed)throw new IOException("Stopped before restarted MDI USB open");
                track(UsbStartupTracking.Event.USB_OPEN,device);connection=manager.openDevice(device);UsbStartupTracking.result(UsbStartupTracking.Event.USB_OPEN,device,trackingAttempt(),"result_code",connection==null?-1:0);if(connection==null)throw new IOException("Restarted MDI USB open failed");
                activeTrace=new MdiUsbConfiguration.Trace();
                UsbConfiguration active=null;for(int n=0;n<device.getConfigurationCount();n++)if(device.getConfiguration(n).getId()==2)active=device.getConfiguration(n);
                control=null;data=null;
                if(active!=null)for(int n=0;n<active.getInterfaceCount();n++){UsbInterface x=active.getInterface(n);if(x.getId()==0&&x.getInterfaceClass()==2&&x.getInterfaceSubclass()==2&&x.getInterfaceProtocol()==255)control=x;if(x.getId()==1&&x.getInterfaceClass()==10)data=x;}
                if(control==null||data==null)throw new IOException("Restarted MDI USB interface profile changed");
                checkDataEndpoints(data);
            }
            settlingUsb=false;
            if(attached()==null)throw new IOException("MDI USB disconnected before protocol startup");
            if(stopping)throw new IOException("Stopped before MDI interface claim");
            attempt.stage(ConnectionAttempt.Stage.INTERFACE_CLAIM);
            UsbStartupTracking.result(UsbStartupTracking.Event.INTERFACE_CLAIM,device,trackingAttempt(),"interface_id",control.getId());cc=connection.claimInterface(control,true);UsbStartupTracking.operation(UsbStartupTracking.Event.INTERFACE_CLAIM,device,trackingAttempt(),"interface_id",control.getId(),cc?0:-1);if(!cc)throw new IOException("MDI control interface unavailable");
            if(stopping)throw new IOException("Stopped before MDI interface claim");
            UsbStartupTracking.result(UsbStartupTracking.Event.INTERFACE_CLAIM,device,trackingAttempt(),"interface_id",data.getId());dc=connection.claimInterface(data,true);UsbStartupTracking.operation(UsbStartupTracking.Event.INTERFACE_CLAIM,device,trackingAttempt(),"interface_id",data.getId(),dc?0:-1);if(!dc)throw new IOException("MDI data interface unavailable");
            if(stopping)throw new IOException("Stopped before MDI transport start");
            attempt.stage(ConnectionAttempt.Stage.TRANSPORT_START);track(UsbStartupTracking.Event.TRANSPORT_START,device);
            boolean capture=(getApplicationInfo().flags&android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0&&getIntent().getBooleanExtra("mdi_capture",false);
            transportStarted=true;
            File mdiLog=new File(directory,"native-process-private.log");
            VinPrivacy.watchLog(mdiLog);
            int result;
            try{
                result=MdiNative.nativeRun(connection.getFileDescriptor(),directory.getAbsolutePath(),
                    new File(getApplicationInfo().nativeLibraryDir,"libtech2_mdi.so").getAbsolutePath(),sessionFirmware.getAbsolutePath(),authority,capture);
            }finally{VinPrivacy.unwatchLog(mdiLog);}
            carrierResult=result;
            JSONObject report=json(new File(directory,"result-private.json"),65536);
            transportClean=report.optBoolean("filter_disabled")&&report.optBoolean("halt_sent")&&report.optBoolean("USB_IN_cancel_reaped")&&report.optBoolean("discovery_multicast_left");
            JSONObject workflow=report.optJSONObject("workflow");JSONObject nativeResult=workflow==null?null:workflow.optJSONObject("native_firmware");
            MdiSessionOutcome outcome=new MdiSessionOutcome(result,nativeResult,workflow);nativeExit=outcome.exitCode;forcedNative=outcome.forced;executionFailed=outcome.failed;workflowSucceeded=!executionFailed;nativeLaunched=outcome.nativeLaunched;
            if(!outcome.pduVersion.isEmpty())pduVersion=outcome.pduVersion;
            setup=workflow==null?"":workflow.optString("setup_needed");
            if(nativeResult!=null)transportClean&=nativeResult.optBoolean("transport_cleanup_ok");
            end=executionFailed?"MDI native session failed":stopping?(detached?"MDI USB disconnected during the session":"Stopped by operator"):!setup.isEmpty()?"MDI identified · setup needed":result==0?"MDI session ended":workflow!=null&&workflow.has("error")?workflow.optString("error"):"MDI connection or session failed";
            if(!nativeLaunched&&executionFailed)end=MdiSessionOutcome.failureMessage(outcome.failureCategory,outcome.managementReason,outcome.pduVersion);
        }catch(Throwable error){
            executionFailed=!stopping||detached||transportStarted;
            end=executionFailed?(error instanceof IOException?error.getMessage():"MDI connection failed"):"Stopped before MDI transport started";
            if(detached)attempt.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.DISCONNECTED);
            else if(executionFailed)attempt.failure(error);
        }finally{
            settlingUsb=false;
            if(executionFailed&&!nativeLaunched)track(UsbStartupTracking.Event.INITIALIZATION_FAILED,device);
            attempt.stage(ConnectionAttempt.Stage.CLEANUP);
            usbClean&=activeTrace.releasesOk;
            if(connection!=null){
                if(dc)usbClean&=releaseClaim(connection,data);
                if(cc)usbClean&=releaseClaim(connection,control);
                try {
                    connection.close();
                    track(UsbStartupTracking.Event.USB_CLOSED,device);
                } catch(RuntimeException closeFailure) {
                    usbClean=false;
                    closeFailed=true;
                }
            }
            try{if(directory!=null)FirmwareStore.writeJson(new File(directory,"java-release.json"),new JSONObject().put("data_claimed",dc).put("control_claimed",cc).put("USB_release_ok",usbClean).put("connection_closed",usbOpened&&!closeFailed)
                .put("configuration_before",configuration.before).put("configuration_after",configuration.after).put("configuration_changed",configuration.changed).put("configuration_reinitialized",configuration.reinitialized).put("active_interfaces_detached",configuration.detached)
                .put("configuration_selection_attempts",configuration.selectionAttempts).put("configuration_first_errno",configuration.firstError).put("configuration_last_errno",configuration.lastError).put("temporary_release_errno",configuration.releaseError)
                .put("startup_settle_ms",startup==null?0:startup.elapsed).put("startup_reattachments",startup==null?0:startup.reattachments).put("reopened_configuration",switches==0?JSONObject.NULL:activeTrace.after));}catch(Exception ignored){}
            InteractiveKeyPump input=keyPump;if(input!=null)input.close();keyPump=null;
            if(lease!=null)lease.close();
            String usbState=!usbOpened?"not_attempted":usbClean?"succeeded":"failed",protocolState=transportClean?"succeeded":carrierResult==null?"unknown":"failed";
            final boolean finalFailure=executionFailed||forcedNative||detached||!usbClean||carrierResult!=null&&!transportClean||!stopping&&!workflowSucceeded;
            final File completedOutput=directory;
            final boolean released=transportClean&&usbClean;
            final PolicyBlock paused=directory==null||stopping||detached||forcedNative||!released?null:PolicyBlock.scanProgramming(new File(directory,"native-process-private.log"));
            final String result=paused!=null?paused.status()+NativeSessionEnd.cleanupSuffix(usbState,protocolState):nativeLaunched?(nativeExit==null&&!forcedNative?"MDI firmware process result unavailable · Changes not verified; check saved session"+NativeSessionEnd.cleanupSuffix(usbState,protocolState):NativeSessionEnd.message("MDI",nativeExit,forcedNative,stopping,usbState,protocolState)):end+" · Changes not verified; check saved session"+NativeSessionEnd.cleanupSuffix(usbState,protocolState);
            final String requiredSetup=setup;
            try{if(directory!=null)FirmwareStore.writeJson(new File(directory,"host-release.json"),new JSONObject().put("schema",1).put("adapter","mdi").put("native_run_result",carrierResult==null?JSONObject.NULL:carrierResult).put("child_exit_code",nativeExit==null?JSONObject.NULL:nativeExit).put("forced_termination",forcedNative).put("usb_release",usbState).put("protocol_cleanup",protocolState).put("workflow_qualified",false));}catch(Exception ignored){}
            if(detached)attempt.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.DISCONNECTED);
            attempt.cleanup(nativeExit,forcedNative,usbState,protocolState);
            // A USB detach is a transport loss, not an operator stop.
            attempt.finish(finalFailure?ConnectionAttempt.Outcome.FAILED:stopping?ConnectionAttempt.Outcome.CANCELLED:workflowSucceeded&&released?ConnectionAttempt.Outcome.COMPLETED:ConnectionAttempt.Outcome.FAILED,
                finalFailure?(!released?ConnectionAttempt.Reason.CLEANUP_FAILED:ConnectionAttempt.Reason.PROTOCOL_OR_PROCESS_ERROR):stopping?ConnectionAttempt.Reason.USER_STOP:!requiredSetup.isEmpty()?ConnectionAttempt.Reason.SETUP_REQUIRED:workflowSucceeded?ConnectionAttempt.Reason.NONE:ConnectionAttempt.Reason.PROTOCOL_OR_PROCESS_ERROR);
            final String failureDetails=attempt.failed()?"\n\n"+ConnectionAttempt.failureSummary(this,completedOutput):"";
            completion=()->{
                if(closed||this.attempt!=attempt)return;
                if(paused!=null)health.unsupportedOperation();
                else if(finalFailure)health.endedFailure(completedOutput,result,"Session ended with a problem");
                else health.expectedStop();
                lcdPump.clear();
                setMessage(result);
                console.setText(result+failureDetails);
                setResult(RESULT_CANCELED,new Intent().putExtra("summary",result));
                if(paused!=null&&foreground)FullSessionPrompt.offer(this,paused,null);
                if(!stopping&&foreground&&released&&!requiredSetup.isEmpty())showSetup(requiredSetup);
                if(pendingTool!=null){Runnable next=pendingTool;pendingTool=null;next.run();}};
        }
        return completion;
    }
    private void showSetup(String required){
        if("firmware".equals(required))new AlertDialog.Builder(this).setTitle("Firmware setup needed")
            .setMessage("The MDI serial number was retrieved automatically. Select and download diagnostic software before starting firmware.")
            .setNegativeButton("Cancel",null).setPositiveButton("Firmware selection",(d,w)->startActivity(new Intent(this,FirmwareActivity.class))).show();
    }
    private static JSONObject json(File f,int maximum)throws Exception{
        if(!f.isFile()||f.length()>maximum)throw new IOException("MDI result unavailable");
        return new JSONObject(new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8));
    }
    private void observe(){
        security.refresh();update();
        if(closed||!running.get()||directory==null||!observing.compareAndSet(false,true))return;
        final File run=directory,output=nativeDirectory;
        observer.execute(()->{try{
            JSONObject phase=json(new File(run,"session-state.json"),4096);
            VehicleIdentity fresh=identity;
            if(fresh==null){try{
                JSONObject vin=json(new File(run,"vin-private.json"),256*1024);
                if(vin.optBoolean("cleanup_ok")&&"fresh_vin_received".equals(vin.optString("status"))){
                    String value=vin.getString("fresh_vin");
                    fresh=new VehicleIdentity(value,java.time.Instant.now().toString(),"MDI fresh HS-CAN ECU VIN",VehicleIdentity.year(value),"not_requested","","","","","");
                    VehicleSession.save(new File(output,VehicleSession.FILE),fresh);VehicleSession.save(new File(getFilesDir(),"last-vehicle.json"),fresh);
                }
            }catch(Exception notReady){}}
            final VehicleIdentity vehicle=fresh;
            final String observedPdu=phase.optString("pdu_version","");
            ui.post(()->{if(closed||directory!=run||!running.get()||stopping)return;
                identity=vehicle;
                if(observedPdu.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){1,3}"))pduVersion=observedPdu;
                String state=phase.optString("state");
                if(!state.equals(observedPhase)){observedPhase=state;if(!frameSeen)setMessage(phase.optString("message"));}
                security.refresh();ignition.refresh(output,true);update();});
        }catch(Exception pending){}finally{observing.set(false);}});
    }
    private boolean key(int code){
        if(!foreground||!running.get()||stopping||code<0||code>31)return false;
        InteractiveKeyPump pump=keyPump;if(pump==null)return false;health.input();return pump.offer(String.format(Locale.ROOT,"0x%02x",code));
    }
    private boolean nativeWorkerAlive(){
        File output=nativeDirectory;if(output==null||!running.get()||stopping)return false;
        try{
            int pid=json(new File(output,"native-menu.json"),16384).getInt("process_id");if(pid<=0)return false;
            android.system.Os.kill(pid,0);
            byte[] command=Files.readAllBytes(new File("/proc/"+pid+"/cmdline").toPath());
            String arguments=new String(command,StandardCharsets.UTF_8);
            return arguments.contains(new File(getApplicationInfo().nativeLibraryDir,"libtech2_mdi.so").getAbsolutePath())&&arguments.contains(output.getAbsolutePath());
        }catch(Exception unavailable){return false;}
    }
    private void stop(String reason){
        boolean active=running.get()||permissionPending;
        if(permissionPending&&!running.get()&&attempt!=null){
            if(detached)attempt.finish(ConnectionAttempt.Outcome.FAILED,ConnectionAttempt.Reason.DISCONNECTED);
            else attempt.finish(ConnectionAttempt.Outcome.CANCELLED,ConnectionAttempt.Reason.USER_STOP);
        }
        requests.cancel();permissionPending=false;stopping=true;health.expectedStop();
        InteractiveKeyPump pump=keyPump;if(pump!=null)pump.cancel();
        File run=directory;
        if(run!=null&&running.get())new Thread(()->{try{Files.write(new File(run,"session-stop").toPath(),new byte[]{1});}catch(IOException ignored){}} ,"mdi-stop").start();
        lcdPump.clear();if(active)setMessage(running.get()?reason+" · waiting for MDI cleanup":reason);
    }
    private void restart(boolean collect){
        if(running.get()||closed)return;
        UsbDevice current=attached();if(current==null){setMessage("Reconnect MDI before returning to firmware");return;}
        if(collect){startActivity(new Intent(this,MdiUsbActivity.class).putExtra("mdi_security_collect",true).putExtra(SecurityCollectionMode.EXTRA,SecurityCollectionMode.from(getIntent())).putExtra(SecurityCollectionMode.PLATFORM_EXTRA,getIntent().getStringExtra(SecurityCollectionMode.PLATFORM_EXTRA))
            .putExtra("usb_device_name",current.getDeviceName()).putExtra("auto_start",true));finish();return;}
        authority="full";stopping=false;detached=false;security.returnedToFirmware();discover();
    }
    private android.app.Dialog actions(){
        return new SessionSheet.Menu(this)
            .add(security.readyToProcess()?"Process existing data":"Get security access",()->{SessionSheet.show(this,"Vehicle and security details",details);security.requestAccess();})
            .add("ECU information",()->originalMenus("ECU information"))
            .add("Read DTC",()->originalMenus("Read DTC"))
            .add("Clear DTC",()->originalMenus("Clear DTC"))
            .add("Engine Data",()->originalMenus("Engine Data"))
            .add("Saved DTC reports",()->DtcReportView.showSavedReports(this))
            .add(workspace.expanded()?"Show header":"Expand screen",workspace::toggleExpanded)
            .add("App menu",this::appMenu).show("Actions");
    }
    private void originalMenus(String name){new AlertDialog.Builder(this).setTitle(name).setMessage("Use the original firmware menus for this MDI operation. Automatic menu shortcuts are not available yet. Close this message, then choose the operation in the firmware.").setPositiveButton("Done",null).show();}
    private void appMenu(){
        SessionSheet.Menu menu=new SessionSheet.Menu(this);
        menu.add("AI control (MCP)",()->AndroidMcp.show(this));
        if(running.get()||permissionPending)menu.add("Stop emulation",()->stop("Stopped by operator"));
        else menu.add("Connect and start",this::discover);
        menu.add("Back to adapter selection",()->{stop("Returning to adapter selection");finish();});
        menu.add("Firmware selection",()->{
            Runnable open=()->startActivity(new Intent(this,FirmwareActivity.class));
            if(running.get())new AlertDialog.Builder(this).setTitle("Firmware selection").setMessage("Stop and release MDI before selecting diagnostic software?")
                .setNegativeButton("Keep running",null).setPositiveButton("Stop and select",(d,w)->{pendingTool=open;stop("Stopping before firmware selection");}).show();else open.run();})
            .add("Preferences",controls::showPreferences)
            .add("Report issue",()->{if(!running.get())startActivity(new Intent(this,SupportReportActivity.class));})
            .add("Console",controls::showConsole)
            .add("About / Support",()->ProjectSupport.show(this))
            .add("Firmware controls help",controls::showHelp).show("App menu");
    }
    @Override protected void onStart(){super.onStart();foreground=true;AndroidMcp.bind(this,mcpOwner);}
    @Override protected void onStop(){AndroidMcp.unbind(this);foreground=false;if(running.get()||permissionPending)stop("App left foreground");super.onStop();}
    @Override protected void onDestroy(){closed=true;stop("Session closed");ui.removeCallbacksAndMessages(null);lcdPump.close();security.close();reports.close();observer.shutdown();unregisterReceiver(receiver);super.onDestroy();}
}
