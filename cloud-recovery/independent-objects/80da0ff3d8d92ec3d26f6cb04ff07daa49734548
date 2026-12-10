#!/usr/bin/env python3
"""Generate Reverb brand assets from Reverb artwork and the native-components surface material."""
from pathlib import Path
import argparse
import math
import os
import re
import struct
import subprocess
import sys
import tempfile
import zlib
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = "app/src/main/res"
SOURCE = "app/src/main/icon.svg"
SURFACE = "native-components/platform/common/surface.rs"
MARK_SIZE_DP = 108
NATIVE_ART = "native-components/app/reverb/android/cpp/about_brand_data.inc"
SPLASH_PALETTES = {
    "app/src/main/res/values/reverb_splash_colors.xml": (
        "@color/reverb_window_light", "true", "@color/reverb_brand_background",
    ),
    "app/src/main/res/values-night/reverb_splash_colors.xml": (
        "@color/reverb_window_dark", "false", "@color/reverb_brand_main",
    ),
}
SVG = "{http://www.w3.org/2000/svg}"
ANDROID = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID)


def android(**values):
    return {f"{{{ANDROID}}}{key}": value for key, value in values.items()}


def encode(element, *, generated_comment=True):
    ET.indent(element, space="    ")
    header = '<?xml version="1.0" encoding="utf-8"?>\n'
    if generated_comment:
        header += f'<!-- Generated from {SOURCE}; run scripts/generate_brand_assets.py. -->\n'
    return (header + ET.tostring(element, encoding="unicode") + "\n").encode()


def brand_wrapper_specs():
    res = "app/src/main/res"
    wrappers = {}
    for version in (26, 33):
        adaptive = ET.Element("adaptive-icon")
        ET.SubElement(adaptive, "background", android(drawable="@drawable/ic_launcher_background"))
        ET.SubElement(adaptive, "foreground", android(drawable="@drawable/ic_launcher_foreground_inset"))
        if version == 33:
            ET.SubElement(adaptive, "monochrome", android(drawable="@drawable/ic_launcher_monochrome_inset"))
        for name in ("ic_launcher", "ic_launcher_round"):
            wrappers[f"{res}/mipmap-anydpi-v{version}/{name}.xml"] = adaptive
    for variant in ("foreground", "monochrome"):
        name = f"ic_launcher_{variant}"
        wrappers[f"{res}/drawable/{name}_inset.xml"] = ET.Element("inset", android(
            insetLeft="0dp", insetTop="0dp", insetRight="0dp", insetBottom="0dp", drawable=f"@drawable/{name}"))
    splash = ET.Element("animated-vector", android(drawable="@drawable/reverb_splash_vector"))
    for target, animation in (("far_echo", "far_translate"), ("near_body", "near_alpha"),
                              ("near_leg", "near_alpha"), ("far_body", "far_alpha"), ("far_leg", "far_alpha")):
        ET.SubElement(splash, "target", android(name=target, animation=f"@animator/reverb_splash_{animation}"))
    wrappers[f"{res}/drawable/reverb_splash_animated_icon.xml"] = splash
    return wrappers


def resource_key(path):
    return path.parent.name.split("-", 1)[0], path.name.split(".", 1)[0]


def validate_path(data):
    token = r"[MLC]|[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?"
    tokens = re.findall(token, data)
    if not tokens or tokens[0] != "M" or re.sub(token, "", data).strip(" ,\t\r\n"):
        raise ValueError("Expected absolute M, L and C path geometry")
    offset = 0
    while offset < len(tokens):
        count = {"M": 2, "L": 2, "C": 6}.get(tokens[offset])
        if count is None or offset + count >= len(tokens):
            raise ValueError("Expected a complete path segment")
        if not all(math.isfinite(float(t)) for t in tokens[offset + 1:offset + count + 1]):
            raise ValueError("Path coordinates must be finite")
        offset += count + 1


