"""Assemble a standalone local Swift package from an unpacked XCFramework."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess

from distribution import (METADATA_FILE, ROOT, SDK_DIR, commit_sha, git, ncnn_commit,
                          sdk_documents, sdk_files, sdk_metadata)
from framework_inspect import XCFRAMEWORK, InspectionError
from versioning import validate_build_version, validate_framework_version


def prepare(args):
    root, framework, output = args.repo_root, args.xcframework, args.output_dir
    if output.resolve().is_relative_to(framework.resolve()):
        raise ValueError('Output cannot be inside the input XCFramework')
    if output.is_symlink() or (output.exists() and any(output.iterdir())):
        raise ValueError('Use an empty output directory; refusing to overwrite SDK files')
    if args.min_ios_version != '13.0':
        raise ValueError('Minimum iOS version must match the Swift package (13.0)')
    version = validate_framework_version(args.framework_version)
    build = validate_build_version(args.framework_build_version)
    source = commit_sha(args.source_commit if args.source_commit is not None else git(root, 'rev-parse', 'HEAD'))
    ncnn = commit_sha(args.ncnn_commit) if args.ncnn_commit is not None else ncnn_commit(root)
    xcode = args.xcode_version
    if not xcode:
        xcode = subprocess.check_output(['xcodebuild', '-version'], text=True).strip() if shutil.which('xcodebuild') else 'unknown'
    metadata = sdk_metadata(root, framework, version, build, source, ncnn, xcode, args.run_id)
    files = sdk_files(root)
    documents = sdk_documents(root, version, build, source)

    package = output / SDK_DIR
    package.mkdir(parents=True)
    shutil.copytree(framework, package / 'Frameworks' / XCFRAMEWORK)
    for relative, path in files.items():
        (package / relative).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, package / relative)
    for relative, text in documents.items():
        (package / relative).write_text(text, encoding='utf-8')
    with (output / METADATA_FILE).open('x', encoding='utf-8') as stream:
        json.dump(metadata, stream, indent=2, sort_keys=True)
        stream.write('\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo-root', type=Path, default=ROOT)
    parser.add_argument('--xcframework', type=Path, required=True)
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--framework-version', required=True)
    parser.add_argument('--framework-build-version', required=True)
    parser.add_argument('--source-commit')
    parser.add_argument('--ncnn-commit')
    parser.add_argument('--xcode-version')
    parser.add_argument('--run-id', default=os.getenv('GITHUB_RUN_ID', ''))
    parser.add_argument('--min-ios-version', default='13.0')
    try:
        prepare(parser.parse_args())
    except (ValueError, InspectionError, OSError, KeyError, plistlib.InvalidFileException,
            subprocess.CalledProcessError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
