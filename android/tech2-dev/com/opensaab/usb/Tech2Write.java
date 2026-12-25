// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.json.JSONObject;

/**
 * Bounded physical Tech 2 write-back worker driving canonical Rust VerifiedWriteSession via JNI.
 * Supports AutoSecurityAccess (OpenSAAB API only — zero local keygen), InjectBinary, InitBlank
 * (unified 714 x 0xFF write), RestoreBackup (in-session + post-crash), and ExitDownloadMode.
 */
final class Tech2Write {
    static final int SSA_LEN = 714;
    static final int CARD_LEN = 33_554_432;
    static final int SSA_CARD_OFFSET = 0xFE0000;
    static final int SECTOR_LEN = 131_072;
    private static final byte[] EMPTY = new byte[0];
    private static final byte[] EXIT_WARM = {(byte)0x8b, 0x56, 0x01, 0x1e};
    private static final byte[] EXIT_ACK = {(byte)0x8b, 0x56, 0x00, 0x1f};

    // Must match phase_code() in android/adapters/tech2/native/src/lib.rs.
    static final int PHASE_NEW = 0;
    static final int PHASE_AWAIT_ENTER = 1;
    static final int PHASE_PRE_READ = 2;
    static final int PHASE_TAIL_PROBE = 3;
    static final int PHASE_AWAIT_HOST_BACKUP = 4;
    static final int PHASE_ERASE_SETTLE = 5;
    static final int PHASE_ERASE_POLL = 6;
    static final int PHASE_POST_ERASE_DRAIN = 7;
    static final int PHASE_AWAIT_PREP_WRITE = 8;
    static final int PHASE_AWAIT_PREP_CRC = 9;
    static final int PHASE_WRITE_CHUNK = 10;
    static final int PHASE_VERIFY_READ = 11;
    static final int PHASE_VERIFIED_READY = 12;
    static final int PHASE_SKIPPED_IDENTICAL = 13;
    static final int PHASE_AWAIT_EXIT = 14;
    static final int PHASE_CLOSED = 15;
    static final int PHASE_RECOVERABLE_IN_SESSION = 16;
    static final int PHASE_CANCELLED = 17;
    static final int PHASE_FAILED = 18;

    enum Mode {
        AUTO_SECURITY,
        INJECT_BINARY,
        INIT_BLANK,
        RESTORE_BACKUP,
        EXIT_DOWNLOAD_MODE
    }

    interface Listener {
        void onPhase(String banner, int progressBytes, boolean cancelLocked, String detail);
        /** Called on worker thread when a post-erase error leaves Download Mode open.
         * Return true to run in-session RestoreBackup immediately; false to warm-exit. */
        boolean confirmInSessionRestore(String errorDetail);
        void onFinished(Result result);
    }

    static final class StagedBinary {
        final byte[] ssa;
        final String sha256;
        final Tech2Status status;
        final String vin;
        final boolean allFf;
        final boolean fromFullCard;

        StagedBinary(byte[] ssa, String sha256, Tech2Status status, String vin, boolean allFf, boolean fromFullCard) {
            this.ssa = ssa;
            this.sha256 = sha256;
            this.status = status;
            this.vin = vin;
            this.allFf = allFf;
            this.fromFullCard = fromFullCard;
        }
    }

    static final class Result {
        final Mode mode;
        final boolean ok;
        final boolean skippedIdentical;
        final boolean serviceValidated;
        final boolean sectorTailBlank;
        final boolean backupSaved;
        final boolean eraseSent;
        final boolean eraseConfirmed;
        final Integer prepareChecksumU16;
        final int writeChunksAcked;
        final boolean readbackExactMatch;
        final boolean exitConfirmed;
        final boolean usbReleased;
        final boolean inSessionRestored;
        final boolean cancelDeferred;
        final byte[] verifiedSnapshot;
        final String backupFile;
        final String error;

