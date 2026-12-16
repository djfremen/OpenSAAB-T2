#!/usr/bin/env python3
"""Build the Android firmware LCD/keypad app with installed SDK/JDK tools."""
import os
import json
import hashlib
import shutil
from pathlib import Path
import subprocess
import zipfile
import argparse
import re
import xml.etree.ElementTree as ET
from build_profiles import PROFILES, validate_elf
from report_dependencies import ReportDependencies
from release_metadata import preview_metadata
from native_payload_baseline import verify_files
from native_payload_inputs import load_inputs
import slim_package
import tech2_dev

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--release', action='store_true')
parser.add_argument('--release-date', help='Actual publication date; required for published builds (YYYY-MM-DD)')
parser.add_argument('--release-channel', choices=('developer_preview','qualified'), default='developer_preview')
parser.add_argument('--private-release-signing', action='store_true', help='Sign a private debuggable build with the existing app certificate')
parser.add_argument('--private-preview', action='store_true', help='Keep a non-debuggable locally signed preview explicitly private; does not publish it')
parser.add_argument('--native-input-manifest', type=Path, help='Complete hash-pinned native inputs with per-component built/retained provenance')
parser.add_argument('--tech2-dev-library', type=Path, help='Private serial dev ARM64 JNI library, debug signer only')
parser.add_argument('--tech2-dev-sha256', help='Exact SHA-256 pin for --tech2-dev-library')
parser.add_argument('--report-dependencies-manifest', type=Path, help='Serial dev only: reuse a local Gradle dependency export checked against the lock')
parser.add_argument('--output-dir', type=Path, help='Isolated packaging directory; defaults to the target-specific build directory')
parser.add_argument('--version-name', default='0.1-dev')
parser.add_argument('--version-code', type=int, default=1)
parser.add_argument('--profile', choices=PROFILES, default='arm64')
args = parser.parse_args()
try:
    serial_library = tech2_dev.load_overlay(args)
except (OSError, ValueError) as error:
    parser.error(str(error))
physical_tech2 = serial_library is not None
serial_dev = physical_tech2 and not args.release
slim = slim_package.enabled(args.version_name)
if slim and not serial_dev:
    parser.error('Slim packaging requires the private ARM64 development overlay')
modern_identity=bool(re.match(r'^\d+\.\d+\.\d+(?:-|$)',args.version_name)) and tuple(map(int,args.version_name.split('-')[0].split('.'))) >= (0,3,0)
repo = Path(__file__).resolve().parents[2]
source_commit = subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip()
native_inputs = None
native_provenance = None
if args.native_input_manifest:
    if args.profile != 'arm64':parser.error('Explicit native input manifests currently support ARM64 only')
    native_inputs, native_provenance = load_inputs(args.native_input_manifest,args.version_name,source_commit)
    if physical_tech2:
        native_provenance = tech2_dev.provenance(native_provenance, args.tech2_dev_sha256)
        if slim:
            native_provenance = slim_package.shared_provenance(native_provenance, native_inputs)
release_identity = preview_metadata(not args.release or args.private_preview, args.release_date, args.version_name, args.release_channel)
if physical_tech2:
    release_identity['physical_tech2'] = True
if slim:
    release_identity['mx_worker'] = slim_package.MX_WORKER
if args.profile == 'arm64' and (native_provenance is None or native_provenance['components']['lib/arm64-v8a/libtech2_recovered.so']['kind']=='built'):
    identity = json.loads((Path(__file__).resolve().parents[2] / 'core-recovered/emulator/ui/recovered-core-identity.json').read_text())
    if identity['version'] != args.version_name:
        parser.error('Recovered-core packaged version must match the Android application version; rebuild it from the matching source.')
    cargo = (Path(__file__).resolve().parents[2] / 'core-recovered/emulator/Cargo.toml').read_text().split('[package]',1)[1].split('\n[',1)[0]
    cargo_version = re.search(r'^version\s*=\s*"([^"]+)"', cargo, re.M)
    if not cargo_version or cargo_version[1] != identity['version']:
        parser.error('Recovered-core Cargo version must match packaged identity; update Cargo.toml and Cargo.lock before building.')

