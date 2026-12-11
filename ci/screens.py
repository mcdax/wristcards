#!/usr/bin/env python3
"""Screenshots of the screens in ci/screens.json on every display configuration, for the /screens PR collage.

Usage: screens.py <adb serial> <apk> <demo collection.anki2> <output dir> [screen names, comma-separated]
Installs the APK fresh, loads the demo collection (sync off) and stores <output>/<display>/<screen>.png.
Without names all screens are taken.
"""
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SERIAL = None  # set by main() or by a script that imports this one (ci/round_test.py)
PKG = "de.mcdax.wristcards"
CONFIG = json.load(open(os.path.join(os.path.dirname(__file__), "screens.json")))
PREFS = ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>"
         "<boolean name=\"syncOnOpen\" value=\"false\" /><boolean name=\"syncOnDeckExit\" value=\"false\" /></map>")
# State after "Sign out" (SyncCredentials.clear): the debug build's built-in account is not used either.
SIGNED_OUT = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><boolean name=\"signedOut\" value=\"true\" /></map>"
# A user past the first cards: the "Tap to show answer" hint is no longer shown.
HINTS_SEEN = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><int name=\"revealsSeen\" value=\"99\" /></map>"


def adb(*args, binary=False, input_text=None):
    r = subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True, text=not binary, timeout=120,
                       **({"input": input_text} if input_text is not None else {"stdin": subprocess.DEVNULL}))
    if r.returncode != 0:
        raise RuntimeError(f"adb {args!r}: {r.stderr!r}")
    return r.stdout


def sh(cmd):
    return adb("shell", cmd)


def slug(name):
    return re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")


def tap_text(pattern, size):
    """Taps the first node whose text matches; scrolls down a bit at a time until it shows up.
    Up to 25 steps: long settings pages with large font on a small watch need more than 10."""
    for _ in range(25):
        sh("uiautomator dump /sdcard/screens.xml >/dev/null")
        for n in ET.fromstring(sh("cat /sdcard/screens.xml")).iter("node"):
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            if not re.search(pattern, n.get("text", "")):
                continue
            # Tap the part of the node that lies well inside the round display (a button at the bottom edge
            # may be half outside); if none of it does, scroll and look again.
            top, bottom = max(y1, int(size * 0.15)), min(y2, int(size * 0.85))
            if top < bottom:
                sh(f"input tap {(x1 + x2) // 2} {(top + bottom) // 2}")
                return
        sh(f"input swipe {size // 2} {int(size * 0.7)} {size // 2} {int(size * 0.4)} 1000")
        time.sleep(0.8)
    raise RuntimeError(f"no node with text {pattern!r}")


def run_step(step, size):
    kind, *a = step
    px = lambda f: int(f * size)  # noqa: E731
    if kind == "tap":
        sh(f"input tap {px(a[0])} {px(a[1])}")
    elif kind == "swipe":
        sh(f"input swipe {px(a[0])} {px(a[1])} {min(px(a[2]), size - 2)} {px(a[3])} {a[4]}")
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
    adb("shell", "cat > /data/local/tmp/screens-hints-seen.xml", input_text=HINTS_SEEN)
    sh("chmod 644 /data/local/tmp/screens.anki2 /data/local/tmp/screens-prefs.xml /data/local/tmp/screens-signed-out.xml"
       " /data/local/tmp/screens-hints-seen.xml")
    sh(f"cmd locale set-app-locales {PKG} --locales en-US")
    sh(f"run-as {PKG} sh -c 'mkdir -p files shared_prefs && cp /data/local/tmp/screens-prefs.xml shared_prefs/settings.xml'")
    media = demo.replace(".anki2", ".media")
    if os.path.isdir(media):
        adb("push", media + "/.", "/data/local/tmp/screens-media/")
        sh(f"chmod -R 755 /data/local/tmp/screens-media; run-as {PKG} sh -c 'mkdir -p files/collection.media && cp /data/local/tmp/screens-media/* files/collection.media/'")
    # Keep the display fully on: otherwise it dims after a few seconds and the screenshots come out grey,
    # and the first tap would only wake it instead of reaching the app.
    sh("svc power stayon true; settings put system screen_off_timeout 1800000; input keyevent WAKEUP")


def set_display(display):
    sh(f"wm size {display['size']}x{display['size']}; wm density {display['density']}; settings put system font_scale {display['font']}")
    time.sleep(2)


def reset_display():
    sh("wm size reset; wm density reset; settings put system font_scale 1.0")


def open_screen(screen, size):
    """Starts the app fresh (demo collection, hint counters reset) and runs the screen's steps; raises on failure."""
    sh(f"am force-stop {PKG}; run-as {PKG} sh -c 'rm -f files/collection.anki2-wal files/collection.anki2-shm"
       f" shared_prefs/sync_auth.xml shared_prefs/ui_hints.xml; cp /data/local/tmp/screens.anki2 files/collection.anki2'")
    if screen.get("signed_out"):
        sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/screens-signed-out.xml shared_prefs/sync_auth.xml'")
    if screen.get("hints_seen"):
        sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/screens-hints-seen.xml shared_prefs/ui_hints.xml'")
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
    install(apk, demo)
    try:
        for display in CONFIG["displays"]:
            set_display(display)
            folder = os.path.join(out, slug(display["name"]))
            os.makedirs(folder, exist_ok=True)
            for screen in CONFIG["screens"]:
                if only and screen["name"] not in only:
                    continue
                try:
                    open_screen(screen, display["size"])
                except Exception as e:  # noqa: BLE001 - the collage marks the screen as failed
                    print(f"{display['name']} / {screen['name']}: {e}", flush=True)
                open(os.path.join(folder, slug(screen["name"]) + ".png"), "wb").write(screencap())
            print("done", display["name"], flush=True)
    finally:
        reset_display()


if __name__ == "__main__":
    main()
