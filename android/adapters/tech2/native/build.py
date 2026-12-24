"""Build the private reader JNI on Apple Silicon with a cached toolchain."""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import tomllib


NATIVE = Path(__file__).resolve().parent
TARGET = "aarch64-linux-android"
JNI = "Java_com_opensaab_usb_Tech2Native_step"
JNI_WRITE = "Java_com_opensaab_usb_Tech2Native_writeStep"
LIB = "libopensaab_tech2_serial"


def run(*args):
    return subprocess.check_output(args, cwd=NATIVE, text=True).strip()


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def source_files():
    files = [NATIVE / name for name in (
        "Cargo.toml", "Cargo.lock", "core/Cargo.toml", "build.py", "upstream.sha256"
    )]
    for folder in ("src", "core/src", "core/tests"):
        files.extend(sorted((NATIVE / folder).rglob("*.rs")))
    return {p.relative_to(NATIVE).as_posix(): digest(p) for p in files}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="New directory outside the checkout")
    dest = parser.parse_args().output.resolve()
    if dest.exists() or dest.is_relative_to(NATIVE.parents[3]):
        parser.error("Use a fresh output directory outside the checkout.")
    version = tomllib.loads((NATIVE / "Cargo.toml").read_text())["package"]["version"]
    inputs = source_files()
    sdk = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk"))
    ndk = sdk / "ndk/android-ndk-r29"
    tools = ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin"
    clang = tools / (TARGET + "26-clang")
    if not clang.is_file() or "host: aarch64-apple-darwin" not in run("rustc", "-vV"):
        parser.error("This build requires macOS ARM64 and the local Android NDK r29.")
    os.environ["CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"] = str(clang)
    flags = "-C link-arg=-Wl,-z,max-page-size=16384"
    os.environ["CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS"] = flags
    with tempfile.TemporaryDirectory() as temp:
        target_dir = Path(temp)
        os.environ["CARGO_TARGET_DIR"] = temp
        tests = run("cargo", "test", "--frozen", "--workspace")
        run("cargo", "build", "--release", "--frozen")
        run("cargo", "build", "--release", "--frozen", "--target", TARGET)
        android = target_dir / TARGET / "release" / (LIB + ".so")
        host = target_dir / "release" / (LIB + ".dylib")
        elf = run(tools / "llvm-readelf", "-h", "-lW", "--dyn-syms", android)
        loads = [line.split()[-1] for line in elf.splitlines() if line.lstrip().startswith("LOAD ")]
        if not all(s in elf for s in ("AArch64", "ELF64", JNI, JNI_WRITE)) or not loads or any(
            int(a, 16) < 16384 for a in loads
        ):
            raise SystemExit("Invalid Android architecture, JNI export or LOAD alignment")
        host_syms = run("nm", "-gU", host)
        if JNI not in host_syms or JNI_WRITE not in host_syms or "arm64" not in run("file", host):
            raise SystemExit("Invalid host JNI library")
        if source_files() != inputs:
            raise SystemExit("Source changed during build")
        dest.mkdir(parents=True)
        android_out = dest / "lib/arm64-v8a" / android.name
        host_out = dest / "host" / host.name
        for src, out in ((android, android_out), (host, host_out)):
            out.parent.mkdir(parents=True)
            shutil.copy2(src, out)
        (dest / "tests.log").write_text(tests + "\n")
        (dest / "elf.txt").write_text(elf + "\n")
        with tarfile.open(dest / "source.tar.gz", "x:gz") as archive:
            for name in inputs:
                archive.add(NATIVE / name, arcname=name)
        manifest = {
            "product": "OpenSAAB", "version": version, "target": "android-arm64",
            "abi": "arm64-v8a", "rust_target": TARGET, "min_api": 26,
            "host_test_only": "macos-arm64", "jni": [JNI, JNI_WRITE],
            "source": "Local JNI workspace at android/adapters/tech2/native",
            "base_revision": run("git", "rev-parse", "HEAD"),
            "source_sha256": inputs,
            "rustc": run("rustc", "-vV"), "cargo": run("cargo", "-V"),
            "ndk": (ndk / "source.properties").read_text().strip(), "rustflags": flags,
            "utc": datetime.now(timezone.utc).isoformat(),
            "capabilities": [
                "FTDI FT232R packet decoder",
                "CH340 1A86:7523 setup and raw UART, Physical Tech 2 reads only (verified on one repinned Tech 2 cable in dev preview)",
                "Keyspan USA-19HS control and packet decoder",
                "714-byte read with explicit warm exit acknowledgment",
                "Canonical VerifiedWriteSession (wrong-card sector-7 gate, buffered 0x87/0x88 erase polling, 0x2E02CA prepare, 714/714 readback before warm exit, in-session and post-crash restore)",
            ],
            "scope": "Offline Rust host tests and binary inspection. No app, hardware or vehicle verification.",
            "tests": [line for line in tests.splitlines() if line.startswith("test result:")],
            "sha256": {p.relative_to(dest).as_posix(): digest(p)
                       for p in sorted(dest.rglob("*")) if p.is_file()},
        }
        receipt = dest / "manifest.json"
        receipt.write_text(json.dumps(manifest, indent=2) + "\n")
        hashes = {**manifest["sha256"], receipt.name: digest(receipt)}
        (dest / "SHA256SUMS").write_text("".join(f"{value}  {name}\n" for name, value in hashes.items()))
        print(receipt)
        print((dest / "SHA256SUMS").read_text())


if __name__ == "__main__":
    main()