profile = PROFILES[args.profile]
experimental = profile.abi == 'armeabi-v7a'
demand_test = args.profile == 'headunit-arm32-test'
if demand_test and args.release: parser.error('The demand-start integration profile is development-only')
if args.version_code < 1 or args.version_code > 2100000000:
    parser.error('version-code must be between 1 and 2100000000')
if args.release and (args.version_name == '0.1-dev' or args.version_code == 1):
    parser.error('Release builds require explicit version-name and version-code')
if args.release:
    pattern = r'(\d{1,2})\.(\d{1,2})\.(\d{1,2})(?:-(beta|dev\.[a-z0-9]+)\.([1-9][0-9]?))?' if modern_identity else r'(\d{1,2})\.(\d{1,2})\.(\d{1,2})(?:-(?:preview|headunit)\.([1-9][0-9]?))?'
    version = re.fullmatch(pattern, args.version_name)
    if not version:
        parser.error('Head-unit release requires MAJOR.MINOR.PATCH-headunit.N' if experimental else 'Release version must be MAJOR.MINOR.PATCH or MAJOR.MINOR.PATCH-preview.N')
    major, minor, patch = map(int, version.groups()[:3])
    if modern_identity:
        if version[4] and version[4].startswith('dev.') and not args.private_preview:parser.error('Targeted dev builds require --private-preview; never use as a general release')
        suffix=999 if not version[4] else (500 if version[4]=='beta' else 0)+int(version[5])
    else:suffix=int(version[4]) if version[4] else 999
    expected = major * 10000000 + minor * 100000 + patch * 1000 + suffix
    if args.version_code != expected:
        parser.error(f'version-code must be {expected} for {args.version_name}; keep update ordering consistent')

repo = Path(__file__).resolve().parents[2]
sdk = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'Library/Android/sdk')))
jdk = Path(os.environ.get('JAVA_HOME', '/Applications/Android Studio.app/Contents/jbr/Contents/Home'))
bt = sdk / 'build-tools/36.0.0'
android_jar = sdk / 'platforms/android-36/android.jar'
source = repo / 'android/tech2-app'
support_manifest = source / 'support-files.json'
support = json.loads(support_manifest.read_text())
bundle_support = os.environ.get('OPENSAAB_BUNDLE_SUPPORT', '0' if serial_dev else '1') == '1'
support_root = Path(os.environ.get('OPENSAAB_SUPPORT_ROOT', str(repo)))
for name, spec in (support.items() if bundle_support else []):
    data = (support_root / spec['source']).read_bytes()
    if len(data) != spec['bytes'] or hashlib.sha256(data).hexdigest() != spec['sha256']:
        raise SystemExit(f'Bundled support file does not match the approved build profile: {name}')
build = repo / ('target/android-tech2-release' if args.release else 'target/android-tech2-app')
if experimental:
    build = repo / ('target/android-headunit-arm32-release' if args.release else 'target/android-headunit-arm32')
if demand_test: build = repo / 'target/android-headunit32-interactive-test'
if args.output_dir:build=args.output_dir.resolve()
classes = build / 'classes'
shutil.rmtree(classes, ignore_errors=True)
classes.mkdir(parents=True, exist_ok=True)
native_root = repo / 'target' / profile.rust_target / 'release'
emulator = native_root / 'tech2-emu'
probe = native_root / 'nano-usb-probe'
chipsoft = native_root / 'chipsoft-usb-probe'
if native_inputs:
    emulator=native_inputs['lib/arm64-v8a/libtech2_emu.so']
    probe=native_inputs['lib/arm64-v8a/libnano_probe.so']
    chipsoft=native_inputs['lib/arm64-v8a/libchipsoft_probe.so']
if not emulator.is_file() or not probe.is_file() or not chipsoft.is_file():
    raise SystemExit('Build the Android Rust emulator with build-headless.sh first.')
for executable in (emulator, probe, chipsoft):
    with executable.open('rb') as stream:
        validate_elf(stream.read(20), profile)
ndk = Path(os.environ.get('ANDROID_NDK_HOME', str(sdk / 'ndk/android-ndk-r29')))
env = dict(os.environ, JAVA_HOME=str(jdk), ANDROID_NDK_HOME=str(ndk), PATH=str(jdk / 'bin') + os.pathsep + str(Path.home() / '.cargo/bin') + os.pathsep + os.environ['PATH'])

