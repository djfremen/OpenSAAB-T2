// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Direct USB, opt-in. Only fixed event names, counters and timings enter the trace. */
final class Tech2Trace {
    /** Live display only. This observer cannot enable saved timing or exchange history. */
    interface Monitor { void onEvent(Event event, int count, long utcMs, long nanos); }
    Monitor monitor;
    enum Event {
        CH340_REVISION, CH340_INITIAL_LINE, CH340_FLOW_OFF, CH340_RX_LENGTH,
        START, OPEN, USB_OPENED, DESCRIPTOR_OK, CONFIG_ACTIVE,
        CLAIM_BUSY, CLAIM_FORCED, CLAIM, CONFIGURED, ENTER_TX, VERIFY_TX, ENTRY_ACK, FIRST_RX,
        CHUNK_TX, CHUNK_VALID, EXIT_TX, EXIT_ACK, CLOSE, RELEASE, CLOSED,
        STATUS_ONLY, USB_EMPTY_OR_ERROR, LINE_ERROR, SHORT_TX, DEVICE_CHANGED,
        OPEN_FAILED_PROFILE, OPEN_FAILED_HANDLE, OPEN_FAILED_DESCRIPTOR,
        OPEN_FAILED_CONFIG, OPEN_FAILED_CLAIM, OPEN_FAILED_SETUP,
        SAVE_VERIFIED, SAVE_FAILED, CANCELLED, DISCARDED, DELIVERED,
        DEADLINE, CHECKSUM, HEADER, MARKER, BAD_ACK, EXTRA_DATA, FAILED, VERIFY_EXPIRED
    }
    private static final int LIMIT = 16384, KEEP = 5;
    private StringBuilder lines;
    private long start;
    private String id;
    private int packets, status, empty, uart, partial, dropped;

    void enable(String version, Tech2Cable adapter) {
        if (version == null || !version.matches("0\\.3\\.0-dev\\.(?:serial\\.(?:[1-9]|10)|(?:slim|writeback|ch340)\\.[1-9][0-9]?)|0\\.[3-9]\\.\\d+(?:-beta\\.[1-9][0-9]?)?")) return;
        id = UUID.randomUUID().toString();
        start = System.nanoTime();
        lines = new StringBuilder("Attempt ").append(id).append('\n').append(Instant.now())
                .append(" · ").append(version).append(" · Direct USB · ")
                .append(adapter.shortName).append('\n');
        event(Event.START, 0);
    }

    boolean enabled() { return lines != null; }
    String id() { return id; }

