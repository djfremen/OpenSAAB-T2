// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

/**
 * App-side copy of shared/native-policy/programming.rs, applied where the app
 * owns the final adapter write. A capability limit only: nothing unlocks it.
 */
public final class ProgrammingGuard {
    /** Reply that stops the native worker without an adapter write; its cleanup can still run. */
    public static final String REPLY="ERROR programming_paused";
    public static final String NOTICE="Beta safety: avoid CIM replacement and module programming until bench recovery is verified. Module programming is paused in this version. Other full-session actions can still change the car.";

    /** Paused service this raw CAN request starts, or -1. Continuation and flow-control bytes never name one. */
    public static int service(int id,byte[] data,int from,int count){
        if(from<0||count<1||from+count>data.length)return -1;
        int end=from+count,at=from,first=data[at]&255;
        // $101 requests carry an extended target address (FE = all nodes) before the ISO-TP header.
        if(first==0xfe||id==0x101&&first>=0x40)at++;
        if(at>=end)return -1;
        int pci=data[at]&255;
        int position=pci>=1&&pci<=7?at+1:(pci&0xf0)==0x10?at+2:end;
        if(position>=end)return -1;
        int service=data[position]&255;
        return service==0xa5||service==0x34||service==0x36||service==0x37?service:-1;
    }
    /** The same check for one MX+ transmit command, such as STPXH:7E0,D:021A9000...,R:0|STM. */
    public static int stnService(String command){
        if(command==null||!command.startsWith("STPXH:"))return -1;
        int data=command.indexOf(",D:");if(data<0)return -1;
        int end=command.indexOf(',',data+3);if(end<0)end=command.length();
        String hex=command.substring(data+3,end);
        if(hex.isEmpty()||hex.length()%2!=0)return -1;
        try{
            byte[] bytes=new byte[hex.length()/2];
            for(int i=0;i<bytes.length;i++)bytes[i]=(byte)Integer.parseInt(hex.substring(i*2,i*2+2),16);
            return service(Integer.parseInt(command.substring(6,data),16),bytes,0,bytes.length);
        }catch(NumberFormatException malformed){return -1;}
    }
    /** Same wording as the Rust guard, so PolicyBlock recognizes either one. */
    public static String refusal(String adapter,int service){
        return String.format(java.util.Locale.ROOT,"Programming safety pause blocked before vehicle: adapter=%s service=%02X; no ECU rejection",adapter,service);
    }
    private ProgrammingGuard(){}
}
