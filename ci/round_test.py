#!/usr/bin/env python3
"""Round display test: nothing the app draws may lie outside the round display, at any scroll position.

Usage: round_test.py <adb serial> <apk> <demo collection.anki2> [output dir for failure images]
Needs Pillow. Uses the setup of ci/screens.py (fresh install, demo collection, sync off, English UI).

Google Play rejected 1.0.0 and 1.0.1 for content "cut off by the screen edges" on round watches; 1.0.1 was only
checked by eye on a few fixed screenshots. This test opens every scrolling screen on several display
configurations, scrolls it from top to bottom in small steps and checks every frame: the emulator renders the
whole square, so any pixel outside the display circle that is not background is content a real round watch cuts
off. A frame fails if such pixels lie outside the circle shrunk by MARGIN (a small safety band for watches
whose panel is a little smaller relative to the layout than the emulator's).
Exception: the rating bar's plain surface may run through that band up to the edge of the display (surface());
labels and lines on it may not, and nothing may be drawn beyond the edge.
Only the band of rows within BAND of the radius around the centre counts: at the top and bottom, list content
scrolls in and out through the edge, which every scrolling list does and the review accepts. What Play
rejected were items cut off at the sides (an item at about half the radius above the centre poking out right).
Failing frames are saved with the offending pixels in red.
"""
import io
import xml.etree.ElementTree as ET
import math
import os
import re
import sys
import time

from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import screens  # noqa: E402

