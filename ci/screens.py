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

Screens of one group that start alike (same deck, extras, tips ...) and whose steps continue those of another one are
taken in one sequence (e.g. "answer", then "answer scrolled" from there): the app starts once per sequence. If a screen
of a sequence fails, the screens of the sequence taken before it are discarded (they may show where things went
wrong already) and all of them are taken on their own from a fresh start.

A screen with "route" opens its page through a debug extra; the app logs whether it knew the route. An APK that
predates the extra, or does not know the route, gets the screen's "steps_without_route" instead (taps from the deck
list); a screen without them fails there rather than showing the deck list. "expect" (a regex) must match a text on
screen before the screenshot, otherwise the attempt fails.

Every screenshot has a key: a hash of everything it depends on (the APK file, the screen's entry in screens.json, the
display, the emulator, these scripts, the demo collection's content and the scheduler's day on the emulator
(ci/make_demo_collection.py), how the screen was taken (route or taps, the screens captured before it in its
sequence) and --env, which names the system image, emulator and emulator options). --store <dir> also writes each
screenshot as <dir>/<key>.png. --reuse <dir> copies a screenshot found there under its key instead of taking it.
A screen that could not be opened is not stored (the failure may have been a fluke), so a run that reuses takes it
again. Only the trusted warm-up workflow stores (.github/workflows/warm-up.yml: the "before" screenshots of each commit
of the default branch); screens.yml reuses them for the "before" side. Keys that match mean the same inputs, so a
reused screenshot is the one this run would take; anything that differs only means it is taken again.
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
from make_demo_collection import day, fingerprint  # noqa: E402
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
# The app logs "opened <route>" or "unknown <route>" under this tag (AppNav.kt).
ROUTE_LOG = "WristcardsRoute"
UNKNOWN_ROUTES = set()  # routes the installed APK reported as unknown: their screens use steps_without_route
# The screen counts as ready once it has not changed for this long (seconds) after the start. A screen still changing
# after START_MAX seconds fails the attempt.
SETTLE = 1.2
START_MAX = 8.0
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


def in_list(xml, pattern):
    """Whether the first node in a UI dump whose text matches is inside something that scrolls."""
    def search(node, scrolls):
        if re.search(pattern, node.get("text", "")) and node.tag == "node":
            return scrolls
        scrolls = scrolls or node.get("scrollable") == "true"
        return next((r for r in (search(child, scrolls) for child in node) if r is not None), None)
    return bool(search(ET.fromstring(xml), False))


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


def visible_texts(xml, limit=8):
    """The first texts of a UI dump, for error messages."""
    try:
        return [n.get("text") for n in ET.fromstring(xml).iter("node") if n.get("text")][:limit]
    except ET.ParseError:
        return []


