// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.IOException;
import java.util.List;

/** USB-only cold-start handoff. Never opens a protocol or replays a session. */
final class MdiUsbStartup {
    static final long QUIET_MS=8000, DEADLINE_MS=25000;
    static final class Device {
        final String name;final int id,vendor,product;
        Device(String name,int id,int vendor,int product){this.name=name;this.id=id;this.vendor=vendor;this.product=product;}
        boolean same(Device other){return other!=null&&id==other.id&&vendor==other.vendor&&product==other.product&&name.equals(other.name);}
    }
    interface Port {
        long now();boolean stopped();List<Device> devices()throws IOException;void pause()throws InterruptedException;
    }
    static final class Result {
        final Device device;final int reattachments;final long elapsed;
        Result(Device device,int reattachments,long elapsed){this.device=device;this.reattachments=reattachments;this.elapsed=elapsed;}
    }
    static Result await(Port port,Device original)throws IOException,InterruptedException {
        return await(port,original,null);
    }
    static Result await(Port port,Device original,Result previous)throws IOException,InterruptedException {
        // Permission dialogs have their own timeout. Reopening must never reset the settling budget.
        long quiet=port.now();
        long start=quiet-(previous==null?0:previous.elapsed);
        Device last=null;
        boolean missing=false;
        int changes=previous==null?0:previous.reattachments;
        while(true){
            if(port.stopped())throw new IOException("Stopped while MDI USB was settling");
            long now=port.now();
            if(now-start>=DEADLINE_MS)throw new java.net.SocketTimeoutException("MDI USB did not settle before startup; no protocol session was started");
            List<Device> candidates=port.devices();
            if(candidates.size()>1)throw new IOException("Multiple MDI candidates during USB startup; select one adapter");
            Device current=candidates.isEmpty()?null:candidates.get(0);
            if(current!=null&&(current.vendor!=original.vendor||current.product!=original.product))
                throw new IOException("MDI USB identity changed during startup; select the adapter again");
            if(current==null){quiet=now;missing=true;}
            else {
                if(last==null||missing||!current.same(last)){if(missing||!current.same(original))changes++;quiet=now;}
                last=current;missing=false;
                if(now-quiet>=QUIET_MS){if(port.stopped())throw new IOException("Stopped while MDI USB was settling");return new Result(current,changes,now-start);}
            }
            port.pause();
        }
    }
    private MdiUsbStartup(){}
}
