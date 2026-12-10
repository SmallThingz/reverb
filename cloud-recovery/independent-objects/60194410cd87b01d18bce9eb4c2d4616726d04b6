"""Offline integration tests for the two pinned Rust submodules."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
MODULES = ('native-ui', 'native-components')


class NativeUiBootstrapTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name) / 'project'
        (self.root / 'scripts').mkdir(parents=True)
        shutil.copy(ROOT / 'scripts/bootstrap-native-ui.py', self.root / 'scripts')
        shutil.copy(ROOT / '.gitmodules', self.root)
        self.git(self.root, 'init', '-q')
        self.pins = {}
        for name in MODULES:
            source = self.root.parent / name
            source.mkdir()
            self.git(source, 'init', '-q')
            for version in ('pinned', 'newer'):
                (source / 'version').write_text(version)
                self.git(source, 'add', 'version')
                self.git(source, '-c', 'user.name=test', '-c', 'user.email=test@localhost',
                         'commit', '-qm', version)
            pin = self.git(source, 'rev-parse', 'HEAD^')
            self.pins[name] = pin
            self.git(self.root, 'update-index', '--add', '--cacheinfo', f'160000,{pin},{name}')
            self.git(self.root, 'config', f'submodule.{name}.url', str(source))
        self.git(self.root, 'add', 'scripts', '.gitmodules')
        self.git(self.root, '-c', 'user.name=test', '-c', 'user.email=test@localhost',
                 'commit', '-qm', 'candidate')

    def git(self, root, *args):
        return subprocess.check_output(['git', *args], cwd=root, text=True).strip()

    def bootstrap(self, *args, error=None):
        result = subprocess.run([sys.executable, 'scripts/bootstrap-native-ui.py', *args],
                                cwd=self.root, text=True, capture_output=True,
                                env={**os.environ, 'GIT_ALLOW_PROTOCOL': 'file'})
        if error:
            self.assertNotEqual(0, result.returncode)
            self.assertIn(error, result.stderr)
            return
        self.assertEqual(0, result.returncode, result.stderr)
        receipt = json.loads(result.stdout)
        self.assertEqual(self.pins, receipt['commits'])
        return receipt['initialized']

    def test_clean_missing_checkouts(self):
        self.bootstrap('--check', error='missing')
        self.assertFalse(any((self.root / name).exists() for name in MODULES))
        self.assertEqual(list(MODULES), self.bootstrap())
        for name, pin in self.pins.items():
            self.assertEqual(pin, self.git(self.root / name, 'rev-parse', 'HEAD'))
            self.assertEqual('HEAD', self.git(self.root / name, 'rev-parse', '--abbrev-ref', 'HEAD'))
        self.assertEqual([], self.bootstrap('--check'))
        self.assertEqual([], self.bootstrap())
        self.assertEqual('', self.git(self.root, 'status', '--porcelain'))

    def test_dirty_checkout_preserved_with_sibling_missing(self):
        self.bootstrap()
        for name, sibling in (MODULES, MODULES[::-1]):
            self.git(self.root, 'submodule', 'deinit', '--', sibling)
            for filename in ('version', 'untracked'):
                with self.subTest(name=name, filename=filename):
                    path = self.root / name / filename
                    path.write_text('local work')
                    self.bootstrap(error=f'{name} contains local changes')
                    self.assertEqual('local work', path.read_text())
                    self.assertFalse((self.root / sibling / '.git').exists())
                    if filename == 'version':
                        self.git(path.parent, 'restore', filename)
                    else:
                        path.unlink()
            self.assertEqual([sibling], self.bootstrap())

    def test_wrong_commit_preserved(self):
        self.bootstrap()
        child = self.root / MODULES[1]
        self.git(child, 'checkout', '-q', '--detach', 'origin/HEAD')
        wrong = self.git(child, 'rev-parse', 'HEAD')
        self.bootstrap(error='another commit')
        self.assertEqual(wrong, self.git(child, 'rev-parse', 'HEAD'))

    def test_conflicting_path_preserved(self):
        child = self.root / MODULES[1]
        child.mkdir()
        sentinel = child / 'local'
        sentinel.touch()
        self.bootstrap(error='independent Git checkout')
        self.assertTrue(sentinel.exists())
        self.assertFalse((self.root / MODULES[0]).exists())

    def test_symlink_preserved(self):
        child = self.root / MODULES[1]
        child.symlink_to(self.root.parent / MODULES[1])
        self.bootstrap(error='symlink')
        self.assertTrue(child.is_symlink())

    def test_missing_index_pin_blocks_initialization(self):
        self.git(self.root, 'update-index', '--force-remove', MODULES[1])
        self.bootstrap(error='staged Git submodule pin')
        self.assertFalse((self.root / MODULES[0]).exists())


if __name__ == '__main__':
    unittest.main()
