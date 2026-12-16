#!/usr/bin/env python3
"""One product identity; incomplete platform/adapter evidence never implies parity."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import plistlib

ROOT = Path(__file__).resolve().parents[2]


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def android_version_code(version):
    """Coordinated public identities only. Private dev attempts use the targeted builder."""
    match = re.fullmatch(r'(\d{1,2})\.(\d{1,2})\.(\d{1,2})(?:-(preview|beta)\.([1-9]\d?))?', version)
    if not match:
        raise ValueError('Invalid coordinated version')
    major, minor, patch = map(int, match.groups()[:3])
    modern = (major, minor, patch) >= (0, 3, 0)
    channel = match[4]
    if channel and channel != ('beta' if modern else 'preview'):
        raise ValueError('Invalid coordinated prerelease channel')
    suffix = 999 if not channel else (500 if modern else 0) + int(match[5])
    return major * 10000000 + minor * 100000 + patch * 1000 + suffix


def load(root=ROOT):
    root = Path(root)
    value = json.loads((root / 'releases/cohort.json').read_text())
    if value.get('schema') != 1 or not isinstance(value.get('version'), str):
        raise ValueError('A full coordinated version is required')
    android_version_code(value['version'])
    for name, expected in value['contracts'].items():
        path = (root / name).resolve()
        if not path.exists() and name.startswith('emulator/ui/'):
            path = (root / name.removeprefix('emulator/')).resolve()
        if not path.is_relative_to(root.resolve()) or digest(path) != expected:
            raise ValueError('Cohort contract drift: ' + name)
    return value


def identity(value, target):
    item = value['targets'][target]
    version = value['version']
    if target in ('android-arm32', 'android-arm64') and android_version_code(version) >= 300000:
        label = 'Android (64-bit)' if target == 'android-arm64' else 'Android (32-bit Legacy)'
        return {'version': version, 'target': target, **item, 'display_architecture': label,
                'artifact_stem': f"OpenSAAB-{version}-{target}",
                'display_name': f"OpenSAAB {version} {label}"}
    return {'version': version, 'target': target, **item,
            'artifact_stem': f"OpenSAAB-{version}-{item['platform']}-{item['architecture']}",
            'display_name': f"OpenSAAB {version} {item['display_architecture']}"}


def validate_sources(root, value, target=None):
    root = Path(root)
    errors = []
    version = value['version']
    def need(ok, message):
        if not ok:
            errors.append(message)
    core_identity = root / 'emulator/ui/recovered-core-identity.json'
    if core_identity.exists() and (target is None or target in ('windows-x64', 'linux-x86_64')):
        need(json.loads(core_identity.read_text()).get('version') == version, 'Native engine packaged identity differs from product version')
    android = root / 'android/tech2-app/preview-build.json'
    if android.exists() and (target is None or target.startswith('android-')):
        spec = json.loads(android.read_text())
        need(spec['application_version'] == version, 'Android application version differs')
        need(spec['version_code'] == android_version_code(version), 'Android versionCode differs')
        for name in ('Cargo.toml', 'core-recovered/emulator/Cargo.toml', 'core-mdi/mdi-firmware-engine/OpenSAAB-T2/Cargo.toml', 'android/adapters/mdi/native/Cargo.toml'):
            text = (root/name).read_text().split('[package]', 1)[1].split('\n[', 1)[0]
            need(re.search(r'(?m)^version\s*=\s*"' + re.escape(version) + '"', text), name + ': version differs')
        need(digest(root/'android/tech2-app/interface-contract.json') == value['contracts']['emulator/ui/interface-contract.json'], 'Android packaged workflow differs')
    windows = root / 'emulator/installer/windows/x64'
    if windows.exists() and (target is None or target == 'windows-x64'):
        need(f'AssemblyInformationalVersion("{version}")' in (windows/'Launcher.cs').read_text(), 'Windows assembly full version differs')
        need(f'<AssemblyName>{identity(value,"windows-x64")["artifact_stem"]}</AssemblyName>' in (windows/'OpenSAAB.csproj').read_text(), 'Windows executable name differs')
        wix = (windows/'Product.wxs').read_text()
        need(f'Name="{identity(value,"windows-x64")["display_name"]}"' in wix, 'Windows installer product name differs')
        need(f"version='{version}'" in (windows/'build.ps1').read_text(), 'Windows package manifest version differs')
    for platform, directory in [('macos','macos'),('linux','linux/x86_64')]:
        script = root/'emulator/installer'/directory/'build.py'
        if script.exists() and (target is None or target.startswith(platform+'-')):
            need("json.loads((ROOT / 'releases/cohort.json').read_text())['version']" in script.read_text(), platform + ': builder does not read the cohort version')
    ios = root/'ios/OpenSAAB/Info.plist'
    if ios.exists() and (root/'ios/OpenSAAB-iOS.xcodeproj/project.pbxproj').exists() and (target is None or target == 'ios-arm64'):
        info = plistlib.loads(ios.read_bytes())
        need(info.get('OpenSAABFullVersion') == version, 'iOS full version differs')
        need(info.get('CFBundleDisplayName') == identity(value,'ios-arm64')['display_name'], 'iOS installed display name differs')
        project = (root/'ios/OpenSAAB-iOS.xcodeproj/project.pbxproj').read_text()
        need(f'PRODUCT_NAME = "{identity(value,"ios-arm64")["artifact_stem"]}";' in project, 'iOS installed bundle name differs')
        need(digest(root/'ios/OpenSAAB/interface-contract.json') == value['contracts']['emulator/ui/interface-contract.json'], 'iOS packaged workflow differs')
    return errors


def native_matches(path, platform, architecture):
    """Inspect native headers; renaming ELF to .so/.a never establishes Apple support."""
    data = Path(path).read_bytes()
    if platform in ('android', 'linux'):
        return (data[:4] == b'\x7fELF' and len(data) >= 20 and
                int.from_bytes(data[18:20], 'little' if data[5] == 1 else 'big') ==
                {'arm64-v8a':183, 'armeabi-v7a':40, 'x86_64':62}.get(architecture))
    if platform == 'windows':
        if data[:2] != b'MZ' or len(data) < 64:
            return False
        offset = int.from_bytes(data[60:64], 'little')
        return (data[offset:offset+4] == b'PE\0\0' and
                int.from_bytes(data[offset+4:offset+6], 'little') == {'x86_64':0x8664, 'x86':0x14c}.get(architecture))
    if platform == 'ios' and data.startswith(b'!<arch>\n'):
        offset = 8
        while offset+60 <= len(data):
            try:
                size = int(data[offset+48:offset+58])
                member = data[offset+60:offset+60+size]
                name = data[offset:offset+16].strip()
                if name.startswith(b'#1/'):
                    member = member[int(name[3:]):]
            except ValueError:
                return False
            if member[:4] == b'\xcf\xfa\xed\xfe':
                data = member
                break
            offset += 60+size+(size % 2)
        else:
            return False
    if platform not in ('macos', 'ios') or data[:4] != b'\xcf\xfa\xed\xfe':
        return False
    if int.from_bytes(data[4:8], 'little') != {'arm64':0x100000c, 'x86_64':0x1000007}.get(architecture):
        return False
    offset = 32
    for _ in range(int.from_bytes(data[16:20], 'little')):
        if offset+8 > len(data):
            return False
        command, size = int.from_bytes(data[offset:offset+4], 'little'), int.from_bytes(data[offset+4:offset+8], 'little')
        if size < 8 or offset+size > len(data):
            return False
        if command == (0x25 if platform == 'ios' else 0x24):
            return True
        if command == 0x32 and int.from_bytes(data[offset+8:offset+12], 'little') == (2 if platform == 'ios' else 1):
            return True
        offset += size
    return False


def validate_receipts(value, records, qualify=False, artifacts=None):
    """Validate declarations; an observer still must verify physical truth."""
    errors = []
    def evidence_file(ref, prefix):
        if artifacts is None or not isinstance(ref, dict):
            errors.append(prefix + ': evidence root/file required')
            return
        name = ref.get('evidence_path')
        if not isinstance(name, str) or not name or Path(name).is_absolute():
            errors.append(prefix + ': relative evidence path required')
            return
        path = (Path(artifacts) / name).resolve()
        if not path.is_relative_to(Path(artifacts).resolve()) or not path.is_file() or digest(path) != ref.get('evidence_sha256'):
            errors.append(prefix + ': evidence missing, changed or outside root')
            return None
        return path
    for target in value['targets']:
        record = records.get(target)
        if not isinstance(record, dict):
            errors.append(target + ': candidate is missing')
            continue
        expected = identity(value, target)
        if record.get('version') != value['version']:
            errors.append(target + ': product version differs')
        if record.get('interface_contract_sha256') != value['contracts']['emulator/ui/interface-contract.json']:
            errors.append(target + ': workflow contract differs')
        if record.get('architecture') != expected['architecture']:
            errors.append(target + ': architecture differs')
        if not qualify:
            continue
        for field in ('artifact_sha256', 'installed_artifact_sha256'):
            if not re.fullmatch('[0-9a-f]{64}', str(record.get(field, ''))):
                errors.append(target + ': exact ' + field + ' is missing')
        if record.get('artifact_sha256') != record.get('installed_artifact_sha256'):
            errors.append(target + ': installed artifact differs')
        evidence_file({'evidence_path': record.get('artifact_path'), 'evidence_sha256': record.get('artifact_sha256')}, target + ' package')
        evidence_file(record.get('installed_identity'), target + ' installed identity')
        if not record.get('native_components'):
            errors.append(target + ': native components missing')
        for component in record.get('native_components', []):
            path = evidence_file(component, target + ' native component')
            if path and not native_matches(path, expected['platform'], component.get('architecture', expected['architecture'])):
                errors.append(target + ': native format/architecture/platform differs')
        for surface in ('installed_name', 'program_name', 'window_title', 'installer_name', 'manifest_name'):
            text = record.get(surface, '')
            labels = (expected['architecture'], expected['display_architecture'])
            if target.startswith('android-') and android_version_code(value['version']) >= 300000:
                labels = (target,) if surface in ('installer_name', 'manifest_name') else (expected['display_architecture'],)
            if value['version'] not in text or not any(a in text for a in labels):
                errors.append(target + ': identity surface differs: ' + surface)
        for adapter in value['required_adapters']:
            evidence = record.get('adapters', {}).get(adapter, {})
            if evidence.get('binding') != 'implemented':
                errors.append(target + ': native binding unavailable: ' + adapter)
            if evidence.get('artifact_sha256') != record.get('artifact_sha256') or evidence.get('origin') != 'physical':
                errors.append(target + ': exact physical evidence missing: ' + adapter)
            for scenario in value['hardware_scenarios']:
                result = evidence.get('scenarios', {}).get(scenario, {})
                if result.get('result') != 'pass' or not re.fullmatch('[0-9a-f]{64}', str(result.get('evidence_sha256', ''))):
                    errors.append(target + ': ' + adapter + ' missing ' + scenario)
                evidence_file(result, target + ' ' + adapter + ' ' + scenario)
    # Same fixture identity/profile, firmware and language are required for comparison.
    if qualify:
        for workflow in ('security_rules', 'support_reports', 'adapter_translation'):
            sources = [records.get(t, {}).get('shared_workflow_sources', {}).get(workflow) for t in value['targets']]
            for target, source in zip(value['targets'], sources):
                evidence_file(source, target + ' shared ' + workflow)
            fingerprints = [source.get('evidence_sha256') if isinstance(source, dict) else None for source in sources]
            if any(not re.fullmatch('[0-9a-f]{64}', str(h)) for h in fingerprints) or len(set(fingerprints)) != 1:
                errors.append(workflow + ': shared implementation source is missing or differs across platforms')
        for adapter in value['required_adapters']:
            contexts = [records.get(t, {}).get('adapters', {}).get(adapter, {}).get('comparison_context') for t in value['targets']]
            if any(not isinstance(c, dict) or not all(c.get(k) for k in ('fixture_id', 'adapter_firmware', 'diagnostic_firmware', 'language', 'operation_scope')) for c in contexts):
                errors.append(adapter + ': common comparison context missing')
            elif any(c != contexts[0] for c in contexts[1:]):
                errors.append(adapter + ': cross-platform fixture/firmware/operation mismatch')
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=ROOT)
    parser.add_argument('--records', type=Path)
    parser.add_argument('--qualify', action='store_true')
    parser.add_argument('--artifacts', type=Path)
    parser.add_argument('--target')
    parser.add_argument('--check-source', action='store_true')
    args = parser.parse_args()
    value = load(args.root)
    if args.target and not args.check_source:
        print(json.dumps(identity(value, args.target), indent=2))
        return 0
    if args.qualify and (not args.records or not args.artifacts):
        parser.error('--qualify requires exact candidate records and --artifacts')
    errors = validate_sources(args.root, value, args.target) if args.check_source else []
    if args.records:
        errors += validate_receipts(value, json.loads(args.records.read_text()), args.qualify, args.artifacts)
    if errors:
        print('\n'.join('BLOCKED: ' + error for error in errors))
        return 1
    print('PASS: ' + ('declared evidence consistent; observer review still required' if args.qualify else 'coordinated identity/contracts valid; hardware parity is not established'))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
