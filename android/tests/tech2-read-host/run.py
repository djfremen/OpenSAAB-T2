#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Host-only Tech2Read through generated USB packets and the owned Swift --fixture child."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import selectors
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
RESEARCH = Path("/Users/mini4/tech2-emu")
VERSION = "0.3.0-dev.slim.1"
FIXTURE_VERSION = "0.3.0-dev.serial.5"
NAME = f"OpenSAAB-SerialBridge-{FIXTURE_VERSION}-macos-arm64"
HELPER = RESEARCH / "experiments/tech2-serial-mac-bridge/target" / NAME / NAME
OUTPUT = RESEARCH / "output/tech2-main-20261215/slim.1/android-arm64"
JNI = OUTPUT / "native/host/libopensaab_tech2_serial.dylib"
JBR = Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin")
SOURCES = [REPO / "android/tech2-dev/com/opensaab/usb" / f"Tech2{unit}.java"
           for unit in ("Read", "Cable", "Native", "Port", "Simulation", "MacPort", "Status", "Trace", "Exchange", "Console")]
SOURCES.append(HERE / "Tech2ReadHost.java")


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require(ok, what):
    if not ok:
        raise RuntimeError(what)


def line(child, timeout=6):
    # Pipes are unbuffered so queued readiness messages remain visible to select.
    with selectors.DefaultSelector() as selector:
        selector.register(child.stdout, selectors.EVENT_READ)
        require(selector.select(timeout=timeout), "Timed out waiting for child")
        data = child.stdout.readline(256)
        require(data.endswith(b"\n"), "Unexpected end of child output")
        return data.decode("ascii").strip()


def stop(child):
    if child.poll() is None:
        child.terminate()
    try:
        return child.wait(timeout=3)
    except subprocess.TimeoutExpired:
        child.kill()
        child.wait()
        raise


def exercise(directory, simulation_only):
    results, events = [], []
    port = "FIXTURE 127.0.0.1:18768"
    reference = hashlib.sha256(bytes((i*37+13) % 256 for i in range(714))).hexdigest()
    command = [JBR / "java", "--enable-native-access=ALL-UNNAMED", "-Djava.net.useSystemProxies=false",
               f"-Djava.library.path={JNI.parent}", "-cp", directory, "com.opensaab.usb.Tech2ReadHost"]
    if simulation_only:
        lines = subprocess.check_output([*command, "--simulation-only"], cwd=directory,
                                        stdin=subprocess.DEVNULL, text=True, timeout=40).splitlines()
        wanted = [f"PASS SIM {profile} {test}" for profile in ("FTDI", "KEYSPAN")
                  for test in ("STOP_400", "RECOVERY", "LATE_STOP", "STALE_SELECTION", "FRESH_READ",
                               "INJECT_AND_RESET", "CONFIRM", "DISCONNECT", "EXPIRE")]
        require(lines == ["REFERENCE " + reference, *wanted, "DONE"], "unexpected simulation output")
        require(not (directory / "no_backup").exists(), "simulation persisted state")
        return
    # Only the host loopback branch is exercised. Do not connect if binding failed.
    with subprocess.Popen([HELPER, "--fixture"], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          cwd=directory, bufsize=0) as bridge:
        try:
            require(line(bridge) == f"OpenSAAB Serial Bridge {FIXTURE_VERSION} (Apple Silicon)", "helper identity")
            require(line(bridge) == port, "test needs a free IPv4 loopback port 18768")
            with subprocess.Popen(command, cwd=directory, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  bufsize=0) as java:
                try:
                    require(line(java) == "REFERENCE " + reference, "independent reference mismatch")
                    while True:
                        result = line(java)
                        if result == "WAIT_FIXTURE":
                            require(bridge.poll() is None, "fixture no longer running")
                            java.stdin.write(b"READY\n")
                        elif result == "DONE":
                            break
                        else:
                            require(result.startswith("PASS "), "unexpected test output")
                            if result.startswith("PASS MAC "):
                                event = line(bridge)
                                expected = "unconfirmed" if result.endswith("STOP_400") else "yes"
                                require(event == f"Session ended. exit_ack={expected} host_release=ok",
                                        "host exit/release mismatch")
                                events.append(event)
                                require(line(bridge) == port, "fixture did not rebind")
                            results.append(result)
                            print(result, flush=True)
                    require(java.wait(timeout=3) == 0, "host reader failed")
                finally:
                    stop(java)
        finally:
            code = stop(bridge)
        require(code == 0, "Swift fixture did not stop cleanly")
    require(results == [f"PASS {route} {profile} {test}"
                        for route in ("SIM", "MAC") for profile in ("FTDI", "KEYSPAN")
                        for test in ("STOP_400", "RECOVERY", "LATE_STOP", "STALE_SELECTION", "FRESH_READ")],
            "unexpected test matrix")
    require(not (directory / "no_backup").exists(), "simulation persisted state")
    return dict(results=results, loopback_events=events, fixture_sha256=reference,
                full_digests_verified=16, no_synthetic_files=True, fixture_child_stopped=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--receipt", action="store_true", help="Retain a new local result with input hashes.")
    mode.add_argument("--simulation-only", action="store_true", help="No helper, socket or loopback.")
    args = parser.parse_args()
    inputs = {str(f): sha(f) for f in [*SOURCES, Path(__file__).resolve(), JNI]}
    if not args.simulation_only:
        inputs[str(HELPER)] = sha(HELPER)
        require(inputs[str(HELPER)] == "771dca4d863dff94422cdebba30b00abe78c797c0c129fd6545426253933524a",
                "unexpected Swift helper")
    require(inputs[str(JNI)] == "546d513cec46d0a4e7a5152b9710463018dd55b54e10b7ae9fb7b6dda0a39c6a",
            "unexpected macOS JNI library")
    with tempfile.TemporaryDirectory(prefix="classes-", dir=HERE) as temp:
        directory = Path(temp)
        subprocess.run([JBR / "javac", "--release", "11", "-d", directory, *SOURCES], check=True, timeout=30)
        receipt = exercise(directory, args.simulation_only)
    require(all(sha(Path(f)) == h for f,h in inputs.items()), "input changed during test")
    if args.simulation_only:
        print("PASS 10 regression cases, 2 injection/reset pairs, 4 wrong sizes, "
              "6 confirmation/disconnect/timeout cases, 14 complete 714-byte digest checks, "
              "no saved status or sockets")
        return
    print("PASS 20 cases, 16 complete 714-byte digest checks, no persisted snapshots, fixture stopped")
    if args.receipt:
        now = datetime.now(timezone.utc)
        receipt.update(version=VERSION, timestamp=now.isoformat(), input_sha256=inputs,
                       source_base=subprocess.check_output(["git","rev-parse","HEAD"],cwd=REPO,text=True).strip(),
                       java=subprocess.check_output([JBR / "java","--version"], text=True).splitlines()[0],
                       scope="Uninstalled Java source and macOS arm64 JNI, simulation and Swift fixture via 127.0.0.1 only",
                       untested=["Android runtime, APK or UI", "emulator alias or adb reverse", "USB/OTG, Mac adapters, handheld, vehicle"])
        folder = OUTPUT / "bridge-mock"
        folder.mkdir(parents=True, exist_ok=True)
        file = folder / now.strftime("host-%Y%m%dT%H%M%S.%fZ.json")
        with file.open("x") as out:
            json.dump(receipt, out, indent=2)
            out.write("\n")
        print(file)


if __name__ == "__main__":
    main()
