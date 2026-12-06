#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Exercise a built package in an isolated home; does not change the live app."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path, help="Extracted package directory")
    args = parser.parse_args()
    package = args.package.resolve()
    manifest = json.loads((package / "app/build.json").read_text())
    with tempfile.TemporaryDirectory(prefix="opensaab-lifecycle-") as temporary:
        home = Path(temporary) / "test home"
        home.mkdir()
        env = dict(os.environ, HOME=str(home), XDG_DATA_HOME=str(home / ".local/share"))
        env.pop("DISPLAY", None)
        env.pop("WAYLAND_DISPLAY", None)
        stem = 'OpenSAAB-'+manifest['version']+'-linux-x86_64'
        app = home / '.local/opt' / stem
        command = home / '.local/bin' / stem
        data = home / ".local/share/opensaab"
        desktop = home / '.local/share/applications' / (stem+'.desktop')

        def run(*arguments, expected=0):
            result = subprocess.run([str(a) for a in arguments], env=env, capture_output=True, text=True)
            assert result.returncode == expected, (arguments, result.returncode, result.stdout, result.stderr)
            return result

        def install(*arguments):
            return run(sys.executable, package / "install.py", *arguments)

        def verify():
            for name, digest in manifest["files"].items():
                assert hashlib.sha256((app / name).read_bytes()).hexdigest() == digest, name
            assert command.resolve() == app / "launcher.py"
            run("desktop-file-validate", desktop)

        install()
        verify()
        run(command, "--check-runtime", expected=1)
        invalid = home / "invalid"
        invalid.mkdir()
        run(command, "--import-runtime", invalid, expected=1)
        assert not (data / "runtime").exists()
        # Marker fixtures test preservation/import, never launch the emulator.
        firmware = home / "private fixture"
        firmware.mkdir()
        for name in ("eprom.bin", "opsys.dwn", "candi.bin", "Saab NAO.bin"):
            (firmware / name).write_bytes(b"private test fixture\n")
        run(command, "--import-runtime", firmware)
        run(command, "--check-runtime")
        run(command, "--import-runtime", firmware, expected=1)
        (data / "runs").mkdir()
        log = data / "runs/keep.log"
        log.write_text("keep my session\n")
        (app / "launcher.py").unlink()
        install()
        verify()
        run(command, "--check-runtime")
        install("--uninstall")
        assert not app.exists() and not command.is_symlink() and not desktop.exists()
        assert log.read_text() == "keep my session\n"
        assert all(p.read_bytes() == b"private test fixture\n" for p in (data / "runtime").iterdir())
        install()
        verify()
        run(command, "--check-runtime")
        # Refuse to replace an unrelated application/command.
        install("--uninstall")
        command.write_text("unrelated user command\n")
        run(sys.executable, package / "install.py", expected=1)
        assert command.read_text() == "unrelated user command\n"
        assert not app.exists()
        print("PASS: install, manifest hashes, desktop entry with spaces, missing/invalid/repeat import, "
              "repair, uninstall, firmware/log preservation, reinstall, unrelated-file protection")


if __name__ == "__main__":
    main()
