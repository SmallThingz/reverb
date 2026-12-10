"""Export the native components' common and Reverb catalogs as Android resources."""
import argparse
from collections import defaultdict
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
FILENAME = "native_component_strings.xml"
ET.register_namespace("tools", "http://schemas.android.com/tools")
ET.register_namespace("xliff", "urn:oasis:names:tc:xliff:document:1.2")


def values_directory(locale):
    if locale == "en":
        return "values"
    match = re.fullmatch(r"([a-z]{2,3})(?:-([A-Z]{2}))?", locale)
    if not match:
        raise ValueError(f"Unsupported component locale {locale}")
    language, region = match.groups()
    return f"values-{language}" + (f"-r{region}" if region else "")


def resource_key(element):
    return (element.get("type") if element.tag == "item" else element.tag, element.attrib["name"])


def value(entry):
    # Ignore XML indentation and tools:ignore, keeping the translated text and inline markup.
    return (entry.tag, (entry.text or "").strip(), entry.get("formatted", "true"),
            [(child.attrib, value(child), (child.tail or "").strip()) for child in entry])


def export(root, destination):
    owned = defaultdict(dict)
    for path in (root / "app/src/main/res").glob("values*/*.xml"):
        owned[path.parent.name].update((resource_key(e), e) for e in ET.parse(path).getroot() if "name" in e.attrib)

    catalogs = defaultdict(dict)
    for folder in ("translations", "app/reverb/translations"):
        source = root / "native-components" / folder
        if not (source / "en/strings.xml").is_file():
            raise FileNotFoundError(f"Missing default native component catalog at {source}")
        for path in sorted(source.glob("*/strings.xml")):
            directory = values_directory(path.parent.name)
            for entry in ET.parse(path).getroot():
                key = resource_key(entry)
                if key in catalogs[directory]:
                    raise ValueError(f"Duplicate component resource {key} in {path}")
                catalogs[directory][key] = entry

    written = set()
    for directory, entries in catalogs.items():
        document = ET.Element("resources")
        document.text = "\n"
        for key, entry in sorted(entries.items()):
            if key in owned[directory]:
                continue
            if key not in catalogs["values"]:
                raise ValueError(f"Missing default resource for {key} in {directory}")
            default = owned["values"].get(key)
            if default is not None and (default.get("translatable") == "false" or
                                        value(default) != value(catalogs["values"][key])):
                continue
            document.append(entry)
            entry.tail = "\n"
        if not len(document):
            continue
        output = destination / directory / FILENAME
        content = ET.tostring(document, encoding="utf-8", xml_declaration=True) + b"\n"
        output.parent.mkdir(parents=True, exist_ok=True)
        if not output.is_file() or output.read_bytes() != content:
            output.write_bytes(content)
        written.add(output)
    for stale in set(destination.glob(f"values*/{FILENAME}")) - written:
        stale.unlink()
    print(f"Exported component translations in {len(written)} Android configurations")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output_dir", type=Path, help="generated Android res directory")
    export(ROOT, parser.parse_args().output_dir)