        Result(Mode mode, boolean ok, boolean skippedIdentical, boolean serviceValidated,
                boolean sectorTailBlank, boolean backupSaved, boolean eraseSent, boolean eraseConfirmed,
                Integer prepareChecksumU16, int writeChunksAcked, boolean readbackExactMatch,
                boolean exitConfirmed, boolean usbReleased, boolean inSessionRestored,
                boolean cancelDeferred, byte[] verifiedSnapshot, String backupFile, String error) {
            this.mode = mode;
            this.ok = ok;
            this.skippedIdentical = skippedIdentical;
            this.serviceValidated = serviceValidated;
            this.sectorTailBlank = sectorTailBlank;
            this.backupSaved = backupSaved;
            this.eraseSent = eraseSent;
            this.eraseConfirmed = eraseConfirmed;
            this.prepareChecksumU16 = prepareChecksumU16;
            this.writeChunksAcked = writeChunksAcked;
            this.readbackExactMatch = readbackExactMatch;
            this.exitConfirmed = exitConfirmed;
            this.usbReleased = usbReleased;
            this.inSessionRestored = inSessionRestored;
            this.cancelDeferred = cancelDeferred;
            this.verifiedSnapshot = verifiedSnapshot;
            this.backupFile = backupFile;
            this.error = error;
        }
    }

    private final Mode mode;
    private final Tech2Port port;
    private final Tech2WriteJournal journal;
    private final LongSupplier clockMs;
    private final Listener listener;
    private final byte[] expectedPreAuth;
    private final byte[] targetBytes;
    private final byte[] restoreExpectedTarget;
    private final boolean skipIfIdentical;
    private final boolean serviceValidated;
    private final AtomicBoolean cancelRequested = new AtomicBoolean();
    private volatile boolean cancelLocked;
    private volatile boolean eraseArmed;

    Tech2Write(Mode mode, Tech2Port port, Tech2WriteJournal journal, LongSupplier clockMs,
            byte[] expectedPreAuth, byte[] targetBytes, byte[] restoreExpectedTarget,
            boolean skipIfIdentical, boolean serviceValidated, Listener listener) {
        this.mode = mode;
        this.port = port;
        this.journal = journal;
        this.clockMs = clockMs;
        this.expectedPreAuth = expectedPreAuth == null ? null : expectedPreAuth.clone();
        this.targetBytes = targetBytes == null ? null : targetBytes.clone();
        this.restoreExpectedTarget = restoreExpectedTarget == null ? null : restoreExpectedTarget.clone();
        this.skipIfIdentical = skipIfIdentical;
        this.serviceValidated = serviceValidated;
        this.listener = listener;
    }

    boolean isCancelLocked() {
        return cancelLocked || eraseArmed;
    }

    /** Returns false if currently inside or past the non-cancellable erase->exit flash window. */
    boolean requestCancel() {
        cancelRequested.set(true);
        return !cancelLocked && !eraseArmed;
    }

    /** Never interrupt USB transport once erase has been armed; finish readback & warm exit cleanly. */
    boolean isCancelled() {
        return cancelRequested.get() && !cancelLocked && !eraseArmed;
    }

