// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

/** Host checks for non-Android decisions only. Never create an Activity or a transport. */
public final class SlimUiHost {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) {
        for (boolean simulator : new boolean[]{false, true}) {
            for (boolean bridge : new boolean[]{false, true}) {
                check(Tech2Companion.routeAllowed(Tech2Read.Route.USB, simulator, bridge));
                check(Tech2Companion.routeAllowed(Tech2Read.Route.SIM, simulator, bridge) == simulator);
                check(Tech2Companion.routeAllowed(Tech2Read.Route.MAC, simulator, bridge) == bridge);
            }
        }
        StringBuilder history = new StringBuilder("one\ntwo\nthree\n");
        check(SessionSheet.latestLines(history, 0).isEmpty());
        check(SessionSheet.latestLines(history, 2).equals("two\nthree\n"));
        check(SessionSheet.latestLines(history, Integer.MAX_VALUE).equals(history.toString()));
        history.append("four");
        check(SessionSheet.latestLines(history, 1).equals("four"));
        check(SessionSheet.latestLines(history, 2).equals("three\nfour"));
        check(SessionSheet.latestLines("", 4).isEmpty());
        System.out.println("PASS independent route choices and console history bounds");
    }
}
