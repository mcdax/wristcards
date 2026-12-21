#!/usr/bin/env python3
"""Screenshots of the screens in ci/screens.json on every display configuration, for the /screens PR collage.

Usage: screens.py <adb serial> <apk> <demo collection.anki2> <output dir> [screen names, comma-separated] [emulator]
                  [--reuse <dir>] [--store <dir>] [--env <text>]
Installs the APK fresh, loads the demo collection (sync off) and stores <output>/<display>/<screen>.png.
Without names all screens are taken. The emulator (ci/screens_config.py, default "round") selects the displays.
A screen that cannot be opened is tried once more from a fresh start; if that fails too, no screenshot is stored
(it would show some other page) but <output>/<display>/<screen>.failed with the error, which the collage shows as
"failed" (or as "new" if only the base branch's APK could not open it). The time of every screen (reset, start, steps,
capture) goes to the log and, on GitHub, to the step summary.

Screens that start alike (same deck, extras, tips ...) and whose steps continue those of another one are taken in one
sequence (e.g. "answer", then "answer scrolled" from there): the app starts once per sequence. A screen of a sequence
that fails is taken on its own again.

Every screenshot has a key: a hash of everything it depends on (the APK file, the screen's entry in screens.json, the
display, the emulator, these scripts and --env, which names the system image, emulator and demo collection versions).
--store <dir> also writes each screenshot as <dir>/<key>.png. --reuse <dir> copies a screenshot found there under its
key instead of taking it. A screen that could not be opened is not stored (the failure may have been a fluke), so a
run that reuses takes it again. Only the trusted warm-up workflow stores (.github/workflows/warm-up.yml: the "before"
screenshots of each commit of the default branch); screens.yml reuses them for the "before" side. Keys that match mean
the same inputs, so a reused screenshot is the one this run would take.
"""
import argparse
import hashlib
import json
import os
import re
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, DEVICES, displays, slug  # noqa: E402
from tips import hints_xml  # noqa: E402

SERIAL = None  # set by main() or by a script that imports this one (ci/round_test.py)
PKG = "de.mcdax.wristcards"
PREFS = ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>"
         "<boolean name=\"syncOnOpen\" value=\"false\" /><boolean name=\"syncOnDeckExit\" value=\"false\" /></map>")
# State after "Sign out" (SyncCredentials.clear): the debug build's built-in account is not used either.
SIGNED_OUT = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><boolean name=\"signedOut\" value=\"true\" /></map>"
# Debug-build intent extra that opens a page with its back stack (MainActivity, "route" in screens.json). Debug APKs
# built before it existed (the base branch of older pull requests) ignore it; install() checks the APK for the name.
ROUTE_EXTRA = "debugRoute"
ROUTE = re.compile(r"[A-Za-z]+(/[A-Za-z]+)*")
ROUTES = False  # set by install(): whether the installed APK knows ROUTE_EXTRA
# The screen counts as ready once it has not changed for this long (seconds) after the start, at most START_MAX.
SETTLE = 1.2
START_MAX = 6.0
# What a screenshot depends on besides the APK, the screen and the display (see shot_key).
SCRIPTS = ("screens.py", "screens_config.py", "tips.py", "make_demo_collection.py", "emulator_clock.sh",
           "create_avd.sh", "boot_emulator.sh", "screens_env.sh")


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


def ui_dump(tries=3):
    """The current UI tree as XML text.
    The previous dump is removed first: if uiautomator fails (it can while something animates), reading the file
    would return the tree of an earlier screen, which tap_text would take for a swipe that moved nothing. A failed
    dump (error exit, no file or an incomplete one) is tried again after a short pause."""
    error = None
    for _ in range(tries):
        try:
            out = sh("rm -f /sdcard/screens.xml; uiautomator dump /sdcard/screens.xml")
            xml = sh("cat /sdcard/screens.xml")
            if "</hierarchy>" in xml:
                return xml
            error = f"incomplete dump ({out.strip()!r})"
        except RuntimeError as e:  # uiautomator exited with an error, or wrote no file
            error = e
        time.sleep(0.5)
    raise RuntimeError(f"uiautomator dump failed {tries} times: {error}")


def find_bounds(xml, pattern):
    """Bounds (x1, y1, x2, y2) of the first node in a UI dump whose text matches, or None."""
    for n in ET.fromstring(xml).iter("node"):
        if re.search(pattern, n.get("text", "")):
            return tuple(map(int, re.findall(r"\d+", n.get("bounds"))))
    return None


def node_bounds(pattern):
    """Bounds (x1, y1, x2, y2) of the first node on screen whose text matches, or None."""
    return find_bounds(ui_dump(), pattern)


