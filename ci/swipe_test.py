#!/usr/bin/env python3
"""End-to-end gesture test against a running Wear OS emulator (454x454, debug build installed).

Usage: swipe_test.py <adb serial> <deck name>
Expects the test collection at /data/local/tmp/ci/collection.anki2; every case starts from a fresh copy of it.

Only what needs the real system is tested here: delivery of fast swipes, interception of the back gesture,
keys and the rating lock under real timing. The full grid of start points, angles and distances is covered
by the JVM test GesturesTest. The debug build logs each gesture decision under the tag AnkiBack
("result ..."); a case passes only if that matches and the app is still alive in the foreground.

Gestures are sent in one of two ways:
- input: `input swipe` / `input motionevent`, one command per step. Fast from Android 12 on, where `input`
  is a call into the running system (`cmd input`).
- evdev: on Android 11 `input` starts a new Java VM for every call (about 500 ms), so the steps of a gesture,
  or the second swipe of a double swipe, would come far too late. There the gesture is written as raw touch
  events straight to the emulator's touchscreen device, timed by a script on the device and sent in one
  `adb shell` call. This is the same path a finger takes (kernel, input reader, dispatcher).
"""
import math
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from tips import hints_xml  # noqa: E402

SERIAL, DECK = sys.argv[1], sys.argv[2]
PKG = "de.mcdax.wristcards"
RUN_AS = f"run-as {PKG} sh -c"
PREFS = ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>"
         "<string name=\"swipeLeft\">AGAIN</string><string name=\"swipeRight\">GOOD</string>"
         "<boolean name=\"swipeToRate\" value=\"true\" /><boolean name=\"syncOnOpen\" value=\"false\" />"
         "<boolean name=\"syncOnDeckExit\" value=\"false\" /></map>")
# The same with "Double tap" on, set to a grade no swipe gives.
PREFS_DOUBLE_TAP = PREFS.replace("</map>", "<string name=\"doubleTap\">HARD</string></map>")
# Taps count for the bar only where it is drawn; by default they do up to 14 dp around it.
PREFS_NO_TAP_EXTRA = PREFS.replace("</map>", "<int name=\"gradeTapExtra\" value=\"0\" /></map>")
# No rating buttons and no swipes, only the double tap.
PREFS_NO_BUTTONS = PREFS_DOUBLE_TAP.replace("AGAIN", "NONE").replace("GOOD", "NONE").replace(
    "</map>", "<string name=\"gradeButtons\"></string></map>")
EXPECTED = {"back": "back", "good": "rate GOOD", "again": "rate AGAIN", "none": "none", "good+back": "rate GOOD+back",
            "reveal": "reveal", "hide": "hide", "hard": "rate HARD", "hard+reveal": "rate HARD+reveal",
            "button good": "button GOOD", "button easy": "button EASY", "menu": "menu"}


class AdbError(Exception):
    pass


def sh(cmd, timeout=40):
    """Runs a shell command on the device; any failure aborts the whole test instead of passing silently."""
    r = subprocess.run(["adb", "-s", SERIAL, "shell", cmd], stdin=subprocess.DEVNULL,
                       capture_output=True, text=True, timeout=timeout)
    if r.returncode != 0:
        raise AdbError(f"adb shell {cmd!r} failed ({r.returncode}): {r.stderr.strip() or r.stdout.strip()}")
    return r.stdout


marks = 0


def mark():
    """Writes a unique line into the log and returns it. Only log lines after it count: `logcat -c` alone is not
    reliable (on Android 11 a line of the previous case sometimes survived it and failed the next case)."""
    global marks
    marks += 1
    line = f"ci-mark-{marks}-"
    sh(f"log -t AnkiCi {line}")
    return line


def log_since(marker, tag):
    """Lines of `tag` logged after `marker`; the marker must be there, else the log cannot be trusted."""
    out = sh(f"logcat -d -s AnkiCi:I {tag}:D")
    i = out.rfind(marker)
    if i < 0:
        raise AdbError(f"log marker {marker} missing")
    return out[i + len(marker):]


def wait_log(marker, pattern, timeout=10.0):
    end = time.time() + timeout
    while time.time() < end:
        if re.search(pattern, log_since(marker, "AnkiResume")):
            return True
        time.sleep(0.3)
    return False


