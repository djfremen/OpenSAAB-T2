// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Fixed local endpoint. On a device localhost requires an explicitly arranged adb reverse. */
final class Tech2MacPort implements Tech2Port {
    private static final int PORT = 18768;
    private static final String HEX = "0123456789ABCDEF";
    private final boolean emulator;
    private final String adapter;
    private final Socket socket = new Socket();
    private BufferedInputStream input;
    private boolean needsClose, fixture;

    Tech2MacPort(boolean emulator, Tech2Cable cable) {
        this.emulator = emulator;
        if (cable == Tech2Cable.CH340) throw new IllegalArgumentException("CH340 requires direct USB");
        this.adapter = cable.name();
    }

    public boolean fixture() { return fixture; }

    public void open() throws IOException {
        socket.connect(new InetSocketAddress(emulator ? "10.0.2.2" : "127.0.0.1", PORT), 1500);
        socket.setTcpNoDelay(true);
        input = new BufferedInputStream(socket.getInputStream(), 256);
        needsClose = true;
        String response = exchange("TECH2/1 OPEN " + adapter, 3500);
        fixture = response.equals("OK FIXTURE " + adapter);
        if (!fixture && !response.equals("OK OPEN " + adapter)) {
            // A rejected open does not grant a session. A malformed response is ambiguous.
            if (response.startsWith("ERR ") && !response.equals("ERR RELEASE")) needsClose = false;
            throw new IOException("Mac bridge refused the selected adapter");
        }
    }

    private String exchange(String request, int timeout) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        socket.getOutputStream().write((request + "\n").getBytes(StandardCharsets.US_ASCII));
        StringBuilder line = new StringBuilder();
        while (line.length() < 160) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException();
            socket.setSoTimeout((int)TimeUnit.NANOSECONDS.toMillis(remaining) + 1);
            int c = input.read();
            if (c == '\n') return line.toString();
            if (c < 32 || c > 126) throw new IOException("Invalid or disconnected Mac bridge");
            line.append((char)c);
        }
        throw new IOException("Oversized bridge reply");
    }

    public void send(byte[] command) throws IOException {
        StringBuilder line = new StringBuilder("TX ");
        for (byte b : command) line.append(HEX.charAt((b & 255) >> 4)).append(HEX.charAt(b & 15));
        if (!"OK TX".equals(exchange(line.toString(), 1500))) throw new IOException("Send rejected");
    }

    public byte[] receive() throws IOException {
        String response = exchange("RX", 1500);
        if (response.equals("IDLE")) return new byte[0];
        if (!response.startsWith("DATA ") || response.length() < 7 || response.length() > 133
                || (response.length() & 1) == 0) throw new IOException("Malformed bridge data");
        byte[] bytes = new byte[(response.length()-5)/2];
        for (int i = 0; i < bytes.length; i++) {
            int hi = HEX.indexOf(response.charAt(5 + i*2));
            int lo = HEX.indexOf(response.charAt(6 + i*2));
            if (hi < 0 || lo < 0) throw new IOException("Invalid serial hex");
            bytes[i] = (byte)(hi*16+lo);
        }
        return bytes;
    }

    public void close() throws IOException {
        try {
            if (needsClose && !"OK CLOSED".equals(exchange("CLOSE", 2000)))
                throw new IOException("Mac release unconfirmed");
        } finally {
            needsClose = false;
            socket.close();
        }
    }
}
