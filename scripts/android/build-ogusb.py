#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Package the isolated OG USB descriptor / recorder check without a vehicle transport."""
import hashlib, json, os, subprocess, sys, zipfile
from pathlib import Path
from xml.etree import ElementTree

repo = Path(__file__).resolve().parents[2]
os.chdir(repo)
out = Path(sys.argv[1]).resolve()
sdk = Path(os.getenv("ANDROID_HOME", Path.home()/"Library/Android/sdk"))
jdk = Path(os.getenv("JAVA_HOME", "/Applications/Android Studio.app/Contents/jbr/Contents/Home"))
os.environ["JAVA_HOME"] = str(jdk)
bt = sdk/"build-tools/36.0.0"
android = sdk/"platforms/android-36/android.jar"
src = Path("android/ogusb")
manifest = src/"AndroidManifest.xml"
root = ElementTree.parse(manifest).getroot()
ns = "{http://schemas.android.com/apk/res/android}"
version = root.get(ns+"versionName")
label = root.find("application").get(ns+"label")
assert label == f"OpenSAAB {version} Android (64-bit)"
assert not root.findall("uses-permission")
name = f"OpenSAAB-{version}-android-arm64"
shared = Path("android/shared/com/opensaab/usb")
files = [src/"OgUsbActivity.java"] + [shared/(n+".java") for n in (
    "AppBuildProfile", "ButtonStyle", "Tech2Companion", "Tech2Video", "Tech2VideoStore",
    "Tech2VideoEncoder", "VinPrivacy", "VideoShareProvider")]
res = Path("android/tech2-app/res")
inputs = sorted({*files, manifest, src/"README.md", Path("LICENSE"), Path("scripts/android/build-ogusb.py"),
                 *(p for p in res.rglob("*") if p.is_file() and not p.name.startswith("."))})

def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def run(*cmd):
    subprocess.run(cmd, check=True)

if Path(".git").exists():
    if subprocess.check_output(["git","status","--porcelain"]).strip():
        sys.exit("Require clean source before packaging")
    revision = subprocess.check_output(["git","rev-parse","HEAD"], text=True).strip()
else:
    snapshot = json.loads(Path("source-snapshot.json").read_text())
    revision = snapshot["revision"]
    assert snapshot["files"] == {str(f):sha(f) for f in inputs}
out.mkdir(parents=True, exist_ok=False)
work = out/"build"
classes = work/"classes"
classes.mkdir(parents=True)
apk = out/(name+".apk")
unsigned = work/"unsigned.apk"
aligned = work/"aligned.apk"
run(jdk/"bin/javac", "-source", "8", "-target", "8", "-Xlint:-options", "-cp", android, "-d", classes, *files)
run(bt/"d8","--min-api","29","--lib",android,"--output",work,*sorted(classes.rglob("*.class")))
run(bt/"aapt","package","-f","-M",manifest,"-S",res,"-I",android,"-F",unsigned)
build = dict(product="OpenSAAB", version=version, version_name=version, display_name=label,
             package=root.get("package"), source_revision=revision, platform="android", architecture="arm64",
             native_components=[], dex_sha256=sha(work/"classes.dex"), private_targeted_dev=True,
             capabilities=["USB descriptor check only","private app MP4","reviewed one-clip sharing","reviewed local text report"],
             security_access=dict(policy="security-access-password-1",mode="unavailable"),
             vehicle_communication=False, installed_verification="pending")
with zipfile.ZipFile(unsigned,"a",zipfile.ZIP_DEFLATED) as z:
    z.write(work/"classes.dex","classes.dex")
    z.write("LICENSE","assets/legal/LICENSE")
    z.writestr("assets/build.json",json.dumps(build))
run(bt/"zipalign","-f","4",unsigned,aligned)
run(bt/"apksigner","sign","--ks",os.environ["OG_KEYSTORE"],"--ks-pass","env:OG_PASSWORD","--out",apk,aligned)
run(bt/"apksigner","verify",apk)
with zipfile.ZipFile(apk) as z:
    assert not any(n.startswith("lib/") for n in z.namelist())
    assert hashlib.sha256(z.read("classes.dex")).hexdigest()==build["dex_sha256"]
source = out/(name+"-source.zip")
with zipfile.ZipFile(source,"w",zipfile.ZIP_DEFLATED) as z:
    for f in inputs:
        z.write(f)
    z.writestr("source-snapshot.json",json.dumps(dict(revision=revision, files={str(f):sha(f) for f in inputs})))
build.update(artifact_sha256=sha(apk),artifact_bytes=apk.stat().st_size, source_sha256=sha(source))
(out/(name+"-manifest.json")).write_text(json.dumps(build,indent=2)+"\n")
print(apk,sha(apk))