    void event(Event event, int count) {
        if (monitor != null) monitor.onEvent(event, count, System.currentTimeMillis(), System.nanoTime());
        if (lines == null) return;
        if (lines.length() > LIMIT - 512) { dropped++; return; }
        lines.append('+').append(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                .append(" ms  ").append(event.name()).append(' ').append(count).append('\n');
    }

    void receive(int usbLength, int serialLength) {
        if (lines == null && monitor == null) return;
        if (usbLength <= 0) {
            if (++empty == 1) event(Event.USB_EMPTY_OR_ERROR, 1);
        } else if (serialLength == 0) {
            if (++status == 1) event(Event.STATUS_ONLY, 1);
        } else {
            if (packets++ == 0) event(Event.FIRST_RX, serialLength);
            uart += serialLength;
            partial += serialLength;
        }
    }

    void validated(Event event, int count) {
        if (lines == null && monitor == null) return;
        event(event, count);
        partial = 0;
    }

    void failure(Throwable failure, int validated) {
        if (lines == null && monitor == null) return;
        // Map only known fixed JNI and transport errors. Never persist arbitrary exception text.
        Event event;
        int detail = validated;
        String reason = failure.getMessage();
        switch (reason == null ? "" : reason) {
            case "ReplyTimeout": case "TotalTimeout": event = Event.DEADLINE; break;
            case "BadChecksum": event = Event.CHECKSUM; break;
            case "BadMarker": event = Event.MARKER; break;
            case "BadHeader": event = Event.HEADER; break;
            case "BadAck": event = Event.BAD_ACK; break;
            case "UnexpectedData": event = Event.EXTRA_DATA; break;
            case "FTDI line status error": case "Keyspan line status error": event = Event.LINE_ERROR; break;
            case "Short USB transfer": event = Event.SHORT_TX; break;
            case "USB selection changed": case "No matching cable":
            case "Connect just one matching cable": case "USB permission required":
            case "USB host unavailable":
                event = Event.DEVICE_CHANGED; break;
            case "Missing USB configuration": case "Ambiguous USB configuration":
            case "Unexpected USB interface": case "Missing USB endpoint":
            case "Unexpected USB endpoint": case "Unexpected USB receive packet size":
            case "Unexpected CH340 bulk packet size": case "Unexpected CH340 interface":
            case "Unexpected CH340 status endpoint":
                event = Event.OPEN_FAILED_PROFILE; detail = 0; break;
            case "USB open failed":
                event = Event.OPEN_FAILED_HANDLE; detail = 0; break;
            case "Opened USB device does not match":
                event = Event.OPEN_FAILED_DESCRIPTOR; detail = 0; break;
            case "Cannot read USB configuration": case "USB configuration change unconfirmed":
                event = Event.OPEN_FAILED_CONFIG; detail = 0; break;
            case "USB interface busy":
                event = Event.OPEN_FAILED_CLAIM; detail = 0; break;
            case "Keyspan control transfer failed": case "Keyspan status error":
            case "CH340 control transfer failed": case "Invalid CH340 setup":
            case "Invalid CH340 control length": case "CH340 setup too long":
            case "FTDI control transfer failed":
                event = Event.OPEN_FAILED_SETUP; detail = 0; break;
            default:
                if (reason != null && reason.startsWith("FTDI setup step ")) {
                    int step = 0;
                    try { step = Integer.parseInt(reason.substring("FTDI setup step ".length())); }
                    catch (NumberFormatException ignored) {}
                    event = Event.OPEN_FAILED_SETUP;
                    detail = step >= 1 && step <= 16 ? step : 0;
                } else {
                    event = Event.FAILED;
                }
        }
        event(event, detail);
    }

    String finish(Tech2Read job, boolean delivered) {
        if (lines == null) return "";
        event(delivered ? Event.DELIVERED : job.cancelled() ? Event.CANCELLED : Event.DISCARDED, job.received);
        return lines.append("Validated ").append(job.received).append("/714 · exit ACK ").append(job.exited)
                .append(" · closed ").append(job.released).append('\n')
                .append("UART packets ").append(packets).append(" · bytes ").append(uart)
                .append(" · unvalidated bytes ").append(partial).append('\n')
                .append("Status only ").append(status).append(" · empty/error ").append(empty)
                .append(" · dropped events ").append(dropped).append('\n').toString();
    }

    private static File[] files(File dir) throws IOException {
        File[] files = dir.listFiles(f -> f.isFile() && f.getName().matches("[0-9a-f-]{36}\\.txt"));
        if (files == null) throw new IOException();
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return files;
    }

    // All file operations run off the UI and USB workers, after release and delivery.
    static synchronized void save(File root, Tech2Read job, boolean delivered) throws IOException {
        Tech2Trace trace = job.trace;
        if (!trace.enabled()) return;
        String text = trace.finish(job, delivered);
        File dir = new File(root, "timings");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
        File[] old = files(dir);
        for (int i = KEEP - 1; i < old.length; i++) if (!old[i].delete()) throw new IOException();
        try (FileOutputStream out = new FileOutputStream(new File(dir, trace.id + ".txt"))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static synchronized String history(File root) throws IOException {
        File dir = new File(root, "timings");
        if (!dir.isDirectory()) return "";
        File[] recent = files(dir);
        StringBuilder view = new StringBuilder();
        for (int i = 0; i < Math.min(KEEP, recent.length); i++) {
            long length = recent[i].length();
            if (length <= 0 || length > LIMIT) continue;
            byte[] text = new byte[(int)length];
            try (DataInputStream in = new DataInputStream(new FileInputStream(recent[i]))) {
                in.readFully(text);
            }
            view.append(new String(text, StandardCharsets.UTF_8)).append('\n');
        }
        return view.toString();
    }
}
