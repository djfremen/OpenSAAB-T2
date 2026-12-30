// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Explicit per-clip consent UI for uploading a private in-app MP4 to an OpenSAAB support report. */
final class Tech2VideoUploadUi {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static volatile boolean uploading;

    private static boolean live(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    static void chooseAndUpload(Activity activity, String reportId, Runnable onAttached) {
        if (!live(activity)) return;
        if (!Tech2VideoUpload.validReportId(reportId)) {
            Toast.makeText(activity, "Send a support report first to get a report receipt.", Toast.LENGTH_LONG).show();
            return;
        }
        String existing = Tech2VideoUpload.attachedVideoId(activity.getFilesDir(), reportId);
        if (existing != null) {
            new AlertDialog.Builder(activity)
                    .setTitle("Video already attached")
                    .setMessage("Report: " + reportId + "\nVideo receipt: " + existing
                            + "\n\nOnly one private video can be attached per report.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        if (Tech2Video.isRecording()) {
            Toast.makeText(activity, "Stop video before attaching a saved clip.", Toast.LENGTH_LONG).show();
            return;
        }
        if (uploading) {
            Toast.makeText(activity, "A video upload is already in progress.", Toast.LENGTH_SHORT).show();
            return;
        }
        Tech2VideoStore store = new Tech2VideoStore(activity.getNoBackupFilesDir());
        WORKER.execute(() -> {
            try {
                File[] files = store.savedClips();
                String[] labels = new String[files.length];
                for (int i = 0; i < files.length; i++) {
                    labels[i] = Tech2VideoStore.label(files[i]) + " (" + Tech2VideoUpload.formatSize(files[i].length()) + ")";
                }
                activity.runOnUiThread(() -> {
                    if (!live(activity)) return;
                    if (files.length == 0) {
                        new AlertDialog.Builder(activity)
                                .setTitle("No private videos saved")
                                .setMessage("Record an in-app video from the Tech 2 or Physical Tech 2 screen first, then return here to attach it to " + reportId + ".")
                                .setPositiveButton("OK", null)
                                .show();
                        return;
                    }
                    new AlertDialog.Builder(activity)
                            .setTitle("Attach private video to " + reportId)
                            .setItems(labels, (d, idx) -> confirmAndUpload(activity, reportId, files[idx], onAttached))
                            .setNegativeButton("Cancel", null)
                            .show();
                });
            } catch (IOException | RuntimeException error) {
                activity.runOnUiThread(() -> {
                    if (live(activity)) Toast.makeText(activity, "Unable to list saved videos.", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    static void confirmAndUpload(Activity activity, String reportId, File clip, Runnable onAttached) {
        if (!live(activity)) return;
        if (!Tech2VideoUpload.validReportId(reportId)) {
            Toast.makeText(activity, "Send a support report first to attach a video.", Toast.LENGTH_LONG).show();
            return;
        }
        String existing = Tech2VideoUpload.attachedVideoId(activity.getFilesDir(), reportId);
        if (existing != null) {
            new AlertDialog.Builder(activity)
                    .setTitle("Video already attached")
                    .setMessage("Report: " + reportId + "\nVideo receipt: " + existing
                            + "\n\nOnly one private video can be attached per report.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        if (Tech2Video.isRecording()) {
            Toast.makeText(activity, "Stop video before uploading a saved clip.", Toast.LENGTH_LONG).show();
            return;
        }
        if (uploading) {
            Toast.makeText(activity, "A video upload is already in progress.", Toast.LENGTH_SHORT).show();
            return;
        }
        final String clipName = clip == null ? null : clip.getName();
        final File noBackupDir = activity.getNoBackupFilesDir();
        WORKER.execute(() -> {
            File validated = null;
            String label = null;
            String validationError = null;
            try {
                File shareable = new Tech2VideoStore(noBackupDir).shareable(clipName);
                Tech2VideoUpload.validateClipFile(shareable);
                Tech2Video.validate(shareable);
                validated = shareable;
                label = Tech2VideoStore.label(shareable) + " (" + Tech2VideoUpload.formatSize(shareable.length()) + ")";
            } catch (Tech2VideoUpload.UploadFailure failure) {
                validationError = failure.getMessage();
            } catch (IOException | RuntimeException error) {
                validationError = "This clip could not be verified as a finalized OpenSAAB MP4 recording.";
            }
            final File readyFile = validated;
            final String readyLabel = label;
            final String err = validationError;
            activity.runOnUiThread(() -> {
                if (!live(activity)) return;
                if (readyFile == null) {
                    new AlertDialog.Builder(activity)
                            .setTitle("Cannot upload video")
                            .setMessage(err)
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                ScrollView container = new ScrollView(activity);
                LinearLayout body = new LinearLayout(activity);
                body.setOrientation(LinearLayout.VERTICAL);
                int pad = Math.round(activity.getResources().getDisplayMetrics().density * 20f);
                body.setPadding(pad, pad / 2, pad, pad / 2);
                TextView msg = new TextView(activity);
                msg.setText("Report: " + reportId + "\nClip: " + readyLabel
                        + "\n\nThis MP4 recording will be uploaded privately to OpenSAAB support storage for administrator review. "
                        + "It is not posted publicly and expires automatically after " + Tech2VideoUpload.RETENTION_DAYS + " days by default."
                        + "\n\nVIN privacy reminder: VINs are hidden by default, but if you tapped Show VIN while recording, "
                        + "your VIN appears in this clip. Review the clip first if you are unsure."
                        + "\n\nYour local copy stays on this device.");
                body.addView(msg);
                CheckBox archiveOptIn = new CheckBox(activity);
                archiveOptIn.setChecked(false);
                archiveOptIn.setPadding(0, pad / 2, 0, 0);
                archiveOptIn.setText("Keep privately beyond " + Tech2VideoUpload.RETENTION_DAYS
                        + " days in OpenSAAB's local test archive to help prevent future regressions (optional; you can request deletion anytime)");
                body.addView(archiveOptIn);
                container.addView(body);
                new AlertDialog.Builder(activity)
                        .setTitle("Upload private video to OpenSAAB?")
                        .setView(container)
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Upload video", (dialog, which) -> startUpload(activity, reportId, readyFile, archiveOptIn.isChecked(), onAttached))
                        .show();
            });
        });
    }

    private static void startUpload(Activity activity, String reportId, File clip, boolean archiveOptIn, Runnable onAttached) {
        if (!live(activity)) return;
        if (uploading) {
            Toast.makeText(activity, "A video upload is already in progress.", Toast.LENGTH_SHORT).show();
            return;
        }
        uploading = true;
        AlertDialog progress = new AlertDialog.Builder(activity)
                .setTitle("Uploading private video…")
                .setMessage("Sending " + Tech2VideoUpload.formatSize(clip.length()) + " to report " + reportId
                        + ".\nYour local copy will be kept.")
                .setCancelable(false)
                .create();
        progress.show();
        WORKER.execute(() -> {
            Tech2VideoUpload.Receipt receipt = null;
            String error = null;
            boolean savedLocal = false;
            try {
                receipt = Tech2VideoUpload.send(reportId, clip, archiveOptIn);
                try {
                    Tech2VideoUpload.recordVideoReceipt(activity.getFilesDir(), receipt, clip.getName());
                    savedLocal = true;
                } catch (IOException ignored) {
                    savedLocal = false;
                }
            } catch (Tech2VideoUpload.UploadFailure failure) {
                error = (failure.receiptUnconfirmed ? "Receipt unconfirmed. " : "") + failure.getMessage();
            } catch (IOException | RuntimeException failure) {
                error = "The video upload could not complete. Your local copy is kept.";
            } finally {
                uploading = false;
            }
            final Tech2VideoUpload.Receipt done = receipt;
            final String problem = error;
            final boolean persisted = savedLocal;
            activity.runOnUiThread(() -> {
                try {
                    if (progress.isShowing()) progress.dismiss();
                } catch (Exception ignored) {}
                if (!live(activity)) return;
                if (done != null) {
                    if (onAttached != null) onAttached.run();
                    String retentionLine = done.archiveOptIn
                            ? "\n\nStored privately for administrator review and OpenSAAB's local regression archive (you can request deletion anytime)."
                            : "\n\nStored privately for administrator review; expires automatically after " + done.retentionDays + " days.";
                    String detail = "Report: " + done.reportId
                            + "\nVideo receipt: " + done.videoId
                            + "\nSize: " + Tech2VideoUpload.formatSize(done.sizeBytes)
                            + retentionLine
                            + (persisted ? "" : "\n\nNote: Could not save the local receipt marker; keep this video receipt.");
                    new AlertDialog.Builder(activity)
                            .setTitle(done.alreadyStored ? "Video already received" : "Video received by OpenSAAB")
                            .setMessage(detail)
                            .setPositiveButton("OK", null)
                            .show();
                } else {
                    new AlertDialog.Builder(activity)
                            .setTitle("Video upload failed")
                            .setMessage(problem)
                            .setPositiveButton("OK", null)
                            .show();
                }
            });
        });
    }

    private Tech2VideoUploadUi() {}
}
