// SPDX-License-Identifier: MPL-2.0
package com.opensaab.kline;
import android.app.*;import android.content.*;import android.hardware.usb.*;import android.os.*;import android.view.*;import android.widget.*;import android.net.Uri;
import java.io.*;import java.net.*;import java.nio.charset.StandardCharsets;import java.security.*;import java.time.Instant;import java.util.*;import java.util.concurrent.TimeUnit;import java.util.zip.*;import org.json.*;

public final class MainActivity extends Activity {
 private UsbManager manager;private TextView state,details;private Button start,stop,share;private CheckBox confirmed;
 private volatile boolean cancelled,running;private boolean attempted,started,visible;private String cancelReason="";private File run;
 private JSONObject build;private String permission;private UsbDevice selected;
 private BroadcastReceiver receiver=new BroadcastReceiver(){public void onReceive(Context c,Intent i){
  if(permission.equals(i.getAction())){if(!cancelled&&visible&&selected!=null&&manager.hasPermission(selected))begin();else if(!cancelled&&selected!=null&&!manager.hasPermission(selected))finishEarly("USB permission not granted");}
 }};
 public void onCreate(Bundle b){super.onCreate(b);try{build=jsonAsset("build.json");}catch(Exception e){throw new RuntimeException("Build metadata missing",e);}
  setTitle(getApplicationInfo().loadLabel(getPackageManager()));permission=getPackageName()+".USB_PERMISSION";manager=(UsbManager)getSystemService(USB_SERVICE);
  IntentFilter filter=new IntentFilter(permission);if(Build.VERSION.SDK_INT>=33)registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);else registerReceiver(receiver,filter);
  LinearLayout content=new LinearLayout(this);content.setOrientation(1);content.setPadding(dp(18),dp(16),dp(18),dp(16));content.setBackgroundColor(0xff071525);
  ImageView icon=new ImageView(this);icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));icon.setContentDescription("OpenSAAB logo");content.addView(icon,new LinearLayout.LayoutParams(dp(48),dp(48)));
  text(content,getTitle().toString(),22);text(content,"K-Line startup VIN · personal development test",18);
  text(content,"For a petrol OG 9-3 with Trionic 7 and Chipsoft Pro 1.5.2. This experimental build has no CAN/CANdi module. It attempts one VIN read, then closes the connection. Hardware verification on your car is pending.",16);
  confirmed=new CheckBox(this);confirmed.setText("I confirm petrol Trionic 7, the car is stationary, ignition ON and engine OFF. Keep the adapter in J2534 mode.");confirmed.setTextColor(0xffeaf4f7);confirmed.setTextSize(16);confirmed.setMinHeight(dp(56));content.addView(confirmed);
  start=button(content,"Continue — read VIN at startup");stop=button(content,"Stop");share=button(content,"Review test data");stop.setEnabled(false);share.setEnabled(false);
  state=text(content,"Ready · USB permission is requested after Continue",18);details=text(content,"No VIN has been read.",15);
  start.setOnClickListener(v->prepare());stop.setOnClickListener(v->cancel("user_stop"));share.setOnClickListener(v->review());
  ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.addView(content);setContentView(scroll);
 }
 private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
 private TextView text(LinearLayout p,String s,int size){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(0xffeaf4f7);t.setPadding(0,dp(8),0,dp(8));p.addView(t);return t;}
 private Button button(LinearLayout p,String s){Button b=new Button(this);b.setText(s);b.setMinHeight(dp(52));p.addView(b,new LinearLayout.LayoutParams(-1,-2));return b;}
 private JSONObject jsonAsset(String n)throws Exception{try(InputStream in=getAssets().open(n)){ByteArrayOutputStream o=new ByteArrayOutputStream();byte[] b=new byte[4096];int k;while((k=in.read(b))!=-1)o.write(b,0,k);return new JSONObject(o.toString("UTF-8"));}}
 private void show(String s){runOnUiThread(()->{if(!isDestroyed())state.setText(s);});}
 private void cancel(String reason){cancelReason=reason;cancelled=true;show("Stopping · retaining test data");if(!started){running=false;stop.setEnabled(false);share.setEnabled(run!=null);if(run!=null)finishEarly("Stopped before USB opened: "+reason);show("Stopped before USB opened");}}
 protected void onResume(){super.onResume();visible=true;if(attempted&&!started&&!cancelled&&selected!=null&&manager.hasPermission(selected))begin();}
 protected void onStop(){visible=false;if(running)cancel("backgrounded");super.onStop();}
 protected void onDestroy(){cancelled=true;try{unregisterReceiver(receiver);}catch(Exception e){}super.onDestroy();}
 private void prepare(){
  if(attempted)return;if(!confirmed.isChecked()){show("Confirm the engine and test conditions first");return;}
  attempted=true;cancelled=false;start.setEnabled(false);confirmed.setEnabled(false);stop.setEnabled(true);running=true;
  run=new File(getFilesDir(),"kline-"+UUID.randomUUID());if(!run.mkdir()){show("Cannot create test folder");running=false;return;}
  List<UsbDevice> candidates=new ArrayList<>();for(UsbDevice d:manager.getDeviceList().values())if(d.getVendorId()==0x0483&&d.getProductId()==0x5740)candidates.add(d);
  if(candidates.size()!=1){finishEarly("Expected one Chipsoft USB device; found "+candidates.size());return;}
  selected=candidates.get(0);if(manager.hasPermission(selected))begin();else{
   show("Waiting for USB permission");int flags=PendingIntent.FLAG_UPDATE_CURRENT|(Build.VERSION.SDK_INT>=31?PendingIntent.FLAG_MUTABLE:0);
   manager.requestPermission(selected,PendingIntent.getBroadcast(this,0,new Intent(permission).setPackage(getPackageName()),flags));
  }
 }
 private void finishEarly(String reason){try{write(new File(run,"host.json"),new JSONObject().put("version",build.getString("version")).put("origin","physical").put("status","failed").put("reason",reason).put("usb_opened",false));}catch(Exception e){}running=false;stop.setEnabled(false);share.setEnabled(true);show(reason);}
 private synchronized void begin(){if(started||cancelled||!running||!visible)return;started=true;new Thread(this::session,"opensaab-kline").start();}
 private static byte[] unhex(String h)throws IOException{if(h.length()%2!=0||h.length()>32768)throw new IOException("Invalid hex size");byte[] b=new byte[h.length()/2];for(int n=0;n<b.length;n++){int a=Character.digit(h.charAt(n*2),16),c=Character.digit(h.charAt(n*2+1),16);if(a<0||c<0)throw new IOException("Invalid hex");b[n]=(byte)(a*16+c);}return b;}
 private static String hex(byte[] b,int n){StringBuilder s=new StringBuilder();for(int i=0;i<n;i++)s.append(String.format(Locale.ROOT,"%02X",b[i]&255));return s.toString();}
 private static String sha(File f)throws Exception{MessageDigest d=MessageDigest.getInstance("SHA-256");try(InputStream in=new FileInputStream(f)){byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1)d.update(b,0,n);}return hex(d.digest(),32).toLowerCase(Locale.ROOT);}
 private static void write(File f,JSONObject j)throws Exception{try(Writer w=new OutputStreamWriter(new FileOutputStream(f),StandardCharsets.UTF_8)){w.write(j.toString(2));}}
 private static JSONObject read(File f)throws Exception{if(f.length()>65536)throw new IOException("Result size");try(InputStream in=new FileInputStream(f)){byte[] b=new byte[(int)f.length()];int n=0,k;while(n<b.length&&(k=in.read(b,n,b.length-n))>0)n+=k;if(n!=b.length)throw new IOException("Incomplete result");return new JSONObject(new String(b,StandardCharsets.UTF_8));}}
 private void session(){
  UsbDeviceConnection conn=null;UsbInterface ctl=null,data=null;boolean cc=false,dc=false,usbClosed=false,quit=false;ServerSocket server=null;Socket socket=null;PrintWriter out=null;java.lang.Process child=null;Trace trace=null;String error="";
  try{
   File nativeFile=new File(getApplicationInfo().nativeLibraryDir,"libopensaab_kline.so");if(!sha(nativeFile).equals(build.getString("native_sha256")))throw new IOException("Native component hash mismatch");
   trace=new Trace(new File(run,"usb.jsonl"));
   UsbEndpoint rx=null,tx=null;
   for(int i=0;i<selected.getInterfaceCount();i++){UsbInterface it=selected.getInterface(i);if(it.getInterfaceClass()==2&&it.getInterfaceSubclass()==2)ctl=it;if(it.getInterfaceClass()==10&&it.getAlternateSetting()==0){data=it;for(int j=0;j<it.getEndpointCount();j++){UsbEndpoint ep=it.getEndpoint(j);if(ep.getType()==2){if(ep.getDirection()==128)rx=ep;else tx=ep;}}}}
   if(ctl==null||data==null||rx==null||tx==null||rx.getMaxPacketSize()!=64)throw new IOException("Unsupported Chipsoft USB layout");
   if(cancelled)throw new IOException("Cancelled before open");conn=manager.openDevice(selected);if(conn==null)throw new IOException("USB open denied");
   cc=conn.claimInterface(ctl,true);dc=conn.claimInterface(data,true);if(!cc||!dc)throw new IOException("USB claim failed");
   byte[] buffer=new byte[4096];long drainEnd=SystemClock.elapsedRealtime()+1000;int drained=0;
   while(!cancelled){int n=conn.bulkTransfer(rx,buffer,buffer.length,100);if(n<0){trace.add("startup_read_negative",null,n);break;}trace.add("startup_drain",hex(buffer,n),n);drained+=n;if(drained>65536||SystemClock.elapsedRealtime()>=drainEnd)throw new IOException("USB did not settle");}
   if(cancelled)throw new IOException("Cancelled");
   JSONObject spec=jsonAsset("gate.json");List<String> entries=new ArrayList<>();JSONArray a=spec.getJSONArray("startup");for(int i=0;i<a.length();i++)entries.add(a.getString(i));
   WireGate gate=new WireGate(entries,spec.getString("read"),spec.getString("channel_close"),spec.getString("device_close"));
   server=new ServerSocket();server.bind(new InetSocketAddress("127.0.0.1",0),1);server.setSoTimeout(5000);
   String token=UUID.randomUUID().toString();
   child=new ProcessBuilder(nativeFile.getPath(),String.valueOf(server.getLocalPort()),token,new File(run,"result.json").getPath()).redirectErrorStream(true).redirectOutput(new File(run,"worker.log")).start();
   socket=server.accept();socket.setSoTimeout(1500);socket.setTcpNoDelay(true);BufferedReader in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));out=new PrintWriter(new OutputStreamWriter(socket.getOutputStream(),StandardCharsets.US_ASCII),true);
   if(!("HELLO "+token).equals(in.readLine()))throw new IOException("Worker authentication failed");out.println("READY kline-vin");
   long until=SystemClock.elapsedRealtime()+35000;show("Reading VIN · K-Line only");
   while(SystemClock.elapsedRealtime()<until){
    String cmd=in.readLine();if(cmd==null||cmd.length()>32776)throw new IOException("Worker disconnected or line too long");
    if(cmd.equals("QUIT")){quit=true;break;}
    if(cmd.startsWith("TX ")){
     String h=cmd.substring(3);if(cancelled&&!h.equals(spec.getString("channel_close"))&&!h.equals(spec.getString("device_close"))){out.println("ERROR cancelled");continue;}
     if(!gate.allow(h,cancelled))throw new IOException("K-Line command allowlist rejected request");
     byte[] bytes=unhex(h);int n=conn.bulkTransfer(tx,bytes,bytes.length,500);trace.add("TX",h,n);if(n!=bytes.length)throw new IOException("Incomplete USB write");out.println("TXOK");
    }else if(cmd.equals("READ")){
     int n=conn.bulkTransfer(rx,buffer,buffer.length,100);trace.add(n<0?"read_negative":"RX",n<0?null:hex(buffer,n),n);
     if(!manager.getDeviceList().containsKey(selected.getDeviceName()))throw new IOException("USB adapter detached");out.println(n<=0?"EMPTY":"RX "+hex(buffer,n));
    }else throw new IOException("Unknown worker command");
    if(out.checkError())throw new IOException("Worker channel closed");
   }
   if(!quit)throw new IOException("Run deadline reached");
  }catch(Exception e){error=e.getClass().getSimpleName()+": "+e.getMessage();}
  finally{
   boolean released=true;
   if(conn!=null){try{if(dc)released&=conn.releaseInterface(data);}catch(Exception e){released=false;}try{if(cc)released&=conn.releaseInterface(ctl);}catch(Exception e){released=false;}try{conn.close();}catch(Exception e){released=false;}usbClosed=released;}
   if(out!=null&&quit)out.println(usbClosed?"CLOSED":"ERROR usb_release");
   try{if(socket!=null)socket.close();}catch(Exception e){}try{if(server!=null)server.close();}catch(Exception e){}
   if(child!=null){try{if(!child.waitFor(1200,TimeUnit.MILLISECONDS)){child.destroy();if(!child.waitFor(500,TimeUnit.MILLISECONDS))child.destroyForcibly();}}catch(Exception e){error+=" worker wait failed";}}
   try{if(trace!=null)trace.close();JSONObject host=new JSONObject().put("schema",1).put("build",build).put("origin","physical").put("utc",Instant.now().toString()).put("android",Build.VERSION.RELEASE).put("device",Build.MANUFACTURER+" "+Build.MODEL).put("run_id",run.getName()).put("usb_vid",selected.getVendorId()).put("usb_pid",selected.getProductId()).put("cancelled",cancelled).put("cancel_reason",cancelReason).put("usb_closed",usbClosed).put("worker_quit",quit).put("error",error);write(new File(run,"host.json"),host);}catch(Exception e){}
   running=false;final String err=error;runOnUiThread(()->{if(isDestroyed())return;stop.setEnabled(false);share.setEnabled(true);try{JSONObject r=read(new File(run,"result.json"));state.setText(cancelled?"Stopped · "+cancelReason:r.optString("status"));details.setText("Firmware reported: "+(r.isNull("firmware_reported")?"unknown":r.optString("firmware_reported"))+"\nStage: "+r.optString("stage")+"\n"+(cancelled?"VIN result retained in test data; stopped":"VIN: "+(r.isNull("vin")?"not received":r.optString("vin")))+"\nReason: "+r.optString("reason",err).replace('_',' ')+"\n"+settingsText(r.optJSONArray("settings"))+"\nUSB closed: "+r.optBoolean("usb_closed"));}catch(Exception e){state.setText(cancelled?"Stopped":"Test failed");details.setText(err+"\nTest data saved locally.");}});
  }
 }
 private String settingsText(JSONArray a){StringBuilder b=new StringBuilder();if(a!=null)for(int i=0;i<a.length();i++){JSONObject v=a.optJSONObject(i);if(v!=null)b.append(v.optString("name").replace('_',' ')).append(": ").append(v.isNull("value")?"unverified":v.optString("value")).append("\n");}return b.toString();}
 private void review(){if(running||run==null)return;new AlertDialog.Builder(this).setTitle("Review private test data").setMessage("This export contains the VIN if received, adapter replies, raw USB traffic, device/firmware identity and timing. It is for private development review. Keep it out of public Discord. Nothing is uploaded automatically.").setNegativeButton("Cancel",null).setPositiveButton("Choose private share recipient",(d,w)->export()).show();}
 private void export(){try{
  File folder=new File(getFilesDir(),"exports");folder.mkdirs();File zip=new File(folder,"OpenSAAB_KLine_"+UUID.randomUUID()+".zip");
  try(ZipOutputStream z=new ZipOutputStream(new FileOutputStream(zip))){for(String n:new String[]{"host.json","result.json","usb.jsonl","worker.log"}){File f=new File(run,n);if(!f.isFile())continue;if(f.length()>3*1024*1024)throw new IOException("Export bound exceeded");z.putNextEntry(new ZipEntry(n));try(InputStream in=new FileInputStream(f)){byte[] b=new byte[8192];int k;while((k=in.read(b))!=-1)z.write(b,0,k);}z.closeEntry();}}
  Uri uri=Uri.parse("content://"+getPackageName()+".exports/"+zip.getName());Intent i=new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM,uri).putExtra(Intent.EXTRA_SUBJECT,zip.getName()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);i.setClipData(ClipData.newRawUri("K-Line test",uri));startActivity(Intent.createChooser(i,"Share reviewed test data privately"));
 }catch(Exception e){show("Export failed: "+e.getMessage());}}
 private static final class Trace implements Closeable{private final Writer out;private int bytes=0;Trace(File f)throws IOException{out=new OutputStreamWriter(new FileOutputStream(f),StandardCharsets.UTF_8);}void add(String type,String hex,int n)throws Exception{String s=new JSONObject().put("utc",Instant.now().toString()).put("elapsed_ms",SystemClock.elapsedRealtime()).put("event",type).put("transferred",n).put("hex",hex==null?JSONObject.NULL:hex).toString()+"\n";bytes+=s.length();if(bytes>2*1024*1024)throw new IOException("Trace byte budget reached");out.write(s);out.flush();}public void close()throws IOException{out.close();}}
}
