#!/usr/bin/env python3
"""Round display test: nothing the app draws may lie outside the round display, at any scroll position.

Usage: round_test.py <adb serial> <apk> <demo collection.anki2> [output dir for failure images]
ROUND_DISPLAY=<name in DISPLAYS> tests only that display (one CI job each, see tests.yml); without it all of them.
Needs Pillow. Uses the setup of ci/screens.py (fresh install, demo collection, sync off, English UI).

Google Play rejected 1.0.0 and 1.0.1 for content "cut off by the screen edges" on round watches; 1.0.1 was only
checked by eye on a few fixed screenshots. This test opens every scrolling screen on several display
configurations, scrolls it from top to bottom in small steps and checks every frame: the emulator renders the
whole square, so any pixel outside the display circle that is not background is content a real round watch cuts
off. A frame fails if such pixels lie outside the circle shrunk by MARGIN (a small safety band for watches
whose panel is a little smaller relative to the layout than the emulator's).
Exception: the rating bar's plain surface may run through that band up to the edge of the display (surface());
labels and lines on it may not, and nothing may be drawn beyond the edge.
Screens with the round rating buttons ("round_buttons") are checked without that exception and down to the lowest
row: those buttons lie below the band of rows that counts elsewhere (grey text there does not count). Where they are set to touch the edge
("at_edge"), they may use the safety band too, but only in the lower half and never beyond the edge itself.
Only the band of rows within BAND of the radius around the centre counts: at the top and bottom, list content
scrolls in and out through the edge, which every scrolling list does and the review accepts. What Play
rejected were items cut off at the sides (an item at about half the radius above the centre poking out right).

Lists ("rows": deck list and settings) have the standard look of Wear OS: a row passes the edge as a whole, shrinking
and fading, and the edge cuts it off there. So three rules of their own apply to them instead of only the one above:
- Near the edge (ROWS_EDGE) the plain surface of a row may be cut, but still no text, anywhere in the band.
- When the page opens, before any scrolling, text must be whole in a larger band (OPENING_BAND, normal font size only):
  this is what a reviewer sees first. Only a row that is just coming into view, beyond that band, may be cut.
- Every text of the list must be completely inside the display at some scroll position. "ends" names the first and the
  last text of the page: they must have been on screen, so a list that cannot be scrolled to its end fails.
Failing frames are saved with the offending pixels in red.
"""
import difflib
import io
import xml.etree.ElementTree as ET
import math
import os
import re
import sys
import time
from collections import Counter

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
ROUND_BUTTONS = "--ez roundButtons true"


def settings_page(name, page, steps=(), **more):
    """A settings page, opened directly (debugRoute): swiping and tapping through the settings takes a minute each time."""
    return {"name": f"settings {name}", "route": f"settings/page/{page}", "steps": list(steps), **more}


def settings_list(name, page, first, last, steps=()):
    """A settings page that is a list of rows, with its first and last text."""
    return settings_page(name, page, steps, rows=True, ends=(first, last))


def round_settings(name, page, extras="", at_edge=False, **more):
    """A page of the round buttons' settings."""
    return settings_page(name, page, round_buttons=True, at_edge=at_edge, **more, extras=f"{ROUND_BUTTONS} {extras}".strip(),
                         shows=r"^Good, ")


def round_answer(name, extras="", at_edge=False):
    return {"name": f"answer {name}", "round_buttons": True, "at_edge": at_edge, "deck": "Physics",
            "extras": f"{ROUND_BUTTONS} {extras}".strip(), "steps": [["tap", 0.5, 0.4]], "shows": r"^Good, "}


