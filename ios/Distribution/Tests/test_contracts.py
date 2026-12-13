"""Unit and CLI contract tests for iOS versioning, inspection, and consumer smoke setup."""
from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
SCRIPTS = ROOT / 'ios/Distribution/Scripts'
sys.path.insert(0, str(SCRIPTS))

import framework_inspect
import versioning

VERSIONING_CLI = SCRIPTS / 'versioning.py'
INSPECT_CLI = SCRIPTS / 'framework_inspect.py'
PREPARE_CONSUMER_CLI = ROOT / 'ios/IntegrationTests/ConsumerSmoke/prepare-consumer.py'
REAL_PRIVACY_MANIFEST = ROOT / 'core/ios/PrivacyInfo.xcprivacy'
REAL_FIXTURES_DIR = ROOT / 'ios/Tests/ZZTQRCodeTests'
CONSUMER_SRC_DIR = ROOT / 'ios/IntegrationTests/ConsumerSmoke'


def _run_cli(script: Path, *args: str, stdin_text: str | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(script), *args],
        input=stdin_text,
        capture_output=True,
        text=True,
        encoding='utf-8',
    )


def _valid_framework_plist(*, version: str = '1.0.0', build: str = '1', min_os: str = '13.0',
                           platform: str = 'iPhoneOS') -> dict[str, object]:
    return {
        'CFBundleIdentifier': 'xyz.zhuzeitou.qrcode',
        'CFBundleExecutable': 'zzt_qrcode',
        'CFBundleName': 'zzt_qrcode',
        'CFBundlePackageType': 'FMWK',
        'CFBundleShortVersionString': version,
        'CFBundleVersion': build,
        'MinimumOSVersion': min_os,
        'CFBundleSupportedPlatforms': [platform],
    }


