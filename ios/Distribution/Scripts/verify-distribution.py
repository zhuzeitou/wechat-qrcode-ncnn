"""Verify the distribution against its checkout before consuming the exact ZIP offline."""
import argparse
import json
from pathlib import Path
import plistlib
import shutil
import subprocess
import tempfile
import zipfile

from distribution import (ROOT, SOURCE_REPO, DISTRIBUTION_REPO, SOURCES, archive_url,
                          commit_sha, ncnn_commit, render, swift_sources)
from framework_inspect import (ARCHIVE, XCFRAMEWORK, FRAMEWORK, InspectionError, compute_sha256,
                               parse_checksum_file, validate_archive_zip)
from versioning import resolve_version, validate_repo_slug


class VerificationError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise VerificationError(message)


def compare_package_dumps(local_dump, dist_dump, expected_url, expected_checksum):
    def tools(data):
        version = data['toolsVersion']
        if isinstance(version, dict):
            version = version['_version']
        return version.removesuffix('.0') if version.count('.') == 2 else version

    require(tools(local_dump) == tools(dist_dump) == '5.9', 'Unexpected Swift tools version')
    require(dist_dump['name'] == 'ZZTQRCode' and dist_dump['dependencies'] == [], 'Unexpected package or dependencies')
    for key in ('name', 'platforms', 'products', 'dependencies', 'swiftLanguageVersions'):
        require(local_dump.get(key) == dist_dump.get(key), f'Swift package differs: {key}')

    def targets(data, remote):
        result = {}
        for item in data['targets']:
            if item['type'] == 'test':
                require(not remote, 'Distribution includes a test target')
                continue
            target = item.copy()
            name = target['name']
            require(name not in result, f'Duplicate target: {name}')
            if name == 'zzt_qrcode':
                require(target['type'] == 'binary', 'Expected native binary target')
                location = tuple(target.pop(k, None) for k in ('path', 'url', 'checksum'))
                expected = (None, expected_url, expected_checksum) if remote else ('Frameworks/' + XCFRAMEWORK, None, None)
                require(location == expected, 'Unexpected binary target location or checksum')
            result[name] = target
        require(set(result) == {'ZZTQRCode', 'zzt_qrcode'}, 'Unexpected SDK target set')
        return result

    require(targets(local_dump, False) == targets(dist_dump, True), 'SDK target definitions differ')


def check_files(root, output):
    package = output / 'package'
    notices = root / 'ios/Distribution/THIRD_PARTY_NOTICES'
    files = {path: root / 'ios' / path for path in swift_sources(root / 'ios')}
    files[Path('LICENSE')] = root / 'LICENSE'
    files[Path(notices.name)] = notices
    allowed = set(files) | {Path('Package.swift'), Path('README.md')}
    directories = {parent for path in allowed for parent in path.parents}
    require(not package.is_symlink(), 'Unexpected package symlink')
    for path in package.rglob('*'):
        relative = path.relative_to(package)
        require(not path.is_symlink() and relative in (directories if path.is_dir() else allowed),
                f'Unexpected distribution entry: {relative}')
    for relative, reference in files.items():
        require((package / relative).read_bytes() == reference.read_bytes(), f'Changed {relative}')
    require(notices.read_bytes().strip() and notices.read_bytes() == (output / notices.name).read_bytes(),
            'Missing or changed release notices')
    readme = (package / 'README.md').read_text(encoding='utf-8')
    require(readme.strip() and '@@' not in readme, 'Incomplete distribution README')


def check_manifest(root, output, url, checksum, require_swift):
    package = output / 'package'
    manifest = (package / 'Package.swift').read_text(encoding='utf-8')
    # A manifest is executable Swift. Compare before asking SwiftPM to evaluate it.
    expected = render(root / 'ios/Distribution/Package.swift.template', BINARY_URL=url, BINARY_CHECKSUM=checksum)
    require(manifest == expected, 'Distribution manifest does not match the release URL, checksum or template')
    header = '// swift-tools-version: 5.9'
    for text in (manifest, (root / 'ios/Package.swift').read_text(encoding='utf-8')):
        require(text.splitlines()[0] == header, 'Expected Swift tools 5.9')
    if not shutil.which('swift'):
        require(not require_swift, 'SwiftPM required but not found')
        return manifest
    actual = subprocess.check_output(['swift', 'package', 'compute-checksum', output / ARCHIVE], text=True).strip()
    require(actual == checksum, 'SwiftPM checksum mismatch')

    def dump(path):
        with tempfile.TemporaryDirectory() as scratch:
            return json.loads(subprocess.check_output([
                'swift', 'package', '--package-path', path, '--scratch-path', scratch, 'dump-package']))

    compare_package_dumps(dump(root / 'ios'), dump(package), url, checksum)
    return manifest


