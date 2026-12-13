"""Provenance and paths shared by distribution generation and verification."""
from pathlib import Path
import re
import subprocess

from framework_inspect import ARCHIVE

ROOT = Path(__file__).resolve().parents[3]
SOURCE_REPO = 'zhuzeitou/wechat-qrcode-ncnn'
DISTRIBUTION_REPO = SOURCE_REPO + '-swift'
SOURCES = Path('Sources/ZZTQRCode')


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
