"""Source-bound checks for frozen selection oracles and QA-only Theme resource aliases."""
import hashlib
import importlib.util
import json
import tempfile
import unittest
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

if __package__:
    from .export_native_android_strings import FILENAME, export, values_directory
else:
    from export_native_android_strings import FILENAME, export, values_directory

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "selection_oracle", Path(__file__).with_name("generate-settings-selection-oracle.py"))
generator = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(generator)


class SelectionOracleSourceTest(unittest.TestCase):
    def test_current_oracles_match_original_pins_and_reverse_exactly(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            manifest = generator.generate(ROOT, output)
            compatibility = manifest["settings_compatibility"]
            adapted = (output / "app/smallthingz/reverb" / compatibility["file"]).read_bytes()
        self.assertEqual("ba93936a5ebaa3eddc4271025bb20d1373dcdf96b969974b2fa865d86cf069fb",
                         manifest["inputs_sha256"]["SettingsScreenRenderer.kt"])
        self.assertTrue(manifest["reverse_normalization_matches_original"])
        self.assertTrue(compatibility["edits_reverse_to_original"])
        self.assertEqual("bda31a6066fb17b7367d66573b26e59b805e43f55eb0aec64e5e184fbbec3a37",
                         hashlib.sha256(adapted).hexdigest())
        self.assertEqual(hashlib.sha256(adapted).hexdigest(), compatibility["sha256"])

    def test_undeclared_renderer_change_is_still_rejected(self):
        relative = Path("app/src/reliability/java/app/smallthingz/reverb")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / relative).mkdir(parents=True)
            for name in generator.INPUTS:
                (root / relative / name).write_bytes((ROOT / relative / name).read_bytes())
            renderer = root / relative / "SettingsScreenRenderer.kt"
            renderer.write_bytes(renderer.read_bytes() + b"\n// undeclared change\n")
            with self.assertRaisesRegex(ValueError, "Frozen oracle input changed: SettingsScreenRenderer.kt"):
                generator.generate(root, root / "generated")

    def test_qa_aliases_resolve_to_pinned_component_or_explicit_app_translations(self):
        aliases = ET.parse(ROOT / "app/src/reliability/res/values/theme_oracle_aliases.xml").getroot()
        names = {"theme_" + suffix: "native_theme_" + suffix for suffix in ("title", "system", "light", "dark")}
        self.assertEqual({a: "@string/" + n for a, n in names.items()},
                         {entry.attrib["name"]: entry.text for entry in aliases})
        self.assertTrue(all(entry.tag == "item" and entry.get("type") == "string" for entry in aliases))
        keys = set(names.values())

        def read_labels(files):
            result = {}
            for path in files:
                for element in ET.parse(path).getroot():
                    name = element.get("name")
                    if element.tag == "string" and name in keys:
                        self.assertNotIn(name, result, str(path))
                        result[name] = element.text
            return result

        source = ROOT / "native-components/translations"
        catalog = {path.parent.name: read_labels([path]) for path in source.glob("*/strings.xml")}
        # Pin the actual label text and locale coverage, including the sparse System label.
        encoded = json.dumps(catalog, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
        self.assertEqual("76d7480862a7e2382d1ef1726d144765e6dd10abb25d66d041ea04a0034bdcfa",
                         hashlib.sha256(encoded).hexdigest())
        self.assertEqual(56, len(catalog))
        self.assertEqual({"native_theme_title": 55, "native_theme_light": 55,
                          "native_theme_dark": 55, "native_theme_system": 14},
                         Counter(key for labels in catalog.values() for key in labels))

        app_res = ROOT / "app/src/main/res"
        with tempfile.TemporaryDirectory() as directory:
            generated = Path(directory)
            export(ROOT, generated)
            direct_labels = {}
            for locale, labels in catalog.items():
                qualifier = values_directory(locale)
                app = read_labels((app_res / qualifier).glob("*.xml"))
                emitted = read_labels((generated / qualifier).glob(FILENAME))
                with self.subTest(locale=locale):
                    self.assertEqual({k: v for k, v in labels.items() if k not in app}, emitted)
                    direct_labels[locale] = {**app, **emitted}

            # A region may inherit its language or default. Resolve all four aliases exactly as the
            # fixture's ordinary locale lookup does, including System in locales without that entry.
            for locale in catalog:
                candidates = (locale, locale.split("-")[0], "en")
                for name in keys:
                    with self.subTest(locale=locale, name=name):
                        source_label = next(catalog[c][name] for c in candidates if name in catalog.get(c, {}))
                        app_label = next(direct_labels[c][name] for c in candidates if name in direct_labels.get(c, {}))
                        self.assertEqual(source_label, app_label)

            self.assertEqual("Theme", direct_labels["en"]["native_theme_title"])
            self.assertEqual("Design", direct_labels["de"]["native_theme_title"])
            self.assertEqual("Тема", direct_labels["uk"]["native_theme_title"])
            self.assertNotIn("native_theme_system", direct_labels["uk"])
            self.assertEqual("Auto", direct_labels["en"]["native_theme_system"])


if __name__ == "__main__":
    unittest.main()