SCREENS = [
    {"name": "sign in", "signed_out": True, "rows": True, "ends": ("Server & account", "Sign in"), "steps": [["tap_text", "^Sign in( on watch)?$"]]},
    {"name": "welcome", "signed_out": True, "steps": [], "shows": r"^Set up on phone$"},
    # "Set up on phone": single states without a network (app/src/debug).
    *({"name": f"setup {state}", "signed_out": True, "extras": f"--es setup {state}",
       "steps": [], "shows": shows}
      for state, shows in (("qr", r"^Waiting for your phone"), ("confirm", r"^Sign in\?$"), ("confirm-long", r"^Sign in\?$"),
                           ("expired", r"^The code has expired$"),
                           ("qr-wifi", r"On the same Wi-Fi$"), ("no-wifi", r"^No Wi-Fi found"), ("offline", r"^No connection$"))),
    {"name": "deck list", "rows": True, "ends": ("↻ Sync", "⚙ Settings"), "steps": []},
    {"name": "sync conflict", "rows": True, "ends": ("⚠ Sync paused", "⚙ Settings"), "extras": "--ez conflict true", "steps": []},
    {"name": "settings", "rows": True, "ends": ("Settings", "Show tips again"), "steps": TO_SETTINGS},
    settings_list("cards", "CARDS", "Cards", "Lock orientation"),
    settings_list("text size", "CARDS", "Card text size", "Large", [["tap_text", "^Card text size$"]]),
    settings_list("rating", "RATING", "Rating", "Vibrate when deck is finished"),
    settings_list("rating buttons", "BUTTONS", "Answer buttons", "All off"),
    settings_page("button height", "HEIGHT"),
    settings_page("tap area", "TAPAREA", extras="--ei barHeight 46 --ei tapExtra 24"),
    settings_list("sound", "SOUND", "Sound", "Only on tap"),
    settings_list("sync", "SYNC", "Sync", "Keeps the watch face up to date"),
    settings_list("account", "SYNC", "Server & account", "Sign out", [["tap_text", "^Server & account$"]]),
    settings_list("deck list", "DECKS", "Deck list", "Long-press a deck to pin or hide it."),
    {"name": "answer", "deck": "Physics", "steps": [["tap", 0.5, 0.4]]},
    {"name": "answer thin bar", "deck": "Physics", "extras": "--ei barHeight 24", "steps": [["tap", 0.5, 0.4]]},
    {"name": "answer thick bar", "deck": "Physics", "extras": "--ei barHeight 46", "steps": [["tap", 0.5, 0.4]]},
    # The round buttons, also where they touch the edge (the largest always do), and their drawn tap area.
    # Opens at the chosen row, so its title is above the display ("from_top" scrolls there after the opening state).
    round_settings("button style", "STYLE", rows=True, ends=("Button style", "Round buttons"), from_top=True),
    round_settings("button labels", "LABELS", rows=True, ends=("Button labels", "Colors only")),
    round_settings("round button size", "ROUNDSIZE", "--ei roundSize 60 --ei roundDistance 0", at_edge=True),
    round_settings("round button distance", "ROUNDDISTANCE", "--ei roundDistance 0", at_edge=True),
    round_settings("round tap area", "ROUNDTAPAREA", "--ei roundSize 60 --ei roundDistance 0 --ei roundTapExtra 24", at_edge=True),
    round_settings("round tap area, small buttons", "ROUNDTAPAREA", "--ei roundSize 32 --ei roundDistance 2 --ei roundTapExtra 24"),
    round_answer("round buttons"),
    round_answer("small round buttons", "--ei roundSize 32 --ei roundDistance 2"),
    round_answer("round buttons at the edge", "--ei roundDistance 0", at_edge=True),
    round_answer("largest round buttons", "--ei roundSize 60 --ei roundDistance 0", at_edge=True),
    round_answer("two round buttons", "--ei roundSize 60 --ei roundDistance 2 --es gradeButtons AGAIN,GOOD"),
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
    # A list like the settings pages, so it is checked as one.
    {"name": "labels question", "deck": "Spanish", "tips": ["labels"], "hints_seen": True, "rows": True, "steps": [["sleep", 1.0]],
     "ends": ("What should the buttons show?", "Done")},
    {"name": "tip complication", "tips": ["complication"], "hints_seen": True, "steps": [],
     "shows": r"^Due cards on your watch face"},
]
MARGIN = 0.01        # fraction of the radius
BAND = 0.6           # rows checked: |y - centre| <= BAND * radius
ROWS_EDGE = 0.4      # lists: a row's surface may be cut where |y - centre| > ROWS_EDGE * radius
OPENING_BAND = 0.75  # lists: like BAND, for the state right after opening
ROW_SURFACE = 48     # lists: the plain surface of a row is at most this bright (0x22), except in a signal colour
ROW_SHADE = 10       # lists: max difference to the row's plain surface; more is text, also a dim or faded one
BOUNDS_SLACK = 0.05  # lists: how far a readable text's bounds, larger than its letters, may reach out of the display
WORD_SPACE = 0.05    # lists: the space between two words at most, fraction of the radius
LINE_SLACK = 28      # lists: px by which the space above and below a centred text may differ (a line has at least 32)
TOLERANCE = 28       # max channel difference that still counts as background (JPEG-free PNG, so only AA noise)
BAR_HALF_ANGLE = 63  # the rating bar's reach to each side of the lowest point (GRADE_ARC_HALF), and its smoothed end
# Grey pixels below the band are card text that scrolls out through the edge behind the round buttons, as it does behind
# the bar, where those rows are not checked at all. The buttons are coloured, so they still count there.
GREY = 10            # max difference between the channels of a grey pixel
MIN_PIXELS = 4       # fewer offending pixels are rounding noise of an edge that just touches the band
PLAIN = (0.98, 0.96, 0.94, 0.92)  # lists: where row_surface() looks for the colour, fractions of the radius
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


