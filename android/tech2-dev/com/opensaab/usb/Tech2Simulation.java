// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** An isolated in-memory fixture. No port, socket or persistent storage. */
final class Tech2Simulation implements Tech2Port {
    static final class Image {
        private static final int SIZE = 714;
        private byte[] bytes;
        static final class WrongSize extends IOException {
            private static final long serialVersionUID = 1L;
            WrongSize() { super("Expected a 714-byte simulation image"); }
        }

        private Image(byte[] bytes) { this.bytes = bytes; }

        static Image initial() { return new Image(initialBytes()); }

        private static byte[] initialBytes() {
            byte[] bytes = new byte[SIZE];
            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte)(37 * i + 13);
            return bytes;
        }

        /** Read one complete image. The caller owns and closes the stream. */
        static Image load(InputStream in) throws IOException {
            if (in == null) throw new IOException("Could not open simulation image");
            byte[] buffer = new byte[SIZE];
            try {
                int used = 0;
                while (used < SIZE) {
                    int n = in.read(buffer, used, SIZE - used);
                    if (n <= 0) throw new WrongSize();
                    used += n;
                }
                if (in.read() != -1) throw new WrongSize();
                return new Image(buffer.clone());
            } finally {
                Arrays.fill(buffer, (byte)0);
            }
        }

        private synchronized byte[] snapshot() {
            if (bytes == null) throw new IllegalStateException("Simulation image cleared");
            return bytes.clone();
        }

        synchronized void clear() {
            if (bytes != null) Arrays.fill(bytes, (byte)0);
            bytes = null;
        }
    }

    private final Tech2Cable adapter;
    private byte[] source;
    private int cursor;
    private byte[] response;

    Tech2Simulation(Tech2Cable adapter) {
        this.adapter = adapter;
        source = Image.initialBytes();
    }

    Tech2Simulation(Tech2Cable adapter, Image image) {
        this.adapter = adapter;
        source = image.snapshot();
    }

    public boolean fixture() { return true; }
    public void open() {}
    public void close() {
        if (source != null) Arrays.fill(source, (byte)0);
        source = null;
        discardResponse();
    }

    private void discardResponse() {
        if (response != null) Arrays.fill(response, (byte)0);
        response = null;
    }

    public void send(byte[] command) throws IOException {
        if (source == null) throw new IOException("Simulation closed");
        if (response != null) throw new IOException("Pending simulation reply");
        int op = command[0] & 255;
        int prefix = adapter == Tech2Cable.CH340 ? 0 : adapter == Tech2Cable.KEYSPAN ? 1 : 2;
        int count = op == 0x81 ? command[6] & 255 : 1;
        byte[] packet = new byte[prefix + count + 3];
        if (adapter == Tech2Cable.FTDI) { packet[0] = 1; packet[1] = 0x60; }
        packet[prefix] = command[0];
        packet[prefix+1] = (byte)(0x55 + count);
        if (op == 0x81) {
            if (count > source.length - cursor) throw new IOException("Simulation image exhausted");
            System.arraycopy(source, cursor, packet, prefix+2, count);
            cursor += count;
        } else if (op == 0xef) packet[prefix+2] = 1;
        else if (op != 0x8b) throw new IOException("Unsupported simulation command");
        for (int i = prefix; i < packet.length-1; i++) packet[packet.length-1] -= packet[i];
        response = packet;
    }

    public byte[] receive() throws IOException {
        if (response == null) throw new IOException("No pending reply");
        byte[] pending = response;
        try {
            Thread.sleep(85);
            if (adapter == Tech2Cable.CH340 && response.length > 32) {
                byte[] chunk = Tech2Native.step(adapter.decodeOp, Arrays.copyOf(response, 32), 0);
                byte[] tail = Arrays.copyOfRange(response, 32, response.length);
                discardResponse();
                response = tail;
                return chunk;
            }
            return Tech2Native.step(adapter.decodeOp, response, 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted");
        } finally {
            if (response == pending) discardResponse();
        }
    }
}
