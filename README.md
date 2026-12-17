# OpenSAAB T2

## Public beta 0.3.0-beta.1 — December 16, 2026

OpenSAAB `0.3.0-beta.1` includes physical Tech 2 support on **64-bit Android** and **Apple silicon Macs**, plus a private in-app test video recorder with VINs hidden by default (`Show VIN`). Both packages passed installation checks; **repeat physical adapter and live-vehicle tests on these exact beta binaries are pending** (review any recorded clip before sharing).

| Platform | Download | Release details |
|---|---|---|
| Android 8+ with 64-bit ARM app support | [Signed APK](https://github.com/djfremen/OpenSAAB-T2/releases/download/v0.3.0-beta.1/OpenSAAB-0.3.0-beta.1-android-arm64.apk) | [Android notes, source and manifest](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.3.0-beta.1) |
| Apple silicon, macOS 12+ | [DMG](https://github.com/djfremen/OpenSAAB-T2/releases/download/macos-v0.3.0-beta.1/OpenSAAB-0.3.0-beta.1-macos-arm64.dmg) · Ad-hoc signed, no Apple notarization (right-click → Open on first launch) | [Mac notes, source and native components](https://github.com/djfremen/OpenSAAB-T2/releases/tag/macos-v0.3.0-beta.1) |

**Updating Android?** Download the signed APK directly above. **Android Setup 0.3.4** (for both 64-bit ARM and 32-bit ARM) and the in-app updater in **`0.2.30-preview.2` and `0.2.30-preview.3`** cannot detect the `-beta.1` catalog listing. Finish any active diagnostic session and back up your data, then install the APK directly over your existing same-key official app without uninstalling it first. If Android reports a signature conflict, keep your current installation.

The [22-second teaser](https://www.youtube.com/shorts/6DZkc_6LrD0) shows **pre-beta Android tests** (`0.3.0-dev.writeback.8` and `0.3.0-dev.writeback.11`) in a 2004 Saab 9-3 Sport. See [0.3.0-beta.1 build provenance and native-component notes](docs/OpenSAAB-0.3.0-beta.1-build-notes.md) for the exact published source archives and retained native-input map.

[Checksums and other platforms](https://www.opensaab.com/static/t2/download.html#current-channels) · [Adapter compatibility](https://www.opensaab.com/static/t2/download.html#compatibility) · [Share results in Discord **#testing-feedback**](https://discord.gg/FxnFe8vQht)

**OpenSAAB is and always will be free — no operator password, no subscription, and no paywall.** Testing, useful bug reports, documentation, and sharing the project all help. [Optional support on Ko-fi](https://ko-fi.com/djfremen) helps with hosting and test equipment.

## Other platforms and earlier previews — December 6–9, 2026

Intel Macs, Windows, Linux, and iOS remain on **0.2.30-preview.2**. Android 32-bit retains its separate legacy release (**Setup-based install pending Setup 0.3.5** — use the direct APK link below). For Android 64-bit rollback, **`0.2.30-preview.3`** is the diagnostic preview and recorded tested upgrade/rollback baseline, while **`0.2.30-preview.2`** is the earlier community preview.

| Platform | Release | Exact scope |
|---|---|---|
| Android ARM64 (diagnostic preview & rollback baseline) | [Signed APK, source and native components (`v0.2.30-preview.3`)](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.2.30-preview.3) | December 9 diagnostic preview adding MDI handshake/reporting telemetry; tested upgrade predecessor and recorded rollback baseline for `0.3.0-beta.1`. Downgrading requires uninstalling, which erases app data — export backups first. |
| Android ARM64 (community preview) | [Signed APK, source and native components (`v0.2.30-preview.2`)](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.2.30-preview.2) | December 6 community preview: signed upgrade from preview.40, data preservation, visible identity, and four synthetic reporting suites passed in an ARM64 emulator. Existing Full bindings retained; fresh Chipsoft/MDI/Nano/MX+ and vehicle repeats pending. |
| macOS Apple silicon / Intel | [Both DMGs, source and native components (`macos-v0.2.30-preview.2`)](https://github.com/djfremen/OpenSAAB-T2/releases/tag/macos-v0.2.30-preview.2) | Native packages, installed identities, and signatures checked. M4 installed self/UI-binding checks passed. Native Intel, wider OS, and fresh physical adapter/vehicle tests pending. Ad-hoc signed, not notarized. |
| Windows x86_64 | [Portable ZIP, source and native components (`windows-v0.2.30-preview.2`)](https://github.com/djfremen/OpenSAAB-T2/releases/tag/windows-v0.2.30-preview.2) | Native embedded identity fixed; PE metadata, embedded contract, and hashes checked. Windows UI/installation and physical hardware pending. Nano Full remains unavailable; no new MDI/OG enablement. |
| Linux x86_64 | [Offline/import preview (`linux-v0.2.30-preview.2`)](https://github.com/djfremen/OpenSAAB-T2/releases/tag/linux-v0.2.30-preview.2) | Actual ELF CLI and isolated install/repair/uninstall/data preservation passed under emulated Linux amd64 in Docker. GUI, Full adapter workflows, and physical hardware unqualified. |
| iOS ARM64 | [Unsigned developer app and matching source (`ios-v0.2.30-preview.2`)](https://github.com/djfremen/OpenSAAB-T2/releases/tag/ios-v0.2.30-preview.2) | Apple Mach-O app/static core compilation only; requires Xcode and your own signing. Not App Store/TestFlight or a normal iPhone installation. Host/adapter/physical qualification pending. |
| Android ARM32 | [Unchanged `0.1.0-headunit.17`](https://github.com/djfremen/OpenSAAB-T2/releases/tag/headunit-v0.1.0-headunit.17) | Separate legacy channel; does not inherit ARM64 changes or hardware claims. Setup-based install pending Setup 0.3.5 (use the direct APK). |

[Download instructions and checksums](https://www.opensaab.com/static/t2/download.html#current-channels) · [Share testing feedback in Discord **#testing-feedback**](https://discord.gg/FxnFe8vQht)

### Shared safety, update, and source rules

- **December 6 `0.2.30-preview.2` baseline notes:** Android `0.2.30-preview.2` improved MDI stage/failure and cleanup evidence, persistent reviewed-upload receipts, and explicit uncertain-delivery handling; macOS `0.2.30-preview.2` made fresh security collection reachable from Ready and improved cleanup/disconnect/session-limit diagnostics. No donor/PDM transport or security-algorithm fix is claimed. OG/K-Line, MDI2, and FTDI Nano enablement are not included.
- **Access & safety controls:** No operator password is required on any platform or channel. Explicit consent, cancellation, internal service authentication, response validation, and SSA import integrity checks remain. Unavailable Full bindings remain unavailable. No new donor ECM/PDM, programming/repair, interrupted-write recovery, or cross-platform hardware qualification is claimed.
- **Updates & rollback:** Stop diagnostics before updating. Install Android over the same-key existing app; keep backups and do not uninstall first (downgrading requires uninstalling and erases app data). Install versioned Mac/Windows/Linux packages alongside prior versions. Never replace an app during a diagnostic session.
- **Reporting issues:** Where the Full binding is available, begin with connect → read ECU information → Stop → reconnect. Share results in Discord **`#testing-feedback`** (join via `https://discord.gg/FxnFe8vQht`, starting in `#welcome`). Report the full version, OS, adapter/firmware, vehicle generation, diagnostic card/language, operation, and expected versus actual result. Keep VINs, PINs, seeds, SSA files, and raw logs private; review any report or video before sharing.
- **Exact matching source:** Use the matching source archive attached to each release tag (`61b0f499a9f1727b5ce4f128c2b5e23b51232941` for Android `v0.3.0-beta.1`; `41b67784fce35d03024ba3efcfc250f6df683da0` for macOS `macos-v0.3.0-beta.1`; `25b989c45cb895244b1998646a10b7c216ea1847` for Android `v0.2.30-preview.3`; and for December 6 `0.2.30-preview.2`: Android `2f6b1fbaa031896a10d30771e0e4c584dde50638`, macOS `c56a7ef99ed5a440b6f51526b7c678f23140a6e3`, Windows/Linux `5ede82c0f3a6dec7764ebdaa445de67648a0dc76`, iOS `b9e632739bd080760d1a22fcb69b48bbe0b94d1e`). See [0.3.0-beta.1 build notes](docs/OpenSAAB-0.3.0-beta.1-build-notes.md). The default branch provides historical Android implementation context.

<details>
<summary>Historical implementation notes and test results through October 22, 2026</summary>

**Head-unit development branch:** experimental 32-bit ARM work is isolated under the explicit `headunit-arm32` build profile. It has a separate APK and release schedule. See [build targets and separation rules](docs/ANDROID_BUILD_TARGETS.md).

Original diagnostic menus on Android, powered by a Rust emulator and selected USB or Bluetooth adapters.

**Public Android development preview: v0.1.1-preview.40 ARM64 (`OpenSAAB_64_22OCT26_v0.1.1-preview.40.apk`, versionCode `101040`). Known issues remain; this is not a qualified stable release.**

[Download the signed ARM64 APK](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.1.1-preview.40) · [Release naming](docs/RELEASE_NAMING.md) · [Installation guide](docs/INSTALL.md) · [Website](https://www.opensaab.com/) · [Support on Ko-fi](https://ko-fi.com/djfremen)

## Android 0.1.1-preview.40 — Full-session developer preview, October 22

Normal MX+, Chipsoft Pro, Classic MDI and GM VCX Nano connections retain their existing Full-session bindings, without the old Read-only/Full picker or an inherited Read preference changing normal entry. Original confirmations, ECU authorization, cancellation and SSA integrity checks remain. No operator password is required.

On the exact signed APK with a 2004 Saab 9-3 Sport (9440), Chipsoft completed fresh security collection/import and showed service-reset completion with matching oil-life/day readback. Its ordinary DTC scan issued 20 requests across 19 module screens, stopping at the final LOCK checkpoint before the final CIM read. Changing T8 traffic and one same-process warm reconnect were observed. MX+ separately reached key-status and Read Values screens.

**Known issues:** Chipsoft normal Stop reports protocol cleanup failure despite confirmed Android USB release. MX+ reconnect reliability and complete ordinary DTC coverage remain unresolved. An implausible airflow value and unnamed row need investigation; changing traffic does not validate numeric accuracy. Exact preview.40 MDI/Nano golden-path repeats remain pending. Earlier results do not qualify this APK or complete beta hardware-protection behavior.

Stop diagnostics before updating, keep important backups, and install over the same-key Android app. Same-package reinstall preserved 675 exported evidence files; direct preview.98 migration was not physically tested. Confirm **OpenSAAB 0.1.1-preview.40 ARM64** after installation. Retain evidence and stop the workflow if cleanup fails.

[Release notes, APK, exact source and native-component archive](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.1.1-preview.40) · [Download and install guide](https://www.opensaab.com/static/t2/download.html) · [Testing feedback](https://discord.gg/FxnFe8vQht)

Exact build source: `c2e38ff69979d404b22457de709381a6fb8eb017`, retained on `android-v0.1.1-preview.40-source` and in the matching-source archive. APK SHA-256: `a84d2e9d1df9fa617f2629b6d0d95405696ca3c403c2de9ab6dfdb36f994fd0c`. All eight native payloads, source pins, dependency inputs and notices are retained. Other platform channels remain independent.

## Mac 0.2.28-mxplus.5 — Intel and Apple silicon, October 20

Both Mac architectures have matching developer previews with card-derived security-transfer recognition, the existing USB backends, a read-only OBDLink MX+ Bluetooth route and optional local MCP. No operator password is required; explicit processing consent, cancellation and response/SSA integrity checks remain. MX+ clearing, security collection/processing and programming are unavailable. MCP is off by default and requires explicit local enablement.

[Intel DMG](https://github.com/djfremen/OpenSAAB-T2/releases/download/macos-v0.2.28-mxplus.5/OpenSAAB-0.2.28-mxplus.5-macos-x86_64.dmg) · [Apple silicon DMG](https://github.com/djfremen/OpenSAAB-T2/releases/download/macos-v0.2.28-mxplus.5/OpenSAAB-0.2.28-mxplus.5-macos-arm64.dmg) · [Release notes, exact matching source, manifests and hashes](https://github.com/djfremen/OpenSAAB-T2/releases/tag/macos-v0.2.28-mxplus.5) · [Installation and test scope](https://www.opensaab.com/static/t2/download.html#desktop)

Both exact native installed apps passed full identity, payload/signature, software self-test, all ten generated catalog-card prompt cases and Dutch offline firmware menu/clean Stop checks through packaged MCP. **Fresh physical MX+/USB vehicle tests and complete non-English security collection/service processing/SSA import remain pending.** Generated layouts and historical Intel MX+ key-status results do not qualify these new DMGs. macOS 12+, ad-hoc signed and not notarized. Stop diagnostics and quit the old app before installing the fully versioned new app alongside historical versions; updates remain manual.

The exact Mac source is commit `efad90e5bb06c54fb99770396f71a13c47066e6d`, linked from the release. This default branch remains the Android source line. Android, Windows and iOS retain separate versions and tests; MX+ is not yet released across every app version. Full parity remains unfinished.

## Corrected Android and Mac developer previews — October 16

We caught an error while checking the previews and corrected it. Sorry for the confusion.

**Android 0.1.0-preview.98 ARM64** is available with exact matching source, separately pinned later test source, manifests and checksums. It removes the operator password step and fixes the native/manual false splash deadline after a verified translated welcome. Exact signed-package emulator firmware/Stop, recovered-core identity, MCP, reporting and real Rust-panic checks passed. The .97-to-.98 upgrade preserved existing data. Physical Lenovo/Chipsoft/MDI/Nano/vehicle and live security-service checks remain pending. [Release and test limits](https://github.com/djfremen/OpenSAAB-T2/releases/tag/v0.1.0-preview.98).

**Mac 0.2.27-preview.3 for Apple silicon and Intel** removes the operator password step, retires the menu contract entry and clarifies consent wording. Apple silicon passed 289 installed assertions, security-worker checks and original Swedish 148 offline navigation/clean Stop. Both installed packages passed payload/hash/architecture/signature checks. Intel runtime remains pending; older Intel preview.7 live results do not qualify these new packages. Physical vehicle/adapter and live service/SSA qualification remain pending. macOS 12+, ad-hoc signed, no hardened runtime, not notarized. [Both Mac downloads and exact matching source](https://github.com/djfremen/OpenSAAB-T2/releases/tag/macos-v0.2.27-preview.3). Updates remain manual from the [download page](https://www.opensaab.com/static/t2/download.html#desktop).

Windows [0.2.18-preview.5](https://github.com/djfremen/OpenSAAB-T2/releases/tag/windows-v0.2.18-preview.5) remains a separate portable experiment; 0.2.17 preview.1 is its earlier recommendation. ARM32 0.1.0-headunit.17 and personal Mongoose 0.1.1-preview.3 retain separate scope. MCP/recovered-engine and other desktop experiments are separate. Full parity remains unfinished.

**Before installing:** Android 8.0+ with a 64-bit ARM Android system is required. Install over the same-key app to preserve data, and retain backups. Mac: stop diagnostics, then copy the fully versioned app alongside historical builds. [All channels and exact hashes](https://www.opensaab.com/static/t2/download.html#current-channels).

## What you can test

- Original Tech2 firmware menus with touch gestures, a collapsible keypad and console.
- Direct Chipsoft Pro USB connection, VIN/session identification, ECU information and DTC reading.
- Saved DTC reports grouped by module, user-reviewed sharing, and an optional donation link.
- Guided security-data collection and processing with explicit consent and no operator password; response validation and SSA-only import checks remain.
- Experimental Classic MDI USB transport in the main app, without a running Windows relay or standalone helper. Automatic classic-MDI initialization retrieves the adapter identity; no user connection-profile import is required for the tested route.
- First-run software download, extraction, verification and local storage; English Saab NAO is the default.

**Security processing requires internet access and explicit data-sharing consent; no operator password is required.** The existing public fixed primary-service header is a compatibility value, not caller authentication or endpoint abuse protection. Optional Bojer fallback requires permission and never receives that header. Processing cannot run offline. Installed firmware, local USB diagnostics and saved reports work without internet. Online VIN enrichment, downloads and sending email also need connectivity.

## Compatibility and limits

Android 8+ with a 64-bit ARM Android system is required. Pixel 7 is the current physical-phone baseline; a Mate 20 X owner has also confirmed installation and a Chipsoft DTC read. Head units are experimental and have not been validated for this release; QLED describes the display and does not establish Android ABI or USB-host support. Adapter screens currently use a portrait layout.

| Adapter / feature | Preview status |
|---|---|
| Chipsoft Pro | Exact preview.40 service reset/readback, ordinary module reads, T8 traffic and one warm reconnect observed; normal Stop reports protocol cleanup failure despite host USB release |
| OBDLink MX+ | Exact preview.40 key-status and Read Values screens observed; intermittent connection failures and incomplete ordinary DTC scanning remain unresolved |
| VCX Nano | Included with its existing Full-session binding; earlier vehicle results retain their original build scope; exact preview.40 golden-path repeat pending |
| Classic GM MDI | Included with native USB and its existing Full-session binding; earlier vehicle/USB-release results retain their original build scope; exact preview.40 golden-path repeat pending; MDI2 unqualified |
| Live data and module programming | Numeric accuracy and wider coverage unqualified; implausible airflow/unnamed row under investigation; no dependable programming claim |

Use **Run in emulation mode** to explore menus without connecting to a vehicle. Start physical testing with VIN/ECU information and DTC reading. A displayed DTC list is not proof every module was scanned. This preview does not promise universal module programming or configuration recovery.

### Nano development checkpoint — October 5, 2026

The Nano backend now establishes the transient PASSTHRU session before opening channels, using the OpenVCX-derived `GetInfo → A0 → 84 → A0 → A1 → A2` sequence and two fresh DH exchanges. A software-reboot test on Pixel 7 obtained a fresh VIN without Windows priming. Removing both USB and OBD power has not yet been tested; a software reboot does not qualify that physical cold start.

The owner-operated private `nano-init.4` app collected fresh security data, processed it through OpenSAAB and imported only the SSA card region. The original Saab menus then reported **Checking Security Access OK**, **Adding Unit OK** and **Add / Remove ECU finished** for SPA (Saab Parking Assistance) on one 2004 Saab 9-3 Sport. API processing/import alone is not a vehicle access grant. The default read profile, seed collection and private full native control remain distinct.

Private `nano-init.5` uses the existing shared background keypad queue and event-driven LCD pump in the Nano firmware screen. On the installed Pixel 7, nine menu keys reached the mailbox in 0–2 ms; 19 distinct guest display frames reached ImageView assignment in 5–68 ms (median 11 ms). These are app transport measurements, not a touch-to-ECU comparison. The menu-only check sent zero diagnostic transmissions and stopped with both channels and USB closed.

[The sanitized receipt](docs/android/ANDROID_NANO_SECURITY_SPA_2026-10-05.json) pins the tested private artifacts, results and remaining limits. Preview.56 publishes these source changes in a signed nondebug ARM64 beta. Its exact-package checks are recorded with the release; the private SPA Add result remains separate. Other architectures, adapters and vehicles require their own qualification.

Thanks to **[Erik Fuller (erik683)](https://github.com/erik683)** and **[OpenVCX](https://github.com/erik683/OpenVCX)**. We adapted his published Nano initialization code into the Rust backend; that work supplied the missing session handshake. The complete attribution, original copyright and LGPL/GPL texts accompany both the APK and matching source.

### MDI main-app milestone — October 5, 2026

The owner-operated Pixel7 `mdi-main.4` app collected fresh native security data, processed and imported it, then completed original SPA Add through **ECU finished**. Service read the key as **Working (Added)**, with four programmed CIM keys and 433MHz. That is a key-status read, not a new key-programming claim. All eight DTC list positions appear in the console; the saved report captured only four.

Preview.62 packages the same six native payloads in a signed nondebuggable ARM64 app and fixes report dismissal plus manual/stale security-data workflows. Read [the MDI guide](docs/adapters/MDI_ANDROID_PREVIEW.md) before trying it. No adapter credential is bundled: import your own connection profile locally. The configured Classic MDI fixture does not establish MDI2 or general adapter compatibility. The 128MiB structured-recorder boundary can end a session; report completeness, ending-state propagation and longer uninterrupted sessions remain tracked gaps.

The [reviewed milestone receipt](docs/android/MDI_OWNER_MILESTONE_2026-10-05.json) keeps owner-development proof separate from exact public-package checks. Raw VINs, seed/key material, API payloads and firmware/context backups remain private.

## Software and source

The APK includes `eprom.bin`, `opsys.dwn` and `candi.bin` as separately identified original support files. It does not include the larger Saab PCMCIA card. Choose/download a supported card during setup, or import one locally. Windows language DLLs do not translate Saab card images.

Original OpenSAAB source uses [MPL-2.0](LICENSE). Firmware and other third-party materials retain their own terms; the project license does not grant rights in them. See [licensing scope](LICENSING.md) and [dependency notices](THIRD_PARTY_NOTICES.md).

The OpenVCX-derived Nano initializer retains LGPL-3.0-only and its accompanying source attribution and license texts. The surrounding OpenSAAB source remains MPL-2.0.

Each published release attaches its own matching source archive, checksums, and manifest. Use the matching source archive attached to the release tag you are inspecting (see [0.3.0-beta.1 build notes](docs/OpenSAAB-0.3.0-beta.1-build-notes.md)). The release-signing key is private; independent byte-for-byte reproducibility has not yet been established. [Build instructions](ANDROID_STUDIO.md).

This is a clean source export, not a publication of private research history. Legacy vehicle-specific host-command fixtures use synthetic identities and are not supported public workflows. Use the original firmware menus for vehicle tasks. Developer auto-start intents are disabled in non-debuggable builds.

## Community

[Join the openSAAB Discord](https://discord.gg/FxnFe8vQht) for releases, help, testing feedback, and development. Start in **#welcome**, follow **#releases** for new builds, and post test reports in **#testing-feedback**.

[Questions and ideas](https://github.com/djfremen/OpenSAAB-T2/discussions) · [Report an issue](https://github.com/djfremen/OpenSAAB-T2/issues/new) · [Contribute](CONTRIBUTING.md)

Include app version, device/Android version, adapter model, menu path, and expected versus actual behavior. Use **Report issue** to prepare a support report and review it before sharing. Do not publish VINs, seeds/keys, SSA files, raw captures, firmware, passwords, or private screenshots. Reports are shared by the user, not silently uploaded.

Donations are voluntary and do not unlock features. A Google Play closed test is not running. Independent community project; not affiliated with Saab, GM, or adapter manufacturers.

### Adapter implementations

Adapter-specific USB code is organized into [Chipsoft Pro, VCX Nano and shared transport buckets](docs/adapters/README.md). That document describes detection, initialization ownership, and tested coverage.

</details>
