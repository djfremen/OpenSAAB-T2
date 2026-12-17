# OpenSAAB `0.3.0-beta.1` — Build Provenance & Native-Component Notes

Published December 16, 2026. This companion note documents the exact published `0.3.0-beta.1` source archives and retained native components without modifying any already-published GitHub release asset, tag, or release body. No source rebuild was performed when authoring this note.

## 1. Published Releases & Exact Source Archives

| Target | GitHub Tag | Package Artifact & SHA-256 | Source Revision (`djfremen/OpenSAAB-T2`) | Matching Source Archive & SHA-256 |
| --- | --- | --- | --- | --- |
| **Android 64-bit (`arm64-v8a`)** | [`v0.3.0-beta.1`](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.3.0-beta.1) | `OpenSAAB-0.3.0-beta.1-android-arm64.apk` (`23,800,485` bytes)<br>`92e9812f84aecb8b976fc0f6dd76804d8db8bfe1e70a08bf72a88b54b9e4b22f` | `61b0f499a9f1727b5ce4f128c2b5e23b51232941` (`codex/usb-startup-tracking-20261210`) | `OpenSAAB-Source-0.3.0-beta.1-android-arm64.zip` (`7,346,399` bytes)<br>`dde2e16e8d492fef8a1bfe24a809388d6d6277f0d88d0622ad8870e5aa372b95` |
| **macOS Apple Silicon (`arm64`)** | [`macos-v0.3.0-beta.1`](https://github.com/djfremen/OpenSAAB-T2/releases/tag/macos-v0.3.0-beta.1) | `OpenSAAB-0.3.0-beta.1-macos-arm64.dmg` (`8,800,346` bytes)<br>`10fad82f64aa14fe7a44cea3ca9cf7ba18462d53506a1e072993bcbfcd8aab22` | `41b67784fce35d03024ba3efcfc250f6df683da0` (`codex/tech2-companion-macos-20261209`) | `OpenSAAB-Source-0.3.0-beta.1-macos-arm64.zip` (`2,142,020` bytes)<br>`86b6e7138748e32efef6dc899ab31f4364cdb5a74b6146a13ec7365e1f8bb6fb` |

## 2. Historical Documentation Inside the Source Archives

The two published source ZIPs are byte-for-byte archives of the clean build commits listed above and remain immutable:
- Inside `OpenSAAB-Source-0.3.0-beta.1-android-arm64.zip`, `README.md` retains historical `0.1.0-preview.92` text and `preview-build.json` retains historical `0.2.30-preview.3` metadata. The authoritative `0.3.0-beta.1` package identity, version code (`300501`), signing certificate, and hashes are recorded in `OpenSAAB-0.3.0-beta.1-android-arm64-manifest.json` (SHA-256 `0414a4c64d221d7471c7d92089e28ddb4596aa02ea2c302df6932a3536956939`) and in the APK's packaged `assets/build.json`.
- Inside `OpenSAAB-Source-0.3.0-beta.1-macos-arm64.zip`, `README.md` retains historical `0.2.28-mxplus.5` text. The authoritative `0.3.0-beta.1` package identity, bundle version (`300.50.1`), and hashes are recorded in `OpenSAAB-0.3.0-beta.1-macos-arm64-manifest.json` (SHA-256 `3864db1301347ee99c539370eb4aca254aa72e71bda1b78e632cb6f51a9c4fad`).
- The published release notes for both tags name `#beta-support` for feedback; the live Discord feedback channel is **`#testing-feedback`** (reached via `https://discord.gg/FxnFe8vQht`). Published release bodies remain untouched to preserve their signed candidate hashes and completion receipts.

## 3. Android `arm64-v8a` Retained Native-Component Map (9 Libraries)

All nine `lib/arm64-v8a/*.so` payloads inside `OpenSAAB-0.3.0-beta.1-android-arm64.apk` match `OpenSAAB-0.3.0-beta.1-android-arm64-manifest.json`. The local build-time `native-inputs.json` (SHA-256 `20988924b5272d25c6c7069aadaf84392ac461e846e14e6aa6af601d3c43f8e8` — replaced below by the exact component provenance table without local filesystem paths) maps each library as follows:

| Library (`lib/arm64-v8a/`) | SHA-256 | Source Revision | Origin / Role |
| --- | --- | --- | --- |
| `libchipsoft_probe.so` | `29dd618f713feda0f0348e46ca1770a89be5c7986feb7b80b582bd74debfa599` | `d18faaa3c59eace58b61983988abdd218067a1d6` (`0.1.1-preview.1`, retained via `0.2.30-preview.3`) | Chipsoft USB probe |
| `libnano_probe.so` | `86cdc407fec615d30731132e93ffa98486bb71ef9b257b9dfe4bf065ca88db4f` | `d18faaa3c59eace58b61983988abdd218067a1d6` (`0.1.1-preview.1`, retained via `0.2.30-preview.3`) | VCX Nano USB probe |
| `libopensaab_connection.so` | `9efa661e4ad33793a79990d7a9eb6939f00fd4b503ee9ee8919204bbdac25853` | `25b989c45cb895244b1998646a10b7c216ea1847` (`0.2.30-preview.3`, `core-recovered/emulator/Cargo.toml`) | Shared connection worker |
| `libopensaab_mdi_android.so` | `e4350f2c5a67ef8d28778507583562624ea1422a36c9876f93ef68ce85ef5a3a` | `108b0e22e16212b088f5c8ecc06dcc2a7bc72f0c` (`android/adapters/mdi/native/Cargo.toml`, retained from `0.3.0-dev.writeback.8`) | Classic MDI native USB carrier & startup telemetry |
| `libopensaab_tech2_serial.so` | `7280b3dc41367b0d05622a4d132cb03d3084a3e28be9e6f70e73ee00077a34cc` | `108b0e22e16212b088f5c8ecc06dcc2a7bc72f0c` (`android/adapters/tech2/native/Cargo.toml`, retained from `0.3.0-dev.writeback.7`) | Physical Tech 2 RS-232 JNI bridge & `VerifiedWriteSession` |
| `libtech2_emu.so` | `cc15842ac6bf8704dcb06a518c3218086ffd452cb157caf7843c60571bb2ecf1` | `108b0e22e16212b088f5c8ecc06dcc2a7bc72f0c` (`Cargo.toml`, retained from `0.3.0-dev.writeback.8`) | Primary Tech 2 firmware engine (Chipsoft teardown fix & Pro identity check) |
| `libtech2_mdi.so` | `8b16aadcf235771e0855b6d0bdca26eb584edad53ea03a7f3056c34fc6180180` | `25b989c45cb895244b1998646a10b7c216ea1847` (`core-mdi/mdi-firmware-engine/OpenSAAB-T2/Cargo.toml`) | Classic MDI firmware engine |
| `libtech2_mx.so` | `cc15842ac6bf8704dcb06a518c3218086ffd452cb157caf7843c60571bb2ecf1` | `108b0e22e16212b088f5c8ecc06dcc2a7bc72f0c` (`Cargo.toml`, retained from `0.3.0-dev.writeback.8`) | MX+ firmware engine |
| `libtech2_recovered.so` | `8623b963c455b09fb18a03c64df9db082b6c2cbe640082eab6d698213e770d03` | `25b989c45cb895244b1998646a10b7c216ea1847` (`core-recovered/emulator/Cargo.toml`) | Recovered-core firmware engine |

## 4. macOS Apple Silicon (`arm64`) Native Components (11 Mach-O Binaries)

All eleven Mach-O binaries are archived in `OpenSAAB-0.3.0-beta.1-macos-arm64-native-components.zip` (`5,294,284` bytes, SHA-256 `d048840ff0d63b0608dc5c277a6ba1cef19ed62a64be0aadbc628a8f83be673c`) built from clean commit `41b67784fce35d03024ba3efcfc250f6df683da0`:

| Binary | SHA-256 |
| --- | --- |
| `OpenSAAB` | `cbc01a8407ff3789861dd63ce4fb36b0947c2b0201e2092dc4c3da27f6f260d5` |
| `chipsoft-probe` | `da659fc986ffca091ef111e7793fc47bf7d669009d5f276c96dc7f60a2d8df07` |
| `chipsoft-vin` | `a3546f6f3887b41fc90e1f5c815bfa8aa5a4e982106a6b55ebc3ed3eae7f0a72` |
| `nano-usb-probe` | `77058dfb6bd253555da504803bfe5804ec235ec2e19127e710c545a96c407c4f` |
| `opensaab-connection` | `aaaa3aeba990d60a64a4111172d7929883592835681a5a3e46eb7ff9dc7d4d29` |
| `opensaab-mcp` | `220c6031db1fc5424de256ad50632f07e72f8aaf3e139189f5a88e0c0a8e070b` |
| `opensaab-mdi` | `c759b40ae5e8a93ac85fca0f8e0fb79631da1b5ad0bad2f42ce1bcc7f797abd1` |
| `opensaab-reports` | `eee47ecdc28babc719d33c9b5de9ac032ad41c2d82682b49b19449464716bbb3` |
| `opensaab-security` | `290b9a2faf02a16c0620ddc46570a4e7385fd885e54c60727556ab0d8dc0470b` |
| `opensaab-tech2-companion` | `965c3af54712e0fbcf1cedb1ab730c42e1062a011b9b05a6927d785934bdf9c1` |
| `tech2-emu` | `544555d537ba02e8d85350d482323ac35fd432120d48dfb11a0786db0533c9ec` |

## 5. Verification Scope

- Both published packages passed installation verification, exact-byte hash verification, and anonymous live download checks.
- Repeat physical adapter and live-vehicle verification on the exact published `0.3.0-beta.1` binaries remains pending.
