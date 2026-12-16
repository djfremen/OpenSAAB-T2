// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.IOException;

/** One native read-only and one native verified write session per worker thread. */
final class Tech2Native {
    static { System.loadLibrary("opensaab_tech2_serial"); }
    static native byte[] step(int op, byte[] data, long elapsedMillis) throws IOException;
    static native byte[] writeStep(int op, byte[] data, long elapsedMillis) throws IOException;
    private Tech2Native() {}
}
