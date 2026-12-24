// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.hardware.usb.*;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

/** Independent fake CH340 and handheld. No USB access, production JNI and session. */
public final class Ch340UsbTest {
    private static final String VERSION = "0.3.0-dev.ch340.2";
    private static final Tech2Cable CH = Tech2Cable.CH340;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    static final class Cable extends UsbDevice {
        int product = 0x7523;
        Cable(int id) {
            super(false, id);
            cfg.intf.addresses = new int[]{0x81, 0x82, 2};
            cfg.intf.packet = 32;
        }
        @Override public int getVendorId() { return 0x1a86; }
        @Override public int getProductId() { return product; }
    }

    static final class Link extends UsbDeviceConnection {
        private final UsbManager usb;
        private byte[] pending;
        private int step, verifies;
        private long entryTime;
        private boolean linesAttempted;

        Link(Cable cable, UsbManager usb, String test) {
            super(cable, usb, test);
            this.usb = usb;
        }

        @Override public int controlTransfer(int type, int code, int value, int index, byte[] b, int n, int timeout) {
            check(timeout > 0 && timeout <= 500);
            if (type == 0x80) return super.controlTransfer(type, code, value, index, b, n, timeout);
            if (code == 0xa4 && value == 0xff) {
                check(type == 0x40 && n == 0 && index == 0 && linesAttempted && !disabled);
                disabled = true;
                return test.equals("close failure") ? -1 : 0;
            }
            boolean old = test.equals("legacy");
            boolean split = old || test.equals("rev27") || test.equals("rev28");
            int[][] controls = {
                {0xc0, 0x5f, 0, 0, 7},
                {0x40, 0xa1, 0, 0, 0},
                {0xc0, 0x95, 0x0505, 0, 2},
                {0x40, 0x9a, 0x0505, 0x4a4a, 0},
                {0x40, 0x9a, 0x1312, old || test.equals("rev27") ? 0xd902 : 0xd982, 0},
                {0x40, 0x9a, 0x0f2c, 7, 0},
                {0xc0, 0x95, 0x2518, 0, 2},
                {0x40, 0x9a, 0x2518, split ? 0 : 0xc3, 0},
                {0x40, 0x9a, 0x2727, 0, 0},
                {0x40, 0xa4, 0x9f, 0, 0},
                {0xc0, 0x95, 0x0706, 0, 2}
            };
            if (!old && step == 2) step = 4;
            check(Arrays.equals(controls[step++], new int[]{type, code, value, index, n}));
            if (code == 0x5f) {
                b[0] = (byte)(old ? 0x25 : test.equals("unsupported") ? 0x40 :
                        test.equals("rev27") ? 0x27 : test.equals("rev28") ? 0x28 : 0x31);
                return old ? 1 : 2;
            }
            if (code == 0x95) {
                if (value == 0x0505) b[1] = 0x5a;
                if (value == 0x2518) b[1] = 1;
                if (value == 0x0706 && test.equals("short status")) return 1;
                return 2;
            }
            if (test.equals("flow failure") && value == 0x2727) return -1;
            if (test.equals("line failure") && code == 0x9a && value == 0x2518) return -1;
            if (code == 0xa4) {
                linesAttempted = true;
                if (test.equals("open failure")) return -1;
            }
            if (code == 0xa1 && test.equals("cancel setup")) usb.cancel.run();
            return 0;
        }

        @Override public int bulkTransfer(UsbEndpoint ep, byte[] data, int n, int timeout) {
            check(step == 11 && !disabled && timeout > 0 && timeout <= 500);
            if (ep.getAddress() == 2) {
                if ((test.equals("silent") || test.equals("silent entry")) && writes == 1 && verifies == 0) {
                    check(Arrays.equals(data, new byte[]{(byte)0xef, 0x56, (byte)0x80, 0x3b})
                            && System.nanoTime() - entryTime >= 2_000_000_000L);
                    verifies++;
                    writes++;
                    return n;
                }
                int logical = writes - verifies;
                check(pending == null && logical < 20);
                int offset = (logical - 1) * 40;
                int count = logical == 0 || logical == 19 ? 1 : Math.min(40, 714 - offset);
                if (logical == 0) {
                    check(Arrays.equals(data, new byte[]{(byte)0xef, 0x56, (byte)0x80, 0x3b}));
                    entryTime = System.nanoTime();
                } else if (logical == 19) check(Arrays.equals(data, new byte[]{(byte)0x8b, 0x56, 1, 0x1e}));
                else {
                    check(n == 8 && data[0] == (byte)0x81 && data[2] == 0x0f && data[3] == 0x2e);
                    check(data[4] == (byte)(offset >> 8) && data[5] == (byte)offset && data[6] == count);
                }
                pending = new byte[count + 3];
                pending[0] = data[0];
                pending[1] = (byte)(0x55 + count);
                if (logical == 0) pending[2] = 1;
                else if (logical != 19)
                    for (int i = 0; i < count; i++) pending[i+2] = (byte)(offset + i);
                for (int i = 0; i < count + 2; i++) pending[count+2] -= pending[i];
                if (test.equals("bad exit") && logical == 19) pending[count+2]++;
                writes++;
                return n;
            }
            check(ep.getAddress() == 0x82 && n == 32 && pending != null);
            if (test.equals("detached")) { usb.devices.clear(); return -1; }
            if (test.equals("silent") || (test.equals("silent entry") && verifies == 0)) {
                try { Thread.sleep(100); } catch (InterruptedException e) { throw new AssertionError(e); }
                return -1;
            }
            int length = Math.min(n, pending.length);
            System.arraycopy(pending, 0, data, 0, length);
            pending = length == pending.length ? null : Arrays.copyOfRange(pending, length, pending.length);
            return length;
        }
    }

