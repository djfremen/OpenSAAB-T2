#!/usr/bin/env python3
"""Reject bundled OEM firmware by default; explicit legacy development profile only."""
import argparse
import json
import hashlib
import zipfile
import re
import os
from datetime import date
from pathlib import PurePosixPath, Path
from build_profiles import PROFILES, validate_elf
from native_payload_baseline import verify_baseline
from native_payload_inputs import load_inputs, validate_manifest
import slim_package
import tech2_dev

KOTLIN_RESOURCES = json.loads((Path(__file__).resolve().parents[2] / 'android/shared/kotlin-runtime-resources.json').read_text())
SUPPORT = json.loads((Path(__file__).resolve().parents[2] / 'android/tech2-app/support-files.json').read_text())
def check(path, allow_bundled_support=False, profile_name='arm64', connection_core_sha256=None, mdi_module_sha256=None, mdi_bridge_sha256=None, recovered_core_sha256=None, native_baseline=None, mx_core_sha256=None, native_input_manifest=None, tech2_dev_sha256=None):
    profile = PROFILES[profile_name]
    serial_dev = tech2_dev_sha256 is not None
    if serial_dev and (profile_name != 'arm64' or not native_input_manifest):
        raise ValueError('Physical Tech 2 requires the pinned ARM64 native input manifest')
    native = {f'lib/{profile.abi}/{name}' for name in ('libtech2_emu.so', 'libnano_probe.so', 'libchipsoft_probe.so')}
    connection_core = 'lib/arm64-v8a/libopensaab_connection.so'
    recovered_core = 'lib/arm64-v8a/libtech2_recovered.so'
    mx_core = 'lib/arm64-v8a/libtech2_mx.so'
    if mx_core_sha256 is not None and (profile_name != 'arm64' or not re.fullmatch('[0-9a-f]{64}',mx_core_sha256)):
        raise ValueError('MX+ core requires exact ARM64 SHA-256 pin')
    if connection_core_sha256 is not None and (profile_name != 'arm64' or not re.fullmatch('[0-9a-f]{64}', connection_core_sha256)):
        raise ValueError('vLinker connection core requires an exact ARM64 SHA-256 pin')
    mdi_pins = {}
    if (mdi_module_sha256 is None)!=(mdi_bridge_sha256 is None):raise ValueError('MDI module and bridge pins must be paired')
    if mdi_module_sha256 is not None:
        if profile_name!='arm64' or any(not re.fullmatch('[0-9a-f]{64}',p) for p in (mdi_module_sha256,mdi_bridge_sha256)):raise ValueError('MDI ARM64 pins required')
        mdi_pins={'lib/arm64-v8a/libopensaab_mdi_android.so':mdi_module_sha256,'lib/arm64-v8a/libtech2_mdi.so':mdi_bridge_sha256}
    if profile_name == 'arm64' and os.environ.get('OPENSAAB_PINNED_NATIVE') != 'preview56':
        if recovered_core_sha256 is None or not re.fullmatch('[0-9a-f]{64}', recovered_core_sha256):
            raise ValueError('Recovered core requires exact ARM64 pin')
    elif recovered_core_sha256 is not None:
        raise ValueError('Recovered core requires exact ARM64 pin')
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        if len(names) != len(set(names)):
            raise ValueError('Duplicate APK payload name')
        tech2_dev.verify_overlay(apk, tech2_dev_sha256)
        provenance_asset='assets/native-components.json'
        baseline_asset='assets/native-payload-baseline.json'
        slim = False
        if provenance_asset in names or baseline_asset in names:
            actual = {n: hashlib.sha256(apk.read(n)).hexdigest() for n in names
                      if n.startswith('lib/') and not n.endswith('/')}
        if native_input_manifest is not None and provenance_asset not in names:raise ValueError('Missing complete native input provenance')
        if provenance_asset in names:
            data=apk.read(provenance_asset)
            if len(data)>32768:raise ValueError('Oversized native provenance')
            build=json.loads(apk.read('assets/build.json'))
            provenance=json.loads(data)
            slim = slim_package.enabled(build['version_name'])
            if slim:
                if not serial_dev or baseline_asset not in names:
                    raise ValueError('Slim packaging requires the pinned private overlay and baseline')
                slim_package.check_compiled_manifest(path)
            elif 'aliases' in provenance:
                raise ValueError('Unexpected worker alias outside slim packaging')
            if serial_dev:
                tech2_dev.verify_package(path, build, profile_name)
            else:
                validate_manifest(provenance,build['version_name'],build['source_commit'])
            if native_input_manifest is not None:
                files,expected=load_inputs(native_input_manifest,build['version_name'],build['source_commit'])
                if serial_dev:
                    expected = tech2_dev.provenance(expected, tech2_dev_sha256)
                if slim:
                    expected = slim_package.shared_provenance(expected, files)
                if provenance!=expected:raise ValueError('Packaged native provenance differs from checked build inputs')
            if slim:
                actual = slim_package.logical_digests(apk, actual, mx_core_sha256)
            if set(actual)!=set(provenance['components']) or any(actual[n]!=item['sha256'] for n,item in provenance['components'].items()):
                raise ValueError('Packaged native components differ from complete provenance')
        if native_baseline is not None and baseline_asset not in names:raise ValueError('Missing approved native payload baseline')
        if baseline_asset in names:
            data=apk.read(baseline_asset)
            if len(data)>4096 or (native_baseline is not None and data!=Path(native_baseline).read_bytes()):raise ValueError('Packaged native baseline differs from matching source')
            # The preserved baseline covers the eight original components. The
            # dev-only ninth one has its own mandatory exact pin and provenance.
            verify_baseline(json.loads(data), {n: digest for n, digest in actual.items()
                if not (serial_dev and n == tech2_dev.LIBRARY)})
        support_names = {'assets/system/' + name for name in SUPPORT}
        required = {'assets/system/manifest.json'} | (support_names if allow_bundled_support else set())
        legal = {'assets/legal/' + Path(n).name: n for n in ('LICENSE','LICENSING.md','THIRD_PARTY_NOTICES.md','licenses/ANDROID_CARGO_NOTICES.txt', 'licenses/ANDROID_BLUETOOTH_CARGO_NOTICES.txt', 'licenses/ANDROIDX_APACHE_2_0.txt', 'licenses/OPENVCX_LGPL_3_0.txt', 'licenses/OPENVCX_GPL_3_0.txt', 'licenses/OPENVCX_SOURCE_ORIGIN.txt')}
        required_legal = set(legal)
        if not required_legal.issubset(names):
            raise ValueError('Missing required license or source-origin notice')
        if not allow_bundled_support and support_names.intersection(names):
            raise ValueError('OEM support firmware is bundled in the firmware-free build')
        if not required.issubset(names):
            raise ValueError('Missing bundled support files or manifest')
        if json.loads(apk.read('assets/system/manifest.json')) != SUPPORT:
            raise ValueError('Bundled support manifest does not match the build profile')
        if not set(KOTLIN_RESOURCES).issubset(names):raise ValueError('Missing pinned Kotlin runtime resources')
        for info in apk.infolist():
            name=info.filename
            if info.is_dir():
                continue
            if name in (baseline_asset,provenance_asset):continue
            if serial_dev and name == tech2_dev.LIBRARY:continue
            if name in required:
                if name.endswith('/manifest.json'):
                    continue
                spec = SUPPORT[PurePosixPath(name).name]
                if info.file_size != spec['bytes'] or hashlib.sha256(apk.read(name)).hexdigest() != spec['sha256']:
                    raise ValueError(f'Incorrect bundled support file: {name}')
                continue
            if name in KOTLIN_RESOURCES:
                if hashlib.sha256(apk.read(name)).hexdigest()!=KOTLIN_RESOURCES[name]:raise ValueError('Pinned Kotlin resource changed: '+name)
                continue
            if name in legal:
                expected = Path(__file__).resolve().parents[2] / legal[name]
                if apk.read(name) != expected.read_bytes():
                    raise ValueError('License notice does not match source: ' + name)
                continue
            # AGP release builds merge small ART profiles from AndroidX dependencies.
            profile_headers = {'assets/dexopt/baseline.prof': b'pro\x00010\x00', 'assets/dexopt/baseline.profm': b'prm\x00002\x00'}
            if name in profile_headers:
                data = apk.read(name)
                if not 8 < len(data) <= 65536 or not data.startswith(profile_headers[name]):
                    raise ValueError('Invalid ART baseline profile: ' + name)
                continue
            if name == 'assets/build.json':
                if info.file_size > 4096:
                    raise ValueError('Oversized build metadata')
                receipt = json.loads(apk.read(name))
                if slim != slim_package.enabled(receipt.get('version_name', '')):
                    raise ValueError('Slim package is missing its native provenance')
                if slim and receipt.pop('mx_worker', None) != slim_package.MX_WORKER:
                    raise ValueError('Missing or incorrect shared MX+ worker selection')
                if serial_dev and tech2_dev.is_release_companion(receipt.get('version_name', '')):
                    if receipt.pop('physical_tech2', None) is not True:
                        raise ValueError('Missing Physical Tech 2 capability flag')
                elif serial_dev and 'physical_tech2' in receipt:
                    if receipt.pop('physical_tech2') is not True:
                        raise ValueError('Invalid Physical Tech 2 capability flag')
                if not {'source_repository','source_commit','version_name','version_code','source_license'}.issubset(receipt) or set(receipt)-{'source_repository','source_commit','version_name','version_code','source_license','architecture','source_dirty','private_preview','release_date','release_channel','security_access_mode','session_lifecycle_contract_sha256'} or ('architecture' in receipt and receipt['architecture'] != profile.abi) or receipt['source_repository'] != 'https://github.com/djfremen/OpenSAAB-T2' or not re.fullmatch('[0-9a-f]{40}',receipt['source_commit']) or receipt['source_license'] != 'MPL-2.0 AND LGPL-3.0-only':
                    raise ValueError('Unexpected source metadata')
                if any(key in receipt and type(receipt[key]) is not bool for key in ('source_dirty','private_preview')) or (receipt.get('source_dirty') is True and receipt.get('private_preview') is not True):
                    raise ValueError('Invalid preview source metadata')
                if 'release_date' in receipt:
                    if not re.fullmatch(r'\d{4}-\d{2}-\d{2}',receipt['release_date']) or receipt.get('release_channel') not in ('developer_preview','qualified'):raise ValueError('Invalid release identity')
                    date.fromisoformat(receipt['release_date'])
                if receipt.get('security_access_mode') != 'no_operator_password':
                    raise ValueError('New builds must declare the common no-operator-password policy')
                expected_contract=Path(__file__).resolve().parents[2]/'android/tech2-app/session-lifecycle-contract.json'
                if expected_contract.is_file():
                    if ('assets/session-lifecycle-contract.json' not in names or
                            receipt.get('session_lifecycle_contract_sha256')!=hashlib.sha256(apk.read('assets/session-lifecycle-contract.json')).hexdigest()):
                        raise ValueError('Missing or mismatched packaged session lifecycle contract hash')
                continue
            if name == 'assets/session-lifecycle-contract.json':
                expected=Path(__file__).resolve().parents[2]/'android/tech2-app/session-lifecycle-contract.json'
                if info.file_size>128*1024 or apk.read(name)!=expected.read_bytes():
                    raise ValueError('Packaged session lifecycle contract differs from matching source')
                continue
            if name == 'assets/interface-contract.json':
                expected = Path(__file__).resolve().parents[2] / 'android/tech2-app/interface-contract.json'
                # The current common contract is 137 KiB; keep a bounded 192 KiB limit
                # while requiring byte-for-byte equality with matching source.
                if info.file_size > 192*1024 or apk.read(name) != expected.read_bytes():
                    raise ValueError('Packaged interface contract differs from matching source')
                continue
            if name in mdi_pins:
                data=apk.read(name);validate_elf(data[:20],profile)
                if hashlib.sha256(data).hexdigest()!=mdi_pins[name]:raise ValueError('MDI payload pin mismatch')
                continue
            if name=='assets/legal/MDI_NOTICES.txt' and mdi_pins:
                if apk.read(name)!=(Path(__file__).resolve().parents[2]/'android/adapters/mdi/MDI_NOTICES.txt').read_bytes():raise ValueError('MDI notice mismatch')
                continue
            if name in native:
                with apk.open(info) as source:
                    validate_elf(source.read(20), profile)
                continue
            if name == connection_core and connection_core_sha256 is not None:
                data = apk.read(name)
                validate_elf(data[:20], profile)
                if hashlib.sha256(data).hexdigest() != connection_core_sha256:
                    raise ValueError('vLinker connection executable differs from the locally built source pin')
                continue
            if name == mx_core and mx_core_sha256 is not None:
                data = apk.read(name)
                validate_elf(data[:20],profile)
                if hashlib.sha256(data).hexdigest() != mx_core_sha256:
                    raise ValueError('MX+ core executable differs from source pin')
                continue
            if name == recovered_core and recovered_core_sha256 is not None:
                data = apk.read(name)
                validate_elf(data[:20], profile)
                if hashlib.sha256(data).hexdigest() != recovered_core_sha256:
                    raise ValueError('Recovered core executable differs from the locally built source pin')
                continue
            # Apart from the pinned support files, allow only the compiled manifest,
            # DEX, resource table, small UI resources and Android signing metadata.
            allowed = name in {'AndroidManifest.xml', 'resources.arsc'} or re.fullmatch(r'classes(?:[2-9]|[1-9][0-9]+)?\.dex', name) is not None or name.startswith('META-INF/') or (
                name.startswith('res/') and PurePosixPath(name).suffix.lower() in {'.xml','.png','.webp','.jpg','.jpeg'} and info.file_size <= 1024*1024)
            if not allowed:
                raise ValueError(f'Unexpected APK payload (Saab program images must be downloaded/imported): {name}')
        if mdi_pins and not (set(mdi_pins)|{'assets/legal/MDI_NOTICES.txt'}).issubset(names):raise ValueError('MDI packaged module incomplete')
        if not native.issubset(apk.namelist()):
            raise ValueError('Missing emulator or USB executable')
        if connection_core_sha256 is not None and connection_core not in names:
            raise ValueError('Missing pinned vLinker connection executable')
        if mx_core_sha256 is not None and mx_core not in names and not slim:
            raise ValueError('Missing pinned MX+ core executable')
        if recovered_core_sha256 is not None and recovered_core not in names:
            raise ValueError('Missing pinned recovered core executable')
    print('PASS: ' + ('explicit development profile includes three pinned support files; no Saab card' if allow_bundled_support else 'APK contains our emulator/adapter executables and metadata; no OEM firmware or card archive'))
if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('apk');parser.add_argument('--allow-bundled-support',action='store_true');parser.add_argument('--profile',choices=PROFILES,default='arm64');parser.add_argument('--connection-core-sha256');parser.add_argument('--mdi-module-sha256');parser.add_argument('--mdi-bridge-sha256')
    parser.add_argument('--mx-core-sha256');parser.add_argument('--recovered-core-sha256');parser.add_argument('--native-baseline');parser.add_argument('--native-input-manifest')
    parser.add_argument('--tech2-dev-sha256')
    args=parser.parse_args()
    check(args.apk,args.allow_bundled_support,args.profile,args.connection_core_sha256,args.mdi_module_sha256,args.mdi_bridge_sha256, args.recovered_core_sha256,args.native_baseline,args.mx_core_sha256,args.native_input_manifest,args.tech2_dev_sha256)