def settled_bounds(pattern, tries=6):
    """(bounds or None, last UI dump): bounds like node_bounds, but only once the node stands still: a list still
    settling after a swipe would move another row under the tap (seen on the square watch: a deck opened instead
    of the settings)."""
    xml = ui_dump()
    last = find_bounds(xml, pattern)
    for _ in range(tries):
        if last is None:
            return None, xml
        time.sleep(0.3)
        xml = ui_dump()
        now = find_bounds(xml, pattern)
        if now == last:
            return now, xml
        last = now
    return last, xml


def tap_text(pattern, size):
    """Taps the first node whose text matches; scrolls down a bit at a time until it shows up.
    Up to 25 steps: long settings pages with large font on a small watch need more than 10. Stops early when two
    swipes in a row changed nothing on screen (end of the list, or a page that does not scroll): the node is not
    there. One unchanged dump is not enough, since a list that is still loading may ignore a single swipe."""
    width, height = dims(size)
    previous, unchanged = None, 0
    for _ in range(25):
        found, xml = settled_bounds(pattern)
        if found:
            x1, y1, x2, y2 = found
            # Tap the part of the node that lies well inside the round display (a button at the bottom edge
            # may be half outside); if none of it does, scroll and look again.
            top, bottom = max(y1, int(height * 0.15)), min(y2, int(height * 0.85))
            if top < bottom:
                sh(f"input tap {(x1 + x2) // 2} {(top + bottom) // 2}")
                return
        unchanged = unchanged + 1 if xml == previous else 0
        if unchanged == 2:
            raise RuntimeError(f"no node with text {pattern!r} to tap (two swipes in a row moved nothing)")
        previous = xml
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


def knows_route(apk):
    """Whether the APK handles ROUTE_EXTRA: its name is in the dex string table of the code that reads it."""
    with zipfile.ZipFile(apk) as z:
        return any(ROUTE_EXTRA.encode() in z.read(n) for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n))


def install(apk, demo):
    """Fresh install with the demo collection and English UI, so every run sees identical data."""
    global ROUTES
    ROUTES = knows_route(apk)
    print(f"{apk}: {'knows' if ROUTES else 'predates'} the {ROUTE_EXTRA} extra", flush=True)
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


def effective(screen):
    """(start parameters, steps) of a screen as the installed APK runs it. A screen with a "route" opens that page
    through ROUTE_EXTRA and then runs its steps; an APK that predates the extra starts on the deck list and runs
    "steps_without_route" instead (the taps a user would make)."""
    params = {k: v for k, v in screen.items() if k not in ("name", "group", "steps", "steps_without_route", "route")}
    if "route" in screen and ROUTES:
        if not isinstance(screen["route"], str) or not ROUTE.fullmatch(screen["route"]):
            raise ValueError(f"route {screen['route']!r} of {screen['name']!r} (allowed: {ROUTE.pattern})")
        return {**params, "route": screen["route"]}, screen["steps"]
    if "route" in screen:
        return params, screen.get("steps_without_route", screen["steps"])
    return params, screen["steps"]


def blank(frame):
    """Whether a raw screencap (header, then 4 bytes per pixel) shows one colour only, e.g. a page still loading."""
    width, height = struct.unpack("<II", frame[:8]) if len(frame) >= 8 else (0, 0)
    if width * height == 0 or len(frame) < 12 + width * height * 4:
        return True  # not a complete screencap: does not count as settled either
    pixels = frame[len(frame) - width * height * 4:]
    return pixels == pixels[:4] * (width * height)


def wait_settled():
    """Waits until the screen has not changed for SETTLE seconds, at most START_MAX seconds.
    Instead of a fixed pause after the start: the app is usually ready long before. A screen of one colour (a study
    view still loading its card) never counts as ready. Compares raw screencaps, which are cheaper than PNGs."""
    start = time.monotonic()
    last, since = None, start
    while time.monotonic() - start < START_MAX:
        frame = adb("exec-out", "screencap", binary=True)
        now = time.monotonic()
        if frame != last or blank(frame):
            last, since = frame, now
        elif now - since >= SETTLE:
            return
        time.sleep(0.15)
    print(f"screen still changing after {START_MAX:.0f} s", flush=True)


