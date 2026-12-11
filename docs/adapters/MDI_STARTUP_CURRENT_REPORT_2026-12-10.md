# Android MDI startup and current reports

Candidate `0.3.0-dev.mdistart.1` changes the Android USB binding and report entry.
It is a targeted development attempt. Physical cold-start verification is pending.

The reviewed first connection completed USB configuration, discovery, management
and initial identification. Its USB IN request then completed with ESHUTDOWN
while Android removed that USB device and enumerated a replacement. The next
operator-started session displayed diagnostic results. This identifies a USB
handoff to handle; it does not establish why the adapter restarted.

After changing USB configuration, the binding closes the old descriptor and
waits for one candidate of the same VID/PID to remain present for eight seconds.
The wait has a 25-second absolute deadline. Multiple devices, changed identity,
continued reconnects, Stop and leaving the foreground prevent protocol startup.
The replacement requires its own permission check, current configuration and
qualified interfaces/endpoints before RNDIS, management or vehicle work starts.
No active firmware operation is automatically retried.

An already-selected configuration 2 is reused. The previously qualified Huawei
EVR-L29 Android10 path retains its explicit configuration reset. Other device
bindings do not inherit that exception. Broader hardware verification is pending.

Opening Report issue or the health-report action no longer selects a previous
saved review. Prepare report collects a new current snapshot. Review saved report
is an explicit choice and shows the saved creation time and application version.
Activity state restoration still binds the exact artifact ID/hash. Consent clears
after process loss, dismissal or preparation; upload remains an explicit action.
Confirmed receipts remain durable, and ambiguous delivery requires explicit retry.

The private evidence showed one older saved report submitted before the current
incident report. Existing reports and delivery receipts are preserved.

Host checks cover the recorded USB replacement sequence, stability/deadline,
ambiguity, identity changes and cancellation. Android fixture checks cover fresh
health-report entry with an older saved artifact, current version/session, exact
saved restoration, rotation, receipts, explicit retry and process-loss consent.
Fixtures issue no USB/vehicle command and upload no live report.

The full APK retains all eight native payloads byte-for-byte from the recorded
installed `0.2.30-preview.3` package, with per-component provenance and hashes.
Only the host binding/reporting implementation changes. Android ARM64 adopts
the `OpenSAAB-<Version>-android-arm64.apk` name and packaged Android display label.
Shared Java report selection is available to ARM32; its installed checks and
other platform adoption remain separate pending work.
