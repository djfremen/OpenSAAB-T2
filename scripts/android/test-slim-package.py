#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Offline checks for the slim package. All package fixtures are in-memory ZIPs."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import xml.etree.ElementTree as ET
import zipfile

from native_payload_inputs import NATIVE_NAMES, load_inputs
import slim_package as slim
import tech2_dev as dev


spec = importlib.util.spec_from_file_location('checker', Path(__file__).with_name('check-apk-firmware.py'))
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)
ROOT = Path(__file__).resolve().parents[2]
XML = """  E: manifest (line=2)
    E: application (line=15)
      A: android:extractNativeLibs(0x010104ea)=(type 0x12)0xffffffff
      E: activity (line=16)
"""
VERSION = '0.3.0-dev.slim.1'
OLD = '0.3.0-dev.serial.10'
ELF = b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\xb7\x00' + bytes(44)


def digest(data):
    return hashlib.sha256(data).hexdigest()


class ExtractionTests(unittest.TestCase):
    def test_staged_manifest(self):
        root = ET.parse(ROOT / 'android/tech2-app/AndroidManifest.xml').getroot()
        slim.check_manifest(root)
        app = root.find('application')
        for key in ('extractNativeLibs', 'useEmbeddedDex'):
            with self.subTest(key=key):
                app.set(slim.ANDROID + key, 'false' if key == 'extractNativeLibs' else 'true')
                with self.assertRaises(ValueError):
                    slim.check_manifest(root)
                app.set(slim.ANDROID + key, 'true' if key == 'extractNativeLibs' else 'false')
        del app.attrib[slim.ANDROID + 'extractNativeLibs']
        with self.assertRaises(ValueError):
            slim.check_manifest(root)

    @mock.patch('slim_package.subprocess.check_output')
    def test_compiled_manifest(self, aapt):
        embedded = '      A: android:useEmbeddedDex(0x0101059c)=(type 0x12)0xffffffff\n'
        aapt.return_value = XML
        slim.check_compiled_manifest('fixture')
        for bad in ('', XML.replace('0xffffffff', '0x0'),
                    XML.replace('      E: activity', embedded + '      E: activity'),
                    XML.replace('    E: application (line=15)', '    E: application (line=15)\n      E: activity')):
            with self.subTest(xml=bad), self.assertRaises(ValueError):
                aapt.return_value = bad
                slim.check_compiled_manifest('fixture')


class InventoryTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.base = {n: ELF + n.encode() for n in NATIVE_NAMES}
        self.base[slim.MX] = self.base[slim.EMU]

    def fixture(self, version=VERSION):
        self.slim = slim.enabled(version)
        self.inputs = self.root / 'inputs.json'
        self.baseline = self.root / 'baseline.json'
        components = {}
        for name, data in self.base.items():
            path = self.root / Path(name).name
            path.write_bytes(data)
            components[name] = dict(kind='retained', path=path.name, sha256=digest(data),
                source_revision='a' * 40, source_application_version='0.3.0-dev.serial.5',
                retained_from_application_version='0.3.0-dev.serial.5', retained_from_apk_sha256='b' * 64)
        self.inputs.write_text(json.dumps(dict(schema=1, source_revision='c' * 40,
            application_version=version, architecture='arm64-v8a', components=components)))
        self.baseline.write_text(json.dumps(dict(schema=1, baseline_version=OLD,
            baseline_apk_sha256='b' * 64, unchanged={n: digest(v) for n, v in self.base.items()},
            allowed_changed=[])))
        paths, base = load_inputs(self.inputs, version, 'c' * 40)
        self.provenance = dev.provenance(base, digest(ELF))
        lifecycle = (ROOT / 'android/tech2-app/session-lifecycle-contract.json').read_bytes()
        self.build = dict(version_name=version, version_code=300011 if self.slim else 300010,
            architecture='arm64-v8a', source_commit='c' * 40, source_license='MPL-2.0 AND LGPL-3.0-only',
            source_repository='https://github.com/djfremen/OpenSAAB-T2', private_preview=True,
            release_channel='developer_preview', security_access_mode='no_operator_password',
            session_lifecycle_contract_sha256=digest(lifecycle))
        classes = [c for c in dev.DEV_CLASSES if self.slim or c != 'Tech2Home']
        self.members = {**self.base, dev.LIBRARY: ELF, 'assets/session-lifecycle-contract.json': lifecycle,
            'assets/system/manifest.json': json.dumps(checker.SUPPORT),
            'assets/native-payload-baseline.json': self.baseline.read_bytes(),
            'classes.dex': b' '.join(f'Lcom/opensaab/usb/{c};'.encode() for c in classes)}
        for path in ('LICENSE', 'LICENSING.md', 'THIRD_PARTY_NOTICES.md', 'licenses/ANDROID_CARGO_NOTICES.txt',
                     'licenses/ANDROID_BLUETOOTH_CARGO_NOTICES.txt', 'licenses/ANDROIDX_APACHE_2_0.txt',
                     'licenses/OPENVCX_LGPL_3_0.txt', 'licenses/OPENVCX_GPL_3_0.txt',
                     'licenses/OPENVCX_SOURCE_ORIGIN.txt', 'android/adapters/mdi/MDI_NOTICES.txt'):
            self.members['assets/legal/' + Path(path).name] = (ROOT / path).read_bytes()
        if self.slim:
            self.provenance = slim.shared_provenance(self.provenance, paths)
            self.build['mx_worker'] = slim.MX_WORKER
            del self.members[slim.MX]
        self.pins = {k + '_sha256': digest(self.base['lib/arm64-v8a/' + v]) for k, v in {
            'connection_core': 'libopensaab_connection.so', 'mx_core': 'libtech2_mx.so',
            'recovered_core': 'libtech2_recovered.so', 'mdi_module': 'libopensaab_mdi_android.so',
            'mdi_bridge': 'libtech2_mdi.so'}.items()}

    def verify(self, stored=None, resources_compressed=False):
        stream = io.BytesIO()
        members = {**self.members, 'assets/build.json': json.dumps(self.build),
                   'assets/native-components.json': json.dumps(self.provenance)}
        with zipfile.ZipFile(stream, 'w') as z:
            for name, data in members.items():
                compress = self.slim and name != stored
                z.writestr(name, data, zipfile.ZIP_DEFLATED if compress else zipfile.ZIP_STORED)
            z.writestr('resources.arsc', b'table', zipfile.ZIP_DEFLATED if resources_compressed else zipfile.ZIP_STORED)
        # Synthetic DEX and ELF descriptors are checked by the real overlay verifier.
        # Only external tools and unrelated Kotlin resources are replaced here.
        def aapt(args, **kwargs):
            if args[2] == 'xmltree':
                return XML
            self.assertEqual(args[2], 'badging')
            return (f"package: name='{dev.PACKAGE}' versionCode='{self.build['version_code']}' "
                    f"versionName='{self.build['version_name']}'\napplication-debuggable\n"
                    f"launchable-activity: name='{dev.MAIN}'\n")
        with mock.patch.object(checker, 'KOTLIN_RESOURCES', {}), \
                mock.patch('slim_package.subprocess.check_output', side_effect=aapt), \
                mock.patch.dict(checker.os.environ), contextlib.redirect_stdout(io.StringIO()):
            checker.os.environ.pop('OPENSAAB_PINNED_NATIVE', None)
            checker.check(stream, native_input_manifest=self.inputs, native_baseline=self.baseline,
                          tech2_dev_sha256=digest(ELF), **self.pins)

    def test_preserve_both_logical_roles(self):
        self.fixture()
        self.assertEqual(self.provenance['aliases'], {slim.MX: slim.EMU})
        self.assertEqual(len(self.provenance['components']), 9)
        self.assertEqual(sum(n.endswith('.so') for n in self.members), 8)
        self.verify()

    def test_reject_missing_or_conflicting_aliases(self):
        for mapping in (None, {}, {slim.MX: dev.LIBRARY}, {slim.MX: slim.EMU, slim.EMU: slim.MX}):
            self.fixture()
            if mapping is None:
                del self.provenance['aliases']
            else:
                self.provenance['aliases'] = mapping
            with self.subTest(mapping=mapping), self.assertRaisesRegex(ValueError, 'provenance'):
                self.verify()

    def test_distinct_inputs_are_never_merged(self):
        self.base[slim.MX] += b'other build'
        with self.assertRaisesRegex(ValueError, 'identical'):
            self.fixture()

    def test_reject_mismatched_worker_metadata(self):
        for selection in (None, 'libtech2_mx.so', '../libtech2_emu.so'):
            self.fixture()
            if selection is None:
                del self.build['mx_worker']
            else:
                self.build['mx_worker'] = selection
            with self.subTest(selection=selection), self.assertRaisesRegex(ValueError, 'worker selection'):
                self.verify()

    def test_reject_missing_changed_or_duplicated_worker(self):
        for mutation in ('remove', 'change', 'duplicate', 'pin', 'omit pin'):
            self.fixture()
            if mutation == 'remove':
                del self.members[slim.EMU]
            elif mutation == 'change':
                self.members[slim.EMU] += b'changed'
            elif mutation == 'duplicate':
                self.members[slim.MX] = self.members[slim.EMU]
            else:
                self.pins['mx_core_sha256'] = None if mutation == 'omit pin' else 'd' * 64
            with self.subTest(mutation=mutation), self.assertRaisesRegex(ValueError, 'shared executable'):
                self.verify()

    def test_compression_rules(self):
        self.fixture()
        for name in ('classes.dex', slim.EMU, dev.LIBRARY):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'deflated'):
                self.verify(stored=name)
        with self.assertRaisesRegex(ValueError, 'uncompressed'):
            self.verify(resources_compressed=True)

    def test_previous_layout_requires_separate_workers(self):
        self.fixture(OLD)
        self.verify()
        self.provenance['aliases'] = {slim.MX: slim.EMU}
        with self.assertRaisesRegex(ValueError, 'outside slim'):
            self.verify()
        del self.provenance['aliases']
        del self.members[slim.MX]
        with self.assertRaisesRegex(ValueError, 'provenance'):
            self.verify()


if __name__ == '__main__':
    unittest.main()
