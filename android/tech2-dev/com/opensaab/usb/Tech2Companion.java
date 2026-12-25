// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.*;
import android.content.*;
import android.content.pm.ApplicationInfo;
import android.hardware.usb.*;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.opensaab.usb.Tech2Read.Route;
import static com.opensaab.usb.Tech2Console.Note;

/** Internal ARM64 variant only. UI and ownership transitions all run on the main thread. */
public final class Tech2Companion {
    private static Tech2Companion owner;
    private static boolean enableMacBridge;
    private boolean enableSimulation;
    private static String unresolved;
    private final Activity activity;
    private final UsbManager usb;
    private final Tech2Recovery recovery;
    private final Tech2WriteJournal writeJournal;
    private static final String INTERRUPTED = "The previous read was interrupted. Exit and release are unconfirmed.";
    private final LinearLayout content;
    // Serialize saves, reads and deletion even when a sheet has just been reopened.
    private static final Executor historyQueue = Executors.newSingleThreadExecutor();
    private final Button read, secondaryBtn, stop, history, recordings;
    private final Button adapterBtn, refreshBtn, moreBtn, backToHardwareBtn, detailsToggleBtn, exitRecoveryBtn, consoleToggleBtn;
    private final CheckBox record, capture;
    private final TextView state, detail, hint, sectionHeader;
    private final TextView cardBadge, cardVehicle, cardGuidance, cardDetails;
    private final LinearLayout adapterRow, simHeaderRow, statusCard, recordingOptions;
    private final ProgressBar progress;
    private final RequestGate confirmation = new RequestGate();
    private Dialog sheet;
    private AlertDialog prompt;
    private Route selected = Route.USB;
    private Tech2Cable adapter = Tech2Cable.KEYSPAN;
    private boolean lastWriteVerified = false;
    private boolean lastExitUnconfirmed = false;
    private boolean cardDetailsVisible = false;
    private boolean consoleExpanded = false;
    private boolean closed, listening;
    private Tech2Read attempt;
    private Tech2Write writeAttempt;
    private volatile CountDownLatch activeRestoreLatch;
    private SecurityHttpTransport activeSecurityHttp;
    private volatile boolean authorizingApi;
    private UsbDevice chosenDevice;
    private UsbDevice pendingReadPermissionDevice;
    private UsbDevice lastPhysicalDevice;
    private byte[] lastPhysicalSsa;
    private Tech2Status lastPhysicalStatus;
    private static final int PICK_IMAGE = 0x4b42;
    private static final int PICK_PHYSICAL_INJECT = 0x4b43;
    private static final int SAVE_PHYSICAL_BIN = 0x4b44;
    private final Tech2Console console = new Tech2Console();
    private final TextView clock, imageLabel;
    private final SessionSheet.Console consoleView;
    private final Button inject, init;
    private final LinearLayout binaryActions;
    private boolean choosing, injected;
    private int choosingRequest;
    private ImportJob loading;
    private Tech2Simulation.Image image = Tech2Simulation.Image.initial();
    private long started;
    private int displayed;

    public static boolean pickingDocument(Activity a) {
        return owner != null && owner.activity == a && !owner.closed && owner.choosing
                && owner.attempt == null && owner.writeAttempt == null && !owner.authorizingApi;
    }

    public static boolean documentResult(Activity a, int request, int result, Intent data) {
        if (!pickingDocument(a)) return false;
        if (request == PICK_IMAGE && owner.selected == Route.SIM) {
            owner.acceptDocument(result, data);
            return true;
        }
        if (request == PICK_PHYSICAL_INJECT && owner.selected == Route.USB) {
            owner.acceptPhysicalInjectDocument(result, data);
            return true;
        }
        if (request == SAVE_PHYSICAL_BIN && owner.selected == Route.USB) {
            owner.acceptPhysicalSaveDocument(result, data);
            return true;
        }
        return false;
    }

    public static boolean available(Activity activity) {
        if ((activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "com.opensaab.tech2.serialdev".equals(activity.getPackageName())
                && AppBuildProfile.installedVersion(activity).matches("0\\.3\\.0-dev\\.(slim|writeback|ch340)\\.[1-9][0-9]?")) {
            return true;
        }
        return AppBuildProfile.physicalTech2Enabled(activity);
    }

    public static View home(Activity a, Runnable emulator, Runnable physical, Runnable diagnostics, Runnable settings) {
        return available(a) ? new Tech2Home(a, emulator, physical, diagnostics, settings) : null;
    }

    public static View recordings(Activity a) { return Tech2Video.recordings(a, null); }
    public static Button videoButton(Activity a) { return Tech2Video.control(a); }
    public static void videoTouch(Activity a, MotionEvent event) { Tech2Video.tap(a, event); }
    public static void videoStop(Activity a) { Tech2Video.away(a); }
    public static void videoResume(Activity a) { Tech2Video.resumeFromPicker(a); }
    public static void videoDestroy(Activity a) { Tech2Video.destroy(a); }

    static View videoLayer(Activity a, boolean top) {
        if (owner == null || owner.activity != a || !owner.visible()) return null;
        Dialog dialog = top ? owner.prompt : owner.sheet;
        if (dialog == null || !dialog.isShowing() || dialog.getWindow() == null) return null;
        return dialog.getWindow().getDecorView();
    }

    private void markPromptTaps() {
        for (int which : new int[]{DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_POSITIVE,
                                  DialogInterface.BUTTON_NEUTRAL}) {
            Button b = prompt.getButton(which);
            if (b != null) b.setOnTouchListener((v, event) -> { videoTouch(activity, event); return false; });
        }
    }

    public static boolean busy() { return owner != null; }

    static boolean routeAllowed(Route route, boolean simulator, boolean bridge) {
        return route == Route.USB || (route == Route.SIM && simulator) || (route == Route.MAC && bridge);
    }

    public static void show(Activity activity) {
        if (busy() || !available(activity) || activity.isFinishing() || activity.isDestroyed()) return;
        owner = new Tech2Companion(activity);
        owner.present();
    }

    public static void stop(Activity activity) {
        if (owner != null && owner.activity == activity) owner.dismiss();
    }

    static void preferences(Activity activity, LinearLayout content) {
        if (!available(activity) || (activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
        TextView label = new TextView(activity);
        label.setText("Developer options");
        label.setTextColor(0xff8ed9d1);
        label.setTextSize(15);
        label.setPadding(0, SessionStyle.dp(activity, 20), 0, 0);
        content.addView(label);
        Switch toggle = new Switch(activity);
        toggle.setText("Enable Mac bridge");
        toggle.setTag("tech2-enable-mac-bridge");
        toggle.setTextColor(0xffedf4fa);
        toggle.setTextSize(16);
        toggle.setMinHeight(SessionStyle.dp(activity, 48));
        toggle.setChecked(enableMacBridge);
        toggle.setEnabled(!busy());
        toggle.setOnCheckedChangeListener((v, checked) -> enableMacBridge = checked);
        content.addView(toggle, new LinearLayout.LayoutParams(-1, -2));
        TextView note = new TextView(activity);
        note.setText("Show the Mac bridge in Physical Tech 2 until the app process ends. The offline simulator is available separately.");
        note.setTextColor(0xffb9cbd6);
        content.addView(note);
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, SessionStyle.dp(activity, 10), 0, 0);
        content.addView(view);
        return view;
    }

    private Button action(String text, boolean primary) {
        return action(content, text, primary);
    }

    private Button action(LinearLayout parent, String text, boolean primary) {
        Button b = new Button(activity);
        b.setText(text);
        SessionStyle.button(b, primary);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = SessionStyle.dp(activity, 10);
        parent.addView(b, p);
        return b;
    }

    private RadioButton option(RadioGroup group, String text, boolean current) {
        RadioButton button = new RadioButton(activity);
        button.setId(View.generateViewId());
        button.setText(text);
        button.setTextColor(0xffedf4fa);
        button.setMinHeight(SessionStyle.dp(activity, 48));
        button.setTextSize(14);
        group.addView(button, new RadioGroup.LayoutParams(0, -2, 1));
        if (current) group.check(button.getId());
        return button;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(activity);
        row.setBaselineAligned(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = SessionStyle.dp(activity, 8);
        content.addView(row, lp);
        return row;
    }

    private Button button(LinearLayout row, String text, boolean primary, Runnable run) {
        Button b = new Button(activity);
        b.setText(text);
        SessionStyle.button(b, primary);
        b.setOnClickListener(v -> run.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() != 0) lp.leftMargin = SessionStyle.dp(activity, 8);
        row.addView(b, lp);
        return b;
    }

    private Tech2Companion(Activity a) {
        activity = a;
        capture = new CheckBox(activity);
        recovery = new Tech2Recovery(new File(a.getNoBackupFilesDir(), "physical-tech2"));
        writeJournal = new Tech2WriteJournal(recovery.root);
        if (unresolved == null && recovery.interrupted()) unresolved = INTERRUPTED;
        usb = (UsbManager)a.getSystemService(Context.USB_SERVICE);
        content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        label(AppBuildProfile.programName(a), 12, 0xffa9bed0);

        sectionHeader = label("ADAPTER", 11, 0xff8fa7ba);
        sectionHeader.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);

        // Unified Adapter Bar: [Detected Adapter] [Refresh] [More ▾]
        adapterRow = row();
        adapterBtn = new Button(a);
        adapterBtn.setText("No adapter detected");
        SessionStyle.button(adapterBtn, false);
        adapterBtn.setOnClickListener(v -> chooseAttachedAdapter());
        adapterRow.addView(adapterBtn, new LinearLayout.LayoutParams(0, -2, 2.2f));
        refreshBtn = new Button(a);
        refreshBtn.setText("Refresh");
        SessionStyle.button(refreshBtn, false);
        refreshBtn.setOnClickListener(v -> refreshAdapters(true));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, -2, 1f);
        rlp.leftMargin = SessionStyle.dp(a, 6);
        adapterRow.addView(refreshBtn, rlp);
        moreBtn = new Button(a);
        moreBtn.setText("More ▾");
        SessionStyle.button(moreBtn, false);
        moreBtn.setOnClickListener(v -> showMoreMenu());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, -2, 1f);
        mlp.leftMargin = SessionStyle.dp(a, 6);
        adapterRow.addView(moreBtn, mlp);

        // Compact Simulation / Bridge Header (hidden in normal Hardware mode)
        simHeaderRow = row();
        backToHardwareBtn = button(simHeaderRow, "Back to hardware", false, () -> selectRoute(Route.USB));
        simHeaderRow.setVisibility(View.GONE);

        hint = label("", 12, 0xffb9cbd6);
        imageLabel = label("", 13, 0xff8ed9d1);
        binaryActions = row();
        inject = button(binaryActions, "Inject binary", false, this::chooseDocument);
        init = button(binaryActions, "Init binary", false, this::confirmInit);

        // Operation status & progress (compact, always readable)
        state = label("Ready", 16, 0xff8ed9d1);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        int pad = SessionStyle.dp(a, 10);
        state.setPadding(pad, pad, pad, pad);
        state.setBackgroundColor(0xff102e37);
        progress = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(714);
        content.addView(progress);
        clock = label("", 12, 0xffa9bed0);
        clock.setTypeface(android.graphics.Typeface.MONOSPACE);
        detail = label("", 13, 0xffedf4fa);

        // State-driven Primary + Secondary CTA Row (1 primary CTA at a time)
        LinearLayout primaryRow = row();
        read = button(primaryRow, "Read Security Status", true, this::onPrimaryAction);
        secondaryBtn = button(primaryRow, "Read Again", false, this::onSecondaryAction);
        secondaryBtn.setVisibility(View.GONE);
        stop = action("Stop and close", false);
        stop.setOnClickListener(v -> cancel());

        // Unified Card Status Box (hidden until a snapshot exists or recovery is needed)
        statusCard = new LinearLayout(a);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackgroundColor(0xff13222e);
        statusCard.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams scp = new LinearLayout.LayoutParams(-1, -2);
        scp.topMargin = SessionStyle.dp(a, 12);
        content.addView(statusCard, scp);

        LinearLayout cardHead = new LinearLayout(a);
        cardHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView cardTitle = new TextView(a);
        cardTitle.setText("CARD STATUS");
        cardTitle.setTextSize(11);
        cardTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        cardTitle.setTextColor(0xff8fa7ba);
        cardHead.addView(cardTitle, new LinearLayout.LayoutParams(-2, -2));
        cardBadge = new TextView(a);
        cardBadge.setTextSize(12);
        cardBadge.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        cardBadge.setTextColor(0xff8ed9d1);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1);
        blp.leftMargin = SessionStyle.dp(a, 10);
        cardHead.addView(cardBadge, blp);
        detailsToggleBtn = new Button(a);
        detailsToggleBtn.setText("Show details");
        SessionStyle.button(detailsToggleBtn, false);
        cardHead.addView(detailsToggleBtn, new LinearLayout.LayoutParams(-2, -2));
        statusCard.addView(cardHead);

