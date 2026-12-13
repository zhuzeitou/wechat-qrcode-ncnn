"""Stage the external Swift consumer for a local package."""
import argparse
import json
from pathlib import Path
import re
import shutil
import sys

HERE = Path(__file__).resolve().parent
IOS = HERE.parents[1]
sys.path.insert(0, str(IOS / 'Distribution/Scripts'))
from distribution import render


def dependency(args):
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
    parser.add_argument('--mode', required=True, choices=('local', 'candidate'))
    parser.add_argument('--package-path', type=Path, required=True)
    parser.add_argument('--package-identity')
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
