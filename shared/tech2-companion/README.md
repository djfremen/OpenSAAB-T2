# Physical Tech 2 companion: read-only prototype

`opensaab-tech2-companion` **0.1.0-tech2-readonly.4** is a transport-independent
research library. It is not included in a released or installed OpenSAAB app.
It reads only the narrow **714-byte SSA region**, not a complete PCMCIA card.

The library implements bench-verified big-endian `0x81` read commands, a bounded
fragmented reply receiver and one-session state machine. It exposes only enter
download, SSA read and exit **without restart** (`0x8B` mode `0x00`). No erase,
arbitrary-address read, card flash, security service, operator password or
security write is included.

## Host contract

1. Explicitly choose **Tech 2 RS-232 Companion**, verify the exact cable's RS-232
   electrical levels and pinout, obtain permission and exclusive adapter ownership.
   A shared FTDI USB ID cannot establish the cable's role. Do not auto-open it.
2. Supply a monotonic millisecond clock. Own serial configuration, RTS control,
   bounded native I/O, cancellation, USB permission and native-handle release.
   The current Kotlin profile uses 19200 8N1, 250 ms reopen waits, a 500 ms
   stabilization wait and the exported RTS profile. These are source observations,
   not newly qualified physical behavior. Do not substitute the emulated menu's
   displayed 115200 for this download-mode configuration.
3. **Supply explicit `ReplyMarkers`.** Physical Tech 2 bench capture on
   December 9, 2026 (macOS ARM64, genuine FTDI FT232R) pinned byte 1 of `0x81`
   replies to `0x55 + payload_len`: `0x7D` for 40-byte chunks and `0x77` for
   the 34-byte final chunk (exported as `BENCH_TECH2_MARKERS`). `ReplyMarkers`
   still has no `Default` so hosts select a profile explicitly.
4. Call `begin`, send its returned command exactly once and pass received bytes
   to `receive`. After the exact entry ACK, call `read_ssa`. Each completed chunk
   can return the next read command; send it once. Respect the legacy 50 ms
   turnaround minimum in a future binding. Do not retry or send commands ahead.
   Call `tick` while idle as well as at I/O callbacks.
5. Read `snapshot` only after all 714 bytes have passed frame checks. Save any
   desired backup privately before stopping. A syntactically valid VIN is not
   independently authenticated. `Erased`/`NonErased` describes only an eight-byte
   card field; neither means that a vehicle granted security access.
6. `stop` in Ready/SsaReady returns exit parameter `00` (`8B 56 00 1F`, bench-verified
   ACK-only non-reboot exit), never reboot `01`.
   Only its exact ACK sets `ProtocolCleanup::Confirmed`. Native handle release is
   a separate host outcome. Cancellation, timeout, malformed reply and transport
   loss require cancelling I/O and physically closing the handle. During an
   in-flight request use `cancel` and close, rather than injecting an exit frame.
7. A reconnect requires explicit user action, fresh transport ownership and a new
   session. Never reuse a failed session, partial SSA or an old success state.

The receiver permits partial input up to one expected reply. It rejects oversized
input, extra/coalesced unsolicited bytes, wrong opcode, wrong configured marker,
bad checksum and wrong ACK. It does not scan away leading noise, silently drop
trailing bytes or reset deadlines when bytes trickle in. A valid header/marker/
checksum cannot detect a stale duplicate SSA payload: these observed replies have
no independently established address/sequence echo. Transport fencing and physical
capture comparison remain necessary. Byte-sum checksums are not authentication.

The prototype intentionally sends one entry request; legacy Kotlin sent two with
a two-second pause and discarded extra input. Duplicate-entry/ACK behavior, RTS
polarity, boot sequencing and complete reply format must be resolved on the bench
before migration. An exact current-source request port is not a qualified port of
every historical success described by the old notes.

## Verification

```sh
cargo fmt --check --manifest-path shared/tech2-companion/Cargo.toml
cargo test --locked --offline --all-targets --manifest-path shared/tech2-companion/Cargo.toml
cargo clippy --locked --offline --all-targets --manifest-path shared/tech2-companion/Cargo.toml -- -D warnings
```

The synthetic suite covers exact request vectors, all split positions for a full
chunk and entry ACK, complete bytewise transfer, final short chunk, invalid frames,
timeouts, cancellation, lost transport, bounded receive calls, clock regression,
cleanup acknowledgment and fresh reconnection. It contains no customer payloads.

## Practice with a private pre-auth binary

`examples/replay_ssa.rs` accepts exactly 714 bytes on stdin and serves them from
an independent `Read`/`Write` mock serial peer. It validates actual outgoing
commands, addresses and lengths before responding. The shared receiver handles
the returned byte stream; a complete read must equal the input byte for byte.
No private fixture or actual VIN is embedded in this example or its tests.

```sh
cargo build --locked --offline --release --example replay_ssa --manifest-path shared/tech2-companion/Cargo.toml
# Set these paths locally; keep both binary files outside version control.
OPENSAAB_TECH2_REPLAY_OUTPUT="$private_readback" \
  shared/tech2-companion/target/release/examples/replay_ssa < "$private_pre_auth"
```

The optional readback file must not already exist. Output is metadata-only JSONL:
fixed scenario names, version, state, byte counts and equality booleans. It runs
whole-frame, fragmented, bytewise and fresh-session reads plus checksum,
truncation, disconnect, cancellation and missing-exit-ACK controls. A complete
read with no exit ACK stays a failed/unconfirmed session. The mock stream's close
flag describes the model, not release of a real OS serial handle.

This is simulated serial using real fixture contents, **not a recording replay
of a captured Tech 2 serial exchange**. Response markers, timing and ACKs are
synthetic. It cannot qualify a cable, RTS polarity, physical handshake or ECU grant.

See [VIN2017 simulated serial results](../../docs/TECH2_COMPANION_VIN2017_SERIAL_SIMULATION_2026-12-08.md),
[first implementation handoff](../../docs/TECH2_COMPANION_READ_ONLY_2026-12-08.md)
and [cable pilot](../../docs/TECH2_COMPANION_CABLE_PILOT_2026-12-08.md).
