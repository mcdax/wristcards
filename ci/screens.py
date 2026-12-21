#!/usr/bin/env python3
"""Screenshots of the screens in ci/screens.json on every display configuration, for the /screens PR collage.

Usage: screens.py <adb serial> <apk> <demo collection.anki2> <output dir> [screen names, comma-separated] [emulator]
Installs the APK fresh, loads the demo collection (sync off) and stores <output>/<display>/<screen>.png.
Without names all screens are taken. The emulator (ci/screens_config.py, default "round") selects the displays.
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, DEVICES, displays, slug  # noqa: E402
from tips import hints_xml  # noqa: E402

SERIAL = None  # set by main() or by a script that imports this one (ci/round_test.py)
PKG = "de.mcdax.wristcards"
PREFS = ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>"
         "<boolean name=\"syncOnOpen\" value=\"false\" /><boolean name=\"syncOnDeckExit\" value=\"false\" /></map>")
# State after "Sign out" (SyncCredentials.clear): the debug build's built-in account is not used either.
SIGNED_OUT = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><boolean name=\"signedOut\" value=\"true\" /></map>"


def adb(*args, binary=False, input_text=None):
    r = subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True, text=not binary, timeout=120,
                       **({"input": input_text} if input_text is not None else {"stdin": subprocess.DEVNULL}))
    if r.returncode != 0:
        raise RuntimeError(f"adb {args!r}: {r.stderr!r}")
    return r.stdout


def sh(cmd):
    return adb("shell", cmd)


def dims(size):
    """(width, height) in px of a display dict, or of a plain number for a display with equal sides."""
    if isinstance(size, dict):
        return (size["width"], size["height"]) if "width" in size else (size["size"], size["size"])
    return size if isinstance(size, tuple) else (size, size)


def node_bounds(pattern):
    """Bounds (x1, y1, x2, y2) of the first node whose text matches, or None."""
    sh("uiautomator dump /sdcard/screens.xml >/dev/null")
    for n in ET.fromstring(sh("cat /sdcard/screens.xml")).iter("node"):
        if re.search(pattern, n.get("text", "")):
            return tuple(map(int, re.findall(r"\d+", n.get("bounds"))))
    return None


def settled_bounds(pattern, tries=6):
    """Like node_bounds, but only once the node stands still: a list still settling after a swipe would move
    another row under the tap (seen on the square watch: a deck opened instead of the settings)."""
    last = node_bounds(pattern)
    for _ in range(tries):
        if last is None:
            return None
        time.sleep(0.3)
        now = node_bounds(pattern)
        if now == last:
            return now
        last = now
    return last


def tap_text(pattern, size):
    """Taps the first node whose text matches; scrolls down a bit at a time until it shows up.
    Up to 25 steps: long settings pages with large font on a small watch need more than 10."""
    width, height = dims(size)
    for _ in range(25):
        found = settled_bounds(pattern)
        if found:
            x1, y1, x2, y2 = found
            # Tap the part of the node that lies well inside the round display (a button at the bottom edge
            # may be half outside); if none of it does, scroll and look again.
            top, bottom = max(y1, int(height * 0.15)), min(y2, int(height * 0.85))
            if top < bottom:
                sh(f"input tap {(x1 + x2) // 2} {(top + bottom) // 2}")
                return
        sh(f"input swipe {width // 2} {int(height * 0.7)} {width // 2} {int(height * 0.4)} 1000")
        time.sleep(0.8)
    raise RuntimeError(f"no node with text {pattern!r}")


def run_step(step, size):
    kind, *a = step
    width, height = dims(size)
    x = lambda f: int(f * width)  # noqa: E731
    y = lambda f: int(f * height)  # noqa: E731
    if kind == "tap":
        sh(f"input tap {x(a[0])} {y(a[1])}")
    elif kind == "swipe":
        sh(f"input swipe {x(a[0])} {y(a[1])} {min(x(a[2]), width - 2)} {y(a[3])} {a[4]}")
    elif kind == "tap_text":
        tap_text(a[0], size)
    elif kind == "back":
        sh("input keyevent BACK")
    elif kind == "sleep":
        time.sleep(a[0])
        return
    else:
        raise ValueError(f"unknown step {kind}")
    time.sleep(1.2)


def install(apk, demo):
    """Fresh install with the demo collection and English UI, so every run sees identical data."""
    subprocess.run(["adb", "-s", SERIAL, "uninstall", PKG], capture_output=True)
    adb("install", "-r", apk)
    adb("push", demo, "/data/local/tmp/screens.anki2")
    adb("shell", "cat > /data/local/tmp/screens-prefs.xml", input_text=PREFS)
    adb("shell", "cat > /data/local/tmp/screens-signed-out.xml", input_text=SIGNED_OUT)
    sh("chmod 644 /data/local/tmp/screens.anki2 /data/local/tmp/screens-prefs.xml /data/local/tmp/screens-signed-out.xml")
    sh(f"cmd locale set-app-locales {PKG} --locales en-US")
    sh(f"run-as {PKG} sh -c 'mkdir -p files shared_prefs && cp /data/local/tmp/screens-prefs.xml shared_prefs/settings.xml'")
    media = demo.replace(".anki2", ".media")
    if os.path.isdir(media):
        adb("push", media + "/.", "/data/local/tmp/screens-media/")
        sh(f"chmod -R 755 /data/local/tmp/screens-media; run-as {PKG} sh -c 'mkdir -p files/collection.media && cp /data/local/tmp/screens-media/* files/collection.media/'")
    # Keep the display fully on: otherwise it dims after a few seconds and the screenshots come out grey,
    # and the first tap would only wake it instead of reaching the app.
    sh("svc power stayon true; settings put system screen_off_timeout 1800000; input keyevent WAKEUP")
    # Plain Android (no Wear OS) starts behind a lock screen.
    sh("locksettings set-disabled true >/dev/null 2>&1; wm dismiss-keyguard >/dev/null 2>&1; true")


def freeze_status_bar():
    """Plain Android has a status bar: SystemUI's demo mode gives it a fixed clock and fixed icons, otherwise
    every screenshot would differ from the one before (time, battery, notifications)."""
    demo = "am broadcast -a com.android.systemui.demo -e command"
    sh("settings put global sysui_demo_allowed 1")
    time.sleep(1)
    sh(f"{demo} enter >/dev/null; {demo} clock -e hhmm 1000 >/dev/null;"
       f" {demo} notifications -e visible false >/dev/null; {demo} battery -e level 100 -e plugged false >/dev/null;"
       f" {demo} network -e wifi show -e level 4 -e fully true >/dev/null; {demo} network -e mobile hide >/dev/null")


def set_display(display):
    """Sets size, density and font scale and checks that the emulator has the display's shape.

    The shape is a property of the emulator (its device profile), not of the size: the app asks
    Configuration.isScreenRound. A display taken on an emulator of the other shape would show the wrong layout.
    """
    width, height = dims(display)
    sh(f"wm size {width}x{height}; wm density {display['density']}; settings put system font_scale {display['font']}")
    time.sleep(2)
    config = sh("am get-config").splitlines()[0]
    is_round = "-round" in config
    if "round" not in config or is_round != display.get("round", True):
        raise RuntimeError(f"display {display['name']!r} expects a {'round' if display.get('round', True) else 'not round'}"
                           f" screen, the emulator reports: {config}")


def reset_display():
    sh("wm size reset; wm density reset; settings put system font_scale 1.0")


def open_screen(screen, size):
    """Starts the app fresh (demo collection, hint counters reset) and runs the screen's steps; raises on failure.
    Every intro tip counts as seen (ci/tips.py) except those the screen lists under "tips"; hints_seen also ends the
    "Tap to show answer" hint of the first cards."""
    sh(f"am force-stop {PKG}; run-as {PKG} sh -c 'rm -f files/collection.anki2-wal files/collection.anki2-shm"
       f" shared_prefs/sync_auth.xml shared_prefs/ui_hints.xml; cp /data/local/tmp/screens.anki2 files/collection.anki2'")
    if screen.get("signed_out"):
        sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/screens-signed-out.xml shared_prefs/sync_auth.xml'")
    tips = screen.get("tips", [])
    adb("shell", "cat > /data/local/tmp/screens-hints.xml; chmod 644 /data/local/tmp/screens-hints.xml",
        input_text=hints_xml(unseen=tips, reveals_seen=screen.get("hints_seen", False), synced="complication" in tips))
    sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/screens-hints.xml shared_prefs/ui_hints.xml'")
    extras = (f" --es deck '{screen['deck']}'" if "deck" in screen else "") + " " + screen.get("extras", "")
    sh(f"input keyevent WAKEUP; am start -W -n {PKG}/.MainActivity{extras} >/dev/null")
    time.sleep(3.5)
    for step in screen["steps"]:
        run_step(step, size)


def screencap():
    return adb("exec-out", "screencap", "-p", binary=True)


def main():
    global SERIAL
    SERIAL, apk, demo, out = sys.argv[1:5]
    only = set(filter(None, sys.argv[5].split(","))) if len(sys.argv) > 5 else set()
    device = sys.argv[6] if len(sys.argv) > 6 else "round"
    install(apk, demo)
    if DEVICES.get(device, {}).get("status_bar"):
        freeze_status_bar()
    try:
        for display in displays(device):
            set_display(display)
            folder = os.path.join(out, slug(display["name"]))
            os.makedirs(folder, exist_ok=True)
            for screen in CONFIG["screens"]:
                if only and screen["name"] not in only:
                    continue
                try:
                    open_screen(screen, display)
                except Exception as e:  # noqa: BLE001 - the collage marks the screen as failed
                    print(f"{display['name']} / {screen['name']}: {e}", flush=True)
                open(os.path.join(folder, slug(screen["name"]) + ".png"), "wb").write(screencap())
            print("done", display["name"], flush=True)
    finally:
        reset_display()


if __name__ == "__main__":
    main()