class VersioningTests(unittest.TestCase):
    def test_resolve_stable_and_prerelease_versions(self) -> None:
        stable = versioning.resolve_version('1.0.0', '1')
        self.assertEqual(stable.sdk_version, '1.0.0')
        self.assertEqual((stable.major, stable.minor, stable.patch, stable.prerelease), (1, 0, 0, None))
        self.assertEqual(stable.framework_short_version, '1.0.0')
        self.assertEqual(stable.framework_build_version, '1')
        self.assertFalse(stable.is_prerelease)
        self.assertEqual(stable.native_release_tag, 'ios-v1.0.0')
        self.assertEqual(stable.swiftpm_tag, '1.0.0')

        prerelease = versioning.resolve_version('2.4.0-rc.1', '84')
        self.assertEqual(prerelease.sdk_version, '2.4.0-rc.1')
        self.assertEqual((prerelease.major, prerelease.minor, prerelease.patch, prerelease.prerelease),
                         (2, 4, 0, 'rc.1'))
        self.assertEqual(prerelease.framework_short_version, '2.4.0')
        self.assertEqual(prerelease.framework_build_version, '84')
        self.assertTrue(prerelease.is_prerelease)
        self.assertEqual(prerelease.native_release_tag, 'ios-v2.4.0-rc.1')
        self.assertEqual(prerelease.swiftpm_tag, '2.4.0-rc.1')

        zero_patch = versioning.resolve_version('0.1.0-alpha.0', '1.2.3')
        self.assertEqual(zero_patch.framework_short_version, '0.1.0')
        self.assertTrue(zero_patch.is_prerelease)

    def test_rejects_invalid_semver(self) -> None:
        for invalid in ('v1.0.0', '1.0', '01.0.0', '1.0.0+meta', '../1.0.0', '1.0.0-01', '1.0.0-', ''):
            with self.subTest(version=invalid):
                with self.assertRaises(ValueError):
                    versioning.parse_semver(invalid)

    def test_build_version_validation(self) -> None:
        for valid in ('1', '84', '1.0', '1.2.3'):
            with self.subTest(valid_build=valid):
                self.assertEqual(versioning.validate_build_version(valid), valid)

        for invalid in ('0', '0.1', '01', '1.2.3.4', '1.0.0-rc.1', '1.', ''):
            with self.subTest(invalid_build=invalid):
                with self.assertRaises(ValueError):
                    versioning.validate_build_version(invalid)

    def test_repo_slug_validation(self) -> None:
        self.assertEqual(versioning.validate_repo_slug('zhuzeitou/wechat-qrcode-ncnn'), 'zhuzeitou/wechat-qrcode-ncnn')
        self.assertEqual(
            versioning.validate_repo_slug('zhuzeitou/wechat-qrcode-ncnn-swift'),
            'zhuzeitou/wechat-qrcode-ncnn-swift',
        )
        for invalid in ('../repo', 'owner/../repo', 'owner/.', './repo', 'https://github.com/a/b', 'owner',
                        'a/b/c', 'a/b c', ''):
            with self.subTest(slug=invalid):
                with self.assertRaises(ValueError):
                    versioning.validate_repo_slug(invalid)

    def test_cli_renders_json_shell_and_github_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            gh_out = Path(tmp) / 'github_output.txt'
            res_json = _run_cli(
                VERSIONING_CLI, '--version', '1.2.3-rc.1', '--build', '42', '--github-output', str(gh_out)
            )
            self.assertEqual(res_json.returncode, 0, res_json.stderr)
            payload = json.loads(res_json.stdout)
            self.assertEqual(payload['sdk_version'], '1.2.3-rc.1')
            self.assertEqual(payload['framework_short_version'], '1.2.3')
            self.assertEqual(payload['framework_build_version'], '42')
            self.assertTrue(payload['is_prerelease'])
            self.assertEqual(payload['native_release_tag'], 'ios-v1.2.3-rc.1')
            self.assertEqual(payload['swiftpm_tag'], '1.2.3-rc.1')

            expected_lines = [
                'sdk_version=1.2.3-rc.1',
                'framework_short_version=1.2.3',
                'framework_build_version=42',
                'is_prerelease=true',
                'native_release_tag=ios-v1.2.3-rc.1',
                'swiftpm_tag=1.2.3-rc.1',
            ]
            self.assertEqual(gh_out.read_text(encoding='utf-8').splitlines(), expected_lines)

            res_shell = _run_cli(VERSIONING_CLI, '--version', '1.2.3', '--build', '7', '--format', 'shell')
            self.assertEqual(res_shell.returncode, 0, res_shell.stderr)
            self.assertEqual(res_shell.stdout.splitlines(), [
                'sdk_version=1.2.3',
                'framework_short_version=1.2.3',
                'framework_build_version=7',
                'is_prerelease=false',
                'native_release_tag=ios-v1.2.3',
                'swiftpm_tag=1.2.3',
            ])

            bad = _run_cli(VERSIONING_CLI, '--version', 'v1.2.3', '--build', '1')
            self.assertNotEqual(bad.returncode, 0)


