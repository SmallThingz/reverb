"""Bounded brand-generation regressions; all mutations stay in temporary fixtures."""
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

import generate_brand_assets as brand


class BrandGenerationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="reverb-brand-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        shutil.copytree(brand.ROOT / brand.RES, self.root / brand.RES)
        for name in ("scripts/generate_brand_assets.py", brand.SOURCE, brand.SURFACE, brand.NATIVE_ART):
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(brand.ROOT / name, target)

    def run_generator(self, check=True):
        command = [sys.executable, "-B", str(self.root / "scripts/generate_brand_assets.py"), "--android-only"]
        if check:
            command.append("--check")
        return subprocess.run(command, capture_output=True, text=True, timeout=10)

    def replace(self, name, before, after):
        path = self.root / name
        contents = path.read_text()
        self.assertIn(before, contents)
        path.write_text(contents.replace(before, after))

    def test_clean_runtime_assets_need_no_store_renderer(self):
        result = self.run_generator()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertFalse((self.root / "fastlane").exists())

    def test_clean_generation_does_not_create_another_ui_checkout(self):
        self.assertEqual(0, self.run_generator(check=False).returncode)
        self.assertFalse((self.root / "native-ui").exists())
        self.assertCountEqual([brand.SURFACE, brand.NATIVE_ART], [p.relative_to(self.root).as_posix()
                         for p in (self.root / "native-components").rglob("*") if p.is_file()])

    def test_platform_palette_override_drift_is_rejected(self):
        self.replace("app/src/main/res/values-v31/colors.xml", "system_neutral2_100", "system_neutral2_900")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("values-v31/colors.xml", result.stderr)

    def test_new_variant_color_override_is_rejected(self):
        override = self.root / "app/src/debug/res/values-v35/colors.xml"
        override.parent.mkdir(parents=True)
        override.write_text('<resources><color name="launcher_main">#FFFFFF</color></resources>')
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Brand color override outside canonical/generated palette", result.stderr)

    def test_canonical_night_splash_ink_cannot_match_backdrop(self):
        relative = "app/src/main/res/values-night/reverb_splash_colors.xml"
        self.replace(relative, "@color/reverb_brand_main", "@color/reverb_splash_background")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Regenerate brand assets", result.stderr)
        self.assertIn(relative, result.stderr)

    def test_api35_night_splash_ink_cannot_match_backdrop(self):
        relative = "app/src/main/res/values-night-v35/splash_override.xml"
        override = self.root / relative
        override.parent.mkdir(parents=True)
        override.write_text(
            '<resources><color name="reverb_splash_compat_main">'
            '@color/reverb_splash_background</color></resources>'
        )
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Splash color override outside canonical palette", result.stderr)
        self.assertIn(relative, result.stderr)

    def test_app_cannot_shadow_brand_plate_color(self):
        override = self.root / "app/src/main/res/values/brand_override.xml"
        override.write_text('<resources><color name="reverb_brand_background">#123456</color></resources>')
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Brand color override outside canonical/generated palette", result.stderr)
        self.assertIn("brand_override.xml", result.stderr)

    def test_launcher_background_references_the_native_component_plate(self):
        plate = ET.parse(self.root / "app/src/main/res/drawable/ic_launcher_background.xml").getroot()
        self.assertEqual("layer-list", plate.tag)
        self.assertEqual(["item"], [item.tag for item in plate])
        self.assertEqual(brand.android(drawable="@drawable/reverb_brand_plate"), plate[0].attrib)
        layers = ET.parse(self.root / brand.RES / "drawable/reverb_brand_plate.xml").getroot()
        self.assertEqual("@color/reverb_brand_background", layers[0].get(f"{{{brand.ANDROID}}}drawable"))
        self.assertEqual(brand.android(src="@drawable/reverb_brand_grain_tile", tileMode="repeat",
                                       filter="false", alpha="0.5"), layers[1].find("bitmap").attrib)

    def test_native_foreground_geometry_or_layer_drift_is_rejected(self):
        for old, changed in (("127.686f", "127.687f"), ("0.34f, false", "0.34f, true")):
            with self.subTest(old=old):
                self.replace(brand.NATIVE_ART, old, changed)
                try:
                    result = self.run_generator()
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn(brand.NATIVE_ART, result.stderr)
                finally:
                    self.replace(brand.NATIVE_ART, changed, old)

    def test_native_grain_drift_requires_new_launcher_tile(self):
        self.replace(brand.SURFACE, "0x5245_5642", "0x5245_5643")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("reverb_brand_grain_tile.png", result.stderr)

    def test_native_surface_change_requires_new_android_fallback(self):
        self.replace(brand.SURFACE, "0xff0e_0e0e", "0xff0d_0d0d")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("res/values/colors.xml", result.stderr)

    def test_plain_launcher_background_drift_is_rejected(self):
        self.replace("app/src/main/res/drawable/ic_launcher_background.xml",
                     "@drawable/reverb_brand_plate", "@color/launcher_background")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("ic_launcher_background.xml", result.stderr)

    def test_adaptive_icon_background_drift_is_rejected_in_both_framework_versions(self):
        for version in (26, 33):
            for alias in ("ic_launcher", "ic_launcher_round"):
                name = f"app/src/main/res/mipmap-anydpi-v{version}/{alias}.xml"
                with self.subTest(name=name):
                    self.assert_wrapper_drift_rejected(name, "@drawable/ic_launcher_background", "@android:color/black")

    def test_launcher_inset_and_splash_wiring_drift_are_rejected(self):
        for variant in ("foreground", "monochrome"):
            name = f"app/src/main/res/drawable/ic_launcher_{variant}_inset.xml"
            with self.subTest(name=name):
                self.assert_wrapper_drift_rejected(name, 'android:insetLeft="0dp"', 'android:insetLeft="12dp"')
        name = "app/src/main/res/drawable/reverb_splash_animated_icon.xml"
        self.assert_wrapper_drift_rejected(name, "@drawable/reverb_splash_vector", "@drawable/reverb_splash_foreground")
        self.assert_wrapper_drift_rejected(name, 'android:name="far_echo"', 'android:name="near_echo"')

    def assert_wrapper_drift_rejected(self, name, before, after):
        path = self.root / name
        original = path.read_bytes()
        try:
            self.replace(name, before, after)
            result = self.run_generator()
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Brand wrapper does not match the canonical recipe", result.stderr)
            self.assertIn(name, result.stderr)
        finally:
            path.write_bytes(original)

    def test_app_cannot_shadow_native_surface_role(self):
        override = self.root / "app/src/main/res/values/brand_override.xml"
        override.write_text('<resources><item type="color" name="reverb_brand_surface">#123456</item></resources>')
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Brand color override outside canonical/generated palette", result.stderr)

    def assert_geometry_override_rejected(self, relative, content):
        override = self.root / relative
        override.parent.mkdir(parents=True, exist_ok=True)
        override.write_bytes(content)
        try:
            result = self.run_generator()
            self.assertNotEqual(0, result.returncode)
            self.assertIn("Brand geometry override outside generated resources", result.stderr)
            self.assertIn(relative, result.stderr)
        finally:
            override.unlink()

    def test_variant_generated_geometry_overrides_are_rejected(self):
        for kind, name in (("drawable", "ic_launcher_foreground"),
                           ("animator", "reverb_splash_far_translate")):
            with self.subTest(kind=kind):
                source = self.root / f"app/src/main/res/{kind}/{name}.xml"
                self.assert_geometry_override_rejected(f"app/src/debug/res/{kind}/{name}.xml", source.read_bytes())

    def test_qualified_generated_geometry_overrides_are_rejected(self):
        for kind, name in (("drawable", "ic_launcher_monochrome"),
                           ("animator", "reverb_splash_near_alpha")):
            with self.subTest(kind=kind):
                source = self.root / f"app/src/main/res/{kind}/{name}.xml"
                self.assert_geometry_override_rejected(f"app/src/main/res/{kind}-night-v31/{name}.xml", source.read_bytes())
        # Resource-name matching also covers bitmap/nine-patch replacements, not only XML.
        self.assert_geometry_override_rejected("app/src/release/res/drawable-hdpi/ic_launcher_foreground.9.png", b"bitmap")

    def test_generated_geometry_values_alias_overrides_are_rejected(self):
        for kind, name in (("drawable", "reverb_splash_vector"),
                           ("animator", "reverb_splash_far_alpha")):
            with self.subTest(kind=kind):
                content = f'<resources><item type="{kind}" name="{name}">@{kind}/other</item></resources>'
                self.assert_geometry_override_rejected("app/src/debug/res/values-night/brand.xml", content.encode())

    def test_brand_wrappers_cannot_be_shadowed_by_variants_or_qualifiers(self):
        round_icon = (self.root / "app/src/main/res/mipmap-anydpi-v33/ic_launcher_round.xml").read_bytes()
        release_icon = round_icon.replace(b"@drawable/ic_launcher_background", b"@android:color/black")
        self.assert_geometry_override_rejected(
            "app/src/release/res/mipmap-anydpi-v33/ic_launcher_round.xml", release_icon)
        self.assert_geometry_override_rejected(
            f"{brand.RES}/mipmap-night-anydpi-v33/ic_launcher_round.xml", round_icon)
        splash = (self.root / "app/src/main/res/drawable/reverb_splash_animated_icon.xml").read_bytes()
        self.assert_geometry_override_rejected("app/src/main/res/drawable-night/reverb_splash_animated_icon.xml", splash)
        alias = '<resources><item type="mipmap" name="ic_launcher">@mipmap/ic_launcher_round</item></resources>'
        self.assert_geometry_override_rejected("app/src/main/res/values/launcher_alias.xml", alias.encode())

    def test_plate_and_grain_cannot_be_replaced_by_app_or_qualified_resources(self):
        for path in ("app/src/debug/res/drawable/reverb_brand_plate.xml",
                     "app/src/main/res/drawable-night/ic_launcher_background.xml",
                     f"{brand.RES}/drawable-night/reverb_brand_grain_tile.png",
                     "app/src/release/res/drawable-nodpi/reverb_brand_grain_tile.png"):
            with self.subTest(path=path):
                self.assert_geometry_override_rejected(path, b"replacement")
        alias = '<resources><item type="drawable" name="reverb_brand_plate">@drawable/other</item></resources>'
        self.assert_geometry_override_rejected("app/src/main/res/values/plate_alias.xml", alias.encode())

    def test_unsupported_svg_transform_is_rejected(self):
        self.replace(brand.SOURCE, 'id="body" d=', 'id="body" transform="translate(1 0)" d=')
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Unsupported canonical SVG attributes", result.stderr)

    def test_canonical_anchor_change_regenerates_every_android_mark(self):
        self.replace(brand.SOURCE, "translate(28.5 0)", "translate(29.5 0)")
        self.assertNotEqual(0, self.run_generator().returncode)
        result = self.run_generator(check=False)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(0, self.run_generator().returncode)
        self.assertIn("origin_x = 29.5f", (self.root / brand.NATIVE_ART).read_text())
        for name in ("ic_launcher_foreground", "ic_launcher_monochrome",
                     "reverb_splash_foreground", "reverb_splash_vector"):
            vector = ET.parse(self.root / brand.RES / "drawable" / (name + ".xml")).getroot()
            self.assertEqual("29.5", vector.find("group").get(f"{{{brand.ANDROID}}}translateX"))



if __name__ == "__main__":
    unittest.main()