        cardVehicle = new TextView(a);
        cardVehicle.setTextSize(15);
        cardVehicle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        cardVehicle.setTextColor(0xffedf4fa);
        cardVehicle.setPadding(0, SessionStyle.dp(a, 8), 0, 0);
        statusCard.addView(cardVehicle);

        cardGuidance = new TextView(a);
        cardGuidance.setTextSize(13);
        cardGuidance.setTextColor(0xffb9cbd6);
        cardGuidance.setPadding(0, SessionStyle.dp(a, 4), 0, 0);
        statusCard.addView(cardGuidance);

        exitRecoveryBtn = action(statusCard, "Exit Download Mode", false);
        exitRecoveryBtn.setOnClickListener(v -> confirmExitDownloadMode());
        exitRecoveryBtn.setVisibility(View.GONE);

        cardDetails = new TextView(a);
        cardDetails.setTextSize(12);
        cardDetails.setTypeface(android.graphics.Typeface.MONOSPACE);
        cardDetails.setTextColor(0xffd2e3ee);
        cardDetails.setPadding(0, SessionStyle.dp(a, 8), 0, 0);
        cardDetails.setVisibility(View.GONE);
        statusCard.addView(cardDetails);
        detailsToggleBtn.setOnClickListener(v -> {
            cardDetailsVisible = !cardDetailsVisible;
            cardDetails.setVisibility(cardDetailsVisible ? View.VISIBLE : View.GONE);
            detailsToggleBtn.setText(cardDetailsVisible ? "Hide details" : "Show details");
        });
        statusCard.setVisibility(View.GONE);

        // Collapsible Verbose Console · UTC (collapsed by default in hardware mode)
        consoleToggleBtn = action("Show console · UTC", false);
        consoleView = new SessionSheet.Console(a, "Console · UTC", console::text, console::clear);
        consoleView.setTag("tech2-verbose-console");
        consoleView.setVisibility(View.GONE);
        content.addView(consoleView, new LinearLayout.LayoutParams(-1, -2));
        consoleToggleBtn.setOnClickListener(v -> {
            consoleExpanded = !consoleExpanded;
            consoleView.setVisibility(consoleExpanded ? View.VISIBLE : View.GONE);
            consoleToggleBtn.setText(consoleExpanded ? "Hide console · UTC" : "Show console · UTC");
        });

