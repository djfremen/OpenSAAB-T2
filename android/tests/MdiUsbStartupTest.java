// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;
import java.io.IOException;
import java.util.*;

/** Replay the recorded cold USB replacement before any protocol can start. */
public final class MdiUsbStartupTest {
    static final MdiUsbStartup.Device FIRST=new MdiUsbStartup.Device("/usb/002",2,0x525,0xa4a2);
    static final MdiUsbStartup.Device SECOND=new MdiUsbStartup.Device("/usb/003",3,0x525,0xa4a2);
    static class Host implements MdiUsbStartup.Port {
        long time,stopAt=Long.MAX_VALUE;int polls;
        public long now(){return time;}
        public boolean stopped(){return time>=stopAt;}
        public List<MdiUsbStartup.Device> devices(){polls++;return Collections.singletonList(FIRST);}
        public void pause(){time+=50;}
    }
    static void check(boolean yes,String why){if(!yes)throw new AssertionError(why);}
    static void fails(Host host,String text)throws Exception{
        try{MdiUsbStartup.await(host,FIRST);throw new AssertionError("Expected "+text);}
        catch(IOException error){check(error.getMessage().contains(text),error.getMessage());}
    }
    public static void main(String[] ignored)throws Exception {
        Host stable=new Host();MdiUsbStartup.Result ready=MdiUsbStartup.await(stable,FIRST);
        check(ready.device.same(FIRST)&&ready.elapsed==8000&&ready.reattachments==0,"Stable cold start must wait before opening protocols");
        Host replaced=new Host(){public List<MdiUsbStartup.Device> devices(){return time<6000?Collections.singletonList(FIRST):time<8350?Collections.emptyList():Collections.singletonList(SECOND);}};
        ready=MdiUsbStartup.await(replaced,FIRST);
        check(ready.device.same(SECOND)&&ready.elapsed==16350&&ready.reattachments==1,"Recorded disconnect/new USB address must reset the quiet window");
        MdiUsbStartup.Result second=MdiUsbStartup.await(new Host(),FIRST,ready);
        check(second.elapsed==24350&&second.reattachments==1,"Preserve elapsed wait and reattachments");
        try{MdiUsbStartup.await(new Host(),FIRST,second);throw new AssertionError("Budget restarted");}
        catch(IOException expected){check(expected.getMessage().contains("did not settle"),expected.getMessage());}
        Host late=new Host(){public List<MdiUsbStartup.Device> devices(){return time<4000?Collections.emptyList():Collections.singletonList(SECOND);}};
        check(MdiUsbStartup.await(late,FIRST).elapsed==12000,"Missing USB at handoff must not count as settled");
        fails(new Host(){public List<MdiUsbStartup.Device> devices(){return Collections.emptyList();}},"did not settle");
        fails(new Host(){public List<MdiUsbStartup.Device> devices(){return Arrays.asList(FIRST,SECOND);}},"Multiple");
        fails(new Host(){public List<MdiUsbStartup.Device> devices(){return Collections.singletonList(new MdiUsbStartup.Device("/usb/003",3,1,2));}},"identity changed");
        fails(new Host(){public List<MdiUsbStartup.Device> devices(){return Collections.singletonList((time/2000)%2==0?FIRST:SECOND);}},"did not settle");
        Host cancelled=new Host();cancelled.stopAt=0;fails(cancelled,"Stopped");check(cancelled.polls==0,"Cancelled startup must not enumerate");
        cancelled=new Host();cancelled.stopAt=8000;fails(cancelled,"Stopped");
        check(MdiUsbConfiguration.reinitializeActive(29,"HUAWEI","EVR-L29"),"Retain qualified Huawei Android10 reset");
        check(!MdiUsbConfiguration.reinitializeActive(37,"OnePlus","CPH2551")&&!MdiUsbConfiguration.reinitializeActive(30,"Amazon","KFTUWI")&&!MdiUsbConfiguration.reinitializeActive(30,"HUAWEI","EVR-L29"),"Other bindings must not reset an already-selected configuration");
        System.out.println("MDI_USB_STARTUP PASS: stable cold handoff, recorded re-enumeration, fresh identity, ambiguity, absolute deadline, flapping, cancellation, exact retained Huawei reset scope; no USB/protocol commands");
    }
}
