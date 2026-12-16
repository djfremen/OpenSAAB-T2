#!/usr/bin/env python3
"""Reject incomplete, mislabeled or substituted native/dependency build inputs."""
import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

from native_payload_inputs import NATIVE_NAMES, load_inputs
from report_dependencies import verify_artifacts


sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'tools/release'))
from cohort import android_version_code, identity, load, validate_sources


class AndroidIdentityTest(unittest.TestCase):
    def test_beta_requires_consistent_application_and_engine_versions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            version = '0.3.0-beta.1'
            contract = b'{}'
            (root / 'releases').mkdir()
            (root / 'ui').mkdir()
            (root / 'ui/interface-contract.json').write_bytes(contract)
            (root / 'releases/cohort.json').write_text(json.dumps({
                'schema': 1, 'version': version,
                'contracts': {'emulator/ui/interface-contract.json': hashlib.sha256(contract).hexdigest()}}))
            android = root / 'android/tech2-app'
            android.mkdir(parents=True)
            (android / 'interface-contract.json').write_bytes(contract)
            spec = android / 'preview-build.json'
            spec.write_text(json.dumps({'application_version': version, 'version_code': 300501}))
            for path in ('Cargo.toml', 'core-recovered/emulator/Cargo.toml',
                         'core-mdi/mdi-firmware-engine/OpenSAAB-T2/Cargo.toml', 'android/adapters/mdi/native/Cargo.toml'):
                manifest = root / path
                manifest.parent.mkdir(parents=True, exist_ok=True)
                manifest.write_text(f'[package]\nversion = "{version}"\n')
            value = load(root)
            self.assertEqual(validate_sources(root, value, 'android-arm64'), [])
            spec.write_text(json.dumps({'application_version': version, 'version_code': 300001}))
            (root / 'Cargo.toml').write_text('[package]\nversion = "0.2.30-preview.3"\n')
            self.assertCountEqual(validate_sources(root, value, 'android-arm64'),
                                  ['Android versionCode differs', 'Cargo.toml: version differs'])
    def test_coordinated_beta_and_historical_preview(self):
        for version, code in [('0.2.30-preview.3', 230003), ('0.3.0-beta.1', 300501),
                              ('0.3.0-beta.2', 300502), ('0.3.0', 300999)]:
            self.assertEqual(android_version_code(version), code)
        for version in ['0.3.0-dev.usbtrace.1', '0.3.0-preview.1', '0.2.30-beta.1', '0.3.0-beta.0']:
            with self.assertRaises(ValueError):
                android_version_code(version)
        for target, abi in [('android-arm64', 'arm64-v8a'), ('android-arm32', 'armeabi-v7a')]:
            value = {'version': '0.3.0-beta.1', 'targets': {target: {'platform': 'android', 'architecture': abi}}}
            item = identity(value, target)
            self.assertEqual(item['artifact_stem'], 'OpenSAAB-0.3.0-beta.1-' + target)
            self.assertEqual(item['architecture'], abi)


class NativeInputsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.commit = 'a' * 40
        self.version = '0.1.1-preview.31'
        # A minimal ELF header is enough for the existing ABI check; never executed.
        data = b'\x7fELF\x02\x01' + b'\0' * 12 + (183).to_bytes(2, 'little')
        self.spec = {'schema': 1, 'application_version': self.version, 'architecture': 'arm64-v8a',
                     'source_revision': self.commit, 'components': {}}
        for name in NATIVE_NAMES:
            path = self.root / Path(name).name
            path.write_bytes(data)
            self.spec['components'][name] = {
                'kind': 'retained', 'sha256': hashlib.sha256(data).hexdigest(), 'path': path.name,
                'source_revision': 'b' * 40, 'source_application_version': '0.1.1-preview.1',
                'retained_from_application_version': '0.1.1-preview.30',
                'retained_from_apk_sha256': 'c' * 64}

    def load(self):
        path = self.root / 'inputs.json'
        path.write_text(json.dumps(self.spec))
        return load_inputs(path, self.version, self.commit)

    def test_retained_core_keeps_original_identity_and_exact_hash(self):
        _, public = self.load()
        self.assertEqual(public['components']['lib/arm64-v8a/libtech2_recovered.so']['source_application_version'], '0.1.1-preview.1')
        self.assertTrue(all('path' not in item for item in public['components'].values()))

    def test_substituted_component_rejected(self):
        (self.root / 'libtech2_mdi.so').write_bytes(b'\0' * 20)
        with self.assertRaises(ValueError):
            self.load()

    def test_missing_component_rejected(self):
        del self.spec['components']['lib/arm64-v8a/libtech2_mdi.so']
        with self.assertRaises(ValueError):
            self.load()

    def test_old_build_cannot_claim_new_native_source(self):
        self.spec['components']['lib/arm64-v8a/libtech2_recovered.so']['kind'] = 'built'
        with self.assertRaises(ValueError):
            self.load()

    def test_other_app_version_rejected(self):
        self.spec['application_version'] = '0.1.1-preview.30'
        with self.assertRaises(ValueError):
            self.load()

    def test_unpinned_retention_rejected(self):
        del self.spec['components']['lib/arm64-v8a/libnano_probe.so']['retained_from_apk_sha256']
        with self.assertRaises(ValueError):
            self.load()


class DependencyInputsTest(unittest.TestCase):
    def test_dependency_graph_and_bytes_are_both_pinned(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'library.jar'
            path.write_bytes(b'original')
            artifacts = [{'coordinate': 'example:library:1.0', 'path': str(path)}]
            lock = {'schema': 1, 'artifacts': [{'coordinate': 'example:library:1.0',
                     'filename': path.name, 'sha256': hashlib.sha256(b'original').hexdigest()}]}
            self.assertEqual(len(verify_artifacts(artifacts, lock)), 1)
            with self.assertRaises(ValueError):
                verify_artifacts([], lock)
            path.write_bytes(b'substituted')
            with self.assertRaises(ValueError):
                verify_artifacts(artifacts, lock)


if __name__ == '__main__':
    unittest.main()