def row_shades(img, bg):
    """For each line of pixels the plain surface of the list's row there: the most common colour apart from the
    background, if it is dark and wide enough; None between the rows and beside plain texts. A grey one goes first: the
    round buttons in front of the row can cover more of the line than is left of it."""
    w, h = img.size
    c = (w - 1) / 2
    data = list(img.getdata())
    shades = []
    for y in range(h):
        half = int(math.sqrt(max(0, (w / 2) ** 2 - (y - c) ** 2)))
        line = Counter(data[y * w + w // 2 - half:y * w + w // 2 + half])
        line.pop(bg, None)
        wide = [color for color, n in line.most_common() if n >= half / 4 and max(color) <= ROW_SURFACE]
        shades.append(next((color for color in wide if max(color) - min(color) <= GREY), wide[0] if wide else None))
    return shades


def plain(p, shade, bg, slack=ROW_SHADE):
    """Whether the pixel has the colour of the surface, of the background, or one between them (a smoothed edge)."""
    return all(min(a, b) - slack <= c <= max(a, b) + slack for c, a, b in zip(p, shade or bg, bg))


def row_surface(px, x, y, cx, cy, radius, bg, shade):
    """Whether the pixel at the display's edge only continues the plain surface of a list's row ([row_shades]), or for
    a row in a signal colour the same colour all the way at PLAIN further in (or between that and the background: the
    smoothed edge). The strokes of a letter are thinner than that."""
    p = px[x, y]
    if plain(p, shade, bg):
        return True
    near, *further = [px[round(cx + (x - cx) * f), round(cy + (y - cy) * f)]
                      for f in (at * radius / math.hypot(x - cx, y - cy) for at in PLAIN)]
    return max(near) > ROW_SURFACE and all(abs(a - b) <= TOLERANCE for other in further for a, b in zip(near, other)) \
        and plain(p, near, bg, TOLERANCE)


def outside(img, round_buttons=False, at_edge=False, rows=False, opening=False):
    """Pixels outside the (shrunk) display circle that differ from the background, except surface(). With
    `round_buttons` without that exception, and in all rows from the usual ones down to the bottom; with `at_edge`
    the circle is not shrunk in the lower half (one pixel more for the smoothed edge). With `rows` the plain surface of
    a list's rows may be cut near the edge, and right after `opening` more rows count (see the top of the file)."""
    band = OPENING_BAND if rows and opening else BAND
    img = img.convert("RGB")
    w, h = img.size
    cx, cy, r = (w - 1) / 2, (h - 1) / 2, min(w, h) / 2 * (1 - MARGIN)
    bg = background(img)
    px = img.load()
    shades = row_shades(img, bg) if rows else None
    bad = []
    for y in range(h):
        dy = y - cy
        if dy < -band * r or (dy > band * r and not round_buttons):
            continue
        surface_may_be_cut = rows and abs(dy) > ROWS_EDGE * r
        reach = min(w, h) / 2 + 1 if at_edge and dy > 0 else r
        half = math.sqrt(max(0, reach * reach - dy * dy))
        xs = [x for x in range(w) if abs(x - cx) > half]
        for x in xs:
            p = px[x, y]
            if surface_may_be_cut and row_surface(px, x, y, cx, cy, min(w, h) / 2, bg, shades[y]):
                continue
            if round_buttons and dy > BAND * r and max(p) - min(p) <= GREY:
                continue
            if max(abs(p[0] - bg[0]), abs(p[1] - bg[1]), abs(p[2] - bg[2])) > TOLERANCE \
                    and (round_buttons or not surface(px, x, y, cx, cy, min(w, h) / 2, bg)):
                bad.append((x, y))
    return bad


def list_texts(xml):
    """The texts inside the scrolling list of a UI dump, from top to bottom: (text, bounds as x1, y1, x2, y2). For a
    text field the bounds of its content, a node of its own without text: the field itself includes its surface."""
    found = []

    def walk(node, in_list):
        in_list = in_list or node.get("scrollable") == "true"
        if in_list and node.get("text"):
            box = node[0] if node.get("class") == "android.widget.EditText" and len(node) else node
            found.append((node.get("text"), tuple(map(int, re.findall(r"-?\d+", box.get("bounds"))))))
        for child in node:
            walk(child, in_list)

    walk(ET.fromstring(xml), False)
    return found


def text_pixels(img):
    """Everything in the lists that is not plain (text, but also a switch or a surface in a signal colour), as
    (x, y, distance from the centre as a fraction of the radius)."""
    img = img.convert("RGB")
    w, h = img.size
    c, bg = (w - 1) / 2, background(img)
    shades = row_shades(img, bg)
    return [(i % w, i // w, math.hypot(i % w - c, i // w - c) / (w / 2)) for i, p in enumerate(img.getdata())
            if p != bg and not plain(p, shades[i // w], bg)]


def readable(bounds, size, drawn):
    """Whether a text with these bounds is completely inside the display, judged by what is drawn of it ([text_pixels]).
    None of it may touch the edge. A word completely beyond the edge leaves no pixel there, so also:
    no corner of the bounds may be outside the circle. A centred text's bounds can be much wider than its lines, so
    there instead no word may end so close to the edge that another one could follow it unseen, and the space above
    and below the lines must be the same (else the first or last one is missing)."""
    x1, y1, x2, y2 = bounds
    if min(x2 - x1, y2 - y1) <= 0 or y1 <= 0 or y2 >= size:
        return False
    own = [(y, d) for x, y, d in drawn if x1 <= x <= x2 and y1 <= y <= y2]
    c, furthest = size / 2, max((d for _, d in own), default=2)
    if abs((x1 + x2) / 2 - c) <= 2:
        above, below = own and own[0][0] - y1, own and y2 - own[-1][0]
        return furthest <= 1 - WORD_SPACE and abs(above - below) <= LINE_SLACK
    limit = size / 2 * (1 + BOUNDS_SLACK)
    return furthest <= 1 - MARGIN and all(math.hypot(x - c, y - c) <= limit for x in (x1, x2) for y in (y1, y2))


class Rows:
    """Follows the texts of a list while it scrolls and remembers which of them were completely readable."""

    def __init__(self):
        self.all = []        # one [text, was it readable, its last y] for every text of the list
        self.previous = []   # those of them on the previous frame
        self.covered = []    # those that vanished in the lower half: something covers them (the round buttons)

    def add(self, found, size, drawn):
        """The texts of the next frame ([list_texts]). What is in the same order as on the previous frame is the same
        text; that tells equal ones (e.g. the same card counts of two decks) apart. A new one that was covered before
        is the same text too; what vanished in the upper half has left the display for good."""
        texts = [text for text, _ in found]
        entries = [None] * len(texts)
        same = difflib.SequenceMatcher(None, [entry[0] for entry in self.previous], texts, autojunk=False)
        for before, now, n in same.get_matching_blocks():
            entries[now:now + n] = self.previous[before:before + n]
        here = {id(entry) for entry in entries if entry}
        for i, (text, bounds) in enumerate(found):
            if entries[i] is None:
                back = next((k for k, entry in enumerate(self.covered) if entry[0] == text), None)
                entries[i] = self.covered.pop(back) if back is not None else [text, False, 0]
                if back is None:
                    self.all.append(entries[i])
            entries[i][1] |= readable(bounds, size, drawn)
            entries[i][2] = (bounds[1] + bounds[3]) / 2
        self.covered += [entry for entry in self.previous if id(entry) not in here and entry[2] > size / 2]
        self.previous = entries

    def never_readable(self):
        return [entry[0] for entry in self.all if not entry[1]]

    def never_seen(self, ends):
        return [text for text in ends if all(entry[0] != text for entry in self.all)]


def mark(img, bad, band=BAND):
    """Offending pixels in red, the checked band between two grey lines."""
    img = img.convert("RGB")
    w, h = img.size
    r = min(w, h) / 2 * (1 - MARGIN)
    for y in (int((h - 1) / 2 - band * r), int((h - 1) / 2 + band * r)):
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


def scroll(size, step):
    """Scrolls down by `step` of the display (up if negative), slowly and without fling: the list stops where the
    finger does."""
    screens.sh(f"input swipe {size // 2} {int(size * (0.5 + step / 2))} {size // 2 + 1} {int(size * (0.5 - step / 2))} 700")
    time.sleep(0.9)


def main():
    serial, apk, demo = sys.argv[1:4]
    out = sys.argv[4] if len(sys.argv) > 4 else "."
    os.makedirs(out, exist_ok=True)
    only = os.environ.get("ROUND_DISPLAY")
    displays = [d for d in DISPLAYS if not only or d["name"] == only]
    if not displays:
        sys.exit(f"Unknown ROUND_DISPLAY {only!r}; known: {[d['name'] for d in DISPLAYS]}")
    screens.SERIAL = serial
    screens.install(apk, demo)
    failures, checked = [], 0
    try:
        for display in displays:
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
                previous, worst, rows = None, 0, Rows() if screen.get("rows") else None
                for frame in range(MAX_FRAMES):
                    png = screens.screencap()
                    if png == previous:
                        break  # end of the list: the last swipe moved nothing
                    previous = png
                    img = Image.open(io.BytesIO(png))
                    # With large font only one row fits on a page that has just opened: the usual band for the next one.
                    opening = rows is not None and frame == 0 and display["font"] == 1.0
                    bad = outside(img, screen.get("round_buttons", False), screen.get("at_edge", False),
                                  rows is not None, opening)
                    checked += 1
                    if rows is not None:
                        rows.add(list_texts(screens.ui_dump()), size, text_pixels(img))
                    if len(bad) >= MIN_PIXELS:
                        worst = max(worst, len(bad))
                        name = f"round-fail-{screens.slug(display['name'])}-{screens.slug(screen['name'])}-{frame:02d}.png"
                        mark(img, bad, OPENING_BAND if opening else BAND).save(os.path.join(out, name))
                        failures.append(f"{label}, scroll step {frame}: {len(bad)} pixels outside the display"
                                        f"{' right after opening' if opening else ''} ({name})")
                    if screen.get("from_top") and frame == 0:
                        for _ in range(3):
                            scroll(size, -2 * STEP)
                        previous = None  # the page may have opened at the top already
                    else:
                        scroll(size, STEP)
                hidden = rows.never_readable() if rows is not None else []
                if rows is not None and not rows.all:
                    failures.append(f"{label}: no list on screen")
                    worst = 1
                missing = rows.never_seen(screen["ends"]) if rows is not None and rows.all else []
                if missing:
                    worst = max(worst, 1)
                    failures.append(f"{label}: never on screen, first or last of the list: {missing}")
                if hidden:
                    worst = max(worst, 1)
                    failures.append(f"{label}: never completely inside the display: {hidden}")
                print(f"{'FAIL' if worst else 'ok  '} {label}: {frame + 1} frames", flush=True)
    finally:
        screens.reset_display()
    print(f"\n{checked} frames checked")
    if failures:
        print(f"{len(failures)} problems with content outside the round display:")
        for f in failures:
            print("  " + f)
        sys.exit(1)
    print("All content inside the round display.")


if __name__ == "__main__":
    main()
