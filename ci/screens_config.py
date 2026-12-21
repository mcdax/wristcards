"""Displays and emulators of the /screens run, shared by ci/screens.py, ci/screens_plan.py and the collage scripts.

ci/screens.json lists what is taken (it comes from the pull request); the emulators those displays run on are
defined here (like all scripts, taken from the default branch).
"""
import json
import os
import re

CONFIG = json.load(open(os.path.join(os.path.dirname(__file__), "screens.json")))

WEAR_OS_7 = "system-images;android-37.0;android-wear-signed;x86_64"
# One AVD per entry. "config" overrides lines of the AVD's config.ini ("key=value", space-separated).
DEVICES = {
    # Round Wear OS watch: the AVD of the tests workflow, shared through the same cache key.
    "round": {
        "image": WEAR_OS_7,
        "profile": "wearos_large_round",
        "cache": "avd-37.0-android-wear-signed-2048-v2",
        "config": "",
        "round": True,
    },
    # Square Wear OS watch. The shape comes from the device profile (Configuration.isScreenRound is false);
    # "wm size" alone would leave the round AVD round.
    "square": {
        "image": WEAR_OS_7,
        "profile": "wearos_square",
        "cache": "avd-37.0-android-wear-signed-square-2048-v1",
        "config": "",
        "round": False,
    },
    # Upright Android watch without Wear OS (#39, #41): plain Android 14, no Google services. The panel has the
    # display's aspect ratio (a "wm size" with another ratio would be letterboxed) and no navigation bar
    # (hw.mainKeys), as on such watches. The app is installed with adb; its uses-feature "watch" only filters
    # in the Play Store. Unlike Wear OS it has a status bar ("status_bar": its clock and icons are frozen for
    # the screenshots).
    "tall": {
        "image": "system-images;android-34;default;x86_64",
        "profile": "pixel",
        "cache": "avd-34-default-tall-2048-v1",
        "config": "hw.lcd.width=402 hw.lcd.height=476 hw.lcd.density=320 hw.mainKeys=yes"
                  " skin.name=402x476 skin.path=_no_skin",
        "round": False,
        "status_bar": True,
    },
}


def slug(name):
    return re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")


# Why a screen could not be opened (the error screens.py writes to <screen>.failed), as the collage job passes it on
# to the PR comment and the bundle. It comes from a runner that ran the pull request's APK, so it is untrusted: only
# these characters (no markup, backticks, line breaks, mentions or references) and at most 160 of them.
REASON = re.compile(r"[A-Za-z0-9 .,:;'\"()\[\]{}=+*?^$!/_-]{0,160}")


def short_reason(text):
    """The first line of an error text, cut down to what REASON accepts."""
    lines = text.strip().splitlines()
    clean = re.sub(r"[^A-Za-z0-9 .,:;'\"()\[\]{}=+*?^$!/_-]", " ", lines[0] if lines else "")
    return re.sub(r" {2,}", " ", clean).strip()[:160]


def displays(device=None):
    """The display configurations (of one emulator, or all): name, device, round, width, height, density, font.

    "displays" in screens.json are the round ones (one "size" for both sides); "rect_displays" name their
    emulator and have "width" and "height". A screens.json without "rect_displays" (a pull request that
    branched off before they existed) simply has no such rows.
    """
    result = [{**d, "device": "round", "width": d["size"], "height": d["size"]} for d in CONFIG["displays"]]
    result += [dict(d) for d in CONFIG.get("rect_displays", [])]
    for d in result:
        if d["device"] not in DEVICES:
            raise SystemExit(f"screens.json: display {d['name']!r} names the unknown emulator {d['device']!r}"
                             f" (known: {', '.join(DEVICES)})")
        d["round"] = DEVICES[d["device"]]["round"]
    return [d for d in result if device in (None, d["device"])]
