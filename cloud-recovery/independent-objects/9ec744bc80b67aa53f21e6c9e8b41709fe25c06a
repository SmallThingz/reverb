import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "check_fdroid_submodule.py"


class HistoricalPinTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name)
        self.env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                        GIT_ALLOW_PROTOCOL="file", TMPDIR=scratch.name)
        self.parent = self.repository("parent")

    def git(self, repo, *args):
        return subprocess.check_output(
            ["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.org", *args],
            cwd=repo, env=self.env, text=True).strip()

    def repository(self, name):
        repo = self.root / name
        self.git(self.root, "init", "-q", str(repo))
        return repo

    def commit(self, repo, message):
        self.git(repo, "commit", "-q", "--allow-empty", "-m", message)
        return self.git(repo, "rev-parse", "HEAD")

    def remote(self, repo, name):
        remote = self.root / name
        self.git(self.root, "clone", "-q", "--bare", repo.as_uri(), str(remote))
        return remote

    def locator(self, child, url):
        # The section name need not be the checkout path.
        key = f"submodule.fixture-{child}"
        self.git(self.parent, "config", "-f", ".gitmodules", key + ".path", child)
        self.git(self.parent, "config", "-f", ".gitmodules", key + ".url", url)
        self.git(self.parent, "add", ".gitmodules")

    def pin(self, child, commit):
        self.git(self.parent, "update-index", "--add", "--cacheinfo", f"160000,{commit},{child}")

    def preflight(self, base, missing=None, child=None):
        result = subprocess.run([sys.executable, SCRIPT, base, "HEAD"], cwd=self.parent,
                                env=self.env, text=True, capture_output=True)
        if missing:
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(f"historical {child} pins", result.stderr)
            self.assertIn(missing, result.stderr)
        else:
            self.assertEqual(result.returncode, 0, result.stderr)
        return result

    def middle_pin(self, child, base=None):
        source = self.repository("child")
        first = self.commit(source, "first")
        last = self.commit(source, "last")
        remote = self.remote(source, "remote.git")
        # The archived line forked from first. The last pin cannot supply it.
        self.git(source, "checkout", "-q", "--detach", first)
        middle = self.commit(source, "historical")
        self.locator(child, remote.as_uri())
        self.pin(child, first)
        first_parent = self.commit(self.parent, "first pin")
        if base is None:
            base = first_parent
        self.pin(child, middle)
        self.commit(self.parent, "historical pin")
        self.pin(child, last)
        self.commit(self.parent, "last pin")
        self.preflight(base, middle, child)
        self.git(remote, "fetch", "-q", source.as_uri(), "HEAD:refs/heads/archive")
        green = self.preflight(base)
        self.assertIn(f"Fetched 3 distinct {child} pins", green.stdout)

    def test_missing_middle_pin_then_restored(self):
        self.middle_pin("native-ui")

    def test_added_components_missing_middle_pin_then_restored(self):
        ui = self.repository("ui")
        self.pin("native-ui", self.commit(ui, "unchanged UI"))
        self.locator("native-ui", ui.as_uri())
        base = self.commit(self.parent, "UI only")
        self.middle_pin("native-components", base)

    def test_disjoint_remotes_and_url_only_transition(self):
        kotlin = self.repository("kotlin")
        old = self.commit(kotlin, "Kotlin UI")
        rust = self.repository("rust")
        new = self.commit(rust, "Rust UI")
        self.locator("native-ui", kotlin.as_uri())
        self.pin("native-ui", old)
        base = self.commit(self.parent, "Kotlin gitlink")
        # This intermediate revision still needs the old SHA at the new URL.
        self.locator("native-ui", rust.as_uri())
        self.commit(self.parent, "change only the URL")
        self.pin("native-ui", new)
        self.commit(self.parent, "Rust gitlink")
        red = self.preflight(base, old, "native-ui")
        self.assertIn(rust.as_uri(), red.stderr)
        self.git(rust, "fetch", "-q", kotlin.as_uri(), "HEAD:refs/heads/archive")
        green = self.preflight(base)
        self.assertIn(f"1 distinct native-ui pins from {kotlin.as_uri()}", green.stdout)
        self.assertIn(f"2 distinct native-ui pins from {rust.as_uri()}", green.stdout)

    def test_removed_bundle_read_from_historical_tree(self):
        source = self.repository("bundled")
        self.pin("native-ui", self.commit(source, "bundle only"))
        relative = "third_party/native-ui.bundle"
        archive = self.parent / relative
        archive.parent.mkdir()
        self.git(source, "bundle", "create", str(archive), "HEAD")
        self.git(self.parent, "add", relative)
        self.locator("native-ui", relative)
        base = self.commit(self.parent, "bundled UI")
        rust = self.repository("rust")
        self.pin("native-ui", self.commit(rust, "independent Rust UI"))
        self.locator("native-ui", rust.as_uri())
        self.git(self.parent, "rm", "-q", relative)
        self.commit(self.parent, "replace bundle with Rust remote")
        self.preflight(base)
        self.assertFalse(archive.exists())


if __name__ == "__main__":
    unittest.main()
