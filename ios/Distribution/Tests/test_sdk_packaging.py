"""End-to-end and failure-mode tests for the standalone local Swift SDK."""
from __future__ import annotations

import copy
import json
import os
from pathlib import Path
import plistlib
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
SCRIPTS = ROOT / 'ios/Distribution/Scripts'
sys.path.insert(0, str(SCRIPTS))

from distribution import METADATA_FILE, SDK_DIR, compute_sha256, slice_binary_checksums
from framework_inspect import XCFRAMEWORK, InspectionError, check_xcframework

PREPARE_SDK = SCRIPTS / 'prepare-sdk.py'
VERIFY_SDK = SCRIPTS / 'verify-sdk.py'

verify = runpy.run_path(str(VERIFY_SDK))
VerificationError = verify['VerificationError']
compare_package_dumps = verify['compare_package_dumps']

SOURCE_COMMIT = 'a' * 40
NCNN_COMMIT = 'b' * 40
HEADER_BYTES = (ROOT / 'core/include/zzt_qrcode/qrcode.h').read_bytes()
MODULEMAP_BYTES = (ROOT / 'core/ios/module.modulemap').read_bytes()
PRIVACY_BYTES = (ROOT / 'core/ios/PrivacyInfo.xcprivacy').read_bytes()
HAS_SWIFT = shutil.which('swift') is not None
INVALID_PRIVACY = plistlib.dumps({
    'NSPrivacyTracking': True,
    'NSPrivacyTrackingDomains': [],
    'NSPrivacyCollectedDataTypes': [],
    'NSPrivacyAccessedAPITypes': [],
})


