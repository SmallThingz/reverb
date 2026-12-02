"""Verify Reverb platform artwork and shared icon rendering boundaries."""
from pathlib import Path
import re
import unittest
import hashlib

ROOT = Path(__file__).resolve().parents[1]

PLATFORM_ICON_HASHES = {
    "ic_github": "46cd349d917e22cd8e86a15a1658e079668ee5acafa077b28f19745899f842c8",
    "ic_qs_quick_save": "529f1ff398afc235ee79d1f81e08155d68f63f4f181c43ad52193a6980ee31f2",
    "ic_qs_looping": "4542d191b313a556f708b896779c072bd9be8dba46b12f1363dc9f9d7af58c0b",
    "ic_qs_one_shot": "61c2935080dfb6a01eb1cbf66eec067c68b48dbbe60b623de6b4969bac17201e",
    "ic_notification_recording": "ef19c6d1906595e1112868c16988723b819177fc515248765702e58d0fed2fda",
    "ic_notification_saved": "955919032700d5e0012f8e40e711c7354b81fb8891a9aa3cdb77cefc239766f3"
}


class AppIconOwnershipTest(unittest.TestCase):
    def test_platform_drawables_keep_their_ids_and_artwork(self):
        drawable = ROOT / 'app/src/main/res/drawable'
        for name, expected in PLATFORM_ICON_HASHES.items():
            resource = drawable / (name + '.xml')
            self.assertEqual(expected, hashlib.sha256(resource.read_bytes()).hexdigest())
            self.assertEqual([resource], list((ROOT / 'app/src').glob(f'*/res/drawable*/{name}.xml')))

    def test_only_platform_and_launcher_assets_have_app_vector_geometry(self):
        drawable = ROOT / 'app/src/main/res/drawable'
        allowed = {
            drawable / 'ic_launcher_background.xml',
            drawable / 'ic_launcher_foreground.xml',
            drawable / 'ic_launcher_monochrome.xml',
            drawable / 'reverb_splash_foreground.xml',
            drawable / 'reverb_splash_vector.xml',
        }
        allowed.update(drawable / (name + '.xml') for name in PLATFORM_ICON_HASHES)
        for resource in (ROOT / 'app/src').glob('*/res/**/*.xml'):
            if 'android:pathData=' in resource.read_text():
                self.assertIn(resource, allowed, str(resource))

    def test_icon_adapters_do_not_generate_paths(self):
        for source in (ROOT / 'app/src/main').rglob('*Icon*.kt'):
            self.assertIsNone(re.search(r'\b(?:moveTo|lineTo|cubicTo|rCubicTo|pathData|ImageVector)\b',
                                        source.read_text()), str(source))


if __name__ == '__main__':
    unittest.main()
