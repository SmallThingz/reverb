"""Bounded brand-generation regressions; all mutations stay in temporary fixtures."""
import shutil
import importlib.util
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path
import xml.etree.ElementTree as ET

import generate_brand_assets as brand


def load_plate_exporter(root):
    spec = importlib.util.spec_from_file_location("brand_plate", root / brand.PLATE_CHECKER)
    plate = importlib.util.module_from_spec(spec)
    previous = sys.dont_write_bytecode
    try:
        # The source may be a frozen checkout, even if the test caller omitted -B.
        sys.dont_write_bytecode = True
        spec.loader.exec_module(plate)
    finally:
        sys.dont_write_bytecode = previous
    return plate


class BrandGenerationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="reverb-brand-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        sources = ["scripts/generate_brand_assets.py", brand.SOURCE, *brand.brand_wrapper_specs()]
        plate = load_plate_exporter(brand.ROOT)
        sources += [brand.PLATE_CHECKER]
        sources += ["native-ui/" + path for path in plate.SOURCE_FILES]
        sources += [brand.APPLICATION + "/" + path for path in plate.outputs()]
        sources += [path.relative_to(brand.ROOT).as_posix() for path in
                    (brand.ROOT / brand.RES).glob("values*/reverb_brand_colors.xml")]
        for name in sources:
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(brand.ROOT / name, target)
        for name, data in brand.assets(android_only=True).items():
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)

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

    def test_exporter_import_never_writes_into_its_source_checkout(self):
        with mock.patch.object(sys, "dont_write_bytecode", False):
            load_plate_exporter(self.root)
            self.assertFalse(sys.dont_write_bytecode)
        cache = Path(importlib.util.cache_from_source(str(self.root / brand.PLATE_CHECKER)))
        self.assertFalse(cache.exists())

    def test_old_in_app_anchor_is_rejected(self):
        self.replace(brand.NATIVE_MARK,
                     "originX = 28.5f", "originX = 44.5f")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("ReverbBrandMarkView.kt", result.stderr)

    def test_independent_night_launcher_color_is_rejected(self):
        self.replace("app/src/main/res/values-night-v31/colors.xml", "@color/reverb_brand_main", "#FFFFFF")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("values-night-v31/colors.xml", result.stderr)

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

    def test_app_cannot_shadow_library_brand_plate_color(self):
        override = self.root / "app/src/main/res/values/brand_override.xml"
        override.write_text('<resources><color name="reverb_brand_background">#123456</color></resources>')
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Brand color override outside canonical/generated palette", result.stderr)
        self.assertIn("brand_override.xml", result.stderr)

    def test_launcher_background_references_only_the_library_plate(self):
        plate = ET.parse(self.root / "app/src/main/res/drawable/ic_launcher_background.xml").getroot()
        self.assertEqual("layer-list", plate.tag)
        self.assertEqual(["item"], [item.tag for item in plate])
        self.assertEqual(brand.android(drawable="@drawable/reverb_brand_plate"), plate[0].attrib)
        for path in (self.root / brand.RES).glob("values*/reverb_brand_colors.xml"):
            colors = {item.get("name"): item.text for item in ET.parse(path).getroot()}
            self.assertEqual("@color/reverb_brand_surface", colors["reverb_brand_background"])
            self.assertEqual("@color/reverb_brand_surface_main", colors["reverb_brand_main"])
            self.assertEqual("@color/reverb_brand_surface_accent", colors["reverb_brand_accent"])

    def test_exported_icon_surface_and_inks_are_identical_in_day_and_night(self):
        def palette(qualifier):
            path = self.root / f"{brand.RES}/{qualifier}/reverb_brand_surface.xml"
            return {item.get("name"): item.text for item in ET.parse(path).getroot()}
        for version in ("", "-v31", "-v34"):
            with self.subTest(version=version):
                self.assertEqual(palette("values" + version), palette("values-night" + version))

    def test_shared_raw_grain_drift_is_rejected_by_library_checker(self):
        tile = self.root / f"{brand.RES}/drawable-nodpi/reverb_brand_grain_tile.png"
        tile.write_bytes(tile.read_bytes() + b"drift")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Shared brand plate export is stale", result.stderr)
        self.assertIn("reverb_brand_grain_tile.png", result.stderr)

    def test_changed_central_noise_requires_new_library_export(self):
        self.replace("native-ui/src/main/kotlin/smallthingz/ui/graphics/ProceduralNoise.kt",
                     "0x52455642", "0x52455643")
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Shared brand plate export is stale", result.stderr)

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

    def test_app_cannot_shadow_library_surface_role(self):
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
                     f"{brand.RES}/drawable-night/reverb_brand_grain.xml",
                     "native-ui/applications/other/src/main/res/drawable/reverb_brand_plate.xml",
                     "native-ui/src/main/res/drawable/reverb_brand_plate.xml",
                     "app/src/main/res/drawable-nodpi/reverb_brand_grain_tile.png"):
            with self.subTest(path=path):
                self.assert_geometry_override_rejected(path, b"replacement")
        alias = '<resources><item type="drawable" name="reverb_brand_plate">@drawable/other</item></resources>'
        self.assert_geometry_override_rejected("app/src/main/res/values/plate_alias.xml", alias.encode())

    def test_unsupported_svg_transform_is_rejected(self):
        self.replace(brand.SOURCE, 'id="body" d=', 'id="body" transform="translate(1 0)" d=')
        result = self.run_generator()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Unsupported canonical SVG attributes", result.stderr)

    def test_canonical_anchor_change_regenerates_both_renderers(self):
        self.replace(brand.SOURCE, "translate(28.5 0)", "translate(29.5 0)")
        self.assertNotEqual(0, self.run_generator().returncode)
        result = self.run_generator(check=False)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(0, self.run_generator().returncode)
        renderer = self.root / brand.NATIVE_MARK
        self.assertIn("originX = 29.5f", renderer.read_text())
        vector = ET.parse(self.root / "app/src/main/res/drawable/ic_launcher_foreground.xml").getroot()
        self.assertEqual("29.5", vector.find("group").get("{" + brand.ANDROID + "}translateX"))


if __name__ == "__main__":
    unittest.main()