def open_screen(screen, size, times=None):
    """Starts the app fresh (demo collection, hint counters reset) and runs the screen's steps; raises on failure.
    Every intro tip counts as seen (ci/tips.py) except those the screen lists under "tips"; hints_seen also ends the
    "Tap to show answer" hint of the first cards. `times`, if given, collects the seconds of each phase."""
    times = {} if times is None else times
    params, steps = effective(screen)
    start = time.monotonic()
    sh(f"am force-stop {PKG}; run-as {PKG} sh -c 'rm -f files/collection.anki2-wal files/collection.anki2-shm"
       f" shared_prefs/sync_auth.xml shared_prefs/ui_hints.xml; cp /data/local/tmp/screens.anki2 files/collection.anki2'")
    if params.get("signed_out"):
        sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/screens-signed-out.xml shared_prefs/sync_auth.xml'")
    tips = params.get("tips", [])
    adb("shell", "cat > /data/local/tmp/screens-hints.xml; chmod 644 /data/local/tmp/screens-hints.xml",
        input_text=hints_xml(unseen=tips, reveals_seen=params.get("hints_seen", False), synced="complication" in tips))
    sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/screens-hints.xml shared_prefs/ui_hints.xml'")
    extras = (f" --es deck '{params['deck']}'" if "deck" in params else "") + \
             (f" --es {ROUTE_EXTRA} {params['route']}" if "route" in params else "") + " " + params.get("extras", "")
    times["reset"] = times.get("reset", 0) + time.monotonic() - start
    start = time.monotonic()
    sh(f"input keyevent WAKEUP; am start -W -n {PKG}/.MainActivity{extras} >/dev/null")
    wait_settled()
    times["start"] = times.get("start", 0) + time.monotonic() - start
    run_steps(steps, size, times)


def run_steps(steps, size, times):
    start = time.monotonic()
    try:
        for step in steps:
            run_step(step, size)
    finally:
        times["steps"] = times.get("steps", 0) + time.monotonic() - start


def screencap():
    return adb("exec-out", "screencap", "-p", binary=True)


