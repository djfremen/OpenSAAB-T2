// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * One explicitly consented Direct USB attempt. Only the UART endpoints are tapped.
 * RX retains the adapter status prefix for offline decoding. TX retains the requested
 * bytes and actual USB result, which may be short. Never log or display the buffers.
 */
final class Tech2Exchange {
    private static final int MAGIC = 0x4f535253; // OSRS v1, big endian
    private static final int LIMIT = 512 * 1024, KEEP = 5;
    private static final int TRAILER = 16, HASH = 32, RECORD = 14;
    private static final String UUID_PATTERN = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private ByteBuffer data;
    private String id;
    private long start;
    private int records;
    private boolean truncated;

    void enable(String version, Tech2Cable adapter, String attemptId) {
        if (id != null || attemptId == null || !attemptId.matches(UUID_PATTERN)
                || version == null || !version.matches("0\\.3\\.0-dev\\.(?:serial\\.(?:[89]|10)|(?:slim|writeback|ch340)\\.[1-9][0-9]?)|0\\.[3-9]\\.\\d+(?:-beta\\.[1-9][0-9]?)?")) return;
        UUID uuid = UUID.fromString(attemptId);
        byte[] token = version.getBytes(StandardCharsets.US_ASCII);
        id = attemptId;
        data = ByteBuffer.allocate(LIMIT);
        start = System.nanoTime();
        data.putInt(MAGIC).put((byte)1).put((byte)adapter.recordingId);
        data.putLong(System.currentTimeMillis()).putLong(uuid.getMostSignificantBits())
            .putLong(uuid.getLeastSignificantBits()).put((byte)token.length).put(token);
    }

    boolean enabled() { return data != null; }
    boolean truncated() { return truncated; }

    private long elapsed() { return TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start); }
    void tx(byte[] command, int result) { append(1, command, result, command.length); }
    void rx(byte[] packet, int result) { append(2, packet, result, Math.max(result, 0)); }

    private void append(int type, byte[] bytes, int result, int n) {
        if (data == null || truncated) return;
        if (n > bytes.length || n > 64 || result > n || data.remaining() < RECORD + n + TRAILER + HASH) {
            truncated = true;
            return;
        }
        data.put((byte)type).putLong(elapsed()).putInt(result).put((byte)n).put(bytes, 0, n);
        records++;
    }

    private static byte[] digest(byte[] bytes, int length) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(bytes, 0, length);
            return sha.digest();
        } catch (NoSuchAlgorithmException unavailable) { throw new IOException(); }
    }

    private static File[] list(File dir, boolean pending) throws IOException {
        String suffix = pending ? "\\.partial" : "\\.osrs";
        File[] files = dir.listFiles(f -> f.isFile() && f.getName().matches(UUID_PATTERN + suffix));
        if (files == null) throw new IOException();
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return files;
    }

    private static void remove(File[] files, int keep) throws IOException {
        for (int i = keep; i < files.length; i++) if (!files[i].delete()) throw new IOException();
    }

    // Run only after release/delivery, on the dedicated private history queue.
    boolean save(File root, Tech2Read job, boolean delivered) throws IOException {
        if (data == null) return false;
        try {
            if (job.route != Tech2Read.Route.USB || job.simulated || !id.equals(job.trace.id()))
                throw new IOException();
            int flags = (job.cancelled() ? 1 : 0) | (job.exited ? 2 : 0) | (job.released ? 4 : 0)
                    | (delivered ? 8 : 0) | (truncated ? 16 : 0) | (job.error != null ? 32 : 0)
                    | (job.sent ? 64 : 0);
            data.put((byte)0).putLong(elapsed()).put((byte)flags).putShort((short)job.received).putInt(records);
            data.put(digest(data.array(), data.position()));
            synchronized (Tech2Exchange.class) {
                File dir = new File(root, "exchanges");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
                remove(list(dir, true), 0);
                File dest = new File(dir, id + ".osrs"), tmp = new File(dir, id + ".partial");
                if (dest.exists() || !tmp.createNewFile()) throw new IOException();
                try {
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        out.write(data.array(), 0, data.position());
                        out.getFD().sync();
                    }
                    remove(list(dir, false), KEEP - 1);
                    if (!tmp.renameTo(dest)) throw new IOException();
                } finally {
                    if (tmp.exists() && !tmp.delete()) throw new IOException();
                }
            }
            return true;
        } finally {
            Arrays.fill(data.array(), (byte)0);
            data = null;
        }
    }

    static synchronized void clear(File root) throws IOException {
        File dir = new File(root, "exchanges");
        if (!dir.isDirectory()) return;
        remove(list(dir, true), 0);
        remove(list(dir, false), 0);
    }

    static synchronized String history(File root) throws IOException {
        File dir = new File(root, "exchanges");
        if (!dir.isDirectory()) return "";
        remove(list(dir, true), 0);
        File[] recent = list(dir, false);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < Math.min(KEEP, recent.length); i++) {
            if (i != 0) text.append("\n\n");
            try { text.append(summary(recent[i])); }
            catch (IOException | RuntimeException bad) { text.append("Damaged or unsupported recording"); }
        }
        return text.toString();
    }

    // Only fixed values, validated metadata and a random attempt reference may reach the UI.
    private static String summary(File f) throws IOException {
        long length = f.length();
        if (length < 31 + TRAILER + HASH || length > LIMIT) throw new IOException();
        byte[] bytes = new byte[(int)length];
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
            in.readFully(bytes);
            int end = bytes.length - HASH;
            if (in.read() != -1 || !MessageDigest.isEqual(digest(bytes, end),
                    Arrays.copyOfRange(bytes, end, bytes.length))) throw new IOException();
            ByteBuffer b = ByteBuffer.wrap(bytes);
            if (b.getInt() != MAGIC || b.get() != 1) throw new IOException();
            Tech2Cable profile = Tech2Cable.recorded(b.get() & 255);
            long when = b.getLong();
            String ref = new UUID(b.getLong(), b.getLong()).toString();
            if (profile == null || !f.getName().equals(ref + ".osrs")) throw new IOException();
            int len = b.get() & 255;
            if (b.position() + len > end - TRAILER) throw new IOException();
            String version = new String(bytes, b.position(), len, StandardCharsets.US_ASCII);
            if (!version.matches("0\\.3\\.0-dev\\.(?:serial\\.(?:[1-9]|10)|(?:slim|writeback|ch340)\\.[1-9][0-9]?)|0\\.[3-9]\\.\\d+(?:-beta\\.[1-9][0-9]?)?")) throw new IOException();
            b.position(end - TRAILER);
            if (b.get() != 0) throw new IOException();
            long micros = b.getLong();
            int flags = b.get() & 255, count = b.getShort() & 65535, total = b.getInt();
            if (micros < 0 || count > 714 || total < 0 || total > LIMIT / RECORD) throw new IOException();
            return Instant.ofEpochMilli(when).toString() + " · " + ref.substring(0,8) + "\n"
                    + profile.shortName + " · " + version + "\n"
                    + total + " transfers · " + count + "/714 validated\n"
                    + ((flags & 16) != 0 ? "Recording truncated" : (flags & 1) != 0 ? "Cancelled" :
                       (flags & 8) != 0 ? "Read saved" : "Read incomplete")
                    + ((flags & 2) != 0 ? " · Exit ACK" : " · Exit unconfirmed")
                    + ((flags & 4) != 0 ? " · Closed" : " · Release unconfirmed");
        } finally { Arrays.fill(bytes, (byte)0); }
    }
}
