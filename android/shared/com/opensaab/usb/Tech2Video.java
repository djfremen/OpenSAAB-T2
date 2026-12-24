// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.text.Layout;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** One consented foreground video. Draw only OpenSAAB's own foreground screen and explicitly owned reader dialogs.
 * It follows the app across its own screens (adapter probes, setup) and pauses while another app is in front.
 * No display projection, accessibility service, microphone, external player or serial operations. */
final class Tech2Video {
    private static final int W = Tech2VideoEncoder.WIDTH, H = Tech2VideoEncoder.HEIGHT, BAR = 52;
    private static final Executor worker = Executors.newSingleThreadExecutor();
    private static final WeakHashMap<Button, Boolean> buttons = new WeakHashMap<>();
    private static Tech2Video current;
    private final Activity activity;
    // The OpenSAAB screen currently in front; drawing follows it so adapter screens stay recorded.
    private Activity target;
    private boolean pausedAway;
    private Application.ActivityLifecycleCallbacks lifecycle;
    private final WeakHashMap<Activity, Window.Callback[]> touchHooks = new WeakHashMap<>();
    private final Runnable expire = () -> stop(false);
    private final Tech2VideoStore store;
    private final String version;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] origin = new int[2], location = new int[2];
    private final GradientDrawable dot = new GradientDrawable();
    private View indicator;
    private final Runnable tick = this::sample;
    private Bitmap bitmap;
    private Canvas canvas;
    private boolean finishing, pending, ready, pausedForPicker;
    private long epoch, baseNs, lastUs = -1, touched, nextRefresh;
    private float touchX, touchY;
    private String attempt = "";
    // Owned by the worker. The next bitmap draw waits for the previous frame to be consumed.
    private Tech2VideoEncoder encoder;
    private File partial;
    private boolean failed;

    private Tech2Video(Activity a) {
        activity = a;
        target = a;
        version = AppBuildProfile.installedVersion(a);
        store = new Tech2VideoStore(a.getNoBackupFilesDir());
        paint.setTypeface(Typeface.MONOSPACE);
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(0xfff53646);
        dot.setStroke(ButtonStyle.dp(a,1), 0xffffffff);
    }

    static Button control(Activity a) {
        Button button = new Button(a);
        button.setTag("private-test-video");
        ButtonStyle.button(button, false);
        buttons.put(button, true);
        update(button);
        button.setOnClickListener(v -> {
            if (current != null) {
                if (current.activity == a) current.stop(false);
                return;
            }
            new AlertDialog.Builder(a).setTitle("Record a private test video?")
                .setMessage("Save a silent MP4 of OpenSAAB with tap markers and UTC time. Visible details may include a VIN. OpenSAAB pop-ups are included; other apps, the keyboard and system dialogs are excluded. VINs stay hidden unless you tap Show VIN.\n\nStays private until you choose Share video. Pauses while another app is open and stops after 5 minutes. Keeps the last 3 videos. Reports are separate.")
                .setNegativeButton("Cancel", null)
                .setNeutralButton("Saved videos", (dialog, which) -> library(a))
                .setPositiveButton("Start video", (dialog, which) -> {
                    if (current != null || !live(a) || !button.isShown()) return;
                    current = new Tech2Video(a);
                    refresh();
                    current.open();
                }).show();
        });
        return button;
    }

    /** Same entry on home, emulator and reader. A live Stop control always stays outside the fold. */
    static LinearLayout recordings(Activity a, LinearLayout readerOptions) {
        LinearLayout section = new LinearLayout(a);
        section.setOrientation(LinearLayout.VERTICAL);
        Button disclosure = new Button(a);
        disclosure.setText("Recording and history");
        disclosure.setTag("recording-history");
        ButtonStyle.button(disclosure, false);
        section.addView(disclosure, new LinearLayout.LayoutParams(-1, -2));
        Button video = control(a);
        buttons.put(video, false);
        update(video);
        section.addView(video, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        Button clips = new Button(a);
        clips.setText("Saved videos");
        ButtonStyle.button(clips, false);
        clips.setOnClickListener(v -> {
            if (current != null) message(a, "Stop video before playing a saved clip.");
            else library(a);
        });
        body.addView(clips, new LinearLayout.LayoutParams(-1, -2));
        body.addView(VinPrivacy.toggle(a), new LinearLayout.LayoutParams(-1, -2));
        if (readerOptions != null) body.addView(readerOptions, new LinearLayout.LayoutParams(-1, -2));
        body.setVisibility(View.GONE);
        section.addView(body, new LinearLayout.LayoutParams(-1, -2));
        disclosure.setOnClickListener(v -> {
            boolean show = body.getVisibility() == View.GONE;
            body.setVisibility(show ? View.VISIBLE : View.GONE);
            disclosure.setText(show ? "Hide recording and history" : "Recording and history");
            buttons.put(video, show);
            update(video);
        });
        return section;
    }

    private static boolean live(Activity a) { return !a.isFinishing() && !a.isDestroyed(); }

    private static void update(Button b) {
        Tech2Video session = current;
        boolean own = session != null && b.getContext() == session.activity;
        b.setVisibility(own || Boolean.TRUE.equals(buttons.get(b)) ? View.VISIBLE : View.GONE);
        b.setEnabled(session == null || (own && !session.finishing));
        if (session == null) {
            b.setText("Start recording");
            ButtonStyle.button(b, false);
        } else {
            b.setTextColor(0xffffc3c5);
            b.setText(!own || session.finishing ? "Saving video…" : !session.ready ? "Starting video…" :
                    "● Stop video  " + Tech2VideoStore.elapsed(session.ms()).substring(0,5));
        }
    }

    private static void refresh() { for (Button b : buttons.keySet()) if (b != null) update(b); }

    /** The given screen left the foreground. Pause; the clip continues on the next OpenSAAB screen. */
    static void away(Activity a) {
        Tech2Video r = current;
        if (r == null || r.finishing || r.target != a) return;
        r.pausedAway = true;
        r.main.removeCallbacks(r.tick);
    }

    static void pauseForPicker(Activity a) {
        Tech2Video r = current;
        if (r == null || r.activity != a || r.finishing) return;
        r.pausedForPicker = true;
        r.main.removeCallbacks(r.tick);
    }

    static void resumeFromPicker(Activity a) {
        Tech2Video r = current;
        if (r == null || r.activity != a || r.finishing || !r.pausedForPicker) return;
        r.pausedForPicker = false;
        refresh();
        r.resumeTicks();
    }

    static void destroy(Activity a) {
        if (current != null && current.activity == a) {
            current.pausedForPicker = false;
            current.stop(false);
        }
    }

    static void tap(Activity a, MotionEvent e) {
        Tech2Video r = current;
        if (r == null || r.target != a || r.finishing || !r.ready) return;
        int event = e.getActionMasked();
        if (event != MotionEvent.ACTION_DOWN && event != MotionEvent.ACTION_MOVE && event != MotionEvent.ACTION_UP) return;
        r.touched = System.nanoTime();
        r.touchX = e.getRawX();
        r.touchY = e.getRawY();
        if (event == MotionEvent.ACTION_DOWN && !r.pending) {
            r.main.removeCallbacks(r.tick);
            r.sample();
        }
    }

    static void mark(Activity a, String id) {
        // A random prefix links the clip to the separately consented attempt. No payload is read.
        if (current == null || current.activity != a) return;
        current.attempt = id != null && id.matches("[0-9a-f]{8}-[0-9a-f-]{27}")
                ? "USB " + id.substring(0,8) : "";
    }

    private void open() {
        worker.execute(() -> {
            try {
                partial = store.begin(System.currentTimeMillis());
                encoder = new Tech2VideoEncoder(partial);
                bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
                main.post(() -> {
                    if (finishing) return;
                    if (!live(activity)) { stop(false); return; }
                    canvas = new Canvas(bitmap);
                    follow();
                    sample();
                });
            } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                failed = true;
                main.post(() -> stop(true));
            }
        });
    }

    private void resumeTicks() {
        if (finishing || !ready || pending || pausedForPicker || pausedAway) return;
        main.removeCallbacks(tick);
        main.postDelayed(tick, 125);
    }

    /** Follow OpenSAAB's own activities only. Other apps are never drawn; the clip pauses instead. */
    private void follow() {
        lifecycle = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityResumed(Activity a) {
                if (finishing) return;
                target = a;
                hookTouches(a);
                pausedAway = false;
                refresh();
                resumeTicks();
            }
            @Override public void onActivityPaused(Activity a) {
                if (a == target) { pausedAway = true; main.removeCallbacks(tick); }
            }
            @Override public void onActivityDestroyed(Activity a) { unhookTouches(a); }
            @Override public void onActivityCreated(Activity a, android.os.Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, android.os.Bundle b) {}
        };
        activity.getApplication().registerActivityLifecycleCallbacks(lifecycle);
    }

    /** Tap markers on secondary OpenSAAB screens; the main screen already forwards its touches. */
    private void hookTouches(Activity a) {
        if (a == activity || touchHooks.containsKey(a)) return;
        Window window = a.getWindow();
        Window.Callback original = window == null ? null : window.getCallback();
        if (original == null) return;
        Window.Callback hook = (Window.Callback) Proxy.newProxyInstance(Window.Callback.class.getClassLoader(),
                new Class<?>[]{Window.Callback.class}, (proxy, method, args) -> {
                    if ("dispatchTouchEvent".equals(method.getName()) && args != null && args.length == 1
                            && args[0] instanceof MotionEvent) tap(a, (MotionEvent) args[0]);
                    try { return method.invoke(original, args); }
                    catch (InvocationTargetException e) { throw e.getCause(); }
                });
        window.setCallback(hook);
        touchHooks.put(a, new Window.Callback[]{original, hook});
    }

    private void unhookTouches(Activity a) {
        Window.Callback[] pair = touchHooks.remove(a);
        if (pair == null || a.getWindow() == null) return;
        if (a.getWindow().getCallback() == pair[1]) a.getWindow().setCallback(pair[0]);
    }

    private long ms() { return (System.nanoTime() - baseNs) / 1_000_000L; }

    private void sample() {
        if (finishing || pending || pausedForPicker || pausedAway) return;
        if (ready && ms() >= Tech2VideoStore.LIMIT_MS) { stop(false); return; }
        if (!live(target)) { pausedAway = true; return; }
        View root = target.getWindow().getDecorView();
        if (root.getWidth() <= 0 || root.getHeight() <= 0 || !root.isAttachedToWindow()) {
            if (!ready && !live(activity)) { stop(false); return; }
            main.postDelayed(tick, 125);
            return;
        }
        long now = System.nanoTime();
        if (!ready) {
            baseNs = now;
            epoch = System.currentTimeMillis();
            ready = true;
            main.postDelayed(expire, Tech2VideoStore.LIMIT_MS);
        }
        final long us = (now - baseNs) / 1000L;
        if (us <= lastUs) { main.postDelayed(tick, 10); return; }
        if (us >= nextRefresh) {
            refresh();
            nextRefresh = (us/1_000_000L + 1) * 1_000_000L;
        }
        try {
            draw(root, us/1000, now);
        } catch (RuntimeException | OutOfMemoryError failure) {
            stop(true);
            return;
        }
        lastUs = us;
        pending = true;
        worker.execute(() -> {
            try { encoder.frame(bitmap, us); }
            catch (IOException | RuntimeException | OutOfMemoryError failure) { failed = true; }
            boolean error = failed;
            main.post(() -> {
                pending = false;
                if (finishing) return;
                if (error) { stop(true); return; }
                if (pausedForPicker || pausedAway) return;
                main.postDelayed(tick, Math.max(1,125 - (System.nanoTime() - now)/1_000_000L));
            });
        });
    }

    private void draw(View root, long ms, long now) {
        canvas.drawColor(0xff071525);
        root.getLocationOnScreen(origin);
        float scale = Math.min(W/(float)root.getWidth(), (H-BAR)/(float)root.getHeight());
        int save = canvas.save();
        canvas.translate((W-scale*root.getWidth())/2, (H-BAR-scale*root.getHeight())/2);
        canvas.scale(scale, scale);
        canvas.clipRect(0,0,root.getWidth(),root.getHeight());
        // Draw app content only. The Android compositor and input method are never sampled.
        View content = target.findViewById(android.R.id.content);
        if (content != indicator) {
            if (indicator != null) indicator.getOverlay().remove(dot);
            indicator = content;
            if (indicator != null) {
                int r = ButtonStyle.dp(target, 6);
                dot.setBounds(r, r, 3*r, 3*r);
                indicator.getOverlay().add(dot);
            }
        }
        layer(content);
        java.util.List<View> popups = popups(root);
        boolean lcdVin = VinPrivacy.hidden() && VinPrivacy.lcdShowsVin();
        // Backstop for any screen that displays a VIN directly; the original LCD is covered while it shows one.
        if (VinPrivacy.hidden()) privacy(content, lcdVin);
        for (View popup : popups) {
            Object params = popup.getLayoutParams();
            if (params instanceof android.view.WindowManager.LayoutParams) {
                android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) params;
                if ((lp.flags & android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 && lp.dimAmount > 0) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Math.round(Math.min(1f, lp.dimAmount) * 255) << 24);
                    canvas.drawRect(0, 0, root.getWidth(), root.getHeight(), paint);
                }
            }
            layer(popup);
            if (VinPrivacy.hidden()) privacy(popup, lcdVin);
        }
        if (touched != 0 && now - touched < 420_000_000L) {
            float x = touchX-origin[0], y = touchY-origin[1];
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x66ffce44);
            canvas.drawCircle(x,y,14/scale,paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xffffd349);
            paint.setStrokeWidth(2.5f/scale);
            canvas.drawCircle(x,y,14/scale,paint);
            paint.setStyle(Paint.Style.FILL);
        }
        canvas.restoreToCount(save);
        paint.setColor(0xff102335);
        canvas.drawRect(0,H-BAR,W,H,paint);
        paint.setColor(0xffff6267);
        canvas.drawCircle(15,H-36,5,paint);
        paint.setTextSize(17);
        paint.setColor(0xfff2f8ff);
        canvas.drawText(Tech2VideoStore.utc(epoch+ms),28,H-30,paint);
        paint.setColor(0xff94eddf);
        canvas.drawText("+"+Tech2VideoStore.elapsed(ms),W-126,H-30,paint);
        paint.setTextSize(14);
        paint.setColor(0xffb7ccdf);
        canvas.drawText("OpenSAAB   " + version,10,H-9,paint);
        if (!attempt.isEmpty()) canvas.drawText(attempt,W-121,H-9,paint);
    }

    /** OpenSAAB's own pop-up windows (dialogs, menus, sheets) above the foreground screen, bottom to top.
     * Android 10+ lists this process's windows publicly; other apps, the keyboard and system UI are never included. */
    private java.util.List<View> popups(View root) {
        java.util.List<View> out = new java.util.ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            for (View v : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                if (v == null || v == root || !v.isAttachedToWindow() || v.getWindowVisibility() != View.VISIBLE
                        || v.getWidth() <= 0 || v.getHeight() <= 0 || !v.isShown()) continue;
                // Another activity's main window behind this one is not a pop-up.
                if (v.getContext() instanceof Activity && v.getContext() != target) continue;
                Object params = v.getLayoutParams();
                if (params instanceof android.view.WindowManager.LayoutParams
                        && ((android.view.WindowManager.LayoutParams) params).type
                           == android.view.WindowManager.LayoutParams.TYPE_BASE_APPLICATION) continue;
                out.add(v);
            }
        } else {
            View sheet = Tech2Companion.videoLayer(target, false), prompt = Tech2Companion.videoLayer(target, true);
            if (sheet != null) out.add(sheet);
            if (prompt != null) out.add(prompt);
        }
        return out;
    }

    private void privacy(View view, boolean lcdVin) {
        if (view == null || !view.isShown()) return;
        CharSequence description = view.getContentDescription();
        if (lcdVin && description != null && description.toString().contains("firmware LCD")) {
            cover(view, 0, 0, view.getWidth(), view.getHeight(), "VIN hidden");
            return;
        }
        if (view instanceof TextView) maskText((TextView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) privacy(group.getChildAt(i), lcdVin);
        }
    }

    private void maskText(TextView text) {
        CharSequence value = text.getText();
        Layout layout = text.getLayout();
        if (layout == null || !VinPrivacy.contains(value)) return;
        java.util.regex.Matcher m = VinPrivacy.VIN.matcher(value);
        float dx = text.getTotalPaddingLeft() - text.getScrollX(), dy = text.getTotalPaddingTop() - text.getScrollY();
        while (m.find()) {
            int first = layout.getLineForOffset(m.start()), last = layout.getLineForOffset(m.end());
            for (int line = first; line <= last; line++) {
                float left = line == first ? layout.getPrimaryHorizontal(m.start()) : layout.getLineLeft(line);
                float right = line == last ? layout.getPrimaryHorizontal(m.end()) : layout.getLineRight(line);
                cover(text, dx + Math.min(left, right) - 2, dy + layout.getLineTop(line),
                        dx + Math.max(left, right) + 2, dy + layout.getLineBottom(line), null);
            }
        }
    }

    /** Opaque box in the view's own coordinates; never a blur, so nothing can be recovered. */
    private void cover(View view, float left, float top, float right, float bottom, String label) {
        view.getLocationOnScreen(location);
        int save = canvas.save();
        canvas.translate(location[0]-origin[0], location[1]-origin[1]);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xff1d2a38);
        canvas.drawRect(left, top, right, bottom, paint);
        if (label != null) {
            paint.setColor(0xfff2f8ff);
            paint.setTextSize(Math.max(12, (bottom - top) / 10));
            float w = paint.measureText(label);
            canvas.drawText(label, (left + right - w) / 2, (top + bottom) / 2, paint);
        }
        canvas.restoreToCount(save);
    }

    private void layer(View view) {
        if (view == null || !view.isShown() || !view.isLaidOut()) return;
        view.getLocationOnScreen(location);
        int save = canvas.save();
        canvas.translate(location[0]-origin[0], location[1]-origin[1]);
        canvas.clipRect(0,0,view.getWidth(),view.getHeight());
        view.draw(canvas);
        canvas.restoreToCount(save);
    }

    private void stop(boolean error) {
        if (finishing) return;
        finishing = true;
        if (indicator != null) indicator.getOverlay().remove(dot);
        main.removeCallbacks(tick);
        main.removeCallbacks(expire);
        if (lifecycle != null) activity.getApplication().unregisterActivityLifecycleCallbacks(lifecycle);
        for (Activity a : new java.util.ArrayList<>(touchHooks.keySet())) if (a != null) unhookTouches(a);
        refresh();
        worker.execute(() -> {
            boolean saved = false;
            try {
                if (!error && !failed && encoder != null && lastUs >= 0) {
                    encoder.finish();
                    validate(partial);
                    store.publish(partial, epoch);
                    saved = true;
                }
            } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                // A failed recording must not interrupt the reader or publish an invalid MP4.
            } finally {
                if (encoder != null) encoder.release();
                if (bitmap != null) bitmap.recycle();
                if (partial != null && partial.exists()) partial.delete();
            }
            String msg = saved ? "Video saved privately · " + Tech2VideoStore.utc(epoch)
                    : "Video not saved. Check storage or video encoder.";
            main.post(() -> {
                if (current == this) current = null;
                refresh();
                if (live(activity)) message(activity, msg);
            });
        });
    }

    static void validate(File path) throws IOException {
        MediaExtractor reader = new MediaExtractor();
        try {
            reader.setDataSource(path.getAbsolutePath());
            if (reader.getTrackCount() != 1) throw new IOException();
            MediaFormat track = reader.getTrackFormat(0);
            if (!"video/avc".equals(track.getString(MediaFormat.KEY_MIME))
                    || track.getInteger(MediaFormat.KEY_WIDTH) != W || track.getInteger(MediaFormat.KEY_HEIGHT) != H
                    || track.getLong(MediaFormat.KEY_DURATION) <= 0) throw new IOException();
            reader.selectTrack(0);
            if (reader.getSampleTime() < 0 || (reader.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0)
                throw new IOException();
        } finally { reader.release(); }
    }

    private static void message(Activity a, String msg) {
        if (live(a)) Toast.makeText(a, msg, Toast.LENGTH_LONG).show();
    }

    static boolean isRecording() { return current != null; }

    static void library(Activity a) {
        if (!live(a)) return;
        if (current != null) { message(a, "Stop video before playing a saved clip."); return; }
        Tech2VideoStore store = new Tech2VideoStore(a.getNoBackupFilesDir());
        worker.execute(() -> {
            try {
                File[] files = store.clips();
                String[] choices = new String[files.length];
                for (int i=0; i<files.length; i++) choices[i] = Tech2VideoStore.label(files[i]);
                a.runOnUiThread(() -> {
                    if (!live(a) || current != null) return;
                    AlertDialog.Builder menu = new AlertDialog.Builder(a).setTitle("Private videos · newest first")
                            .setNegativeButton("Done",null);
                    if (files.length == 0) menu.setMessage("No videos yet.");
                    else menu.setItems(choices,(d,i) -> review(a, store, files[i]));
                    menu.show();
                });
            } catch (IOException | RuntimeException error) {
                a.runOnUiThread(() -> message(a,"Unable to list videos."));
            }
        });
    }

    private static void review(Activity a, Tech2VideoStore store, File clip) {
        if (!live(a)) return;
        if (current != null) { message(a, "Stop video before playing a saved clip."); return; }
        VideoView video = new VideoView(a);
        // Android stacks the three dialog actions on narrow displays. Leave space
        // for those actions when VideoView switches to the decoded aspect ratio.
        FrameLayout preview = new FrameLayout(a) {
            @Override protected void onMeasure(int width, int height) {
                int window = a.getWindow().getDecorView().getHeight();
                int limit = Math.max(ButtonStyle.dp(a, 72), window - ButtonStyle.dp(a, 300));
                int available = MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED
                        ? limit : Math.min(limit, MeasureSpec.getSize(height));
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST));
            }
        };
        preview.addView(video, new FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER));
        AlertDialog player = new AlertDialog.Builder(a).setTitle(Tech2VideoStore.label(clip))
                .setView(preview).setPositiveButton("Done", null)
                .setNegativeButton("Share video", (d,w) -> shareOrUpload(a, clip))
                .setNeutralButton("Delete video", (d,w) ->
                    new AlertDialog.Builder(a).setTitle("Delete this private video?")
                    .setMessage("Serial recordings, timings and card snapshots will be kept.")
                    .setNegativeButton("Cancel",null)
                    .setPositiveButton("Delete",(dialog,which) -> worker.execute(() -> {
                        try { store.delete(clip); a.runOnUiThread(() -> message(a,"Video deleted.")); }
                        catch (IOException | RuntimeException e) {
                            a.runOnUiThread(() -> message(a,"Could not delete the video."));
                        }
                    })).show()).create();
        player.setOnDismissListener(d -> video.stopPlayback());
        player.show();
        Button share = player.getButton(AlertDialog.BUTTON_NEGATIVE);
        share.setEnabled(false);
        video.setOnPreparedListener(mp -> share.setEnabled(true));
        MediaController controls = new MediaController(a);
        video.setMediaController(controls);
        video.setOnErrorListener((mp,what,extra) -> {
            share.setEnabled(false);
            message(a,"Unable to play the video.");
            return true;
        });
        video.setVideoPath(clip.getAbsolutePath());
        video.start();
    }

    private static void shareOrUpload(Activity a, File clip) {
        String recent = Tech2VideoUpload.recentReportId(a.getFilesDir(), System.currentTimeMillis());
        if (recent != null && Tech2VideoUpload.attachedVideoId(a.getFilesDir(), recent) == null) {
            new AlertDialog.Builder(a).setTitle("Send private video")
                    .setItems(new String[]{
                            "Upload to OpenSAAB report " + recent,
                            "Share via another app"
                    }, (dialog, which) -> {
                        if (which == 0) Tech2VideoUploadUi.confirmAndUpload(a, recent, clip, null);
                        else VideoShareProvider.confirm(a, clip);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        VideoShareProvider.confirm(a, clip);
    }
}
