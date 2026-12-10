// SPDX-License-Identifier: MPL-2.0
import com.opensaab.kline.WireGate;import java.util.*;
public class KlineWireGateTest{
 static void check(boolean ok){if(!ok)throw new AssertionError();}
 public static void main(String[] a){
  List<String> startup=Arrays.asList("ID","OPEN","KLINE","RATE","P1","P3","P4","INIT","VIN");
  WireGate g=new WireGate(startup,"READ","CLOSE","END");
  check(!g.allow("VIN",false));check(!g.allow("CAN",false));check(!g.allow("END",false));
  for(String s:startup)check(g.allow(s,false));
  check(!g.allow("VIN",false));check(!g.allow("INIT",false));check(!g.allow("SET_VOLTAGE",false));
  check(g.allow("READ",false));check(!g.allow("READ",true));check(g.allow("CLOSE",true));check(!g.allow("CLOSE",true));check(g.allow("END",true));check(!g.allow("ID",false));
  for(int stage=0;stage<=startup.size();stage++){
   g=new WireGate(startup,"READ","CLOSE","END");for(int i=0;i<stage;i++)check(g.allow(startup.get(i),false));
   if(stage<startup.size())check(!g.allow(startup.get(stage),true));
   if(stage>=3)check(g.allow("CLOSE",true));if(stage>=2)check(g.allow("END",true));
  }
  g=new WireGate(startup,"READ","CLOSE","END");for(String s:startup)g.allow(s,false);for(int i=0;i<1024;i++)check(g.allow("READ",false));check(!g.allow("READ",false));
  System.out.println("K-Line gate checks passed: order, forbidden commands, one VIN, cancellation, cleanup, read budget.");
 }
}
