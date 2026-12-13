"""Inspect thin frameworks, XCFrameworks and the exact ZIP shipped to SwiftPM."""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import plistlib
import re
import stat
import sys
import zipfile

XCFRAMEWORK = 'zzt_qrcode.xcframework'
ARCHIVE = XCFRAMEWORK + '.zip'
FRAMEWORK = 'zzt_qrcode.framework'
REQUIRED_REASON_SYMBOL_RE = re.compile(
    r'_(?:f?stat(?:at|fs|vfs)?|lstat|f?getattrlist(?:bulk|at)?|mach_absolute_time)(?:\$.*)?')


class InspectionError(RuntimeError):
    pass


def validate_fields(data, expected):
    for key, value in expected.items():
        if data.get(key) != value:
            raise InspectionError(f'{key}: expected {value!r}, found {data.get(key)!r}')


def validate_framework_plist(plist_data, *, expected_version, expected_build, expected_min_os, expected_platform):
    validate_fields(plist_data, {
        'CFBundleIdentifier': 'xyz.zhuzeitou.qrcode', 'CFBundleExecutable': 'zzt_qrcode',
        'CFBundleName': 'zzt_qrcode', 'CFBundlePackageType': 'FMWK',
        'CFBundleShortVersionString': expected_version, 'CFBundleVersion': expected_build,
        'MinimumOSVersion': expected_min_os, 'CFBundleSupportedPlatforms': [expected_platform],
    })


def validate_otool_load_commands(otool_output, *, expected_platform, expected_min_os, arch):
    commands = re.split(r'(?m)^\s*cmd\s+', otool_output)[1:]
    versions = []
    for block in commands:
        command = block.splitlines()[0].strip()
        fields = dict(re.findall(r'(?m)^\s*(platform|minos|version)\s+(\S+)', block))
        if command == 'LC_BUILD_VERSION':
            platform = fields.get('platform', '').upper()
            versions.append(({'2': 'IOS', '7': 'IOSSIMULATOR'}.get(platform, platform), fields.get('minos')))
        elif command in ('LC_VERSION_MIN_IPHONEOS', 'LC_VERSION_MIN_IPHONEOS_SIMULATOR'):
            versions.append(('IOSSIMULATOR' if command.endswith('_SIMULATOR') else 'IOS', fields.get('version')))
    target = {'iPhoneOS': 'IOS', 'iPhoneSimulator': 'IOSSIMULATOR'}[expected_platform]
    if len(versions) != 1 or versions[0][0] != target:
        raise InspectionError(f'Expected one {target} version command, got {versions}')
    minimum = versions[0][1]

    def normalized(version):
        return tuple(map(int, version.split('.'))) + ((0,) if version.count('.') == 1 else ())

    expected = normalized(expected_min_os)
    # Apple Silicon simulators start at iOS 14. The device and Intel slices
    # still use the deployment target declared by the framework.
    if target == 'IOSSIMULATOR' and arch == 'arm64':
        expected = max(expected, (14, 0, 0))
    if not minimum or normalized(minimum) != expected:
        required = '.'.join(map(str, expected))
        raise InspectionError(f'{target} {arch}: expected minos {required}, got {minimum}')


def validate_undefined_symbols(nm_output):
    hits = sorted({name for name in nm_output.split() if REQUIRED_REASON_SYMBOL_RE.fullmatch(name)})
    if hits:
        raise InspectionError('Review required-reason APIs before distribution: ' + ', '.join(hits))


def validate_xcframework_plist(plist_data):
    libraries = plist_data.get('AvailableLibraries', [])
    if len(libraries) != 2:
        raise InspectionError('Expected two XCFramework libraries')
    slices = []
    for lib in sorted(libraries, key=lambda item: item['LibraryIdentifier']):
        simulator = bool(slices)
        archs = ['arm64', 'x86_64'] if simulator else ['arm64']
        expected = {
            'LibraryIdentifier': 'ios-arm64_x86_64-simulator' if simulator else 'ios-arm64',
            'SupportedPlatform': 'ios', 'SupportedArchitectures': archs,
            'LibraryPath': FRAMEWORK, 'BinaryPath': FRAMEWORK + '/zzt_qrcode',
        }
        if simulator:
            expected['SupportedPlatformVariant'] = 'simulator'
        elif 'SupportedPlatformVariant' in lib:
            raise InspectionError('Unexpected device platform variant')
        validate_fields(dict(lib, SupportedArchitectures=sorted(lib['SupportedArchitectures'])), expected)
        slices.append(expected)
    return slices


def compute_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def parse_checksum_file(path: Path, expected_filename=ARCHIVE) -> str:
    match = re.fullmatch(r'([0-9a-f]{64})  ' + re.escape(expected_filename) + r'\n?', path.read_text('ascii'))
    if not match:
        raise InspectionError(f'Invalid checksum file: {path}')
    return match[1]


