// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.UUID;

/** Dedicated to private UI video. No snapshots, serial recordings or reports live here. */
final class Tech2VideoStore {
    static final long LIMIT_MS = 300_000L;
    static final int KEEP = 3;
    private static final long RESERVE = 96L * 1024 * 1024;
    private static final String STEM = "screen-[0-9]{13}-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final DateTimeFormatter UTC = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss.SSS", Locale.ROOT).withZone(ZoneOffset.UTC);
    private final File folder;

    Tech2VideoStore(File noBackup) { folder = new File(noBackup, "tech2-screen-videos"); }

    static String utc(long epochMs) { return UTC.format(Instant.ofEpochMilli(epochMs)) + " UTC"; }

    static String elapsed(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d.%03d", ms/60000, ms/1000%60, ms%1000);
    }

    static String label(File clip) {
        if (!clip.getName().matches(STEM + "\\.mp4")) throw new IllegalArgumentException();
        return utc(Long.parseLong(clip.getName().substring(7,20)));
    }

    private File[] list(String extension) throws IOException {
        if (!folder.exists()) return new File[0];
        File[] files = folder.listFiles(f -> f.isFile() && f.getName().matches(STEM + extension));
        if (files == null) throw new IOException();
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed()
                .thenComparing(File::getName, Comparator.reverseOrder()));
        return files;
    }

    // Called on the single video queue only when no capture is in progress.
    File[] clips() throws IOException {
        for (File stale : list("\\.partial")) if (!stale.delete()) throw new IOException();
        File[] saved = list("\\.mp4");
        for (int i = KEEP; i < saved.length; i++) if (!saved[i].delete()) throw new IOException();
        return Arrays.copyOf(saved, Math.min(saved.length, KEEP));
    }

    // Read-only finalized clip listing. Safe even if another thread is recording a .partial file.
    File[] savedClips() throws IOException {
        File[] saved = list("\\.mp4");
        return Arrays.copyOf(saved, Math.min(saved.length, KEEP));
    }

    File begin(long epochMs) throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException();
        clips();
        if (folder.getUsableSpace() < RESERVE) throw new IOException();
        File pending = new File(folder, "screen-" + epochMs + "-" + UUID.randomUUID() + ".partial");
        if (!pending.getName().matches(STEM + "\\.partial") || !pending.createNewFile()) throw new IOException();
        return pending;
    }

    // The caller validates the closed MP4 first. Preserve previous clips on encode failure.
    void publish(File pending, long startMs) throws IOException {
        if (!folder.equals(pending.getParentFile()) || !pending.getName().matches(STEM + "\\.partial")
                || !pending.isFile() || pending.length() == 0) throw new IOException();
        File clip = new File(folder, "screen-" + startMs + pending.getName().substring(20).replace(".partial", ".mp4"));
        if (!clip.getName().matches(STEM + "\\.mp4") || clip.exists() || !pending.renameTo(clip))
            throw new IOException();
        File[] saved = list("\\.mp4");
        int kept = 1;
        for (File f : saved) if (!f.equals(clip) && ++kept > KEEP && !f.delete()) throw new IOException();
    }

    // Read-only lookup. Do not run clips() here, as another recording may be in progress.
    File shareable(String name) throws IOException {
        if (name == null || !name.matches(STEM + "\\.mp4")) throw new IOException();
        File file = new File(folder, name);
        if (!file.isFile() || file.length() == 0
                || !new File(folder.getCanonicalFile(), name).equals(file.getCanonicalFile()))
            throw new IOException();
        return file;
    }

    void delete(File clip) throws IOException {
        if (!folder.equals(clip.getParentFile()) || !clip.getName().matches(STEM + "\\.mp4")
                || !clip.isFile() || !clip.delete()) throw new IOException();
    }
}
