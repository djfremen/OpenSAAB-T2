# SPDX-License-Identifier: MPL-2.0
"""Explicit, isolated ARM64 debug overlay for the Physical Tech 2 reader."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

from build_profiles import PROFILES, validate_elf

PACKAGE = 'com.opensaab.tech2.serialdev'
MAIN = 'com.opensaab.tech2.MainActivity'
LIBRARY = 'lib/arm64-v8a/libopensaab_tech2_serial.so'
ANDROID = '{http://schemas.android.com/apk/res/android}'
DEV_CLASSES = ('Tech2Cable', 'Tech2Native', 'Tech2MacPort', 'Tech2UsbPort', 'Tech2Read', 'Tech2Write', 'Tech2WriteJournal',
               'Tech2Port', 'Tech2Recovery', 'Tech2Simulation', 'Tech2Status', 'Tech2Trace', 'Tech2Exchange',
               'Tech2Home', 'Tech2Console')
# Private test video (Tech2Video*) and VinPrivacy ship in every build since 0.3.0-dev.writeback.11.


def is_release_companion(version):
    return re.fullmatch(r'0\.[3-9]\.\d+(?:-beta\.[1-9][0-9]?)?', version) is not None


def validate_identity(profile, version, code):
    if is_release_companion(version):
        m = re.fullmatch(r'(\d{1,2})\.(\d{1,2})\.(\d{1,2})(?:-beta\.([1-9][0-9]?))?', version)
        major, minor, patch = map(int, m.groups()[:3])
        suffix = (500 + int(m[4])) if m[4] else 999
        expected = major * 10000000 + minor * 100000 + patch * 1000 + suffix
        if profile != 'arm64' or code != expected:
            raise ValueError('Physical Tech 2 release requires a matching ARM64 version and code')
        return
    match = re.fullmatch(r'0\.3\.0-dev\.(serial|slim|writeback|ch340)\.([1-9][0-9]?)', version)
    # Preserve historical ordinals. CH340 starts above the last writeback slot.
    bases = {'serial': 300000, 'slim': 300010, 'writeback': 300020, 'ch340': 300120}
    if (profile != 'arm64' or not match or code != bases[match[1]] + int(match[2])
            or (match[1] == 'serial' and code > 300010)):
        raise ValueError('Physical Tech 2 requires a matching ARM64 preview version and code')


def validate_library(data, pin):
    validate_elf(data[:20], PROFILES['arm64'])
    if len(data) < 64 or int.from_bytes(data[16:18], 'little') != 3:
        raise ValueError('Physical Tech 2 requires an ARM64 shared object')
    if not re.fullmatch('[0-9a-f]{64}', pin) or hashlib.sha256(data).hexdigest() != pin:
        raise ValueError('Physical Tech 2 library SHA-256 mismatch')


def load_overlay(args):
    path, pin = args.tech2_dev_library, args.tech2_dev_sha256
    if path is None and pin is None:
        if args.version_name.startswith(('0.3.0-dev.serial.', '0.3.0-dev.slim.', '0.3.0-dev.writeback.', '0.3.0-dev.ch340.')):
            raise ValueError('A serial development version requires the pinned Physical Tech 2 reader')
        if args.report_dependencies_manifest:
            raise ValueError('The cached report dependency override is only for Physical Tech 2 development')
        return None
    if path is None or pin is None:
        raise ValueError('--tech2-dev-library and --tech2-dev-sha256 must be paired')
    release_companion = bool(args.release and args.profile == 'arm64' and is_release_companion(args.version_name))
    if release_companion:
        validate_identity(args.profile, args.version_name, args.version_code)
    else:
        if (args.release or args.private_preview or args.private_release_signing
                or args.release_channel != 'developer_preview'):
            raise ValueError('Physical Tech 2 development is restricted to isolated debug-signed builds')
        validate_identity(args.profile, args.version_name, args.version_code)
        if not args.version_name.startswith(('0.3.0-dev.slim.', '0.3.0-dev.writeback.', '0.3.0-dev.ch340.')):
            raise ValueError('This preview requires 0.3.0-dev.slim.N, writeback.N or ch340.N')
    if not args.native_input_manifest:
        raise ValueError('Physical Tech 2 requires the pinned base --native-input-manifest')
    # Package the checked bytes, even if a parallel native build replaces this file.
    data = path.read_bytes()
    validate_library(data, pin)
    return data


def sources(repo, enabled):
    android = repo / 'android'
    shared = android / 'shared'
    package = Path('com/opensaab/usb')
    stub = shared / package / 'Tech2Companion.java'
    files = [android / 'tech2-app/com/opensaab/tech2/MainActivity.java']
    files.extend(path for path in sorted(shared.rglob('*.java')) if not enabled or path != stub)
    files.extend(sorted((android / 'adapters').rglob('*.java')))
    if enabled:
        overlay = android / 'tech2-dev' / package
        for name in ('Tech2Companion', *DEV_CLASSES):
            if not (overlay / (name + '.java')).is_file():
                raise ValueError('Missing Physical Tech 2 source: ' + name)
        files.extend(sorted(overlay.glob('*.java')))
    return files


def isolate_manifest(root):
    original = root.get('package')
    app = root.find('application')
    if original != 'com.opensaab.tech2' or app.get(ANDROID + 'debuggable') != 'true':
        raise ValueError('Unexpected base Android manifest for Physical Tech 2 development')
    root.set('package', PACKAGE)
    for activity in app.findall('activity'):
        name = activity.get(ANDROID + 'name')
        if name.startswith('.'):
            activity.set(ANDROID + 'name', original + name)
    for provider in app.findall('provider'):
        authority = provider.get(ANDROID + 'authorities')
        if not authority.startswith(original + '.'):
            raise ValueError('Cannot isolate Android provider: ' + authority)
        provider.set(ANDROID + 'authorities', PACKAGE + authority[len(original):])


def provenance(base, pin):
    """Keep the eight validated base entries intact. The ninth has its own explicit pin."""
    component = {
        'kind': 'built', 'sha256': pin,
        'source_application_version': base['application_version'],
        'source_revision': base['source_revision'],
        'capabilities': (
            'Physical Tech 2 CH340 1A86:7523 read-only USB (verified on one repinned Tech 2 cable in dev preview), FTDI and Keyspan verified-write protocol. Release-binary physical verification required.'
            if base['application_version'].startswith('0.3.0-dev.ch340.') or is_release_companion(str(base.get('application_version', '')))
            else 'Physical Tech 2 canonical VerifiedWriteSession + read-only serial protocol. Exact-candidate physical verification required.'
            if str(base.get('application_version', '')).startswith('0.3.0-dev.writeback.')
            else 'Private Physical Tech 2 read-only serial protocol. Physical verification pending.'
        ),
    }
    return {**base, 'components': {**base['components'], LIBRARY: component}}


def verify_package(path, build, profile):
    version, code = build['version_name'], build['version_code']
    validate_identity(profile, version, code)
    sdk = Path(os.environ.get('ANDROID_HOME', Path.home() / 'Library/Android/sdk'))
    badging = subprocess.check_output([sdk / 'build-tools/36.0.0/aapt', 'dump', 'badging', path], text=True)
    if is_release_companion(version) and build.get('physical_tech2') is True and build.get('private_preview') is False:
        if build.get('architecture') != 'arm64-v8a':
            raise ValueError('Physical Tech 2 release requires ARM64')
        if (not badging.startswith(f"package: name='com.opensaab.tech2' versionCode='{code}' versionName='{version}'")
                or 'application-debuggable' in badging.splitlines()
                or f"launchable-activity: name='{MAIN}'" not in badging):
            raise ValueError('Physical Tech 2 release must be non-debuggable com.opensaab.tech2 with launcher')
        return
    if (build.get('private_preview') is not True or build.get('release_channel') != 'developer_preview'
            or build.get('architecture') != 'arm64-v8a'):
        raise ValueError('Physical Tech 2 must be a private ARM64 developer preview')
    if (not badging.startswith(f"package: name='{PACKAGE}' versionCode='{code}' versionName='{version}'")
            or 'application-debuggable' not in badging.splitlines()
            or f"launchable-activity: name='{MAIN}'" not in badging):
        raise ValueError('Physical Tech 2 must have its isolated debuggable package and launcher')


def verify_overlay(apk, pin):
    """Reject a leaked serial transport even if its JNI library was omitted."""
    enabled = pin is not None
    if (LIBRARY in apk.namelist()) != enabled:
        raise ValueError('Physical Tech 2 JNI payload and explicit pin must occur together')
    if enabled:
        validate_library(apk.read(LIBRARY), pin)
    seen = set()
    for name in apk.namelist():
        if re.fullmatch(r'classes[0-9]*\.dex', name):
            data = apk.read(name)
            seen.update(cls for cls in DEV_CLASSES if f'Lcom/opensaab/usb/{cls};'.encode() in data)
    expected = set(DEV_CLASSES) if enabled else set()
    if enabled and 'assets/build.json' in apk.namelist():
        version = json.loads(apk.read('assets/build.json')).get('version_name', '')
        if re.fullmatch(r'0\.3\.0-dev\.serial\.(?:[1-9]|10)', version):
            expected.remove('Tech2Home')
        # Preserve verification of builds predating the typed cable selector.
        if re.fullmatch(r'0\.3\.0-dev\.(?:serial|slim|writeback)\.[1-9][0-9]?|0\.3\.0-beta\.1', version):
            expected.remove('Tech2Cable')
    if seen != expected:
        raise ValueError('Physical Tech 2 development transports do not match the selected profile')
