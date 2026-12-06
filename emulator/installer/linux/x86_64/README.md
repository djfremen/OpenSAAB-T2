# Native Linux x86_64 preview — 0.2.0 interface candidate

Firmware-free `.tar.gz` containing the Rust emulator, Python Tk/Pillow interface, per-user
installer, and license texts. Intel/AMD x86_64 is the application architecture;
this is not an ARM package or a Windows compatibility-layer build.

## Build

Use Linux x86_64, Rust 1.93.0, Python 3.9+, a C compiler, pkg-config, binutils,
and the X11/Wayland development libraries required by minifb 0.25.0.
The validated EndeavourOS machine already supplied these system libraries.
Build with generic target settings (do not set `-C target-cpu=native`).

```sh
export PATH="$HOME/.cargo/bin:$PATH"
python3 emulator/installer/linux/x86_64/build.py
cargo test --locked --features load-test --target x86_64-unknown-linux-gnu --manifest-path emulator/Cargo.toml
```

Outputs go to `emulator/dist/linux/x86_64/`, which is ignored by Git.
Use `--output <directory>` for another build; existing artifacts are not replaced.
The manifest records revision, dirty state, SHA-256 hashes, build host and highest
required GLIBC symbol version. The first build requires GLIBC 2.39; that alone
does not establish compatibility with every distribution at or above that version.
Older distributions require a build against an older supported runtime baseline.

## Installation

Extract the archive and run `python3 install.py` as the desktop user, without sudo.
Open **OpenSAAB** in the applications menu. The interface requires Tkinter and Pillow/ImageTk; dependency checks happen before
replacing an installed application. Firmware selection imports the existing
runtime and offers the shared hash-pinned language catalog. The CLI importer is
retained. See [INSTALL.txt](INSTALL.txt).

The application lives at `~/.local/opt/opensaab`, with a command symlink under
`~/.local/bin` and an XDG applications menu entry. Private runtime files and logs
live under `${XDG_DATA_HOME:-~/.local/share}/opensaab`, outside the installation.
Install/repair/uninstall do not erase these data. The launcher uses the shared
optimized boot and deferred CANdi initialization. This package exposes emulation
mode only; adapter support is not qualified on Linux.

The package does not require Rust on the end-user machine. It requires Python,
glibc and compatible desktop libraries. It is currently an unsigned preview,
not an AppImage, DEB, RPM, or Arch system package.

## Validation

With an extracted package and `desktop-file-validate` installed:

```sh
python3 emulator/installer/linux/x86_64/test_lifecycle.py /path/to/OpenSAAB-0.2.0-linux-x86_64
```

This uses an isolated temporary home and firmware marker fixtures; it does not
alter the actual user's installation or start a diagnostic session.
See [VALIDATION.md](VALIDATION.md) for tested behavior and limitations.

## Reusing a qualified engine

The shell can be packaged around an existing manifest-verified Linux engine on
any build host, without claiming the engine was rebuilt from the new shell commit:

```sh
python3 emulator/installer/linux/x86_64/build.py --engine-package /path/to/OpenSAAB-0.1.1-linux-x86_64.tar.gz --output /new/output
python3 -m unittest discover -s emulator/installer/linux/x86_64 -p 'test_shell_core.py'
```

The manifest retains the engine's own source/artifact/binary hashes and glibc
floor. The package copies both shared catalogs and records their hashes. Existing
working packages remain rollback checkpoints. Headless tests cover firmware
activation, checksum failures, cancellation, migration, frame decoding, key
mailbox delivery and child shutdown. Installed visual checks remain separately
required; the new shell is not automatically qualified by the old 0.1.1 test.
