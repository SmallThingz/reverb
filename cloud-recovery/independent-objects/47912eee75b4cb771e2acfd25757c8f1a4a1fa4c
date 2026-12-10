#!/usr/bin/env python3
"""Check historical UI submodule pins against the locators recorded with them."""

import argparse
from collections import defaultdict
from pathlib import Path
import subprocess
import tempfile


def git(*args, cwd=None):
    return subprocess.check_output(["git", *args], cwd=cwd, text=True).strip()


CHILDREN = ("native-ui", "native-components")
HISTORICAL_BUNDLE = "third_party/native-ui.bundle"


def module_urls(blob):
    config = git("config", "--null", "--blob", blob, "--list")
    entries = dict(item.split("\n", 1) for item in config.split("\0") if "\n" in item)
    urls = {}
    for key, path in entries.items():
        if key.startswith("submodule.") and key.endswith(".path") and path in CHILDREN:
            if path in urls:
                raise SystemExit(f"Ambiguous .gitmodules entries for {path}")
            urls[path] = entries.get(key[:-5] + ".url")
    return urls


def historical_pins(base, tip):
    groups = defaultdict(set)
    configs = {}
    # Inspect complete trees, including merged history. A URL-only change has
    # no gitlink diff, and a deleted child has no entry at the candidate tip.
    revisions = git("rev-list", f"{base}..{tip}").splitlines()
    for rev in dict.fromkeys([base, *revisions, tip]):
        rows = git("ls-tree", rev, "--", ".gitmodules", HISTORICAL_BUNDLE, *CHILDREN)
        entries = {}
        for row in rows.splitlines():
            metadata, path = row.split("\t", 1)
            mode, _, oid = metadata.split()
            entries[path] = (mode, oid)
        for child in CHILDREN:
            if child not in entries or entries[child][0] != "160000":
                continue
            if ".gitmodules" not in entries:
                raise SystemExit(f"{rev}: missing .gitmodules for {child}")
            config = entries[".gitmodules"][1]
            if config not in configs:
                configs[config] = module_urls(config)
            url = configs[config].get(child)
            if not url:
                raise SystemExit(f"{rev}: missing .gitmodules URL for {child}")
            bundle = None
            if url == HISTORICAL_BUNDLE:
                if entries.get(url, (None,))[0] != "100644":
                    raise SystemExit(f"{rev}: missing historical bundle {url} for {child}")
                bundle = entries[url][1]
            groups[child, url, bundle].add(entries[child][1])
    return groups


def check(previous, candidate):
    base, tip = (git("rev-parse", "--verify", "--end-of-options", rev + "^{commit}")
                 for rev in (previous, candidate))
    if git("rev-parse", "--is-shallow-repository") == "true":
        raise SystemExit("Use a full parent checkout to inspect historical pins.")
    for (child, url, bundle), pins in historical_pins(base, tip).items():
        # A fresh object store per locator prevents one remote masking a missing
        # pin on another, even when both advertise some of the same commits.
        with tempfile.TemporaryDirectory() as scratch:
            git("init", "--quiet", "--bare", scratch)
            if bundle:
                archive = Path(scratch) / "source.bundle"
                with archive.open("wb") as stream:
                    subprocess.run(["git", "cat-file", "blob", bundle], stdout=stream, check=True)
                command = ["git", "bundle", "unbundle", str(archive)]
            else:
                command = ["git", "fetch", "--quiet", "--no-tags", "--no-recurse-submodules",
                           "--", url, *sorted(pins)]
            result = subprocess.run(command, cwd=scratch, capture_output=True, text=True)
            if result.returncode:
                raise SystemExit(f"Cannot fetch required historical {child} pins from {url} "
                                 f"for {previous}..{candidate}.\n{result.stderr.strip()}")
            for pin in pins:
                kind = subprocess.run(["git", "cat-file", "-t", pin], cwd=scratch,
                                      capture_output=True, text=True)
                if kind.stdout.strip() != "commit":
                    raise SystemExit(f"Missing historical {child} commit {pin} from {url}")
        print(f"Fetched {len(pins)} distinct {child} pins from {url} for {previous}..{candidate}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous")
    parser.add_argument("candidate")
    args = parser.parse_args()
    try:
        check(args.previous, args.candidate)
    except subprocess.CalledProcessError as error:
        raise SystemExit(error.returncode)
