"""End-to-end and failure-mode tests for the iOS SwiftPM distribution pipeline."""
from __future__ import annotations

import copy
import runpy
import json
from pathlib import Path
import plistlib
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[3]
SCRIPTS = ROOT / 'ios/Distribution/Scripts'
sys.path.insert(0, str(SCRIPTS))

from distribution import DISTRIBUTION_REPO, SOURCE_REPO, archive_url
from framework_inspect import ARCHIVE, InspectionError, compute_sha256, validate_archive_zip
from versioning import resolve_version

PREPARE_SCRIPT = SCRIPTS / 'prepare-distribution.py'
VERIFY_SCRIPT = SCRIPTS / 'verify-distribution.py'

verify = runpy.run_path(str(VERIFY_SCRIPT))
VerificationError = verify['VerificationError']
compare_package_dumps = verify['compare_package_dumps']

SOURCE_COMMIT = 'a' * 40
NCNN_COMMIT = 'b' * 40
HEADER_BYTES = (ROOT / 'core/include/zzt_qrcode/qrcode.h').read_bytes()
MODULEMAP_BYTES = (ROOT / 'core/ios/module.modulemap').read_bytes()
PRIVACY_BYTES = (ROOT / 'core/ios/PrivacyInfo.xcprivacy').read_bytes()
HAS_SWIFT = shutil.which('swift') is not None


def build_synthetic_xcframework_zip(
    zip_path: Path,
    *,
    sdk_version: str = '1.0.0',
    build_version: str = '1',
    min_os: str = '13.0',
    prefix: str = 'zzt_qrcode.xcframework/',
    include_simulator: bool = True,
    simulator_archs: tuple[str, ...] = ('arm64', 'x86_64'),
    device_platform: str = 'iPhoneOS',
    simulator_platform: str = 'iPhoneSimulator',
    include_privacy: bool = True,
    privacy_bytes: bytes | None = None,
    header_bytes: bytes | None = None,
    modulemap_bytes: bytes | None = None,
    extra_entries: tuple[tuple[str, bytes, int], ...] = (),
) -> Path:
    """Create a synthetic XCFramework ZIP matching the repo headers and manifest."""
    version = resolve_version(sdk_version, build_version)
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

    zip_path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(prefix + 'Info.plist', plistlib.dumps({
            'AvailableLibraries': libraries,
            'CFBundlePackageType': 'XFWK',
            'XCFrameworkFormatVersion': '1.0',
        }))
        for lib_id, platform in slices:
            fw_prefix = f'{prefix}{lib_id}/zzt_qrcode.framework/'
            archive.writestr(fw_prefix + 'Info.plist', plistlib.dumps({
                'CFBundleDevelopmentRegion': 'en',
                'CFBundleExecutable': 'zzt_qrcode',
                'CFBundleIdentifier': 'xyz.zhuzeitou.qrcode',
                'CFBundleInfoDictionaryVersion': '6.0',
                'CFBundleName': 'zzt_qrcode',
                'CFBundlePackageType': 'FMWK',
                'CFBundleShortVersionString': version.framework_short_version,
                'CFBundleSignature': '????',
                'CFBundleSupportedPlatforms': [platform],
                'CFBundleVersion': version.framework_build_version,
                'MinimumOSVersion': min_os,
            }))
            archive.writestr(fw_prefix + 'zzt_qrcode', b'\xcf\xfa\xed\xfe\x00')
            archive.writestr(
                fw_prefix + 'Headers/zzt_qrcode/qrcode.h',
                HEADER_BYTES if header_bytes is None else header_bytes,
            )
            archive.writestr(
                fw_prefix + 'Modules/module.modulemap',
                MODULEMAP_BYTES if modulemap_bytes is None else modulemap_bytes,
            )
            if include_privacy:
                archive.writestr(
                    fw_prefix + 'PrivacyInfo.xcprivacy',
                    PRIVACY_BYTES if privacy_bytes is None else privacy_bytes,
                )
        for arcname, payload, mode in extra_entries:
            info = zipfile.ZipInfo(arcname)
            if mode:
                info.external_attr = mode << 16
            archive.writestr(info, payload)
    return zip_path


