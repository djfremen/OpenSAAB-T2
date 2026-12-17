#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Offline Java compile and source checks. No APK, Gradle, device, adb or network."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / 'scripts/android'))
from tech2_dev import sources


def require(ok, message):
    if not ok:
        raise AssertionError(message)


def check_wiring():
    main = (ROOT / 'android/tech2-app/com/opensaab/tech2/MainActivity.java').read_text()
    dev = ROOT / 'android/tech2-dev/com/opensaab/usb'
    home = (dev / 'Tech2Home.java').read_text()
    reader = (dev / 'Tech2Companion.java').read_text()
    require(main.index("PreviewWelcome.show") < main.index("Tech2Companion.home("), "welcome order")
    require(main.count("Tech2Companion.show(this)") == 1 and
            "if (atHome() && canSwitchMode())" in main, "reader bypass")
    require('if (running) { key(0x01); return true; }' in main, "firmware back handling")
    require('workspace.showSetup(!running)' in main, "idle and active workspace separation")
    for label in ["Tech 2 Emulator", "Physical Tech 2", "Diagnostics", "Settings"]:
        require('"' + label + '"' in home, "missing home choice " + label)
    for operation in ["selectAdapter(", "Tech2UsbPort", "Tech2Native", "startSession("]:
        require(operation not in home, "unexpected connection in mode chooser")
    offer = reader.split("private void offerSimulator()", 1)[1].split("private void discardImage()", 1)[0]
    require("enableSimulation = true;" in offer and "enableMacBridge" not in offer,
            "simulator action changed the Mac bridge")
    for check in ["!confirmation.consume(id)", "!job.allowRead()", "capture.setChecked(false)",
                  "Review cleanup", "Stop and close", "Disconnect"]:
        require(check in reader, "reader lost " + check)
    for source in [main, reader]:
        require("new SessionSheet.Console(" in source, "console presentation")
    print("PASS static welcome, chooser, navigation, consent and reader wiring")


def check_worker(folder, jdk, json_jar):
    classes = folder / "worker"
    classes.mkdir()
    stub = classes / "Context.java"
    stub.write_text("""package android.content;
        public final class Context {
            public final String versionName;
            private final String name, metadata;
            public Context(String name, String version, String metadata) {
                this.name = name; versionName = version; this.metadata = metadata;
            }
            public String getPackageName() { return name; }
            public Context getPackageManager() { return this; }
            public Context getPackageInfo(String pkg, int flags) { return this; }
            public Context getAssets() { return this; }
            public java.io.InputStream open(String file) throws java.io.IOException {
                if (!"build.json".equals(file) || metadata == null) throw new java.io.IOException();
                return new java.io.ByteArrayInputStream(metadata.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }""")
    require(json_jar.is_file(), "pass the local org.json JAR with --json-jar")
    profile = ROOT / "android/shared/com/opensaab/usb/AppBuildProfile.java"
    subprocess.run([jdk / "bin/javac", "-proc:none", "--release", "11", "-cp", json_jar,
                    "-d", classes, profile, stub, HERE / "WorkerProfileHost.java"], check=True, timeout=30)
    subprocess.run([jdk / "bin/java", "-cp", str(classes)+os.pathsep+str(json_jar),
                    "com.opensaab.usb.WorkerProfileHost"], check=True, timeout=10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--deps", type=Path, required=True,
                        help="Existing SDK builder output with report-libraries, report-inputs and report-generated")
    parser.add_argument("--sdk", type=Path, default=Path.home() / "Library/Android/sdk")
    parser.add_argument("--jdk", type=Path, default=Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home"))
    parser.add_argument("--json-jar", type=Path,
                        default=Path("/Applications/Android Studio.app/Contents/plugins/grazie/lib/org.json-json.jar"))
    args = parser.parse_args()
    check_wiring()
    sdk = args.sdk / "platforms/android-36/android.jar"
    jars = [sdk, *sorted((args.deps / "report-libraries").rglob("*.jar")),
            *sorted((args.deps / "report-inputs").glob("*.jar"))]
    generated = sorted((args.deps / "report-generated").rglob("*.java"))
    require(sdk.is_file() and len(jars) > 1 and generated, "missing local compile dependencies")
    cp = os.pathsep.join(map(str, jars))
    with tempfile.TemporaryDirectory(dir=HERE) as folder:
        check_worker(Path(folder), args.jdk, args.json_jar)
        for preview in (True, False):
            name = "slim" if preview else "ordinary"
            classes = Path(folder) / name
            classes.mkdir()
            files = [*sources(ROOT, preview), *generated]
            if preview:
                files.append(HERE / "SlimUiHost.java")
            subprocess.run([args.jdk / "bin/javac", "-proc:none", "-source", "8", "-target", "8",
                            "-cp", cp, "-d", classes, *files], check=True, timeout=90)
            ui = classes / "com/opensaab/usb"
            for cls in ("Tech2Home", "Tech2Simulation", "Tech2Read"):
                require((ui / (cls + ".class")).exists() == preview, name + " overlay leak or omission")
            # Private test video and VIN privacy are part of every build.
            for cls in ("Tech2Video", "VideoShareProvider", "VinPrivacy"):
                require((ui / (cls + ".class")).exists(), name + " missing " + cls)
            print("PASS", name, "Java compile and overlay inclusion")
            if preview:
                subprocess.run([args.jdk / "bin/java", "-cp", str(classes)+os.pathsep+cp,
                                "com.opensaab.usb.SlimUiHost"], check=True, timeout=10)


if __name__ == "__main__":
    main()
