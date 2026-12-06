#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Install/remove OpenSAAB for the current Linux user, preserving firmware and logs."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
OWNER = "OpenSAAB Linux user installation v1\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--uninstall", action="store_true")
    args = parser.parse_args()
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        raise RuntimeError("This package requires Linux x86_64.")
    if os.geteuid() == 0:
        raise RuntimeError("Run as your normal desktop user, without sudo.")
    base = Path.home() / ".local/opt"
    metadata=json.loads((HERE/'app/build.json').read_text())
    version=metadata['version']
    if not re.fullmatch(r'\d+\.\d+\.\d+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?',version) or metadata.get('architecture')!='x86_64':
        raise RuntimeError('Invalid packaged preview identity')
    stem=f'OpenSAAB-{version}-linux-x86_64'
    display=f'OpenSAAB {version} x86_64'
    if metadata.get('installed_program_name')!=stem or metadata.get('program_display_name')!=display:
        raise RuntimeError('Package identity mismatch')
    destination = base / stem
    command = Path.home() / '.local/bin' / stem
    data = Path(os.environ.get("XDG_DATA_HOME", str(Path.home() / ".local/share")))
    desktop = data / ("applications/"+stem+".desktop")
    # Share the host lock: never alter an application while diagnostics runs.
    guard = None
    lock = data/'opensaab/app.lock'
    if lock.exists():
        guard=lock.open('r+')
        try:fcntl.flock(guard,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:raise RuntimeError('Stop OpenSAAB before changing this installation.')
    marker = destination / ".opensaab-owned"
    if destination.exists() and (destination.is_symlink() or not marker.is_file() or marker.read_text() != OWNER):
        raise RuntimeError(f"Refusing to replace an unrecognized installation: {destination}")
    if command.is_symlink():
        if command.readlink() != destination / "launcher.py":
            raise RuntimeError(f"An unrelated command already exists: {command}")
    elif command.exists():
        raise RuntimeError(f"An unrelated command already exists: {command}")
    if desktop.exists() and "X-OpenSAAB-Managed=true\n" not in desktop.read_text():
        raise RuntimeError(f"An unrelated desktop entry already exists: {desktop}")
    if args.uninstall:
        if command.is_symlink():
            command.unlink()
        desktop.unlink(missing_ok=True)
        if destination.exists():
            shutil.rmtree(destination)
        print("Removed the application and launcher. Firmware and session logs were preserved.")
        return
    payload = HERE / "app"
    manifest = json.loads((payload / "build.json").read_text())
    for name, expected in manifest["files"].items():
        file = payload / name
        if hashlib.sha256(file.read_bytes()).hexdigest() != expected:
            raise RuntimeError(f"Package checksum mismatch: {name}")
    if manifest.get('gui_dependencies'):
        gui = subprocess.run(['python3', '-c', 'import tkinter; from PIL import ImageTk; from PIL.Image import Resampling'], capture_output=True, text=True)
        if gui.returncode:
            raise RuntimeError("The interface requires Tkinter and Pillow. Install your distribution's "
                               "Tk/Python Tkinter and Python Pillow packages, then rerun this installer. "
                               "The existing application was not changed.")
    deps = subprocess.run(["ldd", str(payload / "tech2-emu")], capture_output=True, text=True)
    if deps.returncode or "not found" in deps.stdout + deps.stderr:
        raise RuntimeError("Required runtime libraries are unavailable:\n" + deps.stdout + deps.stderr)
    if destination.exists() and (destination/'build.json').read_bytes() != (payload/'build.json').read_bytes():
        raise RuntimeError('Changed contents require a new full version; the installed preview is preserved.')
    base.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".opensaab-install-", dir=base) as temporary:
        stage = Path(temporary) / "app"
        shutil.copytree(payload, stage)
        (stage / ".opensaab-owned").write_text(OWNER)
        old = Path(temporary) / "previous"
        if destination.exists():
            destination.rename(old)
        try:
            stage.rename(destination)
        except OSError:
            if old.exists():
                old.rename(destination)
            raise
    command.parent.mkdir(parents=True, exist_ok=True)
    command.unlink(missing_ok=True)
    command.symlink_to(destination / "launcher.py")
    desktop.parent.mkdir(parents=True, exist_ok=True)
    # Desktop Exec quoting is separate from shell quoting (the spec expands %).
    executable = str(destination / "launcher.py").replace("\\", "\\\\").replace('"', '\\"').replace("`", "\\`").replace("$", "\\$").replace("%", "%%")
    executable = executable.replace("\\", "\\\\")
    desktop.write_text(f"[Desktop Entry]\nType=Application\nName={display}\n"
                       "Comment=Tech2 emulator — emulation mode\n"
                       f'Exec="{executable}"\n'
                       f"Icon={destination / 'opensaab.png'}\n"
                       "Terminal=false\nCategories=Utility;\nStartupNotify=false\nX-OpenSAAB-Managed=true\n")
    if shutil.which("update-desktop-database"):
        subprocess.run(["update-desktop-database", str(desktop.parent)], check=False)
    print(f"Installed OpenSAAB to {destination}\nLaunch OpenSAAB from your applications menu.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, ValueError) as exc:
        raise SystemExit(f"OpenSAAB: {exc}")
