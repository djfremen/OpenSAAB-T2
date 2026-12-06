#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""OpenSAAB Linux launcher: private firmware import and offline sessions."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

REQUIRED = ("eprom.bin", "opsys.dwn", "candi.bin", "Saab NAO.bin")
DATA = Path(os.environ.get("XDG_DATA_HOME", str(Path.home() / ".local/share"))) / "opensaab"
RUNTIME = DATA / "runtime"
APP = Path(__file__).resolve().parent


def validate(folder):
    for name in REQUIRED:
        file = folder / name
        if not file.is_file() or file.stat().st_size == 0 or not os.access(file, os.R_OK):
            raise RuntimeError(f"Missing or unreadable firmware: {file}")


def import_runtime(source):
    validate(source)
    if RUNTIME.exists():
        raise RuntimeError(f"Firmware already exists at {RUNTIME}; it was left unchanged.")
    DATA.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="runtime-import-", dir=DATA) as temp:
        stage = Path(temp) / "runtime"
        stage.mkdir()
        for name in REQUIRED:
            shutil.copy2(source / name, stage / name)
        validate(stage)
        stage.rename(RUNTIME)


def dialog(message=None):
    """Use an installed desktop dialog; no network or package installation."""
    title = "OpenSAAB — Import firmware"
    prompt = "Select the folder containing eprom.bin, opsys.dwn, candi.bin and Saab NAO.bin."
    if shutil.which("kdialog"):
        args = ["kdialog", "--title", title]
        args += ["--error", message] if message else ["--getexistingdirectory", str(Path.home())]
    elif shutil.which("zenity") or shutil.which("yad"):
        tool = "zenity" if shutil.which("zenity") else "yad"
        args = [tool, "--title", "OpenSAAB"]
        args += ["--error", "--text", message] if message else ["--file-selection", "--directory", "--title", prompt]
    else:
        raise RuntimeError("Install kdialog, zenity or yad for graphical firmware import, or run "
                           "opensaab --import-runtime /path/to/firmware in a terminal.")
    result = subprocess.run(args, capture_output=True, text=True)
    if result.returncode == 0:
        return result.stdout.strip() or None
    if result.returncode == 1:  # user cancelled
        return None
    raise RuntimeError(f"Desktop dialog failed: {result.stderr.strip()}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--check-runtime", action="store_true")
    group.add_argument("--import-runtime", type=Path)
    args = parser.parse_args()
    if args.import_runtime:
        import_runtime(args.import_runtime)
        print(f"Imported firmware to {RUNTIME}")
        return
    if args.check_runtime:
        if (RUNTIME / 'Saab NAO.bin').exists():
            validate(RUNTIME)
        else:
            from shell_core import FirmwareStore
            store = FirmwareStore(DATA, APP / 'firmware-catalog.json')
            store.validate_core()
            if store.selected is None:
                raise RuntimeError('Choose a diagnostic firmware language first.')
            store.validate_card(store.selected)
        print(f"Firmware files are readable: {RUNTIME}")
        return
    if not os.environ.get("DISPLAY") and not os.environ.get("WAYLAND_DISPLAY"):
        raise RuntimeError("Launch OpenSAAB from your Linux desktop; no graphical session was found.")
    try:
        from shell import run
    except ImportError as exc:
        raise RuntimeError("The Linux interface requires Python Tkinter and Pillow. "
                           "Install your distribution's python-tk/tk and python-pillow packages.") from exc
    run(APP, DATA)


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError) as exc:
        print(f"OpenSAAB: {exc}", file=sys.stderr)
        if len(sys.argv) == 1 and (os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY")):
            try:
                dialog(str(exc))
            except (OSError, RuntimeError):
                pass
        sys.exit(1)
