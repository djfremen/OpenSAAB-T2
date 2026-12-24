#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
"""Host checks for the isolated Physical Tech 2 overlay. No SDK, hardware or signing."""
import argparse
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import xml.etree.ElementTree as ET

import tech2_dev as dev


ROOT = Path(__file__).resolve().parents[2]
ARM64 = b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\xb7\x00' + bytes(44)
PIN = hashlib.sha256(ARM64).hexdigest()
DEX = b' '.join(b'Lcom/opensaab/usb/' + cls.encode() + b';' for cls in dev.DEV_CLASSES)


class OverlayTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.library = self.root / 'reader.so'
        self.library.write_bytes(ARM64)
        self.options = dict(tech2_dev_library=self.library, tech2_dev_sha256=PIN,
                            version_name='0.3.0-dev.slim.1', version_code=300011,
                            release=False, private_preview=False, private_release_signing=False,
                            release_channel='developer_preview', profile='arm64',
                            native_input_manifest=self.root / 'inputs.json',
                            report_dependencies_manifest=None)

    def load(self, **options):
        return dev.load_overlay(argparse.Namespace(**{**self.options, **options}))

    def test_only_pinned_debug_private_arm64(self):
        self.assertEqual(self.load(), ARM64)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.serial.5', version_code=300005)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.serial.6', version_code=300006)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.serial.7', version_code=300007)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.serial.8', version_code=300008)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.serial.9', version_code=300009)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.serial.10', version_code=300010)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.slim.1', version_code=300010)
        with self.assertRaises(ValueError):
            self.load(version_name='0.3.0-dev.slim.01', version_code=300011)
        for key, value in [('release', True), ('private_preview', True),
                           ('private_release_signing', True), ('release_channel', 'qualified'),
                           ('profile', 'headunit-arm32'), ('profile', 'headunit-arm32-test'),
                           ('native_input_manifest', None), ('tech2_dev_library', None),
                           ('tech2_dev_sha256', None), ('tech2_dev_sha256', '0' * 64),
                           ('tech2_dev_sha256', 'short'), ('version_code', 300001),
                           ('version_name', '0.3.0-beta.5'), ('version_name', '0.3.0'),
                           ('version_name', '0.3.0-dev.other.5'),
                           ('version_name', '0.3.0-dev.serial.05')]:
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                self.load(**{key: value})

    def test_ch340_identity_and_pinning(self):
        version = '0.3.0-dev.ch340.2'
        self.assertEqual(self.load(version_name=version, version_code=300122), ARM64)
        for extra in [dict(version_code=300121), dict(profile='headunit-arm32'), dict(release=True),
                      dict(tech2_dev_library=None, tech2_dev_sha256=None)]:
            with self.assertRaises(ValueError):
                self.load(**{**dict(version_name=version, version_code=300122), **extra})

    def test_default_build_and_unpaired_development_version(self):
        disabled = dict(tech2_dev_library=None, tech2_dev_sha256=None)
        self.assertIsNone(self.load(**disabled, release=True, version_name='0.3.0-beta.1'))
        with self.assertRaises(ValueError):
            self.load(**disabled)

    def test_wrong_abi_or_non_shared_object(self):
        for index in (4, 5, 16, 18):
            malformed = bytearray(ARM64)
            malformed[index] = 0
            self.library.write_bytes(malformed)
            with self.subTest(index=index), self.assertRaises(ValueError):
                self.load(tech2_dev_sha256=hashlib.sha256(malformed).hexdigest())

    def test_dev_replaces_stub_and_keeps_other_java(self):
        stub = self.root / 'android/shared/com/opensaab/usb/Tech2Companion.java'
        overlay = self.root / 'android/tech2-dev/com/opensaab/usb'
        shared = stub.with_name('SessionWorkspace.java')
        files = [overlay / (cls + '.java') for cls in ('Tech2Companion', *dev.DEV_CLASSES)]
        for path in [shared, stub, *files]:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        self.assertEqual(dev.sources(self.root, False)[1:], [shared, stub])
        self.assertCountEqual(dev.sources(self.root, True)[1:], [shared, *files])
        files[-1].unlink()
        with self.assertRaises(ValueError):
            dev.sources(self.root, True)

    def test_package_and_authorities_are_isolated(self):
        root = ET.parse(ROOT / 'android/tech2-app/AndroidManifest.xml').getroot()
        dev.isolate_manifest(root)
        self.assertEqual(root.get('package'), dev.PACKAGE)
        app = root.find('application')
        self.assertIn(dev.MAIN, [a.get(dev.ANDROID + 'name') for a in app.findall('activity')])
        self.assertEqual({p.get(dev.ANDROID + 'authorities') for p in app.findall('provider')},
                         {dev.PACKAGE + '.support-reports', dev.PACKAGE + '.dtc-reports', dev.PACKAGE + '.test-videos'})

    @mock.patch('tech2_dev.subprocess.check_output')
    def test_apk_identity_checks(self, dump):
        build = dict(version_name='0.3.0-dev.serial.5', version_code=300005, private_preview=True,
                     architecture='arm64-v8a', release_channel='developer_preview')
        good = ("package: name='com.opensaab.tech2.serialdev' versionCode='300005' "
                "versionName='0.3.0-dev.serial.5'\napplication-debuggable\n"
                "launchable-activity: name='com.opensaab.tech2.MainActivity'\n")
        dump.return_value = good
        dev.verify_package('fixture', build, 'arm64')
        for value in ('.serialdev', 'application-debuggable', 'MainActivity', '300005'):
            dump.return_value = good.replace(value, '')
            with self.subTest(value=value), self.assertRaises(ValueError):
                dev.verify_package('fixture', build, 'arm64')
        dump.return_value = good
        with self.assertRaises(ValueError):
            dev.verify_package('fixture', {**build, 'private_preview': False}, 'arm64')

    def test_no_dev_library_or_transport_leaks(self):
        def verify(pin, **payload):
            archive = mock.Mock()
            archive.namelist.return_value = list(payload)
            archive.read.side_effect = payload.__getitem__
            dev.verify_overlay(archive, pin)
        ordinary = {'classes.dex': b'ordinary'}
        java = {**ordinary, 'classes2.dex': DEX}
        native = {dev.LIBRARY: ARM64}
        verify(None, **ordinary)
        verify(PIN, **java, **native)
        prior = DEX.replace(b'Lcom/opensaab/usb/Tech2Cable;', b'')
        old = {'classes.dex': prior.replace(b'Lcom/opensaab/usb/Tech2Home;', b''),
               'assets/build.json': b'{"version_name":"0.3.0-dev.serial.10"}'}
        verify(PIN, **old, **native)
        old['assets/build.json'] = b'{"version_name":"0.3.0-dev.slim.1"}'
        with self.assertRaises(ValueError):
            verify(PIN, **old, **native)
        old['classes.dex'] = prior
        verify(PIN, **old, **native)
        old['assets/build.json'] = b'{"version_name":"0.3.0-dev.ch340.1"}'
        with self.assertRaises(ValueError):
            verify(PIN, **old, **native)
        for pin, content in [(None, java), (None, native), (PIN, native),
                             (PIN, java), ('0' * 64, {**java, **native})]:
            with self.subTest(keys=list(content), pin=pin), self.assertRaises(ValueError):
                verify(pin, **content)

    def test_preserve_base_provenance_and_add_exact_extra_pin(self):
        base = dict(application_version='0.3.0-dev.serial.5', source_revision='b' * 40,
                    components={'retained.so': {'sha256': 'a' * 64}})
        combined = dev.provenance(base, PIN)
        self.assertEqual(set(base['components']), {'retained.so'})
        self.assertEqual(combined['components']['retained.so'], base['components']['retained.so'])
        component = combined['components'][dev.LIBRARY]
        self.assertEqual(component['sha256'], PIN)
        self.assertEqual(component['source_revision'], base['source_revision'])
        self.assertEqual(component['source_application_version'], base['application_version'])


if __name__ == '__main__':
    unittest.main()