def component_surface():
    # Launchers and system starting windows inflate resources before any app JNI can run.
    # Export the component's actual fallback roles and phase-zero grain into Android resources.
    program = r"""
mod surface;
use std::io::{self, Write};
fn main() -> io::Result<()> {
    let mut out = io::BufWriter::new(io::stdout().lock());
    for (dark, role) in [(1, 0), (1, 1), (1, 2), (0, 6), (1, 6), (1, 4)] {
        out.write_all(&surface::stui_v1_inspection_color(dark, role).to_be_bytes())?;
    }
    let mut row = [0u32; surface::TILE_SIDE];
    let mut state = surface::GRAIN_SEED;
    for _ in 0..64 {
        state = surface::fill_grain(&mut row, state);
        for pixel in &row[..64] {
            out.write_all(&pixel.rotate_left(8).to_be_bytes())?; // ARGB to RGBA
        }
    }
    out.flush()
}
"""
    with tempfile.TemporaryDirectory() as work:
        work = Path(work)
        (work / "surface.rs").symlink_to(ROOT / SURFACE)
        (work / "export.rs").write_text(program)
        subprocess.run([os.environ.get("RUSTC", "rustc"), "--edition=2021", "-Adead_code",
                        "export.rs", "-o", "export"], cwd=work, check=True)
        data = subprocess.check_output([work / "export"])
    colors = [f"#{value:08X}" for value in struct.unpack(">6I", data[:24])]
    def chunk(tag, payload):
        return (struct.pack(">I", len(payload)) + tag + payload +
                struct.pack(">I", zlib.crc32(tag + payload)))
    # Encode the supplier's grayscale grain with its original alpha in every texel.
    # Keep full RGB if a later surface material introduces colored grain.
    pixels = data[24:]
    if len(pixels) != 64 * 64 * 4:
        raise ValueError("Expected a 64 by 64 RGBA grain tile")
    grayscale = pixels[0::4] == pixels[1::4] == pixels[2::4]
    if grayscale:
        pixels = b"".join(pixels[i + 2:i + 4] for i in range(0, len(pixels), 4))
    stride = len(pixels) // 64
    rows = b"".join(b"\0" + pixels[i:i + stride] for i in range(0, len(pixels), stride))
    header = struct.pack(">2I5B", 64, 64, 8, 4 if grayscale else 6, 0, 0, 0)
    png = (bytes.fromhex("89504e470d0a1a0a") + chunk(b"IHDR", header) +
           chunk(b"IDAT", zlib.compress(rows, 9)) + chunk(b"IEND", b""))
    return colors, png


def color_resources(entries):
    colors = ET.Element("resources")
    for name, value in entries.items():
        ET.SubElement(colors, "color", name=name).text = value
    return encode(colors, generated_comment=False)


def native_strokes(glyph, layers, origin):
    def literal(value):
        value = str(value)
        return (value if any(c in value for c in ".eE") else value + ".0") + "f"

    lines = [f"// Generated from {SOURCE} by scripts/generate_brand_assets.py.",
             f"constexpr float intrinsic_dp = {literal(MARK_SIZE_DP)}, viewport = 512.0f;",
             f"constexpr float origin_x = {literal(origin)}, stroke_width = {literal(glyph.attrib['stroke-width'])};",
             "constexpr struct { float offset, opacity; bool main; } layers[] = {"]
    for layer in layers:
        main = "true" if layer.get("id") == "main" else "false"
        lines.append(f"    {{{literal(layer.attrib['x'])}, {literal(layer.attrib['stroke-opacity'])}, {main}}},")
    lines += ["};", f"constexpr int path_count = {len(glyph)};",
              "static bool build_paths(JNIEnv *e, const jobject (&paths)[path_count], jclass path) {"]
    for op, method, sig in (("M", "moveTo", "FF"), ("L", "lineTo", "FF"), ("C", "cubicTo", "FFFFFF")):
        lines.append(f'    const auto {op} = e->GetMethodID(path, "{method}", "({sig})V");')
        lines.append(f"    if (!{op}) return false;")
    for index, node in enumerate(glyph):
        for op, args in re.findall(r"([MLC])([^MLC]*)", node.attrib["d"]):
            values = re.findall(r"[-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?", args)
            lines += [f"    e->CallVoidMethod(paths[{index}], {op}, {', '.join(map(literal, values))});",
                      "    if (e->ExceptionCheck()) return false;"]
    return ("\n".join(lines + ["    return true;", "}", ""])).encode()