def tap_text(pattern, size):
    """Taps the first node whose text matches; scrolls down a bit at a time until it shows up.
    Up to 25 steps: long settings pages with large font on a small watch need more than 10. Stops early when two
    swipes in a row changed nothing on screen (end of the list, or a page that does not scroll): the node is not
    there. One unchanged dump is not enough, since a list that is still loading may ignore a single swipe. The error
    names the texts on screen (e.g. a deck opened by a tap meant for the button below it)."""
    width, height = dims(size)
    previous, unchanged = None, 0
    for _ in range(25):
        found, xml = settled_bounds(pattern)
        if found:
            x1, y1, x2, y2 = found
            # A list row may be half outside the round display and takes no taps there: tap the part well inside, and
            # if there is none, scroll and look again. A node that is not in a list stays where it is. The rating
            # buttons reach down to the edge and take taps only where they are drawn, so hit their exact middle.
            top, bottom = max(y1, int(height * 0.15)), min(y2, int(height * 0.85))
            if not in_list(xml, pattern) and height * 0.05 <= (y1 + y2) / 2 <= height * 0.95:
                top, bottom = y1, y2
            if top < bottom:
                sh(f"input tap {(x1 + x2) // 2} {(top + bottom) // 2}")
                return
        unchanged = unchanged + 1 if xml == previous else 0
        if unchanged == 2:
            raise RuntimeError(f"no node with text {pattern!r} to tap (two swipes in a row moved nothing;"
                               f" on screen: {', '.join(map(repr, visible_texts(xml)))})")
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
    UNKNOWN_ROUTES.clear()
    print(f"{apk}: {'knows' if ROUTES else 'predates'} the {ROUTE_EXTRA} extra", flush=True)
    subprocess.run(["adb", "-s", SERIAL, "uninstall", PKG], capture_output=True)
    adb("install", "-r", apk)
    adb("push", demo, "/data/local/tmp/screens.anki2")
    adb("shell", "cat > /data/local/tmp/screens-prefs.xml", input_text=PREFS)
    adb("shell", "cat > /data/local/tmp/screens-signed-out.xml", input_text=SIGNED_OUT)
    sh("chmod 644 /data/local/tmp/screens.anki2 /data/local/tmp/screens-prefs.xml /data/local/tmp/screens-signed-out.xml")
    if int(sh("getprop ro.build.version.sdk")) >= 33:  # older ones have no language per app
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
    through ROUTE_EXTRA and then runs its steps; an APK that predates the extra, or reported the route as unknown,
    starts on the deck list and runs "steps_without_route" instead (the taps a user would make). Steps are None if
    the screen has no such taps: it cannot be opened with this APK."""
    params = {k: v for k, v in screen.items()
              if k not in ("name", "group", "steps", "steps_without_route", "route", "expect")}
    if "route" not in screen:
        return params, screen["steps"]
    if not isinstance(screen["route"], str) or not ROUTE.fullmatch(screen["route"]):
        raise ValueError(f"route {screen['route']!r} of {screen['name']!r} (allowed: {ROUTE.pattern})")
    if ROUTES and screen["route"] not in UNKNOWN_ROUTES:
        return {**params, "route": screen["route"]}, screen["steps"]
    return params, screen.get("steps_without_route")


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
    raise RuntimeError(f"screen still changing (or of one colour) after {START_MAX:.0f} s")


def route_opened(route, timeout=3.0):
    """Whether the app logged that it opened `route` (True) or did not know it (False). No line at all counts as
    unknown: the page would not be shown."""
    end = time.monotonic() + timeout
    while True:
        log = sh(f"logcat -d -s {ROUTE_LOG}:I")
        if f"opened {route}" in log:
            return True
        if f"unknown {route}" in log or time.monotonic() > end:
            return False
        time.sleep(0.3)


def check_expect(screen):
    """Fails unless the screen's "expect" (a regex) matches a text on screen, e.g. the page a route should open."""
    if screen.get("expect") and find_bounds(ui_dump(), screen["expect"]) is None:
        raise RuntimeError(f"expected text {screen['expect']!r} is not on screen")


def open_screen(screen, size, times=None):
    """Starts the app fresh (demo collection, hint counters reset) and runs the screen's steps; raises on failure.
    Every intro tip counts as seen (ci/tips.py) except those the screen lists under "tips"; hints_seen also ends the
    "Tap to show answer" hint of the first cards. `times`, if given, collects the seconds of each phase.
    Returns (start parameters, steps) as run: a route the app did not know is replaced by steps_without_route."""
    times = {} if times is None else times
    params, steps = effective(screen)
    if steps is None:
        raise RuntimeError(f"this APK cannot open route {screen['route']!r} and the screen has no steps_without_route")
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
             (f" --es {ROUTE_EXTRA} {params['route']}" if "route" in params else "") + " --es clock 10:09 " + params.get("extras", "")
    if "route" in params:
        sh("logcat -c 2>/dev/null; true")
    times["reset"] = times.get("reset", 0) + time.monotonic() - start
    start = time.monotonic()
    sh(f"input keyevent WAKEUP; am start -W -n {PKG}/.MainActivity{extras} >/dev/null")
    if "route" in params and not route_opened(params["route"], START_MAX):
        times["start"] = times.get("start", 0) + time.monotonic() - start
        UNKNOWN_ROUTES.add(params["route"])
        print(f"{screen['name']}: route {params['route']!r} unknown to this APK, falling back to steps_without_route",
              flush=True)
        return open_screen(screen, size, times)
    wait_settled()
    times["start"] = times.get("start", 0) + time.monotonic() - start
    run_steps(steps, size, times)
    return params, steps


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


def taken_how(params, steps, captured):
    """How a screen is taken, part of its key: start parameters and steps as run (with the route, or the taps instead)
    and the step counts at which earlier screens of the same start were captured (each capture is a pause)."""
    return {"start": params, "steps": steps, "captured": list(captured)}


