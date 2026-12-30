// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explicit, bounded, streamed HTTPS upload for a private in-app MP4 recording. */
public final class Tech2VideoUpload {
    public static final String ENDPOINT_PREFIX = "https://www.opensaab.com/api/support/reports/";
    public static final long MAX_BYTES = 25L * 1024L * 1024L;
    public static final long WINDOW_MS = 24L * 60L * 60L * 1000L;
    public static final int RETENTION_DAYS = 30;
    static final String CONSENT_HEADER = "support-video-v1";
    static final String RETENTION_HEADER = "X-OpenSAAB-Retention";
    static final String RETENTION_DEFAULT = "30-days";
    static final String RETENTION_ARCHIVE_OPT_IN = "archive-opt-in";
    static final String RECEIPT_FILE = "last-support-video-upload.json";
    private static final String REPORT_RECEIPT_FILE = "last-support-upload.json";
    private static final long MAX_CLOCK_SKEW_MS = 5L * 60L * 1000L;
    private static final Set<String> MP4_BRANDS = new HashSet<>(
            Arrays.asList("isom", "iso2", "mp41", "mp42", "avc1", "M4V "));
    private static final Pattern REPORT_ID_RE = Pattern.compile("OS-[a-f0-9]{24}");
    private static final Pattern VIDEO_ID_RE = Pattern.compile("OSV-[a-f0-9]{16}");
    private static final Pattern CLIP_NAME_RE = Pattern.compile(
            "screen-[0-9]{13}-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.mp4");

    public static final class UploadFailure extends IOException {
        private static final long serialVersionUID = 1L;
        public final boolean receiptUnconfirmed;
        UploadFailure(boolean uncertain, String message) {
            super(message);
            receiptUnconfirmed = uncertain;
        }
    }

    public static final class Receipt {
        public final String reportId;
        public final String videoId;
        public final long sizeBytes;
        public final int retentionDays;
        public final boolean alreadyStored;
        public final boolean archiveOptIn;

        Receipt(String reportId, String videoId, long sizeBytes, int retentionDays, boolean alreadyStored) {
            this(reportId, videoId, sizeBytes, retentionDays, alreadyStored, false);
        }

        Receipt(String reportId, String videoId, long sizeBytes, int retentionDays, boolean alreadyStored, boolean archiveOptIn) {
            this.reportId = reportId;
            this.videoId = videoId;
            this.sizeBytes = sizeBytes;
            this.retentionDays = retentionDays;
            this.alreadyStored = alreadyStored;
            this.archiveOptIn = archiveOptIn;
        }
    }

    public static boolean validReportId(String reportId) {
        return reportId != null && REPORT_ID_RE.matcher(reportId).matches();
    }

    public static boolean validVideoId(String videoId) {
        return videoId != null && VIDEO_ID_RE.matcher(videoId).matches();
    }

