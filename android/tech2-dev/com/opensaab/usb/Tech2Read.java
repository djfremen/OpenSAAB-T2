// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** One attempt, one worker and one port. The UI may revoke the result until delivery. */
final class Tech2Read {
    enum Route { USB("Direct USB / OTG"), MAC("Mac serial bridge"), SIM("Simulation");
        final String label;
        Route(String label) { this.label = label; }
    }
    interface Progress { void update(int bytes, boolean fixture); }
    private static final byte[] EMPTY = new byte[0];
    final Route route;
    final Tech2Cable adapter;
    private volatile boolean cancelled;
    boolean connectFirst; // Set before starting the worker. No pre-approval is carried into a connection.
    volatile boolean idleExpired;
    private static final long MAX_IDLE_MS = 60_000;
    private final long idleMs;
    private boolean waiting;
    private long deadline;
    private boolean delivered;
    private File staged;
    File savedFile;
    private Tech2Status stagedStatus;
    Tech2Status status;
    final Tech2Trace trace = new Tech2Trace();
    final Tech2Exchange exchange = new Tech2Exchange();
    int received;
    boolean sent, exited, released, simulated;
    String error;
    String digest;
    long observedAt;

    Tech2Read(Route route, Tech2Cable adapter) {
        this(route, adapter, MAX_IDLE_MS);
    }

    Tech2Read(Route route, Tech2Cable adapter, long idleMs) {
        if (idleMs <= 0 || idleMs > MAX_IDLE_MS) throw new IllegalArgumentException("Invalid idle timeout");
        this.route = route;
        this.adapter = adapter;
        this.idleMs = idleMs;
        this.simulated = route == Route.SIM;
    }

    String cable() { return adapter.label; }
    String source() { return route.label + (route == Route.MAC && simulated ? " · SIMULATED" : "") + " · " + cable(); }
    boolean cancelled() { return cancelled; }
    synchronized void cancel() {
        cancelled = true;
        waiting = false;
        notifyAll();
    }

    synchronized boolean waitingForRead() { return waiting; }

    synchronized boolean allowRead() {
        if (!waiting || cancelled) return false;
        if (now() >= deadline) {
            idleExpired = true;
            cancel();
            return false;
        }
        waiting = false;
        notifyAll();
        return true;
    }

    /** Never hold the gate lock across a UI callback or a transport operation. */
    private void awaitRead(Progress progress) throws InterruptedIOException {
        synchronized (this) {
            check();
            deadline = now() + idleMs;
            waiting = true;
        }
        try {
            progress.update(0, simulated);
            synchronized (this) {
                while (waiting) {
                    long remaining = deadline - now();
                    if (remaining <= 0) {
                        idleExpired = true;
                        cancel();
                        break;
                    }
                    try { wait(remaining); }
                    catch (InterruptedException interrupted) {
                        cancel();
                        Thread.currentThread().interrupt();
                    }
                }
            }
        } finally {
            synchronized (this) { waiting = false; }
        }
    }