def assets(android_only=False):
    source = ROOT / SOURCE
    document = ET.parse(source).getroot()
    glyph = document.find(f"{SVG}defs/{SVG}g[@id='r']")
    mark = document.find(f"{SVG}g[@id='mark']")
    if document.get("viewBox") != "0 0 512 512" or glyph is None or mark is None:
        raise ValueError("Expected the canonical 512-square SVG, r and mark groups")
    translation = re.fullmatch(r"translate\(([-\d.]+) ([-\d.]+)\)", mark.get("transform", ""))
    if translation is None or [p.get("id") for p in glyph] != ["body", "leg"]:
        raise ValueError("Define two R paths and one shared optical translation")
    if [layer.get("id") for layer in mark] != ["far", "near", "main"]:
        raise ValueError("Expected far, near, main paint order")
    far, near, main = list(mark)
    # Fail closed on SVG features the native Path renderer does not implement.
    def attributes(element, allowed):
        if set(element.attrib) != set(allowed.split()):
            raise ValueError(f"Unsupported canonical SVG attributes on {element.tag}: {element.attrib}")
    attributes(document, "width height viewBox role aria-label")
    attributes(glyph, "id fill stroke-linecap stroke-linejoin stroke-width")
    attributes(mark, "id transform")
    if [element.tag for element in document] != [SVG + "circle", SVG + "defs", SVG + "g"]:
        raise ValueError("Expected only the canonical circle, glyph definitions and mark")
    definitions = document.find(SVG + "defs")
    if definitions.attrib or list(definitions) != [glyph]:
        raise ValueError("Expected one untransformed glyph definition")
    if document.get("width") != "512" or document.get("height") != "512":
        raise ValueError("The canonical SVG size must match its viewport")
    for path in glyph:
        if path.tag != SVG + "path":
            raise ValueError("Expected only path geometry in the glyph")
        attributes(path, "id d")
    for layer in mark:
        if layer.tag != SVG + "use":
            raise ValueError("Expected only glyph uses in the mark")
        attributes(layer, "id href x stroke stroke-opacity")
        if not 0 <= float(layer.attrib["stroke-opacity"]) <= 1:
            raise ValueError("Layer opacity must be between zero and one")
    if not 0 < float(glyph.attrib["stroke-width"]) < 512:
        raise ValueError("Stroke width must fit the canonical viewport")
    if any(layer.get("href") != "#r" for layer in mark) or main.get("x") != "0":
        raise ValueError("All layers must reuse the R, with main at the shared anchor")
    if float(translation[2]) != 0:
        raise ValueError("The native layered renderer requires a zero vertical root translation")
    if (glyph.get("fill"), glyph.get("stroke-linecap"), glyph.get("stroke-linejoin")) != ("none", "round", "round"):
        raise ValueError("The native layered renderer requires unfilled paths with round caps and joins")
    circle = document.find(SVG + "circle")
    if circle is None or [circle.get(name) for name in ("cx", "cy", "r")] != ["256", "256", "256"]:
        raise ValueError("The canonical mark requires its existing centered circular background")
    attributes(circle, "cx cy r fill")
    if any(re.fullmatch(r"#[0-9a-fA-F]{6}", color) is None for color in
           (circle.attrib["fill"], far.attrib["stroke"], near.attrib["stroke"], main.attrib["stroke"])):
        raise ValueError("Canonical SVG colors must use opaque six-digit RGB values")
    if far.get("stroke") != near.get("stroke"):
        raise ValueError("Both echoes must use the shared accent role")
    for path in glyph:
        validate_path(path.attrib["d"])
    roles, tile = component_surface()
    surface, ink, accent, light, dark, outline = roles
    output = {f"{RES}/drawable-nodpi/reverb_brand_grain_tile.png": tile}
    output[NATIVE_ART] = native_strokes(glyph, mark, translation[1])
    output[f"{RES}/values/colors.xml"] = color_resources({
        "reverb_window_light": light, "reverb_window_dark": dark, "reverb_brand_outline": outline,
        "reverb_brand_background": surface, "reverb_brand_main": ink, "reverb_brand_accent": accent,
        **{"launcher_" + role: "@color/reverb_brand_" + role for role in ("background", "main", "accent")},
    })
    # Android's public dynamic roles used by NativeSurfaceMaterial for dark ink and primary.
    for sdk, main, accent in ((31, "system_neutral2_100", "system_accent1_200"),
                              (34, "system_on_surface_dark", "system_primary_dark")):
        output[f"{RES}/values-v{sdk}/colors.xml"] = color_resources({
            "reverb_brand_main": "@android:color/" + main, "reverb_brand_accent": "@android:color/" + accent})
    plate = ET.Element("layer-list")
    ET.SubElement(plate, "item", android(drawable="@color/reverb_brand_background"))
    bitmap = ET.SubElement(plate, "item")
    ET.SubElement(bitmap, "bitmap", android(src="@drawable/reverb_brand_grain_tile", tileMode="repeat",
                                            filter="false", alpha="0.5"))
    output[f"{RES}/drawable/reverb_brand_plate.xml"] = encode(plate, generated_comment=False)
    background = ET.Element("layer-list")
    ET.SubElement(background, "item", android(drawable="@drawable/reverb_brand_plate"))
    output["app/src/main/res/drawable/ic_launcher_background.xml"] = encode(background)
    for variant, filename in (("color", "ic_launcher_foreground"),
                              ("mono", "ic_launcher_monochrome"),
                              ("compat_splash", "reverb_splash_foreground"),
                              ("splash", "reverb_splash_vector")):
        size = f"{MARK_SIZE_DP * (4 if variant == 'splash' else 1)}dp"
        vector = ET.Element("vector", android(width=size, height=size, viewportWidth="512", viewportHeight="512"))
        group = ET.SubElement(vector, "group", android(name="mark_root", translateX=translation[1], translateY=translation[2]))
        for layer in mark:
            name = layer.attrib["id"]
            x = near.attrib["x"] if variant == "splash" and name == "far" else layer.attrib["x"]
            child = ET.SubElement(group, "group", android(name="main_r" if name == "main" else name + "_echo", translateX=x))
            for path in glyph:
                color = "#FFFFFFFF" if variant == "mono" else "@color/launcher_" + ("main" if name == "main" else "accent")
                # Both splash paths draw directly on a day/night window instead of the brand plate.
                if variant in ("compat_splash", "splash") and name == "main":
                    color = "@color/reverb_splash_compat_main"
                alpha = "0" if variant == "splash" and name != "main" else layer.attrib["stroke-opacity"]
                ET.SubElement(child, "path", android(
                    name=name + "_" + path.attrib["id"], pathData=path.attrib["d"],
                    fillColor="@android:color/transparent", strokeColor=color, strokeAlpha=alpha,
                    strokeWidth=glyph.attrib["stroke-width"], strokeLineCap=glyph.attrib["stroke-linecap"],
                    strokeLineJoin=glyph.attrib["stroke-linejoin"],
                ))
        output[f"app/src/main/res/drawable/{filename}.xml"] = encode(vector)
    for name, prop, start, end in (
        ("far_translate", "translateX", near.attrib["x"], far.attrib["x"]),
        ("far_alpha", "strokeAlpha", "0", far.attrib["stroke-opacity"]),
        ("near_alpha", "strokeAlpha", "0", near.attrib["stroke-opacity"]),
    ):
        output[f"app/src/main/res/animator/reverb_splash_{name}.xml"] = encode(ET.Element("objectAnimator", android(
            duration="960", interpolator="@interpolator/reverb_splash_reveal", propertyName=prop,
            valueFrom=start, valueTo=end, valueType="floatType",
        )))
    for path in (ROOT / "app/src").glob("*/res/values*/*.xml"):
        for entry in ET.parse(path).getroot():
            kind = entry.get("type") if entry.tag == "item" else entry.tag
            if kind == "color" and entry.get("name", "").startswith(("launcher_", "reverb_brand_")):
                if path.relative_to(ROOT).as_posix() not in output:
                    raise ValueError(f"Brand color override outside canonical/generated palette: {path.relative_to(ROOT)}")
    for name, (background, dark_navigation_icons, main_ink) in SPLASH_PALETTES.items():
        palette = ET.Element("resources")
        ET.SubElement(palette, "color", name="reverb_splash_background").text = background
        ET.SubElement(palette, "bool", name="reverb_splash_dark_navigation_icons").text = dark_navigation_icons
        ET.SubElement(palette, "color", name="reverb_splash_compat_main").text = main_ink
        output[name] = encode(palette, generated_comment=False)
    wrappers = brand_wrapper_specs()
    for name, expected in wrappers.items():
        try:
            actual = ET.parse(ROOT / name).getroot()
        except (OSError, ET.ParseError) as error:
            raise ValueError(f"Cannot read canonical brand wrapper: {name}") from error
        if ET.canonicalize(ET.tostring(actual), strip_text=True) != ET.canonicalize(
                ET.tostring(expected), strip_text=True):
            raise ValueError(f"Brand wrapper does not match the canonical recipe: {name}")

    # Android merges resources by type/name, regardless of source set, qualifier or extension.
    # The exact v26/v33 adaptive pairs are both managed, including each round alias.
    managed_geometry = {name for name in output
                        if name.startswith("app/src/main/res/") and resource_key(Path(name))[0] in ("drawable", "animator")}
    managed_geometry |= set(wrappers)
    geometry = {resource_key(Path(name)) for name in managed_geometry}
    for path in (ROOT / "app/src").glob("*/res/*/*"):
        if not path.is_file():
            continue
        key = resource_key(path)
        relative = path.relative_to(ROOT).as_posix()
        if key in geometry and relative not in managed_geometry:
            raise ValueError(f"Brand geometry override outside generated resources: {relative}")
        if key[0] == "values" and path.suffix == ".xml":
            for entry in ET.parse(path).getroot():
                key = (entry.get("type") if entry.tag == "item" else entry.tag, entry.get("name"))
                if key in {("color", "reverb_splash_background"), ("color", "reverb_splash_compat_main"),
                           ("bool", "reverb_splash_dark_navigation_icons")} and relative not in SPLASH_PALETTES:
                    raise ValueError(f"Splash color override outside canonical palette: {relative}")
                if key in geometry:
                    raise ValueError(f"Brand geometry override outside generated resources: {relative}")
    if not android_only:
        output["fastlane/metadata/android/en-US/images/icon.png"] = subprocess.check_output(
            ["rsvg-convert", "--width", "512", "--height", "512", str(source)], stderr=subprocess.PIPE)
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Report drift without writing")
    parser.add_argument("--android-only", action="store_true",
                        help="Check/generate all runtime assets without the optional store PNG renderer")
    args = parser.parse_args()
    output = assets(android_only=args.android_only)
    changed = [name for name, data in output.items() if not (ROOT / name).exists() or (ROOT / name).read_bytes() != data]
    if args.check:
        if changed:
            raise SystemExit("Regenerate brand assets: " + ", ".join(changed))
        print(f"All {len(output)} generated brand assets match the Reverb SVG and native-components surface")
    else:
        for name in changed:
            (ROOT / name).parent.mkdir(parents=True, exist_ok=True)
            (ROOT / name).write_bytes(output[name])
        print(f"Updated {len(changed)} brand assets from the Reverb SVG and native-components surface")


if __name__ == "__main__":
    main()
