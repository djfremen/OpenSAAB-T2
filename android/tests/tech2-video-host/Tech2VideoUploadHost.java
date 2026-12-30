// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Pure-Java host tests for Tech2VideoUpload streaming, validation, receipts, and error paths. */
public final class Tech2VideoUploadHost {
    private static final String REPORT_ID = "OS-0123456789abcdef01234567";
    private static int passed;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        passed++;
    }

    private interface Attempt { void run() throws Exception; }

    private static Tech2VideoUpload.UploadFailure expectFailure(Attempt attempt, boolean expectedUncertain, String label) {
        try {
            attempt.run();
        } catch (Tech2VideoUpload.UploadFailure failure) {
            check(failure.receiptUnconfirmed == expectedUncertain,
                    label + " (receiptUnconfirmed=" + failure.receiptUnconfirmed + ", expected=" + expectedUncertain + ")");
            return failure;
        } catch (Exception other) {
            throw new AssertionError(label + " threw unexpected " + other, other);
        }
        throw new AssertionError(label + " did not fail");
    }

    private static byte[] fakeMp4(String brand, int payloadBytes) {
        byte[] out = new byte[24 + payloadBytes];
        out[3] = 24;
        System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, out, 4, 4);
        System.arraycopy(brand.getBytes(StandardCharsets.US_ASCII), 0, out, 8, 4);
        System.arraycopy("isommp42".getBytes(StandardCharsets.US_ASCII), 0, out, 16, 8);
        for (int i = 0; i < payloadBytes; i++) out[24 + i] = (byte) ((i * 31) & 0xff);
        return out;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    private static void testValidation(File root) throws Exception {
        check(Tech2VideoUpload.validReportId(REPORT_ID), "Valid report id");
        check(!Tech2VideoUpload.validReportId(null), "Null report id");
        check(!Tech2VideoUpload.validReportId("OS-0123456789ABCDEF01234567"), "Uppercase rejected");
        check(!Tech2VideoUpload.validReportId("OS-123"), "Short report id rejected");
        check(!Tech2VideoUpload.validReportId("../" + REPORT_ID), "Traversal rejected");

        File valid = new File(root, "screen-1700000000000-00000000-0000-0000-0000-000000000001.mp4");
        Files.write(valid.toPath(), fakeMp4("mp42", 256));
        Tech2VideoUpload.validateClipFile(valid);
        passed++;

        File nonMp4 = new File(root, "not-mp4.mp4");
        Files.write(nonMp4.toPath(), "PK\u0003\u0004not-an-mp4-video".getBytes(StandardCharsets.US_ASCII));
        expectFailure(() -> Tech2VideoUpload.validateClipFile(nonMp4), false, "Non-MP4 rejected");

        File badBrand = new File(root, "bad-brand.mp4");
        Files.write(badBrand.toPath(), fakeMp4("EVIL", 32));
        expectFailure(() -> Tech2VideoUpload.validateClipFile(badBrand), false, "Unknown brand rejected");

        File tooSmall = new File(root, "tiny.mp4");
        Files.write(tooSmall.toPath(), new byte[8]);
        expectFailure(() -> Tech2VideoUpload.validateClipFile(tooSmall), false, "Tiny file rejected");

        File sparseHuge = new File(root, "huge.mp4");
        try (RandomAccessFile raf = new RandomAccessFile(sparseHuge, "rw")) {
            raf.write(fakeMp4("mp42", 16));
            raf.setLength(Tech2VideoUpload.MAX_BYTES + 1L);
        }
        expectFailure(() -> Tech2VideoUpload.validateClipFile(sparseHuge), false, "Over 25 MiB rejected");
        check(sparseHuge.delete(), "Clean up huge sparse test file");
    }

    private static void testLocalReceipts(File root) throws Exception {
        File filesDir = new File(root, "app-files");
        check(filesDir.mkdirs(), "Create files dir");
        long now = Instant.parse("2026-12-24T12:00:00Z").toEpochMilli();

        // Fresh report (<24h)
        String fresh = "{\"report_id\":\"" + REPORT_ID + "\",\"submitted_utc\":\"2026-12-24T10:00:00Z\"}\n";
        Files.write(new File(filesDir, "last-support-upload.json").toPath(), fresh.getBytes(StandardCharsets.UTF_8));
        check(REPORT_ID.equals(Tech2VideoUpload.recentReportId(filesDir, now)), "Recent report id found");

        // Expired report (>24h)
        String old = "{\"report_id\":\"" + REPORT_ID + "\",\"submitted_utc\":\"2026-12-23T11:59:59Z\"}\n";
        Files.write(new File(filesDir, "last-support-upload.json").toPath(), old.getBytes(StandardCharsets.UTF_8));
        check(Tech2VideoUpload.recentReportId(filesDir, now) == null, "Expired report id ignored");

        // Record video receipt & check lookup
        Tech2VideoUpload.Receipt receipt = new Tech2VideoUpload.Receipt(REPORT_ID, "OSV-0123456789abcdef", 1024L, 30, false);
        check(Tech2VideoUpload.attachedVideoId(filesDir, REPORT_ID) == null, "No attached video yet");
        Tech2VideoUpload.recordVideoReceipt(filesDir, receipt, "screen-1700000000000-00000000-0000-0000-0000-000000000001.mp4");
        check("OSV-0123456789abcdef".equals(Tech2VideoUpload.attachedVideoId(filesDir, REPORT_ID)), "Attached video id found");
        check(!Tech2VideoUpload.attachedVideoArchiveOptIn(filesDir, REPORT_ID), "Default receipt is not archive opt-in");
        check(Tech2VideoUpload.attachedVideoId(filesDir, "OS-ffffffffffffffffffffffff") == null, "Different report has no video");

        // Record archive opt-in receipt
        Tech2VideoUpload.Receipt optInReceipt = new Tech2VideoUpload.Receipt(REPORT_ID, "OSV-fedcba9876543210", 2048L, 0, false, true);
        Tech2VideoUpload.recordVideoReceipt(filesDir, optInReceipt, "screen-1700000000000-00000000-0000-0000-0000-000000000002.mp4");
        check("OSV-fedcba9876543210".equals(Tech2VideoUpload.attachedVideoId(filesDir, REPORT_ID)), "Opt-in video id found");
        check(Tech2VideoUpload.attachedVideoArchiveOptIn(filesDir, REPORT_ID), "Opt-in receipt persisted");
    }

    private static void testHttpStreaming(File root) throws Exception {
        byte[] clipBytes = fakeMp4("mp42", 40_000);
        String digest = sha256Hex(clipBytes);
        String videoId = "OSV-" + digest.substring(0, 16);
        File clip = new File(root, "screen-1700000000000-00000000-0000-0000-0000-000000000002.mp4");
        Files.write(clip.toPath(), clipBytes);

        AtomicInteger statusCode = new AtomicInteger(201);
        AtomicReference<String> responseBody = new AtomicReference<>("");
        AtomicReference<String> seenConsent = new AtomicReference<>("");
        AtomicReference<String> seenRetention = new AtomicReference<>("");
        AtomicReference<String> seenContentType = new AtomicReference<>("");
        AtomicReference<String> seenMethod = new AtomicReference<>("");
        AtomicReference<byte[]> seenBytes = new AtomicReference<>(new byte[0]);
        AtomicInteger dropAfterRead = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/support/reports/" + REPORT_ID + "/video", exchange -> {
            seenMethod.set(exchange.getRequestMethod());
            seenConsent.set(exchange.getRequestHeaders().getFirst("X-OpenSAAB-Consent"));
            seenRetention.set(exchange.getRequestHeaders().getFirst("X-OpenSAAB-Retention"));
            seenContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = exchange.getRequestBody()) {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) != -1) buf.write(b, 0, n);
            }
            seenBytes.set(buf.toByteArray());
            if (dropAfterRead.get() != 0) {
                exchange.close();
                return;
            }
            int code = statusCode.get();
            if (code == 302) {
                exchange.getResponseHeaders().add("Location", "https://example.invalid/redirect");
            }
            byte[] reply = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        server.start();
        try {
            URL endpoint = new URL("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/api/support/reports/" + REPORT_ID + "/video");

            // 1. Happy path 201 (default 30-day retention)
            statusCode.set(201);
            responseBody.set("{\"stored\":true,\"report_id\":\"" + REPORT_ID + "\",\"video_id\":\"" + videoId
                    + "\",\"size_bytes\":" + clipBytes.length + ",\"retention_days\":30}");
            Tech2VideoUpload.Receipt r1 = Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection());
            check("POST".equals(seenMethod.get()), "HTTP POST used");
            check("support-video-v1".equals(seenConsent.get()), "Consent header sent");
            check("30-days".equals(seenRetention.get()), "Default retention header sent");
            check("video/mp4".equals(seenContentType.get()), "Content-Type video/mp4 sent");
            check(Arrays.equals(clipBytes, seenBytes.get()), "Streamed bytes identical");
            check(REPORT_ID.equals(r1.reportId) && videoId.equals(r1.videoId)
                    && r1.sizeBytes == clipBytes.length && r1.retentionDays == 30 && !r1.alreadyStored && !r1.archiveOptIn, "Receipt parsed");

            // 1b. Explicit archive opt-in 201
            responseBody.set("{\"stored\":true,\"report_id\":\"" + REPORT_ID + "\",\"video_id\":\"" + videoId
                    + "\",\"size_bytes\":" + clipBytes.length + ",\"retention_days\":0,\"retention_policy\":\"archive_opt_in\",\"archive_opt_in\":true}");
            Tech2VideoUpload.Receipt rOpt = Tech2VideoUpload.send(REPORT_ID, clip, true, (HttpURLConnection) endpoint.openConnection());
            check("archive-opt-in".equals(seenRetention.get()), "Opt-in retention header sent");
            check(rOpt.archiveOptIn && rOpt.retentionDays == 0 && videoId.equals(rOpt.videoId), "Opt-in receipt parsed");

            // 1c. Reject retention_days=0 when archive_opt_in is false
            responseBody.set("{\"stored\":true,\"report_id\":\"" + REPORT_ID + "\",\"video_id\":\"" + videoId
                    + "\",\"size_bytes\":" + clipBytes.length + ",\"retention_days\":0,\"archive_opt_in\":false}");
            expectFailure(() -> Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection()),
                    true, "Zero retention without opt-in rejected");

            // 2. Idempotent retry 201 with already_stored=true
            responseBody.set("{\"stored\":true,\"already_stored\":true,\"report_id\":\"" + REPORT_ID
                    + "\",\"video_id\":\"" + videoId + "\",\"size_bytes\":" + clipBytes.length + ",\"retention_days\":30}");
            Tech2VideoUpload.Receipt r2 = Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection());
            check(r2.alreadyStored && videoId.equals(r2.videoId), "Idempotent receipt parsed");

            // 3. Definitive rejections (receiptUnconfirmed == false)
            int[] definiteRejects = {302, 400, 404, 409, 410, 413, 415, 429};
            for (int code : definiteRejects) {
                statusCode.set(code);
                responseBody.set("{\"detail\":\"rejected\"}");
                expectFailure(() -> Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection()),
                        false, "HTTP " + code + " definite rejection");
            }

            // 4. Server 503 (receiptUnconfirmed == true)
            statusCode.set(503);
            responseBody.set("{\"detail\":\"unavailable\"}");
            expectFailure(() -> Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection()),
                    true, "HTTP 503 unconfirmed");

            // 5. Malformed 201 receipt fails closed (receiptUnconfirmed == true)
            statusCode.set(201);
            responseBody.set("{\"stored\":true,\"report_id\":\"" + REPORT_ID + "\",\"video_id\":\"BAD\",\"size_bytes\":1,\"retention_days\":30}");
            expectFailure(() -> Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection()),
                    true, "Tampered 201 receipt rejected");

            // 6. Dropped connection after streaming (receiptUnconfirmed == true)
            dropAfterRead.set(1);
            expectFailure(() -> Tech2VideoUpload.send(REPORT_ID, clip, (HttpURLConnection) endpoint.openConnection()),
                    true, "Dropped reply marks receipt unconfirmed");
        } finally {
            server.stop(0);
        }
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args[0], "video-upload-tests");
        check(root.mkdirs(), "Create test root");
        testValidation(root);
        testLocalReceipts(root);
        testHttpStreaming(root);
        System.out.println("PASS: Tech2VideoUploadHost (" + passed + " checks)");
    }
}
