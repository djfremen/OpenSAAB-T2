// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.io.File;
import java.nio.file.Files;

public final class Tech2RecoveryTest {
    private static int checked;
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Failed recovery check " + (checked+1));
        checked++;
    }
    public static void main(String[] args) throws Exception {
        File root = new File(args[0], "private");
        Tech2Recovery current = new Tech2Recovery(root);
        check(!current.interrupted());
        check(current.arm());
        check(!current.arm());
        File pending = new File(root, "pending-82432.tmp");
        File kept = new File(root, "USB-keyspan-synthetic.bin");
        File unrelated = new File(root, "unrelated.tmp");
        for (File f : new File[]{pending,kept,unrelated}) Files.write(f.toPath(),new byte[]{1,2,3});
        Tech2Recovery restarted = new Tech2Recovery(root);
        check(restarted.interrupted());
        check(!restarted.arm());
        check(restarted.clear());
        check(!pending.exists());
        check(kept.length()==3 && unrelated.length()==3);
        check(!restarted.interrupted());
        check(restarted.arm());
        File blocked = new File(root, "pending-222.tmp");
        check(blocked.mkdir());
        check(!restarted.clear());
        check(restarted.interrupted());
        check(blocked.delete() && restarted.clear());
        check(!new Tech2Recovery(kept).arm());
        System.out.println("PASS " + checked + " private marker and restart checks");
    }
}