    static void run(File root, String test) throws Exception {
        UsbManager usb = new UsbManager();
        Cable d = new Cable(7);
        Link link = new Link(d, usb, test);
        usb.link = link;
        usb.devices.put(d.getDeviceName(), d);
        switch (test) {
            case "duplicate": usb.devices.put("mock-9", new Cable(9)); break;
            case "wrong product": d.product = 0x55d3; break;
            case "permission": usb.permitted = false; break;
            case "wrong packet size": d.cfg.intf.packet = 64; break;
            case "wrong endpoint": d.cfg.intf.addresses = new int[]{2, 0x81}; break;
            case "no status endpoint": d.cfg.intf.addresses = new int[]{2, 0x82}; break;
        }
        Tech2Read read = new Tech2Read(Tech2Read.Route.USB, CH);
        usb.cancel = read::cancel;
        read.trace.enable(VERSION, CH);
        read.exchange.enable(VERSION, CH, read.trace.id());
        File dir = new File(root, "ch340-" + test);
        read.run(new Tech2UsbPort(usb, d, read), dir, (n, fixture) -> check(!fixture));
        boolean success = test.equals("modern") || test.equals("rev27") || test.equals("rev28")
                || test.equals("legacy") || test.equals("no status endpoint") || test.equals("silent entry");
        check(read.deliver(true) == success);
        String trace = read.trace.finish(read, success);
        boolean expectVerify = test.equals("silent") || test.equals("silent entry");
        check(trace.contains("CH340") && trace.contains("VERIFY_TX") == expectVerify && !trace.contains("STATUS_ONLY"));
        if (success) {
            check(trace.contains("CH340_REVISION ") && trace.contains("CH340_INITIAL_LINE 0"));
            check(trace.indexOf("CH340_FLOW_OFF 0") > trace.indexOf("CH340_INITIAL_LINE 0"));
            check(trace.contains("CH340_RX_LENGTH 4") && trace.contains("CH340_RX_LENGTH 32")
                    && trace.contains("CH340_RX_LENGTH 11") && trace.split("CH340_RX_LENGTH").length == 4);
        }
        check(read.exchange.save(dir, read, success));
        check(Tech2Exchange.history(dir).contains("CH340"));
        switch (test) {
            case "duplicate": case "wrong product": case "permission":
            case "wrong packet size": case "wrong endpoint":
                check(usb.opens == 0 && link.step == 0);
                return;
            case "handle mismatch": case "busy":
                check(link.closes == 1 && link.releases == 0 && link.step == 0);
                return;
            case "cancel setup": check(read.cancelled() && link.step == 2); break;
            case "unsupported": check(link.step == 1); break;
            case "flow failure": case "line failure":
                check(!link.linesAttempted && link.writes == 0 && !trace.contains("CH340_FLOW_OFF"));
                break;
            case "open failure": case "short status": check(link.disabled && link.writes == 0); break;
            case "silent": check(!read.exited && link.writes == 2 && link.verifies == 1); break;
            case "detached": check(!read.exited && link.writes == 1 && link.verifies == 0); break;
            case "bad exit": check(read.received == 714 && !read.exited); break;
            case "close failure": case "release error": check(!read.released && read.exited); break;
            default:
                check(success && link.writes == (test.equals("silent entry") ? 21 : 20) && read.released && read.exited);
                check(read.savedFile.getName().startsWith("USB-ch340-"));
                byte[] data = Files.readAllBytes(read.savedFile.toPath());
                check(data.length == 714);
                for (int i = 0; i < data.length; i++) check(data[i] == (byte)i);
        }
        check(link.closes == 1 && link.releases == 1 && link.linesAttempted == link.disabled);
    }

    public static void main(String[] args) throws Exception {
        check(!CH.writable && Tech2Cable.identify(0x1a86, 0x7523) == CH);
        check(Tech2Cable.identify(0x1a86, 0x55d3) == null && Tech2Cable.identify(0x1a86, 0x5523) == null);
        try { Tech2UsbPort.forWrite(null, null, CH, null, null, null); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { }
        try { new Tech2MacPort(false, CH); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { }
        File root = new File(args[0]);
        for (String test : new String[]{"modern", "legacy", "rev27", "rev28", "line failure",
                "flow failure", "no status endpoint", "unsupported",
                "duplicate", "permission", "busy", "handle mismatch", "wrong product",
                "wrong packet size", "wrong endpoint", "cancel setup", "open failure", "short status",
                "close failure", "release error", "detached", "bad exit", "silent", "silent entry"}) {
            try { run(root, test); }
            catch (Throwable e) { throw new AssertionError(test, e); }
            System.out.println("PASS CH340 " + test);
        }
        Tech2Read sim = new Tech2Read(Tech2Read.Route.SIM, CH);
        sim.run(new Tech2Simulation(CH), root, (n, fixture) -> check(fixture));
        check(sim.deliver(true) && sim.received == 714 && sim.savedFile == null && sim.source().contains("CH340"));
        System.out.println("PASS CH340 simulation, bridge and write guards");
    }
}
