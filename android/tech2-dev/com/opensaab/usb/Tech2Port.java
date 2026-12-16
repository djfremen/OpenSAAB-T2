// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.Closeable;
import java.io.IOException;

/** Supplies decoded serial bytes. All calls belong to one bounded read worker. */
interface Tech2Port extends Closeable {
    void open() throws IOException;
    void send(byte[] command) throws IOException;
    byte[] receive() throws IOException;
    /** Only after an empty receive, a live native deadline check and a cancellation check. */
    default void onIdle() throws IOException {}
    default boolean fixture() { return false; }
}
