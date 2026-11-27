# OpenSAAB 0.2.29-ecm-preview.5

This scoped diagnostic preview removes the 16 MiB Tech2 log size stop observed
in the supplied Intel/Nano traces. The shared core retains the current
`tech2.log` and three prior 16 MiB segments; macOS retains the same bounded
history for `console.log`, preserving the newest output instead of only the
first segment. The original 30-minute Nano session deadline remains unchanged.
Persistence failures remain explicit errors. Historical packages remain intact.

No transport permissions, security processing, consent, module programming or
original firmware keys change. This preview does not qualify ECM/PDM Add,
configuration Repair, DTC clearing or an explanation of a USB disconnect.

The intended physical check uses the exact installed Intel bundle, Nano
1.9.4.2, verified active card and a fresh vehicle identity: read-only ECU
information, sustained T8 Read Values through the former log boundary, normal
Stop and reconnect. Engine-running and ignition-only results remain separate.
Native components and artifact hashes must be retained before deployment.

Software, installed Intel, live vehicle and other-target results are recorded
separately outside this frozen source. Apple silicon/iOS inherit the shared
source change; their packaged/physical qualification for this revision is
pending. Android and Windows require their own release adoption and testing.

A session-scoped macOS user-initiated activity assertion keeps live diagnostic
timers and I/O responsive while the window is obscured. It ends on Stop or
process exit; no persistent power preference or security setting is changed.
