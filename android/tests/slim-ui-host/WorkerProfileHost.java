// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.content.Context;
import org.json.JSONObject;

/** Compile alongside the real AppBuildProfile and a local in-memory Context stub. */
public final class WorkerProfileHost {
    private static final String VERSION = "0.3.0-dev.slim.1";
    private static final String PACKAGE = "com.opensaab.tech2.serialdev";

    private static void verify(String pkg, String version, String metadata, boolean shared) {
        Context context = new Context(pkg, version, metadata);
        String expected = shared ? "libtech2_emu.so" : "libtech2_mx.so";
        if (!expected.equals(AppBuildProfile.mxWorker(context))) throw new AssertionError("worker selection");
    }

    public static void main(String[] args) {
        JSONObject metadata = new JSONObject().put("version_name", VERSION)
                .put("architecture", "arm64-v8a").put("mx_worker", "libtech2_emu.so");
        String valid = metadata.toString();
        String title = AppBuildProfile.programName(new Context(PACKAGE, VERSION, valid));
        if (!("OpenSAAB " + VERSION + " Android (64-bit)").equals(title))
            throw new AssertionError("incorrect program title");
        verify(PACKAGE, VERSION, valid, true);
        String ch340 = "0.3.0-dev.ch340.2";
        verify(PACKAGE, ch340, valid.replace(VERSION, ch340), true);
        verify(PACKAGE, ch340, valid, false);
        verify("com.opensaab.tech2", VERSION, valid, false);
        verify(PACKAGE, "0.3.0-dev.serial.10", valid, false);
        verify(PACKAGE, "0.3.0-dev.slim.2", valid, false);
        verify(PACKAGE, VERSION, null, false);
        verify(PACKAGE, VERSION, "{", false);
        verify(PACKAGE, VERSION, "{}", false);
        verify(PACKAGE, VERSION, " ".repeat(4096) + valid, false);
        verify(PACKAGE, VERSION, valid.replace("arm64-v8a", "armeabi-v7a"), false);
        verify(PACKAGE, VERSION, valid.replace("libtech2_emu.so", "other.so"), false);
        metadata.remove("mx_worker");
        verify(PACKAGE, VERSION, metadata.toString(), false);
        System.out.println("PASS packaged program title and 13 isolated worker selection cases");
    }
}