# Smallest common round watch (192 dp, e.g. Pixel Watch), the same with large font, and a large watch.
DISPLAYS = [
    {"name": "192 dp", "size": 384, "density": 320, "font": 1.0},
    {"name": "192 dp, 130 % font", "size": 384, "density": 320, "font": 1.3},
    {"name": "227 dp", "size": 454, "density": 320, "font": 1.0},
]
TO_SETTINGS = [["swipe", 0.5, 0.85, 0.5, 0.2, 1500]] * 4 + [["tap_text", "Settings"]]
SCREENS = [
    {"name": "sign in", "signed_out": True, "steps": [["tap_text", "^Sign in( on watch)?$"]]},
    {"name": "welcome", "signed_out": True, "steps": [], "shows": r"^Set up on phone$"},
    # "Set up on phone": single states without a network (app/src/debug).
    *({"name": f"setup {state}", "signed_out": True, "extras": f"--es setup {state}",
       "steps": [], "shows": shows}
      for state, shows in (("qr", r"^Waiting for your phone"), ("confirm", r"^Sign in\?$"), ("confirm-long", r"^Sign in\?$"),
                           ("expired", r"^The code has expired$"))),
    {"name": "deck list", "steps": []},
    {"name": "sync conflict", "extras": "--ez conflict true", "steps": []},
    {"name": "settings", "steps": TO_SETTINGS},
    {"name": "settings cards", "steps": TO_SETTINGS + [["tap_text", "^Cards$"]]},
    {"name": "settings text size", "steps": TO_SETTINGS + [["tap_text", "^Cards$"], ["tap_text", "^Card text size$"]]},
    {"name": "settings rating", "steps": TO_SETTINGS + [["tap_text", "^Rating$"]]},
    {"name": "settings rating buttons",
     "steps": TO_SETTINGS + [["tap_text", "^Rating$"], ["tap_text", "^Answer buttons$"]]},
    {"name": "settings button height",
     "steps": TO_SETTINGS + [["tap_text", "^Rating$"], ["tap_text", "^Button height$"]]},
    {"name": "settings tap area", "extras": "--ei barHeight 46 --ei tapExtra 24",
     "steps": TO_SETTINGS + [["tap_text", "^Rating$"], ["tap_text", "^Tap area$"]]},
    {"name": "settings sound", "steps": TO_SETTINGS + [["tap_text", "^Sound$"]]},
    {"name": "settings sync", "steps": TO_SETTINGS + [["tap_text", "^Sync$"]]},
    {"name": "settings account", "steps": TO_SETTINGS + [["tap_text", "^Sync$"], ["tap_text", "^Server & account$"]]},
    {"name": "settings deck list", "steps": TO_SETTINGS + [["tap_text", "^Deck list$"]]},
    {"name": "answer", "deck": "Physics", "steps": [["tap", 0.5, 0.4]]},
    {"name": "answer thin bar", "deck": "Physics", "extras": "--ei barHeight 24", "steps": [["tap", 0.5, 0.4]]},
    {"name": "answer thick bar", "deck": "Physics", "extras": "--ei barHeight 46", "steps": [["tap", 0.5, 0.4]]},
    # Intro tips (ci/tips.py): text, arrows and rings must stay inside the display too.
    # "shows": the tip's first line, so a screen without its tip fails instead of passing as an empty check.
    {"name": "tip deck list", "tips": ["decks"], "hints_seen": True, "steps": [], "shows": r"^Tap a deck to study"},
    {"name": "tip swipe", "deck": "Physics", "tips": ["swipe"], "hints_seen": True, "steps": [["tap", 0.5, 0.4]],
     "shows": r"^Swipe to grade"},
    {"name": "tip undo", "deck": "Spanish", "tips": ["undo"], "hints_seen": True,
     "steps": [["tap", 0.5, 0.4], ["swipe", 0.5, 0.45, 0.99, 0.45, 150], ["sleep", 0.6]], "shows": r"^Graded by mistake"},
    {"name": "tip back", "deck": "Spanish", "tips": ["back"], "hints_seen": True, "steps": [],
     "shows": r"^Swipe from the left edge"},
    # The second Physics card has an image on its answer (ci/make_demo_collection.py): grade the first one.
    {"name": "tip zoom", "deck": "Physics", "tips": ["zoom"], "hints_seen": True,
     "steps": [["tap", 0.5, 0.4], ["tap_text", "^Good"], ["sleep", 1.0], ["tap", 0.5, 0.4]],
     "shows": r"^Tap image to enlarge"},
    {"name": "tip buttons", "deck": "Spanish", "tips": ["buttons"], "hints_seen": True, "steps": [["tap", 0.5, 0.4]],
     "shows": r"^Customize these buttons"},
    {"name": "tip complication", "tips": ["complication"], "hints_seen": True, "steps": [],
     "shows": r"^Due cards on your watch face"},
]
MARGIN = 0.01        # fraction of the radius
BAND = 0.6           # rows checked: |y - centre| <= BAND * radius
TOLERANCE = 28       # max channel difference that still counts as background (JPEG-free PNG, so only AA noise)
BAR_HALF_ANGLE = 63  # the rating bar's reach to each side of the lowest point (GRADE_ARC_HALF), and its smoothed end
MIN_PIXELS = 4       # fewer offending pixels are rounding noise of an edge that just touches the band
SURFACE_AT = 0.98    # where surface() looks for the colour, fraction of the radius: outside the labels' reach
STEP = 0.25          # scroll step, fraction of the display
MAX_FRAMES = 30


def background(img):
    """Background colour: the corners of the square framebuffer, far outside the circle."""
    w, h = img.size
    corners = [img.getpixel((x, y)) for x, y in ((2, 2), (w - 3, 2), (2, h - 3), (w - 3, h - 3))]
    return max(set(corners), key=corners.count)


def surface(px, x, y, cx, cy, radius, bg):
    """Whether the pixel, in the band along the display's edge, only continues the rating bar's plain surface: within
    the bar's angle, not beyond the edge, and no colour that is not also there further in at the same angle (or
    between that and the background: the smoothed edge). A letter or line that reaches into the band fails this."""
    dx, dy = x - cx, y - cy
    d = math.hypot(dx, dy)
    if d > radius + 1 or abs(math.degrees(math.atan2(dx, dy))) > BAR_HALF_ANGLE:
        return False
    f = SURFACE_AT * radius / d
    inner = px[round(cx + dx * f), round(cy + dy * f)]
    return all(min(a, b) - TOLERANCE <= c <= max(a, b) + TOLERANCE for c, a, b in zip(px[x, y], inner, bg))


