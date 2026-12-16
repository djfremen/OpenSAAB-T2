// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.util.Arrays;
import static com.opensaab.usb.Tech2Status.*;

/** Pure, synthetic NoMoreGlobal card-status cases. Never open a transport or a file. */
public final class Tech2StatusTest {
    private static int passed;

    private static void check(String scenario, byte[] data, Tech2Status expected) {
        byte[] original = data == null ? null : data.clone();
        Tech2Status actual = Tech2Status.determine(data);
        if (actual != expected) throw new AssertionError(scenario + " returned " + actual);
        if (!Arrays.equals(data, original)) throw new AssertionError(scenario + " mutated snapshot");
        passed++;
    }

    public static void main(String[] args) {
        check("missing", null, UNKNOWN_INSUFFICIENT_DATA);
        check("truncated", new byte[713], UNKNOWN_INSUFFICIENT_DATA);
        check("oversized", new byte[715], UNKNOWN_INVALID);
        byte[] data = new byte[714];
        check("zero region", data, UNKNOWN_INVALID);
        Arrays.fill(data, (byte) 0xff);
        check("erased", data, INIT_AUTH);
        data[0x30] = 0;
        check("mixed seed", data, UNKNOWN_INVALID);
        data[0x31] = 0;
        data[0x130] = 1;
        check("zero seed with unrelated data", data, INIT_AUTH);
        data[0x26] = '3';
        check("codes without VIN", data, UNKNOWN_INVALID);
        data[0x26] = (byte) 0xff;
        Arrays.fill(data, 0x14, 0x25, (byte) 0);
        check("empty VIN", data, UNKNOWN_INVALID);
        data[0x14] = (byte) 0xff;
        check("padding only", data, UNKNOWN_INVALID);
        data[0x24] = 'Z';
        check("single character with padding", data, PRE_AUTH);
        Arrays.fill(data, 0x14, 0x25, (byte) 'A');
        data[0x14] = '0';
        data[0x24] = '9';
        data[0x30] = 1;
        check("VIN with erased codes", data, PRE_AUTH);
        for (int invalid : new int[]{'I', 'O', 'Q', 'a', ' ', '-', 0x80}) {
            data[0x24] = (byte) invalid;
            check("invalid final VIN character " + invalid, data, UNKNOWN_INVALID);
        }
        data[0x24] = '9';
        Arrays.fill(data, 0x26, 0x2e, (byte) 0);
        check("zero codes", data, UNKNOWN_INVALID);
        Arrays.fill(data, 0x26, 0x2e, (byte) '7');
        check("populated codes", data, POST_AUTH);
        Arrays.fill(data, 0x26, 0x2e, (byte) 0xff);
        data[0x2d] = 0;
        check("mixed code bytes under C# rule", data, POST_AUTH);
        data[0x14] = 'i';
        check("invalid VIN with mixed code bytes", data, UNKNOWN_INVALID);
        System.out.println("PASS " + passed + " synthetic card status cases");
    }
}