class FrameworkInspectTests(unittest.TestCase):
    def test_framework_plist_valid_and_mismatches(self) -> None:
        for platform in ('iPhoneOS', 'iPhoneSimulator'):
            with self.subTest(platform=platform):
                framework_inspect.validate_framework_plist(
                    _valid_framework_plist(version='1.2.3', build='42', min_os='13.0', platform=platform),
                    expected_version='1.2.3',
                    expected_build='42',
                    expected_min_os='13.0',
                    expected_platform=platform,
                )

        mismatches = {
            'CFBundleShortVersionString': '1.2.4', 'CFBundleVersion': '43', 'MinimumOSVersion': '14.0',
            'CFBundleSupportedPlatforms': ['iPhoneSimulator'], 'CFBundleIdentifier': 'com.example.other',
            'CFBundlePackageType': 'APPL',
        }
        for key, value in mismatches.items():
            with self.subTest(key=key), self.assertRaises(framework_inspect.InspectionError):
                plist = _valid_framework_plist(version='1.2.3', build='42')
                plist[key] = value
                framework_inspect.validate_framework_plist(
                    plist, expected_version='1.2.3', expected_build='42',
                    expected_min_os='13.0', expected_platform='iPhoneOS')

    def test_otool_load_commands_valid_and_rejections(self) -> None:
        valid_outputs = [
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n  cmdsize 32\n platform 2\n    minos 13.0\n'),
            ('iPhoneSimulator', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n  cmdsize 32\n platform 7\n    minos 13.0.0\n'),
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n  cmdsize 32\n platform IOS\n    minos 13.0\n'),
            ('iPhoneSimulator', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n  cmdsize 32\n platform IOSSIMULATOR\n    minos 13.0\n'),
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_VERSION_MIN_IPHONEOS\n  cmdsize 16\n  version 13.0\n'),
            ('iPhoneSimulator', '13.0', 'Load command 1\n      cmd LC_VERSION_MIN_IPHONEOS_SIMULATOR\n  cmdsize 16\n  version 13.0\n'),
        ]
        for platform, min_os, output in valid_outputs:
            with self.subTest(platform=platform, output=output.splitlines()[1].strip()):
                framework_inspect.validate_otool_load_commands(
                    output, expected_platform=platform, expected_min_os=min_os,
                    arch='arm64' if platform == 'iPhoneOS' else 'x86_64'
                )

        rejected_outputs = [
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n platform IOSSIMULATOR\n    minos 13.0\n'),
            ('iPhoneSimulator', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n platform IOS\n    minos 13.0\n'),
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_BUILD_VERSION\n platform IOS\n    minos 12.0\n'),
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_VERSION_MIN_IPHONEOS\n  version 14.0\n'),
            ('iPhoneOS', '13.0', 'Load command 1\n      cmd LC_DYLIB_ID\n  name @rpath/zzt_qrcode.framework/zzt_qrcode\n'),
            ('iPhoneOS', '13.0', 'cmd LC_BUILD_VERSION\n platform IOS\n minos 13.0\ncmd LC_BUILD_VERSION\n platform IOS\n minos 13.0\n'),
        ]
        for platform, min_os, output in rejected_outputs:
            with self.subTest(rejected=output.replace('\n', ' ')):
                with self.assertRaises(framework_inspect.InspectionError):
                    framework_inspect.validate_otool_load_commands(
                        output, expected_platform=platform, expected_min_os=min_os,
                        arch='arm64' if platform == 'iPhoneOS' else 'x86_64'
                    )

    def test_arm64_simulator_deployment_floor(self) -> None:
        for arch, target, minimum, valid in [
            ('arm64', '13.0', '14.0', True),
            ('arm64', '13.0', '13.0', False),
            ('arm64', '13.0', '14.1', False),
            ('arm64', '15.0', '15.0', True),
            ('arm64', '15.0', '14.0', False),
            ('x86_64', '13.0', '14.0', False),
        ]:
            with self.subTest(arch=arch, target=target, minimum=minimum):
                result = _run_cli(
                    INSPECT_CLI, 'check-otool', '--expected-platform', 'iPhoneSimulator',
                    '--arch', arch, '--expected-min-os', target,
                    stdin_text=f'cmd LC_BUILD_VERSION\n platform 7\n minos {minimum}\n')
                self.assertEqual(result.returncode == 0, valid, result.stderr)
                if not valid:
                    self.assertIn('expected minos', result.stderr)

    def test_undefined_symbols_checker(self) -> None:
        framework_inspect.validate_undefined_symbols('_fopen\n_sysctlbyname\n_iconv\n')

        for bad_symbol in ('_fstat', '_fstat$INODE64', '_stat', '_mach_absolute_time', '_statfs'):
            with self.subTest(symbol=bad_symbol):
                with self.assertRaises(framework_inspect.InspectionError) as ctx:
                    framework_inspect.validate_undefined_symbols(f'_fopen\n{bad_symbol}\n_iconv\n')
                self.assertIn(bad_symbol, str(ctx.exception))

        res_ok = _run_cli(INSPECT_CLI, 'check-symbols', stdin_text='_fopen\n_sysctlbyname\n_iconv\n')
        self.assertEqual(res_ok.returncode, 0, res_ok.stderr)

        res_bad = _run_cli(INSPECT_CLI, 'check-symbols', stdin_text='_fopen\n_fstat$INODE64\n')
        self.assertNotEqual(res_bad.returncode, 0)
        self.assertIn('_fstat$INODE64', res_bad.stderr)

    def test_privacy_manifest_real_file_and_rejections(self) -> None:
        real_manifest = framework_inspect.read_plist(REAL_PRIVACY_MANIFEST)
        framework_inspect.validate_privacy_manifest(real_manifest)

        mutations = [
            {'NSPrivacyTracking': True},
            {'NSPrivacyTracking': 0},
            {'NSPrivacyTrackingDomains': ['example.com']},
            {'NSPrivacyCollectedDataTypes': [{'NSPrivacyCollectedDataType': 'Name'}]},
            {'NSPrivacyAccessedAPITypes': [{'NSPrivacyAccessedAPIType': 'NSPrivacyAccessedAPICategoryFileTimestamp'}]},
            {'UnexpectedKey': []},
        ]
        for patch in mutations:
            with self.subTest(patch=patch):
                mutated = real_manifest.copy()
                mutated.update(patch)
                with self.assertRaises(framework_inspect.InspectionError):
                    framework_inspect.validate_privacy_manifest(mutated)

        for key in real_manifest:
            with self.subTest(missing_key=key):
                missing = real_manifest.copy()
                del missing[key]
                with self.assertRaises(framework_inspect.InspectionError):
                    framework_inspect.validate_privacy_manifest(missing)


class ConsumerSmokePreparationTests(unittest.TestCase):
    def _assert_consumer_files_staged(self, out_dir: Path) -> None:
        expected_pairs = [
            (CONSUMER_SRC_DIR / 'Sources/ConsumerSmoke/Consumer.swift',
             out_dir / 'Sources/ConsumerSmoke/Consumer.swift'),
            (CONSUMER_SRC_DIR / 'Tests/ConsumerSmokeTests/ConsumerTests.swift',
             out_dir / 'Tests/ConsumerSmokeTests/ConsumerTests.swift'),
            (REAL_FIXTURES_DIR / 'TestFixtures.swift',
             out_dir / 'Tests/ConsumerSmokeTests/TestFixtures.swift'),
            (REAL_FIXTURES_DIR / 'ImageTestFixtures.swift',
             out_dir / 'Tests/ConsumerSmokeTests/ImageTestFixtures.swift'),
        ]
        for src, dst in expected_pairs:
            self.assertTrue(dst.is_file(), f'Missing staged file {dst}')
            self.assertEqual(dst.read_bytes(), src.read_bytes())

    def test_consumer_modes(self):
        with tempfile.TemporaryDirectory() as tmp:
            mirror = 'wechat-qrcode-ncnn-swift'
            candidate = Path(tmp).resolve() / mirror
            candidate.mkdir()
            local = ROOT / 'ios'
            (candidate / 'Package.swift').write_bytes((local / 'Package.swift').read_bytes())
            url = f'https://github.com/zhuzeitou/{mirror}.git'
            cases = [
                ('local', 'ios', ['--package-path', local], f'path: {json.dumps(str(local), ensure_ascii=False)}'),
                ('candidate', mirror, ['--package-path', candidate], f'path: {json.dumps(str(candidate), ensure_ascii=False)}'),
                ('remote', mirror, ['--package-url', url, '--exact-version', '1.0.0-rc.1'],
                 f'url: "{url}", exact: "1.0.0-rc.1"'),
            ]
            for mode, identity, args, dependency in cases:
                with self.subTest(mode=mode):
                    out = Path(tmp) / mode
                    result = _run_cli(PREPARE_CONSUMER_CLI, '--mode', mode, *args, '--output-dir', out)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    rendered = (out / 'Package.swift').read_text(encoding='utf-8')
                    self.assertNotIn('@@', rendered)
                    self.assertIn(f'.product(name: "ZZTQRCode", package: "{identity}")', rendered)
                    self.assertIn(f'.package({dependency})', rendered)
                    self._assert_consumer_files_staged(out)

    def test_rejects_invalid_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            cases = [
                ['remote', '--package-url', 'http://github.com/a/b.git', '--exact-version', '1.0.0'],
                ['remote', '--package-url', 'https://github.com/a/b.git', '--exact-version', 'v1.0.0'],
                ['local', '--package-path', tmp],
                ['candidate', '--package-path', ROOT / 'ios', '--package-identity', 'wrong-identity'],
            ]
            for index, args in enumerate(cases):
                with self.subTest(args=args):
                    out = Path(tmp) / str(index)
                    res = _run_cli(PREPARE_CONSUMER_CLI, '--mode', *args, '--output-dir', out)
                    self.assertNotEqual(res.returncode, 0)
                    self.assertFalse(out.exists())


if __name__ == '__main__':
    unittest.main()
