#!/usr/bin/env python3
"""Check native-ui pins needed when updating a parent checkout between two revisions."""

import argparse
import subprocess
import tempfile


def git(*args, cwd=None):
    return subprocess.check_output(["git", *args], cwd=cwd, text=True).strip()


def check(previous, candidate):
    base, tip = (git("rev-parse", "--verify", "--end-of-options", rev + "^{commit}")
                 for rev in (previous, candidate))
    if git("rev-parse", "--is-shallow-repository") == "true":
        raise SystemExit("Use a full parent checkout to inspect historical pins.")
    rows = git("log", "--full-history", "-m", "--root", "--raw", "--no-abbrev",
               "--no-renames", "--format=", f"{base}..{tip}", "--", "native-ui")
    pins = {row.split()[3] for row in rows.splitlines()
            if row.startswith(":") and row.split()[1] == "160000"}
    for rev in (base, tip):
        entry = git("ls-tree", rev, "--", "native-ui").split()
        if entry and entry[0] == "160000":
            pins.add(entry[2])
    if not pins:
        return
    url = git("config", "--blob", tip + ":.gitmodules", "--get", "submodule.native-ui.url")
    with tempfile.TemporaryDirectory() as scratch:
        git("init", "--quiet", "--bare", scratch)
        result = subprocess.run(
            ["git", "fetch", "--quiet", "--no-tags", "--no-recurse-submodules",
             "--", url, *sorted(pins)], cwd=scratch, capture_output=True, text=True)
        if result.returncode:
            raise SystemExit(f"Cannot fetch required historical native-ui pins from {url} "
                             f"for {previous}..{candidate}. Preserve the parent gitlinks "
                             f"and restore any missing child commit.\n{result.stderr.strip()}")
    print(f"Fetched {len(pins)} distinct native-ui pins for {previous}..{candidate}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous")
    parser.add_argument("candidate")
    args = parser.parse_args()
    try:
        check(args.previous, args.candidate)
    except subprocess.CalledProcessError as error:
        raise SystemExit(error.returncode)