def app_alive():
    """App process running and its activity in the foreground (also true after 'back' to the deck list)."""
    pid = subprocess.run(["adb", "-s", SERIAL, "shell", f"pidof {PKG}"], capture_output=True, text=True).stdout.strip()
    top = sh("dumpsys activity activities | grep -i resumedactivity || true")
    return bool(pid) and PKG in top


# Gesture steps. Coordinates are display pixels.
def swipe(x0, y0, x1, y1, ms):
    return ("swipe", x0, y0, x1, y1, ms)


def path(*points, step_ms=20):
    """Finger down on the first point, through the others, up on the last; step_ms between points (evdev only,
    `input motionevent` takes what it takes)."""
    return ("path", points, step_ms)


def tap(x, y):
    return swipe(x, y, x, y, 40)


def pause(seconds):
    return ("pause", seconds)


def key(name):
    return ("key", name)


def as_input(steps):
    """One shell command line with `input` commands."""
    out = []
    for s in steps:
        if s[0] == "swipe":
            out.append("input swipe %d %d %d %d %d" % s[1:])
        elif s[0] == "path":
            pts = s[1]
            out.append(f"input motionevent DOWN {pts[0][0]} {pts[0][1]}")
            out += [f"input motionevent MOVE {x} {y}" for x, y in pts[1:]]
            out.append(f"input motionevent UP {pts[-1][0]} {pts[-1][1]}")
        elif s[0] == "pause":
            out.append(f"sleep {s[1]}")
        else:
            out.append(f"input keyevent {s[1]}")
    return "; ".join(out)