def run(*args):
    subprocess.run([str(x) for x in args], check=True, env=env)

mdi_module = Path(os.environ['OPENSAAB_MDI_MODULE']) if os.environ.get('OPENSAAB_MDI_MODULE') else None
mdi_bridge = Path(os.environ['OPENSAAB_MDI_BRIDGE']) if os.environ.get('OPENSAAB_MDI_BRIDGE') else None
if (mdi_module is None)!=(mdi_bridge is None): raise SystemExit('MDI requires both packaged module and firmware bridge')
if mdi_module is not None:
    if profile.abi != 'arm64-v8a': raise SystemExit('MDI module qualification currently covers ARM64 only')
    for binary in (mdi_module,mdi_bridge):validate_elf(binary.read_bytes()[:20],profile)
connection_core = None
recovered_core = None
mx_core = None
if native_inputs:
    connection_core=native_inputs['lib/arm64-v8a/libopensaab_connection.so']
    recovered_core=native_inputs['lib/arm64-v8a/libtech2_recovered.so']
    mx_core=native_inputs['lib/arm64-v8a/libtech2_mx.so']
    mdi_module=native_inputs['lib/arm64-v8a/libopensaab_mdi_android.so']
    mdi_bridge=native_inputs['lib/arm64-v8a/libtech2_mdi.so']
elif profile.abi == 'arm64-v8a':
    # Private picker-only build reuses the exact preview.56 native payloads.
    if os.environ.get('OPENSAAB_PINNED_NATIVE') != 'preview56':
        run('sh', repo / 'scripts/android/build-vlinker-workflow.sh')
        run('sh', repo / 'scripts/android/build-recovered-core.sh')
    connection_core = Path(os.environ.get('OPENSAAB_VLINKER_CONNECTION_CORE') or os.environ.get('OPENSAAB_SIMULATOR_CONNECTION_CORE') or repo / 'target/vlinker-workflow/aarch64-linux-android/release/opensaab-connection')
    validate_elf(connection_core.read_bytes()[:20], profile)
    if os.environ.get('OPENSAAB_PINNED_NATIVE') != 'preview56':
        recovered_core = Path(os.environ.get('OPENSAAB_RECOVERED_CORE') or repo / 'core-recovered/emulator/target/aarch64-linux-android/release/tech2-emu')
        validate_elf(recovered_core.read_bytes()[:20], profile)
        if not os.environ.get('OPENSAAB_MX_CORE'):run('sh', repo / 'scripts/android/build-mx-core.sh')
        mx_core = Path(os.environ.get("OPENSAAB_MX_CORE") or repo / "target/mx-native/aarch64-linux-android/release/tech2-emu")
        validate_elf(mx_core.read_bytes()[:20], profile)
native_baseline = repo / 'android/tech2-app/native-payload-baseline.json' if profile.abi=='arm64-v8a' else None
if native_baseline and native_baseline.is_file():
    payloads={f'lib/{profile.abi}/libtech2_emu.so':emulator,f'lib/{profile.abi}/libnano_probe.so':probe,f'lib/{profile.abi}/libchipsoft_probe.so':chipsoft}
    for name,path in [('libopensaab_connection.so',connection_core),('libtech2_recovered.so',recovered_core),('libtech2_mx.so',mx_core),('libopensaab_mdi_android.so',mdi_module),('libtech2_mdi.so',mdi_bridge)]:
        if path is not None:payloads[f'lib/{profile.abi}/{name}']=path
    verify_files(json.loads(native_baseline.read_text()),payloads)
else:native_baseline=None
deps = ReportDependencies(repo, build, env, cached_manifest=args.report_dependencies_manifest, offline=serial_dev)
unsigned = build / 'unsigned.apk'
ns = 'http://schemas.android.com/apk/res/android'
ET.register_namespace('android', ns)
manifest = ET.parse(source / 'AndroidManifest.xml')
if experimental:
    manifest.getroot().set('package', profile.package)
    app = manifest.getroot().find('application')
    app.set('{'+ns+'}label', profile.label)
    ET.SubElement(app, 'meta-data', {'{'+ns+'}name': 'com.opensaab.build_profile',
                                    '{'+ns+'}value': args.profile})
    for activity in app.findall('activity'):
        # Follow the installed display on fixed-landscape head units. ARM64 stays unchanged.
        activity.attrib.pop('{'+ns+'}screenOrientation', None)
        if activity.get('{'+ns+'}name') == '.MainActivity':
            activity.set('{'+ns+'}name', 'com.opensaab.tech2.MainActivity')
    for provider in app.findall('provider'):
        key = '{'+ns+'}authorities'
        provider.set(key, provider.get(key).replace('com.opensaab.tech2.', profile.package+'.'))
