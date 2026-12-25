// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Sheet-local, UI-thread log. The only accepted inputs are typed events and timings. */
final class Tech2Console {
    private static final int LIMIT = 240;
    private static final DateTimeFormatter UTC =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT).withZone(ZoneOffset.UTC);

    enum Note {
        USB("INFO [Route] Direct USB selected"),
        KEYSPAN("INFO [Adapter] Keyspan USA-19HS selected"),
        FTDI("INFO [Adapter] FTDI FT232R selected"),
        CH340("INFO [Adapter] CH340 selected · Read only"),
        SIM("INFO [Route] Simulation selected · offline"),
        MAC("INFO [Route] Mac bridge selected"),
        DISCOVER("INFO [USB] Checking adapter and permission"),
        PERMISSION("INFO [USB] Permission requested · choose an action after approval"),
        CONNECT("INFO [Link] Opening for a manual read"),
        ONLINE("INFO [Link] Connected · waiting for Read or Disconnect"),
        DISCONNECT("INFO [Link] Disconnected without a read"),
        IDLE("WARN [Link] Idle limit reached · closing without a read"),
        UNAVAILABLE("WARN [USB] Check the cable selection and permission"),
        READY("INFO [USB] Cable and permission ready · port closed"),
        CONFIRM("INFO [Read] Awaiting confirmation"),
        DECLINED("INFO [Read] Confirmation cancelled"),
        START("INFO [Read] Starting read"),
        STOP("INFO [Read] Stop requested · waiting for cleanup"),
        DETACH("WARN [USB] Adapter detached"),
        REVIEW("WARN [Cleanup] Check the handheld and cable before retrying"),
        CHECKED("INFO [Cleanup] Previous connection reviewed"),
        INCOMPLETE("ERROR [Read] Incomplete · no current result"),
        STOPPED("WARN [Read] Stopped · no current result"),
        SAVED("INFO [Read] Saved privately · vehicle authorization unknown"),
        SIM_DONE("INFO [Sim] Read complete · no saved card"),
        NO_EXIT("WARN [Cleanup] Exit unconfirmed"),
        ACK("INFO [Cleanup] Exit acknowledged"),
        NOT_SENT("INFO [Read] No request sent"),
        RELEASED("INFO [Cleanup] Transport closed"),
        NO_RELEASE("WARN [Cleanup] Release unconfirmed"),
        PICK("INFO [Sim] Choosing a local binary"),
        LOADED("INFO [Sim] Loaded 714 bytes in memory"),
        INVALID_SIZE("ERROR [Sim] Expected exactly 714 bytes"),
        IMPORT_FAILED("ERROR [Sim] Could not load the binary"),
        PICK_CANCEL("INFO [Sim] File selection cancelled"),
        INIT("INFO [Sim] Clean initial image restored"),
        RESET("INFO [Read] Current result cleared"),
        CAPTURE_ERROR("ERROR [Capture] Recording incomplete or unavailable"),
        CAPTURE_SAVED("INFO [Capture] Recording saved privately"),
        TIMING_ERROR("ERROR [Timing] Could not save timing history"),
        TIMING_SAVED("INFO [Timing] Saved local timing summary"),
        WAIT("INFO [Read] Waiting for exit acknowledgment"),
        DISCARDED("WARN [Read] Stale result discarded");

        private final String message;
        Note(String message) { this.message = message; }
    }

    private final ArrayDeque<String> lines = new ArrayDeque<>(LIMIT);
    private long firstNanos;
    private long elapsed;

    int size() { return lines.size(); }

    void clear() { lines.clear(); }

    void note(Note note) {
        append(note.message, System.currentTimeMillis(), System.nanoTime());
    }

    void event(Tech2Trace.Event event, int count, long utcMs, long nanos) {
        append(describe(event, count), utcMs, nanos);
    }

    private void append(String message, long utcMs, long nanos) {
        if (lines.isEmpty()) {
            firstNanos = nanos;
            elapsed = 0;
        }
        // A worker callback can reach the UI after a tap. Never run elapsed time backwards.
        elapsed = Math.max(elapsed, TimeUnit.NANOSECONDS.toMillis(nanos - firstNanos));
        if (lines.size() == LIMIT) lines.removeFirst();
        lines.addLast(UTC.format(Instant.ofEpochMilli(utcMs)) + " +" + elapsed + "ms " + message);
    }

    String text(int maxLines) {
        if (maxLines <= 0 || lines.isEmpty()) return "";
        int skip = lines.size() - maxLines;
        StringBuilder result = new StringBuilder();
        for (String line : lines) {
            if (skip-- > 0) continue;
            if (result.length() != 0) result.append('\n');
            result.append(line);
        }
        return result.toString();
    }

    // Only validated progress may include a number. Never print offsets, identifiers or exceptions.
    private static String describe(Tech2Trace.Event event, int count) {
        switch (event) {
            case START: return "DEBUG [Timing] Timing collection started";
            case OPEN: return "INFO [Link] Opening transport";
            case USB_OPENED: return "DEBUG [USB] Device handle opened";
            case DESCRIPTOR_OK: return "DEBUG [USB] Adapter identity confirmed";
            case CONFIG_ACTIVE:
                return count >= 0 && count <= 255
                        ? "DEBUG [USB] Active USB configuration " + count
                        : "WARN [USB] USB configuration value out of range";
            case CLAIM_BUSY: return "WARN [USB] Interface in use · requesting control";
            case CLAIM_FORCED: return "INFO [USB] Previous interface owner detached";
            case CLAIM: return "DEBUG [USB] Interface claimed";
            case CH340_REVISION: case CH340_INITIAL_LINE:
                if (count < 0 || count > 255) return "WARN [USB] CH340 value out of range";
                return String.format(Locale.ROOT, event == Tech2Trace.Event.CH340_REVISION
                        ? "DEBUG [USB] CH340 revision 0x%02X" : "DEBUG [USB] CH340 initial line 0x%02X", count);
            case CH340_FLOW_OFF: return "DEBUG [USB] CH340 RTS/CTS disabled";
            case CH340_RX_LENGTH:
                return count >= 1 && count <= 32 ? "DEBUG [USB] CH340 received " + count + " bytes"
                        : "WARN [USB] CH340 length out of range";
            case CONFIGURED: return "INFO [Link] Transport ready";
            case ENTER_TX: return "DEBUG [Read] Requesting read mode";
            case VERIFY_TX: return "DEBUG [Read] Checking for a response";
            case ENTRY_ACK: return "INFO [Read] Read mode acknowledged";
            case FIRST_RX: return "DEBUG [USB] First data received";
            case CHUNK_TX: return "DEBUG [Read] Requesting next block";
            case CHUNK_VALID:
                return count >= 0 && count <= 714
                        ? "DEBUG [Read] Validated " + count + "/714 bytes"
                        : "WARN [Read] Progress out of range";
            case EXIT_TX: return "DEBUG [Read] Exit requested";
            case EXIT_ACK: return "INFO [Read] Exit acknowledged";
            case CLOSE: return "DEBUG [Link] Closing transport";
            case RELEASE: return count == 1 ? "DEBUG [USB] Interface released"
                                            : "WARN [USB] Interface release unconfirmed";
            case CLOSED: return "INFO [Link] Transport closed";
            case STATUS_ONLY: return "DEBUG [USB] Adapter status only";
            case USB_EMPTY_OR_ERROR: return "WARN [USB] No data or transfer error";
            case LINE_ERROR: return "ERROR [USB] Serial line error";
            case SHORT_TX: return "ERROR [USB] Incomplete transfer";
            case DEVICE_CHANGED: return "WARN [USB] Check the selected adapter";
            case OPEN_FAILED_PROFILE: return "ERROR [USB] Unexpected USB interface layout";
            case OPEN_FAILED_HANDLE: return "ERROR [USB] Android returned no USB handle";
            case OPEN_FAILED_DESCRIPTOR: return "ERROR [USB] USB descriptor check failed";
            case OPEN_FAILED_CONFIG: return "ERROR [USB] USB configuration check failed";
            case OPEN_FAILED_CLAIM: return "ERROR [USB] USB interface still busy";
            case OPEN_FAILED_SETUP:
                return count >= 1 && count <= 16
                        ? "ERROR [USB] Adapter setup failed at step " + count
                        : "ERROR [USB] Adapter setup failed";
            case SAVE_VERIFIED: return "INFO [Storage] Private copy verified";
            case SAVE_FAILED: return "ERROR [Storage] Could not save or verify the read";
            case CANCELLED: return Note.STOPPED.message;
            case DISCARDED: return Note.DISCARDED.message;
            case DELIVERED: return "INFO [Read] Result delivered";
            case DEADLINE: return "ERROR [Read] Response timed out";
            case CHECKSUM: return "ERROR [Read] Data integrity check failed";
            case HEADER: return "ERROR [Read] Invalid response header";
            case MARKER: return "ERROR [Read] Invalid response marker";
            case BAD_ACK: return "ERROR [Read] Unexpected acknowledgment";
            case EXTRA_DATA: return "ERROR [Read] Unexpected extra data";
            case FAILED: return "ERROR [Read] Operation failed";
            case VERIFY_EXPIRED: return "WARN [Read] Response check expired";
            default: return "WARN [Read] Unknown event";
        }
    }
}
