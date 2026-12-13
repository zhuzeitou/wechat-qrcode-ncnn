"""Generate a standalone Swift package without rebuilding the native archive."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess

from distribution import (ROOT, SOURCE_REPO, DISTRIBUTION_REPO, archive_url, commit_sha,
                          git, ncnn_commit, render, swift_sources)
from framework_inspect import (ARCHIVE, InspectionError, compute_sha256, parse_checksum_file,
                               validate_archive_zip)
from versioning import resolve_version, validate_repo_slug


def prepare(args):
    root, archive, output = args.repo_root, args.archive_zip, args.output_dir
    version = resolve_version(args.sdk_version, args.framework_build_version)
    source = validate_repo_slug(args.source_repo)
    mirror = validate_repo_slug(args.distribution_repo)
    commit = commit_sha(args.source_commit if args.source_commit is not None else git(root, 'rev-parse', 'HEAD'))
    ncnn = commit_sha(args.ncnn_commit) if args.ncnn_commit is not None else ncnn_commit(root)
    xcode = args.xcode_version
    if not xcode:
        xcode = subprocess.check_output(['xcodebuild', '-version'], text=True).strip() if shutil.which('xcodebuild') else 'unknown'
    if args.min_ios_version != '13.0':
        raise ValueError('Minimum iOS version must match the Swift package (13.0)')
    slices = validate_archive_zip(archive, expected_version=version.framework_short_version,
                                  expected_build=version.framework_build_version, expected_min_os=args.min_ios_version)
    checksum = compute_sha256(archive)
    if args.checksum_file and parse_checksum_file(args.checksum_file) != checksum:
        raise ValueError('Checksum does not match the input archive')
    url = archive_url(source, version)
    templates = root / 'ios/Distribution'
    manifest = render(templates / 'Package.swift.template', BINARY_URL=url, BINARY_CHECKSUM=checksum)
    requirement = 'exact' if version.is_prerelease else 'from'
    readme = render(templates / 'README.md.template', BINARY_URL=url, BINARY_CHECKSUM=checksum,
                    SDK_VERSION=version.sdk_version, SOURCE_REPO=source, DISTRIBUTION_REPO=mirror,
                    PACKAGE_IDENTITY=mirror.split('/')[1].lower(), SOURCE_COMMIT=commit,
                    NATIVE_RELEASE_TAG=version.native_release_tag,
                    DEPENDENCY_REQUIREMENT=f'{requirement}: "{version.sdk_version}"')
    sources = swift_sources(root / 'ios')
    notices = templates / 'THIRD_PARTY_NOTICES'
    if not notices.read_bytes().strip():
        raise ValueError('Empty third-party notices')
    package = output / 'package'
    # Do not merge with a stale preview or remove files supplied by the caller.
    package.mkdir(parents=True)
    if archive.resolve() != (output / ARCHIVE).resolve():
        with archive.open('rb') as src, (output / ARCHIVE).open('xb') as dest:
            shutil.copyfileobj(src, dest)
    sidecar = output / (ARCHIVE + '.sha256')
    if sidecar.exists():
        if parse_checksum_file(sidecar) != checksum:
            raise ValueError('Existing checksum differs from the input archive')
    else:
        sidecar.write_text(f'{checksum}  {ARCHIVE}\n', encoding='ascii')
    for path in sources:
        (package / path).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(root / 'ios' / path, package / path)
    shutil.copyfile(root / 'LICENSE', package / 'LICENSE')
    shutil.copyfile(notices, output / notices.name)
    shutil.copyfile(notices, package / notices.name)
    (package / 'Package.swift').write_text(manifest, encoding='utf-8')
    (package / 'README.md').write_text(readme, encoding='utf-8')
    metadata = {
        'schema_version': 1, 'sdk_version': version.sdk_version, 'is_prerelease': version.is_prerelease,
        'framework_short_version': version.framework_short_version,
        'framework_build_version': version.framework_build_version,
        'minimum_ios_version': args.min_ios_version, 'swift_tools_version': '5.9',
        'package_name': 'ZZTQRCode', 'product_name': 'ZZTQRCode', 'native_module_name': 'zzt_qrcode',
        'source_repository': source, 'distribution_repository': mirror,
        'third_party_notices_sha256': compute_sha256(notices), 'privacy_manifest_present': True,
        'native_release_tag': version.native_release_tag, 'swiftpm_tag': version.swiftpm_tag,
        'source_commit': commit, 'ncnn_commit': ncnn, 'archive_name': ARCHIVE,
        'archive_url': url, 'archive_sha256': checksum, 'archive_size_bytes': archive.stat().st_size,
        'supported_slices': slices, 'xcode_version': xcode, 'github_run_id': args.run_id, 'dry_run': args.dry_run,
    }
    (output / 'release-metadata.json').write_text(json.dumps(metadata, indent=2, sort_keys=True) + '\n', encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo-root', type=Path, default=ROOT)
    parser.add_argument('--archive-zip', type=Path, required=True)
    parser.add_argument('--checksum-file', type=Path)
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--sdk-version', required=True)
    parser.add_argument('--framework-build-version', required=True)
    parser.add_argument('--source-repo', default=SOURCE_REPO)
    parser.add_argument('--distribution-repo', default=DISTRIBUTION_REPO)
    parser.add_argument('--source-commit')
    parser.add_argument('--ncnn-commit')
    parser.add_argument('--xcode-version')
    parser.add_argument('--run-id', default=os.getenv('GITHUB_RUN_ID', ''))
    parser.add_argument('--min-ios-version', default='13.0')
    parser.add_argument('--dry-run', action='store_true')
    try:
        prepare(parser.parse_args())
    except (ValueError, InspectionError, OSError, subprocess.CalledProcessError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