def file_hash(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def shot_key(screen, display, device, apk_hash, env):
    """Hash of everything a screenshot depends on. The screen's and display's names are left out (renaming one
    changes nothing on screen); the emulator's AVD (cache key, image, profile) is in DEVICES."""
    here = os.path.dirname(os.path.abspath(__file__))
    scripts = {name: file_hash(os.path.join(here, name)) for name in SCRIPTS
               if os.path.exists(os.path.join(here, name))}
    data = {"screen": {k: v for k, v in screen.items() if k not in ("name", "group")},
            "display": {k: v for k, v in display.items() if k != "name"},
            "device": device, "emulator": DEVICES[device], "scripts": scripts, "apk": apk_hash, "env": env}
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


class Shots:
    """Where the results of one display go: <folder>/<screen>.png or .failed, and screenshots also <store>/<key>.png."""

    def __init__(self, folder, store, keys):
        self.folder, self.store, self.keys = folder, store, keys

    def save(self, screen, data, failed):
        ext = ".failed" if failed else ".png"
        paths = [os.path.join(self.folder, slug(screen["name"]) + ext)]
        if self.store and not failed:
            paths.append(os.path.join(self.store, self.keys[screen["name"]] + ext))
        for path in paths:
            open(path, "wb").write(data)


def take(screen, display, shots, attempts=2, times=None, error=None):
    """One screenshot from a fresh start: <screen>.png, or <screen>.failed if the screen cannot be opened in
    `attempts` tries. Returns (failed?, seconds per phase)."""
    times = {} if times is None else times
    for attempt in range(1, attempts + 1):
        try:
            open_screen(screen, display, times)
            error = None
            break
        except Exception as e:  # noqa: BLE001 - retried, then marked as failed
            error = e
            print(f"{display['name']} / {screen['name']}: attempt {attempt}: {e}", flush=True)
    start = time.monotonic()
    if error is None:
        shots.save(screen, screencap(), False)
    else:
        # No screenshot: it would show whatever page the steps got stuck on, looking like a result.
        shots.save(screen, f"{error}\n".encode(), True)
    times["capture"] = time.monotonic() - start
    return error is not None, times


def sequences(screens):
    """The screens in sequences: in each, the screens start alike and every screen's steps begin with all steps of
    the one before, so they are taken one after the other from a single start. Order of screens.json otherwise."""
    result = []
    # Fewest steps first, so a screen joins the sequence of the one whose steps it continues.
    for screen in sorted(screens, key=lambda s: len(effective(s)[1])):
        params, steps = effective(screen)
        for seq in result:
            last_params, last_steps = effective(seq[-1])
            if last_params == params and steps[:len(last_steps)] == last_steps:
                seq.append(screen)
                break
        else:
            result.append([screen])
    order = [s["name"] for s in screens]
    return sorted(result, key=lambda seq: order.index(seq[0]["name"]))


def take_sequence(seq, display, shots):
    """Takes the screens of a sequence from one start. If a step fails, that screen (its second try) and the rest
    of the sequence are taken on their own from a fresh start. Returns [(screen, failed?, seconds per phase)]."""
    rows = []
    times = {}
    done_steps = []
    for i, screen in enumerate(seq):
        steps = effective(screen)[1]
        try:
            if i == 0:
                open_screen(screen, display, times)
            else:
                run_steps(steps[len(done_steps):], display, times)
        except Exception as e:  # noqa: BLE001 - this one gets its second try alone, the rest start fresh
            print(f"{display['name']} / {screen['name']}: attempt 1 (in a sequence): {e}", flush=True)
            rows.append((screen, *take(screen, display, shots, attempts=1, times=times, error=e)))
            rows += [(s, *take(s, display, shots)) for s in seq[i + 1:]]
            return rows
        start = time.monotonic()
        shots.save(screen, screencap(), False)
        times["capture"] = time.monotonic() - start
        rows.append((screen, False, times))
        times, done_steps = {}, steps
    return rows


def report(rows, label):
    """Per-screen times in the log and, on GitHub, in the step summary (slowest first)."""
    phases = ("reset", "start", "steps", "capture")
    total = sum(sum(t.values()) for *_, t in rows)
    failed = sum(1 for _, _, r, _ in rows if r == "failed")
    reused = sum(1 for _, _, r, _ in rows if r == "reused")
    print(f"{label}: {len(rows)} screenshots in {total:.0f} s, {failed} failed, {reused} reused", flush=True)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary or not rows:
        return
    with open(summary, "a") as f:
        f.write(f"\n#### Screens {label}: {len(rows)} in {total:.0f} s, {failed} failed, {reused} reused from the"
                " warm-up\n\n| display | screen | " + " | ".join(phases) + " | total | result |\n"
                "|---|---|" + "---:|" * (len(phases) + 1) + "---|\n")
        for display, screen, result, t in sorted(rows, key=lambda r: -sum(r[3].values())):
            f.write(f"| {display} | {screen} | " + " | ".join(f"{t.get(p, 0):.1f}" for p in phases)
                    + f" | {sum(t.values()):.1f} | {'**failed**' if result == 'failed' else result} |\n")


def main():
    global SERIAL
    parser = argparse.ArgumentParser(description="Screenshots of ci/screens.json (see the top of this file).")
    parser.add_argument("serial")
    parser.add_argument("apk")
    parser.add_argument("demo")
    parser.add_argument("out")
    parser.add_argument("only", nargs="?", default="")
    parser.add_argument("device", nargs="?", default="round")
    parser.add_argument("--reuse", help="directory with <key>.png screenshots to copy instead of taking them")
    parser.add_argument("--store", help="directory to write every screenshot to as <key>.png")
    parser.add_argument("--env", default="", help="system image, emulator and demo versions (ci/screens_env.sh)")
    args = parser.parse_args()
    SERIAL = args.serial
    only = set(filter(None, args.only.split(",")))
    device = args.device
    apk_hash = file_hash(args.apk)
    if args.store:
        os.makedirs(args.store, exist_ok=True)
    installed = False  # only once a screenshot is really taken: nothing to install if all are reused
    rows = []
    # The timing table is written even if the run or the reset of the display fails.
    try:
        try:
            for display in displays(device):
                folder = os.path.join(args.out, slug(display["name"]))
                os.makedirs(folder, exist_ok=True)
                chosen = [s for s in CONFIG["screens"] if not only or s["name"] in only]
                keys = {s["name"]: shot_key(s, display, device, apk_hash, args.env) for s in chosen}
                shots = Shots(folder, args.store, keys)
                todo = []
                for screen in chosen:
                    stored = os.path.join(args.reuse, keys[screen["name"]] + ".png") if args.reuse else None
                    if stored and os.path.isfile(stored):
                        shots.save(screen, open(stored, "rb").read(), False)
                        rows.append((display["name"], screen["name"], "reused", {}))
                    else:
                        todo.append(screen)
                if not todo:
                    print("done", display["name"], "(all reused)", flush=True)
                    continue
                if not installed:
                    install(args.apk, args.demo)
                    if DEVICES.get(device, {}).get("status_bar"):
                        freeze_status_bar()
                    installed = True
                set_display(display)
                for seq in sequences(todo):
                    for screen, failed, times in take_sequence(seq, display, shots):
                        rows.append((display["name"], screen["name"], "failed" if failed else "ok", times))
                        print(f"{display['name']} / {screen['name']}: {'FAILED' if failed else 'ok'} "
                              + " ".join(f"{k} {v:.1f}s" for k, v in times.items()), flush=True)
                print("done", display["name"], flush=True)
        finally:
            if installed:
                reset_display()
    finally:
        report(rows, os.path.basename(os.path.normpath(args.out)))


if __name__ == "__main__":
    main()
