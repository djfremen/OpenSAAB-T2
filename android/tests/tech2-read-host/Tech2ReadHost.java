// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Runs the actual dev reader and JNI on a single host thread, without Android or USB. */
public final class Tech2ReadHost {
    private enum Test { STOP_400, RECOVERY, LATE_STOP, STALE_SELECTION, FRESH_READ }
    private enum Gate { CONFIRM, DISCONNECT, EXPIRE }

    private static void check(boolean ok, String stage) {
        if (!ok) throw new AssertionError(stage);
    }

    private static String reference() throws Exception {
        byte[] source = new byte[714];
        for (int i = 0; i < source.length; i++) source[i] = (byte)(37 * i + 13);
        return digest(source);
    }

    private static String digest(byte[] source) throws Exception {
        StringBuilder result = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(source)) {
            result.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        }
        return result.toString();
    }

    private static final class ShortReads extends ByteArrayInputStream {
        boolean closed;
        ShortReads(byte[] bytes) { super(bytes); }
        @Override public int read(byte[] buffer, int off, int len) {
            return super.read(buffer, off, Math.min(len, 11));
        }
        @Override public void close() { closed = true; }
    }

    private static void checkImageSizes() throws Exception {
        for (int size : new int[]{0, 713, 715, 1428}) {
            try (ShortReads in = new ShortReads(new byte[size])) {
                try {
                    Tech2Simulation.Image.load(in).clear();
                    throw new AssertionError("accepted wrong image length");
                } catch (IOException expected) {
                    check(!in.closed, "closed rejected input stream");
                    check(in.available() == Math.max(0, size - 715), "unbounded image read");
                }
            }
        }
    }

    private static void checkImage(boolean keyspan, File store, Tech2Simulation.Image image,
                                   String expected) throws Exception {
        Tech2Simulation port = new Tech2Simulation(keyspan, image);
        image.clear();
        image.clear();
        try {
            new Tech2Simulation(keyspan, image).close();
            throw new AssertionError("reused a cleared image");
        } catch (IllegalStateException cleared) {
            // A previously started read must retain only its own snapshot.
        }
        Tech2Read job = new Tech2Read(Tech2Read.Route.SIM, keyspan);
        Tech2Console console = new Tech2Console();
        job.trace.monitor = console::event;
        job.run(port, store, (n, fixture) -> {
            check(fixture && !store.exists(), "simulation wrote to storage");
        });
        check(job.simulated && job.released && job.exited && job.error == null, "simulation failed");
        check(job.deliver(true) && expected.equals(job.digest), "simulation image mismatch");
        String text = console.text(240);
        int full = text.indexOf("714/714 bytes");
        check(full >= 0 && text.indexOf("Exit acknowledged") > full &&
                text.indexOf("Transport closed") > text.indexOf("Exit acknowledged"),
                "missing simulation progress or cleanup");
        check(!job.trace.enabled() && !job.exchange.enabled() && !text.contains(job.digest),
                "simulation console leaked data or enabled history");
        check(!job.deliver(true) && job.status == null && !store.exists(), "simulation delivery");
        port.close(); // A second close after the reader releases the port must be safe.
    }

    private static void checkInjectionAndReset(boolean keyspan, File store, String initial) throws Exception {
        byte[] input = new byte[714];
        for (int i = 0; i < input.length; i++) input[i] = (byte)(i * 7 + i / 256 + 51);
        String expected = digest(input);
        check(!expected.equals(initial), "image test data was not distinct");
        Tech2Simulation.Image image;
        try (ShortReads in = new ShortReads(input)) {
            image = Tech2Simulation.Image.load(in);
            check(!in.closed, "closed caller's image stream");
        }
        Arrays.fill(input, (byte)0);
        checkImage(keyspan, store, image, expected);
        checkImage(keyspan, store, Tech2Simulation.Image.initial(), initial);
    }

    private static void checkGate(Gate gate, boolean keyspan, File store, String expected) throws Exception {
        Tech2Read job = gate == Gate.EXPIRE
                ? new Tech2Read(Tech2Read.Route.SIM, keyspan, 50)
                : new Tech2Read(Tech2Read.Route.SIM, keyspan);
        job.connectFirst = true;
        check(!job.waitingForRead() && !job.allowRead(), "accepted consent before opening");
        CountDownLatch connected = new CountDownLatch(1);
        FutureTask<Void> task = new FutureTask<>(() -> {
            job.run(new Tech2Simulation(keyspan), store, (n, fixture) -> {
                if (connected.getCount() > 0) {
                    check(fixture && n == 0 && job.waitingForRead() && !job.sent, "missing idle phase");
                    connected.countDown();
                } else {
                    check(gate == Gate.CONFIRM && !job.waitingForRead(), "advanced before confirmation");
                }
            });
            return null;
        });
        Thread worker = new Thread(task, "SimulatedConnection");
        worker.setDaemon(true);
        worker.start();
        try {
            check(connected.await(2, TimeUnit.SECONDS), "no connection callback");
            if (gate != Gate.EXPIRE) {
                check(job.waitingForRead() && !job.sent, "read started automatically");
                if (gate == Gate.CONFIRM) check(job.allowRead(), "confirmation rejected");
                else job.cancel();
                check(!job.waitingForRead() && !job.allowRead(), "duplicate consent");
            }
            task.get(5, TimeUnit.SECONDS);
        } finally {
            if (!task.isDone()) job.cancel();
        }
        check(job.released && !job.waitingForRead() && !job.allowRead(), "gate stayed open");
        check(job.idleExpired == (gate == Gate.EXPIRE), "wrong idle timeout result");
        if (gate == Gate.CONFIRM) {
            check(job.sent && job.exited && job.deliver(true) && expected.equals(job.digest),
                    "confirmed read failed");
        } else {
            check(job.cancelled() && !job.sent && !job.exited && job.received == 0 && !job.deliver(true),
                    "disconnected read sent a request");
        }
        check(job.status == null && !store.exists(), "simulation gate persisted data");
    }

    public static void main(String[] args) throws Exception {
        // The Python runner must confirm ownership of every loopback listener before a connection.
        BufferedReader owner = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        File store = new File("no_backup/physical-tech2");
        String expected = reference();
        System.out.println("REFERENCE " + expected);
        boolean simulationOnly = args.length == 1 && args[0].equals("--simulation-only");
        if (simulationOnly) checkImageSizes();
        Tech2Read.Route[] routes = simulationOnly
                ? new Tech2Read.Route[]{Tech2Read.Route.SIM}
                : new Tech2Read.Route[]{Tech2Read.Route.SIM, Tech2Read.Route.MAC};
        for (Tech2Read.Route route : routes) {
            for (boolean keyspan : new boolean[]{false, true}) {
                for (Test test : Test.values()) {
                    if (route == Tech2Read.Route.MAC) {
                        System.out.println("WAIT_FIXTURE");
                        check("READY".equals(owner.readLine()), "fixture unavailable");
                    }
                    Tech2Read job = new Tech2Read(route, keyspan);
                    Tech2Port port = route == Tech2Read.Route.MAC
                        ? new Tech2MacPort(false, keyspan) : new Tech2Simulation(keyspan);
                    List<Integer> progress = new ArrayList<>();
                    job.run(port, store, (n, fixture) -> {
                        check(fixture, "progress not marked synthetic");
                        if (progress.isEmpty() || progress.get(progress.size()-1) != n) progress.add(n);
                        check(!store.exists(), "staged during simulation");
                        if (test == Test.STOP_400 && n == 400) job.cancel();
                    });
                    boolean stopped = test == Test.STOP_400;
                    List<Integer> wanted = new ArrayList<>();
                    for (int off = 0; off <= (stopped ? 400 : 680); off += 40) wanted.add(off);
                    if (!stopped) wanted.add(714);
                    check(progress.equals(wanted), "incorrect byte progress");
                    check(job.simulated && port.fixture() && job.sent && job.released, "fixture and release");
                    check(job.source().contains(job.cable()), "profile lost");
                    check(route != Tech2Read.Route.MAC || job.source().contains("SIMULATED"), "fixture label");
                    check(!store.exists(), "staged before delivery");
                    if (stopped) {
                        check(job.cancelled() && !job.exited && job.error != null && job.digest == null,
                              "partial result");
                    } else {
                        check(!job.cancelled() && job.exited && job.error == null && job.observedAt > 0,
                              "read/exit failed");
                        check(expected.equals(job.digest), "714-byte SHA-256 mismatch");
                        if (test == Test.LATE_STOP) job.cancel();
                    }
                    boolean deliver = test == Test.RECOVERY || test == Test.FRESH_READ;
                    check(job.deliver(test != Test.STALE_SELECTION) == deliver, "wrong delivery decision");
                    check(!job.deliver(true), "duplicate delivery");
                    check(job.status == null, "synthetic card classification");
                    check(deliver ? expected.equals(job.digest) : job.digest == null, "stale digest");
                    check(!store.exists(), "persisted after delivery");
                    System.out.println("PASS " + route + " " + (keyspan ? "KEYSPAN" : "FTDI") + " " + test);
                }
                if (simulationOnly) {
                    checkInjectionAndReset(keyspan, store, expected);
                    System.out.println("PASS SIM " + (keyspan ? "KEYSPAN" : "FTDI") + " INJECT_AND_RESET");
                    for (Gate gate : Gate.values()) {
                        checkGate(gate, keyspan, store, expected);
                        System.out.println("PASS SIM " + (keyspan ? "KEYSPAN" : "FTDI") + " " + gate);
                    }
                }
            }
        }
        System.out.println("DONE");
    }
}
