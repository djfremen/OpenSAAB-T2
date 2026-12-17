// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.widget.Toast;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Only the reviewed, finalized clip is granted to the selected app. */
public final class VideoShareProvider extends ContentProvider {
    private static final String SUFFIX = ".test-videos";
    private static final String TYPE = "video/mp4";

    static void confirm(Activity activity, File clip) {
        new AlertDialog.Builder(activity).setTitle("Share this video?")
            .setMessage(Tech2VideoStore.label(clip) + "\n\nCheck the clip for a visible VIN or personal details. "
                + "Choose a private recipient you trust. They can save a copy. "
                + "Only this MP4 will be shared. Reports and logs stay separate.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Choose app", (d, which) -> {
                try {
                    File file = new Tech2VideoStore(activity.getNoBackupFilesDir()).shareable(clip.getName());
                    Uri uri = new Uri.Builder().scheme("content").authority(activity.getPackageName() + SUFFIX)
                            .appendPath(file.getName()).build();
                    Intent send = new Intent(Intent.ACTION_SEND).setType(TYPE)
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    send.setClipData(ClipData.newUri(activity.getContentResolver(), "OpenSAAB video", uri));
                    activity.startActivity(Intent.createChooser(send, "Share video"));
                } catch (IOException | RuntimeException error) {
                    Toast.makeText(activity, "Unable to share this video. Check Saved videos and try again.",
                            Toast.LENGTH_LONG).show();
                }
            }).show();
    }

    @Override public boolean onCreate() { return true; }

    private File resolve(Uri uri) throws FileNotFoundException {
        if (!"content".equals(uri.getScheme()) || !(getContext().getPackageName() + SUFFIX).equals(uri.getAuthority())
                || uri.getPathSegments().size() != 1 || uri.getQuery() != null || uri.getFragment() != null)
            throw new FileNotFoundException();
        try {
            return new Tech2VideoStore(getContext().getNoBackupFilesDir()).shareable(uri.getLastPathSegment());
        } catch (IOException error) {
            throw new FileNotFoundException("Clip unavailable");
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return TYPE; }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        try {
            File file = resolve(uri);
            String[] columns = projection == null
                    ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
            MatrixCursor cursor = new MatrixCursor(columns);
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String key : columns) {
                if (OpenableColumns.DISPLAY_NAME.equals(key)) row.add("OpenSAAB-" + file.getName());
                else if (OpenableColumns.SIZE.equals(key)) row.add(file.length());
                else row.add(null);
            }
            return cursor;
        } catch (FileNotFoundException missing) { return null; }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException();
    }
}
