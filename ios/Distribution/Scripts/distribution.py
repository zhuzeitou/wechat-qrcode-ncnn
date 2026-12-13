"""Provenance and paths shared by distribution generation and verification."""
from pathlib import Path
import re
import subprocess

from framework_inspect import ARCHIVE, check_xcframework, compute_sha256

ROOT = Path(__file__).resolve().parents[3]
SOURCE_REPO = 'zhuzeitou/wechat-qrcode-ncnn'
DISTRIBUTION_REPO = SOURCE_REPO + '-swift'
SOURCES = Path('Sources/ZZTQRCode')
SDK_DIR = 'ZZTQRCode'
METADATA_FILE = 'sdk-metadata.json'


def slice_binary_checksums(xcframework_root: Path, slices: list[dict]) -> dict[str, str]:
    return {item['LibraryIdentifier']: compute_sha256(xcframework_root / item['LibraryIdentifier'] / item['BinaryPath'])
            for item in slices}


def sdk_metadata(root, framework, version, build, source, ncnn, xcode, run_id):
    slices = check_xcframework(
        framework, expected_version=version, expected_build=build, expected_min_os='13.0',
        expected_header=(root / 'core/include/zzt_qrcode/qrcode.h').read_bytes(),
        expected_modulemap=(root / 'core/ios/module.modulemap').read_bytes())
    return {
        'schema_version': 1, 'framework_version': version, 'framework_build_version': build,
        'minimum_ios_version': '13.0', 'swift_tools_version': '5.9',
        'package_name': SDK_DIR, 'product_name': SDK_DIR, 'native_module_name': 'zzt_qrcode',
        'source_commit': source, 'ncnn_commit': ncnn, 'supported_slices': slices,
        'binary_sha256': slice_binary_checksums(framework, slices),
        'third_party_notices_sha256': compute_sha256(root / 'ios/Distribution/THIRD_PARTY_NOTICES'),
        'privacy_manifest_present': True, 'xcode_version': xcode, 'github_run_id': run_id,
    }


def sdk_files(root):
    files = {path: root / 'ios' / path for path in swift_sources(root / 'ios')}
    for path in (root / 'LICENSE', root / 'ios/Distribution/THIRD_PARTY_NOTICES'):
        if not path.read_bytes().strip():
            raise ValueError(f'Empty {path}')
        files[Path(path.name)] = path
    return files


def sdk_documents(root, version, build, source):
    templates = root / 'ios/Distribution/Templates'
    return {
        Path('Package.swift'): render(templates / 'Package.swift.template'),
        Path('README.md'): render(templates / 'README.md.template', FRAMEWORK_VERSION=version,
                                  FRAMEWORK_BUILD_VERSION=build, SOURCE_COMMIT=source),
    }


def git(root, *args):
    return subprocess.check_output(['git', *args], cwd=root, text=True).strip()


def commit_sha(value):
    if not re.fullmatch('[a-f0-9]{40}', value):
        raise ValueError('Expected a full lowercase Git commit SHA')
    return value


def ncnn_commit(root):
    entry = git(root, 'ls-tree', 'HEAD', '--', 'core/third_party/ncnn').split()
    if entry[:2] != ['160000', 'commit']:
        raise ValueError('Missing ncnn gitlink')
    return commit_sha(entry[2])


def archive_url(repo, version):
    return f'https://github.com/{repo}/releases/download/{version.native_release_tag}/{ARCHIVE}'


def render(template, **values):
    text = template.read_text(encoding='utf-8')
    for name, value in values.items():
        text = text.replace(f'@@{name}@@', value)
    if '@@' in text:
        raise ValueError(f'Unresolved template field in {template}')
    return text


def swift_sources(root):
    sources = root / SOURCES
    if sources.is_symlink():
        raise ValueError(f'Unexpected symlink: {sources}')
    files = []
    for path in sources.rglob('*'):
        if path.is_symlink() or (not path.is_dir() and path.suffix != '.swift'):
            raise ValueError(f'Unexpected SDK source: {path}')
        if path.is_file():
            files.append(path.relative_to(root))
    if not files:
        raise ValueError(f'No Swift sources under {sources}')
    return files