    public static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        long kb = Math.max(1L, (bytes + 1023L) / 1024L);
        return kb + " KB";
    }

    public static void validateClipFile(File clip) throws UploadFailure {
        if (clip == null || !clip.isFile()) {
            throw new UploadFailure(false, "The selected video is no longer available.");
        }
        long length = clip.length();
        if (length < 12L) {
            throw new UploadFailure(false, "This video file is empty or incomplete.");
        }
        if (length > MAX_BYTES) {
            throw new UploadFailure(false, "This video is larger than the 25 MiB upload limit. Record a shorter clip or share it manually.");
        }
        byte[] header = new byte[12];
        try (InputStream in = new FileInputStream(clip)) {
            int offset = 0;
            while (offset < header.length) {
                int n = in.read(header, offset, header.length - offset);
                if (n < 0) break;
                offset += n;
            }
            if (offset < 12) {
                throw new UploadFailure(false, "This file is not a valid MP4 video.");
            }
        } catch (UploadFailure failure) {
            throw failure;
        } catch (IOException error) {
            throw new UploadFailure(false, "Could not read the selected video.");
        }
        String box = new String(header, 4, 4, StandardCharsets.US_ASCII);
        String brand = new String(header, 8, 4, StandardCharsets.US_ASCII);
        if (!"ftyp".equals(box) || !MP4_BRANDS.contains(brand)) {
            throw new UploadFailure(false, "This file is not a valid MP4 video.");
        }
    }

    public static Receipt send(String reportId, File clip) throws IOException {
        return send(reportId, clip, false);
    }

    public static Receipt send(String reportId, File clip, boolean archiveOptIn) throws IOException {
        if (!validReportId(reportId)) {
            throw new UploadFailure(false, "Invalid support report number.");
        }
        validateClipFile(clip);
        HttpURLConnection connection = (HttpURLConnection) new URL(ENDPOINT_PREFIX + reportId + "/video").openConnection();
        return send(reportId, clip, archiveOptIn, connection);
    }

    static Receipt send(String reportId, File clip, HttpURLConnection connection) throws IOException {
        return send(reportId, clip, false, connection);
    }

    static Receipt send(String reportId, File clip, boolean archiveOptIn, HttpURLConnection connection) throws IOException {
        if (!validReportId(reportId)) {
            throw new UploadFailure(false, "Invalid support report number.");
        }
        validateClipFile(clip);
        long length = clip.length();
        boolean transmissionAttempted = false;
        try {
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(120000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "video/mp4");
            connection.setRequestProperty("X-OpenSAAB-Consent", CONSENT_HEADER);
            connection.setRequestProperty(RETENTION_HEADER, archiveOptIn ? RETENTION_ARCHIVE_OPT_IN : RETENTION_DEFAULT);
            connection.setFixedLengthStreamingMode(length);
            transmissionAttempted = true;
            try (InputStream in = new FileInputStream(clip);
                 OutputStream out = connection.getOutputStream()) {
                byte[] buffer = new byte[16384];
                long remaining = length;
                while (remaining > 0L) {
                    int toRead = (int) Math.min(buffer.length, remaining);
                    int n = in.read(buffer, 0, toRead);
                    if (n < 0) {
                        throw new UploadFailure(true, "The video changed while uploading. Keep your local copy and try again.");
                    }
                    out.write(buffer, 0, n);
                    remaining -= n;
                }
                if (in.read() != -1) {
                    throw new UploadFailure(true, "The video changed while uploading. Keep your local copy and try again.");
                }
                out.flush();
            }
            int status = connection.getResponseCode();
            if (status != 201) {
                if (status == 404) {
                    throw new UploadFailure(false, "The server could not find that report number. Send a new report first.");
                }
                if (status == 409) {
                    throw new UploadFailure(false, "A video is already attached to this report.");
                }
                if (status == 410) {
                    throw new UploadFailure(false, "The 24-hour window to attach a video to this report has closed. Send a new report first.");
                }
                if (status == 413) {
                    throw new UploadFailure(false, "This video is larger than the 25 MiB upload limit. Record a shorter clip or share it manually.");
                }
                if (status == 415) {
                    throw new UploadFailure(false, "The server did not accept this video format.");
                }
                if (status == 429) {
                    throw new UploadFailure(false, "The server rejected this upload because of its video upload limit. Retry explicitly later.");
                }
                if (status == 400 || (status >= 300 && status < 400)) {
                    throw new UploadFailure(false, "The server did not accept this video upload. Keep your local copy or share it manually.");
                }
                throw new UploadFailure(true, "OpenSAAB could not confirm video storage. Your clip is kept locally; retry only by explicit choice.");
            }
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[1024];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (reply.size() + n > 4096) {
                        throw new UploadFailure(true, "Unexpected server reply; your local video is kept.");
                    }
                    reply.write(buffer, 0, n);
                }
            }
            return parseReceipt(new String(reply.toByteArray(), StandardCharsets.UTF_8), reportId, length);
        } catch (UploadFailure failure) {
            throw failure;
        } catch (UnknownHostException | ConnectException failure) {
            throw new UploadFailure(false, "Could not connect to OpenSAAB. Check your internet connection.");
        } catch (IOException failure) {
            throw new UploadFailure(transmissionAttempted, transmissionAttempted
                    ? "The server may have received the video. Keep your local copy; retry only by explicit choice."
                    : "The upload could not start. Keep your local video and retry explicitly.");
        } finally {
            connection.disconnect();
        }
    }

    private static Receipt parseReceipt(String json, String expectedReportId, long expectedSize) throws UploadFailure {
        Boolean stored = jsonBoolean(json, "stored");
        String rid = jsonString(json, "report_id");
        String vid = jsonString(json, "video_id");
        Long size = jsonLong(json, "size_bytes");
        Long retention = jsonLong(json, "retention_days");
        Boolean already = jsonBoolean(json, "already_stored");
        boolean optIn = Boolean.TRUE.equals(jsonBoolean(json, "archive_opt_in"));
        boolean validRetention = optIn
                ? (retention != null && retention.longValue() == 0L)
                : (retention != null && retention.longValue() > 0L && retention.longValue() <= 365L);
        if (!Boolean.TRUE.equals(stored)
                || !expectedReportId.equals(rid)
                || !validVideoId(vid)
                || size == null || size.longValue() != expectedSize
                || !validRetention) {
            throw new UploadFailure(true, "Video storage was not confirmed. Keep your local clip and try again.");
        }
        return new Receipt(rid, vid, size.longValue(), retention.intValue(), Boolean.TRUE.equals(already), optIn);
    }

    public static String recentReportId(File filesDir, long nowEpochMs) {
        if (filesDir == null) return null;
        File file = new File(filesDir, REPORT_RECEIPT_FILE);
        if (!file.isFile() || file.length() > 8192L) return null;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String rid = jsonString(text, "report_id");
            String submitted = jsonString(text, "submitted_utc");
            if (!validReportId(rid) || submitted == null) return null;
            long submittedMs = Instant.parse(submitted).toEpochMilli();
            long age = nowEpochMs - submittedMs;
            if (age < -MAX_CLOCK_SKEW_MS || age > WINDOW_MS) return null;
            return rid;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String attachedVideoId(File filesDir, String reportId) {
        if (filesDir == null || !validReportId(reportId)) return null;
        File file = new File(filesDir, RECEIPT_FILE);
        if (!file.isFile() || file.length() > 4096L) return null;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String rid = jsonString(text, "report_id");
            String vid = jsonString(text, "video_id");
            return reportId.equals(rid) && validVideoId(vid) ? vid : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static boolean attachedVideoArchiveOptIn(File filesDir, String reportId) {
        if (filesDir == null || !validReportId(reportId)) return false;
        File file = new File(filesDir, RECEIPT_FILE);
        if (!file.isFile() || file.length() > 4096L) return false;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String rid = jsonString(text, "report_id");
            return reportId.equals(rid) && Boolean.TRUE.equals(jsonBoolean(text, "archive_opt_in"));
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void recordVideoReceipt(File filesDir, Receipt receipt, String clipName) throws IOException {
        if (filesDir == null || receipt == null || !validReportId(receipt.reportId) || !validVideoId(receipt.videoId)) {
            throw new IOException("Invalid video receipt");
        }
        String safeClip = (clipName != null && CLIP_NAME_RE.matcher(clipName).matches()) ? clipName : "";
        StringBuilder json = new StringBuilder();
        json.append("{\"report_id\":\"").append(receipt.reportId)
                .append("\",\"video_id\":\"").append(receipt.videoId)
                .append("\",\"size_bytes\":").append(receipt.sizeBytes)
                .append(",\"retention_days\":").append(receipt.retentionDays)
                .append(",\"archive_opt_in\":").append(receipt.archiveOptIn)
                .append(",\"uploaded_utc\":\"").append(Instant.now().toString()).append("\"");
        if (!safeClip.isEmpty()) {
            json.append(",\"clip_name\":\"").append(safeClip).append("\"");
        }
        json.append("}\n");
        if (!filesDir.isDirectory() && !filesDir.mkdirs()) {
            throw new IOException("Could not create storage directory");
        }
        File target = new File(filesDir, RECEIPT_FILE);
        File tmp = new File(filesDir, RECEIPT_FILE + ".tmp");
        Files.write(tmp.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"\\\\]{1,128})\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static Long jsonLong(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*([0-9]{1,18})(?=[\\s,}])").matcher(json);
        if (!m.find()) return null;
        try {
            return Long.valueOf(m.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Boolean jsonBoolean(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)(?=[\\s,}])").matcher(json);
        return m.find() ? Boolean.valueOf(m.group(1)) : null;
    }

    private Tech2VideoUpload() {}
}
