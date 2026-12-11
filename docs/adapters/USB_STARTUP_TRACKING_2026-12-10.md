# Targeted Android USB startup evidence

`0.3.0-dev.usbtrace.1` retains the MDI cold-start/current-report changes from
`0.3.0-dev.mdistart.1` and adds passive USB tracking from Application startup.
This is a targeted Android ARM64 development candidate, with physical OnePlus /
genuine MDI verification pending. Other transports and native payloads are unchanged.

The tracker observes Android inventory and permission state before an adapter is
selected. It records attach/detach broadcasts while this process exists and polls
every two seconds while an activity is visible. Foreground/background boundaries,
process starts, empty inventory, detector Refresh, permission requests/results,
configuration reads/selections, temporary interface claims/releases, final claims,
USB startup settling and transport entry have fixed event labels. JNI selection
and release return numeric errno; Android control-transfer results preserve their
numeric return value, without claiming Android exposes an underlying errno.
An operation entry without a matching result identifies an interrupted call.

USB paths are only transient in-memory keys. Reports contain ephemeral device
slots, numeric VID/PID, permission booleans, bounded results and attempt UUIDs.
Slots only compare within a process run; they do not prove the same physical MDI.
At most eight inventory rows are observed per snapshot. Device count shows when
more exist. No serial, raw descriptor strings, packet data, exception message,
VIN, credential or native private log is exported. Tracking never opens USB,
requests permission, switches configuration or sends vehicle commands.

Disk retention is three process runs with at most 64 events each; the report
exports the current run and one previous run, at most 64 events each. Truncated
events are counted. Current inventory is sampled again before report preparation,
with a worker barrier. Evidence is further reduced to fit the existing 64 KiB
report limit; existing report evidence has priority. Tracking is absent if the
worker is unavailable or there is no space. Process death, background polling
suspension, broadcast non-delivery and discarded history remain coverage gaps.
The tracker cannot determine a power/cable/kernel cause solely from an empty list.

Install over the normal ARM64 package; retain app data, firmware and prior reports.
Open this version before attaching the MDI. Connect the adapter, open adapter
detection and Refresh once. If visible, attempt one normal connection. If missing
or connection fails, use Report issue -> Prepare report, review the new USB section
and Send. Record the OS receipt. Prepare a second report after a controlled app
restart only if requested; previous process history is retained. No firmware
change or vehicle operation is required to collect the detection period.

Synthetic Android fixtures cover empty inventory, a configuration errno, attempt
binding, process restart, privacy filtering, ring truncation and report budget.
The exact installed full APK requires its own identity/passive startup receipt.
Physical initialization, OnePlus API37 behavior, genuine MDI and vehicle work
remain pending. No general release or Discord distribution follows from a build.

Intake accepts only the matching bounded typed USB schema. The additive server
validator requires a separate live probe receipt before this candidate is described
as ready for normal report delivery. Existing report formats and receipts remain
unchanged. Native components are retained by hash from the recorded prior APK,
with the original component source identities in the companion archive.