def stage_candidate(output, destination, manifest):
    # Only the binary target changes. Leave the publishable package untouched.
    start = manifest.index('.binaryTarget(')
    end = manifest.index(')', start) + 1
    binary = f'.binaryTarget(name: "zzt_qrcode", path: "{XCFRAMEWORK}")'
    destination.mkdir(parents=True)
    with zipfile.ZipFile(output / ARCHIVE) as archive:
        archive.extractall(destination)
    for executable in (destination / XCFRAMEWORK).glob(f'*/{FRAMEWORK}/zzt_qrcode'):
        executable.chmod(0o755)
    shutil.copytree(output / 'package' / SOURCES, destination / SOURCES)
    (destination / 'Package.swift').write_text(manifest[:start] + binary + manifest[end:], encoding='utf-8')


def verify(args):
    root, output = args.repo_root, args.distribution_dir
    archive = output / ARCHIVE
    metadata = json.loads((output / 'release-metadata.json').read_text(encoding='utf-8'))
    build = args.expected_build_version if args.expected_build_version is not None else metadata['framework_build_version']
    version = resolve_version(args.expected_sdk_version, build)
    source = validate_repo_slug(args.expected_source_repo)
    url = archive_url(source, version)
    checksum = parse_checksum_file(output / (ARCHIVE + '.sha256'))
    require(checksum == compute_sha256(archive), 'ZIP checksum mismatch')
    slices = validate_archive_zip(archive, expected_version=version.framework_short_version,
                                  expected_build=build, expected_min_os='13.0', require_privacy_manifest=True,
                                  expected_header=(root / 'core/include/zzt_qrcode/qrcode.h').read_bytes(),
                                  expected_modulemap=(root / 'core/ios/module.modulemap').read_bytes())
    expected = {
        'schema_version': 1, 'sdk_version': version.sdk_version, 'is_prerelease': version.is_prerelease,
        'framework_short_version': version.framework_short_version, 'framework_build_version': build,
        'minimum_ios_version': '13.0', 'swift_tools_version': '5.9', 'package_name': 'ZZTQRCode',
        'product_name': 'ZZTQRCode', 'native_module_name': 'zzt_qrcode', 'source_repository': source,
        'distribution_repository': validate_repo_slug(args.expected_distribution_repo),
        'native_release_tag': version.native_release_tag, 'swiftpm_tag': version.swiftpm_tag,
        'archive_name': ARCHIVE, 'archive_url': url, 'archive_sha256': checksum,
        'archive_size_bytes': archive.stat().st_size, 'supported_slices': slices,
        'privacy_manifest_present': True,
        'third_party_notices_sha256': compute_sha256(root / 'ios/Distribution/THIRD_PARTY_NOTICES'),
    }
    for key in ('source_commit', 'ncnn_commit'):
        commit_sha(metadata[key])
    if args.expected_source_commit is not None:
        expected['source_commit'] = commit_sha(args.expected_source_commit)
    if args.expected_ncnn_commit is not None:
        expected['ncnn_commit'] = commit_sha(args.expected_ncnn_commit)
    elif not args.skip_git_check and (root / '.git').exists():
        expected['ncnn_commit'] = ncnn_commit(root)
    for key, value in expected.items():
        require(type(metadata.get(key)) is type(value) and metadata[key] == value, f'Metadata mismatch: {key}')
    require(isinstance(metadata.get('dry_run'), bool) and isinstance(metadata.get('github_run_id'), str)
            and isinstance(metadata.get('xcode_version'), str) and metadata['xcode_version'], 'Invalid build provenance')
    check_files(root, output)
    manifest = check_manifest(root, output, url, checksum, args.require_swift_dump)
    if args.stage_candidate:
        stage_candidate(output, args.stage_candidate, manifest)
    print(f'Verified {version.sdk_version} (build {build}): {checksum}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution-dir', type=Path, required=True)
    parser.add_argument('--repo-root', type=Path, default=ROOT)
    parser.add_argument('--expected-sdk-version', required=True)
    parser.add_argument('--expected-build-version')
    parser.add_argument('--expected-source-commit')
    parser.add_argument('--expected-ncnn-commit')
    parser.add_argument('--expected-source-repo', default=SOURCE_REPO)
    parser.add_argument('--expected-distribution-repo', default=DISTRIBUTION_REPO)
    parser.add_argument('--skip-git-check', action='store_true')
    parser.add_argument('--require-swift-dump', action='store_true')
    parser.add_argument('--stage-candidate', type=Path)
    try:
        verify(parser.parse_args())
    except (VerificationError, InspectionError, OSError, ValueError, KeyError, zipfile.BadZipFile,
            plistlib.InvalidFileException, subprocess.CalledProcessError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
