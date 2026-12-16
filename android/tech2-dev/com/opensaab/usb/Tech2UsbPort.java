// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.hardware.usb.UsbConfiguration;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** One explicit direct USB attempt (read-only or bounded write mode). Worker always closes port. */
final class Tech2UsbPort implements Tech2Port {
    private static final byte[] EMPTY = new byte[0];
    private static final int TRANSFER_MS = 500;
    private static final int READ_RX_MS = 120;
    private static final int WRITE_RX_MS = 60;
    private static final int PACKET = 64;
    private static final byte[] ENTER = {(byte)0xef, 0x56, (byte)0x80, 0x3b};
    private static final byte[] EXIT = {(byte)0x8b, 0x56, 0x01, 0x1e};
    private static final byte[] ERASE = {(byte)0x87, 0x58, 0x00, 0x0f, 0x07, 0x0b};
    private static final byte[] POLL = {(byte)0x88, 0x56, 0x00, 0x22};
    private static final long VERIFY_AFTER_NS = 2_000_000_000L;
    private static final long VERIFY_BEFORE_NS = 4_000_000_000L;
    private final UsbManager manager;
    private final UsbDevice selected;
    private final boolean keyspan;
    private final boolean writeMode;
    private final BooleanSupplier cancelled;
    private final Tech2Trace trace;
    private final Tech2Exchange exchange;
    private UsbDeviceConnection link;
    private UsbInterface intf;
    private UsbEndpoint tx, rx, control, status;
    private boolean attempted, claimed, configuring, ready;
    private int sent;
    private boolean silentEntry, statusOnly;
    private long entrySentNs;

    Tech2UsbPort(UsbManager manager, UsbDevice device, boolean keyspan, Tech2Read job) {
        this(manager, device, keyspan, false, job::cancelled, job.trace, job.exchange);
    }

    static Tech2UsbPort forWrite(UsbManager manager, UsbDevice device, boolean keyspan,
            BooleanSupplier cancelled, Tech2Trace trace, Tech2Exchange exchange) {
        return new Tech2UsbPort(manager, device, keyspan, true, cancelled, trace, exchange);
    }

    private Tech2UsbPort(UsbManager manager, UsbDevice device, boolean keyspan, boolean writeMode,
            BooleanSupplier cancelled, Tech2Trace trace, Tech2Exchange exchange) {
        this.manager = manager;
        this.selected = device;
        this.keyspan = keyspan;
        this.writeMode = writeMode;
        this.cancelled = cancelled == null ? () -> false : cancelled;
        this.trace = trace;
        this.exchange = exchange;
    }

    static boolean sameDevice(UsbDevice a, UsbDevice b) {
        if (a == null || b == null) return false;
        if (!a.getDeviceName().equals(b.getDeviceName())
                || a.getDeviceId() != b.getDeviceId()
                || a.getVendorId() != b.getVendorId()
                || a.getProductId() != b.getProductId()) {
            return false;
        }
        String sa = safeSerial(a);
        String sb = safeSerial(b);
        return sa == null || sb == null || sa.equals(sb);
    }

    private static String safeSerial(UsbDevice d) {
        try { return d.getSerialNumber(); } catch (SecurityException ignored) { return null; }
    }

    private static void require(boolean ok, String message) throws IOException {
        if (!ok) throw new IOException(message);
    }

    /** Descriptor inventory only. The activity owns permission and explicit consent. */
    static UsbDevice select(UsbManager manager, boolean keyspan) throws IOException {
        require(manager != null, "USB host unavailable");
        UsbDevice found = null;
        int vendor = keyspan ? 0x06cd : 0x0403;
        int product = keyspan ? 0x0121 : 0x6001;
        for (UsbDevice device : manager.getDeviceList().values()) {
            if (device.getVendorId() != vendor || device.getProductId() != product) continue;
            require(found == null, "Connect just one matching cable");
            found = device;
        }
        require(found != null, "No matching cable");
        return found;
    }

    private UsbDevice current() throws IOException {
        UsbDevice attached = select(manager, keyspan);
        require(selected != null && selected.getDeviceName().equals(attached.getDeviceName())
                && selected.getDeviceId() == attached.getDeviceId()
                && selected.getVendorId() == attached.getVendorId()
                && selected.getProductId() == attached.getProductId(), "USB selection changed");
        require(manager.hasPermission(attached), "USB permission required");
        return attached;
    }