display_arch=('Android (64-bit)' if profile.abi=='arm64-v8a' else 'Android (32-bit Legacy)') if modern_identity else ('ARM64' if profile.abi=='arm64-v8a' else 'ARM32')
manifest.getroot().find('application').set('{'+ns+'}label', 'OpenSAAB '+args.version_name+' '+display_arch)
manifest.getroot().set('{'+ns+'}versionName', args.version_name)
manifest.getroot().set('{'+ns+'}versionCode', str(args.version_code))
manifest.getroot().find('application').set('{'+ns+'}debuggable', 'false' if args.release else 'true')
if serial_dev:
    tech2_dev.isolate_manifest(manifest.getroot())
if slim:
    slim_package.check_manifest(manifest.getroot())
staged_manifest = build / 'AndroidManifest.xml'
manifest.write(staged_manifest, encoding='utf-8', xml_declaration=True)
deps.package(bt, android_jar, staged_manifest, source / "res", unsigned)
deps.compile(jdk, android_jar, classes, tech2_dev.sources(repo, physical_tech2))
deps.dex(bt, android_jar, classes)
# Append only. aapt2's compiled Android resources retain their original storage.
zip_options = dict(compression=zipfile.ZIP_DEFLATED, compresslevel=9) if slim else {}
with zipfile.ZipFile(unsigned, 'a', **zip_options) as z:
    deps.add_runtime_resources(z)
    if args.release:
        if subprocess.check_output(['git','status','--porcelain'],cwd=repo,text=True).strip():
            raise SystemExit('Official release builds require a clean source checkout')
    commit = subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True).strip()
    dirty = bool(subprocess.check_output(['git','status','--porcelain'],cwd=repo,text=True).strip())
    lifecycle_contract=source/'session-lifecycle-contract.json'
    z.writestr('assets/build.json', json.dumps({'source_repository':'https://github.com/djfremen/OpenSAAB-T2','source_commit':commit,'source_dirty':dirty,'version_name':args.version_name,'architecture':profile.abi,'version_code':args.version_code,'source_license':'MPL-2.0 AND LGPL-3.0-only','private_preview':not args.release or args.private_preview,'session_lifecycle_contract_sha256':hashlib.sha256(lifecycle_contract.read_bytes()).hexdigest(),**release_identity},sort_keys=True))
    z.write(lifecycle_contract,'assets/session-lifecycle-contract.json',compress_type=zipfile.ZIP_DEFLATED)
    if native_provenance:z.writestr('assets/native-components.json',json.dumps(native_provenance,sort_keys=True),compress_type=zipfile.ZIP_DEFLATED)
    for dex in sorted(build.glob('classes*.dex')):z.write(dex, dex.name)
    for name in ('LICENSE', 'LICENSING.md', 'THIRD_PARTY_NOTICES.md', 'licenses/ANDROID_CARGO_NOTICES.txt', 'licenses/ANDROID_BLUETOOTH_CARGO_NOTICES.txt', 'licenses/ANDROIDX_APACHE_2_0.txt', 'licenses/OPENVCX_LGPL_3_0.txt', 'licenses/OPENVCX_GPL_3_0.txt', 'licenses/OPENVCX_SOURCE_ORIGIN.txt'):
        z.write(repo / name, 'assets/legal/' + Path(name).name, compress_type=zipfile.ZIP_DEFLATED)
    z.write(source / 'interface-contract.json', 'assets/interface-contract.json', compress_type=zipfile.ZIP_DEFLATED)
    if native_baseline:z.write(native_baseline,'assets/native-payload-baseline.json',compress_type=zipfile.ZIP_DEFLATED)
    z.write(support_manifest, 'assets/system/manifest.json', compress_type=zipfile.ZIP_DEFLATED)
    for name, spec in (support.items() if bundle_support else []):
        z.write(support_root / spec['source'], 'assets/system/' + name, compress_type=zipfile.ZIP_DEFLATED)
    # Package the standalone Rust ELF as an extracted native executable; all
    # executable code is shipped in the APK, never downloaded into app data.
    z.write(emulator, f'lib/{profile.abi}/libtech2_emu.so')
    z.write(probe, f'lib/{profile.abi}/libnano_probe.so')
    z.write(chipsoft, f'lib/{profile.abi}/libchipsoft_probe.so')
    if physical_tech2:
        z.writestr(tech2_dev.LIBRARY, serial_library)
    if connection_core is not None:z.write(connection_core, 'lib/arm64-v8a/libopensaab_connection.so')
    if recovered_core is not None:z.write(recovered_core, 'lib/arm64-v8a/libtech2_recovered.so')
    if mx_core is not None and not slim:z.write(mx_core, 'lib/arm64-v8a/libtech2_mx.so')
    if mdi_module is not None:
        z.write(mdi_module,'lib/arm64-v8a/libopensaab_mdi_android.so')
        z.write(mdi_bridge,'lib/arm64-v8a/libtech2_mdi.so')
        z.write(repo/'android/adapters/mdi/MDI_NOTICES.txt','assets/legal/MDI_NOTICES.txt')