def outside(img):
    """Pixels outside the (shrunk) display circle that differ from the background, except surface()."""
    img = img.convert("RGB")
    w, h = img.size
    cx, cy, r = (w - 1) / 2, (h - 1) / 2, min(w, h) / 2 * (1 - MARGIN)
    bg = background(img)
    px = img.load()
    bad = []
    for y in range(h):
        dy = y - cy
        if abs(dy) > BAND * r:
            continue
        half = math.sqrt(r * r - dy * dy)
        xs = [x for x in range(w) if abs(x - cx) > half]
        for x in xs:
            p = px[x, y]
            if max(abs(p[0] - bg[0]), abs(p[1] - bg[1]), abs(p[2] - bg[2])) > TOLERANCE \
                    and not surface(px, x, y, cx, cy, min(w, h) / 2, bg):
                bad.append((x, y))
    return bad


def mark(img, bad):
    """Offending pixels in red, the checked band between two grey lines."""
    img = img.convert("RGB")
    w, h = img.size
    r = min(w, h) / 2 * (1 - MARGIN)
    for y in (int((h - 1) / 2 - BAND * r), int((h - 1) / 2 + BAND * r)):
        for x in range(0, w, 4):
            img.putpixel((x, y), (128, 128, 128))
    for x, y in bad:
        img.putpixel((x, y), (255, 0, 0))
    return img


def shows(pattern):
    """Whether a node's text or content description matches `pattern` (the tip is really on screen)."""
    screens.sh("uiautomator dump /sdcard/screens.xml >/dev/null")
    for n in ET.fromstring(screens.sh("cat /sdcard/screens.xml")).iter("node"):
        if re.search(pattern, n.get("text", "")) or re.search(pattern, n.get("content-desc", "")):
            return True
    return False


def main():
    serial, apk, demo = sys.argv[1:4]
    out = sys.argv[4] if len(sys.argv) > 4 else "."
    os.makedirs(out, exist_ok=True)
    screens.SERIAL = serial
    screens.install(apk, demo)
    failures, checked = [], 0
    try:
        for display in DISPLAYS:
            size = display["size"]
            screens.set_display(display)
            for screen in SCREENS:
                label = f"{display['name']} / {screen['name']}"
                try:
                    screens.open_screen(screen, size)
                except Exception as e:  # noqa: BLE001
                    failures.append(f"{label}: could not open ({e})")
                    print(f"FAIL {label}: could not open ({e})", flush=True)
                    continue
                if "shows" in screen and not shows(screen["shows"]):
                    failures.append(f"{label}: {screen['shows']!r} is not on screen")
                    print(f"FAIL {label}: {screen['shows']!r} is not on screen", flush=True)
                    continue
                previous, worst = None, 0
                for frame in range(MAX_FRAMES):
                    png = screens.screencap()
                    if png == previous:
                        break  # end of the list: the last swipe moved nothing
                    previous = png
                    img = Image.open(io.BytesIO(png))
                    bad = outside(img)
                    checked += 1
                    if len(bad) >= MIN_PIXELS:
                        worst = max(worst, len(bad))
                        name = f"round-fail-{screens.slug(display['name'])}-{screens.slug(screen['name'])}-{frame:02d}.png"
                        mark(img, bad).save(os.path.join(out, name))
                        failures.append(f"{label}, scroll step {frame}: {len(bad)} pixels outside the display ({name})")
                    # Slow swipe without fling, so the list stops where the finger does.
                    screens.sh(f"input swipe {size // 2} {int(size * (0.5 + STEP / 2))} {size // 2 + 1}"
                               f" {int(size * (0.5 - STEP / 2))} 700")
                    time.sleep(0.9)
                print(f"{'FAIL' if worst else 'ok  '} {label}: {frame + 1} frames", flush=True)
    finally:
        screens.reset_display()
    print(f"\n{checked} frames checked")
    if failures:
        print(f"{len(failures)} frames with content outside the round display:")
        for f in failures:
            print("  " + f)
        sys.exit(1)
    print("All content inside the round display.")


if __name__ == "__main__":
    main()