def shot_key(screen, display, base, how):
    """Hash of everything a screenshot depends on: `base` (main: emulator, APK, scripts, demo collection, day, --env),
    the screen's entry and the display without their names (renaming one changes nothing on screen) and `how` it is
    taken (taken_how). The emulator's AVD (cache key, image, profile) is in DEVICES."""
    data = {"screen": {k: v for k, v in screen.items() if k not in ("name", "group")},
            "display": {k: v for k, v in display.items() if k != "name"}, "how": how, **base}
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def write(path, data):
    """Writes a file completely or not at all: a run cut short leaves at most a <name>.part, which the workflows do
    not upload."""
    part = path + ".part"
    with open(part, "wb") as f:
        f.write(data)
    os.replace(part, path)


class Shots:
    """Where the results of one display go: <folder>/<screen>.png or .failed, and screenshots also <store>/<key>.png
    (`key(screen, how)`, see shot_key)."""

    def __init__(self, folder, store, key):
        self.folder, self.store, self.key = folder, store, key
        self.stored = {}  # screen name: the file in store written for it

    def save(self, screen, data, failed, how=None):
        self.discard(screen)
        write(os.path.join(self.folder, slug(screen["name"]) + (".failed" if failed else ".png")), data)
        if self.store and not failed:
            path = os.path.join(self.store, self.key(screen, how) + ".png")
            write(path, data)
            self.stored[screen["name"]] = path

    def discard(self, screen):
        """Removes what save() wrote for the screen before."""
        paths = [os.path.join(self.folder, slug(screen["name"]) + ext) for ext in (".png", ".failed")]
        for path in paths + [self.stored.pop(screen["name"], None)]:
            if path and os.path.exists(path):
                os.remove(path)


def take(screen, display, shots, attempts=2, times=None, error=None, tried=0, label="alone"):
    """One screenshot from a fresh start: <screen>.png, or <screen>.failed if the screen cannot be opened in
    `attempts` tries (`tried` were made before, `error` is the last one's). Returns (failed?, seconds per phase)."""
    times = {} if times is None else times
    run = None
    for attempt in range(tried + 1, tried + attempts + 1):
        try:
            run = open_screen(screen, display, times)
            check_expect(screen)
            error = None
            break
        except Exception as e:  # noqa: BLE001 - retried, then marked as failed
            error = e
            print(f"{display['name']} / {screen['name']}: attempt {attempt} ({label}): {e}", flush=True)
    start = time.monotonic()
    if error is None:
        shots.save(screen, screencap(), False, taken_how(*run, []))
    else:
        # No screenshot: it would show whatever page the steps got stuck on, looking like a result.
        shots.save(screen, f"{error}\n".encode(), True)
    times["capture"] = times.get("capture", 0) + time.monotonic() - start
    return error is not None, times


def sequences(screens):
    """The screens in sequences: in each, the screens belong to the same group and start alike, and every screen's
    steps begin with all steps of the one before, so they are taken one after the other from a single start. Only
    within a group, so a run of some groups (screens.yml) forms the same sequences as a run of all (the warm-up).
    Order of screens.json otherwise."""
    result = []
    # Fewest steps first, so a screen joins the sequence of the one whose steps it continues.
    for screen in sorted(screens, key=lambda s: len(effective(s)[1] or [])):
        params, steps = effective(screen)
        for seq in result:
            last_params, last_steps = effective(seq[-1])
            if (steps is not None and last_steps is not None and seq[-1].get("group") == screen.get("group")
                    and last_params == params and steps[:len(last_steps)] == last_steps):
                seq.append(screen)
                break
        else:
            result.append([screen])
    order = [s["name"] for s in screens]
    return sorted(result, key=lambda seq: order.index(seq[0]["name"]))


def planned(seq):
    """How each screen of a sequence will be taken (taken_how), or None for one this APK cannot open."""
    result, captured = [], []
    for screen in seq:
        params, steps = effective(screen)
        result.append(None if steps is None else taken_how(params, steps, captured))
        captured = captured + [len(steps or [])]
    return result