class Evdev:
    """Raw touch events for the emulator's multi-touch screen (protocol B, one finger)."""
    EV_SYN, EV_KEY, EV_ABS = 0, 1, 3
    BTN_TOUCH = 0x14A
    SLOT, X, Y, TRACKING_ID, PRESSURE = 0x2F, 0x35, 0x36, 0x39, 0x3A
    DIR = "/data/local/tmp/ci-gesture"

    def __init__(self):
        devices = sh("getevent -pl").split("add device ")[1:]
        touch = []
        for d in devices:
            ranges = {n: (int(lo), int(hi)) for n, lo, hi in
                      re.findall(r"(ABS_MT_\w+)\s*: value -?\d+, min (-?\d+), max (-?\d+)", d)}
            if "ABS_MT_POSITION_X" in ranges:
                name = re.search(r'name:\s*"([^"]*)"', d).group(1)
                touch.append((name, re.match(r"\d+: (\S+)", d).group(1), ranges))
        if not touch:
            raise AdbError("no multi-touch device found:\n" + "\n".join(devices))
        # The emulator has one touchscreen per possible display; the first one belongs to the main display.
        touch.sort(key=lambda t: (int(re.search(r"(\d+)$", t[0]).group(1)) if re.search(r"\d+$", t[0]) else 0, t[1]))
        self.name, self.device, self.ranges = touch[0]
        # The struct input_event that the writing process (toybox cat) uses: 32-bit time on 32-bit userspace.
        self.event = "<qqHHi" if "64" in sh("getprop ro.product.cpu.abi") else "<llHHi"
        w, h = map(int, re.search(r"(\d+)x(\d+)", sh("wm size").splitlines()[-1]).groups())
        self.size = (w, h)
        self.tracking = 100
        if sh(f"test -w {self.device} && echo writable || true").strip() != "writable":
            # Images without Google Play allow root; the shell user may not write to input devices everywhere.
            subprocess.run(["adb", "-s", SERIAL, "root"], check=True, capture_output=True, timeout=30)
            time.sleep(3)
            subprocess.run(["adb", "-s", SERIAL, "wait-for-device"], check=True, timeout=60)
            sh(f"test -w {self.device}")
        # Only now: what an earlier run left there may belong to root, and `adb push` would leave its gestures in place.
        sh(f"rm -rf {self.DIR} && mkdir -p {self.DIR}")

    def describe(self):
        x, y = self.ranges["ABS_MT_POSITION_X"], self.ranges["ABS_MT_POSITION_Y"]
        return (f"evdev {self.device} ({self.name}, x {x[0]}..{x[1]}, y {y[0]}..{y[1]},"
                f" {struct.calcsize(self.event)}-byte events, display {self.size[0]}x{self.size[1]})")

    def raw(self, axis, value, size):
        lo, hi = self.ranges[axis]
        return lo + round(value * (hi - lo + 1) / size)

    def ev(self, typ, code, value):
        return struct.pack(self.event, 0, 0, typ, code, value)

    def pos(self, x, y):
        return (self.ev(self.EV_ABS, self.X, self.raw("ABS_MT_POSITION_X", x, self.size[0])) +
                self.ev(self.EV_ABS, self.Y, self.raw("ABS_MT_POSITION_Y", y, self.size[1])))

    def syn(self):
        return self.ev(self.EV_SYN, 0, 0)

    def down(self, x, y):
        self.tracking += 1
        pressure = self.ev(self.EV_ABS, self.PRESSURE, self.ranges["ABS_MT_PRESSURE"][1] // 2) \
            if "ABS_MT_PRESSURE" in self.ranges else b""
        return (self.ev(self.EV_ABS, self.SLOT, 0) + self.ev(self.EV_ABS, self.TRACKING_ID, self.tracking) +
                self.pos(x, y) + pressure + self.ev(self.EV_KEY, self.BTN_TOUCH, 1) + self.syn())

    def up(self):
        # The kernel drops a position equal to the slot's last one (most cases swipe along y=200); that is fine,
        # Android's input reader keeps the slot's last values for the next touch, too.
        return self.ev(self.EV_ABS, self.TRACKING_ID, -1) + self.ev(self.EV_KEY, self.BTN_TOUCH, 0) + self.syn()

    def timeline(self, steps):
        """(wait before in seconds, event bytes or a shell command) in order."""
        out = []
        for s in steps:
            if s[0] == "swipe":
                _, x0, y0, x1, y1, ms = s
                # Like a touchscreen, one report about every 16 ms (60 Hz); `input swipe` sends them back to back.
                n = max(1, round(ms / 16))
                gap = ms / 1000 / (n + 1)
                out.append((0, self.down(x0, y0)))
                for i in range(1, n + 1):
                    f = i / (n + 1)
                    out.append((gap, self.pos(round(x0 + (x1 - x0) * f), round(y0 + (y1 - y0) * f)) + self.syn()))
                out.append((gap, self.pos(x1, y1) + self.syn()))
                out.append((0, self.up()))
            elif s[0] == "path":
                pts, gap = s[1], s[2] / 1000
                out.append((0, self.down(*pts[0])))
                out += [(gap, self.pos(x, y) + self.syn()) for x, y in pts[1:]]
                out.append((0, self.up()))
            elif s[0] == "pause":
                out.append((s[1], b""))
            else:
                out.append((0, f"input keyevent {s[1]}"))
        return out

    def command(self, steps, case):
        """Pushes the events of one case to the device; returns the shell command that plays them."""
        local = tempfile.mkdtemp(prefix="gesture-")
        script, n = [f"D={self.device}; G={self.DIR}/{case}"], 0
        for wait, what in self.timeline(steps):
            if wait:
                script.append(f"sleep {wait:.3f}")
            if isinstance(what, str):
                script.append(what)
            elif what:
                with open(os.path.join(local, str(n)), "wb") as f:
                    f.write(what)
                script.append(f"cat $G/{n} > $D")
                n += 1
        subprocess.run(["adb", "-s", SERIAL, "push", local, f"{self.DIR}/{case}"], check=True, capture_output=True,
                       timeout=30)
        shutil.rmtree(local)
        return "; ".join(script)


SDK = int(sh("getprop ro.build.version.sdk").strip())
# Android 11's `input` is a script that starts a Java VM (app_process) per call; from Android 12 on it is `cmd input`.
SLOW_INPUT = "app_process" in sh("cat /system/bin/input 2>/dev/null || true")
EVDEV = Evdev() if os.environ.get("GESTURES", "evdev" if SLOW_INPUT else "input") == "evdev" else None
for prefs_file, prefs in (("settings.xml", PREFS), ("settings-doubletap.xml", PREFS_DOUBLE_TAP),
                          ("settings-nobuttons.xml", PREFS_NO_BUTTONS), ("settings-notapextra.xml", PREFS_NO_TAP_EXTRA)):
    subprocess.run(["adb", "-s", SERIAL, "shell",
                    f"cat > /data/local/tmp/{prefs_file}; chmod 644 /data/local/tmp/{prefs_file}"],
                   input=prefs, text=True, timeout=20, check=True)
# Every intro tip counts as seen (ci/tips.py): a tip would take the first gesture of a case.
subprocess.run(["adb", "-s", SERIAL, "shell", "cat > /data/local/tmp/hints.xml; chmod 644 /data/local/tmp/hints.xml"],
               input=hints_xml(), text=True, timeout=20, check=True)
sh(f"am force-stop {PKG}; {RUN_AS} 'mkdir -p shared_prefs files; cp /data/local/tmp/settings.xml shared_prefs/settings.xml;"
   f" cp /data/local/tmp/hints.xml shared_prefs/ui_hints.xml';"
   " input keyevent WAKEUP; svc power stayon true")
WEAR = "true" in sh("pm has-feature android.hardware.type.watch && echo true || true")
print("Android", sh("getprop ro.build.version.release").strip(), f"(SDK {SDK})", "Wear OS" if WEAR else "without Wear OS",
      "| deck", DECK, "| gestures via",
      EVDEV.describe() if EVDEV else "input", flush=True)


def setup(revealed, prefs_file, deck):
    # A few tries: on emulators the system sometimes pushes the freshly started app into the background
    # (e.g. while it updates the Play Store on first boot, or Wear OS 4 shows its charging screen); then the card
    # or its answer never shows up.
    for attempt in range(3):
        sh("logcat -c")
        m = mark()
        sh(f"am force-stop {PKG}; {RUN_AS} 'rm -f files/collection.anki2-wal files/collection.anki2-shm;"
           f" cp /data/local/tmp/ci/collection.anki2 files/; cp /data/local/tmp/{prefs_file} shared_prefs/settings.xml';"
           f" input keyevent WAKEUP;"
           f" am start -W -n {PKG}/.MainActivity --es deck '{deck}' >/dev/null")
        # Generous: the very first start after installing (dex optimization) can take a while on slow emulators.
        if not wait_log(m, r"side ready .*revealed=false", timeout=30 if attempt == 0 else 15):
            print(f"  (question side did not appear, restarting the app, try {attempt + 2})", flush=True)
            continue
        time.sleep(0.5)
        if not revealed:
            return
        m = mark()
        sh("input tap 227 180")
        if wait_log(m, r"side ready .*revealed=true"):
            time.sleep(0.5)
            return
        print(f"  (answer side did not appear, restarting the app, try {attempt + 2})", flush=True)
    raise AdbError("card or answer did not appear")


passed, failed, skipped = 0, 0, 0


def run(name, revealed, steps, want, skip=None, prefs_file="settings.xml", deck=DECK, scrolls=0):
    """skip: reason why the case cannot pass on this device, or None. scrolls: how many pixels the gesture must at
    least have scrolled the card down; use a deck whose first card is long enough."""
    global passed, failed, skipped
    if skip:
        print("SKIP", name, f"({skip})", flush=True)
        skipped += 1
        return
    case = passed + failed + skipped
    cmd = EVDEV.command(steps, case) if EVDEV else as_input(steps)
    setup(revealed, prefs_file, deck)
    sh("logcat -c")
    m = mark()
    sh(cmd)
    time.sleep(1.5)
    log = re.findall(r"AnkiBack[^:]*: (.*)", log_since(m, "AnkiBack"))
    got = "+".join(line[7:] for line in log if line.startswith("result ")) or "none"
    alive = app_alive()
    # Logged whenever the card comes to rest.
    scrolled = max([int(n) for n in re.findall(r"scroll stopped at (\d+) of", "\n".join(log))], default=0)
    ok = got == EXPECTED[want] and alive and scrolled >= scrolls
    detail = "" if ok else " | " + ("" if alive else "APP NOT ALIVE | ") + \
        (f"SCROLLED {scrolled} OF {scrolls} px | " if scrolled < scrolls else "") + " | ".join(l for l in log if not l.startswith("result "))
    print("OK  " if ok else "FAIL", name, "| want", want, "| got", got + detail, flush=True)
    if ok:
        passed += 1
    else:
        failed += 1


# Second swipe right after a rating, sent in the same shell so that it surely falls into the rating lock.
def second(x):
    return path((x, 200), (x + 120, 200), (x + 240, 200), step_ms=10)


# Right swipe on a revealed answer: edge zone (< 20 % = 90.8 px) covers it, further inside rates.
run("revealed edge x=5 150ms", True, [swipe(5, 200, 265, 200, 150)], "hide")
# Wear OS 5 still uses window swipe-to-dismiss and swallows extremely fast edge swipes. Wear OS 3 and 4 and
# plain Android hand them to the app.
run("revealed edge x=5 40ms", True, [swipe(5, 200, 265, 200, 40)], "hide",
    skip="Wear OS 5 swallows it" if WEAR and SDK in (34, 35) else None)
run("revealed edge zone x=85", True, [swipe(85, 200, 345, 200, 150)], "hide")
run("revealed just outside x=97", True, [swipe(97, 200, 357, 200, 150)], "good")
run("revealed center 40ms", True, [swipe(230, 200, 445, 200, 40)], "good")
run("revealed center 150ms", True, [swipe(230, 200, 445, 200, 150)], "good")
run("revealed center 700ms", True, [swipe(230, 200, 445, 200, 700)], "good")
# Right swipe on a hidden answer: edge = back, inside = reveal.
run("covered edge 40ms", False, [swipe(5, 200, 265, 200, 40)], "back")
run("covered edge 150ms", False, [swipe(5, 200, 265, 200, 150)], "back")
run("covered center 150ms", False, [swipe(230, 200, 445, 200, 150)], "reveal")
# Left swipe: rates a revealed answer, reveals a hidden one.
run("left revealed 40ms", True, [swipe(400, 200, 120, 200, 40)], "again")
run("left revealed 150ms", True, [swipe(400, 200, 120, 200, 150)], "again")
run("left covered 150ms", False, [swipe(400, 200, 120, 200, 150)], "reveal")
# Back key.
run("key back revealed", True, [key("BACK")], "back")
run("key back covered", False, [key("BACK")], "back")
# Must not trigger anything.
run("too short", True, [swipe(200, 200, 225, 200, 150)], "none")
run("scroll up", True, [swipe(227, 300, 235, 150, 300)], "none")
run("pulled back", True, [path(*[(x, 200) for x in (200, 240, 300, 350, 300, 250, 205)], step_ms=30)], "none")
run("thumb arc scroll", True, [path((330, 340), (320, 300), (305, 260), (290, 220), (270, 190), (245, 160),
                                    (215, 140), step_ms=30)], "none")
run("diagonal scroll 40deg", False, [swipe(330, 330, 200, 150, 300)], "none")
run("diagonal swipe 20deg", True, [swipe(200, 150, 420, 230, 200)], "good")
# A long press opens the card menu; the drag that follows with the same finger is not a swipe any more.
HOLD_AND_DRAG = path(*[(200, 200)] * 45, *[(x, 200) for x in range(220, 441, 20)])
run("long press, then a swipe", True, [HOLD_AND_DRAG], "menu")
run("long press, then a swipe, covered", False, [HOLD_AND_DRAG], "menu")
# Rating lock: a second swipe right after a rating belongs to it.
run("double center+center", True, [swipe(200, 200, 440, 200, 80), second(200)], "good")
run("double center+edge", True, [swipe(200, 200, 440, 200, 80), second(5)], "good")
run("double left+left", True, [swipe(400, 200, 120, 200, 80),
                               path((400, 200), (280, 200), (120, 200), step_ms=10)], "again")
run("center, pause, edge", True, [swipe(200, 200, 440, 200, 80), pause(1.2), swipe(5, 200, 440, 200, 150)], "good+back")
# The rating bar lies on the card: swipes and scrolls that start on it still belong to the card, and do not press it.
run("swipe from the bar", True, [swipe(150, 420, 330, 420, 150)], "good")
run("scroll from the bar", True, [swipe(200, 420, 208, 260, 300)], "none", deck="Physics", scrolls=40)
# A tap on the drawn bar rates, and so does one just above it where the card has nothing to tap (ci/flow_test.py taps
# an image there); that one is never the first half of a double tap. Without a tap area it belongs to the card.
ABOVE_BAR = tap(266, 376)  # 36 dp from the edge: the bar is drawn 30 dp high and takes taps up to 44 dp
run("tap on the bar", True, [tap(278, 412)], "button good")
run("tap just above the bar, no tap area", True, [ABOVE_BAR], "none", prefs_file="settings-notapextra.xml")
run("tap in the tap area", True, [ABOVE_BAR], "button good")
run("double tap in the tap area", True, [ABOVE_BAR, pause(0.1), ABOVE_BAR], "button good",
    prefs_file="settings-doubletap.xml")


def above_arc_end():
    """A point 6 dp above the end of "Easy". The arc fits the space the app has: a status bar makes it smaller."""
    width, height = (int(dp) * 2 for dp in re.search(r"-w(\d+)dp-h(\d+)dp-", sh("am get-config")).groups())
    radius = min(width, height) / 2
    r = radius * 0.86
    angle = math.radians(62) + math.asin(12 / r)  # the arc ends 62 degrees from the bottom (GRADE_ARC_HALF)
    return round(width / 2 + r * math.sin(angle)), round(454 - height / 2 + r * math.cos(angle))


# The tap area also reaches beyond the ends of the arc.
ABOVE_END = tap(*above_arc_end())
run("tap above the end of the arc, no tap area", True, [ABOVE_END], "none", prefs_file="settings-notapextra.xml")
run("tap above the end of the arc", True, [ABOVE_END], "button easy")
# A finger that moves still taps, as long as it stays on its button and the room around it. On another button or beyond
# that room it is none, not even back on the button. "Good" is the third of four.
run("moved on the button", True, [path((278, 412), (268, 408), (258, 412), (252, 420))], "button good")
run("moved right on the button", True, [path((258, 412), (268, 412), (278, 412), (290, 408))], "button good")
run("from the button into the tap area", True, [path((278, 412), (274, 395), (268, 378))], "button good")
run("from the tap area onto the button", True, [path((266, 376), (270, 392), (276, 410))], "button good")
run("moved in the tap area", True, [path((266, 376), (253, 378), (240, 380))], "button good")
run("moved right in the tap area", True, [path((240, 380), (253, 378), (266, 376))], "button good")
run("moved to the button on the left", True, [path((278, 412), (240, 418), (200, 416))], "none")
run("moved to the button on the right", True, [path((278, 412), (300, 405), (325, 393), (345, 380))], "none")
run("moved off the button", True, [path((278, 412), (270, 370), (262, 320))], "none")
run("moved off the button and back", True, [path((278, 412), (270, 370), (262, 320), (270, 370), (278, 412))], "none")
run("left swipe from the bar", True, [swipe(340, 385, 120, 400, 150)], "again")
# Long text: from the button as drawn the tap wins, from the room around it the text scrolls. That needs 48 px: Wear OS 4
# counts up to 16 dp (32 px) as a tap, the others 8 dp. Only at the ends of the arc the tap area is that tall.
run("moved on the button over long text", True, [path((278, 412), (274, 395), (268, 378))], "button good", deck="Physics")
run("scroll within the tap area", True, [path((124, 350), (119, 338), (112, 320), (104, 302))], "none", deck="Physics",
    scrolls=1)
# Double tap to rate. The trailing right swipe from the middle tells which side is shown: it rates an answer and
# reveals a question.
TWICE = [tap(227, 180), pause(0.1), tap(227, 180)]
run("double tap switched off", True, TWICE + [pause(1.2), swipe(230, 200, 445, 200, 150)], "good")
run("double tap", True, TWICE, "hard", prefs_file="settings-doubletap.xml")
run("double tap without buttons", True, TWICE, "hard", prefs_file="settings-nobuttons.xml")
run("single tap", True, [tap(227, 180), pause(1.2), tap(227, 180)], "none", prefs_file="settings-doubletap.xml")
run("tap that reveals is not the first", False, TWICE + [pause(1.2), swipe(230, 200, 445, 200, 150)], "good",
    prefs_file="settings-doubletap.xml")
run("third tap leaves the next card alone", True, TWICE + [pause(0.1), tap(227, 180), pause(1.2),
                                                           swipe(230, 200, 445, 200, 150)], "hard+reveal",
    prefs_file="settings-doubletap.xml")

print(f"SUMMARY {passed} passed, {failed} failed, {skipped} skipped")
sys.exit(1 if failed else 0)
