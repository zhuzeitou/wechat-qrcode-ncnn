"""Map a SwiftPM release version to Apple bundle fields and repository tags."""
from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re


@dataclass(frozen=True)
class VersionInfo:
    sdk_version: str
    major: int
    minor: int
    patch: int
    prerelease: str | None
    framework_short_version: str
    framework_build_version: str
    is_prerelease: bool
    native_release_tag: str
    swiftpm_tag: str


NUMBER = r"(?:0|[1-9][0-9]*)"
FRAMEWORK_VERSION_RE = re.compile(rf"{NUMBER}\.{NUMBER}\.{NUMBER}")
IDENTIFIER = rf"(?:{NUMBER}|[0-9]*[a-zA-Z-][a-zA-Z0-9-]*)"
SEMVER_RE = re.compile(rf"({NUMBER})\.({NUMBER})\.({NUMBER})(?:-({IDENTIFIER}(?:\.{IDENTIFIER})*))?")
BUILD_VERSION_RE = re.compile(rf"[1-9][0-9]*(?:\.{NUMBER}){{0,2}}")
REPO_SLUG_RE = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")


def validate_repo_slug(slug: str) -> str:
    if not REPO_SLUG_RE.fullmatch(slug) or '..' in slug or '.' in slug.split('/'):
        raise ValueError('Expected a GitHub owner/repository')
    return slug


def parse_semver(version: str) -> tuple[int, int, int, str | None]:
    match = SEMVER_RE.fullmatch(version)
    if not match:
        raise ValueError('Expected MAJOR.MINOR.PATCH with optional prerelease, no v prefix or +metadata')
    return int(match[1]), int(match[2]), int(match[3]), match[4]


def validate_framework_version(version: str) -> str:
    if not FRAMEWORK_VERSION_RE.fullmatch(version):
        raise ValueError('Expected numeric MAJOR.MINOR.PATCH without v prefix or prerelease')
    return version


def validate_build_version(build: str) -> str:
    if not BUILD_VERSION_RE.fullmatch(build):
        raise ValueError('Expected 1-3 dot-separated build numbers starting with a positive integer')
    return build


def resolve_version(version: str, build: str) -> VersionInfo:
    major, minor, patch, prerelease = parse_semver(version)
    return VersionInfo(version, major, minor, patch, prerelease, f'{major}.{minor}.{patch}',
                       validate_build_version(build), prerelease is not None, f'ios-v{version}', version)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--version', required=True)
    parser.add_argument('--build', required=True)
    parser.add_argument('--github-output', type=Path)
    parser.add_argument('--format', choices=('json', 'shell'), default='json')
    args = parser.parse_args()
    try:
        data = asdict(resolve_version(args.version, args.build))
    except ValueError as error:
        parser.error(str(error))
    # All values are restricted to shell- and Actions-safe characters by fullmatch.
    values = dict(data, is_prerelease=str(data['is_prerelease']).lower())
    lines = ''.join(f'{key}={values[key]}\n' for key in (
        'sdk_version', 'framework_short_version', 'framework_build_version',
        'is_prerelease', 'native_release_tag', 'swiftpm_tag'))
    if args.github_output:
        with args.github_output.open('a', encoding='utf-8') as output:
            output.write(lines)
    if args.format == 'shell':
        print(lines, end='')
    else:
        print(json.dumps(data))


if __name__ == '__main__':
    main()