aligned = build / 'aligned.apk'
run(bt / 'zipalign', '-f', '4', unsigned, aligned)
apk = build / ('OpenSAAB-T2-'+args.version_name+'-'+profile.abi+'.apk')
if experimental:
    apk = build / ('OpenSAAB-T2-'+args.version_name+'-'+profile.abi+'.apk')
if demand_test: apk = build / ('OpenSAAB-'+args.version_name+'-'+profile.abi+'-interactive-test.apk')
if modern_identity:apk=build/('OpenSAAB-'+args.version_name+'-android-'+('arm64' if profile.abi=='arm64-v8a' else 'arm32')+'.apk')
if args.release:
    keystore = os.environ.get('OPENSAAB_RELEASE_KEYSTORE')
    password_file = os.environ.get('OPENSAAB_RELEASE_PASSWORD_FILE')
    if not keystore or not password_file or not Path(keystore).is_file() or not Path(password_file).is_file():
        raise SystemExit('Set OPENSAAB_RELEASE_KEYSTORE and OPENSAAB_RELEASE_PASSWORD_FILE; release signing never falls back to the debug key.')
    run(bt / 'apksigner', 'sign', '--ks', keystore, '--ks-key-alias', 'opensaab-release',
        '--ks-pass', 'file:'+password_file, '--out', apk, aligned)
else:
    if args.private_release_signing:
        run(bt / 'apksigner', 'sign', '--ks', Path.home() / '.local/share/opensaab/release-signing/opensaab-release.p12',
            '--ks-key-alias', 'opensaab-release', '--ks-pass', 'file:'+str(Path.home() / '.local/share/opensaab/release-signing/password.txt'), '--out', apk, aligned)
    else:
        run(bt / 'apksigner', 'sign', '--ks', Path.home() / '.android/debug.keystore',
            '--ks-pass', 'pass:android', '--key-pass', 'pass:android', '--out', apk, aligned)
run(bt / 'apksigner', 'verify', apk)
run('python3', repo / 'scripts/android/check-apk-firmware.py', apk, '--profile', args.profile,
    *(['--tech2-dev-sha256', args.tech2_dev_sha256] if physical_tech2 else []),
    *(['--native-input-manifest',args.native_input_manifest] if native_inputs else []),
    *(['--native-baseline',native_baseline] if native_baseline else []),
    *(['--allow-bundled-support'] if bundle_support else []),
    *(['--connection-core-sha256', hashlib.sha256(connection_core.read_bytes()).hexdigest()] if connection_core else []),
    *(['--mx-core-sha256', hashlib.sha256(mx_core.read_bytes()).hexdigest()] if mx_core else []),
    *(['--recovered-core-sha256', hashlib.sha256(recovered_core.read_bytes()).hexdigest()] if recovered_core else []),
    *(['--mdi-module-sha256', hashlib.sha256(mdi_module.read_bytes()).hexdigest(), '--mdi-bridge-sha256', hashlib.sha256(mdi_bridge.read_bytes()).hexdigest()] if mdi_module else []))
print(apk)
