# Physical Tech 2 in the main Android app

OpenSAAB 0.3.0-dev.slim.1 (version code 300011) targets Android ARM64 (API 26 or later).
Physical verification remains pending. This private,
debug-signed app has its own package, com.opensaab.tech2.serialdev, and reuses
the main launcher and workspace. It has separate data from the regular app and
the earlier serial bench. The SDK packaging script selects this source directory
only with a slim development version, the exact native inputs and the extra
JNI hash. Android Studio's ordinary build uses the inactive shared binding.
Use the private APK on an ARM64 emulator for this workflow. No emulator firmware
or card import is required for the physical reader.

## Simulator and verbose console

Choose **Continue** to reach **Choose a mode**. Enter **Tech 2 Emulator**
for adapter sessions or offline firmware, then **Modes** to return. Choose
**Physical Tech 2 → Open simulator** for offline file tests. Opening the
simulator does not enable the separate Mac bridge. The simulator starts
with the same clean 714-byte fixture used by the host tests.

* **Inject binary** opens the Android document picker for a local file.
  Exactly 714 bytes are required. Cancellation, a wrong size or an unreadable
  file leaves the previous image in place. The picker may end app video.
* **Run simulation** reads a private copy through the selected simulated
  cable profile. The read cannot reach USB or the Mac bridge. The app never
  saves a simulated card result.
* **Init binary** asks before restoring the clean fixture. Leaving Simulation
  or closing the sheet clears imported data from the simulator. Neither the
  source file nor any saved physical read is changed.
* **Console · UTC** shows UTC, elapsed milliseconds since opening or Clear,
  severity, source and a short event summary. The four most recent events
  appear live. Details → Expand shows up to 240. Pause freezes the display while the
  reader and log continue. Resume catches up. Clear only empties the console.
  This display is independent of optional stored timing and replay evidence.
  It accepts no filenames, file data, raw messages or device identifiers.

**Tech 2 hardware** starts on Direct USB / OTG. **Connect** asks before
opening the selected USB adapter. It waits for **Read** or **Disconnect**.
An idle connection closes after 60 seconds. A physical read requires
separate consent. The same steps work offline in Simulation after loading
the image. The direct read shortcut remains available. Select it for
one-attempt replay recording so the capture includes the opening.
Stop and close cancels the current operation. Each read closes the port.
Check both the exit and release lines before interpreting the result.

## Record an app video from the first screen

Choose **Start recording** on the welcome screen, then **Start video**.
Wait for the red indicator and **Stop video** before tapping Continue.
The same control is available in Recording and history on the home screen and the
Physical Tech 2 sheet. Stop the video with that control. **Stop and close**
belongs to the serial reader. Starting or stopping video never opens or
closes a cable. Use **Start recording → Saved videos** to watch a private
clip. Use **Share video → Choose app** after checking for personal information.
Only the selected MP4 is shared through Android. Use a private recipient.
**Delete video** still requires confirmation.

The silent H.264 MP4 samples app content, the physical reader and its prompts,
with tap markers, UTC and elapsed time. It can include sensitive on-screen
information. This is a view-level recording. Other activities, unrelated
dialogs, system permission prompts, notifications and the handheld are
outside its coverage. Backgrounding the main screen ends recording. Up to
three clips of five minutes each stay under no_backup/tech2-screen-videos.
A failed encode or process interruption can lose the current clip. No clip is added
to the gallery, automatically uploaded or included in a support report.
No microphone or display permission is used.

To pair a clip with adapter data, opt into **Record next RS-232 exchange for
replay** separately after selecting the cable. The video shows the random
attempt prefix when timings or exchange recording are enabled. The clip
start time in the library matches the first frame. Align the serial trace
by UTC with the local replay tool. UI sampling and encoder load can affect
timing. Neither tap markers nor video establish physical signals or menu return.

## Using the reader

1. From the mode chooser select **Physical Tech 2**. The launch controls scroll.
   Each new sheet starts on **Direct USB / OTG**. This route uses Android USB host
   APIs and requires one supported adapter. The first tap may request permission.
   Recheck the selection and tap Read again after granting it.
2. For testing, use **Settings → Preferences → Developer options → Enable Mac
   bridge**. The switch lasts for the current process. Reopen the sheet
   and switch between Direct USB / OTG and the bridge. Open simulator adds Simulation.
   Route or cable changes clear old results, cancel a pending read and wait for
   the old port to close. There is no automatic retry or fallback.
3. **Simulation** generates packets without opening a transport. The Mac helper
   with **--fixture** tests a local socket with generated bytes. Synthetic results
   are clearly labeled and never saved as a physical snapshot.
4. A physical read changes the handheld state. It requests download mode,
   reads 714 bytes, then requests a warm exit. It never writes a card or
   starts service processing. Use only an idle test handheld and confirm once
   per read. Check the real menu and cable release separately. Stop, loss of
   connection or process death can leave the handheld in download mode. The
   app checks for an interrupted read before allowing another one.
5. A completed real snapshot is private under no_backup/physical-tech2. The
   result is a timestamped observation. It cannot establish vehicle authorization.
   A matching VIN or digest prefix is insufficient. Privately compare all bytes
   against a known, independent same-card reference. Keep raw data off reports
   and out of uploads. Debuggable apps expose private data to authorized hosts.

