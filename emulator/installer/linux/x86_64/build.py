#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Build a firmware-free Linux x86_64 archive with a per-user installer."""
import argparse
import hashlib
import json
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tarfile
import tempfile
import sys

HERE = Path(__file__).resolve().parent
EMULATOR = HERE.parents[2]
ROOT = EMULATOR.parent
TARGET = "x86_64-unknown-linux-gnu"
VERSION = json.loads((ROOT / 'releases/cohort.json').read_text())['version']


def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=EMULATOR / "dist/linux/x86_64")
    parser.add_argument("--engine-package", type=Path, help="Reuse a manifest-verified Linux engine archive; preserves separate engine provenance")
    options = parser.parse_args()
    sys.path.insert(0, str(ROOT / 'tools/release'))
    from cohort import load, validate_sources
    problems = validate_sources(ROOT, load(ROOT), 'linux-x86_64')
    if problems: raise ValueError('; '.join(problems))
    if not options.engine_package and (platform.system() != "Linux" or platform.machine() != "x86_64"):
        raise SystemExit("Run this builder on Linux x86_64.")
    output = options.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    package_name = f"OpenSAAB-{VERSION}-linux-x86_64"
    destination = output / (package_name + ".tar.gz")
    if destination.exists():
        raise SystemExit(f"Output already exists; choose another --output directory: {destination}")
    if not options.engine_package:
        run("cargo", "build", "--locked", "--release", "--features", "load-test", "--target", TARGET,
        "--manifest-path", EMULATOR / "Cargo.toml")
    with tempfile.TemporaryDirectory(prefix="opensaab-linux-") as temporary:
        stage = Path(temporary) / package_name
        app = stage / "app"
        app.mkdir(parents=True)
        binary = app / "tech2-emu"
        engine_provenance = None
        if options.engine_package:
            with tarfile.open(options.engine_package) as archive:
                manifests = [m for m in archive.getmembers() if m.name.endswith('/app/build.json') and m.isfile()]
                if len(manifests) != 1:
                    raise SystemExit('Expected one engine package manifest')
                m = manifests[0]
                old = json.load(archive.extractfile(m))
                if old['platform'] != 'linux' or old['architecture'] != 'x86_64' or old['source_dirty']:
                    raise SystemExit('Expected clean-source Linux x86_64 engine package')
                prefix = m.name[:-len('build.json')]
                for name, expected in old['files'].items():
                    if Path(name).is_absolute() or '..' in Path(name).parts:
                        raise SystemExit('Invalid engine package path')
                    member = archive.getmember(prefix + name)
                    if not member.isfile() or member.size > 64 * 1024 * 1024:
                        raise SystemExit('Invalid engine package member')
                    data = archive.extractfile(member).read()
                    if hashlib.sha256(data).hexdigest() != expected:
                        raise SystemExit('Engine package checksum mismatch: ' + name)
                    target = app / name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)
                binary.chmod(0o755)
                if b'--interactive-headless' not in binary.read_bytes():
                    raise SystemExit('Engine does not support the interactive shell')
                glibc = old['glibc_symbol_floor']
                engine_provenance = dict(source_commit=old['source_commit'],
                    artifact_sha256=digest(options.engine_package), binary_sha256=digest(binary))
        else:
            shutil.copy2(EMULATOR / "target" / TARGET / "release/tech2-emu", binary)
            header = run("readelf", "-h", binary, capture_output=True, text=True).stdout
            if "ELF64" not in header or "X86-64" not in header:
                raise SystemExit("Expected a native Linux x86_64 ELF executable.")
            versions = run("readelf", "--version-info", binary, capture_output=True, text=True).stdout
            glibc = max(set(re.findall(r"GLIBC_(\d+\.\d+)", versions)), key=lambda v: tuple(map(int, v.split('.'))))
        shutil.copy2(HERE / "launcher.py", app / "launcher.py")
        (app / "launcher.py").chmod(0o755)
        for name in ('shell.py', 'shell_core.py', 'security_status.py', 'program_identity.py'):
            shutil.copy2(HERE / name, app / name)
        for name in ('firmware-catalog.json', 'interface-contract.json'):
            shutil.copy2(EMULATOR / 'ui' / name, app / name)
        shutil.copy2(HERE / "install.py", stage / "install.py")
        shutil.copy2(HERE / "INSTALL.txt", stage / "INSTALL.txt")
        shutil.copy2(EMULATOR / "assets/branding/opensaab-t2-logo-official.png", app / "opensaab.png")
        for file in ("LICENSE", "LICENSING.md", "THIRD_PARTY_NOTICES.md"):
            shutil.copy2(EMULATOR / file, app / file)
        if not options.engine_package:
            metadata = json.loads(run("cargo", "metadata", "--locked", "--format-version", "1",
                "--filter-platform", TARGET, "--features", "load-test", "--manifest-path", EMULATOR / "Cargo.toml",
                capture_output=True, text=True).stdout)
            ids = {node["id"] for node in metadata["resolve"]["nodes"]}
            dependencies = []
            for package in metadata["packages"]:
                if package["id"] not in ids or not package["source"]:
                    continue
                folder = Path(package["manifest_path"]).parent
                licenses = [p for p in folder.iterdir() if p.is_file() and
                            p.name.lower().startswith(("license", "licence", "copying", "notice", "copyright"))]
                if not licenses:
                    raise SystemExit(f"Missing dependency license text: {package['name']}")
                target = app / "licenses" / f"{package['name']}-{package['version']}"
                target.mkdir(parents=True)
                for file in licenses:
                    shutil.copy2(file, target / file.name)
                dependencies.append({key: package[key] for key in ("name", "version", "license")})
            (app / "dependencies.json").write_text(json.dumps(dependencies, indent=2) + "\n")
        commit = run("git", "-C", ROOT, "rev-parse", "HEAD", capture_output=True, text=True).stdout.strip()
        dirty = bool(run("git", "-C", ROOT, "status", "--porcelain", capture_output=True, text=True).stdout.strip())
        provenance = dict(version=VERSION, program_display_name=f"OpenSAAB {VERSION} x86_64", installed_program_name=f"OpenSAAB-{VERSION}-linux-x86_64", cohort_sha256=digest(ROOT / "releases/cohort.json"), platform="linux", architecture="x86_64", source_commit=commit,
                          source_dirty=dirty, firmware_included=False, signing="unsigned",
                          build_host=platform.platform(), glibc_symbol_floor=glibc,
                          engine_provenance=engine_provenance, gui_dependencies=["tkinter", "PIL.ImageTk"],
                          interface_contract_sha256=digest(app / "interface-contract.json"),
                          firmware_catalog_sha256=digest(app / "firmware-catalog.json"),
                          files={str(p.relative_to(app)): digest(p) for p in sorted(app.rglob("*")) if p.is_file()})
        (app / "build.json").write_text(json.dumps(provenance, indent=2) + "\n")
        with tarfile.open(destination, "w:gz") as archive:
            archive.add(stage, arcname=package_name)
        manifest = dict(provenance, artifact=destination.name, sha256=digest(destination))
        (output / (package_name + ".json")).write_text(json.dumps(manifest, indent=2) + "\n")
        (output / (package_name + ".sha256")).write_text(digest(destination) + "  " + destination.name + "\n")
        print(destination)


if __name__ == "__main__":
    main()
