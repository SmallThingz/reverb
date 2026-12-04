"""Regression tests for the final APK and production-source boundary."""
import io
import json
import os
import subprocess
import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import check_native_apk as gate


def manifest(activity='.MainActivity', extra=''):
    return f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android"
      package="{gate.PACKAGE}"><application><activity android:name="{activity}" android:exported="true">
      <intent-filter><action android:name="android.intent.action.MAIN"/>
      <category android:name="android.intent.category.LAUNCHER"/></intent-filter>
      </activity>{extra}</application></manifest>'''


def dex_class(name, body='', parent='Ljava/lang/Object;'):
    return f"  Class descriptor  : '{name}'\n  Superclass        : '{parent}'\n{body}\n"


def method(name, signature):
    return f"      name : '{name}'\n      type : '{signature}'\n      access : 0x0102 (PRIVATE NATIVE)\n"


def call(target, name, signature):
    return f'000000: 7040 1700 0231 |0002: invoke-direct {{v1}}, {target}.{name}:{signature}\n'


def callback(owner, name):
    return f"000000: |[000000] {owner[1:-1].replace('/', '.')}.{name}:()V\n"


def window():
    return dex_class(gate.WINDOW, ''.join(method(name, sig) + call(gate.WINDOW, name, sig)
                                          for name, sig in gate.WINDOW_METHODS.items()))


def listener():
    sig = '(JLandroid/view/View;)V'
    return dex_class(gate.LISTENER, "  Interfaces -\n    #0 : 'Landroid/view/View$OnClickListener;'\n"
                     + method('onClickWithToken', sig) + callback(gate.LISTENER, 'onClick')
                     + call(gate.LISTENER, 'onClickWithToken', sig))


class DexBoundaryTest(unittest.TestCase):
    def check(self, *secondary, primary=None):
        if primary is None:
            primary = dex_class(gate.ACTIVITY, callback(gate.ACTIVITY, 'onCreate') + call(gate.WINDOW, '<init>', '()V'),
                                'Landroid/app/Activity;') + window()
        interface, name, sig = gate.BRIDGES[gate.WATCHER]
        primary += dex_class(gate.WATCHER, f"    #0 : '{interface}'\n" + method(name, sig)
                             + callback(gate.WATCHER, 'afterTextChanged') + call(gate.WATCHER, name, sig))
        gate.check_dex(block for dex in (primary, *secondary)
                       for block in gate.class_blocks(io.StringIO(dex)))

    def test_actual_secondary_bridge_and_saved_state_model(self):
        self.check(listener() + dex_class(gate.APP + 'nativeui/NativeListSavedPosition;'))

    def test_class_reference_is_not_a_definition(self):
        with self.assertRaisesRegex(ValueError, 'missing DEX definition'):
            self.check(dex_class('Lother/Decoy;', gate.LISTENER))

    def test_placeholder_bridge_methods(self):
        for old, new in [('PRIVATE NATIVE', 'PRIVATE'), ('PRIVATE NATIVE', 'STATIC NATIVE'),
                         ('(JLandroid/view/View;)V', '()V'), ('invoke-direct', 'nop')]:
            with self.subTest(new=new), self.assertRaises(ValueError):
                self.check(listener().replace(old, new))

    def test_bridge_invocation_in_unused_helper_fails(self):
        with self.assertRaisesRegex(ValueError, 'missing invocation'):
            self.check(listener().replace('.onClick:', '.unused:'))

    def test_unused_window_fails(self):
        with self.assertRaisesRegex(ValueError, 'missing invocation'):
            self.check(listener(), primary=dex_class(gate.ACTIVITY) + window())

    def test_secondary_obsolete_package(self):
        with self.assertRaisesRegex(ValueError, 'obsolete Kotlin UI'):
            self.check(listener(), dex_class('Lsmallthingz/ui/common/Legacy;'))

    def test_native_runner_may_delegate_and_own_android_views(self):
        activity = dex_class(gate.ACTIVITY, parent='Landroid/app/Activity;')
        factory = dex_class(gate.APP + 'WindowFactory;', call(gate.WINDOW, '<init>', '()V'))
        for parent in ('Landroid/view/SurfaceView;', 'Landroid/webkit/WebView;', 'Landroid/view/TextureView;'):
            control = dex_class(gate.APP + 'NativeMainScreenView;', parent=parent)
            self.check(listener(), primary=activity + factory + window() + control)

    def test_duplicate_definition(self):
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            self.check(listener(), listener())


class ManifestBoundaryTest(unittest.TestCase):
    def test_normal_launcher(self):
        gate.check_manifest(manifest())

    def test_split_filter_disabled_alias_or_native_launcher(self):
        xml = manifest()
        for bad in (xml.replace('<category', '</intent-filter><intent-filter><category'),
                    xml.replace('exported="true"', 'enabled="false" android:exported="true"'),
                    xml.replace('activity', 'activity-alias'), manifest('android.app.NativeActivity')):
            with self.subTest(xml=bad), self.assertRaises(ValueError):
                gate.check_manifest(bad)


class PackageBoundaryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def apk(self, skip=None):
        apk = self.root / 'candidate.apk'
        with ZipFile(apk, 'w') as out:
            out.writestr('classes.dex', b'dex')
            for abi in gate.ABIS:
                for library in ('libreverb_file_move.so', 'libreverb_ui.so'):
                    name = f'lib/{abi}/{library}'
                    if name != skip:
                        out.writestr(name, b'fixture')
        return apk

    def test_each_missing_library_in_each_abi(self):
        with patch.object(gate, 'run', return_value=manifest()), patch.object(gate, 'check_library'):
            for abi in gate.ABIS:
                for lib in ('libreverb_ui.so', 'libreverb_file_move.so'):
                    missing = f'lib/{abi}/{lib}'
                    with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, missing):
                        gate.check_apk(self.apk(missing), 'apkanalyzer', 'dexdump')

    def test_filename_and_strings_do_not_establish_elf_abi_or_exports(self):
        lib = self.root / 'libreverb_ui.so'
        lib.write_bytes(b'Java_app_smallthingz_reverb_NativeReverbWindow_nativeOpen')
        with self.assertRaisesRegex(ValueError, 'wrong ELF'):
            gate.check_library(lib, 'arm64-v8a', True)
        header = b'\x7fELF\x02\x01' + bytes(10) + b'\x03\x00\xb7\x00'
        lib.write_bytes(header)
        with self.assertRaisesRegex(ValueError, 'wrong ELF'):
            gate.check_library(lib, 'x86_64', True)
        with patch.object(gate, 'run', return_value='FUNC GLOBAL DEFAULT UND fake'):
            with self.assertRaisesRegex(ValueError, 'missing JNI export'):
                gate.check_library(lib, 'arm64-v8a', True)

    def test_substituted_renderer_with_matching_symbols(self):
        abi = 'arm64-v8a'
        directory = self.root / abi
        directory.mkdir()
        reference = directory / 'libreverb_ui.so'
        reference.write_bytes(b'trusted code')
        candidate = self.root / reference.name
        candidate.write_bytes(reference.read_bytes())
        gate.check_reference(candidate, self.root, abi)
        candidate.write_bytes(b'stubbed code')
        with self.assertRaisesRegex(ValueError, 'differs from the trusted native build'):
            gate.check_reference(candidate, self.root, abi)

    def receipts(self):
        owner = self.root / 'NewRunnerBasedControl.kt'
        owner.write_text('package app.smallthingz.reverb\n// smallthingz.ui.Legacy')
        jar = self.root / 'official.jar'
        with ZipFile(jar, 'w') as archive:
            archive.writestr('io/smallthingz/nativeui/RustActionListener.class', b'fixture')
        for suffix, paths in [('Kotlin', [str(owner)]), ('JavaWithJavac', [])]:
            task = 'compileRelease' + suffix
            (self.root / f'executed-{task}.json').write_text(json.dumps(
                {'task': ':app:' + task, 'inputFiles': paths}))
        for scope in ('CompileClasspath', 'RuntimeClasspath'):
            (self.root / f'release{scope}.json').write_text(json.dumps(
                [{'component': 'native-ui Android bridge', 'file': str(jar)}]))
        return owner

    def test_qualification_runner_cli_accepts_selected_sources_and_resolved_bridge(self):
        self.receipts()
        (self.root / 'Excluded.kt').write_text('package smallthingz.ui.legacy')
        subprocess.run([sys.executable, gate.__file__, '--source-only', '--receipts', self.root], check=True)

    def test_selected_obsolete_package(self):
        owner = self.receipts()
        owner.write_text('package smallthingz.ui.legacy')
        with self.assertRaisesRegex(ValueError, 'obsolete Kotlin UI source'):
            gate.check_sources(self.root)

    def test_transitive_runtime_aar_with_embedded_legacy_jar(self):
        self.receipts()
        nested = io.BytesIO()
        with ZipFile(nested, 'w') as archive:
            archive.writestr('smallthingz/ui/legacy/Control.class', b'fixture')
        path = self.root / 'other.aar'
        with ZipFile(path, 'w') as archive:
            archive.writestr('libs/helpers.jar', nested.getvalue())
        (self.root / 'releaseRuntimeClasspath.json').write_text(json.dumps(
            [{'component': 'renamed artifact', 'file': str(path)}]))
        with self.assertRaisesRegex(ValueError, 'obsolete Kotlin UI class'):
            gate.check_sources(self.root)


class OfficialRunnerTest(unittest.TestCase):
    @unittest.skipUnless(os.getenv('REVERB_COMPILER_RECEIPT'), 'supply a qualification runner compiler receipt')
    def test_official_executed_compiler_manifest(self):
        path = Path(os.environ['REVERB_COMPILER_RECEIPT'])
        task = path.stem.removeprefix('executed-')
        count, _ = gate.check_compile_inputs(path, task)
        self.assertGreater(count, 0)

    @unittest.skipUnless(os.getenv('REVERB_ANDROID_BRIDGE_DEX'), 'supply D8 output from the pinned Android bridge')
    def test_official_android_runner_bridge(self):
        dex = os.environ['REVERB_ANDROID_BRIDGE_DEX']
        dump = subprocess.check_output([os.getenv('DEXDUMP', 'dexdump'), '-d', '-n', dex], text=True)
        primary = dex_class(gate.ACTIVITY, call(gate.WINDOW, '<init>', '()V')) + window()
        gate.check_dex(gate.class_blocks(io.StringIO(primary + dump)))


if __name__ == '__main__':
    unittest.main()
