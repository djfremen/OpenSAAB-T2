// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.TimeZone;

/** Synthetic marker files only. Encoder validation belongs to the Android caller. */
public final class Tech2VideoHost {
    private static final long START = Instant.parse("2024-02-29T23:59:59.987Z").toEpochMilli();
    private static final String FOLDER = "tech2-screen-videos";
    private static final byte[] MARK = {1, 2, 3};
    private static int passed;

    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
        passed++;
    }

    private interface Attempt { void run() throws IOException; }

    private static void rejected(Attempt attempt, String description) {
        try { attempt.run(); }
        catch (IOException expected) { passed++; return; }
        throw new AssertionError(description);
    }

    private static File marker(File file) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), MARK);
        return file;
    }

    private static void preserved(File file) throws IOException {
        check(Arrays.equals(Files.readAllBytes(file.toPath()), MARK), "Changed synthetic marker");
    }

    private static void timecode() {
        check("ar".equals(Locale.getDefault().getLanguage()), "Alternate locale required");
        check(TimeZone.getDefault().getOffset(START) == 20700000, "Kathmandu time required");
        check(Tech2VideoStore.utc(0).equals("1970-01-01 00:00:00.000 UTC"), "Epoch");
        check(Tech2VideoStore.utc(START).equals("2024-02-29 23:59:59.987 UTC"), "Leap day");
        check(Tech2VideoStore.utc(START + 13).equals("2024-03-01 00:00:00.000 UTC"), "UTC midnight");
        check(Tech2VideoStore.elapsed(0).equals("00:00.000"), "Initial frame");
        check(Tech2VideoStore.elapsed(59999).equals("00:59.999"), "Last millisecond");
        check(Tech2VideoStore.elapsed(60001).equals("01:00.001"), "Minute boundary");
        check(Tech2VideoStore.elapsed(Tech2VideoStore.LIMIT_MS).equals("05:00.000"), "Clip limit");
    }

    private static void staging(File root) throws IOException {
        Tech2VideoStore store = new Tech2VideoStore(root);
        check(store.clips().length == 0 && !root.exists(), "Empty list created storage");
        rejected(() -> store.begin(0), "Accepted malformed timestamp");
        File staged = store.begin(START);
        check(staged.getParentFile().equals(new File(root, FOLDER)) && staged.isFile()
                && staged.length() == 0 && staged.getName().endsWith(".partial"), "Private staging");
        rejected(() -> store.publish(staged, START), "Accepted empty recording");
        marker(staged);
        rejected(() -> store.publish(staged, -1), "Accepted malformed start time");
        preserved(staged);
        store.publish(staged, START + 13);
        File[] clips = store.clips();
        check(!staged.exists() && clips.length == 1, "Publish must consume one staged file");
        check(Tech2VideoStore.label(clips[0]).equals("2024-03-01 00:00:00.000 UTC"), "Actual start time");
        preserved(clips[0]);
        String name = clips[0].getName();
        check(store.shareable(name).equals(clips[0]), "Final clip resolves");
        rejected(() -> store.shareable(null), "Null name");
        rejected(() -> store.shareable("../" + name), "Traversal");
        rejected(() -> store.shareable(clips[0].getPath()), "Absolute path");
        rejected(() -> store.shareable("last-app-crash.json"), "Non-video");
        File ongoing = marker(store.begin(START));
        rejected(() -> store.shareable(ongoing.getName()), "Unfinished video");
        File[] readOnlyList = store.savedClips();
        check(readOnlyList.length == 1 && readOnlyList[0].equals(clips[0]), "Read-only list returned finalized clip");
        preserved(ongoing);
        store.shareable(name);
        preserved(ongoing);
        File link = new File(ongoing.getParent(), ongoing.getName().replace(".partial",".mp4"));
        Files.createSymbolicLink(link.toPath(), ongoing.toPath());
        rejected(() -> store.shareable(link.getName()), "Linked staging file");
        Files.delete(link.toPath());
        rejected(() -> store.shareable(link.getName()), "Missing clip");
        Files.delete(ongoing.toPath());
        rejected(() -> store.publish(staged, START), "Published a missing file");
        File conflict = marker(store.begin(START));
        File occupied = marker(new File(conflict.getParent(), conflict.getName().replace(".partial", ".mp4")));
        rejected(() -> store.publish(conflict, START), "Overwrote existing clip");
        preserved(occupied);
        check(new Tech2VideoStore(root).clips().length == 2 && !conflict.exists(), "Stale staging after restart");
        preserved(clips[0]);
        File blocked = marker(new File(root, "blocked/" + FOLDER));
        Tech2VideoStore broken = new Tech2VideoStore(blocked.getParentFile());
        rejected(() -> broken.begin(START), "Started in unavailable storage");
        rejected(broken::clips, "Unreadable gallery reported as empty");
        preserved(blocked);
    }

    private static void retention(File root) throws IOException {
        Tech2VideoStore store = new Tech2VideoStore(root);
        File folder = new File(root, FOLDER);
        File[] clips = new File[5];
        for (int i = 0; i < clips.length; i++) {
            clips[i] = marker(new File(folder, "screen-" + START + "-00000000-0000-4000-8000-00000000000" + i + ".mp4"));
            check(clips[i].setLastModified(START), "Could not set common modification time");
        }
        File[] latest = {clips[4], clips[3], clips[2]};
        check(Arrays.equals(store.clips(), latest), "Newest three retained with deterministic tie break");
        check(!clips[0].exists() && !clips[1].exists(), "Old files still present");
        File incomplete = marker(store.begin(START));
        check(Arrays.equals(store.clips(), latest) && !incomplete.exists(), "Interrupted capture evicted a clip");
        File fresh = marker(store.begin(START));
        check(fresh.setLastModified(START - 10000), "Could not simulate wall clock rollback");
        store.publish(fresh, START - 10000);
        File[] kept = store.clips();
        check(kept.length == 3 && kept[0].equals(latest[0]) && kept[1].equals(latest[1])
                && !latest[2].exists() && kept[2].getName().startsWith("screen-" + (START - 10000) + "-"),
                "Clock rollback discarded newly published clip");
        store.delete(kept[1]);
        check(Arrays.equals(store.clips(), new File[]{kept[0], kept[2]}), "Deleted wrong clip");
        rejected(() -> store.delete(kept[1]), "Repeated delete claimed success");
    }

    private static void boundaries(File root) throws IOException {
        Tech2VideoStore store = new Tech2VideoStore(root);
        File staged = marker(store.begin(START));
        File folder = staged.getParentFile();
        String name = staged.getName().replace(".partial", ".mp4");
        File foreign = marker(new File(root, "physical-tech2/" + staged.getName()));
        rejected(() -> store.publish(foreign, START), "Published outside staging directory");
        rejected(() -> store.delete(staged), "Gallery deleted active staging");
        File[] protectedFiles = {foreign, marker(new File(root, "physical-tech2/" + name)),
                marker(new File(root, "physical-tech2/timings/attempt.txt")),
                marker(new File(root, "physical-tech2/exchanges/attempt.osrs")),
                marker(new File(root, "physical-tech2/snapshot.bin")), marker(new File(folder, "other.mp4")),
                marker(new File(folder, name + ".bak")), marker(new File(folder, "unrelated.partial"))};
        for (File f : protectedFiles) rejected(() -> store.delete(f), "Accepted foreign filename or path");
        try { Tech2VideoStore.label(staged); throw new AssertionError("Labeled a partial recording"); }
        catch (IllegalArgumentException expected) { passed++; }
        store.publish(staged, START);
        File[] clips = store.clips();
        check(clips.length == 1 && clips[0].getName().equals(name), "Foreign files listed");
        store.delete(clips[0]);
        check(store.clips().length == 0, "Gallery not empty");
        for (File f : protectedFiles) preserved(f);
    }

    public static void main(String[] args) throws IOException {
        timecode();
        staging(new File(args[0], "stage"));
        retention(new File(args[0], "retain"));
        boundaries(new File(args[0], "separation"));
        System.out.println("PASS " + passed + " video timecode, private storage and deletion checks. No media encoder used.");
    }
}
