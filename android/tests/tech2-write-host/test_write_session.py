#!/usr/bin/env python3
"""Host-only integration test for Tech2Write, Tech2WriteJournal, SecurityHttpTransport, and JNI VerifiedWriteSession."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

ANDROID_STUBS = {
    'android/content/Context.java': 'package android.content; public class Context {}',
    'com/opensaab/usb/SecurityAuthorization.java': '''package com.opensaab.usb;
import android.content.Context;
public final class SecurityAuthorization {
    public static String bearer(Context c) { return "TEST-BEARER"; }
    public static void forget(Context c) {}
}''',
    'org/json/JSONObject.java': r'''package org.json;
import java.util.*;
import java.util.regex.*;
public class JSONObject {
    private final Map<String, Object> map = new LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(String text) {
        Matcher m = Pattern.compile("\"([^\"]+)\"\\s*:\\s*(?:\"([^\"]*)\"|(-?\\d+))").matcher(text);
        while (m.find()) {
            map.put(m.group(1), m.group(2) != null ? m.group(2) : Integer.valueOf(m.group(3)));
        }
    }
    public JSONObject put(String k, Object v) { map.put(k, v); return this; }
    public String optString(String k, String def) {
        Object v = map.get(k);
        return v == null ? def : String.valueOf(v);
    }
    public String getString(String k) {
        Object v = map.get(k);
        if (v == null) throw new RuntimeException("Missing " + k);
        return String.valueOf(v);
    }
    @Override public String toString() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(e.getKey()).append('"').append(':');
            if (e.getValue() instanceof Number) sb.append(e.getValue());
            else sb.append('"').append(e.getValue()).append('"');
        }
        return sb.append('}').toString();
    }
}''',
}

TEST_HARNESS = r'''
package com.opensaab.usb;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class Tech2WriteHostTest {
    private static final byte[] ENTER_ACK = {(byte)0xef, 0x56, 0x01, (byte)0xba};
    private static final byte[] EXIT_ACK = {(byte)0x8b, 0x56, 0x00, 0x1f};
    private static final byte[] WRITE_OK = {(byte)0x84, 0x56, (byte)0xaa, 0x7c};
    private static final byte[] ERASE_BUSY = {(byte)0x87, 0x56, 0x55, (byte)0xce};
    private static final byte[] ERASE_READY = {(byte)0x87, 0x56, (byte)0xaa, 0x79};

    static byte[] samplePre() {
        byte[] b = new byte[714];
        Arrays.fill(b, (byte)0xff);
        b[0] = (byte)0xb1;
        b[1] = 0;
        byte[] vin = "YS3FB49S251012345".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(vin, 0, b, 0x14, 17);
        // Valid seed record at 0x132: id=0x0001, kind=0x0300, seed=0x1234, key=0xFFFF
        b[0x132] = 0x00; b[0x133] = 0x01;
        b[0x134] = 0x03; b[0x135] = 0x00;
        b[0x136] = 0x12; b[0x137] = 0x34;
        b[0x138] = (byte)0xff; b[0x139] = (byte)0xff;
        return b;
    }

    static byte[] samplePost(byte[] pre) {
        byte[] b = pre.clone();
        // Real server replies may update header bytes 0x02..0x13 and 0x25 while keeping [0]=0xB1, [1]=0.
        b[0x04] = 0x42;
        b[0x25] = 0x01;
        byte[] codes = "ABCD1234".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(codes, 0, b, 0x26, 8);
        b[0x138] = 0x56; b[0x139] = 0x78;
        return b;
    }

    static byte[] readReply(byte[] payload) {
        byte[] f = new byte[payload.length + 3];
        f[0] = (byte)0x81;
        f[1] = (byte)(0x55 + payload.length);
        System.arraycopy(payload, 0, f, 2, payload.length);
        int sum = 0;
        for (int i = 0; i < f.length - 1; i++) sum += f[i] & 0xff;
        f[f.length - 1] = (byte)((-sum) & 0xff);
        return f;
    }

    static final class FakeTech2Port implements Tech2Port {
        final byte[] flash = new byte[714];
        final byte[] tail = new byte[40];
        final AtomicLong clock;
        final Deque<byte[]> rxQueue = new ArrayDeque<>();
        boolean corruptFirstReadback;
        boolean injectedEraseNoise;
        boolean opened, closed;
        boolean sawExitCmd;
        int pollCount;
        int writesSeen;
        int lastPrepEndAddr;
        boolean failOpen;
        int failReceiveAfterCount = -1;
        int receiveCalls;
        Runnable onEraseSent;
        java.util.function.BooleanSupplier portCancelCheck;

        FakeTech2Port(byte[] initial, boolean blankTail, AtomicLong clock) {
            System.arraycopy(initial, 0, flash, 0, 714);
            Arrays.fill(tail, (byte)0xff);
            if (!blankTail) tail[7] = 0x42;
            this.clock = clock;
        }

        @Override public void open() throws IOException {
            opened = true;
            if (failOpen) throw new IOException("USB interface busy");
        }
        @Override public void close() { closed = true; }

        @Override public void send(byte[] cmd) throws IOException {
            int op = cmd[0] & 0xff;
            if (portCancelCheck != null && portCancelCheck.getAsBoolean() && op != 0x8b) {
                throw new InterruptedIOException("Port cancelled");
            }
            if (op == 0xef) {
                rxQueue.add(ENTER_ACK);
            } else if (op == 0x81) {
                int addr = ((cmd[3] & 0xff) << 16) | ((cmd[4] & 0xff) << 8) | (cmd[5] & 0xff);
                int len = cmd[6] & 0xff;
                if (addr >= 0x2e0000 && addr < 0x2e02ca) {
                    int off = addr - 0x2e0000;
                    byte[] slice = Arrays.copyOfRange(flash, off, off + len);
                    if (corruptFirstReadback && writesSeen == 18 && off == 40) {
                        slice[0] ^= (byte)0xff;
                        corruptFirstReadback = false;
                    }
                    rxQueue.add(readReply(slice));
                } else {
                    rxQueue.add(readReply(Arrays.copyOf(tail, len)));
                }
            } else if (op == 0x87) {
                Arrays.fill(flash, (byte)0xff);
                writesSeen = 0;
                pollCount = 0;
                if (onEraseSent != null) onEraseSent.run();
                if (injectedEraseNoise) {
                    // Unsolicited Ready during settle window MUST be ignored by VerifiedWriteSession!
                    rxQueue.add(ERASE_READY);
                }
            } else if (op == 0x88) {
                pollCount++;
                if (injectedEraseNoise && pollCount == 1) {
                    // Empty FTDI read then garbled frame -> must NOT be treated as Ready!
                    rxQueue.add(new byte[0]);
                    rxQueue.add(new byte[]{(byte)0x99, 0x00, 0x01, 0x02});
                } else if (pollCount == 2 && injectedEraseNoise) {
                    rxQueue.add(ERASE_BUSY);
                } else {
                    rxQueue.add(ERASE_READY);
                }
            } else if (op == 0x84) {
                int addr = ((cmd[3] & 0xff) << 16) | ((cmd[4] & 0xff) << 8) | (cmd[5] & 0xff);
                int payloadLen = cmd.length - 7;
                if (payloadLen == 2 && addr == 0x2e0000 && (cmd[6] & 0xff) == 0xff && (cmd[7] & 0xff) == 0xff) {
                    // Prepare step 1
                    rxQueue.add(WRITE_OK);
                } else {
                    int off = addr - 0x2e0000;
                    System.arraycopy(cmd, 6, flash, off, payloadLen);
                    writesSeen++;
                    rxQueue.add(WRITE_OK);
                }
            } else if (op == 0x89) {
                lastPrepEndAddr = ((cmd[6] & 0xff) << 16) | ((cmd[7] & 0xff) << 8) | (cmd[8] & 0xff);
                // 89 57 ab cd a8 (checksum valid)
                rxQueue.add(new byte[]{(byte)0x89, 0x57, (byte)0xab, (byte)0xcd, (byte)0xa8});
            } else if (op == 0x8b) {
                sawExitCmd = true;
                rxQueue.add(EXIT_ACK);
            } else {
                throw new IOException("Unexpected opcode " + op);
            }
        }

        @Override public byte[] receive() throws IOException {
            clock.addAndGet(30);
            receiveCalls++;
            if (failReceiveAfterCount > 0 && receiveCalls == failReceiveAfterCount) {
                failReceiveAfterCount = -1;
                throw new IOException("Simulated pre-erase USB read error during PreRead");
            }
            byte[] next = rxQueue.poll();
            return next == null ? new byte[0] : next;
        }
    }

    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        File tmpRoot = new File(args[0]);
        byte[] pre = samplePre();
        byte[] post = samplePost(pre);

        // 1. Auto Security Access full happy path + noise + cancel lock + 0x2E02CA check
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(pre, true, clock);
            port.injectedEraseNoise = true;
            File autoDir = new File(tmpRoot, "auto");
            Tech2WriteJournal journal = new Tech2WriteJournal(autoDir);
            AtomicBoolean cancelRefusedDuringFlash = new AtomicBoolean(false);
            Tech2Write[] ref = new Tech2Write[1];
            port.portCancelCheck = () -> ref[0] != null && ref[0].isCancelled();
            port.onEraseSent = () -> {
                if (!ref[0].requestCancel()) cancelRefusedDuringFlash.set(true);
                // Real fault-injection: make the journal DIRECTORY read-only after erase_armed
                // so .tmp create / rename actually throws IOException; post-erase advance must NOT break flash or exit!
                autoDir.setWritable(false);
            };
            Tech2Write w = new Tech2Write(Tech2Write.Mode.AUTO_SECURITY, port, journal, clock::get,
                    pre, post, null, false, true, null);
            ref[0] = w;
            Tech2Write.Result r = w.execute();
            autoDir.setWritable(true);
            check(r.ok, "AutoSecurity ok: " + r.error);
            check(r.serviceValidated, "serviceValidated true");
            check(r.sectorTailBlank && r.backupSaved && r.eraseConfirmed, "preconditions & erase");
            check(r.writeChunksAcked == 18 && r.readbackExactMatch, "18 chunks & 714/714 readback");
            check(r.exitConfirmed && port.sawExitCmd && r.usbReleased, "warm exit sent even after deferred cancel");
            check(Integer.valueOf(0xabcd).equals(r.prepareChecksumU16), "0x89 checksum captured");
            check(port.lastPrepEndAddr == 0x2e02ca, "0x89 end address is 0x2E02CA");
            check(cancelRefusedDuringFlash.get() && r.cancelDeferred, "cancel refused & deferred mid-flash");
            // Because autoDir was read-only when execute() cleared the journal, clean it up after restoring perms
            if (journal.active()) journal.clear();
            check(Arrays.equals(port.flash, post), "flash matches post");
            System.out.println("PASS 1: AutoSecurityAccess + erase noise + 0x2E02CA + deferred cancel warm-exit + real read-only dir journal fault tolerance");
        }

        // 2. InitBlank unified 714 x 0xFF write + readback
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(post, true, clock);
            Tech2WriteJournal journal = new Tech2WriteJournal(new File(tmpRoot, "init"));
            Tech2Write w = new Tech2Write(Tech2Write.Mode.INIT_BLANK, port, journal, clock::get,
                    null, null, null, false, false, null);
            Tech2Write.Result r = w.execute();
            check(r.ok && r.writeChunksAcked == 18 && r.readbackExactMatch && r.exitConfirmed, "InitBlank ok");
            check(Tech2Write.isAllFf(port.flash), "flash all 0xFF");
            System.out.println("PASS 2: InitBlank unified 714 x 0xFF write + readback");
        }

        // 3. InjectBinary: skip identical + validateCandidateStream (714B + 32 MiB clean/dirty)
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(post, true, clock);
            Tech2WriteJournal journal = new Tech2WriteJournal(new File(tmpRoot, "inject-skip"));
            Tech2Write w = new Tech2Write(Tech2Write.Mode.INJECT_BINARY, port, journal, clock::get,
                    null, post, null, true, false, null);
            Tech2Write.Result r = w.execute();
            check(r.ok && r.skippedIdentical && !r.eraseSent && !r.serviceValidated, "Inject identical skipped");

            Tech2Write.StagedBinary s714 = Tech2Write.validateCandidateStream(new ByteArrayInputStream(post));
            check(!s714.fromFullCard && s714.status == Tech2Status.POST_AUTH && "YS3FB49S251012345".equals(s714.vin), "714B valid");

            byte[] cleanCard = new byte[Tech2Write.CARD_LEN];
            Arrays.fill(cleanCard, (byte)0xff);
            System.arraycopy(pre, 0, cleanCard, Tech2Write.SSA_CARD_OFFSET, 714);
            Tech2Write.StagedBinary s32 = Tech2Write.validateCandidateStream(new ByteArrayInputStream(cleanCard));
            check(s32.fromFullCard && s32.status == Tech2Status.PRE_AUTH, "32 MiB blank-tail valid");

            cleanCard[Tech2Write.SSA_CARD_OFFSET + 800] = 0x55;
            boolean threw = false;
            try { Tech2Write.validateCandidateStream(new ByteArrayInputStream(cleanCard)); }
            catch (IOException expected) { threw = true; }
            check(threw, "32 MiB non-blank sector-7 tail rejected");
            System.out.println("PASS 3: InjectBinary skip-identical + 714B/32MiB blank-tail validation");
        }

        // 4. Wrong-card protection: non-Saab GM header & dirty sector-7 tail refused BEFORE erase
        {
            byte[] gm = new byte[714];
            Arrays.fill(gm, (byte)0xff);
            gm[3] = 0x09; gm[7] = 0x5e;
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port pGm = new FakeTech2Port(gm, true, clock);
            Tech2Write w1 = new Tech2Write(Tech2Write.Mode.INIT_BLANK, pGm,
                    new Tech2WriteJournal(new File(tmpRoot, "gm")), clock::get, null, null, null, false, false, null);
            Tech2Write.Result r1 = w1.execute();
            check(!r1.ok && !r1.eraseSent && r1.error.contains("NON_SAAB_CARD_HEADER"), "GM header refused before erase");
            check(pGm.sawExitCmd, "Pre-erase GM rejection sent warm exit");

            FakeTech2Port pDirty = new FakeTech2Port(pre, false, clock);
            Tech2Write w2 = new Tech2Write(Tech2Write.Mode.INIT_BLANK, pDirty,
                    new Tech2WriteJournal(new File(tmpRoot, "dirty")), clock::get, null, null, null, false, false, null);
            Tech2Write.Result r2 = w2.execute();
            check(!r2.ok && !r2.eraseSent && r2.error.contains("SECTOR_TAIL_NOT_BLANK"), "Dirty tail refused before erase");
            System.out.println("PASS 4: Wrong-card GM header & dirty sector-7 tail refused before erase");
        }

        // 5. Readback mismatch -> in-session Restore restores pre-erase backup cleanly
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(pre, true, clock);
            port.corruptFirstReadback = true;
            Tech2WriteJournal journal = new Tech2WriteJournal(new File(tmpRoot, "restore-insession"));
            Tech2Write w = new Tech2Write(Tech2Write.Mode.INJECT_BINARY, port, journal, clock::get,
                    null, post, null, true, false, new Tech2Write.Listener() {
                        @Override public void onPhase(String b, int p, boolean l, String d) {}
                        @Override public boolean confirmInSessionRestore(String err) { return true; }
                        @Override public void onFinished(Tech2Write.Result r) {}
                    });
            Tech2Write.Result r = w.execute();
            check(!r.ok && r.inSessionRestored && r.readbackExactMatch && r.exitConfirmed, "In-session restore ok");
            check(Arrays.equals(port.flash, pre), "Flash restored to exact pre-erase bytes");
            check(!journal.active(), "Journal cleared after verified restore");
            System.out.println("PASS 5: Readback mismatch -> in-session Restore verified 714/714");
        }

        // 6. Post-crash RestoreBackup from journal onto blank card (preserves original backup even on in-session retry!)
        {
            Tech2WriteJournal journal = new Tech2WriteJournal(new File(tmpRoot, "restore-crash"));
            Tech2WriteJournal.Record rec = journal.armErase("AUTO_SECURITY", pre, post);
            String origBackupFile = rec.backupFile;
            byte[] blankCard = new byte[714];
            Arrays.fill(blankCard, (byte)0xff);
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(blankCard, true, clock);
            port.corruptFirstReadback = true;
            Tech2Write w = new Tech2Write(Tech2Write.Mode.RESTORE_BACKUP, port, journal, clock::get,
                    journal.loadBackupBytes(rec), journal.loadBackupBytes(rec), journal.loadTargetBytes(rec),
                    false, false, new Tech2Write.Listener() {
                        @Override public void onPhase(String b, int p, boolean l, String d) {}
                        @Override public boolean confirmInSessionRestore(String err) {
                            // Verify journal still points to original good backup, NOT blankCard!
                            Tech2WriteJournal.Record cur = journal.load();
                            check(cur != null && origBackupFile.equals(cur.backupFile), "Restore preserved original backup file");
                            return true;
                        }
                        @Override public void onFinished(Tech2Write.Result r) {}
                    });
            Tech2Write.Result r = w.execute();
            check(r.inSessionRestored && r.readbackExactMatch && r.exitConfirmed && !journal.active(), "Post-crash restore + retry ok");
            check(Arrays.equals(port.flash, pre), "Blank card restored to exact pre-erase backup (not blank)");
            System.out.println("PASS 6: Post-crash RestoreBackup preserves good backup & recovers from retry");
        }

        // 7. SecurityHttpTransport + authorizeViaOpenSaabApi against local loopback HttpServer
        {
            AtomicInteger statusMode = new AtomicInteger(200);
            AtomicBoolean unauthorizedCalled = new AtomicBoolean(false);
            AtomicBoolean sawBearerAndConsent = new AtomicBoolean(false);
            HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/api/process", ex -> {
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                String consent = ex.getRequestHeaders().getFirst("X-OpenSAAB-Consent");
                sawBearerAndConsent.set("Bearer TEST-TOKEN".equals(auth) && "security-storage-24h-v1".equals(consent));
                byte[] reqBytes = ex.getRequestBody().readAllBytes();
                String reqStr = new String(reqBytes, StandardCharsets.UTF_8);
                int code = statusMode.get();
                if (code == 200 && reqStr.contains("\"REQUEST_VERSION\":1") && reqStr.contains("\"SSA_DATA\"")) {
                    String b64 = Base64.getEncoder().encodeToString(post);
                    byte[] resp = ("{\"SSA_DATA\":\"" + b64 + "\"}").getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, resp.length);
                    ex.getResponseBody().write(resp);
                } else {
                    ex.sendResponseHeaders(code, -1);
                }
                ex.close();
            });
            srv.start();
            try {
                String url = "http://127.0.0.1:" + srv.getAddress().getPort() + "/api/process";
                SecurityHttpTransport http = new SecurityHttpTransport("TEST-TOKEN", () -> false, null,
                        () -> unauthorizedCalled.set(true));
                // 200 OK
                SecurityApiClient.Response r200 = http.post(url,
                        ("{\"REQUEST_VERSION\":1,\"SSA_DATA\":\"" + Base64.getEncoder().encodeToString(pre) + "\"}")
                                .getBytes(StandardCharsets.UTF_8));
                check(r200.status == 200 && sawBearerAndConsent.get(), "200 OK with primary Bearer & Consent headers");
                // Full authorizeViaOpenSaabApi with SsaData.validateReply
                byte[] validated = Tech2Write.authorizeViaOpenSaabApi(pre, false, () -> false,
                        (ep, body) -> http.post(url, body));
                check(Arrays.equals(validated, post), "authorizeViaOpenSaabApi validated reply");
                // 401 calls onUnauthorized
                statusMode.set(401);
                boolean threw401 = false;
                try { http.post(url, "{}".getBytes(StandardCharsets.UTF_8)); }
                catch (IOException expected) { threw401 = true; }
                check(threw401 && unauthorizedCalled.get(), "401 triggers onUnauthorized");
                // 503 with allowFallback=false fails closed without Bojer
                statusMode.set(503);
                boolean threw503 = false;
                try {
                    Tech2Write.authorizeViaOpenSaabApi(pre, false, () -> false, (ep, body) -> http.post(url, body));
                } catch (IOException expected) {
                    threw503 = expected.getMessage().contains("No data sent to Bojer");
                }
                check(threw503, "503 fails closed with allowFallback=false");
                System.out.println("PASS 7: SecurityHttpTransport + authorizeViaOpenSaabApi (200/401/503)");
            } finally {
                srv.stop(0);
            }
        }

        // 8. Pre-erase read-only journal directory fails closed BEFORE 0x87 AND sends warm exit
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(pre, true, clock);
            File roDir = new File(tmpRoot, "pre-erase-ro");
            roDir.mkdirs();
            Tech2WriteJournal journal = new Tech2WriteJournal(roDir);
            roDir.setWritable(false);
            Tech2Write w = new Tech2Write(Tech2Write.Mode.AUTO_SECURITY, port, journal, clock::get,
                    pre, post, null, false, true, null);
            Tech2Write.Result r = w.execute();
            roDir.setWritable(true);
            check(!r.ok && !r.eraseSent && port.sawExitCmd && r.usbReleased,
                    "Pre-erase backup durability failure must abort before 0x87 and send warm exit");
            check(Arrays.equals(port.flash, pre), "Card flash untouched when backup durability fails");
            System.out.println("PASS 8: Pre-erase read-only dir fails closed before 0x87 + sends warm exit");
        }

        // 9. Pre-erase USB IOException during PHASE_PRE_READ transitions to Failed and STILL sends warm exit
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(pre, true, clock);
            port.failReceiveAfterCount = 3; // Fail mid-PreRead after ENTER_ACK + first chunk
            Tech2WriteJournal journal = new Tech2WriteJournal(new File(tmpRoot, "preread-ioerr"));
            Tech2Write w = new Tech2Write(Tech2Write.Mode.AUTO_SECURITY, port, journal, clock::get,
                    pre, post, null, false, true, null);
            Tech2Write.Result r = w.execute();
            check(!r.ok && !r.eraseSent && port.sawExitCmd && r.exitConfirmed && r.usbReleased,
                    "Mid-PreRead USB IOException must abort before erase and still send + confirm warm exit");
            check(Arrays.equals(port.flash, pre), "Card flash untouched on PreRead USB IOException");
            System.out.println("PASS 9: Mid-PreRead USB IOException transitions to Failed and sends/confirms warm exit");
        }

        // 10. Open failure must still call port.close() so USB handles never leak (both write & exit-only)
        {
            AtomicLong clock = new AtomicLong(1000);
            FakeTech2Port port = new FakeTech2Port(pre, true, clock);
            port.failOpen = true;
            Tech2WriteJournal journal = new Tech2WriteJournal(new File(tmpRoot, "open-fail"));
            Tech2Write w = new Tech2Write(Tech2Write.Mode.AUTO_SECURITY, port, journal, clock::get,
                    pre, post, null, false, true, null);
            Tech2Write.Result r = w.execute();
            check(!r.ok && port.closed && r.usbReleased && "USB interface busy".equals(r.error),
                    "Write open failure must close port handle cleanly");

            FakeTech2Port exitPort = new FakeTech2Port(pre, true, clock);
            exitPort.failOpen = true;
            Tech2Write exitW = new Tech2Write(Tech2Write.Mode.EXIT_DOWNLOAD_MODE, exitPort, journal, clock::get,
                    null, null, null, false, false, null);
            Tech2Write.Result er = exitW.execute();
            check(!er.ok && exitPort.closed && er.usbReleased && "USB interface busy".equals(er.error),
                    "Exit-only open failure must close port handle cleanly");
            System.out.println("PASS 10: Write and Exit-only open failures still close USB handles cleanly");
        }
        System.out.println("ALL 10 WRITEBACK HOST INTEGRATION SCENARIOS PASSED");
    }
}
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('repository', type=Path)
    parser.add_argument('host', type=Path)
    args = parser.parse_args()
    repo = args.repository.resolve()
    host = args.host.resolve()
    jdk = Path(os.environ.get('JAVA_HOME', '/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
    javac = jdk / 'bin/javac'
    java = jdk / 'bin/java'

    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        src = root / 'src'
        out = root / 'classes'
        out.mkdir()
        for rel, body in ANDROID_STUBS.items():
            p = src / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(body)
        harness = src / 'com/opensaab/usb/Tech2WriteHostTest.java'
        harness.parent.mkdir(parents=True, exist_ok=True)
        harness.write_text(TEST_HARNESS)

        prod_sources = [
            repo / 'android/tech2-dev/com/opensaab/usb/Tech2Native.java',
            repo / 'android/tech2-dev/com/opensaab/usb/Tech2Port.java',
            repo / 'android/tech2-dev/com/opensaab/usb/Tech2Status.java',
            repo / 'android/tech2-dev/com/opensaab/usb/Tech2WriteJournal.java',
            repo / 'android/tech2-dev/com/opensaab/usb/Tech2Write.java',
            repo / 'android/shared/com/opensaab/usb/SecurityApiClient.java',
            repo / 'android/shared/com/opensaab/usb/SecurityHttpTransport.java',
            repo / 'android/shared/com/opensaab/usb/SsaData.java',
        ]
        all_sources = [str(p) for p in sorted(src.rglob('*.java'))] + [str(p) for p in prod_sources]
        subprocess.check_call([str(javac), '-d', str(out), *all_sources])
        run_dir = root / 'work'
        run_dir.mkdir()
        subprocess.check_call([
            str(java),
            f'-Djava.library.path={host}',
            '-cp', str(out),
            'com.opensaab.usb.Tech2WriteHostTest',
            str(run_dir),
        ])


if __name__ == '__main__':
    main()
