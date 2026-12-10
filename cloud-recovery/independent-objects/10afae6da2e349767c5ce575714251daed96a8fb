#!/usr/bin/env python3
"""Run separately on preinstalled, idle English debug fixtures with onboarding complete.
Use an empty incident history and a matching Library with a visible WAV or FLAC recording. No installs, setup or Gradle.
Example: test-screen-trace.py SERIAL PACKAGE /tmp/reverb-main-trace
Repeat with the native fixture and a fresh evidence directory. Both must pass.
"""
import argparse
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

BASE = "app.smallthingz.reverb"
ACTIONS = {"library": ("Files",), "settings": ("Open settings", "Settings"),
           "incidents": ("Open incidents", "Incidents"), "back": ("Back",)}


def labels(xml, package):
    return labels_from_current(n for n in ET.fromstring(xml).iter("node") if n.get("package") == package)


def labels_from_current(nodes):
    return {value for node in nodes for value in (node.get("text"), node.get("content-desc")) if value}


def check_screen(screen, visible):
    required = {"home": ["One-shot", "Looping", "Files"],
                "library": ["Back"], "settings": ["Settings", "Back", "Done", "Theme", "Auto", "Light", "Dark"],
                "incidents": ["Back", "Incidents", "No incidents"]}[screen]
    missing = set(required) - visible
    if screen == "library":
        # Main retains Settings on its library bar, replacing Home's Incidents with Back.
        if not any(name.lower().endswith((".wav", ".flac")) for name in visible):
            missing.add("visible recording")
        if not visible.intersection(ACTIONS["settings"]):
            missing.add("Settings action")
        if visible.intersection({"Open incidents", "One-shot", "Looping"}):
            missing.add("Library must own foreground navigation")
    if missing:
        raise ValueError(f"{screen}: missing {sorted(missing)}")


def run(serial, package, out):
    out.mkdir(parents=True, exist_ok=False)

    def adb(*args):
        return subprocess.check_output(["adb", "-s", serial, *args], timeout=45)

    def shell(*args):
        return adb("shell", *args).decode()

    current_nodes = []

    def observe(tag):
        raw = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        start = raw.index(b"<?xml")
        xml = raw[start:raw.index(b"</hierarchy>", start) + len(b"</hierarchy>")]
        (out / f"{tag}.xml").write_bytes(xml)
        (out / f"{tag}.png").write_bytes(adb("exec-out", "screencap", "-p"))
        current_nodes[:] = [n for n in ET.fromstring(xml).iter("node") if n.get("package") == package]
        return labels(xml, package)

    def activate(action):
        # Labels may live on non-clickable descendants of the actual touch target.
        boxes = set()
        for node in current_nodes:
            if node.get("enabled") != "true":
                continue
            if not {node.get("text"), node.get("content-desc")}.intersection(ACTIONS[action]):
                continue
            bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
            if bounds:
                left, top, right, bottom = map(int, bounds.groups())
                if right > left and bottom > top:
                    boxes.add(((left + right) // 2, (top + bottom) // 2))
        if len(boxes) != 1:
            raise ValueError(f"{action}: expected one visible target, found {len(boxes)}")
        x, y = boxes.pop()
        shell("input", "tap", str(x), str(y))

    errors = []
    for screen in ("library", "settings", "incidents"):
        # First exercise the instrumentation entry point against the actual MainActivity.
        plan = f"await:navigation.{screen},activate:navigation.{screen},await:navigation.back,activate:navigation.back,await:navigation.library"
        raw = shell("am", "instrument", "-w", "-e", "plan", plan,
                    f"{package}/{BASE}.DebugUiInstrumentation")
        (out / f"{screen}-instrument.txt").write_text(raw)
        if "INSTRUMENTATION_CODE: -1" not in raw:
            errors.append(f"{screen}: debug instrumentation plan failed")

        # Independently repeat via the rendered user-facing controls.
        shell("am", "start", "-W", "-n", f"{package}/{BASE}.MainActivity")
        entered = False
        try:
            home = observe(screen + "-before")
            check_screen("home", home)
            activate(screen)
            entered = True
            panel = observe(screen)
            check_screen(screen, panel)
            activate("back")
            entered = False
            check_screen("home", observe(screen + "-returned"))
        except ValueError as error:
            errors.append(f"{screen}: {error}")
            if entered and not {"One-shot", "Looping"}.issubset(labels_from_current(current_nodes)):
                # Only dismiss a panel entered by this trace. No confirmation actions.
                shell("input", "keyevent", "4")
    (out / "result.json").write_text(json.dumps({"package": package, "failures": errors}, indent=2))
    if errors:
        sys.exit("\n".join(errors))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    parser.add_argument("package", type=lambda s: s if re.fullmatch(r"[A-Za-z0-9_.]+", s)
                        else parser.error("invalid Android package"))
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    run(args.serial, args.package, args.output)
