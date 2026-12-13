"""Validate the numeric version and build fields of an iOS framework."""
from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re


@dataclass(frozen=True)
class VersionInfo:
    framework_version: str
    framework_build_version: str


NUMBER = r"(?:0|[1-9][0-9]*)"
FRAMEWORK_VERSION_RE = re.compile(rf"{NUMBER}\.{NUMBER}\.{NUMBER}")
BUILD_VERSION_RE = re.compile(rf"[1-9][0-9]*(?:\.{NUMBER}){{0,2}}")


def validate_framework_version(version: str) -> str:
    if not FRAMEWORK_VERSION_RE.fullmatch(version):
        raise ValueError('Expected numeric MAJOR.MINOR.PATCH without v prefix or prerelease')
    return version


def validate_build_version(build: str) -> str:
    if not BUILD_VERSION_RE.fullmatch(build):
        raise ValueError('Expected 1-3 dot-separated build numbers starting with a positive integer')
    return build


def resolve_version(version: str, build: str) -> VersionInfo:
    return VersionInfo(validate_framework_version(version), validate_build_version(build))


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
    lines = ''.join(f'{key}={value}\n' for key, value in data.items())
    if args.github_output:
        with args.github_output.open('a', encoding='utf-8') as output:
            output.write(lines)
    if args.format == 'shell':
        print(lines, end='')
    else:
        print(json.dumps(data))


if __name__ == '__main__':
    main()