    private UsbEndpoint bulk(int address) throws IOException {
        UsbEndpoint found = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getAddress() != address) continue;
            require(found == null && ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK,
                    "Unexpected USB endpoint");
            found = ep;
        }
        require(found != null, "Missing USB endpoint");
        return found;
    }

    private UsbConfiguration inspect(UsbDevice device) throws IOException {
        UsbConfiguration cfg = null;
        for (int i = 0; i < device.getConfigurationCount(); i++) {
            UsbConfiguration candidate = device.getConfiguration(i);
            if (candidate.getId() == (keyspan ? 2 : 1)) {
                require(cfg == null, "Ambiguous USB configuration");
                cfg = candidate;
            }
        }
        require(cfg != null && cfg.getInterfaceCount() == 1, "Missing USB configuration");
        intf = cfg.getInterface(0);
        require(intf.getId() == 0 && intf.getAlternateSetting() == 0, "Unexpected USB interface");
        rx = bulk(0x81);
        tx = bulk(keyspan ? 0x01 : 0x02);
        require(rx.getMaxPacketSize() == PACKET, "Unexpected USB receive packet size");
        if (keyspan) {
            control = bulk(0x02);
            status = bulk(0x82);
        }
        return cfg;
    }

    private int activeConfiguration() throws IOException {
        byte[] id = new byte[1];
        require(link.controlTransfer(0x80, 8, 0, 0, id, 1, TRANSFER_MS) == 1,
                "Cannot read USB configuration");
        return id[0] & 255;
    }

    private static int word(byte[] bytes, int offset) {
        return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
    }

    @Override public void open() throws IOException {
        require(!attempted, "USB attempt already used");
        attempted = true;
        UsbDevice device = current();
        UsbConfiguration cfg = inspect(device);
        link = manager.openDevice(device);
        require(link != null, "USB open failed");
        // Bind the opened handle to the selected profile before any vendor-specific request.
        byte[] raw = link.getRawDescriptors();
        require(raw != null && raw.length >= 18 && raw[0] == 18 && raw[1] == 1
                && word(raw, 8) == device.getVendorId() && word(raw, 10) == device.getProductId(),
                "Opened USB device does not match");
        current();
        if (activeConfiguration() != cfg.getId()) {
            require(link.setConfiguration(cfg) && activeConfiguration() == cfg.getId(),
                    "USB configuration change unconfirmed");
        }
        claimed = link.claimInterface(intf, false);
        require(claimed, "USB interface busy");
        if (trace != null) trace.event(Tech2Trace.Event.CLAIM, 1);
        current();
        configuring = true;
        if (keyspan) {
            keyspanControl(true);
            // The optional status notification is separate from UART data on 0x81.
            byte[] notice = new byte[PACKET];
            int n = link.bulkTransfer(status, notice, notice.length, 400);
            if (n > 0) {
                require(n >= 14 && (notice[6] | notice[7] | notice[8] | notice[9]) == 0,
                        "Keyspan status error");
            }
        } else {
            ftdi(0, 0, 1);       // Reset
            ftdi(3, 0x809c, 0);  // 19200 baud
            ftdi(4, 8, 1);       // 8N1
            ftdi(2, 0, 1);       // No flow control
            ftdi(9, 2, 1);       // 2 ms latency
            ftdi(1, 0x303, 1);   // Assert DTR and RTS
            ftdi(0, 1, 1);       // Purge RX
            ftdi(0, 2, 1);       // Purge TX
        }
        current();
        ready = true;
    }

    private void keyspanControl(boolean open) throws IOException {
        byte[] bytes = Tech2Native.step(open ? 4 : 5, EMPTY, 0);
        require(bytes != null && bytes.length == 34
                && link.bulkTransfer(control, bytes, bytes.length, TRANSFER_MS) == bytes.length,
                "Keyspan control transfer failed");
    }

    private void ftdi(int code, int value, int index) throws IOException {
        require(link.controlTransfer(0x40, code, value, index, null, 0, TRANSFER_MS) == 0,
                "FTDI control transfer failed");
    }

    private static boolean validChecksum(byte[] data) {
        int sum = 0;
        for (byte b : data) sum += b;
        return (sum & 255) == 0;
    }

    private static boolean allowedWriteCommand(byte[] data) {
        if (data == null || data.length < 4 || !validChecksum(data)) return false;
        if (Arrays.equals(data, ENTER) || Arrays.equals(data, EXIT)
                || Arrays.equals(data, ERASE) || Arrays.equals(data, POLL)) {
            return true;
        }
        int op = data[0] & 255;
        int marker = data[1] & 255;
        if (marker != ((0x55 + (data.length - 3)) & 255)) return false;
        if (op == 0x81 && data.length == 8) {
            if (data[2] != 0x0f) return false;
            int addr = ((data[3] & 255) << 16) | ((data[4] & 255) << 8) | (data[5] & 255);
            int len = data[6] & 255;
            return len > 0 && len <= 40 && addr >= 0x2e0000 && addr + len <= 0x300000;
        }
        if (op == 0x89 && data.length == 10) {
            if (data[2] != 0x0f) return false;
            int start = ((data[3] & 255) << 16) | ((data[4] & 255) << 8) | (data[5] & 255);
            int end = ((data[6] & 255) << 16) | ((data[7] & 255) << 8) | (data[8] & 255);
            return start >= 0x2e0000 && end >= start && end <= 0x300000;
        }
        if (op == 0x84 && data.length >= 9 && data.length <= 47) {
            if (data[2] != 0x0f) return false;
            int addr = ((data[3] & 255) << 16) | ((data[4] & 255) << 8) | (data[5] & 255);
            int payloadLen = data.length - 7;
            return (payloadLen & 1) == 0 && (addr & 1) == 0 && payloadLen <= 40
                    && addr >= 0x2e0000 && addr + payloadLen <= 0x2e02ca;
        }
        return false;
    }

    // Logical requests only. An FTDI verification cannot be requested through send().
    private boolean allowed(byte[] data) {
        if (writeMode) return allowedWriteCommand(data);
        if (data == null) return false;
        if (sent == 0) return Arrays.equals(data, ENTER);
        if (sent == 19) return Arrays.equals(data, EXIT);
        if (sent > 19 || data.length != 8) return false;
        int offset = (sent - 1) * 40;
        return validChecksum(data) && (data[0] & 255) == 0x81 && data[1] == 0x5a
                && data[2] == 0x0f && data[3] == 0x2e && data[4] == (byte)(offset >>> 8)
                && data[5] == (byte)offset && data[6] == Math.min(40, 714 - offset);
    }

    @Override public void send(byte[] data) throws IOException {
        require(ready && allowed(data), "Unexpected serial request");
        transmit(data, false);
        sent++;
        if (sent == 1 && !keyspan && Arrays.equals(data, ENTER)) {
            entrySentNs = System.nanoTime();
            silentEntry = true;
        } else {
            silentEntry = false;
        }
    }

    private void transmit(byte[] data, boolean verify) throws IOException {
        current();
        if (cancelled.getAsBoolean() && !(writeMode && Arrays.equals(data, EXIT))) {
            throw new InterruptedIOException();
        }
        if (verify && System.nanoTime() - entrySentNs >= VERIFY_BEFORE_NS) {
            if (trace != null) trace.event(Tech2Trace.Event.VERIFY_EXPIRED, 0);
            return;
        }
        int written = -1;
        try { written = link.bulkTransfer(tx, data, data.length, TRANSFER_MS); }
        finally { if (exchange != null) exchange.tx(data, written); }
        require(written == data.length, "Short USB transfer");
        if (trace != null) {
            if (verify) trace.event(Tech2Trace.Event.VERIFY_TX, 2);
            else if (Arrays.equals(data, ENTER)) trace.event(Tech2Trace.Event.ENTER_TX, 1);
            else if (Arrays.equals(data, EXIT)) trace.event(Tech2Trace.Event.EXIT_TX, 714);
            else if (!writeMode) trace.event(Tech2Trace.Event.CHUNK_TX, (sent - 1) * 40);
        }
    }

    // NoMoreGlobal's second entry frame, only when no UART byte has arrived during initial ENTER.
    // Disabled completely in write mode once ENTER has been followed by any other command.
    @Override public void onIdle() throws IOException {
        if (!ready || !silentEntry || !statusOnly || sent != 1
                || System.nanoTime() - entrySentNs < VERIFY_AFTER_NS) return;
        silentEntry = false;
        transmit(ENTER.clone(), true);
    }

    @Override public byte[] receive() throws IOException {
        require(ready && sent > 0, "No pending USB read");
        byte[] packet = new byte[PACKET];
        int n = -1;
        try { n = link.bulkTransfer(rx, packet, PACKET, writeMode ? WRITE_RX_MS : READ_RX_MS); }
        finally { if (exchange != null) exchange.rx(packet, n); }
        current();
        // A negative result may also mean USB failure. Only a decoded FTDI
        // status-only packet can trigger verification, never a timeout/error.
        statusOnly = false;
        if (n <= 0) {
            if (trace != null) trace.receive(n, 0);
            return EMPTY;
        }
        require(n <= PACKET, "Oversized USB packet");
        byte[] bytes = Tech2Native.step(keyspan ? 6 : 7, Arrays.copyOf(packet, n), 0);
        require(bytes != null, "USB decoding failed");
        if (trace != null) trace.receive(n, bytes.length);
        statusOnly = !keyspan && n == 2 && bytes.length == 0;
        if (bytes.length != 0) silentEntry = false;
        return bytes;
    }

    @Override public void close() throws IOException {
        ready = false;
        silentEntry = false;
        if (link == null) return;
        UsbDeviceConnection connection = link;
        try {
            if (configuring) {
                if (keyspan) keyspanControl(false);
                else ftdi(1, 0x300, 1); // Deassert DTR and RTS
            }
        } finally {
            link = null;
            try {
                if (claimed) {
                    boolean freed = connection.releaseInterface(intf);
                    if (trace != null) trace.event(Tech2Trace.Event.RELEASE, freed ? 1 : 0);
                    require(freed, "USB release unconfirmed");
                }
            } finally {
                connection.close();
            }
        }
    }
}
