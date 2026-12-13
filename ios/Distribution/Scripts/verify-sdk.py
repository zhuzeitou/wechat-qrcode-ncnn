"""Verify a downloaded Swift SDK against the checkout before evaluating its manifest."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import tempfile

from distribution import (METADATA_FILE, ROOT, SDK_DIR, commit_sha, ncnn_commit,
                          sdk_documents, sdk_files, sdk_metadata)
from framework_inspect import XCFRAMEWORK, InspectionError
from versioning import validate_build_version, validate_framework_version


class VerificationError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise VerificationError(message)


def compare_package_dumps(local_dump, sdk_dump):
    def tools(data):
        version = data['toolsVersion']
        if isinstance(version, dict):
            version = version['_version']
        return version.removesuffix('.0') if version.count('.') == 2 else version

    require(tools(local_dump) == tools(sdk_dump) == '5.9', 'Expected Swift tools 5.9')
    require(sdk_dump['name'] == SDK_DIR and sdk_dump['dependencies'] == [], 'Unexpected package or dependencies')
    for key in ('name', 'platforms', 'products', 'dependencies', 'swiftLanguageVersions'):
        require(local_dump.get(key) == sdk_dump.get(key), f'Swift package differs: {key}')

    def targets(data, allow_tests):
        result = {}
        for item in data['targets']:
            if item['type'] == 'test':
                require(allow_tests, 'SDK includes a test target')
                continue
            name = item['name']
            require(name not in result, f'Duplicate target: {name}')
            if name == 'zzt_qrcode':
                require(item['type'] == 'binary' and item.get('path') == 'Frameworks/' + XCFRAMEWORK
                        and item.get('url') is None and item.get('checksum') is None,
                        'Expected the bundled XCFramework')
            result[name] = item
        require(set(result) == {SDK_DIR, 'zzt_qrcode'}, 'Unexpected SDK targets')
        return result

    require(targets(local_dump, True) == targets(sdk_dump, False), 'SDK target definitions differ')


def dump_package(path):
    with tempfile.TemporaryDirectory() as scratch:
        return json.loads(subprocess.check_output([
            'swift', 'package', '--package-path', path, '--scratch-path', scratch, 'dump-package']))


def check_package(root, package, version, build, source):
    files = sdk_files(root)
    documents = sdk_documents(root, version, build, source)
    allowed = files.keys() | documents.keys()
    framework = Path('Frameworks') / XCFRAMEWORK
    directories = {parent for path in allowed for parent in path.parents} | {framework.parent, framework}
    # The framework subtree is inspected separately, including symlinks and path aliases.
    for folder, dirs, names in os.walk(package):
        parent = Path(folder).relative_to(package)
        for name in dirs:
            path = parent / name
            require(path in directories and not (package / path).is_symlink(), f'Unexpected SDK directory: {path}')
        if parent == framework.parent and XCFRAMEWORK in dirs:
            dirs.remove(XCFRAMEWORK)
        for name in names:
            path = parent / name
            require(path in allowed and not (package / path).is_symlink() and (package / path).is_file(),
                    f'Unexpected SDK file: {path}')
    for path, reference in files.items():
        require((package / path).read_bytes() == reference.read_bytes(), f'Changed {path}')
    for path, text in documents.items():
        require((package / path).read_text(encoding='utf-8') == text, f'Changed {path}')
    header = '// swift-tools-version: 5.9'
    require(documents[Path('Package.swift')].splitlines()[0] == header
            and (root / 'ios/Package.swift').read_text(encoding='utf-8').splitlines()[0] == header,
            'Expected Swift tools 5.9')


def verify(args):
    root, output = args.repo_root, args.sdk_dir
    package, sidecar = output / SDK_DIR, output / METADATA_FILE
    require(not output.is_symlink() and output.is_dir() and {p.name for p in output.iterdir()} == {SDK_DIR, METADATA_FILE}
            and not package.is_symlink() and package.is_dir() and not sidecar.is_symlink() and sidecar.is_file(),
            'Expected only the SDK package and metadata')
    metadata = json.loads(sidecar.read_bytes())
    require(isinstance(metadata, dict), 'Expected SDK metadata object')
    for key in ('framework_build_version', 'source_commit', 'ncnn_commit', 'xcode_version', 'github_run_id'):
        require(isinstance(metadata.get(key), str), f'Invalid metadata: {key}')
    require(metadata['xcode_version'].strip(), 'Missing Xcode version')
    version = validate_framework_version(args.expected_framework_version)
    build = validate_build_version(args.expected_build_version if args.expected_build_version is not None
                                   else metadata['framework_build_version'])
    source = commit_sha(args.expected_source_commit if args.expected_source_commit is not None else metadata['source_commit'])
    ncnn = args.expected_ncnn_commit
    if ncnn is None:
        ncnn = ncnn_commit(root) if not args.skip_git_check and (root / '.git').exists() else metadata['ncnn_commit']
    check_package(root, package, version, build, source)
    expected = sdk_metadata(root, package / 'Frameworks' / XCFRAMEWORK, version, build, source,
                            commit_sha(ncnn), metadata['xcode_version'], metadata['github_run_id'])
    require(metadata.keys() == expected.keys(), 'Unexpected metadata fields')
    for key, value in expected.items():
        require(type(metadata[key]) is type(value) and metadata[key] == value, f'Metadata mismatch: {key}')

    # Package.swift is executable. Never run SwiftPM until the artifact matches the checkout.
    if shutil.which('swift'):
        compare_package_dumps(dump_package(root / 'ios'), dump_package(package))
    else:
        require(not args.require_swift_dump, 'SwiftPM required but not found')
    hashes = ' '.join(f'{name}={digest[:12]}' for name, digest in expected['binary_sha256'].items())
    print(f'Verified {SDK_DIR} {version} (build {build}): {hashes}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk-dir', type=Path, required=True)
    parser.add_argument('--repo-root', type=Path, default=ROOT)
    parser.add_argument('--expected-framework-version', required=True)
    parser.add_argument('--expected-build-version')
    parser.add_argument('--expected-source-commit')
    parser.add_argument('--expected-ncnn-commit')
    parser.add_argument('--skip-git-check', action='store_true')
    parser.add_argument('--require-swift-dump', action='store_true')
    try:
        verify(parser.parse_args())
    except (VerificationError, InspectionError, OSError, ValueError, KeyError,
            plistlib.InvalidFileException, subprocess.CalledProcessError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