## Entry and saved card status

Direct FTDI uses one bounded session. If no UART byte has arrived after two
seconds and before four seconds, a valid FTDI status-only packet allows one verification of the entry
request. An Android USB timeout or negative transfer alone cannot trigger it.
The extra frame follows the historical NoMoreGlobal and Simple Write/Read
entry sequence with stricter conditions. The native eight-second entry
deadline remains unchanged. A partial reply disables the extra frame.
Neither a second read nor a second exit is automatic. Keyspan, the Mac bridge
and simulation keep their original entry behavior.

The reader reuses the OpenSAAB companion's high-byte-first addressing, 17
40-byte chunks and a final 34-byte chunk. NoMoreGlobal 0.8.0 used 64-byte
chunks with the low offset byte first and a separate restart action. Old
Android readers used 40-byte chunks with low-byte-first offsets and could
report success without a valid exit acknowledgment. Even a matching VIN
cannot establish which later offsets are correct.

After the exact warm exit acknowledgment and successful close, the worker
syncs the new private file, reads it back and compares every byte before
applying NoMoreGlobal's `BinAnalyzer.DetermineSsaStatus`. Only a current
successful file commit makes the estimate visible. Older files are never
used as fallback. The historical rules allow padded VINs and mixed code
fields. INIT-AUTH, PRE-AUTH, POST-AUTH and Unknown describe the saved
record only. Nothing here authenticates a vehicle or updates a card.

## Optional local trace

On the Physical Tech 2 sheet select Direct USB and enable **Record USB
timings locally** before starting. It is off on each new sheet. Use **View
local USB timings** to review up to five recent opted-in attempts, newest
first. The view does not open a port. The reader records a random attempt ID,
version, adapter type, UTC start, elapsed milliseconds, fixed events and
counts. CHUNK_TX shows the requested offset, CHUNK_VALID the cumulative
validated bytes and RELEASE the interface release result (1 for success).
Android USB errors and empty returns may be indistinguishable. An exit ACK
does not prove menu return. Record the actual screen separately.

The worker keeps these measurements in memory. After delivery or discard the
app writes a bounded summary to no_backup/physical-tech2/timings. A process
interruption can lose it. There are no card fields, payloads, digests,
identifying device strings, exception messages, uploads or Logcat dumps.

## Record one exchange for offline replay

Choose **Direct USB / OTG** and the adapter first. Check **Record next RS-232
exchange for replay**, tap **Read from Tech 2 only** and confirm **Read and
record**. Permission alone never starts a read. Consent covers one attempt,
including failed or stopped transfers. Re-enable for each attempt. A change
of adapter or route clears the checkbox. Simulation and Mac bridge are excluded.

**View local RS-232 recordings** shows summaries and a confirmed delete action
for recordings only. The app retains five local .osrs files under
no_backup/physical-tech2/exchanges, up to 512 KiB each, and records a separate
redacted USB timing summary with the same random attempt ID. Never upload
these files or attach them to reports. Raw data can include a VIN and partial
or full card contents. Trusted debugging hosts can access these private files.

Each OSRS v1 file includes the requested UART endpoint writes, actual USB
transfer results, receive bytes with adapter framing, relative completion
times, version, adapter type, an outcome footer and a SHA-256 integrity check.
A requested write is not proof of delivery on the wire. USB configuration
and electrical signals are outside this recording. Buffering avoids disk I/O
during transfer. Wait for the saved message after cleanup. Killing the app
early can lose a recording. A truncated recording is unsuitable for full
replay. Replay is a separate local host tool with mocked endpoints. It cannot
send a recorded command to a cable or promote a result to current card state.

## Mac connection

Use the matching OpenSAAB Serial Bridge for Apple silicon. It binds only
127.0.0.1 port 18768. The standard Android emulator reaches the host via
10.0.2.2. On a physical tablet the bridge route uses localhost and requires
a separately arranged reverse tunnel. It is not USB passthrough. The Mac
owns the adapter and handles line settings and USB framing. The bridge has no
client authentication. Use only trusted local clients, keep the port off the
LAN, and leave the helper stopped outside tests. A physical Mac session
requires local confirmation on the Mac before one client can connect. Select
the matching profile in Android. The Mac helper and VM must never contend
for the same cable.

The app can switch between routes without restarting. The helper is a separate
Mac process. The Fire typically has to change USB roles between an ADB cable
and an OTG adapter. Direct USB does not require a tunnel or a Mac helper.

## Host checks

Run from the Android repository with an offline toolchain. Set RETAINED to
the slim.1/android-arm64 output containing the pinned macOS host JNI. No
device, helper, socket or network is needed for these checks.

    python3 -B scripts/android/test-tech2-dev.py
    python3 -B android/tests/tech2-recovery-host/run.py
    python3 -B android/tests/tech2-video-host/run.py
    python3 -B android/tests/tech2-console-host/run.py
    python3 -B android/tests/tech2-usb-host/test_usb_port.py . "$RETAINED/native/host"
    python3 -B android/tests/tech2-read-host/run.py --simulation-only

The Java host tests exercise real reader logic with mock USB endpoints and
synthetic data. Omitting --simulation-only also launches a separate loopback
Swift fixture. Verify Android runtime behavior, consent dialogs, the installed
binary, physical cables and a known card separately.
