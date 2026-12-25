#!/usr/bin/env python3
"""Host-only fake Android USB descriptors and transfers for the direct Tech 2 reader."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile

# Build ephemeral stubs in a temporary directory. The host JVM has no Android driver.
STUBS = {
'UsbConstants': '''
public final class UsbConstants { public static final int USB_ENDPOINT_XFER_BULK = 2, USB_ENDPOINT_XFER_INT = 3; }
''',
'UsbManager': '''
public class UsbManager {
    public final java.util.Map<String,UsbDevice> devices = new java.util.HashMap<>();
    public boolean permitted = true;
    public UsbDeviceConnection link;
    public int opens;
    public Runnable cancel;
    public int cancelIn;
    public java.util.Map<String,UsbDevice> getDeviceList() {
        if (cancelIn > 0 && --cancelIn == 0) cancel.run();
        return devices;
    }
    public boolean hasPermission(UsbDevice d) { return permitted; }
    public UsbDeviceConnection openDevice(UsbDevice d) {
        opens++;
        if (!permitted || !devices.containsKey(d.getDeviceName())) throw new AssertionError();
        return link;
    }
}
''',
'UsbDevice': '''
public class UsbDevice {
    public final boolean key;
    public final int id;
    public final UsbConfiguration cfg;
    public UsbDevice(boolean key, int id) {
        this.key = key;
        this.id = id;
        cfg = new UsbConfiguration(key);
    }
    public String getDeviceName() { return "mock-" + id; }
    public int getDeviceId() { return id; }
    public int getVendorId() { return key ? 0x06cd : 0x0403; }
    public int getProductId() { return key ? 0x0121 : 0x6001; }
    public int getConfigurationCount() { return 1; }
    public UsbConfiguration getConfiguration(int index) { return cfg; }
    public String getSerialNumber() { return null; }
}
''',
'UsbConfiguration': '''
public final class UsbConfiguration {
    public final UsbInterface intf;
    private final boolean key;
    public UsbConfiguration(boolean key) { this.key = key; intf = new UsbInterface(key); }
    public int getId() { return key ? 2 : 1; }
    public int getInterfaceCount() { return 1; }
    public UsbInterface getInterface(int index) { return intf; }
}
''',
'UsbInterface': '''
public final class UsbInterface {
    public int packet = 64;
    public int[] addresses;
    public UsbInterface(boolean key) { addresses = key ? new int[]{1,2,0x81,0x82} : new int[]{2,0x81}; }
    public int getId() { return 0; }
    public int getAlternateSetting() { return 0; }
    public int getEndpointCount() { return addresses.length; }
    public UsbEndpoint getEndpoint(int index) { return new UsbEndpoint(addresses[index], packet); }
}
''',
'UsbEndpoint': '''
public final class UsbEndpoint {
    private final int address;
    private final int packet;
    public UsbEndpoint(int address, int packet) { this.address = address; this.packet = packet; }
    public int getType() { return address == 0x81 && packet == 32 ? 3 : 2; }
    public int getAddress() { return address; }
    public int getMaxPacketSize() { return packet; }
}
''',
'UsbDeviceConnection': '''
public class UsbDeviceConnection {
    private final UsbDevice d;
    private final UsbManager manager;
    public final String test;
    public int writes, releases, closes, config, idle, forceClaims;
    public boolean disabled;
    private boolean normalClaimFailed;
    private byte[] command;
    private int configSet;
    private int verifies;
    private long entryTime;
    private boolean split;
    private void pause() {
        try { Thread.sleep(50); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }
    private byte payload(int offset) {
        if (!test.startsWith("card ")) return (byte)((offset*37+13) & 255);
        if (!test.equals("card initial") && offset >= 20 && offset < 37) return 'A';
        if (test.equals("card post") && offset >= 38 && offset < 46) return '3';
        return (byte)0xff;
    }
    public UsbDeviceConnection(UsbDevice d, UsbManager manager, String test) {
        this.d = d; this.manager = manager; this.test = test;
    }
    public byte[] getRawDescriptors() {
        byte[] bytes = new byte[18];
        bytes[0] = 18; bytes[1] = 1;
        bytes[8] = (byte)d.getVendorId(); bytes[9] = (byte)(d.getVendorId() >>> 8);
        bytes[10] = (byte)d.getProductId(); bytes[11] = (byte)(d.getProductId() >>> 8);
        if (test.equals("handle mismatch")) bytes[10]++;
        return bytes;
    }
    public int controlTransfer(int type,int code,int value,int index,byte[] b,int n,int timeout) {
        if (timeout < 1 || timeout > 500) throw new AssertionError();
        if (type == 0x80 && code == 8) {
            if (test.equals("config read error")) return -1;
            b[0] = (byte)config;
            return 1;
        }
        if (d.key || type != 0x40 || n != 0) throw new AssertionError();
        if (code == 1 && value == 0x300) {
            disabled = true;
            if (test.equals("disable error")) return -1;
        } else if (test.equals("setup error")) return -1;
        return 0;
    }
    public boolean setConfiguration(UsbConfiguration cfg) {
        if (++configSet > 1) throw new AssertionError();
        if (!test.equals("configuration mismatch")) config = cfg.getId();
        return true;
    }
    public boolean claimInterface(UsbInterface intf, boolean force) {
        if (config != d.cfg.getId()) throw new AssertionError();
        if (force) {
            if (d.key || !normalClaimFailed) throw new AssertionError();
            forceClaims++;
            return test.equals("busy force ok");
        }
        if (test.equals("busy") || test.equals("busy force ok")) {
            normalClaimFailed = true;
            return false;
        }
        return true;
    }
    public boolean releaseInterface(UsbInterface intf) { releases++; return !test.equals("release error"); }
    public void close() { closes++; }
    // Observe the fake serial data endpoints independently of the recorder under test.
    // Keep the bytes submitted on short writes, but never copy unused receive capacity.
    public static final class Transfer {
        public final boolean tx;
        public final int result;
        public final byte[] data;
        public Transfer(boolean tx, int result, byte[] buffer, int requested) {
            this.tx = tx;
            this.result = result;
            this.data = java.util.Arrays.copyOf(buffer, tx ? requested : Math.max(0, result));
        }
    }
    public final java.util.List<Transfer> transfers = new java.util.ArrayList<>();
    public int bulkTransfer(UsbEndpoint ep, byte[] data, int len, int timeout) {
        int result = transfer(ep, data, len, timeout);
        boolean tx = ep.getAddress() == (d.key ? 1 : 2);
        if (tx || ep.getAddress() == 0x81) transfers.add(new Transfer(tx, result, data, len));
        return result;
    }
    private int transfer(UsbEndpoint ep, byte[] data, int len, int timeout) {
        if (timeout <= 0 || timeout > 500) throw new AssertionError();
        int address = ep.getAddress();
        if (d.key && address == 2) {
            if (len != 34) throw new AssertionError();
            if (data[26] == 0) {
                disabled = true;
                if (test.equals("disable error")) return -1;
            } else if (test.equals("setup error")) return -1;
            return len;
        }
        if (d.key && address == 0x82) { data[10] = (byte)0x80; data[13] = 1; return 14; }
        if (address == (d.key ? 1 : 2)) {
            if (disabled) throw new AssertionError();
            if (command != null) {
                if (d.key || writes != 1 || verifies != 0 || !(test.equals("silent entry")
                        || test.equals("verify failed"))
                        || !java.util.Arrays.equals(command, data)
                        || System.nanoTime() - entryTime < 2_000_000_000L) throw new AssertionError();
                verifies++;
                writes++;
                return test.equals("verify failed") ? len - 1 : len;
            }
            if (writes == 0) {
                byte[] entry = {(byte)0xef,0x56,(byte)0x80,0x3b};
                if (!java.util.Arrays.equals(data, entry)) throw new AssertionError();
                entryTime = System.nanoTime();
            }
            command = data.clone(); writes++;
            return test.equals("short transmit") ? len - 1 : len;
        }
        if (address != 0x81 || len != 64 || command == null) throw new AssertionError();
        if (test.equals("unplug")) { manager.devices.clear(); return -1; }
        if (test.equals("idle") && idle++ == 0) return -1;
        int prefix = d.key ? 1 : 2;
        int op = command[0] & 255;
        int n = op == 0x81 ? command[6] & 255 : 1;
        if (!d.key) { data[0] = 1; data[1] = 0x60; }
        if (op == 0xef && test.equals("no ack")) { pause(); return -1; }
        if (op == 0xef && test.equals("stop verifying")) {
            pause();
            if (System.nanoTime()-entryTime >= 2_000_000_000L) manager.cancelIn = 2;
            return 2;
        }
        if (op == 0xef && verifies == 0 && (test.equals("silent entry") || test.equals("verify failed"))) {
            pause();
            return 2; // FTDI status only
        }
        if (op == 0xef && test.equals("split entry")) {
            if (!split) {
                split = true;
                data[prefix] = (byte)0xef;
                return prefix + 1;
            }
            if (System.nanoTime() - entryTime < 2_200_000_000L) { pause(); return d.key ? -1 : 2; }
            data[prefix] = 0x56; data[prefix+1] = 1; data[prefix+2] = (byte)0xba;
            command = null;
            return prefix + 3;
        }
        if (test.equals("line error")) data[prefix-1] |= 2;
        data[prefix] = command[0]; data[prefix+1] = (byte)(0x55 + n);
        if (op == 0x81) {
            int offset = ((command[4] & 255) << 8) | (command[5] & 255);
            if (offset != (writes - verifies - 2) * 40 || n != (writes - verifies == 19 ? 34 : 40))
                throw new AssertionError();
            for (int i = 0; i < n; i++) data[prefix+2+i] = payload(offset+i);
        } else if (op == 0xef && writes - verifies == 1) data[prefix+2] = 1;
        else if (writes - verifies != 20 || !java.util.Arrays.equals(command,
                new byte[]{(byte)0x8b,0x56,1,0x1e})) throw new AssertionError();
        int end = prefix + n + 2;
        for (int i = prefix; i < end; i++) data[end] -= data[i];
        if (test.equals("exit error") && op == 0x8b) data[end]++;
        if (test.equals("bad entry") && op == 0xef) data[end]++;
        if (test.equals("corrupt final") && op == 0x81 && n == 34) data[end]++;
        if (test.equals("duplicate entry") && op == 0xef) {
            System.arraycopy(data,prefix,data,prefix+4,4);
            end += 4;
        }
        command = null;
        return end + 1;
    }
}
''',
}

TEST = '''
package com.opensaab.usb;
import android.hardware.usb.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class DirectUsbTest {
    private static final String VERSION = "0.3.0-dev.ch340.2";
    private static int total;
    private static int captured;
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private interface Request { void invoke() throws IOException; }
    private static void reject(Request r) throws IOException {
        try { r.invoke(); throw new AssertionError("expected rejection"); }
        catch (IOException expected) { }
    }
    private static void scenario(File base, boolean key, String test) throws Exception {
        UsbManager m = new UsbManager();
        UsbDevice d = new UsbDevice(key, 7);
        UsbDeviceConnection c = new UsbDeviceConnection(d, m, test);
        m.link = c;
        m.devices.put(d.getDeviceName(), d);
        switch (test) {
            case "missing": m.devices.clear(); break;
            case "ambiguous": m.devices.put("mock-8", new UsbDevice(key, 8)); break;
            case "wrong model": m.devices.put(d.getDeviceName(), new UsbDevice(!key, 7)); break;
            case "path changed": m.devices.clear(); m.devices.put("mock-8", new UsbDevice(key, 8)); break;
            case "no permission": m.permitted = false; break;
            case "missing endpoint": d.cfg.intf.addresses = new int[]{2}; break;
            case "duplicate endpoint": d.cfg.intf.addresses = new int[]{2,0x81,0x81}; break;
            case "open null": m.link = null; break;
        }
        Tech2Read read = new Tech2Read(Tech2Read.Route.USB, key ? Tech2Cable.KEYSPAN : Tech2Cable.FTDI);
        m.cancel = read::cancel;
        Tech2UsbPort port = new Tech2UsbPort(m, d, read);
        if (!test.equals("idle")) read.trace.enable(VERSION, read.adapter);
        boolean raw = !test.equals("idle") && !test.equals("card initial");
        if (raw) read.exchange.enable(VERSION, read.adapter, read.trace.id());
        check(read.exchange.enabled() == raw);
        if (test.equals("command gate")) {
            try {
                port.open();
                reject(() -> port.send(new byte[]{1,2,3}));
                reject(() -> port.send(new byte[]{(byte)0x8b, 0x56, 1, 0x1e}));
                check(c.writes == 0);
                byte[] enter = {(byte)0xef,0x56,(byte)0x80,0x3b};
                port.send(enter);
                reject(() -> port.send(enter));
                check(c.writes == 1);
            } finally { port.close(); }
            check(c.closes == 1 && c.releases == 1 && c.disabled);
            return;
        }
        File dir = new File(base, Integer.toString(total));
        if (test.equals("bad store")) check(dir.createNewFile());
        else check(dir.mkdir());
        read.run(port, dir, (n, fixture) -> {
            check(!fixture);
            check(read.status == null && !read.exited && !read.released);
            if (dir.isDirectory()) check(dir.list().length == 0);
            if (test.equals("cancel") && n >= 400) read.cancel();
            if (test.equals("cancel before exit") && n == 714) read.cancel();
        });
        check(read.status == null);
        if (test.equals("late cancel")) read.cancel();
        if (test.equals("lost stage")) check(dir.listFiles()[0].delete());
        boolean ok = test.equals("complete") || test.equals("idle") || test.equals("silent entry")
                || test.equals("split entry") || test.equals("busy force ok") || test.startsWith("card ");
        check(read.deliver(!test.equals("late switch")) == ok);
        check(!read.deliver(true));
        check((read.digest != null) == ok);
        check((read.status != null) == ok);
        String trace = read.trace.finish(read,ok);
        if (test.equals("idle")) check(trace.isEmpty());
        else {
            check(trace.contains("DELIVERED") == ok);
            check(trace.contains("EXIT_ACK") == read.exited);
            check(trace.contains("VERIFY_TX") == test.equals("silent entry"));
            check(trace.contains("ENTRY_ACK") == (read.received > 0));
            check(!trace.contains("mock-") && !trace.contains("SHA-256") && !trace.contains("AUTH"));
            if (test.equals("no ack")) check(trace.contains("DEADLINE"));
            if (test.equals("duplicate entry")) check(trace.contains("EXTRA_DATA"));
            if (test.equals("bad entry")) check(trace.contains("CHECKSUM"));
            if (test.equals("silent entry")) check(trace.contains("STATUS_ONLY"));
            if (test.equals("busy")) {
                check(trace.contains("CLAIM_BUSY") && trace.contains("OPEN_FAILED_CLAIM") && !trace.contains("CLAIM_FORCED"));
                check(c.forceClaims == (key ? 0 : 1));
            }
            if (test.equals("busy force ok")) {
                check(!key && c.forceClaims == 1 && trace.contains("CLAIM_BUSY")
                        && trace.contains("CLAIM_FORCED") && trace.contains("CLAIM 1"));
            }
            if (test.equals("open null")) check(trace.contains("OPEN_FAILED_HANDLE"));
            if (test.equals("handle mismatch")) check(trace.contains("OPEN_FAILED_DESCRIPTOR"));
            if (test.equals("configuration mismatch") || test.equals("config read error"))
                check(trace.contains("OPEN_FAILED_CONFIG"));
            if (test.equals("setup error")) check(trace.contains("OPEN_FAILED_SETUP"));
            if (test.equals("missing endpoint") || test.equals("duplicate endpoint"))
                check(trace.contains("OPEN_FAILED_PROFILE"));
            if (test.equals("exit error")) check(read.received == 714 && !trace.contains("SAVE_VERIFIED"));
            if (ok) {
                check(trace.indexOf("CHUNK_VALID 714") < trace.indexOf("EXIT_TX"));
                check(trace.indexOf("EXIT_ACK") < trace.indexOf("RELEASE 1"));
                check(trace.indexOf("CLOSED") < trace.indexOf("SAVE_VERIFIED"));
                check(trace.indexOf("SAVE_VERIFIED") < trace.indexOf("DELIVERED"));
            }
        }
        if (dir.isDirectory()) check(dir.list().length == (ok ? 1 : 0));
        if (ok) {
            check(c.writes == (test.equals("silent entry") ? 21 : 20)
                    && read.exited && read.released && read.error == null);
            byte[] snapshot = Files.readAllBytes(dir.listFiles()[0].toPath());
            check(snapshot.length == 714 && dir.listFiles()[0].getName().endsWith(".bin"));
            if (test.equals("card initial")) check(read.status == Tech2Status.INIT_AUTH);
            else if (test.equals("card pre")) check(read.status == Tech2Status.PRE_AUTH);
            else if (test.equals("card post")) check(read.status == Tech2Status.POST_AUTH);
            else {
                check(read.status == Tech2Status.UNKNOWN_INVALID);
                for (int i=0; i<714; i++) check(snapshot[i] == (byte)(i*37+13));
            }
        }
        switch (test) {
            case "missing": case "ambiguous": case "wrong model": case "path changed":
            case "no permission": case "missing endpoint": case "duplicate endpoint":
                check(m.opens == 0 && c.closes == 0 && c.writes == 0); break;
            case "open null":
                check(m.opens == 1 && c.closes == 0 && c.writes == 0); break;
            case "busy": case "handle mismatch": case "configuration mismatch": case "config read error":
                check(c.writes == 0 && c.closes == 1 && c.releases == 0); break;
            default:
                check(c.closes == 1 && c.releases == 1 && c.disabled);
        }
        switch (test) {
            case "late cancel": case "late switch": check(read.released && read.exited); break;
            case "disable error": case "release error": check(!read.released && read.exited); break;
            case "exit error": check(read.released && !read.exited); break;
            case "bad store": case "lost stage": check(read.exited && read.released && read.error != null); break;
            case "verify failed":
                check(c.writes == 2 && !read.exited && read.released && "Enter download mode".equals(read.error)); break;
            case "no ack": case "bad entry": case "duplicate entry":
                check(c.writes == 1 && !read.exited && "Enter download mode".equals(read.error)); break;
            case "stop verifying": check(read.cancelled() && c.writes == 1 && !read.exited && read.released); break;
            case "cancel before exit": check(read.cancelled() && c.writes == 19 && !read.exited && read.released); break;
            case "corrupt final": check(c.writes == 19 && !read.exited && read.released); break;
            case "unplug": case "short transmit": case "line error": check(c.writes == 1); break;
            case "setup error": check(c.writes == 0); break;
            case "cancel": check(read.cancelled() && c.writes == 11); break;
        }
        // Include denied opens (no records), split replies, status-only packets, short
        // writes, unplug, failed release, STOP and post-release cancellation.
        boolean fixture = !key && test.equals("complete");
        File captureRoot = new File(base, fixture ? "ftdi-complete" : "capture-" + total);
        check(!read.exchange.truncated());
        check(read.exchange.save(captureRoot, read, ok) == raw);
        if (!raw) {
            check(!new File(captureRoot,"exchanges").exists());
        } else {
            verifyFile(captureRoot,read,ok,c.transfers,false);
            String summary = Tech2Exchange.history(captureRoot);
            check(summary.contains(key ? "Keyspan" : "FTDI"));
            check(summary.contains(read.trace.id().substring(0,8)) && !summary.contains(read.trace.id()));
            check(summary.contains(c.transfers.size() + " transfers") && summary.contains(read.received + "/714"));
            check(summary.contains("Read saved") == ok && summary.contains("Exit ACK") == read.exited);
            check(summary.contains("Closed") == read.released && summary.contains("Cancelled") == read.cancelled());
            captured++;
        }
        check((read.status != null) == ok && (read.digest != null) == ok);
    }
    // Independent format reader. Neither a failure message nor stdout includes frame data.
    private static File verifyFile(File root, Tech2Read job, boolean delivered,
            List<UsbDeviceConnection.Transfer> transfers, boolean truncated) throws Exception {
        File file = new File(new File(root, "exchanges"), job.trace.id() + ".osrs");
        check(file.isFile() && file.length() > 32 && file.length() <= 512 * 1024);
        byte[] bytes = Files.readAllBytes(file.toPath());
        int body = bytes.length - 32;
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        hash.update(bytes, 0, body);
        check(MessageDigest.isEqual(hash.digest(), Arrays.copyOfRange(bytes,body,bytes.length)));
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes,0,body))) {
            check(in.readInt() == 0x4f535253 && in.readUnsignedByte() == 1);
            check(in.readUnsignedByte() == (job.adapter == Tech2Cable.KEYSPAN ? 1 : 0));
            long epoch = in.readLong();
            check(Math.abs(System.currentTimeMillis()-epoch) < 300_000);
            check(new UUID(in.readLong(),in.readLong()).toString().equals(job.trace.id()));
            byte[] version = new byte[in.readUnsignedByte()];
            in.readFully(version);
            check(Arrays.equals(version,VERSION.getBytes(StandardCharsets.US_ASCII)));
            int records = 0;
            long previous = 0;
            while (true) {
                int type = in.readUnsignedByte();
                long micros = in.readLong();
                check(micros >= previous);
                previous = micros;
                if (type == 0) break;
                check(records < transfers.size());
                UsbDeviceConnection.Transfer expected = transfers.get(records++);
                check(type == (expected.tx ? 1 : 2));
                check(in.readInt() == expected.result);
                byte[] payload = new byte[in.readUnsignedByte()];
                in.readFully(payload);
                check(Arrays.equals(payload,expected.data));
            }
            check(truncated ? records > 0 && records < transfers.size() : records == transfers.size());
            int flags = (job.cancelled() ? 1 : 0) | (job.exited ? 2 : 0) | (job.released ? 4 : 0)
                    | (delivered ? 8 : 0) | (truncated ? 16 : 0) | (job.error != null ? 32 : 0)
                    | (job.sent ? 64 : 0);
            check(in.readUnsignedByte() == flags && in.readUnsignedShort() == job.received);
            check(in.readInt() == records && in.read() == -1);
        }
        return file;
    }
    private static void boundedExchange(File base) throws Exception {
        File root = new File(base,"exchange-test");
        Tech2Read off = new Tech2Read(Tech2Read.Route.USB, Tech2Cable.FTDI);
        check(!off.exchange.enabled() && !off.exchange.save(root,off,false) && !root.exists());
        off.trace.enable(VERSION, Tech2Cable.FTDI);
        off.exchange.enable(VERSION, Tech2Cable.FTDI,"../invalid");
        off.exchange.enable("PRIVATE", Tech2Cable.FTDI,off.trace.id());
        check(!off.exchange.enabled());
        // Even a valid-looking capture must not persist under another route or attempt.
        for (Tech2Read.Route route : Tech2Read.Route.values()) {
            Tech2Read job = new Tech2Read(route, Tech2Cable.FTDI);
            job.trace.enable(VERSION, Tech2Cable.FTDI);
            String id = route == Tech2Read.Route.USB ? UUID.randomUUID().toString() : job.trace.id();
            job.exchange.enable(VERSION, Tech2Cable.FTDI,id);
            reject(() -> job.exchange.save(root,job,false));
            check(!job.exchange.enabled() && !root.exists());
        }
        File dir = new File(root,"exchanges");
        byte[] packet = new byte[64];
        Arrays.fill(packet,(byte)'Q');
        packet[0] = 1;
        packet[1] = 0x60;
        File[] saved = new File[7];
        for (int i=0; i<saved.length; i++) {
            Tech2Read job = new Tech2Read(Tech2Read.Route.USB, Tech2Cable.FTDI);
            job.trace.enable(VERSION, Tech2Cable.FTDI);
            job.exchange.enable(VERSION, Tech2Cable.FTDI,job.trace.id());
            check(job.exchange.enabled());
            boolean large = i == saved.length - 1;
            int records = large ? 10000 : 1;
            int count = i == 0 ? 0 : packet.length;
            for (int j=0; j<records; j++) job.exchange.rx(packet,count);
            check(job.exchange.truncated() == large);
            check(job.exchange.save(root,job,false));
            check(!job.exchange.enabled() && !job.exchange.save(root,job,false));
            UsbDeviceConnection.Transfer expected = new UsbDeviceConnection.Transfer(false,count,packet,64);
            saved[i] = verifyFile(root,job,false,Collections.nCopies(records,expected),large);
            // Force a deterministic mtime order even on coarse filesystems.
            check(saved[i].setLastModified(1_700_000_000_000L + 10_000L*i));
            check(dir.list().length == Math.min(i+1,5));
            if (large) Tech2Trace.save(root,job,false);
        }
        for (int i=0; i<saved.length; i++) check(saved[i].exists() == (i>=2));
        String timings = Tech2Trace.history(root);
        String summary = Tech2Exchange.history(root);
        check(!timings.isEmpty() && summary.contains(VERSION) && summary.contains("Recording truncated"));
        for (int i=2;i<saved.length;i++) check(summary.contains(saved[i].getName().substring(0,8)));
        for (String line : new String[]{timings, summary}) {
            check(!line.contains("QQQQQQQQQQQQ") && !line.contains("515151515151")
                    && !line.contains("UVFRUVFRUVFR") && !line.contains("mock-"));
        }
        byte[] damaged = Files.readAllBytes(saved[2].toPath());
        damaged[damaged.length-1] ^= 1;
        Files.write(saved[2].toPath(),damaged);
        File partial = new File(dir,UUID.randomUUID() + ".partial");
        check(partial.createNewFile());
        String history = Tech2Exchange.history(root);
        check(!partial.exists() && history.contains("Damaged") && !history.contains(saved[2].getName().substring(0,8)));
        File marker = new File(root,"check-handheld");
        File snapshot = new File(root,"synthetic.bin");
        check(marker.createNewFile() && snapshot.createNewFile() && partial.createNewFile());
        Tech2Exchange.clear(root);
        Tech2Exchange.clear(root);
        check(!dir.exists() || dir.list().length == 0);
        check(marker.exists() && snapshot.exists() && Tech2Trace.history(root).equals(timings));
        Tech2Read blocked = new Tech2Read(Tech2Read.Route.USB, Tech2Cable.FTDI);
        blocked.trace.enable(VERSION, Tech2Cable.FTDI);
        blocked.exchange.enable(VERSION, Tech2Cable.FTDI,blocked.trace.id());
        reject(() -> blocked.exchange.save(snapshot,blocked,false));
        check(!blocked.exchange.enabled() && snapshot.length() == 0 && marker.exists());
        System.out.println("PASS exchange opt-in, bounds, retention, privacy, isolated deletion and storage failure");
    }

    // A failed read and manual cleanup cannot surface an earlier successful result.
    private static void freshAfterFailure(File base) throws Exception {
        Tech2Recovery guard = new Tech2Recovery(new File(base, "reconnect"));
        int saved = 0;
        for (String test : new String[]{"card post", "bad entry", "card pre"}) {
            UsbManager m = new UsbManager();
            UsbDevice d = new UsbDevice(false, 9);
            m.devices.put(d.getDeviceName(), d);
            m.link = new UsbDeviceConnection(d, m, test);
            Tech2Read job = new Tech2Read(Tech2Read.Route.USB, Tech2Cable.FTDI);
            check(guard.arm());
            job.run(new Tech2UsbPort(m,d,job), guard.root, (n, fixture) -> {
                check(!fixture && job.status == null);
                if (test.equals("bad entry")) check(n == 0);
            });
            boolean failed = test.equals("bad entry");
            check(job.deliver(true) != failed && job.released);
            if (failed) {
                check(job.status == null && job.digest == null && !job.exited);
                check(guard.interrupted() && !guard.arm() && m.link.writes == 1);
            } else {
                check(job.exited && job.status == (saved == 0 ? Tech2Status.POST_AUTH : Tech2Status.PRE_AUTH));
                saved++;
            }
            int requests = m.link.writes;
            check(guard.clear() && !guard.interrupted() && m.link.writes == requests);
            check(guard.root.list().length == saved);
        }
    }
    private static void manualConnection(File base, boolean key, String action) throws Exception {
        UsbManager manager = new UsbManager();
        UsbDevice device = new UsbDevice(key, 7);
        UsbDeviceConnection link = new UsbDeviceConnection(device, manager, "complete");
        manager.link = link;
        manager.devices.put(device.getDeviceName(), device);
        boolean approve = action.equals("read");
        boolean expire = action.equals("expire");
        Tech2Read job = new Tech2Read(Tech2Read.Route.USB, key ? Tech2Cable.KEYSPAN : Tech2Cable.FTDI, expire ? 50 : 60000);
        job.connectFirst = true;
        manager.cancel = job::cancel;
        File dir = new File(base, "manual-" + total);
        check(dir.mkdir());
        int[] prompts = {0};
        job.run(new Tech2UsbPort(manager, device, job), dir, (n, fixture) -> {
            if (!job.waitingForRead()) return;
            prompts[0]++;
            check(!fixture && n == 0 && link.writes == 0 && manager.opens == 1);
            if (approve) check(job.allowRead() && !job.allowRead());
            else if (!expire) job.cancel();
        });
        check(prompts[0] == 1 && link.closes == 1 && link.releases == 1 && job.released);
        check(job.idleExpired == expire && !job.waitingForRead() && !job.allowRead());
        check(job.deliver(true) == approve && job.sent == approve && job.exited == approve);
        check((link.writes > 0) == approve && dir.list().length == (approve ? 1 : 0));
        check(!job.exchange.enabled() && !job.trace.enabled());
        total++;
        System.out.println("PASS manual " + (key ? "Keyspan " : "FTDI ") + action);
    }
    private static void boundedTrace(File base) throws Exception {
        File root = new File(base,"timing-test");
        Tech2Read off = new Tech2Read(Tech2Read.Route.USB, Tech2Cable.FTDI);
        Tech2Trace.save(root, off, false);
        check(!root.exists());
        for (int i=0; i<7; i++) {
            Tech2Read job = new Tech2Read(Tech2Read.Route.USB, Tech2Cable.FTDI);
            job.trace.enable(VERSION, Tech2Cable.FTDI);
            job.trace.failure(new IOException("DO_NOT_EXPORT_PRIVATE_STRINGS"),0);
            for (int j=0; j<1500; j++) job.trace.event(Tech2Trace.Event.STATUS_ONLY,j);
            Tech2Trace.save(root,job,false);
        }
        String history = Tech2Trace.history(root);
        check(!history.contains("DO_NOT_EXPORT") && history.contains("dropped events"));
        check(history.split("Attempt ").length == 6 && history.length() <= 5 * 16384);
        check(new File(root,"timings").list().length == 5);
        check(Tech2Status.INIT_AUTH.label().equals("INIT-AUTH"));
        check(Tech2Status.PRE_AUTH.label().equals("PRE-AUTH"));
        check(Tech2Status.POST_AUTH.label().equals("POST-AUTH"));
        check(Tech2Status.UNKNOWN_INVALID.label().equals("Unknown"));
        System.out.println("PASS trace opt-in, bounded retention, redaction and state labels");
    }
    public static void main(String[] args) throws Exception {
        for (boolean key : new boolean[]{false,true}) {
            for (String action : new String[]{"read", "disconnect", "expire"})
                manualConnection(new File(args[0]), key, action);
            for (String test : new String[]{"missing","ambiguous","wrong model","path changed",
                    "no permission","missing endpoint","duplicate endpoint","open null","handle mismatch",
                    "configuration mismatch","config read error","busy","busy force ok","setup error","command gate","unplug",
                    "short transmit","line error","exit error","disable error","release error",
                    "cancel","late cancel","late switch","idle","complete","bad store","lost stage",
                    "bad entry","duplicate entry","corrupt final","card initial","card pre","card post",
                    "split entry","cancel before exit","stop verifying","verify failed","no ack","silent entry"}) {
                if (key && (test.equals("verify failed") || test.equals("no ack") || test.equals("silent entry")
                        || test.equals("stop verifying") || test.equals("busy force ok"))) continue;
                String name = (key ? "Keyspan " : "FTDI ") + test;
                try { scenario(new File(args[0]), key, test); }
                catch (Throwable e) { throw new AssertionError(name, e); }
                System.out.println("PASS " + name);
                total++;
            }
        }
        boundedTrace(new File(args[0]));
        boundedExchange(new File(args[0]));
        System.out.println("PASS " + captured + " opt-in exchange files matched fake USB transfers and outcomes");
        freshAfterFailure(new File(args[0]));
        total++;
        System.out.println("PASS FTDI failed entry, manual cleanup and fresh result");
        System.out.println(total + " mocked USB host scenarios passed. No hardware used.");
    }
}
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('repository', type=Path)
    parser.add_argument('host', type=Path, help='Directory containing the host test JNI dylib')
    parser.add_argument('--synthetic-dir', type=Path,
                        help='Save one passing synthetic FTDI fixture to an empty private directory')
    args = parser.parse_args()
    src = args.repository.resolve()/'android/tech2-dev/com/opensaab/usb'
    java = Path('/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin')
    with tempfile.TemporaryDirectory() as work:
        temp = Path(work)
        stubs = []
        for name, code in STUBS.items():
            path = temp/(name+'.java')
            path.write_text('package android.hardware.usb;\n' + code)
            stubs.append(path)
        test = temp/'DirectUsbTest.java'
        test.write_text(TEST)
        inputs = [src/('Tech2'+name+'.java') for name in ('UsbPort','Cable','Simulation','MacPort','Read','Port','Native','Status','Recovery','Trace','Exchange')]
        inputs.append(Path(__file__).resolve().parents[1]/'tech2-read-host/Tech2StatusTest.java')
        inputs.append(Path(__file__).with_name('Ch340UsbTest.java'))
        for p in [*inputs, args.host/'libopensaab_tech2_serial.dylib']:
            print(hashlib.sha256(p.read_bytes()).hexdigest(), p.name, flush=True)
        subprocess.run([java/'javac','--release','11','-Xlint:all','-Werror','-d',temp,*inputs,*stubs,test],
                       timeout=30,check=True)
        subprocess.run([java/'java','-cp',temp,'com.opensaab.usb.Tech2StatusTest'],timeout=10,check=True)
        subprocess.run([java/'java','--enable-native-access=ALL-UNNAMED','-Djava.library.path='+str(args.host.resolve()),
                        '-cp',temp,'com.opensaab.usb.DirectUsbTest',temp],timeout=45,check=True)
        subprocess.run([java/'java','--enable-native-access=ALL-UNNAMED','-Djava.library.path='+str(args.host.resolve()),
                        '-cp',temp,'com.opensaab.usb.Ch340UsbTest',temp],timeout=30,check=True)
        if args.synthetic_dir:
            dest = args.synthetic_dir
            if (dest.is_symlink() or not dest.is_dir() or dest.stat().st_uid != os.getuid()
                    or dest.stat().st_mode & 0o077 or any(dest.iterdir())):
                parser.error('--synthetic-dir must be an empty, user-owned private directory')
            fixture, = (temp/'ftdi-complete'/'exchanges').glob('*.osrs')
            fd = os.open(dest/fixture.name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, 'wb') as output:
                output.write(fixture.read_bytes())
            print("Saved one fully synthetic FTDI exchange for offline replay.")


if __name__ == '__main__':
    main()
