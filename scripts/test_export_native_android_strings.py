import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

if __package__:
    from .export_native_android_strings import export, FILENAME
else:
    from export_native_android_strings import export, FILENAME


class NativeAndroidStringsTest(unittest.TestCase):
    def test_catalogs_fill_gaps_and_preserve_app_translations_and_changed_defaults(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def write(path, strings):
                path = root / path
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("<resources>" + "".join(
                    f'<string name="{key}">{text}</string>' for key, text in strings.items()
                ) + "</resources>")
                return path
            common = "native-components/translations/"
            reverb = "native-components/app/reverb/translations/"
            write(common + "en/strings.xml", {"theme": "Theme", "owned": "Off", "different": "System"})
            region = write(common + "pt-BR/strings.xml", {"theme": "Tema", "owned": "Off BR", "different": "Sistema"})
            write(reverb + "en/strings.xml", {"checked": "Checked"})
            write("app/src/main/res/values/app.xml", {"theme": "Theme", "owned": "Off", "different": "Other"})
            write("app/src/main/res/values-pt-rBR/app.xml", {"owned": "Desligado"})
            destination = root / "output"
            export(root, destination)
            def contents(directory):
                return {e.get("name"): e.text for e in ET.parse(destination / directory / FILENAME).getroot()}
            self.assertEqual({"checked": "Checked"}, contents("values"))
            self.assertEqual({"theme": "Tema"}, contents("values-pt-rBR"))
            region.unlink()
            export(root, destination)
            self.assertFalse((destination / "values-pt-rBR" / FILENAME).exists())