def take_sequence(seq, display, shots):
    """Takes the screens of a sequence from one start. If one fails, the screens taken before it are discarded (the
    app may have been on a wrong page already) and every screen of the sequence is taken on its own from a fresh
    start; the failed one gets its second try. Returns {screen name: (failed?, seconds per phase)}."""
    results = {}
    times = {}
    run = None  # (start parameters, steps) as run up to the last capture
    captured = []
    for i, screen in enumerate(seq):
        try:
            if i == 0:
                run = open_screen(screen, display, times)
            else:
                params, steps = effective(screen)
                # After a route fell back to taps, the screen may no longer continue the one before.
                if steps is None or params != run[0] or steps[:len(run[1])] != run[1]:
                    raise RuntimeError("does not continue the screen before it any more (a route fell back to taps)")
                run_steps(steps[len(run[1]):], display, times)
                run = (params, steps)
            check_expect(screen)
        except Exception as e:  # noqa: BLE001 - the whole sequence is taken again, screen by screen
            print(f"{display['name']} / {screen['name']}: attempt 1{' (in a sequence)' if len(seq) > 1 else ''}: {e}",
                  flush=True)
            before = seq[:i]
            for s in before:
                shots.discard(s)
            if before:
                print(f"{display['name']}: discarded {', '.join(s['name'] for s in before)} (same sequence),"
                      " taking them again alone", flush=True)
            for s in before:
                results[s["name"]] = take(s, display, shots, times=results[s["name"]][1],
                                          label="alone, after a failure later in its sequence")
            results[screen["name"]] = take(screen, display, shots, attempts=1, times=times, error=e, tried=1)
            for s in seq[i + 1:]:
                results[s["name"]] = take(s, display, shots, label="alone, after a failure earlier in its sequence")
            return results
        start = time.monotonic()
        shots.save(screen, screencap(), False, taken_how(*run, captured))
        times["capture"] = time.monotonic() - start
        results[screen["name"]] = (False, times)
        captured = captured + [len(run[1])]
        times = {}
    return results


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


def emulator_day(demo):
    """The scheduler's day of the demo collection on the emulator's clock and time zone (ci/make_demo_collection.py)."""
    now, offset = sh("date +%s,%z").strip().split(",")
    minutes_west = -int(offset[0] + "1") * (int(offset[1:3]) * 60 + int(offset[3:5]))
    return day(demo, int(now), minutes_west), offset


def main():
    global SERIAL, ROUTES
    parser = argparse.ArgumentParser(description="Screenshots of ci/screens.json (see the top of this file).")
    parser.add_argument("serial")
    parser.add_argument("apk")
    parser.add_argument("demo")
    parser.add_argument("out")
    parser.add_argument("only", nargs="?", default="")
    parser.add_argument("device", nargs="?", default="round")
    parser.add_argument("--reuse", help="directory with <key>.png screenshots to copy instead of taking them")
    parser.add_argument("--store", help="directory to write every screenshot to as <key>.png")
    parser.add_argument("--env", default="", help="system image, emulator and its options (ci/screens_env.sh)")
    args = parser.parse_args()
    SERIAL = args.serial
    # Before the keys: they depend on whether screens with a route are opened through it.
    ROUTES = knows_route(args.apk)
    only = set(filter(None, args.only.split(",")))
    device = args.device
    here = os.path.dirname(os.path.abspath(__file__))
    demo = fingerprint(args.demo)
    today, offset = emulator_day(args.demo)
    print(f"demo collection {demo}, scheduler day {today} on the emulator (UTC offset {offset})", flush=True)
    base = {"device": device, "emulator": DEVICES[device], "apk": file_hash(args.apk), "env": args.env,
            "scripts": {name: file_hash(os.path.join(here, name)) for name in SCRIPTS
                        if os.path.exists(os.path.join(here, name))},
            "demo": demo, "day": today}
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
                shots = Shots(folder, args.store, lambda screen, how, d=display: shot_key(screen, d, base, how))
                todo = []
                for seq in sequences(chosen):
                    hows = planned(seq)
                    found = [os.path.join(args.reuse, shot_key(s, display, base, how) + ".png")
                             if args.reuse and how else None for s, how in zip(seq, hows)]
                    found = [path if path and os.path.isfile(path) else None for path in found]
                    # Up to the last screen not found the sequence is taken (from its start); the rest is copied.
                    last = max((i for i, path in enumerate(found) if path is None), default=-1)
                    for screen, how, path in list(zip(seq, hows, found))[last + 1:]:
                        with open(path, "rb") as f:
                            shots.save(screen, f.read(), False, how)
                        rows.append((display["name"], screen["name"], "reused", {}))
                    if last >= 0:
                        todo.append(seq[:last + 1])
                if not todo:
                    print("done", display["name"], "(all reused)", flush=True)
                    continue
                if not installed:
                    install(args.apk, args.demo)
                    if DEVICES.get(device, {}).get("status_bar"):
                        freeze_status_bar()
                    installed = True
                set_display(display)
                for seq in todo:
                    results = take_sequence(seq, display, shots)
                    for screen in seq:
                        failed, times = results[screen["name"]]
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
