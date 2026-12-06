#!/usr/bin/env python3
"""Reject mixed and mislabeled native payloads in both Android build profiles."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile
from build_profiles import PROFILES, validate_elf

spec = importlib.util.spec_from_file_location('apk_check', Path(__file__).with_name('check-apk-firmware.py'))
checker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(checker)
REPO = Path(__file__).resolve().parents[2]
LEGAL_FIXTURE_FILES = (
    'LICENSE', 'LICENSING.md', 'THIRD_PARTY_NOTICES.md',
    'licenses/ANDROID_CARGO_NOTICES.txt',
    'licenses/ANDROID_BLUETOOTH_CARGO_NOTICES.txt',
    'licenses/ANDROIDX_APACHE_2_0.txt',
    'licenses/OPENVCX_LGPL_3_0.txt',
    'licenses/OPENVCX_GPL_3_0.txt',
    'licenses/OPENVCX_SOURCE_ORIGIN.txt',
)

def header(profile):
    data = bytearray(20)
    data[:4] = b'\x7fELF'
    data[4:6] = bytes([profile.elf_class, 1])
    data[18:20] = profile.elf_machine.to_bytes(2, 'little')
    return data

class ArchitectureTests(unittest.TestCase):
    def write_apk(self, path, profile_name, mode='correct', recovered=None):
        profile = PROFILES[profile_name]
        other = PROFILES['headunit-arm32' if profile_name == 'arm64' else 'arm64']
        with zipfile.ZipFile(path, 'w') as apk:
            apk.writestr('assets/system/manifest.json', json.dumps(checker.SUPPORT))
            for relative in LEGAL_FIXTURE_FILES:
                apk.writestr('assets/legal/' + Path(relative).name,
                             (REPO / relative).read_bytes())
            for binary in ('libtech2_emu.so', 'libnano_probe.so', 'libchipsoft_probe.so'):
                if mode == 'missing' and binary == 'libnano_probe.so':
                    continue
                apk.writestr(f'lib/{profile.abi}/{binary}',
                             header(other if mode == 'mislabeled' else profile))
            if mode == 'extra':
                apk.writestr(f'lib/{other.abi}/libtech2_emu.so', header(other))
            if recovered is not None:
                apk.writestr(f'lib/{profile.abi}/libtech2_recovered.so', recovered)

    def check_apk(self, path, profile_name, recovered_pin=None):
        # Isolate architecture/pinning from dependency resources and any legacy
        # native selector inherited from the developer's shell.
        with contextlib.redirect_stdout(io.StringIO()), \
                mock.patch.object(checker, 'KOTLIN_RESOURCES', {}), \
                mock.patch.dict(checker.os.environ):
            checker.os.environ.pop('OPENSAAB_PINNED_NATIVE', None)
            checker.check(path, profile_name=profile_name,
                          recovered_core_sha256=recovered_pin)

    def test_class_and_machine(self):
        for name, profile in PROFILES.items():
            validate_elf(header(profile), profile)
            other = PROFILES['headunit-arm32' if name == 'arm64' else 'arm64']
            for data in (header(other), b'\x7fELF', b'not an ELF file'):
                with self.assertRaises(ValueError):
                    validate_elf(data, profile)
            data = header(profile)
            data[18:20] = other.elf_machine.to_bytes(2, 'little')
            with self.assertRaises(ValueError):
                validate_elf(data, profile)

    def test_apk_architecture_isolation(self):
        with tempfile.TemporaryDirectory() as folder:
            for name, profile in PROFILES.items():
                recovered = header(profile) if name == 'arm64' else None
                pin = hashlib.sha256(recovered).hexdigest() if recovered is not None else None
                for mode in ('correct', 'mislabeled', 'extra', 'missing'):
                    with self.subTest(profile=name, mode=mode):
                        path = Path(folder) / 'test.apk'
                        self.write_apk(path, name, mode, recovered)
                        if mode == 'correct':
                            self.check_apk(path, name, pin)
                        else:
                            error = {
                                'mislabeled': 'Native executable does not match',
                                'extra': 'Unexpected APK payload',
                                'missing': 'Missing emulator or USB executable',
                            }[mode]
                            with self.assertRaisesRegex(ValueError, error):
                                self.check_apk(path, name, pin)

    def test_recovered_core_requires_matching_arm64_payload_and_pin(self):
        arm64 = header(PROFILES['arm64'])
        arm32 = header(PROFILES['headunit-arm32'])
        pin = hashlib.sha256(arm64).hexdigest()
        cases = (
            ('missing pin', 'arm64', arm64, None, 'Recovered core requires exact ARM64 pin'),
            ('malformed pin', 'arm64', arm64, 'not-a-hash', 'Recovered core requires exact ARM64 pin'),
            ('wrong pin', 'arm64', arm64, '0' * 64, 'Recovered core executable differs'),
            ('missing payload', 'arm64', None, pin, 'Missing pinned recovered core executable'),
            ('changed payload', 'arm64', arm64 + b'changed', pin, 'Recovered core executable differs'),
            ('wrong architecture', 'arm64', arm32, hashlib.sha256(arm32).hexdigest(),
             'Native executable does not match'),
            ('ARM32 pin', 'headunit-arm32', arm32, hashlib.sha256(arm32).hexdigest(),
             'Recovered core requires exact ARM64 pin'),
            ('ARM32 unpinned payload', 'headunit-arm32', arm32, None, 'Unexpected APK payload'),
        )
        with tempfile.TemporaryDirectory() as folder:
            for label, profile, payload, expected_pin, error in cases:
                with self.subTest(case=label):
                    path = Path(folder) / 'test.apk'
                    self.write_apk(path, profile, recovered=payload)
                    with self.assertRaisesRegex(ValueError, error):
                        self.check_apk(path, profile, expected_pin)

if __name__ == '__main__':
    unittest.main()
