#!/usr/bin/env python3
"""Initialize or verify Reverb's pinned Rust UI submodules."""
import argparse
import json
import re
import subprocess
import sys
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent
MODULES = ('native-ui', 'native-components')


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def git(*arguments, cwd=ROOT):
    result = subprocess.run(['git', *arguments], cwd=cwd, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or 'Git command failed')
    return result.stdout.strip()


def index_pin(name):
    entry = git('ls-files', '--stage', '--', name)
    match = re.fullmatch(r'160000 ([0-9a-f]+) 0\t' + re.escape(name), entry)
    require(match, f'{name} requires a staged Git submodule pin')
    return match.group(1)


def check_child(name, commit):
    path = ROOT / name
    require(not path.is_symlink(), f'{name} must not be a symlink')
    require(path.is_dir() and (path / '.git').exists()
            and Path(git('rev-parse', '--show-toplevel', cwd=path)).resolve() == path,
            f'{name} is not an independent Git checkout')
    require(git('rev-parse', 'HEAD', cwd=path) == commit,
            f'{name} points at another commit; existing work was preserved')
    require(not git('status', '--porcelain=v1', '--untracked-files=all',
                    '--ignore-submodules=none', cwd=path),
            f'{name} contains local changes; existing work was preserved')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Verify without initializing a checkout')
    args = parser.parse_args()
    require((ROOT / '.git').exists() and Path(git('rev-parse', '--show-toplevel')).resolve() == ROOT,
            'Run bootstrap in a Reverb Git checkout')
    pins = {name: index_pin(name) for name in MODULES}
    missing = []
    for name, commit in pins.items():
        path = ROOT / name
        require(not path.is_symlink(), f'{name} must not be a symlink')
        if not path.exists() or (path.is_dir() and not any(path.iterdir())):
            missing.append(name)
        else:
            check_child(name, commit)

    if missing:
        require(not args.check, f'{", ".join(missing)} missing; run bootstrap without --check')
        git('submodule', 'update', '--init', '--checkout', '--', *missing)
        for name in missing:
            check_child(name, pins[name])
    print(json.dumps({'status': 'ready', 'commits': pins, 'initialized': missing}))


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, RuntimeError) as error:
        print(f'native-ui: {error}', file=sys.stderr)
        sys.exit(1)
