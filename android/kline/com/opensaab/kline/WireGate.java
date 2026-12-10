// SPDX-License-Identifier: MPL-2.0
package com.opensaab.kline;
import java.util.*;
/** Exact native-generated allowlist; never accepts an arbitrary bus command. */
public final class WireGate {
 private final List<String> startup;private final String read,close,end;
 private int next=0,reads=0;private boolean channelClosed=false,deviceClosed=false;
 public WireGate(List<String> s,String r,String c,String e){startup=new ArrayList<>(s);read=r;close=c;end=e;}
 public boolean allow(String h,boolean stopping){
  if(deviceClosed)return false;
  if(h.equals(end)&&next>=2){deviceClosed=true;return true;}
  if(h.equals(close)&&next>=3&&!channelClosed){channelClosed=true;return true;}
  if(stopping||channelClosed)return false;
  if(next<startup.size()&&h.equals(startup.get(next))){next++;return true;}
  return next==startup.size()&&h.equals(read)&&++reads<=1024;
 }
}
