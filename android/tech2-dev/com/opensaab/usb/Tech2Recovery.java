// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.File;
import java.io.IOException;

/** Private, empty marker survives process death. Never reopen or promote pending bytes. */
final class Tech2Recovery {
    final File root;
    private final File marker;
    Tech2Recovery(File root) {
        this.root = root;
        this.marker = new File(root, "check-handheld");
    }

    boolean interrupted() { return marker.exists(); }

    // Called on the worker before opening a potentially physical transport.
    boolean arm() {
        try {
            return (root.isDirectory() || root.mkdirs()) && marker.createNewFile();
        } catch (IOException | SecurityException problem) { return false; }
    }

    // Called after delivery/discard or a manual check. No other worker may be active.
    boolean clear() {
        try {
            File[] leftovers = root.listFiles((d, name) -> name.startsWith("pending-") && name.endsWith(".tmp"));
            if (leftovers == null) return false;
            for (File f : leftovers) if (!f.isFile() || !f.delete()) return false;
            return !marker.exists() || marker.delete();
        } catch (SecurityException problem) { return false; }
    }
}
