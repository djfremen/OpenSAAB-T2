// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.regex.Pattern;

import static com.opensaab.usb.Tech2Trace.Event;

/** Synthetic events only. The runner uses a non-UTC timezone and non-Latin locale. */
public final class Tech2ConsoleTest {
    private static int checked;
    private static final Pattern LINE = Pattern.compile(
            "[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3} \\+[0-9]+ms (DEBUG|INFO|WARN|ERROR) \\[[A-Za-z]+\\] .+");

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        checked++;
    }

    private static void timing() {
        Tech2Console log = new Tech2Console();
        check(log.text(1).isEmpty() && log.size() == 0, "empty");
        log.event(Event.OPEN, 0, 86399999, 1000000);
        log.event(Event.CONFIGURED, 0, 86400000, 2000000);
        log.event(Event.CHUNK_VALID, 40, 0, 9000000);
        log.event(Event.CHUNK_VALID, 714, 1, 5000000);
        String[] lines = log.text(Integer.MAX_VALUE).split("\n");
        check(lines.length == 4, "one line per event");
        check(lines[0].startsWith("23:59:59.999 +0ms INFO "), "UTC");
        check(lines[1].startsWith("00:00:00.000 +1ms "), "midnight");
        check(lines[2].startsWith("00:00:00.000 +8ms ") && lines[2].contains("40/714"), "clock set back");
        check(lines[3].contains("+8ms ") && lines[3].contains("714/714"), "late callback");
        check(log.text(2).equals(lines[2] + "\n" + lines[3]), "latest lines in order");
        check(log.text(0).isEmpty() && log.text(-1).isEmpty(), "empty preview");
        log.clear();
        check(log.text(1).isEmpty() && log.size() == 0, "clear");
        log.event(Event.CLOSED, 0, 2, 90000000);
        check(log.text(1).contains("+0ms "), "reset clock");
    }

    private static void bounds() {
        Tech2Console log = new Tech2Console();
        for (int i = 0; i < 500; i++) log.event(Event.CHUNK_VALID, i, i, i * 1000000L);
        check(log.size() == 240, "bounded history");
        String[] kept = log.text(300).split("\n");
        check(kept.length == 240 && kept[0].contains("260/714"), "drop oldest");
        check(log.text(1).contains("499/714"), "retain latest");
        check(log.text(1).contains("+499ms "), "rolling clock");
        log.event(Event.CHUNK_VALID, -1, 0, 0);
        check(log.text(1).contains("WARN") && !log.text(1).contains("-1"), "negative count hidden");
        log.event(Event.CHUNK_VALID, 715, 0, 0);
        check(!log.text(1).contains("715"), "invalid count hidden");
        log.event(Event.RELEASE, 0, 0, 0);
        check(log.text(1).contains("WARN"), "release unconfirmed");
        log.event(Event.RELEASE, 1, 0, 0);
        check(log.text(1).contains("Interface released"), "release confirmed");
    }

    private static void messages() {
        Tech2Console log = new Tech2Console();
        for (Tech2Console.Note note : Tech2Console.Note.values()) {
            log.note(note);
            check(LINE.matcher(log.text(1)).matches(), "malformed UI message " + note);
        }
        for (Event event : Event.values()) {
            log.event(event, Integer.MAX_VALUE, 0, 0);
            String tail = log.text(1);
            check(LINE.matcher(tail).matches() && !tail.contains("Unknown event")
                    && !tail.contains(Integer.toString(Integer.MAX_VALUE)), "unsafe trace entry " + event);
        }
        for (Method method : Tech2Console.class.getDeclaredMethods()) {
            if (Modifier.isPrivate(method.getModifiers()) || method.isSynthetic()) continue;
            for (Class<?> param : method.getParameterTypes())
                check(param == Tech2Console.Note.class || param == Event.class ||
                        param == int.class || param == long.class, "free-form logging input");
        }
    }

    private static void monitor() {
        Tech2Trace trace = new Tech2Trace();
        Tech2Console log = new Tech2Console();
        trace.monitor = log::event;
        trace.event(Event.CONFIGURED, 0);
        trace.receive(2, 0);
        trace.receive(2, 0);
        trace.receive(20, 18);
        trace.validated(Event.CHUNK_VALID, 40);
        trace.failure(new IOException("synthetic-private-value\ncontent://sample/secret.bin"), 40);
        check(!trace.enabled() && trace.id() == null, "monitor leaves history off");
        check(log.size() == 5, "monitor and repeated adapter status");
        check(log.text(2).contains("40/714") && log.text(1).contains("ERROR"), "live log");
        check(!log.text(5).contains("private-value") && !log.text(5).contains("content://")
                && !log.text(5).contains(".bin"), "exception hidden");
        trace.monitor = null;
        trace.event(Event.CLOSE, 0);
        check(log.size() == 5, "detached");
        trace.monitor = log::event;
        trace.enable("0.3.0-dev.slim.1", Tech2Cable.FTDI);
        trace.event(Event.OPEN, 0);
        trace.validated(Event.CHUNK_VALID, 80);
        check(log.text(1).contains("80/714"), "history and monitor both active");
        check(trace.enabled() && !log.text(10).contains(trace.id()), "attempt identifier hidden");
    }

    public static void main(String[] args) {
        timing();
        bounds();
        messages();
        monitor();
        System.out.println("PASS " + checked + " console timing, memory, privacy and trace checks");
    }
}