def read_plist(path):
    if not path.is_file():
        raise InspectionError(f'Missing {path}')
    data = plistlib.loads(path.read_bytes())
    if not isinstance(data, dict):
        raise InspectionError(f'Expected plist dictionary in {path}')
    return data


def validate_privacy_manifest(plist_data):
    expected = {
        'NSPrivacyTracking': False,
        'NSPrivacyTrackingDomains': [],
        'NSPrivacyCollectedDataTypes': [],
        'NSPrivacyAccessedAPITypes': [],
    }
    if plist_data != expected or plist_data['NSPrivacyTracking'] is not False:
        raise InspectionError('PrivacyInfo.xcprivacy differs from the audited SDK privacy declarations')


def check_framework(root, *, expected_header=None, expected_modulemap=None, require_privacy_manifest=True, **expected):
    validate_framework_plist(read_plist(root / 'Info.plist'), **expected)
    if require_privacy_manifest:
        validate_privacy_manifest(read_plist(root / 'PrivacyInfo.xcprivacy'))
    binary = root / 'zzt_qrcode'
    if not binary.is_file():
        raise InspectionError(f'Missing {binary}')
    with binary.open('rb') as stream:
        if not stream.read(1):
            raise InspectionError(f'Empty {binary}')
    for name, reference in (('Headers/zzt_qrcode/qrcode.h', expected_header),
                            ('Modules/module.modulemap', expected_modulemap)):
        path = root / name
        if not path.is_file():
            raise InspectionError(f'Missing {path}')
        data = path.read_bytes()
        if not data or (reference is not None and data.replace(b'\r\n', b'\n') != reference.replace(b'\r\n', b'\n')):
            raise InspectionError(f'Unexpected contents of {path}')


def check_xcframework(root, **expected):
    if isinstance(root, Path):
        if root.is_symlink() or not root.is_dir():
            raise InspectionError(f'Expected XCFramework directory: {root}')
        seen = set()
        for entry in root.rglob('*'):
            key = entry.relative_to(root).as_posix().casefold()
            if (entry.is_symlink() or entry.name in ('.DS_Store', '__MACOSX')
                    or entry.name.startswith('._') or key in seen
                    or not (entry.is_file() or entry.is_dir())):
                raise InspectionError(f'Unexpected XCFramework entry: {entry}')
            seen.add(key)
    slices = validate_xcframework_plist(read_plist(root / 'Info.plist'))
    for item in slices:
        platform = 'iPhoneSimulator' if 'SupportedPlatformVariant' in item else 'iPhoneOS'
        check_framework(root / item['LibraryIdentifier'] / FRAMEWORK, expected_platform=platform, **expected)
    return slices


def validate_archive_zip(zip_path: Path, **expected):
    with zipfile.ZipFile(zip_path) as archive:
        seen = set()
        for entry in archive.infolist():
            name = entry.filename
            parts = name.rstrip('/').split('/')
            # Flat iOS bundles need no symlinks. Reject aliases before extraction on macOS.
            key = name.rstrip('/').casefold()
            if (not name.startswith(XCFRAMEWORK + '/') or '\\' in name or key in seen
                    or stat.S_ISLNK(entry.external_attr >> 16)
                    or any(p in ('', '.', '..', '__MACOSX', '.DS_Store') or p.startswith('._') for p in parts)):
                raise InspectionError(f'Unexpected ZIP member: {name}')
            seen.add(key)
        if not seen or archive.testzip() is not None:
            raise InspectionError('Empty or corrupt ZIP')
        return check_xcframework(zipfile.Path(archive) / XCFRAMEWORK, **expected)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    for name, check in [('check-framework', check_framework), ('check-xcframework', check_xcframework),
                        ('check-zip', validate_archive_zip), ('check-otool', validate_otool_load_commands),
                        ('check-symbols', validate_undefined_symbols)]:
        command = commands.add_parser(name)
        command.set_defaults(check=check)
        if name == 'check-symbols':
            continue
        if name == 'check-otool':
            command.add_argument('--arch', choices=('arm64', 'x86_64'), required=True)
        else:
            command.add_argument('path', type=Path)
            command.add_argument('--expected-version', required=True)
            command.add_argument('--expected-build', required=True)
        command.add_argument('--expected-min-os', default='13.0')
        if name in ('check-framework', 'check-otool'):
            command.add_argument('--expected-platform', choices=('iPhoneOS', 'iPhoneSimulator'), required=True)
    args = vars(parser.parse_args())
    check = args.pop('check')
    try:
        check(args.pop('path') if 'path' in args else sys.stdin.read(), **args)
    except (InspectionError, OSError, ValueError, KeyError, zipfile.BadZipFile, plistlib.InvalidFileException) as error:
        if os.environ.get('GITHUB_ACTIONS') == 'true':
            message = str(error).replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
            print(f'::error title=Framework inspection::{message}', file=sys.stderr)
        parser.error(str(error))


if __name__ == '__main__':
    main()
