// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** VINs are hidden in the app and in private videos until the operator taps Show VIN.
 * The choice lasts until the app process ends; every launch starts hidden. Stored data,
 * reports and network requests are unchanged; this only affects what is displayed. */
public final class VinPrivacy {
    /** Seventeen VIN characters (no I, O or Q), not part of a longer token, with at least one digit. */
    static final Pattern VIN = Pattern.compile("(?<![A-Za-z0-9])(?=[A-HJ-NPR-Z0-9]*[0-9])[A-HJ-NPR-Z0-9]{17}(?![A-Za-z0-9])");
    private static final String DOTS = "••••••••••••••";
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Map<TextView, CharSequence> bound = new WeakHashMap<>();
    private static final Map<Button, Boolean> toggles = new WeakHashMap<>();
    private static final Map<TextView, Boolean> tappable = new WeakHashMap<>();
    private static volatile boolean shown;
    // Latest original-LCD text. The LCD is pixels, so a video covers it while this holds a VIN.
    private static volatile String lcd = "";
    private static File log;
    private static long logPosition;

    public static boolean hidden() { return !shown; }

    public static boolean contains(CharSequence text) { return text != null && VIN.matcher(text).find(); }

    /** Keep the manufacturer prefix (WMI) and hide the remaining fourteen characters. */
    public static String mask(CharSequence text) {
        if (text == null) return null;
        String s = text.toString();
        if (shown) return s;
        Matcher m = VIN.matcher(s);
        if (!m.find()) return s;
        StringBuffer out = new StringBuffer();
        do m.appendReplacement(out, Matcher.quoteReplacement(m.group().substring(0, 3) + DOTS)); while (m.find());
        m.appendTail(out);
        return out.toString();
    }

    /** Display text that may contain a VIN. Tapping a hidden VIN offers Show VIN. */
    public static void text(TextView view, CharSequence raw) {
        if (view == null) return;
        boolean vin = contains(raw);
        if (vin) bound.put(view, raw); else bound.remove(view);
        view.setText(vin ? mask(raw) : raw);
        if (vin && !tappable.containsKey(view)) { view.setOnClickListener(v -> setShown(!shown)); tappable.put(view, true); }
        else if (!vin && tappable.remove(view) != null) { view.setOnClickListener(null); view.setClickable(false); }
    }

    /** One control for the app and private videos: "Show VIN" / "Hide VIN". */
    public static Button toggle(android.content.Context context) {
        Button b = new Button(context);
        b.setTag("vin-privacy");
        SessionStyle.button(b, false);
        b.setOnClickListener(v -> setShown(!shown));
        toggles.put(b, true);
        label(b);
        return b;
    }

    public static void setShown(boolean value) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> setShown(value)); return; }
        if (shown == value) return;
        shown = value;
        for (Map.Entry<TextView, CharSequence> e : new ArrayList<>(bound.entrySet()))
            if (e.getKey() != null) e.getKey().setText(mask(e.getValue()));
        for (Button b : new ArrayList<>(toggles.keySet())) if (b != null) label(b);
    }

    private static void label(Button b) { b.setText(shown ? "Hide VIN (shown in app and videos)" : "Show VIN"); }

    /** Runners that read native stdout report each original LCD text line here. */
    public static void lcd(String line) {
        if (line == null) return;
        lcd = line.startsWith("LCD:") ? line.substring(4).trim() : line;
    }

    /** Runners whose native stdout goes to a file register it; the recorder tails new LCD lines. */
    public static synchronized void watchLog(File file) { log = file; logPosition = 0; lcd = ""; }

    public static synchronized void unwatchLog(File file) { if (log != null && log.equals(file)) { log = null; lcd = ""; } }

    /** Called by the recorder about once a second, on its own thread or main; reads at most 256 KiB. */
    static boolean lcdShowsVin() {
        poll();
        return contains(lcd);
    }

    private static synchronized void poll() {
        File file = log;
        if (file == null || !file.isFile()) return;
        try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
            long length = f.length();
            if (length < logPosition) logPosition = 0;
            long start = Math.max(logPosition, length - 256 * 1024);
            if (start >= length) return;
            byte[] bytes = new byte[(int) (length - start)];
            f.seek(start);
            f.readFully(bytes);
            logPosition = length;
            String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                int at = line.indexOf("LCD:");
                if (at >= 0) { lcd = line.substring(at + 4).trim(); return; }
            }
        } catch (Exception ignored) {
            // A missing or rotating log leaves the last known LCD text in place.
        }
    }

    private VinPrivacy() {}
}
