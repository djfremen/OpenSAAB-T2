// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.time.Instant;
import java.util.Arrays;

/** USB descriptor observation only. Never requests USB permission or opens a device. */
public final class OgUsbActivity extends Activity {
    private LinearLayout body;
    private TextView result;
    private SharedPreferences history;
    private static volatile String stage = "Launch";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle(getApplicationInfo().loadLabel(getPackageManager()));
        history = getSharedPreferences("checks", MODE_PRIVATE);
        recordFailureStage();
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(0xff101d2b);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = ButtonStyle.dp(this, 18);
        body.setPadding(pad, pad, pad, pad);
        scroll.addView(body);
        setContentView(scroll);
        label(getTitle().toString(), 14, 0xff8acdf7);
        label("OG 9-3  ·  2.2 TiD", 25, 0xffffffff);
        label("USB check only", 18, 0xffffda89);
        label("Keep the adapter disconnected from the car. Connect the Chipsoft to your phone by USB. This check cannot read firmware or contact the ECU.", 15, 0xffe3edf6);
        body.addView(Tech2Video.control(this), -1, -2);
        Button check = button("Check USB", true);
        check.setOnClickListener(v -> checkUsb());
        result = label(history.getString("result", "Ready. Start recording, then tap Check USB."), 15, 0xffa8e9dc);
        button("Saved videos", false).setOnClickListener(v -> Tech2Video.library(this));
        button("Report issue", false).setOnClickListener(v -> report());
        label("Stop the video, review it in Saved videos and choose Share video. Reports are separate. Use a private message.", 14, 0xffbbccdc);
        stage = "Ready";
    }

    private void checkUsb() {
        stage = "USB check";
        String message;
        try {
            UsbManager usb = getSystemService(UsbManager.class);
            int matches = 0;
            boolean any = false;
            if (usb != null) for (UsbDevice device : usb.getDeviceList().values()) {
                any = true;
                if (device.getVendorId() == 0x0483 && device.getProductId() == 0x5740) matches++;
            }
            message = usb == null ? "USB host unavailable."
                    : matches > 1 ? "Multiple matching USB devices. Connect only the adapter."
                    : matches == 1 ? "USB ID 0483:5740 detected. Chipsoft model and firmware remain unconfirmed."
                    : any ? "USB detected without the expected adapter ID."
                    : "No USB device detected.";
        } catch (RuntimeException unavailable) {
            message = "Android could not list USB devices.";
        }
        String summary = Instant.now().toString() + "\n" + message;
        history.edit().putString("result", summary).apply();
        result.setText(summary);
        stage = "After USB check";
    }

    private void recordFailureStage() {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        if (previous == null || previous instanceof FailureHandler) return;
        Thread.setDefaultUncaughtExceptionHandler(new FailureHandler(previous, history));
    }

    private static final class FailureHandler implements Thread.UncaughtExceptionHandler {
        final Thread.UncaughtExceptionHandler previous;
        final SharedPreferences prefs;
        FailureHandler(Thread.UncaughtExceptionHandler previous, SharedPreferences prefs) {
            this.previous = previous;
            this.prefs = prefs;
        }
        @Override public void uncaughtException(Thread thread, Throwable error) {
            try {
                // Only fixed stage, time and exception class. Never include an exception message or trace.
                prefs.edit().putString("crash", Instant.now() + " · " + stage + " · "
                        + error.getClass().getSimpleName()).commit();
            } finally { previous.uncaughtException(thread, error); }
        }
    }

    private void report() {
        String summary = getTitle() + "\nAndroid API " + Build.VERSION.SDK_INT
                + "\nARM64 supported: " + Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")
                + "\nLast USB check\n" + history.getString("result", "No check yet")
                + "\nLast uncaught Java error\n" + history.getString("crash", "None recorded");
        new AlertDialog.Builder(this).setTitle("Review issue report")
            .setMessage(summary + "\n\nOnly the text above will be shared. Choose a private recipient.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Share report", (d,w) -> {
                try {
                    startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, summary), "Share report"));
                } catch (RuntimeException e) {
                    Toast.makeText(this, "Could not open the share sheet.", Toast.LENGTH_LONG).show();
                }
            }).show();
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, 0, 0, ButtonStyle.dp(this, 12));
        body.addView(view, -1, -2);
        return view;
    }

    private Button button(String title, boolean primary) {
        Button button = new Button(this);
        button.setText(title);
        ButtonStyle.button(button, primary);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, ButtonStyle.dp(this, 6), 0, ButtonStyle.dp(this, 8));
        body.addView(button, params);
        return button;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        Tech2Video.tap(this, event);
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onDestroy() {
        Tech2Video.destroy(this);
        super.onDestroy();
    }
}
