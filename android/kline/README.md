# OpenSAAB K-Line startup VIN — personal test

This small experimental application attempts one VIN read on a petrol OG 9-3
with Trionic 7, using Chipsoft Pro reporting firmware 1.5.2 in J2534 mode.
It has no CAN/CANdi module, Tech2 firmware, DTC tools or programming functions.
It installs separately from normal OpenSAAB and needs no card download.

The first vehicle run is pending. Static interface analysis, published T7 K-Line
behavior and authored fixtures inform the profile; they do not establish that
the contributor's particular car/adapter will work. A custom image can report
the same firmware version; the application cannot authenticate its complete bytes.

## Test

1. Confirm the car has petrol Trionic 7. If it is diesel, T5 or unknown, do not
   confirm that profile; send the engine and exact adapter details first.
2. Install the APK matching the Android OS: arm64 for 64-bit Android, arm32 for
   32-bit Android. The CPU's marketing name alone does not establish its app ABI.
3. Keep the car stationary, ignition ON, engine OFF. Connect only the Chipsoft.
   Leave the adapter firmware in J2534 mode; this app does not flash it.
4. Open the versioned app, confirm the displayed profile/context, choose Continue
   and allow USB access. It checks the reported firmware, opens K-Line, queries
   baud/timings, clears the adapter receive queue, initializes the engine link
   and sends one VIN request. There is no automatic retry or address sweep.
5. Record the final status. A VIN can be received while later cleanup fails;
   the app reports those separately. Stop is always available during the attempt.
6. Choose Review test data, read the privacy notice and select a private share
   recipient. The ZIP may contain VIN and raw USB data. Do not post it in public
   Discord. Nothing is automatically uploaded.

If the app identifies an unsupported model/version or cannot verify baud, it
stops before the vehicle request. That failure report is still useful. Include
phone/Android version, engine type, exact Chipsoft model and whether native
Windows Tech2Win can read the VIN on the same setup.

## Implementation and evidence

Rust `shared/kline-startup` owns the sequence, KWP validation and exact command
allowlist. Android owns USB permissions, one connection, native-worker lifecycle
and explicit private export. The general Chipsoft stream decoder is reused by
source path; no emulator/CAN crate is linked. The APK has only its K-Line worker.

The fixed profile uses ISO14230, 10400 baud, the ordinary pin-7 route, engine
address 11, tester F1 and read-only identification service 1A90. Header addressing
and VIN service are corroborated by the public Trionic ELM327 implementation:
https://github.com/mattiasclaesson/Trionic/blob/master/TrionicCANLib/KWP/ELM327Device.cs

The reviewed JohnJocke source uses ISO14230 with ISO9141_NO_CHECKSUM and FAST_INIT:
https://github.com/JohnJocke/dpdu-passthru/tree/f1bf654b1bd0b762e0520dd7ff35c6ec15705865

Chipsoft wrapper shapes were independently inspected in the retained OEM 1.5.2
DLL. No OEM DLL, firmware or third-party parser code is distributed in this app.
Actual K-Line timing/electrical behavior and custom-firmware support remain
unqualified. Requested/acknowledged settings are distinct from device readback.

Build from the clean recorded commit, or the hash-checked matching-source ZIP,
on the owner's macOS toolchain with Android SDK36/build-tools36, NDKr29, JDK21+
and the installed Rust Android targets:

```sh
python3 scripts/android/build-kline.py --arch arm64 --output /new/output/directory \
  --contract android/kline/interface-contract.json
```

Use arm32 for the separate legacy package. Preserve each candidate's exact native
archive, manifest, package hash and source. Changed executables/capabilities need
a new full version. The source ZIP retains dependency locks and licenses.
