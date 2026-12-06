# Linux x86_64 validation — September 20, 2026 UTC

## Environment

- EndeavourOS Mercury-T2, x86_64; Intel Core i9-9980HK, 8 cores / 16 threads.
- Linux 6.19.6-arch1-Watanare-T2-1-t2, glibc 2.43, KDE Plasma 6 Wayland session.
- Native Rust 1.93.0 `x86_64-unknown-linux-gnu` release build, locked dependencies,
  default GUI plus `load-test`, no CPU-specific build flags.
- SSH used to build, install, import the owner's private test firmware and launch
  the app in the existing desktop session. No system package update was needed.

## Results

- Native ELF64 x86-64 executable compiled successfully without emulator changes.
- Rust suite: **244 passed, 12 ignored, zero failures**. The macOS-specific tests
  are excluded on Linux; this is not a reduced run of the Linux suite.
- Firmware-free archive built with launcher, installer, dependency license texts,
  manifest, SHA-256 and source provenance. Highest required GLIBC symbol: **2.39**.
- Installer checked the manifest's payload hashes and linked-library availability.
- Isolated lifecycle test passed: installation, payload hashes, desktop-entry
  syntax with a space in the home path, missing/invalid/repeated firmware import,
  repair after deleting the launcher, uninstall, retained firmware and logs,
  reinstall, and refusal to overwrite an unrelated command.
- Actual user installation completed; all four private firmware files imported.
- Desktop launch recorded `verified_welcome=true`, `native_boot_ms=470`, and
  `candi_started=false`. This is the emulator's measured boot time, not a measured
  download/install/desktop-launch duration.
- Session logs recorded the user's Enter/arrow/select actions reaching Main Menu,
  Diagnostics, model-year selection, vehicle selection, and the 2004 Saab 9-3
  Sport All menu with DTC and ECU Information entries. No stderr output was
  present in the inspected session. These checks used emulator telemetry, not
  an independent screenshot inspection of the Linux desktop.

## Limits

This is an unsigned development preview for the tested machine. It is not yet a
universal Linux package, AppImage, distribution repository package, or release
qualified on older glibc systems. The GLIBC symbol floor is necessary but not
sufficient to establish compatibility with other distributions.

No Chipsoft/Nano detection, live CAN, VIN, ECU-information reply, or DTC read was
tested on Linux. The launcher intentionally selects offline emulation mode.
The Windows vendor J2534 DLL path does not provide native Linux driver support.

The graphical first-run folder picker was not manually exercised; this session
used the launcher's command-line importer. Installer lifecycle checks used an
isolated home and retained-data fixtures. Firmware and raw session logs remain
private and are excluded from the package and Git.