    /** Streaming validator: handles 714 B SSA or 32 MiB Saab card image without allocating 32 MiB on heap. */
    static StagedBinary validateCandidateStream(InputStream in) throws IOException {
        if (in == null) throw new IOException("No file selected");
        byte[] first = readExactUpTo(in, SSA_LEN + 1);
        if (first.length == SSA_LEN) {
            return validateSsaBlock(first, false);
        }
        if (first.length < SSA_LEN) {
            throw new IOException("Unsupported file size (" + first.length + " bytes). Expected 714 B SSA or 32 MiB Saab card.");
        }
        // Longer than 714 bytes: must be an exact 32 MiB (33,554,432 B) Saab card image.
        long pos = first.length;
        byte[] discard = new byte[16_384];
        while (pos < SSA_CARD_OFFSET) {
            int want = (int) Math.min(discard.length, SSA_CARD_OFFSET - pos);
            int n = in.read(discard, 0, want);
            if (n < 0) {
                throw new IOException("Unsupported file size (" + pos + " bytes). Expected 714 B SSA or 32 MiB Saab card.");
            }
            pos += n;
        }
        byte[] sector = readExactUpTo(in, SECTOR_LEN);
        pos += sector.length;
        if (sector.length != SECTOR_LEN) {
            throw new IOException("Unsupported file size (" + pos + " bytes). Expected 714 B SSA or 32 MiB Saab card.");
        }
        // Verify exact total size == 33,554,432 (no trailing extra bytes).
        int extra;
        while ((extra = in.read(discard)) > 0) {
            pos += extra;
            if (pos > CARD_LEN) {
                throw new IOException("File exceeds 32 MiB Saab card size");
            }
        }
        if (pos != CARD_LEN) {
            throw new IOException("Unsupported file size (" + pos + " bytes). Expected 714 B SSA or 32 MiB Saab card.");
        }
        for (int i = SSA_LEN; i < SECTOR_LEN; i++) {
            if ((sector[i] & 0xff) != 0xff) {
                throw new IOException("32 MiB image is not a Saab SSA card (non-FF bytes in sector 7 tail)");
            }
        }
        return validateSsaBlock(Arrays.copyOf(sector, SSA_LEN), true);
    }