def _run_cli(script: Path, *args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run([sys.executable, str(script), *args], capture_output=True, text=True, encoding='utf-8')


def _write_framework(root: Path, *, version: str, build: str, min_os: str, platform: str,
                     privacy: bytes) -> None:
    (root / 'Headers/zzt_qrcode').mkdir(parents=True)
    (root / 'Modules').mkdir()
    (root / 'Info.plist').write_bytes(plistlib.dumps({
        'CFBundleDevelopmentRegion': 'en',
        'CFBundleExecutable': 'zzt_qrcode',
        'CFBundleIdentifier': 'xyz.zhuzeitou.qrcode',
        'CFBundleInfoDictionaryVersion': '6.0',
        'CFBundleName': 'zzt_qrcode',
        'CFBundlePackageType': 'FMWK',
        'CFBundleShortVersionString': version,
        'CFBundleSignature': '????',
        'CFBundleSupportedPlatforms': [platform],
        'CFBundleVersion': build,
        'MinimumOSVersion': min_os,
    }))
    (root / 'zzt_qrcode').write_bytes(b'\xcf\xfa\xed\xfe\x00')
    (root / 'Headers/zzt_qrcode/qrcode.h').write_bytes(HEADER_BYTES)
    (root / 'Modules/module.modulemap').write_bytes(MODULEMAP_BYTES)
    if privacy:
        (root / 'PrivacyInfo.xcprivacy').write_bytes(privacy)


def build_synthetic_xcframework(
    root_dir: Path,
    *,
    framework_version: str = '1.0.0',
    build_version: str = '1',
    min_os: str = '13.0',
    include_simulator: bool = True,
    simulator_archs: tuple[str, ...] = ('arm64', 'x86_64'),
    device_platform: str = 'iPhoneOS',
    simulator_platform: str = 'iPhoneSimulator',
    include_privacy: bool = True,
    privacy_bytes: bytes | None = None,
    header_bytes: bytes | None = None,
    modulemap_bytes: bytes | None = None,
    extra_files: tuple[tuple[str, bytes], ...] = (),
) -> Path:
    """Create a realistic unpacked XCFramework and return its root directory."""
    root = root_dir / XCFRAMEWORK
    libraries = [{
        'BinaryPath': 'zzt_qrcode.framework/zzt_qrcode',
        'LibraryIdentifier': 'ios-arm64',
        'LibraryPath': 'zzt_qrcode.framework',
        'SupportedArchitectures': ['arm64'],
        'SupportedPlatform': 'ios',
    }]
    slices = [('ios-arm64', device_platform)]
    if include_simulator:
        libraries.append({
            'BinaryPath': 'zzt_qrcode.framework/zzt_qrcode',
            'LibraryIdentifier': 'ios-arm64_x86_64-simulator',
            'LibraryPath': 'zzt_qrcode.framework',
            'SupportedArchitectures': list(simulator_archs),
            'SupportedPlatform': 'ios',
            'SupportedPlatformVariant': 'simulator',
        })
        slices.append(('ios-arm64_x86_64-simulator', simulator_platform))

    root.mkdir(parents=True)
    (root / 'Info.plist').write_bytes(plistlib.dumps({
        'AvailableLibraries': libraries,
        'CFBundlePackageType': 'XFWK',
        'XCFrameworkFormatVersion': '1.0',
    }))
    for identifier, platform in slices:
        framework = root / identifier / 'zzt_qrcode.framework'
        _write_framework(
            framework,
            version=framework_version,
            build=build_version,
            min_os=min_os,
            platform=platform,
            privacy=PRIVACY_BYTES if privacy_bytes is None else privacy_bytes,
        )
        if not include_privacy:
            (framework / 'PrivacyInfo.xcprivacy').unlink()
        if header_bytes is not None:
            (framework / 'Headers/zzt_qrcode/qrcode.h').write_bytes(header_bytes)
        if modulemap_bytes is not None:
            (framework / 'Modules/module.modulemap').write_bytes(modulemap_bytes)
    for relative, payload in extra_files:
        target = root / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
    return root


def _package_dumps() -> tuple[dict, dict]:
    shared = {
        'name': 'ZZTQRCode',
        'toolsVersion': {'_version': '5.9.0'},
        'platforms': [{'options': [], 'platformName': 'ios', 'version': '13.0'}],
        'products': [{'name': 'ZZTQRCode', 'targets': ['ZZTQRCode'], 'type': {'library': ['automatic']}}],
        'dependencies': [],
        'swiftLanguageVersions': None,
    }
    binary = {
        'name': 'zzt_qrcode',
        'type': 'binary',
        'path': 'Frameworks/zzt_qrcode.xcframework',
        'url': None,
        'checksum': None,
        'dependencies': [],
    }
    target = {
        'name': 'ZZTQRCode',
        'type': 'regular',
        'path': 'Sources/ZZTQRCode',
        'dependencies': [{'byName': ['zzt_qrcode', None]}],
        'exclude': [],
        'packageAccess': True,
        'resources': [],
        'settings': [],
    }
    local = dict(shared, targets=[
        copy.deepcopy(binary),
        copy.deepcopy(target),
        {'name': 'ZZTQRCodeTests', 'type': 'test', 'path': 'Tests/ZZTQRCodeTests'},
    ])
    sdk = dict(shared, targets=[copy.deepcopy(binary), copy.deepcopy(target)])
    return local, sdk


def _target(dump: dict, name: str) -> dict:
    return next(item for item in dump['targets'] if item['name'] == name)


class LocalSdkPackagingTests(unittest.TestCase):
    def _prepare(self, xcframework: Path, output: Path, *,
                 version: str = '1.2.3', build: str = '42') -> subprocess.CompletedProcess[str]:
        return _run_cli(
            PREPARE_SDK,
            '--repo-root', str(ROOT),
            '--xcframework', str(xcframework),
            '--output-dir', str(output),
            '--framework-version', version,
            '--framework-build-version', build,
            '--source-commit', SOURCE_COMMIT,
            '--ncnn-commit', NCNN_COMMIT,
            '--xcode-version', '16.2',
            '--run-id', '12345',
        )

    def _verify(self, sdk_dir: Path, *,
                version: str = '1.2.3', build: str = '42') -> subprocess.CompletedProcess[str]:
        return _run_cli(
            VERIFY_SDK,
            '--sdk-dir', str(sdk_dir),
            '--repo-root', str(ROOT),
            '--expected-framework-version', version,
            '--expected-build-version', build,
            '--expected-source-commit', SOURCE_COMMIT,
            '--expected-ncnn-commit', NCNN_COMMIT,
            '--skip-git-check',
            *(['--require-swift-dump'] if HAS_SWIFT else []),
        )

    def _valid_sdk(self, tmp: Path) -> Path:
        xcframework = build_synthetic_xcframework(tmp / 'input', framework_version='1.2.3', build_version='42')
        sdk_dir = tmp / 'sdk'
        result = self._prepare(xcframework, sdk_dir)
        self.assertEqual(result.returncode, 0, result.stderr)
        return sdk_dir

    def test_prepare_and_verify_local_sdk(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            xcframework = build_synthetic_xcframework(root / 'input', framework_version='1.2.3', build_version='42')
            sdk_dir = root / 'sdk'
            prepared = self._prepare(xcframework, sdk_dir)
            self.assertEqual(prepared.returncode, 0, prepared.stderr)

            package = sdk_dir / SDK_DIR
            for relative in ('Package.swift', 'README.md', 'LICENSE', 'THIRD_PARTY_NOTICES',
                             'Frameworks/zzt_qrcode.xcframework/Info.plist',
                             'Sources/ZZTQRCode/QrcodeDetector.swift'):
                self.assertTrue((package / relative).is_file(), relative)
            for path in (ROOT / 'ios/Sources/ZZTQRCode').rglob('*.swift'):
                relative = path.relative_to(ROOT / 'ios')
                self.assertEqual((package / relative).read_bytes(), path.read_bytes(), relative)

            metadata = json.loads((sdk_dir / METADATA_FILE).read_text(encoding='utf-8'))
            self.assertEqual(metadata['schema_version'], 1)
            self.assertEqual(metadata['framework_version'], '1.2.3')
            self.assertEqual(metadata['framework_build_version'], '42')
            self.assertEqual(metadata['minimum_ios_version'], '13.0')
            self.assertEqual(metadata['swift_tools_version'], '5.9')
            self.assertEqual(metadata['package_name'], SDK_DIR)
            self.assertEqual(metadata['product_name'], SDK_DIR)
            self.assertEqual(metadata['native_module_name'], 'zzt_qrcode')
            self.assertEqual(metadata['source_commit'], SOURCE_COMMIT)
            self.assertEqual(metadata['ncnn_commit'], NCNN_COMMIT)
            self.assertEqual(metadata['xcode_version'], '16.2')
            self.assertEqual(metadata['github_run_id'], '12345')
            self.assertTrue(metadata['privacy_manifest_present'])
            self.assertEqual(
                metadata['third_party_notices_sha256'],
                compute_sha256(ROOT / 'ios/Distribution/THIRD_PARTY_NOTICES'),
            )
            self.assertEqual([item['LibraryIdentifier'] for item in metadata['supported_slices']],
                             ['ios-arm64', 'ios-arm64_x86_64-simulator'])
            self.assertEqual(
                metadata['binary_sha256'],
                slice_binary_checksums(package / 'Frameworks' / XCFRAMEWORK, metadata['supported_slices']),
            )

            manifest = (package / 'Package.swift').read_text(encoding='utf-8')
            self.assertIn('// swift-tools-version: 5.9', manifest)
            self.assertIn('path: "Frameworks/zzt_qrcode.xcframework"', manifest)
            self.assertNotIn('url:', manifest)
            self.assertNotIn('checksum:', manifest)
            self.assertNotIn('@@', manifest)

            readme = (package / 'README.md').read_text(encoding='utf-8')
            self.assertNotIn('@@', readme)
            self.assertIn('1.2.3', readme)
            self.assertIn('42', readme)
            self.assertIn(SOURCE_COMMIT, readme)
            self.assertIn('Add Local', readme)
            self.assertIn('.package(path:', readme)

            verified = self._verify(sdk_dir)
            self.assertEqual(verified.returncode, 0, verified.stderr)
            self.assertIn('Verified ZZTQRCode 1.2.3 (build 42)', verified.stdout)
            self.assertIn('ios-arm64=', verified.stdout)

    def test_prepare_rejects_invalid_versions_and_existing_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            xcframework = build_synthetic_xcframework(root / 'input')

            for index, (version, build) in enumerate([
                ('1.0.0-rc.1', '1'), ('v1.0.0', '1'), ('1.0.0', '0'), ('1.0', '1'),
            ]):
                with self.subTest(version=version, build=build):
                    output = root / f'invalid-{index}'
                    result = self._prepare(xcframework, output, version=version, build=build)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn('Traceback', result.stderr)
                    self.assertFalse((output / SDK_DIR).exists())

            cases = {
                'existing-package': lambda out: (out / SDK_DIR).mkdir(),
                'existing-metadata': lambda out: (out / METADATA_FILE).write_text('{}', encoding='utf-8'),
            }
            for name, create in cases.items():
                with self.subTest(case=name):
                    output = root / name
                    output.mkdir()
                    create(output)
                    result = self._prepare(xcframework, output)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn('Traceback', result.stderr)

            with self.subTest(case='output-inside-input'):
                output = xcframework / 'swift-sdk'
                result = self._prepare(xcframework, output)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn('Traceback', result.stderr)
                self.assertFalse((output / SDK_DIR).exists())

    def test_verify_rejects_corrupted_sdk_and_mutations(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            original = self._valid_sdk(root)
            package = 'ZZTQRCode'
            detector = f'{package}/Sources/ZZTQRCode/QrcodeDetector.swift'
            metadata = json.loads((original / METADATA_FILE).read_text(encoding='utf-8'))

            def mutate_metadata(key: str, value) -> bytes:
                return json.dumps({**metadata, key: value}, indent=2, sort_keys=True).encode() + b'\n'

            cases: list[tuple[str, str, bytes | None]] = [
                ('mutated-device-binary', f'{package}/Frameworks/{XCFRAMEWORK}/ios-arm64/zzt_qrcode.framework/zzt_qrcode', b'\x00'),
                ('mutated-simulator-binary', f'{package}/Frameworks/{XCFRAMEWORK}/ios-arm64_x86_64-simulator/zzt_qrcode.framework/zzt_qrcode', b'\x00'),
                ('mutated-license', f'{package}/LICENSE', b'altered'),
                ('missing-license', f'{package}/LICENSE', None),
                ('mutated-notices', f'{package}/THIRD_PARTY_NOTICES', b'altered'),
                ('missing-notices', f'{package}/THIRD_PARTY_NOTICES', None),
                ('mutated-swift-source', detector, b'// tampered'),
                ('extra-swift-source', f'{package}/Sources/ZZTQRCode/Extra.swift', b'public enum Extra {}'),
                ('missing-swift-source', detector, None),
                ('mutated-manifest', f'{package}/Package.swift', b'// tampered'),
                ('unresolved-readme-field', f'{package}/README.md', b'@@FRAMEWORK_VERSION@@\n'),
                ('forbidden-gitmodules', f'{package}/.gitmodules', b'[submodule "x"]'),
                ('forbidden-tests', f'{package}/Tests/LeakTests.swift', b'import XCTest'),
                ('forbidden-ds-store', f'{package}/.DS_Store', b'x'),
                ('forbidden-appledouble', f'{package}/._Info.plist', b'x'),
                ('stray-root-file', 'extra.txt', b'x'),
                ('metadata-source-commit', METADATA_FILE, mutate_metadata('source_commit', NCNN_COMMIT)),
                ('metadata-ncnn-commit', METADATA_FILE, mutate_metadata('ncnn_commit', SOURCE_COMMIT)),
                ('metadata-privacy', METADATA_FILE, mutate_metadata('privacy_manifest_present', False)),
                ('metadata-binary-sha', METADATA_FILE, mutate_metadata('binary_sha256', {'ios-arm64': '0' * 64})),
            ]
            for name, relative, payload in cases:
                with self.subTest(case=name):
                    sdk_dir = shutil.copytree(original, root / name)
                    target = sdk_dir / relative
                    if payload is None:
                        target.unlink()
                    else:
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(payload)
                    result = self._verify(sdk_dir)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn('Traceback', result.stderr)

            for name, link_parent, link_name in [
                ('symlink-inside-package', f'{package}/Sources/ZZTQRCode', 'Linked.swift'),
                ('symlink-inside-xcframework', f'{package}/Frameworks/{XCFRAMEWORK}', 'Linked'),
            ]:
                with self.subTest(case=name):
                    sdk_dir = shutil.copytree(original, root / name)
                    link = sdk_dir / link_parent / link_name
                    try:
                        os.symlink('Package.swift', link)
                    except OSError:
                        self.skipTest('symlink creation denied by the operating system')
                    result = self._verify(sdk_dir)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertNotIn('Traceback', result.stderr)

    def test_check_xcframework_rejects_invalid_frameworks(self) -> None:
        cases: dict[str, dict] = {
            'missing-simulator': {'include_simulator': False},
            'missing-x86_64': {'simulator_archs': ('arm64',)},
            'wrong-short-version': {'framework_version': '2.0.0'},
            'wrong-build-version': {'build_version': '99'},
            'wrong-min-os': {'min_os': '14.0'},
            'wrong-platform': {'simulator_platform': 'iPhoneOS'},
            'missing-privacy': {'include_privacy': False},
            'invalid-privacy': {'privacy_bytes': INVALID_PRIVACY},
            'drifted-header': {'header_bytes': b'#define DRIFT 1\n'},
            'drifted-modulemap': {'modulemap_bytes': b'framework module wrong {}\n'},
            'finder-junk': {'extra_files': (('ios-arm64/zzt_qrcode.framework/.DS_Store', b'x'),)},
        }
        for name, kwargs in cases.items():
            with self.subTest(case=name), tempfile.TemporaryDirectory() as tmp:
                xcframework = build_synthetic_xcframework(Path(tmp), **kwargs)
                with self.assertRaises(InspectionError):
                    check_xcframework(
                        xcframework,
                        expected_version='1.0.0',
                        expected_build='1',
                        expected_min_os='13.0',
                        require_privacy_manifest=True,
                        expected_header=HEADER_BYTES,
                        expected_modulemap=MODULEMAP_BYTES,
                    )

    def test_compare_package_dumps_parity_and_drift(self) -> None:
        local_dump, sdk_dump = _package_dumps()
        compare_package_dumps(local_dump, sdk_dump)

        drift_cases: list[tuple[str, callable]] = [
            ('platforms', lambda dump: dump['platforms'][0].update(version='14.0')),
            ('products', lambda dump: dump['products'][0].update(name='OtherProduct')),
            ('leaked-test-target', lambda dump: dump['targets'].append(
                {'name': 'LeakedTests', 'type': 'test', 'path': 'Tests/LeakedTests'})),
            ('binary-path', lambda dump: _target(dump, 'zzt_qrcode').update(path='Frameworks/other.xcframework')),
            ('binary-url', lambda dump: _target(dump, 'zzt_qrcode').update(url='https://example.com/x.zip')),
            ('binary-checksum', lambda dump: _target(dump, 'zzt_qrcode').update(checksum='c' * 64)),
            ('tools-version', lambda dump: dump['toolsVersion'].update(_version='6.0.0')),
            ('dependencies', lambda dump: dump.update(dependencies=[{'scm': []}])),
            ('target-dependencies', lambda dump: _target(dump, SDK_DIR).update(dependencies=[])),
        ]
        for name, drift in drift_cases:
            with self.subTest(case=name):
                mutated = copy.deepcopy(sdk_dump)
                drift(mutated)
                with self.assertRaises(VerificationError):
                    compare_package_dumps(local_dump, mutated)


if __name__ == '__main__':
    unittest.main()
