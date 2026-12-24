// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

/** USB identities are cable candidates, never proof of the attached handheld. */
enum Tech2Cable {
    KEYSPAN(0x06cd, 0x0121, "Keyspan USA-19HS", "Keyspan", 1, 6, true),
    FTDI(0x0403, 0x6001, "FTDI FT232R", "FTDI", 0, 7, true),
    CH340(0x1a86, 0x7523, "CH340", "CH340", 2, 8, false);

    final int vendor, product;
    final String label, shortName;
    // Persistent OSRS profile numbers are independent of declaration order.
    final int recordingId, decodeOp;
    final boolean writable;

    Tech2Cable(int vendor, int product, String label, String shortName,
               int recordingId, int decodeOp, boolean writable) {
        this.vendor = vendor;
        this.product = product;
        this.label = label;
        this.shortName = shortName;
        this.recordingId = recordingId;
        this.decodeOp = decodeOp;
        this.writable = writable;
    }

    static Tech2Cable identify(int vendor, int product) {
        for (Tech2Cable cable : values())
            if (cable.vendor == vendor && cable.product == product) return cable;
        return null;
    }

    static Tech2Cable recorded(int id) {
        for (Tech2Cable cable : values()) if (cable.recordingId == id) return cable;
        return null;
    }
}
