import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zipfile

import audit_native_only as audit


class AuditTests(unittest.TestCase):
    def setUp(self):
        self.scratch = TemporaryDirectory(dir=Path(__file__).resolve().parent)
        self.addCleanup(self.scratch.cleanup)
        self.root = Path(self.scratch.name)

    def put(self, name, contents):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(contents)
        return path

    def test_production_selection(self):
        root = self.root
        self.put('scripts/native-core.gradle', """def retained = '''
Keep
'''.trim().readLines()
def choiceSources = ['Choice.kt']
main.java.setSrcDirs(['src/nativeAndroid/java'])
main.kotlin.setSrcDirs(['src/nativeAndroid/java', 'src/main/java', componentAndroid])
main.kotlin.exclude((excluded + otherComponentSources) as String[])""")
        self.put('app/build.gradle', "release.kotlin.srcDir 'src/nativeCompatibility/java'")
        keep = self.put('app/src/main/java/app/smallthingz/reverb/Keep.kt', '')
        debug_file = self.put('app/src/debug/java/Extra.kt', '')
        choice = self.put('native-components/platform/android/Choice.kt', '')
        adapter = self.put('app/src/nativeAndroid/java/Adapter.java', '')
        compat = self.put('app/src/nativeCompatibility/java/Compat.kt', '')
        for path in ('app/src/main/java/app/smallthingz/reverb/Ignore.kt', 'app/src/reference/java/Ref.kt',
                     'native-components/platform/android/Other.kt', 'app/src/androidTest/java/Fixture.java'):
            self.put(path, '')
        self.assertEqual(audit.source_model(root, 'release'), {keep, choice, adapter, compat})
        self.assertEqual(audit.source_model(root, 'debug'), {keep, choice, adapter, debug_file})

    def test_supplier_parcel_variant_selection(self):
        for variant in ('debug', 'release'):
            inputs = audit.source_model(audit.ROOT, variant)
            paths = {p.relative_to(audit.ROOT).as_posix() for p in inputs}
            base = 'native-components/app/reverb/android/legacy-parcel/'
            self.assertEqual({p for p in paths if p.startswith(base)}, {
                base + 'java/androidx/compose/runtime/ParcelableSnapshotMutableState.java',
                base + 'java/androidx/compose/runtime/ParcelableSnapshotMutableIntState.java',
                base + 'kotlin/app/smallthingz/reverb/LegacyReleasedStateValue.kt',
            })
            self.assertFalse(any(p.startswith(('app/src/nativeCompatibility/', 'app/src/reliability/')) for p in paths))
        import hashlib
        facade = audit.ROOT / base / 'kotlin/app/smallthingz/reverb/LegacyReleasedStateValue.kt'
        self.assertEqual(hashlib.sha256(facade.read_bytes()).hexdigest(),
                         '2c476c77e168f50085036c5006ca35f8c8a4532895e7f9639e8e96723759de90')
        gradle = (audit.ROOT / 'app/build.gradle').read_text().splitlines()
        self.assertCountEqual([line.strip() for line in gradle if base in line], [
            f"{build}.{lang}.srcDir rootProject.file('{base}{lang}')"
            for build in ('debug', 'release') for lang in ('java', 'kotlin')])
        self.assertNotIn(base, (audit.ROOT / 'scripts/reliability.gradle').read_text())
        # The isolated Compose variant must not pick up these three ordinary sources via main.
        self.assertFalse(any('/legacy-parcel/' in p.as_posix()
                             for p in audit.source_model(audit.ROOT, 'reliability')))

    def test_jni_owner_overloaded_and_escaped(self):
        self.assertEqual(audit.jni_owner('Java_com_x_1y_Foo_00024Bar_do_1it__I'), 'Lcom/x_y/Foo$Bar;')

    def test_supplier_declarations_not_blanket_allow(self):
        shell = 'package example; public final class X {private X() {} public static native int f(int x);}'
        p = self.put('native-components/app/reverb/android/java/X.java', shell)
        self.assertEqual(audit.source_row(p, self.root)['role'], 'supplier-declarations')
        for member in ['int fake() {return 0;}', 'int cache;', 'static { someBusinessLogic(); }']:
            p.write_text(shell[:-1] + member + '}')
            self.assertEqual(audit.source_row(p, self.root)['role'], 'supplier-managed-review')

    def test_provenance_by_file_not_package(self):
        for prefix, role in [('app/src/main/java', 'app-managed'), ('app/build/generated/a', 'generated-review'),
                             ('app/src/reference/java', 'nonproduction-input-review')]:
            p = self.put(prefix + '/X.kt', 'package spoof.supplier\n// external fun ghost()\nexternal fun real()')
            row = audit.source_row(p, self.root)
            self.assertEqual((row['role'], row['native_methods']), (role, ['real']))

    def test_direct_app_jni_boundary(self):
        p = self.put('app/src/main/java/X.kt', 'package p\nexternal val id: Int\n'
                     'val s = "System.loadLibrary(123) external"\nRuntime.getRuntime().load("lib")')
        row = audit.source_row(p, self.root)
        self.assertEqual((row['native_modifier_tokens'], row['direct_vm_load_references']), (1, 1))
        p = self.put('app/src/nativeAndroid/java/B.java', 'import static java.lang.System.loadLibrary;\n'
                     'class B { native <T> T get(); /* native void ignored(); */ }')
        row = audit.source_row(p, self.root)
        self.assertEqual((row['native_modifier_tokens'], row['direct_vm_load_references']), (1, 1))

    def test_selected_app_has_no_direct_jni(self):
        inputs = audit.source_model(audit.ROOT, 'release') | audit.source_model(audit.ROOT, 'debug')
        rows = (audit.source_row(p, audit.ROOT) for p in sorted(inputs))
        self.assertEqual([r['path'] for r in rows if r['role'] == 'app-managed'
                          and (r['native_modifier_tokens'] or r['direct_vm_load_references'])], [])

    def test_rust_lifetimes_not_strings(self):
        self.put('native-components/app/reverb/common/x.rs',
                 """fn Java_p_C_a<'a>(x: Ref<'a>) {} // Java_p_Fake_x()
                 fn Java_p_C_b<'b>() { let s = "Java_p_Fake_y()"; }""")
        self.assertEqual(list(audit.exports(self.root).values()), [['Java_p_C_a', 'Java_p_C_b']])

    def test_executed_receipts_only(self):
        p = self.put('app/src/nativeAndroid/java/X.java', '')
        for suffix in ('Kotlin', 'JavaWithJavac'):
            task = 'compileRelease' + suffix
            entry = json.dumps(dict(task=':app:' + task, inputFiles=[str(p)]))
            self.put('configured-' + task + '.json', entry)
            with self.assertRaises(FileNotFoundError):
                audit.receipt_inputs(self.root, self.root, 'release')
            self.put('executed-' + task + '.json', entry)
        self.assertEqual(audit.receipt_inputs(self.root, self.root, 'release'), {p})
        p.unlink()
        with self.assertRaises(ValueError):
            audit.receipt_inputs(self.root, self.root, 'release')

    def test_multidex_definitions_not_mentions(self):
        apk = self.root / 'mock.apk'
        with zipfile.ZipFile(apk, 'w') as z:
            for i, name in enumerate(('classes.dex', 'classes2.dex')):
                z.writestr(name, str(i))
        dump = self.root / 'dump'
        dump.write_text("""#!/bin/sh
i=$(cat "$1")
echo "  Class descriptor  : 'Lapp/smallthingz/reverb/C${i};'"
echo "  Superclass        : 'Lapp/smallthingz/reverb/NotDefined;'"
""")
        dump.chmod(0o700)
        self.assertEqual(audit.dex_classes(apk, dump), {
            'Lapp/smallthingz/reverb/C0;': 'classes.dex', 'Lapp/smallthingz/reverb/C1;': 'classes2.dex'})
        with dump.open('a') as f:
            f.write('exit 7\n')
        with self.assertRaises(audit.subprocess.CalledProcessError) as failed:
            audit.dex_classes(apk, dump)
        self.assertEqual(failed.exception.returncode, 7)

    def test_missing_dex_is_not_zero_classes(self):
        apk = self.root / 'empty.apk'
        with zipfile.ZipFile(apk, 'w'):
            pass
        with self.assertRaises(ValueError):
            audit.dex_classes(apk, 'unused')


if __name__ == '__main__':
    unittest.main()