    private static byte[] readExactUpTo(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buf = new byte[Math.min(limit, 8192)];
        int remaining = limit;
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n < 0) break;
            out.write(buf, 0, n);
            remaining -= n;
        }
        return out.toByteArray();
    }

    /** Strictly validate a 714-byte SSA .bin or 32 MiB Saab card image (verifying blank sector-7 tail). */
    static StagedBinary validateCandidate(byte[] raw) throws IOException {
        if (raw == null) throw new IOException("No file selected");
        if (raw.length == SSA_LEN) {
            return validateSsaBlock(raw.clone(), false);
        }
        if (raw.length == CARD_LEN) {
            for (int i = SSA_CARD_OFFSET + SSA_LEN; i < SSA_CARD_OFFSET + SECTOR_LEN; i++) {
                if ((raw[i] & 0xff) != 0xff) {
                    throw new IOException("32 MiB image is not a Saab SSA card (non-FF bytes in sector 7 tail)");
                }
            }
            return validateSsaBlock(Arrays.copyOfRange(raw, SSA_CARD_OFFSET, SSA_CARD_OFFSET + SSA_LEN), true);
        }
        throw new IOException("Unsupported file size (" + raw.length + " bytes). Expected 714 B SSA or 32 MiB Saab card.");
    }

    private static StagedBinary validateSsaBlock(byte[] ssa, boolean fromFullCard) throws IOException {
        boolean allFf = isAllFf(ssa);
        Tech2Status status = Tech2Status.determine(ssa);
        String vin = strictVin(ssa);
        if (!allFf) {
            if ((ssa[0] & 0xff) != 0xb1) {
                throw new IOException("Invalid SSA header (expected 0xB1 or all-0xFF Init image)");
            }
            if (vin == null) {
                throw new IOException("Invalid or incomplete 17-character VIN in SSA file");
            }
            if (status != Tech2Status.PRE_AUTH && status != Tech2Status.POST_AUTH) {
                throw new IOException("Refusing SSA file with status " + status.label());
            }
        }
        return new StagedBinary(ssa, Tech2WriteJournal.sha256(ssa), status, vin == null ? "" : vin, allFf, fromFullCard);
    }

    static boolean isAllFf(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        for (byte b : bytes) if ((b & 0xff) != 0xff) return false;
        return true;
    }

    /** Strict 17-character VIN check (A-Z excluding I/O/Q, 0-9). Never accepts partial VINs. */
    static String strictVin(byte[] ssa) {
        if (ssa == null || ssa.length != SSA_LEN) return null;
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0x14; i < 0x14 + 17; i++) {
            int c = ssa[i] & 0xff;
            if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) || c == 'I' || c == 'O' || c == 'Q') {
                return null;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    /**
     * Authorize a live 714-byte [PRE-AUTH] SSA block via the OpenSAAB API (strictly zero local keygen).
     * Validates reply with SsaData.validateReply(preAuth, postAuth) before returning.
     */
    static byte[] authorizeViaOpenSaabApi(byte[] preAuth, boolean allowFallback,
            java.util.function.BooleanSupplier cancelled, SecurityApiClient.Transport transport) throws IOException {
        if (preAuth == null || preAuth.length != SSA_LEN) {
            throw new IOException("Expected exact 714-byte PRE-AUTH SSA");
        }
        Tech2Status st = Tech2Status.determine(preAuth);
        if ((preAuth[0] & 0xff) != 0xb1 || strictVin(preAuth) == null
                || (st != Tech2Status.PRE_AUTH && st != Tech2Status.POST_AUTH)) {
            throw new IOException("Card is not in valid PRE-AUTH or POST-AUTH state");
        }
        try {
            JSONObject body = new JSONObject();
            body.put("REQUEST_VERSION", 1);
            body.put("SSA_DATA", Base64.getEncoder().encodeToString(preAuth));
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            SecurityApiClient.Result res = SecurityApiClient.process(payload, allowFallback, cancelled, transport);
            JSONObject reply = new JSONObject(new String(res.body, StandardCharsets.UTF_8));
            String b64 = reply.optString("SSA_DATA", "");
            if (b64.isEmpty()) throw new IOException("OpenSAAB API returned empty SSA_DATA payload");
            byte[] postAuth = Base64.getDecoder().decode(b64);
            SsaData.validateReplyAllowingPostAuth(preAuth, postAuth);
            return postAuth;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Security reply validation failed: " + e.getMessage(), e);
        }
    }

    Result execute() {
        if (mode == Mode.EXIT_DOWNLOAD_MODE) {
            return executeExitOnly();
        }
        long startMs = clockMs.getAsLong();
        boolean openAttempted = false;
        boolean usbReleased = false;
        boolean inSessionRestored = false;
        Tech2WriteJournal.Record journalRec = null;
        byte[] verified = null;
        String error = null;

        byte[] outcome = null;
        boolean cancelDeferredSent = false;
        boolean enterAcked = false;
        boolean warmExitAttempted = false;
        try {
            emitPhase("Opening physical Tech 2…", 0, false, mode.name());
            openAttempted = true;
            port.open();

            byte[] resp = startNativeSession(0);
            int phase = resp[0] & 0xff;
            if (phase != PHASE_NEW && phase != PHASE_AWAIT_ENTER) enterAcked = true;
            cancelLocked = (resp[3] & 1) != 0;
            byte[] cmd = extractCommand(resp);
            if (cmd.length > 0) port.send(cmd);

            while (phase != PHASE_CLOSED && phase != PHASE_CANCELLED && phase != PHASE_FAILED) {
                long elapsed = Math.max(0L, clockMs.getAsLong() - startMs);

                if (cancelRequested.get()
                        && !cancelDeferredSent
                        && !eraseArmed
                        && phase != PHASE_VERIFIED_READY
                        && phase != PHASE_SKIPPED_IDENTICAL
                        && phase != PHASE_AWAIT_EXIT) {
                    try {
                        byte[] cr = Tech2Native.writeStep(18, EMPTY, elapsed);
                        phase = cr[0] & 0xff;
                        cancelLocked = (cr[3] & 1) != 0;
                        if (phase == PHASE_CANCELLED) {
                            error = "Cancelled by operator";
                            warmExitAttempted = true;
                            tryBestEffortWarmExit(startMs);
                            break;
                        }
                    } catch (IOException deferred) {
                        if ("CANCEL_DEFERRED_DURING_FLASH".equals(deferred.getMessage())) {
                            cancelDeferredSent = true;
                            emitPhase("Flashing — cannot cancel until verification finishes",
                                    progressOf(resp), true, "Cancellation deferred safely");
                        } else {
                            throw deferred;
                        }
                    }
                } else if (cancelRequested.get() && !cancelDeferredSent && eraseArmed
                        && phase != PHASE_VERIFIED_READY && phase != PHASE_AWAIT_EXIT) {
                    cancelDeferredSent = true;
                    try { Tech2Native.writeStep(18, EMPTY, elapsed); } catch (IOException ignored) {}
                    emitPhase("Flashing — cannot cancel until verification finishes",
                            progressOf(resp), true, "Cancellation deferred safely");
                }

                if (phase == PHASE_AWAIT_HOST_BACKUP) {
                    if (mode == Mode.RESTORE_BACKUP) {
                        // NEVER overwrite the good pre-erase backup with the blank/damaged card!
                        journalRec = journal.load();
                        emitPhase("Preserving original backup journal before restore…", 0, false, "Sector 7 blank verified");
                    } else {
                        byte[] preSnap = Tech2Native.writeStep(19, EMPTY, elapsed);
                        byte[] targetForJournal = mode == Mode.INIT_BLANK ? allFfBlock() : targetBytes;
                        emitPhase("Saving fsync'd backup before erase…", 0, false, "Sector 7 blank verified");
                        journalRec = journal.armErase(mode.name(), preSnap, targetForJournal);
                    }
                    eraseArmed = true;
                    resp = Tech2Native.writeStep(15, EMPTY, Math.max(0L, clockMs.getAsLong() - startMs));
                    phase = resp[0] & 0xff;
                    cancelLocked = (resp[3] & 1) != 0;
                    cmd = extractCommand(resp);
                    if (cmd.length > 0) port.send(cmd);
                    emitPhase("Erasing SSA sector — do not disconnect", 0, true,
                            journalRec == null ? "Restore armed" : "Backup fsync'd: " + journalRec.backupFile);
                    continue;
                }

                if (phase == PHASE_VERIFIED_READY || phase == PHASE_SKIPPED_IDENTICAL) {
                    safeAdvanceJournal(journalRec, "readback_ok");
                    verified = phase == PHASE_VERIFIED_READY
                            ? Tech2Native.writeStep(20, EMPTY, elapsed)
                            : Tech2Native.writeStep(19, EMPTY, elapsed);
                    emitPhase("Exiting Download Mode (warm exit)…", SSA_LEN, eraseArmed,
                            phase == PHASE_SKIPPED_IDENTICAL ? "Card already matches target" : "714/714 readback verified");
                    warmExitAttempted = true;
                    resp = Tech2Native.writeStep(17, EMPTY, elapsed);
                    phase = resp[0] & 0xff;
                    cancelLocked = (resp[3] & 1) != 0;
                    cmd = extractCommand(resp);
                    if (cmd.length > 0) port.send(cmd);
                    continue;
                }

                byte[] rx = port.receive();
                elapsed = Math.max(0L, clockMs.getAsLong() - startMs);
                try {
                    resp = Tech2Native.writeStep(14, rx, elapsed);
                } catch (IOException stepErr) {
                    byte[] outBytes = safeGetOutcome(elapsed);
                    boolean eraseSentNow = outBytes != null && outBytes[2] != 0;
                    boolean recoverableErr = !"TOTAL_TIMEOUT".equals(stepErr.getMessage());
                    if (eraseSentNow && recoverableErr && !inSessionRestored && listener != null) {
                        error = stepErr.getMessage();
                        emitPhase("Post-erase error — Download Mode still open", 0, false, error);
                        boolean wantRestore = listener.confirmInSessionRestore(error);
                        if (wantRestore) {
                            try {
                                inSessionRestored = true;
                                error = null;
                                resp = Tech2Native.writeStep(16, EMPTY, Math.max(0L, clockMs.getAsLong() - startMs));
                                phase = resp[0] & 0xff;
                                cancelLocked = (resp[3] & 1) != 0;
                                cmd = extractCommand(resp);
                                if (cmd.length > 0) port.send(cmd);
                                emitPhase("Restoring backup in-session — do not disconnect", 0, true, "Rewriting verified backup");
                                continue;
                            } catch (IOException restoreStartErr) {
                                inSessionRestored = false;
                                error = restoreStartErr.getMessage();
                                warmExitAttempted = true;
                                tryBestEffortWarmExit(startMs);
                                break;
                            }
                        } else {
                            warmExitAttempted = true;
                            tryBestEffortWarmExit(startMs);
                            break;
                        }
                    }
                    warmExitAttempted = true;
                    tryBestEffortWarmExit(startMs);
                    throw stepErr;
                }

                phase = resp[0] & 0xff;
                if (phase != PHASE_NEW && phase != PHASE_AWAIT_ENTER) enterAcked = true;
                cancelLocked = (resp[3] & 1) != 0;
                if (rx.length == 0) {
                    port.onIdle();
                }
                if (phase == PHASE_AWAIT_PREP_WRITE) {
                    safeAdvanceJournal(journalRec, "erased");
                } else if (phase == PHASE_VERIFY_READ) {
                    safeAdvanceJournal(journalRec, "chunks_written");
                }
                cmd = extractCommand(resp);
                if (cmd.length > 0) port.send(cmd);
                emitPhase(phaseBanner(phase, progressOf(resp), inSessionRestored),
                        progressOf(resp), isCancelLocked(), "");
            }
        } catch (IOException e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            // Transition native session into Failed(TransportLost) first so stop() is allowed from PreRead/TailProbe too.
            try { Tech2Native.writeStep(22, EMPTY, Math.max(0L, clockMs.getAsLong() - startMs)); } catch (IOException ignored) {}
            if (enterAcked && !warmExitAttempted) {
                warmExitAttempted = true;
                tryBestEffortWarmExit(startMs);
            }
        } finally {
            outcome = safeGetOutcome(Math.max(0L, clockMs.getAsLong() - startMs));
            try { Tech2Native.writeStep(0, EMPTY, 0); } catch (IOException ignored) {}
            if (openAttempted) {
                try {
                    port.close();
                    usbReleased = true;
                } catch (IOException closeErr) {
                    if (error == null) error = "USB release unconfirmed: " + closeErr.getMessage();
                }
            }
            cancelLocked = false;
            eraseArmed = false;
        }

        boolean sectorTailBlank = outcome != null && outcome[0] != 0;
        boolean backupSaved = outcome != null && outcome[1] != 0;
        boolean eraseSent = outcome != null && outcome[2] != 0;
        boolean eraseConfirmed = outcome != null && outcome[3] != 0;
        Integer prepCrc = (outcome != null && outcome[4] != 0)
                ? (((outcome[5] & 0xff) << 8) | (outcome[6] & 0xff)) : null;
        int chunksAcked = outcome != null ? (outcome[7] & 0xff) : 0;
        boolean readbackMatch = outcome != null && outcome[8] != 0;
        boolean skipped = outcome != null && outcome[9] != 0;
        boolean exitConfirmed = outcome != null && outcome[10] != 0;
        boolean cancelDeferred = outcome != null && outcome[11] != 0;

        boolean ok = error == null && exitConfirmed && usbReleased && (readbackMatch || skipped);
        if (ok && (journalRec != null || mode == Mode.RESTORE_BACKUP)) {
            try { journal.clear(); } catch (IOException ignored) {}
        }

        Result res = new Result(
                mode, ok && !inSessionRestored, skipped,
                serviceValidated && mode == Mode.AUTO_SECURITY && !inSessionRestored,
                sectorTailBlank, backupSaved, eraseSent, eraseConfirmed,
                prepCrc, chunksAcked, readbackMatch, exitConfirmed, usbReleased,
                inSessionRestored && ok, cancelDeferred, verified,
                journalRec == null ? "" : journalRec.backupFile,
                inSessionRestored && ok
                        ? "Write verification failed; pre-erase backup restored and verified 714/714."
                        : error);
        if (listener != null) listener.onFinished(res);
        return res;
    }

    private Result executeExitOnly() {
        boolean openAttempted = false, exitConfirmed = false, usbReleased = false;
        String error = null;
        try {
            emitPhase("Sending warm exit to physical Tech 2…", 0, false, "8B 56 01 1E");
            openAttempted = true;
            port.open();
            port.send(EXIT_WARM.clone());
            long deadline = clockMs.getAsLong() + 5_000;
            ByteArrayOutputStream acc = new ByteArrayOutputStream(4);
            while (clockMs.getAsLong() < deadline && acc.size() < 4) {
                byte[] rx = port.receive();
                if (rx.length > 0) acc.write(rx);
            }
            if (Arrays.equals(acc.toByteArray(), EXIT_ACK)) {
                exitConfirmed = true;
            } else {
                error = "Warm exit ACK not received";
            }
        } catch (IOException e) {
            error = e.getMessage();
        } finally {
            if (openAttempted) {
                try { port.close(); usbReleased = true; }
                catch (IOException e) { if (error == null) error = e.getMessage(); }
            }
        }
        Result res = new Result(Mode.EXIT_DOWNLOAD_MODE, exitConfirmed && usbReleased && error == null,
                false, false, false, false, false, false, null, 0, false,
                exitConfirmed, usbReleased, false, false, null, "", error);
        if (listener != null) listener.onFinished(res);
        return res;
    }

    /** Post-erase journal advances are informational; never let a journal I/O error abort flash or warm exit. */
    private void safeAdvanceJournal(Tech2WriteJournal.Record rec, String phaseName) {
        if (rec == null || journal == null) return;
        try { journal.advance(rec, phaseName); } catch (IOException ignored) {}
    }

    private void tryBestEffortWarmExit(long startMs) {
        try {
            byte[] stopResp = Tech2Native.writeStep(17, EMPTY, Math.max(0L, clockMs.getAsLong() - startMs));
            byte[] stopCmd = extractCommand(stopResp);
            if (stopCmd.length > 0) {
                // Flush any stale in-flight RX bytes before transmitting 8B 56 01 1E.
                for (int i = 0; i < 4; i++) {
                    try {
                        if (port.receive().length == 0) break;
                    } catch (IOException ignored) {
                        break;
                    }
                }
                port.send(stopCmd);
                drainExitAck(startMs);
            }
        } catch (IOException ignored) {}
    }

    private void drainExitAck(long startMs) throws IOException {
        long deadline = clockMs.getAsLong() + 4_000;
        while (clockMs.getAsLong() < deadline) {
            byte[] rx = port.receive();
            byte[] r = Tech2Native.writeStep(14, rx, Math.max(0L, clockMs.getAsLong() - startMs));
            if ((r[0] & 0xff) == PHASE_CLOSED) return;
        }
    }

    private byte[] startNativeSession(long t) throws IOException {
        switch (mode) {
            case AUTO_SECURITY: {
                byte[] payload = new byte[SSA_LEN * 2];
                System.arraycopy(expectedPreAuth, 0, payload, 0, SSA_LEN);
                System.arraycopy(targetBytes, 0, payload, SSA_LEN, SSA_LEN);
                return Tech2Native.writeStep(10, payload, t);
            }
            case INJECT_BINARY: {
                byte[] payload = new byte[1 + SSA_LEN];
                payload[0] = (byte) (skipIfIdentical ? 1 : 0);
                System.arraycopy(targetBytes, 0, payload, 1, SSA_LEN);
                return Tech2Native.writeStep(11, payload, t);
            }
            case INIT_BLANK:
                return Tech2Native.writeStep(12, EMPTY, t);
            case RESTORE_BACKUP: {
                boolean hasPre = expectedPreAuth != null && expectedPreAuth.length == SSA_LEN;
                boolean hasTgt = restoreExpectedTarget != null && restoreExpectedTarget.length == SSA_LEN;
                byte[] payload = new byte[2 + SSA_LEN + (hasPre ? SSA_LEN : 0) + (hasTgt ? SSA_LEN : 0)];
                payload[0] = (byte) (hasPre ? 1 : 0);
                payload[1] = (byte) (hasTgt ? 1 : 0);
                int off = 2;
                System.arraycopy(targetBytes, 0, payload, off, SSA_LEN);
                off += SSA_LEN;
                if (hasPre) { System.arraycopy(expectedPreAuth, 0, payload, off, SSA_LEN); off += SSA_LEN; }
                if (hasTgt) { System.arraycopy(restoreExpectedTarget, 0, payload, off, SSA_LEN); }
                return Tech2Native.writeStep(13, payload, t);
            }
            default:
                throw new IOException("Unsupported write mode: " + mode);
        }
    }

    private static byte[] safeGetOutcome(long elapsed) {
        try { return Tech2Native.writeStep(21, EMPTY, elapsed); }
        catch (IOException ignored) { return null; }
    }

    private static byte[] extractCommand(byte[] resp) {
        if (resp == null || resp.length <= 4) return EMPTY;
        return Arrays.copyOfRange(resp, 4, resp.length);
    }

    private static int progressOf(byte[] resp) {
        if (resp == null || resp.length < 3) return 0;
        return ((resp[1] & 0xff) << 8) | (resp[2] & 0xff);
    }

    private static byte[] allFfBlock() {
        byte[] b = new byte[SSA_LEN];
        Arrays.fill(b, (byte) 0xff);
        return b;
    }

    private void emitPhase(String banner, int progressBytes, boolean locked, String detail) {
        if (listener != null) listener.onPhase(banner, progressBytes, locked, detail);
    }

    static String phaseBanner(int phase, int progressBytes, boolean restoring) {
        String verb = restoring ? "Restoring backup" : "Writing";
        switch (phase) {
            case PHASE_AWAIT_ENTER: return "Entering Download Mode…";
            case PHASE_PRE_READ: return String.format(Locale.ROOT, "Pre-erase read (%d/714 B)…", progressBytes);
            case PHASE_TAIL_PROBE: return "Verifying Saab sector 7 tail is blank…";
            case PHASE_AWAIT_HOST_BACKUP: return "Saving backup before erase…";
            case PHASE_ERASE_SETTLE:
            case PHASE_ERASE_POLL: return "Erasing SSA sector — do not disconnect";
            case PHASE_POST_ERASE_DRAIN:
            case PHASE_AWAIT_PREP_WRITE:
            case PHASE_AWAIT_PREP_CRC: return "Preparing flash region (0x2E0000..0x2E02CA)…";
            case PHASE_WRITE_CHUNK: {
                int chunk = Math.min(18, (progressBytes / 40) + 1);
                return String.format(Locale.ROOT, "%s chunk %d/18 — do not disconnect", verb, chunk);
            }
            case PHASE_VERIFY_READ: return String.format(Locale.ROOT, "Verifying 714/714 readback (%d/714 B)…", progressBytes);
            case PHASE_VERIFIED_READY: return "714/714 readback verified — exiting…";
            case PHASE_SKIPPED_IDENTICAL: return "Card already matches target — skipping write";
            case PHASE_AWAIT_EXIT: return "Waiting for warm exit ACK…";
            case PHASE_CLOSED: return "Complete · Warm exit ACK confirmed";
            default: return "Working…";
        }
    }
}