    private void check() throws InterruptedIOException {
        if (cancelled) throw new InterruptedIOException();
    }
    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    /** No raw frames, local identifiers or socket exception text enter the report. */
    void run(Tech2Port port, File directory, Progress progress) {
        boolean initialized = false;
        String phase = "Load serial reader";
        try {
            try {
                check();
                Tech2Native.step(0, EMPTY, 0);
                initialized = true;
                phase = route == Route.MAC ? "Open Mac bridge. Check helper, cable and Mac consent" : "Open adapter";
                trace.event(Tech2Trace.Event.OPEN, 0);
                port.open();
                trace.event(Tech2Trace.Event.CONFIGURED, 0);
                simulated = port.fixture();
                if (connectFirst) {
                    phase = "Wait for read confirmation";
                    awaitRead(progress);
                } else progress.update(0, simulated);
                check();
                phase = "Enter download mode";
                byte[] next = Tech2Native.step(1, EMPTY, now());
                for (;;) {
                    check();
                    int count = (next[0] & 255)*256 + (next[1] & 255);
                    if (count > received) {
                        received = count;
                        trace.validated(Tech2Trace.Event.CHUNK_VALID, count);
                    }
                    if (next[2] == 1) {
                        exited = true;
                        trace.validated(Tech2Trace.Event.EXIT_ACK, count);
                        break;
                    }
                    if (next.length > 3) {
                        if ((next[3] & 255) == 0x81 && count == 0)
                            trace.validated(Tech2Trace.Event.ENTRY_ACK, 0);
                        if ((next[3] & 255) == 0x81) phase = "Read card at byte " + count;
                        if ((next[3] & 255) == 0x8b) phase = "Confirm warm exit";
                        progress.update(count, simulated);
                        check();
                        sent = true;
                        port.send(Arrays.copyOfRange(next, 3, next.length));
                    }
                    check();
                    byte[] data = port.receive();
                    check();
                    next = Tech2Native.step(2, data, now());
                    if (data.length == 0) {
                        check();
                        port.onIdle();
                    }
                }
                phase = "Close transport";
            } catch (IOException | RuntimeException | LinkageError failure) {
                if (!(connectFirst && cancelled && !sent)) trace.failure(failure, received);
                throw failure;
            } finally {
                trace.event(Tech2Trace.Event.CLOSE, received);
                port.close();
                released = true;
                trace.event(Tech2Trace.Event.CLOSED, received);
            }
            check();
            phase = "Verify complete snapshot";
            byte[] snapshot = Tech2Native.step(3, EMPTY, 0);
            try {
                if (snapshot.length != 714) throw new IOException();
                observedAt = System.currentTimeMillis();
                StringBuilder sha = new StringBuilder();
                for (byte b : MessageDigest.getInstance("SHA-256").digest(snapshot))
                    sha.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
                digest = sha.toString();
                if (!simulated) {
                    phase = "Save private read";
                    check();
                    if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException();
                    staged = File.createTempFile("pending-", ".tmp", directory);
                    try (FileOutputStream stream = new FileOutputStream(staged)) {
                        stream.write(snapshot);
                        stream.getFD().sync();
                    }
                    check();
                    phase = "Verify saved snapshot";
                    stagedStatus = inspectSaved(staged, snapshot);
                    trace.event(Tech2Trace.Event.SAVE_VERIFIED, received);
                }
            } finally {
                Arrays.fill(snapshot, (byte)0);
            }
        } catch (IOException | NoSuchAlgorithmException | RuntimeException | LinkageError failure) {
            error = phase;
            if (!released) trace.event(Tech2Trace.Event.FAILED, received);
            else if (exited && !cancelled) trace.event(Tech2Trace.Event.SAVE_FAILED, received);
        } finally {
            if (initialized) {
                try { Tech2Native.step(0, EMPTY, 0); }
                catch (IOException | LinkageError e) { error = "Reset serial reader"; }
            }
        }
    }

    // Read back only this worker's new private file, never a prior successful read.
    private static Tech2Status inspectSaved(File file, byte[] snapshot) throws IOException {
        byte[] saved = new byte[714];
        try (DataInputStream input = new DataInputStream(new FileInputStream(file))) {
            input.readFully(saved);
            if (input.read() != -1 || !MessageDigest.isEqual(saved, snapshot)) throw new IOException();
            return Tech2Status.determine(saved);
        } finally {
            Arrays.fill(saved, (byte)0);
        }
    }

    /** UI-thread commit after cleanup. A late Stop, detached screen or changed selection wins. */
    boolean deliver(boolean current) {
        if (delivered) return false;
        delivered = true;
        boolean accept = current && !cancelled && exited && released && error == null && digest != null
                && (simulated || (staged != null && stagedStatus != null));
        if (staged != null) {
            if (accept) {
                String name = route.name() + "-" + adapter.name().toLowerCase(java.util.Locale.ROOT) + "-" + observedAt + "-" + UUID.randomUUID() + ".bin";
                File dest = new File(staged.getParentFile(), name);
                if (!staged.renameTo(dest)) {
                    error = "Save private read";
                    trace.event(Tech2Trace.Event.SAVE_FAILED, received);
                    accept = false;
                } else {
                    savedFile = dest;
                }
            }
            if (!accept && !staged.delete()) error = "Remove incomplete private read";
            staged = null;
        }
        if (!accept) digest = null;
        else if (!simulated) status = stagedStatus;
        stagedStatus = null;
        return accept;
    }
}
