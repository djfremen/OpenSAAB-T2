# SPDX-License-Identifier: MPL-2.0
"""One shared worker for two explicitly pinned roles in the private slim preview."""
import os
from pathlib import Path
import re
import subprocess
import zipfile


EMU = 'lib/arm64-v8a/libtech2_emu.so'
MX = 'lib/arm64-v8a/libtech2_mx.so'
MX_WORKER = Path(EMU).name
ANDROID = '{http://schemas.android.com/apk/res/android}'


def enabled(version):
    return re.fullmatch(r'0\.3\.0-dev\.(slim|writeback|ch340)\.[1-9][0-9]?', version) is not None


def shared_provenance(provenance, files):
    """Retain both roles, their hashes and independent origin records in the manifest."""
    if ('aliases' in provenance or not enabled(provenance['application_version'])
            or provenance['architecture'] != 'arm64-v8a'):
        raise ValueError('Unexpected input for the shared MX+ worker')
    items = provenance['components']
    # load_inputs has checked both ARM64 ELF files against their own source pins.
    if (items[MX]['sha256'] != items[EMU]['sha256']
            or files[MX].read_bytes() != files[EMU].read_bytes()):
        raise ValueError('MX+ and USB workers must have identical bytes and pins')
    return {**provenance, 'aliases': {MX: EMU}}


def check_manifest(root):
    app = root.find('application')
    if app is None or app.get(ANDROID + 'extractNativeLibs') != 'true':
        raise ValueError('Compressed native workers require extractNativeLibs=true')
    if app.get(ANDROID + 'useEmbeddedDex', 'false') != 'false':
        raise ValueError('Cannot compress embedded DEX')


def check_compiled_manifest(path):
    sdk = Path(os.environ.get('ANDROID_HOME', Path.home() / 'Library/Android/sdk'))
    xml = subprocess.check_output([sdk / 'build-tools/36.0.0/aapt', 'dump', 'xmltree',
                                   path, 'AndroidManifest.xml'], text=True)
    # Only accept literal application attributes. A flag on a nested component
    # is not evidence of the package's extraction or embedded-DEX policy.
    application = re.search(r'^\s*E: application \(line=\d+\)\n((?:[ \t]+A: .*\n)+)', xml, re.M)
    attrs = application[1] if application else ''
    if not re.search(r'A: android:extractNativeLibs\(0x[0-9a-f]+\)=\(type 0x12\)0xffffffff$', attrs, re.M):
        raise ValueError('Compiled manifest must enable native extraction')
    if 'A: android:useEmbeddedDex' in attrs and not re.search(
            r'A: android:useEmbeddedDex\(0x[0-9a-f]+\)=\(type 0x12\)0x0$', attrs, re.M):
        raise ValueError('Compiled manifest cannot require embedded DEX')


def logical_digests(apk, actual, mx_pin):
    """Expand the one permitted alias after checking the physical inventory."""
    if MX in actual or not mx_pin or actual.get(EMU) != mx_pin:
        raise ValueError('Expected one shared executable matching the MX+ pin')
    if 'classes.dex' not in apk.namelist():
        raise ValueError('Missing primary DEX')
    for info in apk.infolist():
        if info.filename in actual or re.fullmatch(r'classes\d*\.dex', info.filename):
            if info.compress_type != zipfile.ZIP_DEFLATED:
                raise ValueError('Slim native and DEX entries must be deflated')
        elif info.filename == 'resources.arsc' and info.compress_type != zipfile.ZIP_STORED:
            raise ValueError('Resource table must stay uncompressed')
    return {**actual, MX: actual[EMU]}
