import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "check_fdroid_submodule.py"


class HistoricalPinTest(unittest.TestCase):
    def test_missing_middle_pin_then_restored(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            child, remote, parent = (root / name for name in ("child", "remote.git", "parent"))
            env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                       GIT_ALLOW_PROTOCOL="file", TMPDIR=scratch)

            def git(repo, *args):
                return subprocess.check_output(
                    ["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.org",
                     *args], cwd=repo, env=env, text=True).strip()

            git(root, "init", "-q", str(child))
            git(child, "commit", "-q", "--allow-empty", "-m", "first")
            first = git(child, "rev-parse", "HEAD")
            git(child, "commit", "-q", "--allow-empty", "-m", "last")
            last = git(child, "rev-parse", "HEAD")
            git(root, "clone", "-q", "--bare", child.as_uri(), str(remote))

            # The archived line forked from first. The last pin cannot supply it.
            git(child, "checkout", "-q", "--detach", first)
            git(child, "commit", "-q", "--allow-empty", "-m", "historical")
            middle = git(child, "rev-parse", "HEAD")

            git(root, "init", "-q", str(parent))
            git(parent, "config", "-f", ".gitmodules", "submodule.native-ui.path", "native-ui")
            git(parent, "config", "-f", ".gitmodules", "submodule.native-ui.url", remote.as_uri())
            git(parent, "add", ".gitmodules")
            for pin in (first, middle, last):
                git(parent, "update-index", "--add", "--cacheinfo", f"160000,{pin},native-ui")
                git(parent, "commit", "-qm", pin)

            def preflight():
                return subprocess.run([sys.executable, SCRIPT, "HEAD~2", "HEAD"],
                                      cwd=parent, env=env, text=True, capture_output=True)

            red = preflight()
            self.assertNotEqual(red.returncode, 0)
            self.assertIn("historical native-ui pins", red.stderr)
            self.assertIn(middle, red.stderr)

            git(remote, "fetch", "-q", child.as_uri(), "HEAD:refs/heads/archive")
            green = preflight()
            self.assertEqual(green.returncode, 0, green.stderr)
            self.assertIn("Fetched 3 distinct native-ui pins", green.stdout)


if __name__ == "__main__":
    unittest.main()
