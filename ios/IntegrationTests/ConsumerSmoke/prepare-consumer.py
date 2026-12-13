"""Stage the same external Swift consumer for a local, candidate or tagged SDK."""
import argparse
import json
from pathlib import Path
import re
import shutil
import sys
from urllib.parse import urlsplit

HERE = Path(__file__).resolve().parent
IOS = HERE.parents[1]
sys.path.insert(0, str(IOS / 'Distribution/Scripts'))
from distribution import render
from versioning import parse_semver


def dependency(args):
    if args.mode == 'remote':
        if not args.package_url or not args.exact_version or args.package_path:
            raise ValueError('Remote mode requires --package-url and --exact-version, not --package-path')
        parse_semver(args.exact_version)
        url = args.package_url.rstrip('/')
        parts = urlsplit(url)
        if (not url.startswith('https://') or not parts.hostname or parts.username is not None
                or parts.query or parts.fragment or re.search(r'''[\s"'\\]''', args.package_url)):
            raise ValueError('Expected an HTTPS package URL')
        identity = parts.path.split('/')[-1].lower().removesuffix('.git')
        spec = f'.package(url: "{url}", exact: "{args.exact_version}")'
    else:
        if not args.package_path or args.package_url or args.exact_version:
            raise ValueError('Path dependencies require --package-path only')
        path = args.package_path.resolve()
        if not (path / 'Package.swift').is_file():
            raise ValueError(f'Missing Package.swift in {path}')
        identity = path.name.lower()
        name = ''
        if args.mode == 'local' and args.package_identity:
            identity = args.package_identity
            name = f'name: "{identity}", '
        spec = f'.package({name}path: {json.dumps(str(path), ensure_ascii=False)})'
    if not re.fullmatch(r'[a-zA-Z0-9_.-]+', identity) or identity in ('.', '..'):
        raise ValueError('Invalid package identity')
    if args.package_identity and args.package_identity != identity:
        raise ValueError(f'Expected package identity {identity}')
    return identity, spec


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', required=True, choices=('local', 'candidate', 'remote'))
    parser.add_argument('--package-path', type=Path)
    parser.add_argument('--package-identity')
    parser.add_argument('--package-url')
    parser.add_argument('--exact-version')
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--fixtures-dir', type=Path, default=IOS / 'Tests/ZZTQRCodeTests')
    args = parser.parse_args()
    try:
        identity, spec = dependency(args)
        manifest = render(HERE / 'Package.swift.template', PACKAGE_IDENTITY=identity, PACKAGE_DEPENDENCY=spec)
        out = args.output_dir
        out.mkdir(parents=True)
        for folder in ('Sources', 'Tests'):
            shutil.copytree(HERE / folder, out / folder)
        for filename in ('TestFixtures.swift', 'ImageTestFixtures.swift'):
            shutil.copyfile(args.fixtures_dir / filename, out / 'Tests/ConsumerSmokeTests' / filename)
        (out / 'Package.swift').write_text(manifest, encoding='utf-8')
    except (ValueError, OSError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