def _make_package_dumps(expected_url: str, expected_checksum: str) -> tuple[dict, dict]:
    shared = {
        'name': 'ZZTQRCode',
        'toolsVersion': {'_version': '5.9.0'},
        'platforms': [{'options': [], 'platformName': 'ios', 'version': '13.0'}],
        'products': [{'name': 'ZZTQRCode', 'targets': ['ZZTQRCode'], 'type': {'library': ['automatic']}}],
        'dependencies': [],
        'swiftLanguageVersions': None,
    }
    sdk_target = {
        'dependencies': [{'byName': ['zzt_qrcode', None]}],
        'exclude': [],
        'name': 'ZZTQRCode',
        'packageAccess': True,
        'resources': [],
        'settings': [],
        'type': 'regular',
    }
    binary = {'name': 'zzt_qrcode', 'type': 'binary', 'dependencies': []}
    local = dict(shared, targets=[
        dict(binary, path='Frameworks/zzt_qrcode.xcframework'), sdk_target,
        {'name': 'ZZTQRCodeTests', 'type': 'test'},
    ])
    dist = dict(shared, targets=[dict(binary, url=expected_url, checksum=expected_checksum), sdk_target])
    return local, dist


class DistributionPipelineTests(unittest.TestCase):
    def _run_prepare(
        self,
        archive_zip: Path,
        out_dir: Path,
        *,
        sdk_version: str = '1.0.0',
        build_version: str = '1',
        extra_args: list[str] | None = None,
    ) -> subprocess.CompletedProcess[str]:
        out_dir.mkdir(parents=True, exist_ok=True)
        cmd = [
            sys.executable, str(PREPARE_SCRIPT),
            '--repo-root', str(ROOT),
            '--archive-zip', str(archive_zip),
            '--output-dir', str(out_dir),
            '--sdk-version', sdk_version,
            '--framework-build-version', build_version,
            '--source-commit', SOURCE_COMMIT,
            '--ncnn-commit', NCNN_COMMIT,
            '--xcode-version', '16.2',
            '--dry-run',
            *(extra_args or []),
        ]
        return subprocess.run(cmd, capture_output=True, text=True, check=False)

    def _run_verify(
        self,
        dist_dir: Path,
        *,
        sdk_version: str = '1.0.0',
        build_version: str = '1',
        extra_args: list[str] | None = None,
    ) -> subprocess.CompletedProcess[str]:
        cmd = [
            sys.executable, str(VERIFY_SCRIPT),
            '--distribution-dir', str(dist_dir),
            '--repo-root', str(ROOT),
            '--expected-sdk-version', sdk_version,
            '--expected-build-version', build_version,
            '--expected-source-commit', SOURCE_COMMIT,
            '--expected-ncnn-commit', NCNN_COMMIT,
            *(extra_args or []),
        ]
        return subprocess.run(cmd, capture_output=True, text=True, check=False)

    def _prepare_valid_dir(
        self,
        tmp_path: Path,
        *,
        sdk_version: str = '1.0.0',
        build_version: str = '1',
    ) -> tuple[Path, str]:
        archive_zip = build_synthetic_xcframework_zip(
            tmp_path / 'input' / ARCHIVE,
            sdk_version=sdk_version,
            build_version=build_version,
        )
        dist_dir = tmp_path / 'dist'
        res = self._run_prepare(
            archive_zip, dist_dir, sdk_version=sdk_version, build_version=build_version,
        )
        self.assertEqual(res.returncode, 0, msg=res.stderr)
        self.assertEqual(archive_zip.read_bytes(), (dist_dir / ARCHIVE).read_bytes())
        return dist_dir, compute_sha256(archive_zip)

    def test_stable_release_prepare_and_verify(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dist_dir, checksum = self._prepare_valid_dir(
                Path(tmp), sdk_version='1.0.0', build_version='42',
            )
            extra = ['--require-swift-dump'] if HAS_SWIFT else []
            res = self._run_verify(
                dist_dir, sdk_version='1.0.0', build_version='42', extra_args=extra,
            )
            self.assertEqual(res.returncode, 0, msg=res.stderr)

            meta = json.loads((dist_dir / 'release-metadata.json').read_text(encoding='utf-8'))
            self.assertEqual(meta['sdk_version'], '1.0.0')
            self.assertFalse(meta['is_prerelease'])
            self.assertEqual(meta['framework_short_version'], '1.0.0')
            self.assertEqual(meta['framework_build_version'], '42')
            self.assertEqual(meta['native_release_tag'], 'ios-v1.0.0')
            self.assertEqual(meta['swiftpm_tag'], '1.0.0')
            self.assertEqual(meta['archive_sha256'], checksum)
            self.assertTrue(meta['privacy_manifest_present'])
            self.assertTrue(meta['dry_run'])
            self.assertEqual(meta['source_repository'], SOURCE_REPO)
            self.assertEqual(meta['distribution_repository'], DISTRIBUTION_REPO)

            readme = (dist_dir / 'package/README.md').read_text(encoding='utf-8')
            manifest = (dist_dir / 'package/Package.swift').read_text(encoding='utf-8')
            self.assertIn('from: "1.0.0"', readme)
            self.assertNotIn('@@', readme)
            self.assertNotIn('@@', manifest)
            self.assertIn(checksum, manifest)

    def test_prerelease_prepare_verify_and_stage_candidate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dist_dir, checksum = self._prepare_valid_dir(
                root, sdk_version='1.0.0-rc.1', build_version='77',
            )
            candidate_dir = root / 'candidate/wechat-qrcode-ncnn-swift'
            extra = ['--stage-candidate', str(candidate_dir)]
            if HAS_SWIFT:
                extra.append('--require-swift-dump')
            res = self._run_verify(
                dist_dir, sdk_version='1.0.0-rc.1', build_version='77', extra_args=extra,
            )
            self.assertEqual(res.returncode, 0, msg=res.stderr)

            meta = json.loads((dist_dir / 'release-metadata.json').read_text(encoding='utf-8'))
            self.assertEqual(meta['sdk_version'], '1.0.0-rc.1')
            self.assertTrue(meta['is_prerelease'])
            self.assertEqual(meta['framework_short_version'], '1.0.0')
            self.assertEqual(meta['native_release_tag'], 'ios-v1.0.0-rc.1')
            self.assertEqual(meta['swiftpm_tag'], '1.0.0-rc.1')
            self.assertEqual(meta['archive_sha256'], checksum)

            readme = (dist_dir / 'package/README.md').read_text(encoding='utf-8')
            self.assertIn('exact: "1.0.0-rc.1"', readme)
            self.assertTrue((candidate_dir / 'zzt_qrcode.xcframework/Info.plist').is_file())
            self.assertTrue((candidate_dir / 'Sources/ZZTQRCode/QrcodeDetector.swift').is_file())
            candidate_manifest = (candidate_dir / 'Package.swift').read_text(encoding='utf-8')
            self.assertIn('path: "zzt_qrcode.xcframework"', candidate_manifest)
            self.assertNotIn('url:', candidate_manifest)
            self.assertNotIn('checksum:', candidate_manifest)

    def test_verify_rejects_corrupted_artifacts_and_package_mutations(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            original, checksum = self._prepare_valid_dir(root)
            manifest = (original / 'package/Package.swift').read_bytes()
            metadata = json.loads((original / 'release-metadata.json').read_bytes())
            detector = 'package/Sources/ZZTQRCode/QrcodeDetector.swift'
            cases = [
                (ARCHIVE + '.sha256', ('0' * 64 + '  ' + ARCHIVE + '\n').encode()),
                ('package/Package.swift', manifest.replace(checksum.encode(), b'0' * 64)),
                ('package/Package.swift', manifest.replace(checksum.encode(), b'@@BINARY_CHECKSUM@@')),
                (ARCHIVE, b'corrupt'),
                ('package/THIRD_PARTY_NOTICES', None), ('THIRD_PARTY_NOTICES', b'altered'),
                ('package/LICENSE', b'altered'), ('package/LICENSE', None),
                (detector, b'// tampered'), (detector, None),
                ('package/Sources/ZZTQRCode/Extra.swift', b'public enum Extra {}'),
                ('package/.gitmodules', b'[submodule "x"]'),
                ('package/Tests/LeakTests.swift', b'import XCTest'),
            ]
            for key, value in [('ncnn_commit', SOURCE_COMMIT), ('source_commit', NCNN_COMMIT),
                               ('archive_size_bytes', 0), ('privacy_manifest_present', False)]:
                cases.append(('release-metadata.json', json.dumps({**metadata, key: value}).encode()))
            for index, (path, content) in enumerate(cases):
                with self.subTest(case=index, path=path):
                    dist = shutil.copytree(original, root / str(index))
                    target = dist / path
                    if content is None:
                        target.unlink()
                    else:
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_bytes(content)
                    candidate = dist / 'candidate'
                    res = self._run_verify(dist, extra_args=['--stage-candidate', str(candidate)])
                    self.assertNotEqual(res.returncode, 0)
                    self.assertNotIn('Traceback', res.stderr)
                    self.assertFalse(candidate.exists())

    def test_validate_archive_zip_rejects_invalid_archives(self) -> None:
        invalid_privacy = plistlib.dumps({
            'NSPrivacyTracking': True,
            'NSPrivacyTrackingDomains': [],
            'NSPrivacyCollectedDataTypes': [],
            'NSPrivacyAccessedAPITypes': [],
        })
        cases: dict[str, dict] = {
            'wrong_root': {'prefix': 'output/zzt_qrcode.xcframework/'},
            'macosx_entry': {'extra_entries': (('zzt_qrcode.xcframework/__MACOSX/._Info.plist', b'x', 0),)},
            'appledouble_entry': {'extra_entries': (('zzt_qrcode.xcframework/._Info.plist', b'x', 0),)},
            'path_traversal': {'extra_entries': (('zzt_qrcode.xcframework/../evil', b'x', 0),)},
            'symlink_entry': {'extra_entries': (('zzt_qrcode.xcframework/link', b'target', stat.S_IFLNK | 0o777),)},
            'missing_simulator': {'include_simulator': False},
            'missing_x86_64': {'simulator_archs': ('arm64',)},
            'wrong_short_version': {'sdk_version': '2.0.0'},
            'wrong_build_version': {'build_version': '99'},
            'wrong_min_os': {'min_os': '14.0'},
            'wrong_platform': {'simulator_platform': 'iPhoneOS'},
            'missing_privacy_manifest': {'include_privacy': False},
            'invalid_privacy_manifest': {'privacy_bytes': invalid_privacy},
            'drifted_header': {'header_bytes': b'#define DRIFT 1\n'},
            'drifted_modulemap': {'modulemap_bytes': b'framework module wrong {}\n'},
        }
        for name, kwargs in cases.items():
            with self.subTest(case=name), tempfile.TemporaryDirectory() as tmp:
                zip_path = build_synthetic_xcframework_zip(Path(tmp) / ARCHIVE, **kwargs)
                with self.assertRaises(InspectionError):
                    validate_archive_zip(
                        zip_path,
                        expected_version='1.0.0',
                        expected_build='1',
                        expected_min_os='13.0',
                        require_privacy_manifest=True,
                        expected_header=HEADER_BYTES,
                        expected_modulemap=MODULEMAP_BYTES,
                    )

    def test_compare_package_dumps_parity_and_drift(self) -> None:
        url = archive_url(SOURCE_REPO, resolve_version('1.0.0', '1'))
        checksum = 'c' * 64
        local_dump, dist_dump = _make_package_dumps(url, checksum)
        compare_package_dumps(local_dump, dist_dump, url, checksum)

        drift_cases = [
            (('platforms', 0, 'version'), '14.0'),
            (('products', 0, 'name'), 'OtherProduct'),
            (('targets',), local_dump['targets'][2:] + dist_dump['targets']),
            (('targets', 0, 'url'), 'https://example.com/other.zip'),
            (('targets', 0, 'checksum'), 'd' * 64),
            (('toolsVersion', '_version'), '5.10.0'),
            (('dependencies',), [{'scm': []}]),
            (('targets', 1, 'dependencies'), []),
        ]
        for path, value in drift_cases:
            with self.subTest(field=path):
                mutated = copy.deepcopy(dist_dump)
                obj = mutated
                for key in path[:-1]:
                    obj = obj[key]
                obj[path[-1]] = value
                with self.assertRaises(VerificationError):
                    compare_package_dumps(local_dump, mutated, url, checksum)


if __name__ == '__main__':
    unittest.main()
