# Run in 32-bit PowerShell under an external watchdog.
# Allowlisted T8 identification reads: service 1A; ISO15765 @ 500000.
# No session changes, security access, writes, erase, reset or programming.
$ErrorActionPreference='Stop'
$ProgressPreference='SilentlyContinue'
if ([IntPtr]::Size -ne 4) { throw '32-bit process required' }
$workerSource = @'
using System;
using System.Diagnostics;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
public static class VcxT8Vin {
 [StructLayout(LayoutKind.Sequential)]
 public struct Msg {
  public uint ProtocolID, RxStatus, TxFlags, Timestamp, DataSize, ExtraDataIndex;
  [MarshalAs(UnmanagedType.ByValArray, SizeConst=4128)] public byte[] Data;
 }
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruOpen(IntPtr name, out uint id);
 static uint PassThruOpen(IntPtr name, out uint id){return NanoJ2534Provider.Export<D_PassThruOpen>("PassThruOpen")(name,out id);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruClose(uint id);
 static uint PassThruClose(uint id){return NanoJ2534Provider.Export<D_PassThruClose>("PassThruClose")(id);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruConnect(uint device, uint protocol, uint flags, uint baud, out uint channel);
 static uint PassThruConnect(uint device, uint protocol, uint flags, uint baud, out uint channel){return NanoJ2534Provider.Export<D_PassThruConnect>("PassThruConnect")(device,protocol,flags,baud,out channel);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruDisconnect(uint channel);
 static uint PassThruDisconnect(uint channel){return NanoJ2534Provider.Export<D_PassThruDisconnect>("PassThruDisconnect")(channel);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruStartMsgFilter(uint channel, uint type, ref Msg mask, ref Msg pattern, ref Msg flow, out uint filter);
 static uint PassThruStartMsgFilter(uint channel, uint type, ref Msg mask, ref Msg pattern, ref Msg flow, out uint filter){return NanoJ2534Provider.Export<D_PassThruStartMsgFilter>("PassThruStartMsgFilter")(channel,type,ref mask,ref pattern,ref flow,out filter);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruStopMsgFilter(uint channel, uint filter);
 static uint PassThruStopMsgFilter(uint channel, uint filter){return NanoJ2534Provider.Export<D_PassThruStopMsgFilter>("PassThruStopMsgFilter")(channel,filter);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruWriteMsgs(uint channel, ref Msg msg, ref uint count, uint timeout);
 static uint PassThruWriteMsgs(uint channel, ref Msg msg, ref uint count, uint timeout){return NanoJ2534Provider.Export<D_PassThruWriteMsgs>("PassThruWriteMsgs")(channel,ref msg,ref count,timeout);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruReadMsgs(uint channel, [In,Out] ref Msg msg, ref uint count, uint timeout);
 static uint PassThruReadMsgs(uint channel, [In,Out] ref Msg msg, ref uint count, uint timeout){return NanoJ2534Provider.Export<D_PassThruReadMsgs>("PassThruReadMsgs")(channel,ref msg,ref count,timeout);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruGetLastError(StringBuilder text);
 static uint PassThruGetLastError(StringBuilder text){return NanoJ2534Provider.Export<D_PassThruGetLastError>("PassThruGetLastError")(text);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_ReadVoltage(uint device, uint ioctl, IntPtr input, out uint millivolts);
 static uint ReadVoltage(uint device, uint ioctl, IntPtr input, out uint millivolts){return NanoJ2534Provider.Export<D_ReadVoltage>("PassThruIoctl")(device,ioctl,input,out millivolts);}
 [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint D_PassThruReadVersion(uint device, StringBuilder firmware, StringBuilder dll, StringBuilder api);
 static uint PassThruReadVersion(uint device, StringBuilder firmware, StringBuilder dll, StringBuilder api){return NanoJ2534Provider.Export<D_PassThruReadVersion>("PassThruReadVersion")(device,firmware,dll,api);}
 static List<string> summaries = new List<string>();
 public static bool IsNanoFirmware(string firmware) { return NanoProviderSelection.IsNanoFirmware(firmware); }
 static Stopwatch clock = Stopwatch.StartNew();
 static void Log(string s) { Console.WriteLine("{0:o} +{1}ms {2}", DateTime.UtcNow, clock.ElapsedMilliseconds, s); Console.Out.Flush(); }
 static void Check(string call, uint rc) {
  Log(call+" rc=0x"+rc.ToString("X8"));
  if(rc!=0) { var s=new StringBuilder(1024); PassThruGetLastError(s); throw new Exception(call+": "+s); }
 }
 static void Cleanup(string call, Func<uint> action) {
  try { Log(call+" rc=0x"+action().ToString("X8")); }
  catch(Exception e) { Log("CLEANUP_ERROR "+call+" "+e.Message); }
 }
 static Msg Message(uint id, params byte[] payload) {
  var m=new Msg { ProtocolID=6, Data=new byte[4128], DataSize=(uint)(4+payload.Length) };
  m.Data[0]=(byte)(id>>24);m.Data[1]=(byte)(id>>16);m.Data[2]=(byte)(id>>8);m.Data[3]=(byte)id;
  Array.Copy(payload,0,m.Data,4,payload.Length);return m;
 }
 static bool Query(uint channel,byte pid,string name) {
   Msg tx=Message(0x7E0,0x1A,pid);tx.TxFlags=0x40;uint n=1;
   Log("REQUEST CAN=7E0 payload=1A "+pid.ToString("X2")+"; command="+name+"; ISO-TP framing/flow-control handled by driver");
   Log("CALL PassThruWriteMsgs channel="+channel+" count=1 timeout_ms=500 tx_flags=0x40 bytes="+BitConverter.ToString(tx.Data,0,(int)tx.DataSize));
   Check("PassThruWriteMsgs",PassThruWriteMsgs(channel,ref tx,ref n,500));
   Log("DRIVER_ACCEPTED_MESSAGES="+n+" (not evidence of ECU response)");
   if(n!=1)throw new Exception("Request was not accepted");
   long deadline=clock.ElapsedMilliseconds+4000;
   while(clock.ElapsedMilliseconds<deadline) {
    Msg rx=new Msg { Data=new byte[4128] };n=1;
    Log("CALL PassThruReadMsgs channel="+channel+" capacity=1 timeout_ms=250");
    uint rc=PassThruReadMsgs(channel,ref rx,ref n,250);
    Log("RETURN PassThruReadMsgs rc=0x"+rc.ToString("X8")+" count="+n);
    if(rc==0x10 || rc==0x09)continue; // J2534 ERR_BUFFER_EMPTY / ERR_TIMEOUT.
    if(rc!=0)Check("PassThruReadMsgs",rc);
    if(n==0)continue;
    if(n!=1 || rx.DataSize>4128)throw new Exception("Invalid received message size/count");
    Log("RX status=0x"+rx.RxStatus.ToString("X8")+" protocol="+rx.ProtocolID+" timestamp_us="+rx.Timestamp+" bytes="+BitConverter.ToString(rx.Data,0,(int)rx.DataSize));
    if((rx.RxStatus & 0x0B)!=0) { Log("INDICATION only: not a complete ECU reply");continue; }
    if(rx.RxStatus!=0 || rx.ProtocolID!=6 || rx.DataSize<6)continue;
    uint id=((uint)rx.Data[0]<<24)|((uint)rx.Data[1]<<16)|((uint)rx.Data[2]<<8)|rx.Data[3];
    if(id!=0x7E8)continue;
    if(rx.Data[4]==0x5A && rx.Data[5]==pid) {
     if(pid==0x90) {
      if(rx.DataSize!=23)throw new Exception("VIN reply has invalid length");
      string vin=Encoding.ASCII.GetString(rx.Data,6,17);
      if(!Regex.IsMatch(vin,"^[A-HJ-NPR-Z0-9]{17}$"))throw new Exception("VIN reply has invalid characters");
      Log("ECU_VIN="+vin);
     }
     string value=Encoding.ASCII.GetString(rx.Data,6,(int)rx.DataSize-6);
     bool printable=true;
     for(int i=6;i<(int)rx.DataSize;i++)if(rx.Data[i]<0x20 || rx.Data[i]>0x7E)printable=false;
     value=printable?value.Trim():BitConverter.ToString(rx.Data,6,(int)rx.DataSize-6).Replace("-"," ")+" (hex)";
     summaries.Add("SUMMARY TX 7E0: 1A "+pid.ToString("X2")+" -> RX 7E8: 5A "+pid.ToString("X2")+" "+name+"="+value);
     Log("IDENTITY pid="+pid.ToString("X2")+" name="+name+" value="+value+" payload="+BitConverter.ToString(rx.Data,6,(int)rx.DataSize-6));
     return true;
    }
    if(rx.DataSize>=7 && rx.Data[4]==0x7F && rx.Data[5]==0x1A) {
     Log("ECU_NEGATIVE_RESPONSE NRC=0x"+rx.Data[6].ToString("X2"));
     if(rx.Data[6]!=0x78)return false;
    }
   }
   Log("TIMEOUT command="+name+" pid="+pid.ToString("X2")+": no matching reply within 4000ms");return false;
 }
 public static int Run() {
  uint device=0,channel=0,filter=0;bool opened=false,connected=false,filtered=false;
  try {
   if(IntPtr.Size!=4 || Marshal.SizeOf(typeof(Msg))!=4152) throw new Exception("Unexpected native ABI");
   Log("LIVE scope=read-identification-only; process=32-bit; J2534-message-bytes=4152");
   Log("CALL PassThruOpen name=NULL");
   Check("PassThruOpen",PassThruOpen(IntPtr.Zero,out device));opened=true;
   var fw=new StringBuilder(256);var dll=new StringBuilder(256);var api=new StringBuilder(256);
   Log("CALL PassThruReadVersion device="+device);
   uint versionRc=PassThruReadVersion(device,fw,dll,api);
   Log("PassThruReadVersion rc=0x"+versionRc.ToString("X8"));
   Check("Adapter identity read",versionRc);
   Log("ADAPTER_VERSION firmware="+fw+" dll="+dll+" api="+api);
   if(!IsNanoFirmware(fw.ToString()))
    throw new Exception("Vendor device identity is not VCX-NANO; no ECU request sent");
   Log("ADAPTER_IDENTITY=VCX-NANO");
   if(Environment.GetEnvironmentVariable("VCX_READ_PROFILE")=="AdapterIdentity")return 0;
   Log("CALL PassThruIoctl READ_VBATT device="+device+" ioctl=3");
   uint mv;uint voltageRc=ReadVoltage(device,3,IntPtr.Zero,out mv);
   Log("READ_VBATT rc=0x"+voltageRc.ToString("X8")+(voltageRc==0?" millivolts="+mv:""));
   Log("CALL PassThruConnect device="+device+" protocol=6 flags=0 baud=500000");
   Check("PassThruConnect ISO15765 flags=0 baud=500000 default-HSCAN",PassThruConnect(device,6,0,500000,out channel));connected=true;
   Msg mask=Message(0x7FF),pattern=Message(0x7E8),flow=Message(0x7E0);
   Log("CALL PassThruStartMsgFilter channel="+channel+" type=3 mask=000007FF pattern=000007E8 flow=000007E0");
   Check("FLOW_CONTROL_FILTER mask=7FF response=7E8 flow=7E0",PassThruStartMsgFilter(channel,3,ref mask,ref pattern,ref flow,out filter));filtered=true;
   bool identity=Environment.GetEnvironmentVariable("VCX_READ_PROFILE")=="Identity";
   if(!Query(channel,0x90,"VIN"))return 2;
   if(identity) {
    byte[] pids={0x71,0x08,0x74,0xB4,0x95,0x73};
    string[] names={"ECU hardware","Software version","Calibration set","ECU serial number","ECU SW version number","ECU codefile version"};
    int succeeded=1;
    for(int i=0;i<pids.Length;i++) {
     if(Query(channel,pids[i],names[i]))succeeded++;
     else { Log("IDENTITY_SUITE incomplete: stopping after failed reply to avoid stale response ambiguity"); break; }
    }
    Log("IDENTITY_SUITE successful="+succeeded+" requested=7");
    if(succeeded!=7)return 4;
   }
   return 0;
  } catch(Exception e) { Log("ERROR "+e.Message);return 1; }
  finally {
   if(filtered) { Log("CALL PassThruStopMsgFilter channel="+channel+" filter="+filter); Cleanup("PassThruStopMsgFilter",delegate {return PassThruStopMsgFilter(channel,filter);}); }
   if(connected) { Log("CALL PassThruDisconnect channel="+channel); Cleanup("PassThruDisconnect",delegate {return PassThruDisconnect(channel);}); }
   if(opened) { Log("CALL PassThruClose device="+device); Cleanup("PassThruClose",delegate {return PassThruClose(device);}); }
   NanoJ2534Provider.Release();
   foreach(string summary in summaries)Log(summary);
  }
 }
}
'@
$loaderPath=Join-Path $env:OPENSAAB_NANO_ROOT 'adapter-tools\j2534_provider.cs'
Add-Type -TypeDefinition ($workerSource + "`n" + (Get-Content -LiteralPath $loaderPath -Raw))
$result=[VcxT8Vin]::Run()
Write-Output ('PROBE_RESULT='+$result)
exit $result
