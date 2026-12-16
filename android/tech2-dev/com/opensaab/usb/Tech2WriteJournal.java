// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

/** Atomic, fsync'd pre-erase backup and crash-recovery journal for physical Tech 2 writes. */
final class Tech2WriteJournal {
    static final int SSA_LEN = 714;
    final File root;
    final File backupsDir;
    final File journalFile;

    static final class Record {
        final String mode;
        final String phase;
        final String backupFile;
        final String preEraseSha256;
        final String targetSha256;
        final String targetFile;
        final String updatedUtc;

        Record(String mode, String phase, String backupFile, String preEraseSha256,
                String targetSha256, String targetFile, String updatedUtc) {
            this.mode = mode;
            this.phase = phase;
            this.backupFile = backupFile;
            this.preEraseSha256 = preEraseSha256;
            this.targetSha256 = targetSha256;
            this.targetFile = targetFile;
            this.updatedUtc = updatedUtc;
        }
    }

    Tech2WriteJournal(File root) {
        this.root = root;
        this.backupsDir = new File(root, "backups");
        this.journalFile = new File(root, "write-journal.properties");
    }

    boolean active() {
        return journalFile.isFile();
    }

    Record load() {
        if (!journalFile.isFile()) return null;
        try {
            Properties p = new Properties();
            try (java.io.InputStream in = Files.newInputStream(journalFile.toPath())) {
                p.load(in);
            }
            String backup = p.getProperty("backup_file", "");
            if (backup.isEmpty()) return null;
            return new Record(
                    p.getProperty("mode", "unknown"),
                    p.getProperty("phase", "erase_armed"),
                    backup,
                    p.getProperty("pre_erase_sha256", ""),
                    p.getProperty("target_sha256", ""),
                    p.getProperty("target_file", ""),
                    p.getProperty("updated_utc", ""));
        } catch (IOException ignored) {
            return null;
        }
    }

    /** Atomically fsync pre-erase backup + target snapshot + erase_armed journal BEFORE 0x87. */
    Record armErase(String mode, byte[] preErase, byte[] target) throws IOException {
        if (preErase == null || preErase.length != SSA_LEN || target == null || target.length != SSA_LEN) {
            throw new IOException("Backup requires exact 714-byte SSA blocks");
        }
        if (!backupsDir.isDirectory() && !backupsDir.mkdirs()) {
            throw new IOException("Cannot create private backup directory");
        }
        String preHash = sha256(preErase);
        String tgtHash = sha256(target);
        String stamp = Instant.now().toString().replace(":", "").replace(".", "");
        String backupName = "backup-" + stamp + "-" + preHash.substring(0, 8) + ".bin";
        String targetName = "target-" + stamp + "-" + tgtHash.substring(0, 8) + ".bin";
        File backupFile = new File(backupsDir, backupName);
        File targetFile = new File(backupsDir, targetName);
        writeFsync(backupFile, preErase);
        writeFsync(targetFile, target);
        // Re-read and verify backup bytes on disk before returning.
        byte[] verified = Files.readAllBytes(backupFile.toPath());
        if (!Arrays.equals(verified, preErase)) {
            throw new IOException("Backup verification readback failed");
        }
        Record rec = new Record(mode, "erase_armed", backupName, preHash, tgtHash, targetName, Instant.now().toString());
        saveRecord(rec);
        return rec;
    }

    void advance(Record rec, String phase) throws IOException {
        if (rec == null) return;
        saveRecord(new Record(rec.mode, phase, rec.backupFile, rec.preEraseSha256,
                rec.targetSha256, rec.targetFile, Instant.now().toString()));
    }

    void clear() throws IOException {
        if (journalFile.isFile() && !journalFile.delete()) {
            throw new IOException("Could not clear write recovery journal");
        }
    }

    byte[] loadBackupBytes(Record rec) throws IOException {
        if (rec == null || rec.backupFile == null || rec.backupFile.isEmpty()) {
            throw new IOException("No backup record");
        }
        File f = new File(backupsDir, rec.backupFile);
        if (!f.isFile()) throw new IOException("Backup file missing");
        byte[] bytes = Files.readAllBytes(f.toPath());
        if (bytes.length != SSA_LEN) throw new IOException("Backup file size invalid");
        if (!rec.preEraseSha256.isEmpty() && !sha256(bytes).equals(rec.preEraseSha256)) {
            throw new IOException("Backup SHA-256 mismatch");
        }
        return bytes;
    }

    byte[] loadTargetBytes(Record rec) {
        if (rec == null || rec.targetFile == null || rec.targetFile.isEmpty()) return null;
        try {
            File f = new File(backupsDir, rec.targetFile);
            if (!f.isFile()) return null;
            byte[] bytes = Files.readAllBytes(f.toPath());
            if (bytes.length != SSA_LEN) return null;
            if (!rec.targetSha256.isEmpty() && !sha256(bytes).equals(rec.targetSha256)) return null;
            return bytes;
        } catch (IOException ignored) {
            return null;
        }
    }

    private void saveRecord(Record rec) throws IOException {
        if (!root.isDirectory() && !root.mkdirs()) {
            throw new IOException("Cannot create private recovery directory");
        }
        String text = "mode=" + rec.mode + "\n"
                + "phase=" + rec.phase + "\n"
                + "backup_file=" + rec.backupFile + "\n"
                + "pre_erase_sha256=" + rec.preEraseSha256 + "\n"
                + "target_sha256=" + rec.targetSha256 + "\n"
                + "target_file=" + rec.targetFile + "\n"
                + "updated_utc=" + rec.updatedUtc + "\n";
        writeFsync(journalFile, text.getBytes(StandardCharsets.UTF_8));
    }

    static void writeFsync(File target, byte[] bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent);
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
            out.getFD().sync();
        }
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveErr) {
            tmp.delete();
            throw moveErr;
        }
        if (parent != null) {
            try (FileChannel dir = FileChannel.open(parent.toPath(), StandardOpenOption.READ)) {
                dir.force(true);
            }
        }
    }

    static String sha256(byte[] bytes) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 255));
            return sb.toString();
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }
}
