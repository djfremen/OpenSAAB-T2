# Omarchy x86_64 installer test — passed offline checks

Status: **The existing OpenSAAB 0.1.1 Linux package installs and runs offline in a fresh Omarchy VM.** This does not establish Android-reference UI parity, language-selector parity, live adapter support, or other Linux distribution coverage.

## Environment and exact artifact

- Host: M4 Mac mini, 16 GiB RAM; UTM/QEMU x86_64 CPU emulation.
- VM: `OpenSAAB Omarchy x86_64 Test`, UUID `61E8F7EE-AE4E-4648-806E-EAFB279AACFF`; Q35, two cores, 4 GiB RAM, 64 GiB virtual disk, OpenGL display, shared/NAT network, no shared Mac directory.
- Guest: Omarchy 4.0.4, kernel `7.2.5-3-omarchy`, x86_64, glibc 2.44.
- Official ISO: `https://iso.omarchy.org/omarchy-4.0.4.iso`; verified against the vendor SHA-256 file. Installation completed in 18m45s under emulation. ISO detached after installation; installed disk unlocked and reached the desktop, including after the owner-requested reboot. No password is recorded here.
- Archive: `OpenSAAB-0.1.1-linux-x86_64.tar.gz`, 2,532,600 bytes.
- SHA-256: `a5a18c1eb5c02d12547d94bb5e5fd01d67d4e215cfd769cd8f3422fc8747d81b`.
- Embedded source commit: `d7965ef4a46d2ef3aa8bbb3f091969adc062cfdf`, clean source; unsigned. Required glibc symbol floor: 2.39.
- All 95 embedded payload hashes matched before transfer. Guest transfer checksums also passed. Firmware was imported privately and is not included in the distributed archive or Git.

## Verified behavior

The existing `test_lifecycle.py` passed inside an isolated guest home: install, manifest hashes, desktop entry with spaces, missing/invalid/repeated runtime import handling, repair, uninstall, firmware/log preservation, reinstall, and protection of unrelated files. This is a same-package lifecycle test, not an upgrade from every older release.

A separate per-user installation succeeded at `/home/opensaab/.local/opt/opensaab`, with the command in `~/.local/bin`. Private runtime import and `--check-runtime` succeeded. `ldd` resolved all linked libraries without missing dependencies. Python and `desktop-file-validate` were already available; no additional packages were needed.

Launching the installed `opensaab` command in the guest desktop opened the graphical emulator. The supplied local image displayed the Tech2 splash, version 9.250, North American Operations. Enter reached Main Menu; Enter on Diagnostics reached Model Year selection. Down changed the selection from 2012 to 2011; Escape returned to Main Menu. The event console reflected these inputs and stated that no live adapter was selected. The app was left at Main Menu for inspection.

## VM input limitation

Long injected keyboard strings initially lost characters and repeated keys. Reboot restored short-command operation but did not eliminate the long-input issue. Sending short chunks and verifying the command before execution allowed the transfer and validation to complete. Clipboard paste timed out. This is a VM interaction limitation; it is not evidence of an OpenSAAB installer defect. Guest address was `192.168.64.4`; a temporary transfer server on the host's VM-only interface was stopped after testing.

## Evidence and limits

`OMARCHY_VM_RECEIPT_2026-09-20.json` records hashes of the private validation log and two screenshots. Local evidence is under `~/.local/share/opensaab/linux-omarchy-20260920/`: `guest-validation.log`, `main-menu.png`, and `model-year-selection.png`. VM disk, private firmware, downloaded ISO and screenshots remain outside Git.

The current Linux package still uses the earlier offline frontend. The Android-reference controls, transactional language selector, and Linux Chipsoft VIN/DTC workflow remain to be integrated. No USB adapter or vehicle was attached. Performance under x86 emulation on an M4 is not a native Linux benchmark. The first-run graphical firmware picker and full public-distribution workflow were not exercised; runtime import used the supported CLI.
