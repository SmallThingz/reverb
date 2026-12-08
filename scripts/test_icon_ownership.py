"""Verify Reverb platform artwork and shared icon rendering boundaries."""
from pathlib import Path
import re
import unittest
import hashlib
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]

PLATFORM_ICON_HASHES = {
    "ic_github": "46cd349d917e22cd8e86a15a1658e079668ee5acafa077b28f19745899f842c8",
    "ic_qs_quick_save": "529f1ff398afc235ee79d1f81e08155d68f63f4f181c43ad52193a6980ee31f2",
    "ic_qs_looping": "4542d191b313a556f708b896779c072bd9be8dba46b12f1363dc9f9d7af58c0b",
    "ic_qs_one_shot": "61c2935080dfb6a01eb1cbf66eec067c68b48dbbe60b623de6b4969bac17201e",
    "ic_notification_recording": "ef19c6d1906595e1112868c16988723b819177fc515248765702e58d0fed2fda",
    "ic_notification_saved": "955919032700d5e0012f8e40e711c7354b81fb8891a9aa3cdb77cefc239766f3"
}


DRAWABLE = ROOT / "app/src/main/res/drawable"
ANDROID = "{http://schemas.android.com/apk/res/android}"

# These masks reproduce MaterialRoundedPaths.kt at the released supplier c337da02.
# The theme glyphs have 16dp intrinsic bounds; the folder and reset actions have 24dp.
RELEASED_MASKS = {
    'reverb_icon_folder': 'f52f9d7ed996d5cfd8a09f7ad86e2c7325853f5b41128f3d60de9a46ac55604f',
    'reverb_icon_restart_alt': 'a77cca838ea8e5ac98c159e5c92d350ca209b4b544cabc3fdff7329f2c2c14c0',
    'reverb_theme_dark': '20b98f5342e5a1e02963ecad0ed8e3b38243b95c3a5bbf2bb0af1318f38f4794',
    'reverb_theme_light': '8ce7c59f745e19ce704c1a16fd814fa8cb8063266e7d3722a9e30b051404ca77',
    'reverb_theme_system': 'c3b5679f77d403a25944170d1eba6a97842ec62ec1c378fd81625aed98dcde99',
    # Released recording summary disc vectors (24dp).
    'reverb_icon_audio_file': '55e1acb33619bdf029ffbc453a3adb8627bb48d8f24ce7f21cdd766e9776ab23',
    'reverb_icon_play': 'f8895669b310b06cf0621e20384c7d4e4c1738c562c2391f364ab64de66611ec',
}

def material_sources():
    for line in (ROOT / "scripts/toolbar_icon_sources.txt").read_text().splitlines():
        if line and not line.startswith("#"):
            digest, path = line.split()
            name = Path(path).stem.removeprefix("round_").removesuffix("_24")
            yield name, digest


class AppIconOwnershipTest(unittest.TestCase):
    def test_platform_drawables_keep_their_ids_and_artwork(self):
        drawable = ROOT / 'app/src/main/res/drawable'
        for name, expected in PLATFORM_ICON_HASHES.items():
            resource = drawable / (name + '.xml')
            self.assertEqual(expected, hashlib.sha256(resource.read_bytes()).hexdigest())
            self.assertEqual([resource], list((ROOT / 'app/src').glob(f'*/res/drawable*/{name}.xml')))

    def test_material_artwork_matches_pinned_android_vectors(self):
        expected_names = {"warning", "settings", "format_list_bulleted", "arrow_back", "save", "delete",
                          "close", "check", "undo", "share", "select_all", "info", "edit", "content_cut"}
        self.assertEqual(expected_names, {name for name, _ in material_sources()})
        for name, digest in material_sources():
            with self.subTest(name=name):
                local = (DRAWABLE / f"reverb_icon_{name}.xml").read_bytes()
                upstream = local.replace(b"?android:attr/colorControlNormal", b"?attr/colorControlNormal")
                self.assertEqual(digest, hashlib.sha256(upstream).hexdigest())
                self.assertEqual(name in {"arrow_back", "format_list_bulleted", "undo"},
                                 ET.fromstring(local).get(ANDROID + "autoMirrored") == "true")
        license_file = ROOT / "app/src/main/assets/licenses/google-material-icons.txt"
        self.assertIn("Apache License", license_file.read_text())

    def test_range_uses_the_released_reverb_mark(self):
        vector = ET.parse(DRAWABLE / "reverb_icon_export_range.xml").getroot()
        path = vector.find("path")
        self.assertIsNotNone(path)
        self.assertEqual("M5,5V19 M19,5V19 M8.5,8H15.5 M12,11V17 M9.25,14.5L12,17.25L14.75,14.5",
                         path.get(ANDROID + "pathData"))
        self.assertEqual(("2.2", "round", "round"), tuple(path.get(ANDROID + a) for a in
                         ("strokeWidth", "strokeLineCap", "strokeLineJoin")))

    def test_vector_geometry_has_an_explicit_source(self):
        drawable = ROOT / 'app/src/main/res/drawable'
        allowed = {
            drawable / 'ic_launcher_background.xml',
            drawable / 'ic_launcher_foreground.xml',
            drawable / 'ic_launcher_monochrome.xml',
            drawable / 'reverb_splash_foreground.xml',
            drawable / 'reverb_splash_vector.xml',
        }
        allowed.update(drawable / (name + '.xml') for name in PLATFORM_ICON_HASHES)
        for name, digest in RELEASED_MASKS.items():
            path = drawable / (name + '.xml')
            self.assertEqual(digest, hashlib.sha256(path.read_bytes()).hexdigest(), name)
            allowed.add(path)
        allowed.update(drawable / f'reverb_icon_{name}.xml' for name, _ in material_sources())
        allowed.add(drawable / 'reverb_icon_export_range.xml')
        for resource in (ROOT / 'app/src').glob('*/res/**/*.xml'):
            if 'android:pathData=' in resource.read_text():
                self.assertIn(resource, allowed, str(resource))

    def test_button_bootstrap_uses_released_resource_order(self):
        bootstrap = (ROOT / 'app/src/nativeAndroid/java/app/smallthingz/reverb/ReverbWindowBootstrap.kt').read_text()
        init = re.search(r'val\s+buttons\s*=\s*ButtonPresentation\((.*?)^\s*\)', bootstrap, re.S | re.M)
        self.assertIsNotNone(init)
        args = [re.sub(r'\s+', '', arg) for arg in init[1].split(',') if arg.strip()]
        icons = ('warning settings format_list_bulleted arrow_back save export_range delete close check undo share '
                 'select_all info edit content_cut folder restart_alt').split()
        self.assertEqual(['reverbTypography', 'R.id.reverb_toolbar_icon_binding',
                          'R.id.native_settings_storage', *('R.drawable.reverb_icon_' + icon for icon in icons),
                          'R.drawable.reverb_brand_plate', 'R.drawable.ic_launcher_foreground',
                          'R.color.reverb_brand_outline', 'R.drawable.reverb_icon_add'], args)

    def test_icon_adapters_do_not_generate_paths(self):
        sources = ROOT / 'app/src'
        for source in [*(sources / 'main/java').rglob('*Icon*.kt'),
                       ROOT / 'native-components/app/reverb/android/java/app/smallthingz/nativecomponents/reverb/ButtonPresentation.java']:
            self.assertIsNone(re.search(r'\b(?:moveTo|lineTo|cubicTo|rCubicTo|pathData|ImageVector)\b',
                                        source.read_text()), str(source))


if __name__ == '__main__':
    unittest.main()