        // Recording & diagnostics options (opened cleanly from More ▾ → Recording & history…)
        recordingOptions = new LinearLayout(activity);
        recordingOptions.setOrientation(LinearLayout.VERTICAL);
        record = new CheckBox(activity);
        record.setText("Record USB timings locally · last 5 attempts");
        record.setTextColor(0xffedf4fa);
        record.setMinHeight(SessionStyle.dp(activity, 48));
        recordingOptions.addView(record);
        capture.setText("Record next RS-232 exchange for replay");
        capture.setTextColor(0xffedf4fa);
        capture.setMinHeight(SessionStyle.dp(activity, 48));
        recordingOptions.addView(capture);
        TextView privacy = new TextView(a);
        privacy.setText("Includes USB timings and raw data that may contain a VIN. Private to this app. Keeps the last 5 recordings. Use Read directly so the entire exchange is recorded.");
        privacy.setTextSize(13);
        privacy.setTextColor(0xffb9cbd6);
        recordingOptions.addView(privacy);
        privacy.setVisibility(View.GONE);
        capture.setOnCheckedChangeListener((v, checked) -> {
            privacy.setVisibility(checked ? View.VISIBLE : View.GONE);
            if (visible()) controls();
        });
        history = action(recordingOptions, "View local USB timings", false);
        history.setOnClickListener(v -> showHistory());
        recordings = action(recordingOptions, "View local RS-232 recordings", false);
        recordings.setOnClickListener(v -> showRecordings());
        recordingOptions.addView(Tech2Video.recordings(a, null), new LinearLayout.LayoutParams(-1, -2));
    }

    private void note(Note n) {
        console.note(n);
        consoleView.refresh();
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            if (attempt == null || !visible()) return;
            elapsed();
            clock.postDelayed(this, 250);
        }
    };

    private void elapsed() {
        clock.setText(String.format(Locale.ROOT, "%d / 714 bytes   ·   %.1f s",
                displayed, (SystemClock.elapsedRealtime() - started) / 1000.0));
    }

    private void offerSimulator() {
        if (!visible() || attempt != null || writeAttempt != null || authorizingApi || unresolved != null) return;
        enableSimulation = true;
        selectRoute(Route.SIM);
        showProgress();
    }

    private void discardImage() {
        image.clear();
        image = Tech2Simulation.Image.initial();
        injected = false;
    }

    private void selectRoute(Route route) {
        if (!routeAllowed(route, enableSimulation, enableMacBridge)) return;
        if (route == Route.MAC && adapter == Tech2Cable.CH340) return;
        if (route != selected) clearCard();
        if (selected == Route.SIM && route != Route.SIM) discardImage();
        selected = route;
        capture.setChecked(false);
        if (route == Route.SIM) {
            consoleExpanded = true;
            consoleView.setVisibility(View.VISIBLE);
            consoleToggleBtn.setText("Hide console · UTC");
        }
        change();
    }

    private void clearCard() {
        if (lastPhysicalSsa != null) java.util.Arrays.fill(lastPhysicalSsa, (byte)0);
        lastPhysicalSsa = null;
        lastPhysicalDevice = null;
        lastPhysicalStatus = null;
        lastWriteVerified = false;
        statusCard.setVisibility(View.GONE);
    }

    private void selectCable(Tech2Cable next) {
        if (adapter == next) return;
        clearCard();
        confirmation.cancel();
        pendingReadPermissionDevice = null;
        chosenDevice = null;
        capture.setChecked(false);
        adapter = next;
    }

    /** Passive descriptor inventory only. Never switch cables under an operation or consent. */
    private void refreshAdapters(boolean userInitiated) {
        java.util.EnumSet<Tech2Cable> found = java.util.EnumSet.noneOf(Tech2Cable.class);
        if (usb != null) {
            for (UsbDevice dev : usb.getDeviceList().values()) {
                Tech2Cable candidate = Tech2Cable.identify(dev.getVendorId(), dev.getProductId());
                if (candidate != null) found.add(candidate);
            }
        }
        if (userInitiated && found.size() == 1 && selected == Route.USB
                && pendingReadPermissionDevice == null
                && attempt == null && writeAttempt == null && !authorizingApi) {
            selectCable(found.iterator().next());
        }
        updateAdapterBanner(found);
        if (userInitiated && visible()) {
            note(Note.DISCOVER);
            if (found.contains(adapter)) noteCable();
            controls();
        }
    }

    private void updateAdapterBanner(java.util.EnumSet<Tech2Cable> found) {
        if (selected != Route.USB) return;
        if (!found.isEmpty() && !found.contains(adapter)) {
            adapterBtn.setText("Choose adapter");
            VinPrivacy.text(hint, "Select the RS-232 cable connected to your Tech 2.");
            hint.setTextColor(0xffffcb85);
            return;
        }
        if (found.isEmpty()) {
            adapterBtn.setText("No adapter detected");
            VinPrivacy.text(hint, "Connect a Keyspan USA-19HS, FTDI or CH340 RS-232 cable, then tap Refresh.");
            hint.setTextColor(0xffb9cbd6);
            return;
        }
        adapterBtn.setText(adapter.label + " · Direct USB");
        if (adapter == Tech2Cable.KEYSPAN) {
            VinPrivacy.text(hint, "Verified USB-RS232 · Tech 2 will briefly restart (~4 s) during read.");
            hint.setTextColor(0xffb9cbd6);
        } else {
            VinPrivacy.text(hint, adapter == Tech2Cable.CH340
                    ? "Read-only · Verify the RS-232 cable and Tech 2 pinout."
                    : "Generic FTDI — verify this cable is connected to an idle Tech 2.");
            hint.setTextColor(0xffffcb85);
        }
    }

    private void chooseAttachedAdapter() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi) return;
        SessionSheet.Menu menu = new SessionSheet.Menu(activity);
        for (Tech2Cable cable : Tech2Cable.values()) {
            String label = String.format(Locale.ROOT, "%s (%04X:%04X)", cable.label, cable.vendor, cable.product);
            menu.add(label, () -> {
                selectCable(cable);
                noteCable();
                capture.setChecked(false);
                change();
            });
        }
        menu.show("Select USB-RS232 Adapter");
    }

    private void onPrimaryAction() {
        if (!visible() || attempt != null || writeAttempt != null || authorizingApi || choosing || loading != null) {
            if (attempt != null && attempt.waitingForRead()) prepare(false);
            return;
        }
        if (writeJournal.active()) {
            confirmRestoreFromJournal();
            return;
        }
        if (unresolved != null) {
            prepare(false);
            return;
        }
        if (adapter.writable && selected == Route.USB && lastPhysicalSsa != null && lastPhysicalStatus == Tech2Status.PRE_AUTH) {
            startAutoSecurityFlow();
            return;
        }
        prepare(false);
    }

    private void onSecondaryAction() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi || choosing || loading != null) return;
        if (adapter.writable && lastPhysicalSsa != null && lastPhysicalStatus == Tech2Status.POST_AUTH) {
            startAutoSecurityFlow();
        } else {
            prepare(false);
        }
    }

    private void showMoreMenu() {
        if (!visible() || attempt != null || writeAttempt != null || authorizingApi || choosing || loading != null) return;
        SessionSheet.Menu menu = new SessionSheet.Menu(activity);
        if (selected == Route.USB) {
            if (lastPhysicalSsa != null) {
                menu.add("Save .bin…", this::choosePhysicalSave);
            }
            if (adapter.writable && !writeJournal.active() && unresolved == null) {
                menu.add("Write .bin to Tech 2…", this::choosePhysicalInject);
            }
            if (adapter.writable && writeJournal.active()) {
                menu.add("Restore Backup…", this::confirmRestoreFromJournal);
            }
            if (adapter.writable) menu.add("Exit Download Mode", this::confirmExitDownloadMode);
            if (adapter.writable && !writeJournal.active() && unresolved == null) {
                menu.add("Init Blank (Reset to [INIT-AUTH])…", this::confirmPhysicalInit);
            }
            if (!writeJournal.active() && unresolved == null) {
                menu.add("Simulation (Offline)", this::offerSimulator);
            }
            if (enableMacBridge && adapter != Tech2Cable.CH340) {
                menu.add("Mac bridge", () -> selectRoute(Route.MAC));
            }
            menu.add("Recording & history…", () -> SessionSheet.show(activity, "Recording & history", recordingOptions));
        } else {
            menu.add("Back to Tech 2 hardware", () -> selectRoute(Route.USB));
            menu.add("Recording & history…", () -> SessionSheet.show(activity, "Recording & history", recordingOptions));
        }
        menu.show("More");
    }

    private void updateCardStatusBox(boolean verifiedWrite, String detailText) {
        if (selected != Route.USB || (lastPhysicalSsa == null && !lastExitUnconfirmed)) {
            statusCard.setVisibility(View.GONE);
            return;
        }
        statusCard.setVisibility(View.VISIBLE);
        exitRecoveryBtn.setVisibility(adapter.writable && lastExitUnconfirmed ? View.VISIBLE : View.GONE);
        if (lastPhysicalSsa == null) {
            cardBadge.setText("[RECOVERY]");
            cardBadge.setTextColor(0xffffcb85);
            VinPrivacy.text(cardVehicle, "Previous operation did not confirm exit");
            VinPrivacy.text(cardGuidance, adapter.writable
                    ? "Tap Exit Download Mode if the Tech 2 is still showing the download screen."
                    : "Check the handheld and confirm the cable is free before trying again.");
            VinPrivacy.text(cardDetails, detailText == null ? "" : detailText);
            return;
        }
        Tech2Status st = lastPhysicalStatus != null ? lastPhysicalStatus : Tech2Status.determine(lastPhysicalSsa);
        String vin = Tech2Write.strictVin(lastPhysicalSsa);
        cardBadge.setText(verifiedWrite ? "VERIFIED ON TECH 2" : "[" + st.label() + "]");
        if (st == Tech2Status.PRE_AUTH) cardBadge.setTextColor(0xffffd86b);
        else if (st == Tech2Status.POST_AUTH || verifiedWrite) cardBadge.setTextColor(0xff9af0c3);
        else if (st == Tech2Status.INIT_AUTH) cardBadge.setTextColor(0xffa9bed0);
        else cardBadge.setTextColor(0xffffab6b);

        VinPrivacy.text(cardVehicle, vin != null ? decodeSaabVinHeadline(vin) : "No vehicle identity in card region");
        if (!adapter.writable) {
            VinPrivacy.text(cardGuidance, "Read only · Authorization and card changes are unavailable with this cable.");
        } else if (st == Tech2Status.PRE_AUTH) {
            VinPrivacy.text(cardGuidance, "Security access request ready. Tap Get Security Access.");
        } else if (st == Tech2Status.POST_AUTH) {
            VinPrivacy.text(cardGuidance, verifiedWrite
                    ? "Write verified (714/714) · Tech 2 restarted. Ready to test on vehicle."
                    : "Authorization present on card. Continue on Tech 2, or tap Re-authorize… if codes are from a previous session.");
        } else if (st == Tech2Status.INIT_AUTH) {
            VinPrivacy.text(cardGuidance, "Blank card — collect a Security Access request on the vehicle, then tap Read Again.");
        } else {
            VinPrivacy.text(cardGuidance, "Card data could not be classified as a valid Saab security block.");
        }
        VinPrivacy.text(cardDetails, detailText == null ? "" : detailText);
        cardDetails.setVisibility(cardDetailsVisible ? View.VISIBLE : View.GONE);
        detailsToggleBtn.setText(cardDetailsVisible ? "Hide details" : "Show details");
    }

    private static String decodeSaabVinHeadline(String vin) {
        if (vin == null || vin.length() != 17) return vin == null ? "Unknown vehicle" : vin;
        String u = vin.toUpperCase(Locale.ROOT);
        String year;
        switch (u.charAt(9)) {
            case 'R': year = "1994"; break; case 'S': year = "1995"; break; case 'T': year = "1996"; break;
            case 'V': year = "1997"; break; case 'W': year = "1998"; break; case 'X': year = "1999"; break;
            case 'Y': year = "2000"; break; case '1': year = "2001"; break; case '2': year = "2002"; break;
            case '3': year = "2003"; break; case '4': year = "2004"; break; case '5': year = "2005"; break;
            case '6': year = "2006"; break; case '7': year = "2007"; break; case '8': year = "2008"; break;
            case '9': year = "2009"; break; case 'A': year = "2010"; break; case 'B': year = "2011"; break;
            default: year = ""; break;
        }
        String model;
        switch (u.charAt(3)) {
            case 'D': model = "Saab 900 / OG 9-3"; break;
            case 'E': model = "Saab 9-5"; break;
            case 'F': model = "Saab 9-3"; break;
            case 'G': model = "Saab 9-5 NG"; break;
            case 'C': model = "Saab 9000"; break;
            default: model = "Saab"; break;
        }
        String body;
        switch (u.charAt(5)) {
            case '4': body = "Sedan"; break; case '5': body = "SportCombi"; break;
            case '7': body = "Convertible"; break; case '3': body = "3-Door"; break;
            default: body = ""; break;
        }
        String engine;
        switch (u.charAt(7)) {
            case 'S': engine = "2.0T (B207)"; break; case 'Y': engine = "2.0T Aero (B207R)"; break;
            case 'U': engine = "2.8T V6 (B284)"; break; case 'H': engine = "2.0T (B205)"; break;
            case 'G': engine = "2.3T Aero (B235R)"; break; case 'E': engine = "2.3t (B235E)"; break;
            case 'W': engine = "1.9 TiD"; break; case 'D': engine = "2.0/2.3 (T5)"; break;
            default: engine = ""; break;
        }
        String trans;
        switch (u.charAt(6)) {
            case '5': trans = "5MT"; break; case '6': trans = "6MT"; break;
            case '9': trans = "5AT"; break; case '1': trans = "6AT"; break;
            case '8': trans = "4AT"; break; default: trans = ""; break;
        }
        StringBuilder sb = new StringBuilder();
        for (String p : new String[]{year, model, body, engine, trans}) {
            if (!p.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(p);
            }
        }
        return sb.length() == 0 ? vin : sb.toString();
    }

    private boolean canEditImage() {
        return visible() && selected == Route.SIM && attempt == null
                && unresolved == null && !choosing && loading == null;
    }

    private void confirmInit() {
        if (!canEditImage()) return;
        prompt = new AlertDialog.Builder(activity).setTitle("Init binary?")
            .setMessage("Restore the simulator’s clean 714-byte image. The original file and all physical reads stay unchanged.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Init binary", (d, w) -> {
                if (!canEditImage()) return;
                discardImage();
                reset("Initial image restored", "Run simulation to read the clean image.");
                note(Note.INIT);
                controls();
                showProgress();
            }).show();
        markPromptTaps();
    }

    private void chooseDocument() {
        if (!canEditImage()) return;
        choosing = true;
        controls();
        note(Note.PICK);
        reset("Choose a local binary", "Select one 714-byte file. No read starts automatically.");
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        try {
            Tech2Video.away(activity);
            activity.startActivityForResult(picker, PICK_IMAGE);
        } catch (RuntimeException unavailable) {
            choosing = false;
            importError(Note.IMPORT_FAILED, "No document picker available");
        }
    }

    private void importError(Note reason, String title) {
        note(reason);
        reset(title, "The simulator image is unchanged. Choose a local file of exactly 714 bytes.");
        controls();
        showProgress();
    }

    private void acceptDocument(int result, Intent data) {
        choosing = false;
        if (!canEditImage()) return;
        if (result != Activity.RESULT_OK) {
            importError(Note.PICK_CANCEL, "File selection cancelled");
            return;
        }
        android.net.Uri uri = data == null ? null : data.getData();
        ClipData clip = data == null ? null : data.getClipData();
        if (clip != null) {
            android.net.Uri single = clip.getItemCount() == 1 ? clip.getItemAt(0).getUri() : null;
            uri = uri == null || uri.equals(single) ? single : null;
        }
        if (uri == null || !"content".equals(uri.getScheme())) {
            importError(Note.IMPORT_FAILED, "Choose one local document");
            return;
        }
        loading = new ImportJob(this, uri);
        controls();
        reset("Loading binary", "Checking the simulator image…");
        showProgress();
        new Thread(loading, "Tech2ImageImport").start();
    }

    /** A slow document provider must not hold an Activity or block an Android lifecycle callback. */
    private static final class ImportJob implements Runnable {
        final java.lang.ref.WeakReference<Tech2Companion> target;
        final ContentResolver resolver;
        final android.net.Uri uri;
        final CancellationSignal signal = new CancellationSignal();
        volatile InputStream opened;

        ImportJob(Tech2Companion sheet, android.net.Uri uri) {
            this.target = new java.lang.ref.WeakReference<>(sheet);
            this.resolver = sheet.activity.getApplicationContext().getContentResolver();
            this.uri = uri;
        }

        void cancel() {
            new Thread(() -> {
                signal.cancel();
                InputStream stream = opened;
                if (stream != null) try { stream.close(); } catch (IOException ignored) {}
            }, "Tech2CancelImport").start();
        }

        public void run() {
            Tech2Simulation.Image candidate = null;
            Note outcome = Note.IMPORT_FAILED;
            try (android.content.res.AssetFileDescriptor fd = resolver.openAssetFileDescriptor(uri, "r", signal)) {
                if (fd == null) throw new IOException();
                try (InputStream stream = fd.createInputStream()) {
                    opened = stream;
                    signal.throwIfCanceled();
                    candidate = Tech2Simulation.Image.load(stream);
                }
                outcome = Note.LOADED;
            } catch (Tech2Simulation.Image.WrongSize wrong) {
                outcome = Note.INVALID_SIZE;
            } catch (IOException | RuntimeException failed) {
                outcome = Note.IMPORT_FAILED;
            } finally {
                opened = null;
            }
            Tech2Simulation.Image readImage = candidate;
            Note status = outcome;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                Tech2Companion sheet = target.get();
                if (sheet != null) sheet.finishImport(this, readImage, status);
                else if (readImage != null) readImage.clear();
            });
        }
    }

    private void finishImport(ImportJob token, Tech2Simulation.Image candidate, Note outcome) {
        boolean current = loading == token && !token.signal.isCanceled();
        if (loading == token) loading = null;
        if (!current || !canEditImage() || outcome != Note.LOADED || candidate == null) {
            if (candidate != null) candidate.clear();
            if (current && canEditImage()) importError(outcome, outcome == Note.INVALID_SIZE
                    ? "Wrong binary size" : "Could not open binary");
            return;
        }
        image.clear();
        image = candidate;
        injected = true;
        note(Note.LOADED);
        reset("Binary loaded · 714 bytes", "Run simulation to read this image. Init binary restores the original fixture.");
        controls();
        showProgress();
    }

    private void cancelImport() {
        choosing = false;
        ImportJob current = loading;
        loading = null;
        if (current != null) current.cancel();
    }

    private void showHistory() {
        if (attempt != null || !visible()) return;
        historyQueue.execute(() -> {
            String result;
            try { result = Tech2Trace.history(recovery.root); }
            catch (IOException | SecurityException e) { result = "Could not read private timings."; }
            String text = result.isEmpty() ? "No recorded attempts. Enable local timings before a Direct USB read." : result;
            activity.runOnUiThread(() -> {
                if (!visible() || attempt != null || (prompt != null && prompt.isShowing())) return;
                prompt = new AlertDialog.Builder(activity).setTitle("USB timings · newest first")
                        .setMessage(text).setPositiveButton("Done", null).show();
            });
        });
    }

    private void showRecordings() {
        if (attempt != null || !visible()) return;
        historyQueue.execute(() -> {
            String result;
            try { result = Tech2Exchange.history(recovery.root); }
            catch (IOException | SecurityException e) { result = "Could not read private recordings."; }
            final String summary = result;
            activity.runOnUiThread(() -> {
                if (!visible() || attempt != null || (prompt != null && prompt.isShowing())) return;
                AlertDialog.Builder view = new AlertDialog.Builder(activity).setTitle("RS-232 recordings · newest first")
                        .setMessage(summary.isEmpty() ? "No local recordings. Select Direct USB and enable recording before the read." :
                                summary + "\n\nPrivate files for offline replay. Times are UTC.")
                        .setPositiveButton("Done", null);
                if (!summary.isEmpty()) view.setNeutralButton("Delete recordings", (d,w) -> confirmClearRecordings());
                prompt = view.show();
            });
        });
    }

    private void confirmClearRecordings() {
        if (attempt != null || !visible()) return;
        prompt = new AlertDialog.Builder(activity).setTitle("Delete all RS-232 recordings?")
                .setMessage("This removes the private exchange files. Saved card reads and USB timings will be kept.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d,w) -> {
                    if (attempt != null || !visible()) return;
                    historyQueue.execute(() -> {
                        try { Tech2Exchange.clear(recovery.root); notifyUser("RS-232 recordings deleted."); }
                        catch (IOException | SecurityException e) { notifyUser("Could not delete all recordings."); }
                    });
                }).show();
    }

    private void notifyUser(String text) {
        activity.runOnUiThread(() -> {
            if (visible()) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
        });
    }

    private void showProgress() {
        content.post(() -> {
            if (visible() && content.getParent() instanceof ScrollView)
                ((ScrollView)content.getParent()).scrollTo(0, 0);
        });
    }

    private void present() {
        sheet = SessionSheet.show(activity, "Physical Tech 2", content);
        sheet.setOnDismissListener(d -> dismiss());
        IntentFilter filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(activity.getPackageName() + ".SERIAL_PERMISSION");
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(detached, filter, Context.RECEIVER_NOT_EXPORTED);
        else activity.registerReceiver(detached, filter);
        listening = true;
        refreshAdapters(true);
        change();
    }

    private final BroadcastReceiver detached = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
            String action = i.getAction();
            if ((activity.getPackageName() + ".SERIAL_PERMISSION").equals(action)) {
                UsbDevice pending = pendingReadPermissionDevice;
                pendingReadPermissionDevice = null;
                if (pending == null || !visible() || selected != Route.USB
                        || attempt != null || writeAttempt != null || authorizingApi
                        || choosing || loading != null || unresolved != null || writeJournal.active()) {
                    return;
                }
                UsbDevice grantedDev = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                // Immutable pending intents may not carry extras. Recheck the actual grant
                // against the exact attachment before showing a fresh consent prompt.
                boolean granted;
                try {
                    granted = Tech2UsbPort.sameDevice(pending, Tech2UsbPort.select(usb, adapter))
                            && usb.hasPermission(pending);
                } catch (IOException | SecurityException e) { granted = false; }
                if (!granted || (grantedDev != null && !Tech2UsbPort.sameDevice(pending, grantedDev))) {
                    reset("USB permission denied", "Grant USB access before reading the Tech 2.");
                    state.setTextColor(0xffffcb85);
                    controls();
                    return;
                }
                chosenDevice = pending;
                note(Note.READY);
                confirmRead(new Tech2Read(Route.USB, adapter), false);
                return;
            }
            if (!UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) return;
            pendingReadPermissionDevice = null;
            refreshAdapters(false);
            if (chosenDevice == null) { controls(); return; }
            UsbDevice gone = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (gone != null && !chosenDevice.equals(gone)) return;
            note(Note.DETACH);
            clearCard();
            change();
            if (attempt == null && unresolved == null) reset("USB disconnected", "Connect the cable and request a fresh read.");
            showProgress();
        }
    };

    private void reset(String title, String message) {
        progress.setProgress(0);
        clock.setVisibility(View.GONE);
        state.setTextColor(0xff8ed9d1);
        VinPrivacy.text(state, title);
        VinPrivacy.text(detail, message);
    }

    private void controls() {
        boolean reading = attempt != null;
        boolean writing = writeAttempt != null;
        boolean running = reading || writing || authorizingApi;
        boolean waiting = reading && attempt.waitingForRead();
        boolean busy = running || choosing || loading != null;
        boolean sim = selected == Route.SIM;
        boolean direct = selected == Route.USB;
        boolean journalActive = writeJournal.active();
        boolean flashLocked = writing && writeAttempt.isCancelLocked();

        sectionHeader.setText(sim ? "SIMULATION" : selected == Route.MAC ? "MAC BRIDGE" : "ADAPTER");
        adapterRow.setVisibility(direct ? View.VISIBLE : View.GONE);
        simHeaderRow.setVisibility(direct ? View.GONE : View.VISIBLE);
        adapterBtn.setEnabled(!busy);
        refreshBtn.setEnabled(!busy);
        moreBtn.setEnabled(!busy);
        backToHardwareBtn.setEnabled(!busy);

        imageLabel.setVisibility(sim ? View.VISIBLE : View.GONE);
        imageLabel.setText(injected ? "Injected image · 714 bytes in memory" : "Initial image · 714 bytes");
        binaryActions.setVisibility(sim ? View.VISIBLE : View.GONE);
        inject.setEnabled(!busy && unresolved == null);
        init.setEnabled(!busy && unresolved == null);
        progress.setVisibility(running || sim ? View.VISIBLE : View.GONE);

        // State-driven Primary + Secondary CTA (exact parity with macOS)
        if (journalActive && direct) {
            read.setText(adapter.writable ? "Restore Backup" : "Restore requires a writable adapter");
            read.setEnabled(!busy && adapter.writable);
            secondaryBtn.setVisibility(View.GONE);
        } else if (unresolved != null) {
            read.setText("Review cleanup");
            read.setEnabled(!busy);
            secondaryBtn.setVisibility(View.GONE);
        } else if (sim) {
            read.setText("Run simulation");
            read.setEnabled(!busy || waiting);
            secondaryBtn.setVisibility(View.GONE);
        } else if (direct && adapter.writable && lastPhysicalSsa != null && lastPhysicalStatus == Tech2Status.PRE_AUTH) {
            read.setText("Get Security Access");
            read.setEnabled(!busy);
            secondaryBtn.setText("Read Again");
            secondaryBtn.setVisibility(View.VISIBLE);
            secondaryBtn.setEnabled(!busy);
        } else if (direct && adapter.writable && lastPhysicalSsa != null && lastPhysicalStatus == Tech2Status.POST_AUTH) {
            read.setText(capture.isChecked() ? "Read and record" : "Read Again");
            read.setEnabled(!busy || waiting);
            secondaryBtn.setText("Re-authorize…");
            secondaryBtn.setVisibility(View.VISIBLE);
            secondaryBtn.setEnabled(!busy);
        } else if (direct && lastPhysicalSsa != null) {
            read.setText(capture.isChecked() ? "Read and record" : "Read Again");
            read.setEnabled(!busy || waiting);
            secondaryBtn.setVisibility(View.GONE);
        } else {
            read.setText(capture.isChecked() ? "Read and record" : "Read Security Status");
            read.setEnabled(!busy || waiting);
            secondaryBtn.setVisibility(View.GONE);
        }

        exitRecoveryBtn.setVisibility(adapter.writable && direct && lastExitUnconfirmed && !busy ? View.VISIBLE : View.GONE);
        exitRecoveryBtn.setEnabled(!busy);
        record.setEnabled(!busy && direct);
        capture.setEnabled(!busy && direct);
        record.setVisibility(direct ? View.VISIBLE : View.GONE);
        capture.setVisibility(direct ? View.VISIBLE : View.GONE);
        history.setEnabled(!busy);
        recordings.setEnabled(!busy);

        stop.setVisibility(running || loading != null ? View.VISIBLE : View.GONE);
        stop.setText(loading != null ? "Cancel import"
                : flashLocked ? "Flashing — cannot cancel yet"
                : authorizingApi ? "Cancel API request"
                : waiting ? "Disconnect" : "Stop and close");
        stop.setEnabled(loading != null || authorizingApi
                || (reading && !attempt.cancelled())
                || (writing && !flashLocked));
        if (running) sheet.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else sheet.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void noteCable() {
        switch (adapter) {
            case KEYSPAN: note(Note.KEYSPAN); break;
            case FTDI: note(Note.FTDI); break;
            case CH340: note(Note.CH340); break;
        }
    }

    private void change() {
        confirmation.cancel();
        pendingReadPermissionDevice = null;
        if (prompt != null) prompt.dismiss();
        chosenDevice = null;
        if (selected == Route.SIM) {
            VinPrivacy.text(hint, "Offline simulation · Local memory only. Leaving Simulation clears the image.");
            hint.setTextColor(0xffb9cbd6);
        } else if (selected == Route.MAC) {
            VinPrivacy.text(hint, "Requires the local Mac helper. A physical Android device also needs a reverse tunnel.");
            hint.setTextColor(0xffb9cbd6);
        } else {
            refreshAdapters(false);
        }
        if (attempt != null) { cancel(); return; }
        if (loading != null || choosing) cancelImport();
        note(selected == Route.SIM ? Note.SIM : selected == Route.MAC ? Note.MAC : Note.USB);
        if (selected != Route.USB) noteCable();
        Tech2Video.mark(activity, null);
        reset(unresolved == null ? "Ready · " + selected.label : "Check previous session",
              unresolved == null ? (selected == Route.SIM ? "No hardware access" : "No current card read") : unresolved);
        if (unresolved != null) note(Note.REVIEW);
        updateCardStatusBox(lastWriteVerified, cardDetails.getText().toString());
        controls();
    }

    private void cancel() {
        pendingReadPermissionDevice = null;
        if (loading != null) {
            cancelImport();
            importError(Note.PICK_CANCEL, "Import cancelled");
            return;
        }
        if (authorizingApi) {
            authorizingApi = false;
            SecurityHttpTransport http = activeSecurityHttp;
            if (http != null) http.disconnectActive();
            reset("OpenSAAB API request cancelled", "No data was written to the Tech 2.");
            controls();
            showProgress();
            return;
        }
        if (writeAttempt != null) {
            boolean immediate = writeAttempt.requestCancel();
            if (!immediate) {
                VinPrivacy.text(state, "Flashing — cannot cancel until 714/714 verification finishes");
                VinPrivacy.text(detail, "Keep USB connected so the card is not left half-written.");
            } else {
                VinPrivacy.text(state, "Stopping write session…");
                VinPrivacy.text(detail, "Waiting for safe transport release.");
            }
            controls();
            showProgress();
            return;
        }
        if (attempt == null) return;
        if (!attempt.cancelled()) note(Note.STOP);
        attempt.cancel();
        VinPrivacy.text(state, "Stopping · " + attempt.route.label);
        VinPrivacy.text(detail, "Waiting for release. No new read will start automatically.");
        controls();
        showProgress();
    }

    private void dismiss() {
        if (closed) return;
        closed = true;
        pendingReadPermissionDevice = null;
        cancelImport();
        authorizingApi = false;
        SecurityHttpTransport http = activeSecurityHttp;
        if (http != null) http.disconnectActive();
        image.clear();
        clock.removeCallbacks(tick);
        consoleView.clearDisplay();
        confirmation.cancel();
        if (prompt != null) prompt.dismiss();
        CountDownLatch pendingLatch = activeRestoreLatch;
        if (pendingLatch != null) pendingLatch.countDown();
        if (listening) activity.unregisterReceiver(detached);
        if (attempt != null) attempt.cancel();
        if (writeAttempt != null) writeAttempt.requestCancel();
        if (attempt == null && writeAttempt == null && owner == this) owner = null;
        if (sheet.isShowing()) sheet.dismiss();
    }

    private boolean visible() {
        return owner == this && !closed && sheet.isShowing() && !activity.isDestroyed() && !activity.isFinishing();
    }

    private void prepare(boolean connectFirst) {
        if (!visible() || choosing || loading != null) return;
        if (attempt != null) {
            if (!connectFirst && attempt.waitingForRead()) {
                if (selected == Route.SIM) startConnected(attempt);
                else confirmRead(attempt, true);
            }
            return;
        }
        if (connectFirst && (capture.isChecked() || selected == Route.MAC)) return;
        showProgress();
        if (unresolved != null) {
            note(Note.REVIEW);
            prompt = new AlertDialog.Builder(activity).setTitle("Check the previous connection")
                .setMessage(unresolved + "\nCheck the handheld menu and confirm the previous cable is free before trying again.")
                .setNegativeButton("Cancel", null).setPositiveButton("Checked and idle", (d,w) -> {
                    if (!visible()) return;
                    unresolved = recovery.clear() ? null : "Could not clear the previous read. Check private storage.";
                    if (unresolved == null) note(Note.CHECKED);
                    change();
                }).show();
            markPromptTaps();
            return;
        }
        confirmation.cancel();
        chosenDevice = null;
        Tech2Video.mark(activity, null);
        note(Note.RESET);
        reset("Ready · " + selected.label, "No current card read");
        if (selected == Route.USB) { clearCard(); controls(); }
        Tech2Read next = new Tech2Read(selected, adapter);
        next.connectFirst = connectFirst;
        if (selected == Route.SIM) { begin(next, new Tech2Simulation(adapter, image), false); return; }
        if (selected == Route.USB) {
            refreshAdapters(false);
            note(Note.DISCOVER);
            try {
                if (usb == null) throw new IOException();
                chosenDevice = Tech2UsbPort.select(usb, adapter);
                if (!usb.hasPermission(chosenDevice)) {
                    PendingIntent pi = PendingIntent.getBroadcast(activity, 0,
                        new Intent(activity.getPackageName()+".SERIAL_PERMISSION").setPackage(activity.getPackageName()),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                    pendingReadPermissionDevice = connectFirst ? null : chosenDevice;
                    usb.requestPermission(chosenDevice, pi);
                    note(Note.PERMISSION);
                    reset("USB permission requested", connectFirst
                            ? "Grant access, then try again."
                            : "Grant USB access to continue into Read Security Status.");
                    return;
                }
            } catch (IOException | RuntimeException e) {
                note(Note.UNAVAILABLE);
                reset("USB unavailable", "Connect one matching cable and tap Refresh.");
                state.setTextColor(0xffffcb85);
                return;
            }
            note(Note.READY);
            if (connectFirst) {
                long id = confirmation.begin();
                UsbDevice device = chosenDevice;
                prompt = new AlertDialog.Builder(activity).setTitle("Connect adapter?")
                    .setMessage(next.cable() + "\nOpen and configure the USB adapter. No handheld read starts until you choose Read and confirm. Disconnect or wait 60 seconds to release it.")
                    .setNegativeButton("Cancel", (d,w) -> confirmation.cancel())
                    .setOnCancelListener(d -> confirmation.cancel())
                    .setPositiveButton("Connect", (d,w) -> {
                        if (visible() && confirmation.consume(id) && selected == next.route && adapter == next.adapter)
                            begin(next, new Tech2UsbPort(usb, device, next), false);
                    }).show();
                markPromptTaps();
                return;
            }
        }
        confirmRead(next, false);
    }

    private void startConnected(Tech2Read job) {
        if (attempt != job || !visible() || !job.allowRead()) return;
        note(Note.START);
        started = SystemClock.elapsedRealtime();
        VinPrivacy.text(state, "Waiting for first response");
        VinPrivacy.text(detail, job.cable());
        elapsed();
        controls();
        showProgress();
    }

    private void confirmRead(Tech2Read next, boolean connected) {
        long id = confirmation.begin();
        note(Note.CONFIRM);
        UsbDevice device = chosenDevice;
        boolean recording = !connected && next.route == Route.USB && capture.isChecked();
        prompt = new AlertDialog.Builder(activity).setTitle("Read once?")
            .setMessage(next.source() + "\nUse a powered, idle handheld."
                    + (adapter == Tech2Cable.CH340 ? " Confirm that this is an RS-232 cable wired for the Tech 2. CH340 is read-only (verified on one repinned Tech 2 cable)." : "")
                    + (selected == Route.USB && adapter == Tech2Cable.FTDI ? " Close other USB serial apps first." : "")
                    + (selected == Route.USB && (adapter == Tech2Cable.FTDI || adapter == Tech2Cable.CH340) ? " If the handheld stays silent for two seconds, the app may send one more entry request." : "")
                    + " The read requests a warm restart. A stopped read can leave download mode active. Real 714-byte reads are saved privately and may contain a VIN."
                    + (recording ? "\n\nRecord this attempt, including any partial card data and VIN, for local replay? Only the last five recordings are kept." : ""))
            .setNegativeButton("Cancel", (d,w) -> decline(id))
            .setOnCancelListener(d -> decline(id))
            .setPositiveButton(recording ? "Read and record" : "Read once", (d,w) -> {
                if (!visible() || !confirmation.consume(id) || next.route != selected || next.adapter != adapter) return;
                if (connected) startConnected(next);
                else if (next.route == Route.USB) begin(next, new Tech2UsbPort(usb, device, next), recording);
                else if (next.route == Route.MAC && enableMacBridge) {
                    boolean emulator = Build.HARDWARE.equals("ranchu") || Build.HARDWARE.equals("goldfish")
                        || Build.FINGERPRINT.contains("emulator") || Build.MODEL.startsWith("sdk_gphone");
                    begin(next, new Tech2MacPort(emulator, adapter), false);
                }
            }).show();
        markPromptTaps();
    }

    private void decline(long id) {
        if (!visible() || !confirmation.consume(id)) return;
        note(Note.DECLINED);
        if (attempt == null) reset("Read cancelled", "No connection opened.");
        else if (attempt.waitingForRead()) {
            VinPrivacy.text(state, "Connected · Read cancelled");
            VinPrivacy.text(detail, "Choose Read or Disconnect. The idle timer is still running.");
        }
    }

    private void begin(Tech2Read job, Tech2Port port, boolean recording) {
        if (attempt != null || !visible()) return;
        Tech2Video.mark(activity, null);
        consoleView.compact();
        note(job.connectFirst ? Note.CONNECT : Note.START);
        job.trace.monitor = (event, count, utc, nanos) -> activity.runOnUiThread(() -> {
            if (!visible() || (attempt != job && event != Tech2Trace.Event.START)) return;
            console.event(event, count, utc, nanos);
            consoleView.refresh();
            if (job.cancelled()) return;
            switch (event) {
                case CONFIGURED: if (!job.connectFirst) VinPrivacy.text(state, "Waiting for first response"); break;
                case ENTRY_ACK: VinPrivacy.text(state, "Reading · " + job.route.label); break;
                case CLOSE: VinPrivacy.text(state, "Closing transport"); break;
                case CLOSED: VinPrivacy.text(state, "Checking result"); break;
                default: break;
            }
        });
        if (job.route == Route.USB) noteCable();
        if (job.route == Route.USB && (record.isChecked() || recording)) {
            String version = AppBuildProfile.installedVersion(activity);
            job.trace.enable(version, job.adapter);
            Tech2Video.mark(activity, job.trace.id());
            if (recording) {
                capture.setChecked(false);
                job.exchange.enable(version, job.adapter, job.trace.id());
                if (!job.exchange.enabled()) {
                    note(Note.CAPTURE_ERROR);
                    reset("Recording unavailable", "No read started. Check the installed app version.");
                    return;
                }
            }
        }
        attempt = job;
        reset("Opening · " + job.route.label, job.cable());
        started = SystemClock.elapsedRealtime();
        displayed = 0;
        clock.setVisibility(View.VISIBLE);
        tick.run();
        controls();
        showProgress();
        new Thread(() -> {
            boolean guarded = job.route != Route.SIM;
            if (guarded && !recovery.arm()) {
                try { port.close(); job.released = true; } catch (IOException | RuntimeException ignored) {}
                job.error = "Check private storage before reading";
                activity.runOnUiThread(() -> finish(job, false));
                return;
            }
            job.run(port, recovery.root, (n, fixture) -> activity.runOnUiThread(() -> {
                if (attempt != job || job.cancelled() || !visible()) return;
                displayed = n;
                elapsed();
                progress.setProgress(n);
                if (job.waitingForRead()) {
                    note(Note.ONLINE);
                    VinPrivacy.text(state, fixture ? "Simulator connected" : "USB adapter connected");
                    VinPrivacy.text(detail, job.cable() + " · Choose Read or Disconnect. Idle limit 60 s.");
                    started = SystemClock.elapsedRealtime();
                    controls();
                    return;
                }
                if (n == 714) {
                    note(Note.WAIT);
                    VinPrivacy.text(state, "Waiting for exit acknowledgment");
                } else if (n > 0) {
                    VinPrivacy.text(state, fixture ? "Simulation · reading image" : "Reading · " + job.route.label);
                }
                VinPrivacy.text(detail, job.cable() + (fixture ? " · Simulated" : ""));
            }));
            activity.runOnUiThread(() -> finish(job, guarded));
        }, "Tech2Read").start();
    }

    private void finish(Tech2Read job, boolean guarded) {
        clock.removeCallbacks(tick);
        boolean current = attempt == job && visible() && selected == job.route && adapter == job.adapter;
        boolean success = job.deliver(current);
        job.trace.monitor = null;
        if (job.trace.enabled()) {
            historyQueue.execute(() -> {
                if (job.exchange.enabled()) {
                    try {
                        job.exchange.save(recovery.root, job, success);
                        postNote(job.exchange.truncated() ? Note.CAPTURE_ERROR : Note.CAPTURE_SAVED);
                        notifyUser(job.exchange.truncated() ? "RS-232 recording truncated. Replay is incomplete." :
                                "RS-232 recording saved locally · " + job.trace.id().substring(0,8));
                    } catch (IOException | SecurityException e) {
                        postNote(Note.CAPTURE_ERROR);
                        notifyUser("Could not save RS-232 recording.");
                    }
                }
                try {
                    Tech2Trace.save(recovery.root, job, success);
                    postNote(Note.TIMING_SAVED);
                }
                catch (IOException | SecurityException e) {
                    postNote(Note.TIMING_ERROR);
                    activity.runOnUiThread(() -> {
                        if (visible()) Toast.makeText(activity, "Could not save USB timings.", Toast.LENGTH_LONG).show();
                    });
                }
            });
        }
        if (attempt != job) return;
        confirmation.cancel();
        if (prompt != null && prompt.isShowing()) prompt.dismiss();
        attempt = null;
        String cleanup = (!job.sent ? "No serial request" : job.exited ? "Exit acknowledged" : "Exit unconfirmed")
                + (job.released ? " · Transport closed" : " · Release unconfirmed");
        if (!job.simulated && (!job.released || (job.sent && !job.exited))) {
            unresolved = job.source() + "\n" + cleanup;
        } else if (guarded && !recovery.clear()) {
            unresolved = "Could not clear the previous read. Check private storage.";
        } else if (!guarded && recovery.interrupted()) {
            unresolved = INTERRUPTED;
        }
        if (!visible()) {
            if (owner == this) owner = null;
            return;
        }
        boolean idleClose = job.connectFirst && !job.sent && job.cancelled() && job.released;
        if (job.idleExpired) note(Note.IDLE);
        if (!job.sent) note(Note.NOT_SENT);
        else if (!job.exited) note(Note.NO_EXIT);
        if (!job.released) note(Note.NO_RELEASE);
        if (!current) note(Note.DISCARDED);
        note(idleClose ? Note.DISCONNECT : success ? (job.simulated ? Note.SIM_DONE : Note.SAVED)
                : job.cancelled() ? Note.STOPPED : Note.INCOMPLETE);
        if (unresolved != null) note(Note.REVIEW);
        controls();
        showProgress();
        if (idleClose && unresolved == null) {
            reset(job.idleExpired ? "Disconnected · idle limit" : "Disconnected", job.source() + "\n" + cleanup);
            return;
        } else if (success) {
            lastWriteVerified = false;
            lastExitUnconfirmed = (!job.simulated && job.sent && !job.exited);
            if (!job.simulated && job.route == Route.USB && job.savedFile != null && job.savedFile.isFile()) {
                try {
                    byte[] raw = Files.readAllBytes(job.savedFile.toPath());
                    if (raw.length == Tech2Write.SSA_LEN) {
                        lastPhysicalSsa = raw;
                        lastPhysicalStatus = job.status;
                        lastPhysicalDevice = chosenDevice;
                    }
                } catch (IOException ignored) {}
            }
            cardDetailsVisible = false;
            controls();
            progress.setProgress(714);
            state.setTextColor(0xff9af0c3);
            StringBuilder meta = new StringBuilder();
            if (!job.simulated && lastPhysicalSsa != null) {
                String vin = Tech2Write.strictVin(lastPhysicalSsa);
                if (vin != null) meta.append("VIN: ").append(vin).append("\n");
                String immo = decodeAsciiTrimmed(lastPhysicalSsa, 0x26, 4);
                String info = decodeAsciiTrimmed(lastPhysicalSsa, 0x2a, 4);
                meta.append("Immo: ").append(immo.isEmpty() ? (job.status == Tech2Status.PRE_AUTH ? "Pending" : "—") : immo)
                    .append(" · Info: ").append(info.isEmpty() ? (job.status == Tech2Status.PRE_AUTH ? "Pending" : "—") : info).append("\n");
                try {
                    meta.append("SHA-256: ").append(Tech2WriteJournal.sha256(lastPhysicalSsa).substring(0, 12))
                        .append("… · big-endian 0x81\n");
                } catch (IOException ignored) {}
            }
            meta.append(job.source()).append("\n")
                .append(DateFormat.getDateTimeInstance().format(new Date(job.observedAt))).append("\n")
                .append(cleanup).append("\n")
                .append(job.simulated ? "Simulation only · No saved card or vehicle result"
                        : "Vehicle authorization unknown until tested on car.");
            VinPrivacy.text(state, job.simulated ? "Simulation complete · 714 bytes"
                    : job.exited ? "Read complete · Exit acknowledged" : "Read returned · Exit unconfirmed");
            VinPrivacy.text(detail, job.simulated ? meta.toString() : cleanup);
            updateCardStatusBox(false, meta.toString());
        } else {
            lastExitUnconfirmed = (!job.simulated && job.sent && !job.exited);
            String failDetail = job.source() + "\n" + job.received + " / 714 bytes validated · No current card read\n"
                    + (job.cancelled() ? "" : job.error + "\n") + cleanup
                    + (unresolved == null ? "" : "\nCheck the previous connection before retrying.");
            reset(job.cancelled() ? "Stopped · " + job.route.label : "Read incomplete", failDetail);
            state.setTextColor(0xffffcb85);
            progress.setProgress(job.received);
            updateCardStatusBox(false, failDetail);
        }
        displayed = job.received;
        clock.setVisibility(View.VISIBLE);
        elapsed();
    }

    private void postNote(Note n) {
        activity.runOnUiThread(() -> { if (visible()) note(n); });
    }

    // -------------------------------------------------------------------------
    // Physical Tech 2 NoMoreGlobal-parity actions (Fire hardware, never Simulation)
    // -------------------------------------------------------------------------

    private UsbDevice requirePhysicalUsbForWrite(boolean requireSameAsLastRead) {
        if (!adapter.writable) {
            reset("Read only", "Use a supported write adapter and perform a fresh read first.");
            return null;
        }
        try {
            refreshAdapters(false);
            if (usb == null) throw new IOException("USB host unavailable");
            UsbDevice dev = Tech2UsbPort.select(usb, adapter);
            if (requireSameAsLastRead && lastPhysicalDevice != null && !Tech2UsbPort.sameDevice(lastPhysicalDevice, dev)) {
                reset("USB adapter changed", "The attached cable changed since the last read. Tap Read Security Status first.");
                state.setTextColor(0xffffcb85);
                showProgress();
                return null;
            }
            if (!usb.hasPermission(dev)) {
                PendingIntent pi = PendingIntent.getBroadcast(activity, 0,
                        new Intent(activity.getPackageName() + ".SERIAL_PERMISSION").setPackage(activity.getPackageName()),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                usb.requestPermission(dev, pi);
                note(Note.PERMISSION);
                reset("USB permission requested", "Grant USB access, then tap the action again.");
                showProgress();
                return null;
            }
            chosenDevice = dev;
            return dev;
        } catch (IOException | RuntimeException e) {
            note(Note.UNAVAILABLE);
            reset("USB unavailable", e.getMessage() == null ? "Connect one matching cable and check USB permission." : e.getMessage());
            state.setTextColor(0xffffcb85);
            showProgress();
            return null;
        }
    }

    private void startAutoSecurityFlow() {
        if (!adapter.writable) return;
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi || writeJournal.active()) return;
        if (lastPhysicalSsa == null
                || (lastPhysicalStatus != Tech2Status.PRE_AUTH && lastPhysicalStatus != Tech2Status.POST_AUTH)) {
            reset("Fresh card read required", "Tap Read & Auth State first so OpenSAAB can verify the card's [PRE-AUTH] or [POST-AUTH] data.");
            showProgress();
            return;
        }
        String vin = Tech2Write.strictVin(lastPhysicalSsa);
        if (vin == null) {
            reset("Invalid VIN in last read", "Card data does not contain a valid 17-character VIN.");
            showProgress();
            return;
        }
        UsbDevice device = requirePhysicalUsbForWrite(true);
        if (device == null) return;
        final byte[] preSnapshot = lastPhysicalSsa.clone();
        long id = confirmation.begin();
        prompt = new AlertDialog.Builder(activity)
                .setTitle(lastPhysicalStatus == Tech2Status.POST_AUTH
                        ? "Re-authorize [POST-AUTH] via OpenSAAB?"
                        : "Get Security Access (OpenSAAB API)")
                .setMessage((lastPhysicalStatus == Tech2Status.POST_AUTH
                        ? "Card currently shows [POST-AUTH] (codes may be stale from a previous session).\n\n" : "")
                        + "Send the 714-byte SSA block for VIN " + vin + " to the OpenSAAB security-access API?\n\n"
                        + "• Zero on-device key generation; no operator password.\n"
                        + "• Strictly OpenSAAB API only (no third-party fallback).\n"
                        + "• Reply is validated before re-opening the same physical Tech 2, verifying exact pre-erase match, backing up, writing, and confirming 714/714 readback.")
                .setNegativeButton("Cancel", (d, w) -> confirmation.cancel())
                .setOnCancelListener(d -> confirmation.cancel())
                .setPositiveButton("Authorize & Write", (d, w) -> {
                    if (!visible() || !confirmation.consume(id)) return;
                    runOpenSaabApiThenWrite(device, preSnapshot, vin);
                }).show();
        markPromptTaps();
    }

    private boolean writableSelection(UsbDevice device) {
        return selected == Route.USB && adapter.writable && device != null
                && Tech2Cable.identify(device.getVendorId(), device.getProductId()) == adapter
                && Tech2UsbPort.sameDevice(chosenDevice, device);
    }

    private void runOpenSaabApiThenWrite(UsbDevice device, byte[] preAuth, String vin) {
        if (!writableSelection(device)) return;
        authorizingApi = true;
        controls();
        reset("Step 2/3 · Authorizing via OpenSAAB API…", "VIN: " + vin + "\nWaiting for validated [POST-AUTH] response…");
        showProgress();
        new Thread(() -> {
            SecurityHttpTransport transport = new SecurityHttpTransport(activity, () -> !authorizingApi || closed,
                    msg -> activity.runOnUiThread(() -> { if (visible() && authorizingApi) VinPrivacy.text(detail, msg); }));
            activeSecurityHttp = transport;
            try {
                byte[] postAuth = Tech2Write.authorizeViaOpenSaabApi(preAuth, false, () -> !authorizingApi || closed, transport);
                activity.runOnUiThread(() -> {
                    authorizingApi = false;
                    activeSecurityHttp = null;
                    if (!visible()) return;
                    UsbDevice stillSame = requirePhysicalUsbForWrite(true);
                    if (stillSame == null || !Tech2UsbPort.sameDevice(device, stillSame)) {
                        reset("USB changed before write", "OpenSAAB API validated [POST-AUTH], but the USB cable changed. No write started.");
                        controls();
                        return;
                    }
                    launchPhysicalWrite(Tech2Write.Mode.AUTO_SECURITY, stillSame, preAuth, postAuth, null, false, true);
                });
            } catch (IOException e) {
                final String err = e.getMessage() == null ? "OpenSAAB API authorization failed" : e.getMessage();
                activity.runOnUiThread(() -> {
                    authorizingApi = false;
                    activeSecurityHttp = null;
                    if (!visible()) return;
                    reset("OpenSAAB API failed", err + "\nNo data was erased or written to the physical Tech 2.");
                    state.setTextColor(0xffffcb85);
                    controls();
                    showProgress();
                });
            }
        }, "Tech2AutoSecurityApi").start();
    }

    private void choosePhysicalInject() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi || writeJournal.active()) return;
        choosing = true;
        choosingRequest = PICK_PHYSICAL_INJECT;
        controls();
        reset("Choose SSA binary for physical Tech 2", "Accepts exact 714 B SSA .bin or 32 MiB Saab card image (blank sector-7 tail verified).");
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        try {
            Tech2Video.pauseForPicker(activity);
            activity.startActivityForResult(picker, PICK_PHYSICAL_INJECT);
        } catch (RuntimeException unavailable) {
            Tech2Video.resumeFromPicker(activity);
            choosing = false;
            reset("Document picker unavailable", "Could not open file chooser.");
            controls();
        }
    }

    private void acceptPhysicalInjectDocument(int result, Intent data) {
        choosing = false;
        Tech2Video.resumeFromPicker(activity);
        controls();
        if (!visible() || result != Activity.RESULT_OK || data == null || data.getData() == null) {
            reset("Inject cancelled", "No file selected.");
            return;
        }
        android.net.Uri uri = data.getData();
        reset("Validating binary…", "Checking file size, Saab sector 7 tail, header, and 17-character VIN…");
        showProgress();
        new Thread(() -> {
            try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                Tech2Write.StagedBinary staged = Tech2Write.validateCandidateStream(in);
                // Freeze private copy and re-verify SHA-256 before presenting confirmation.
                File frozen = new File(recovery.root, "staged-inject.bin");
                Tech2WriteJournal.writeFsync(frozen, staged.ssa);
                byte[] reread = Files.readAllBytes(frozen.toPath());
                if (!Tech2WriteJournal.sha256(reread).equals(staged.sha256)) {
                    throw new IOException("Staged binary SHA-256 verification failed");
                }
                activity.runOnUiThread(() -> {
                    if (visible()) confirmStagedPhysicalInject(staged, frozen);
                });
            } catch (IOException | RuntimeException e) {
                final String msg = e.getMessage() == null ? "Could not validate binary" : e.getMessage();
                activity.runOnUiThread(() -> {
                    if (!visible()) return;
                    reset("Binary rejected", msg);
                    state.setTextColor(0xffffcb85);
                    controls();
                    showProgress();
                });
            }
        }, "Tech2StageInject").start();
    }

    private void confirmStagedPhysicalInject(Tech2Write.StagedBinary staged, File frozenFile) {
        if (staged.allFf) {
            confirmPhysicalInit();
            return;
        }
        UsbDevice device = requirePhysicalUsbForWrite(false);
        if (device == null) return;
        StringBuilder warnings = new StringBuilder();
        if (lastPhysicalSsa != null) {
            String cardVin = Tech2Write.strictVin(lastPhysicalSsa);
            if (cardVin != null && !cardVin.equals(staged.vin)) {
                warnings.append("\nWARNING: File VIN (").append(staged.vin)
                        .append(") differs from last read card VIN (").append(cardVin).append(").");
            }
            if (lastPhysicalStatus == Tech2Status.POST_AUTH && staged.status != Tech2Status.POST_AUTH) {
                warnings.append("\nWARNING: Card currently holds [POST-AUTH]; writing ")
                        .append(staged.status.label()).append(" will overwrite existing authorization.");
            }
        }
        long id = confirmation.begin();
        prompt = new AlertDialog.Builder(activity)
                .setTitle("Write .bin to Tech 2?")
                .setMessage("Target state: " + staged.status.label()
                        + "\nVIN: " + staged.vin
                        + "\nSource: " + (staged.fromFullCard ? "32 MiB Saab card (0xFE0000 slice, blank tail verified)" : "714-byte SSA .bin")
                        + "\nSHA-256: " + staged.sha256.substring(0, 16) + "…"
                        + (staged.status == Tech2Status.POST_AUTH ? "\nNote: Injected from file — NOT validated by OpenSAAB service." : "")
                        + warnings
                        + "\n\nWill verify Saab sector 7, save fsync'd backup, skip write if card already matches, otherwise write and confirm 714/714 readback before warm exit.")
                .setNegativeButton("Cancel", (d, w) -> confirmation.cancel())
                .setOnCancelListener(d -> confirmation.cancel())
                .setPositiveButton("Write to Tech 2", (d, w) -> {
                    if (!visible() || !confirmation.consume(id)) return;
                    try {
                        byte[] verifiedCopy = Files.readAllBytes(frozenFile.toPath());
                        if (!Tech2WriteJournal.sha256(verifiedCopy).equals(staged.sha256)) {
                            throw new IOException("Staged file hash changed before write");
                        }
                        launchPhysicalWrite(Tech2Write.Mode.INJECT_BINARY, device, null, verifiedCopy, null, true, false);
                    } catch (IOException e) {
                        reset("Inject aborted", e.getMessage());
                        state.setTextColor(0xffffcb85);
                    }
                }).show();
        markPromptTaps();
    }

    private void choosePhysicalSave() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || lastPhysicalSsa == null) return;
        choosing = true;
        choosingRequest = SAVE_PHYSICAL_BIN;
        controls();
        String vin = Tech2Write.strictVin(lastPhysicalSsa);
        String name = "Tech2-" + (vin != null ? vin : "SSA") + "-" + (lastPhysicalStatus != null ? lastPhysicalStatus.label() : "714B") + ".bin";
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name);
        try {
            Tech2Video.pauseForPicker(activity);
            activity.startActivityForResult(create, SAVE_PHYSICAL_BIN);
        } catch (RuntimeException unavailable) {
            Tech2Video.resumeFromPicker(activity);
            choosing = false;
            reset("Save dialog unavailable", "Could not open file saver.");
            controls();
        }
    }

    private void acceptPhysicalSaveDocument(int result, Intent data) {
        choosing = false;
        Tech2Video.resumeFromPicker(activity);
        controls();
        if (!visible() || result != Activity.RESULT_OK || data == null || data.getData() == null || lastPhysicalSsa == null) {
            reset("Save cancelled", "No file written.");
            return;
        }
        final byte[] snapshot = lastPhysicalSsa.clone();
        final android.net.Uri uri = data.getData();
        new Thread(() -> {
            try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "w")) {
                if (out == null) throw new IOException("Cannot open destination file");
                out.write(snapshot);
                out.flush();
                String hash = Tech2WriteJournal.sha256(snapshot);
                activity.runOnUiThread(() -> {
                    if (!visible()) return;
                    reset("Saved 714-byte binary", "SHA-256: " + hash.substring(0, 16) + "…\nExported verified physical Tech 2 SSA snapshot.");
                    state.setTextColor(0xff9af0c3);
                    showProgress();
                });
            } catch (IOException | RuntimeException e) {
                final String msg = e.getMessage() == null ? "Save failed" : e.getMessage();
                activity.runOnUiThread(() -> {
                    if (!visible()) return;
                    reset("Save failed", msg);
                    state.setTextColor(0xffffcb85);
                    showProgress();
                });
            }
        }, "Tech2SaveBin").start();
    }

    private void confirmPhysicalInit() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi || writeJournal.active()) return;
        UsbDevice device = requirePhysicalUsbForWrite(false);
        if (device == null) return;
        boolean downgradingPost = lastPhysicalStatus == Tech2Status.POST_AUTH;
        long id = confirmation.begin();
        prompt = new AlertDialog.Builder(activity)
                .setTitle("Init Blank (Reset to [INIT-AUTH])?")
                .setMessage("Writes 714 bytes of 0xFF through the verified write sequence (matching NoMoreGlobal hardware reset), confirms 714/714 readback as [INIT-AUTH], and warm-exits.\n\n"
                        + "• Refuses non-Saab cards or non-blank sector-7 tails.\n"
                        + "• Saves an fsync'd 714-byte backup before erase."
                        + (downgradingPost ? "\n\nWARNING: Current card holds [POST-AUTH]. Initializing will erase that authorization!" : ""))
                .setNegativeButton("Cancel", (d, w) -> confirmation.cancel())
                .setOnCancelListener(d -> confirmation.cancel())
                .setPositiveButton("Init Physical Tech 2", (d, w) -> {
                    if (!visible() || !confirmation.consume(id)) return;
                    launchPhysicalWrite(Tech2Write.Mode.INIT_BLANK, device, null, null, null, false, false);
                }).show();
        markPromptTaps();
    }

    private void confirmRestoreFromJournal() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi) return;
        Tech2WriteJournal.Record rec = writeJournal.load();
        if (rec == null) {
            try { writeJournal.clear(); } catch (IOException ignored) {}
            controls();
            return;
        }
        UsbDevice device = requirePhysicalUsbForWrite(false);
        if (device == null) return;
        long id = confirmation.begin();
        prompt = new AlertDialog.Builder(activity)
                .setTitle("Restore Pre-Erase Backup to Tech 2?")
                .setMessage("Previous write (" + rec.mode + ", phase: " + rec.phase + ") did not complete cleanly.\n"
                        + "Backup: " + rec.backupFile + "\n"
                        + "Pre-erase SHA-256: " + rec.preEraseSha256.substring(0, Math.min(16, rec.preEraseSha256.length())) + "…\n\n"
                        + "Restore verifies the card is blank, half-written, or matches the journal record (rejecting non-Saab cards), rewrites the backup, and confirms 714/714 readback.")
                .setNegativeButton("Cancel", (d, w) -> confirmation.cancel())
                .setNeutralButton("Clear journal (verified manually)", (d, w) -> {
                    if (!visible() || !confirmation.consume(id)) return;
                    try { writeJournal.clear(); } catch (IOException ignored) {}
                    reset("Recovery journal cleared", "Perform a fresh Read & Auth State to verify card contents.");
                    controls();
                })
                .setPositiveButton("Restore Backup", (d, w) -> {
                    if (!visible() || !confirmation.consume(id)) return;
                    try {
                        byte[] backup = writeJournal.loadBackupBytes(rec);
                        byte[] tgt = writeJournal.loadTargetBytes(rec);
                        launchPhysicalWrite(Tech2Write.Mode.RESTORE_BACKUP, device, backup, backup, tgt, false, false);
                    } catch (IOException e) {
                        reset("Backup load failed", e.getMessage());
                        state.setTextColor(0xffffcb85);
                    }
                }).show();
        markPromptTaps();
    }

    private void confirmExitDownloadMode() {
        if (!visible() || selected != Route.USB || attempt != null || writeAttempt != null || authorizingApi) return;
        UsbDevice device = requirePhysicalUsbForWrite(false);
        if (device == null) return;
        long id = confirmation.begin();
        prompt = new AlertDialog.Builder(activity)
                .setTitle("Exit Download Mode?")
                .setMessage("Send warm exit (8B 56 01 1E) to the connected physical Tech 2 and wait for ACK (8B 56 00 1F).")
                .setNegativeButton("Cancel", (d, w) -> confirmation.cancel())
                .setOnCancelListener(d -> confirmation.cancel())
                .setPositiveButton("Send Warm Exit", (d, w) -> {
                    if (!visible() || !confirmation.consume(id)) return;
                    launchPhysicalWrite(Tech2Write.Mode.EXIT_DOWNLOAD_MODE, device, null, null, null, false, false);
                }).show();
        markPromptTaps();
    }

    private void launchPhysicalWrite(Tech2Write.Mode mode, UsbDevice device, byte[] expectedPre,
            byte[] target, byte[] restoreExpectedTarget, boolean skipIfIdentical, boolean serviceValidated) {
        if (!visible() || attempt != null || writeAttempt != null || !writableSelection(device)) return;
        Tech2Trace trace = new Tech2Trace();
        Tech2Exchange exchange = new Tech2Exchange();
        Tech2Write[] holder = new Tech2Write[1];
        Tech2UsbPort port = Tech2UsbPort.forWrite(usb, device, adapter,
                () -> holder[0] != null && holder[0].isCancelled(), trace, exchange);

        Tech2Write worker = new Tech2Write(mode, port, writeJournal, SystemClock::elapsedRealtime,
                expectedPre, target, restoreExpectedTarget, skipIfIdentical, serviceValidated,
                new Tech2Write.Listener() {
                    @Override public void onPhase(String banner, int progressBytes, boolean locked, String extra) {
                        activity.runOnUiThread(() -> {
                            if (!visible() || writeAttempt != holder[0]) return;
                            state.setTextColor(locked ? 0xffffcb85 : 0xff8ed9d1);
                            VinPrivacy.text(state, banner);
                            progress.setProgress(progressBytes);
                            displayed = progressBytes;
                            if (extra != null && !extra.isEmpty()) VinPrivacy.text(detail, extra);
                            controls();
                        });
                    }

                    @Override public boolean confirmInSessionRestore(String errorDetail) {
                        CountDownLatch latch = new CountDownLatch(1);
                        activeRestoreLatch = latch;
                        AtomicBoolean restore = new AtomicBoolean(false);
                        activity.runOnUiThread(() -> {
                            if (!visible()) { latch.countDown(); return; }
                            prompt = new AlertDialog.Builder(activity)
                                    .setTitle("Post-Erase Error — Restore Backup Now?")
                                    .setMessage("The write failed after erase (" + errorDetail + "), while Download Mode is still open.\n\n"
                                            + "Choose Restore Backup Now to rewrite your verified backup immediately, or Warm Exit (defaults to Warm Exit after 30 s).")
                                    .setCancelable(false)
                                    .setNegativeButton("Warm Exit (Keep Journal)", (d, w) -> { restore.set(false); latch.countDown(); })
                                    .setPositiveButton("Restore Backup Now", (d, w) -> { restore.set(true); latch.countDown(); })
                                    .show();
                            markPromptTaps();
                        });
                        try {
                            boolean answered = latch.await(30, TimeUnit.SECONDS);
                            if (!answered) {
                                restore.set(false);
                                activity.runOnUiThread(() -> {
                                    if (prompt != null && prompt.isShowing()) prompt.dismiss();
                                });
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            restore.set(false);
                        } finally {
                            if (activeRestoreLatch == latch) activeRestoreLatch = null;
                        }
                        return restore.get();
                    }

                    @Override public void onFinished(Tech2Write.Result res) {
                        activity.runOnUiThread(() -> finishPhysicalWrite(holder[0], res));
                    }
                });
        holder[0] = worker;
        writeAttempt = worker;
        started = SystemClock.elapsedRealtime();
        displayed = 0;
        clock.setVisibility(View.VISIBLE);
        reset("Starting " + mode.name() + "…", adapter.label + " · Direct USB");
        controls();
        showProgress();
        new Thread(worker::execute, "Tech2Write").start();
    }

    private void finishPhysicalWrite(Tech2Write job, Tech2Write.Result res) {
        if (writeAttempt != job) return;
        writeAttempt = null;
        if (!visible()) {
            if (owner == this) owner = null;
            return;
        }
        if (res.verifiedSnapshot != null && res.verifiedSnapshot.length == Tech2Write.SSA_LEN) {
            lastPhysicalSsa = res.verifiedSnapshot;
            lastPhysicalStatus = Tech2Status.determine(res.verifiedSnapshot);
            lastPhysicalDevice = chosenDevice;
        }
        StringBuilder lines = new StringBuilder();
        if (res.verifiedSnapshot != null) {
            Tech2Status st = Tech2Status.determine(res.verifiedSnapshot);
            String vin = Tech2Write.strictVin(res.verifiedSnapshot);
            lines.append("Auth State: ").append(st.label());
            if (vin != null) lines.append(" · VIN: ").append(vin);
            lines.append("\n");
        }
        if (res.mode == Tech2Write.Mode.AUTO_SECURITY) {
            lines.append("Service Validated: ").append(res.serviceValidated ? "Yes (OpenSAAB API)" : "No").append("\n");
        } else if (res.mode == Tech2Write.Mode.INJECT_BINARY) {
            lines.append("Provenance: Injected from file — NOT validated by OpenSAAB service\n");
        }
        if (res.skippedIdentical) {
            lines.append("Write: Skipped (card already matched target)\n");
        } else if (res.mode != Tech2Write.Mode.EXIT_DOWNLOAD_MODE) {
            lines.append("Sector 7 Blank: ").append(res.sectorTailBlank ? "Verified" : "Unverified")
                    .append(" · Backup: ").append(res.backupSaved ? "fsync'd" : "Not saved").append("\n");
            lines.append("Erase: ").append(res.eraseConfirmed ? "Confirmed" : res.eraseSent ? "Sent (unconfirmed)" : "Not sent")
                    .append(" · Chunks: ").append(res.writeChunksAcked).append("/18");
            if (res.prepareChecksumU16 != null) {
                lines.append(String.format(Locale.ROOT, " · 0x89=0x%04X", res.prepareChecksumU16));
            }
            lines.append("\n");
            lines.append("714/714 Readback: ").append(res.readbackExactMatch ? "Exact match verified" : "Not verified").append("\n");
        }
        lines.append("Warm Exit ACK: ").append(res.exitConfirmed ? "Confirmed" : "Unconfirmed")
                .append(" · USB Release: ").append(res.usbReleased ? "Confirmed" : "Unconfirmed").append("\n");
        lines.append("Vehicle Access: Unverified until tested on car");
        if (res.error != null && !res.error.isEmpty()) {
            lines.append("\nDetail: ").append(res.error);
        }

        if (res.ok) {
            lastWriteVerified = (res.mode != Tech2Write.Mode.EXIT_DOWNLOAD_MODE && res.readbackExactMatch);
            lastExitUnconfirmed = !res.exitConfirmed;
            progress.setProgress(Tech2Write.SSA_LEN);
            state.setTextColor(0xff9af0c3);
            VinPrivacy.text(state, res.skippedIdentical ? "Card already matched target · Clean exit"
                    : res.mode == Tech2Write.Mode.EXIT_DOWNLOAD_MODE ? "Download Mode exited cleanly"
                    : "Write verified (714/714) · Tech 2 restarted");
        } else if (res.inSessionRestored) {
            lastWriteVerified = false;
            lastExitUnconfirmed = !res.exitConfirmed;
            progress.setProgress(Tech2Write.SSA_LEN);
            state.setTextColor(0xffffcb85);
            VinPrivacy.text(state, "Write failed · Pre-erase backup restored (714/714)");
        } else {
            lastWriteVerified = false;
            lastExitUnconfirmed = !res.exitConfirmed;
            state.setTextColor(0xffff8a80);
            VinPrivacy.text(state, "Physical write incomplete — check recovery");
        }
        VinPrivacy.text(detail, res.exitConfirmed ? "Warm Exit ACK confirmed · USB released" : "Check recovery / Exit Download Mode");
        cardDetailsVisible = false;
        updateCardStatusBox(lastWriteVerified, lines.toString());
        controls();
        showProgress();
    }

    private static String decodeAsciiTrimmed(byte[] data, int offset, int len) {
        if (data == null || data.length < offset + len) return "";
        StringBuilder sb = new StringBuilder(len);
        for (int i = offset; i < offset + len; i++) {
            int b = data[i] & 0xff;
            if (b == 0x00 || b == 0xff) continue;
            if (b < 0x20 || b > 0x7e) return "";
            sb.append((char) b);
        }
        return sb.toString().trim();
    }
}
