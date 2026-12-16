// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.Activity;
import android.widget.LinearLayout;

/** Ordinary builds have no physical serial binding, experimental routes or network endpoint. */
public final class Tech2Companion {
    public static boolean available(Activity activity) { return false; }
    public static boolean busy() { return false; }
    public static android.view.View home(Activity a, Runnable emulator, Runnable physical,
                                         Runnable diagnostics, Runnable settings) { return null; }
    /** Private test videos are part of every build; only the physical serial reader is development-only. */
    public static android.view.View recordings(Activity a) { return Tech2Video.recordings(a, null); }
    public static void show(Activity activity) {}
    public static void stop(Activity activity) {}
    public static boolean pickingDocument(Activity activity) { return false; }
    public static boolean documentResult(Activity activity, int request, int result, android.content.Intent data) { return false; }
    public static android.widget.Button videoButton(Activity a) { return Tech2Video.control(a); }
    public static void videoTouch(Activity a, android.view.MotionEvent event) { Tech2Video.tap(a, event); }
    public static void videoStop(Activity a) { Tech2Video.away(a); }
    public static void videoResume(Activity a) { Tech2Video.resumeFromPicker(a); }
    public static void videoDestroy(Activity a) { Tech2Video.destroy(a); }
    static android.view.View videoLayer(Activity a, boolean top) { return null; }
    static void preferences(Activity activity, LinearLayout content) {}
    private Tech2Companion() {}
}
