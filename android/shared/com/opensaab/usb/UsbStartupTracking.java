// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Passive process-lifetime USB observation. Never opens a device or requests permission. */
public final class UsbStartupTracking {
    public enum Event { PROCESS_START, FOREGROUND, BACKGROUND, ATTACHED, DETACHED, INVENTORY,
        INVENTORY_ERROR, RECEIVER_ERROR, REPORT_SNAPSHOT, ATTEMPT_START, PERMISSION_CHECK,
        PERMISSION_REQUEST, PERMISSION_RESULT, PROFILE_CHECK, USB_OPEN, CONFIG_READ, CONFIG_SELECT,
        CONFIG_INTERFACE_CLAIM, CONFIG_INTERFACE_RELEASE, STARTUP_WAIT, STARTUP_READY,
        INTERFACE_CLAIM, TRANSPORT_START, INITIALIZATION_FAILED, USB_CLOSED, DETECTOR_REFRESH, DETECTOR_ERROR }
    static final Set<String> NUMBERS=new HashSet<>(Arrays.asList("device_slot","usb_vendor_id","usb_product_id",
        "device_count","candidate_count","configuration_value","requested_configuration","result_code","interface_id"));
    private static volatile UsbStartupTracking instance;
    private final Context context;
    private final Handler worker;
    private final UsbManager manager;
    private final Journal journal;
    private final Map<String,Integer> slots=new HashMap<>();
    private final long began=SystemClock.elapsedRealtime();
    private int nextSlot=0;
    private boolean foreground;
    private String inventory="";
    private final Runnable poll=new Runnable(){public void run(){if(foreground){snapshot(false);worker.postDelayed(this,2000);}}};
    private final BroadcastReceiver receiver=new BroadcastReceiver(){public void onReceive(Context c,Intent intent){
        UsbDevice device=intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        record(UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())?Event.DETACHED:Event.ATTACHED,device,null,null);
        worker.post(()->snapshot(true));
    }};
    private UsbStartupTracking(Context c)throws Exception {
        context=c.getApplicationContext();manager=(UsbManager)context.getSystemService(Context.USB_SERVICE);
        String version=context.getPackageManager().getPackageInfo(context.getPackageName(),0).versionName;
        journal=new Journal(new File(context.getFilesDir(),"usb-startup-tracking"),version);
        HandlerThread thread=new HandlerThread("usb-startup-tracking");thread.start();worker=new Handler(thread.getLooper());
        worker.post(()->{append(Event.PROCESS_START,null,null,null,began);snapshot(true);});
        IntentFilter filter=new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        try{if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);else context.registerReceiver(receiver,filter);}
        catch(RuntimeException error){worker.post(()->append(Event.RECEIVER_ERROR,null,null,null));}
    }
    public static synchronized void start(Context c){if(instance==null)try{instance=new UsbStartupTracking(c);}catch(Exception ignored){}}
    public static void foreground(boolean value){
        UsbStartupTracking tracker=instance;
        if(tracker==null)return;
        long observed=SystemClock.elapsedRealtime();
        tracker.worker.post(()->{
            if(tracker.foreground==value)return;
            tracker.foreground=value;
            tracker.append(value?Event.FOREGROUND:Event.BACKGROUND,null,null,null,observed);
            tracker.worker.removeCallbacks(tracker.poll);
            if(value)tracker.poll.run();
        });
    }
    public static void record(Event event,UsbDevice device,String attempt,JSONObject details){
        UsbStartupTracking tracker=instance;if(tracker==null)return;
        long observed=SystemClock.elapsedRealtime();
        // Freeze caller-owned details before crossing threads.
        final JSONObject copy;try{copy=details==null?null:new JSONObject(details.toString());}catch(Exception ignored){return;}
        tracker.worker.post(()->tracker.append(event,device,attempt,copy,observed));
    }
    public static void result(Event event,UsbDevice device,String attempt,String key,int value){
        try{record(event,device,attempt,new JSONObject().put(key,value));}catch(Exception ignored){}
    }
    public static void operation(Event event,UsbDevice device,String attempt,String key,int value,int result){
        try{record(event,device,attempt,new JSONObject().put(key,value).put("result_code",result));}catch(Exception ignored){}
    }
    public static void permission(Event event,UsbDevice device,String attempt,boolean allowed){
        try{record(event,device,attempt,new JSONObject().put("permission_granted",allowed));}catch(Exception ignored){}
    }
    private boolean mdi(UsbDevice device){return device!=null&&MdiAdapter.candidate(AdapterCatalog.identify(device.getVendorId(),device.getProductId()));}
    private int slot(UsbDevice device){String key=device.getDeviceName()+":"+device.getDeviceId();Integer id=slots.get(key);if(id==null){id=++nextSlot;slots.put(key,id);}return id;}
    private void append(Event event,UsbDevice device,String attempt,JSONObject details){
        append(event,device,attempt,details,SystemClock.elapsedRealtime());
    }
    private void append(Event event,UsbDevice device,String attempt,JSONObject details,long observed){try{
        JSONObject row=details==null?new JSONObject():new JSONObject(details.toString());
        row.put("usb_event",event.name()).put("elapsed_ms",Math.max(0,observed-began));
        if(device!=null)row.put("device_slot",slot(device)).put("usb_vendor_id",device.getVendorId()).put("usb_product_id",device.getProductId());
        if(attempt!=null)row.put("attempt_id",attempt);
        journal.append(row);
    }catch(Exception ignored){}}
    private void snapshot(boolean force){try{
        Map<String,UsbDevice> found=manager.getDeviceList();List<UsbDevice> devices=new ArrayList<>(found.values());int candidates=0;
        for(UsbDevice device:devices)if(mdi(device))candidates++;
        devices.sort(Comparator.comparing(UsbDevice::getDeviceName));
        StringBuilder key=new StringBuilder().append(found.size());
        for(UsbDevice d:devices)key.append(':').append(slot(d)).append(':').append(manager.hasPermission(d));
        if(!force&&key.toString().equals(inventory))return;inventory=key.toString();
        append(Event.INVENTORY,null,null,new JSONObject().put("device_count",found.size()).put("candidate_count",candidates));
        for(int n=0;n<Math.min(8,devices.size());n++){UsbDevice d=devices.get(n);append(Event.PERMISSION_CHECK,d,null,new JSONObject().put("permission_granted",manager.hasPermission(d)));}
    }catch(Exception ignored){append(Event.INVENTORY_ERROR,null,null,null);}}
    /** Called on the report worker. Serial barrier freezes queued events and current inventory. */
    public static JSONObject collect(int budget){UsbStartupTracking tracker=instance;if(tracker==null)return null;
        FutureTask<JSONObject> task=new FutureTask<>(()->{tracker.snapshot(true);tracker.append(Event.REPORT_SNAPSHOT,null,null,null);return tracker.journal.collect(budget);});
        try{
            if(tracker.worker.post(task))return task.get(2,TimeUnit.SECONDS);
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
        }catch(ExecutionException|TimeoutException unavailable){
            // The report can still include events processed before storage stalled.
        }
        task.cancel(false);
        try{return tracker.journal.cached(budget);}catch(Exception ignored){return null;}
    }
    static JSONObject safeEvent(JSONObject raw)throws Exception {
        JSONObject row=new JSONObject().put("usb_event",Event.valueOf(raw.getString("usb_event")).name());
        long elapsed=raw.getLong("elapsed_ms");if(elapsed<0||elapsed>9007199254740991L)throw new IllegalArgumentException();row.put("elapsed_ms",elapsed);
        for(String key:NUMBERS){Object value=raw.opt(key);if(value instanceof Integer||value instanceof Long){long n=((Number)value).longValue();if(n>=-1&&n<=65535)row.put(key,n);}}
        if(raw.opt("permission_granted") instanceof Boolean)row.put("permission_granted",raw.getBoolean("permission_granted"));
        if(raw.has("attempt_id"))row.put("attempt_id",UUID.fromString(raw.getString("attempt_id")).toString());
        return row;
    }
    /** Disk ring: three process runs, 64 events each; export two runs, 64 events each. */
    static final class Journal {
        final File root,file;final JSONObject run;int dropped;
        // Only share immutable, sanitized data with a timed-out report worker.
        private volatile String latest;
        Journal(File directory,String version)throws Exception {root=directory;root.mkdirs();String id=UUID.randomUUID().toString();file=new File(root,id+".json");
            run=new JSONObject().put("tracking_id",id).put("version",version).put("created_utc",java.time.Instant.now().toString()).put("usb_events",new JSONArray()).put("dropped_events",0);}
        // Keep up to twelve events leading into the first failure, plus a
        // rolling tail. Apply the same priority when the report budget shrinks.
        static void trimOne(JSONArray events)throws JSONException {
            int discard=0;
            for(int i=0;i<events.length();i++){
                if(!"INITIALIZATION_FAILED".equals(events.getJSONObject(i).getString("usb_event")))continue;
                if(i<=12&&i+1<events.length())discard=i+1;
                break;
            }
            events.remove(discard);
        }
        void append(JSONObject event)throws Exception {
            JSONArray events=run.getJSONArray("usb_events");
            events.put(safeEvent(event));
            if(events.length()>64){trimOne(events);dropped++;}
            run.put("dropped_events",dropped);
            latest=run.toString();
            FirmwareStore.writeJson(file,run);
            File[] files=files();for(int i=3;i<files.length;i++)files[i].delete();}
        File[] files(){File[] files=root.listFiles((dir,name)->name.matches("[a-f0-9-]{36}\\.json"));if(files==null)return new File[0];Arrays.sort(files,(a,b)->Long.compare(b.lastModified(),a.lastModified()));return files;}
        JSONObject collect(int budget)throws Exception {
            JSONArray runs=current();
            File[] files=files();
            // Current process always comes first, regardless of wall-clock/mtime changes.
            for(File f:files){if(runs.length()==2)break;if(f.equals(file))continue;if(f.length()>65536||!f.getCanonicalFile().getParentFile().equals(root.getCanonicalFile()))continue;
                try{
                    // A full, indented journal can exceed FirmwareStore's 16 KiB metadata limit.
                    byte[] bytes=Files.readAllBytes(f.toPath());
                    if(bytes.length>65536)continue;
                    JSONObject raw=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
                    String version=raw.getString("version");if(!version.matches("[A-Za-z0-9.+-]{1,96}"))continue;
                    JSONObject safe=new JSONObject().put("tracking_id",UUID.fromString(raw.getString("tracking_id")).toString()).put("version",version)
                        .put("created_utc",java.time.Instant.parse(raw.getString("created_utc")).toString());
                    JSONArray events=raw.getJSONArray("usb_events"),rows=new JSONArray();for(int i=Math.max(0,events.length()-64);i<events.length();i++)rows.put(safeEvent(events.getJSONObject(i)));
                    safe.put("usb_events",rows).put("dropped_events",Math.max(0,raw.optInt("dropped_events"))+Math.max(0,events.length()-64));runs.put(safe);
                }catch(Exception ignored){}
            }
            return fit(runs,budget);
        }
        private JSONArray current()throws JSONException {
            JSONArray runs=new JSONArray();
            String encoded=latest;
            if(encoded!=null){
                JSONObject copy=new JSONObject(encoded);
                if(copy.optString("version").matches("[A-Za-z0-9.+-]{1,96}"))runs.put(copy);
            }
            return runs;
        }
        JSONObject cached(int budget)throws JSONException {return fit(current(),budget);}
        static void trimRun(JSONArray runs)throws JSONException {
            int last=runs.length()-1;
            JSONObject oldest=runs.getJSONObject(last);
            JSONArray events=oldest.getJSONArray("usb_events");
            if(events.length()==0){runs.remove(last);return;}
            trimOne(events);
            oldest.put("dropped_events",oldest.getInt("dropped_events")+1);
        }
        private static JSONObject fit(JSONArray runs,int budget)throws JSONException {
            JSONObject out=new JSONObject().put("schema",1).put("scope","process_lifetime_foreground_poll").put("tracking_runs",runs);
            // Fit inside the existing report limit without changing its other evidence.
            while(out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>budget){
                if(runs.length()==0)return null;
                trimRun(runs);
            }
            return out;
        }
    }
    private UsbStartupTracking(){throw new AssertionError();}
}
