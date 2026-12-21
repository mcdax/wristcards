#!/usr/bin/env python3
"""Checks the change detection of ci/collage.py (changes) with made-up pictures of a settings list.

Usage: collage_test.py   (needs Pillow; run by the collages job of .github/workflows/screens.yml)
A screen that scrolls ends a few pixels apart from run to run, and the rows of a round list move sideways by different
amounts: that must count as "no change". A real change (a switch turned on, a label changed, a list scrolled much
further) must count as changed, also together with such an offset.
"""
import os
import sys
import unittest

from PIL import Image, ImageDraw, ImageFont

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import collage  # noqa: E402

LABELS = ["Scrollbar on long cards", "Keep screen on", "Lock orientation", "Vibrate on rating", "Sync on app start",
          "Show tips again", "Hide empty decks"]
SWITCHES = [True, True, False, True, False, False, True]


def font(size):
    path = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
    if os.path.exists(path):
        return ImageFont.truetype(path, size)
    try:
        return ImageFont.load_default(size)
    except TypeError:  # Pillow before 10.1
        return ImageFont.load_default()


FONT = font(20)


def settings_list(scroll=0, side=(), switches=SWITCHES, labels=LABELS, size=(384, 384), bar=0, icon=False):
    """A list of rows with a label and a switch, scrolled by `scroll` px; `side`: sideways offset of each row; `bar`:
    height of a status bar drawn over the list, `icon`: with a notification icon in it."""
    width, height = size
    image = Image.new("RGB", size, (0, 0, 0))
    draw = ImageDraw.Draw(image)
    for i, (label, on) in enumerate(zip(labels, switches)):
        top = bar + 40 + i * 76 - scroll
        dx = side[i] if i < len(side) else 0
        left, right = 28 + dx, width - 28 + dx
        draw.rounded_rectangle((left, top, right, top + 64), radius=32, fill=(36, 37, 43))
        draw.text((left + 22, top + 20), label[:16], fill=(232, 232, 232), font=FONT)
        knob = right - 34 if on else right - 62
        draw.rounded_rectangle((right - 78, top + 18, right - 18, top + 46), radius=14,
                               fill=(120, 165, 255) if on else (36, 37, 43), outline=(190, 190, 190), width=2)
        draw.ellipse((knob - 11, top + 21, knob + 11, top + 43), fill=(18, 20, 40) if on else (150, 150, 150))
    if bar:
        draw.rectangle((0, 0, width, bar - 1), fill=(26, 27, 33))
        draw.text((16, 12), "10:00", fill=(255, 255, 255), font=FONT)
        draw.rectangle((width - 40, 12, width - 26, bar - 12), fill=(255, 255, 255))
        if icon:
            draw.ellipse((width - 100, 10, width - 72, 38), fill=(255, 255, 255))
    return image


def changed(before, after, scrolled=True, is_round=False, top=0):
    return collage.changes(before, after, is_round, scrolled, top)[0]


class ScrolledScreens(unittest.TestCase):
    def test_the_same_picture_is_no_change(self):
        self.assertFalse(changed(settings_list(), settings_list(), scrolled=False))

    def test_a_list_scrolled_a_few_pixels_further_is_no_change(self):
        for offset in (1, 4, 8, 12):
            for is_round in (False, True):
                with self.subTest(offset=offset, round=is_round):
                    self.assertFalse(changed(settings_list(30), settings_list(30 + offset), is_round=is_round))

    def test_rows_moving_sideways_by_different_amounts_is_no_change(self):
        self.assertFalse(changed(settings_list(30), settings_list(36, side=(5, -4, 3, -6, 2, 0, -3)), is_round=True))

    def test_content_under_a_status_bar_is_no_change(self):
        # The first row lies partly under the bar; scrolled 3 px further, less of it shows below the bar's edge.
        before, after = settings_list(50, size=(402, 476), bar=48), settings_list(53, size=(402, 476), bar=48)
        self.assertFalse(changed(before, after, top=48))

    def test_a_switch_turned_on_is_a_change(self):
        switched = [True] * len(SWITCHES)
        self.assertTrue(changed(settings_list(30), settings_list(30, switches=switched)))
        self.assertTrue(changed(settings_list(30), settings_list(30, switches=switched), is_round=True))

    def test_a_changed_label_is_a_change(self):
        labels = LABELS[:1] + ["Dim the display"] + LABELS[2:]
        self.assertTrue(changed(settings_list(30), settings_list(30, labels=labels)))

    def test_an_offset_together_with_a_real_change_is_a_change(self):
        switched = [True] * len(SWITCHES)
        labels = LABELS[:1] + ["Dim the display"] + LABELS[2:]
        self.assertTrue(changed(settings_list(30), settings_list(37, side=(3, -3), switches=switched)))
        self.assertTrue(changed(settings_list(30), settings_list(25, labels=labels), is_round=True))

    def test_a_list_scrolled_much_further_is_a_change(self):
        self.assertTrue(changed(settings_list(0), settings_list(40)))

    def test_a_change_in_the_status_bar_is_a_change(self):
        # The bar does not scroll: it is compared strictly, an offset cannot move the icon out of the comparison.
        before = settings_list(50, size=(402, 476), bar=48)
        after = settings_list(53, size=(402, 476), bar=48, icon=True)
        self.assertTrue(changed(before, after, top=48))


class OtherScreens(unittest.TestCase):
    """Screens that do not scroll are the same from run to run: rows that move sideways by more than a few pixels
    are a change there (e.g. a new margin)."""

    def test_rows_moving_sideways_are_a_change(self):
        self.assertTrue(changed(settings_list(0), settings_list(0, side=(6, 6, 6, 6, 6, 6, 6)), scrolled=False))

    def test_a_switch_turned_on_is_a_change(self):
        self.assertTrue(changed(settings_list(0), settings_list(0, switches=[True] * len(SWITCHES)), scrolled=False))


class WhichScreensScroll(unittest.TestCase):
    def test_a_vertical_swipe_scrolls(self):
        self.assertTrue(collage.scrolls({"steps": [["tap", 0.5, 0.4], ["swipe", 0.5, 0.85, 0.5, 0.2, 1500]]}))

    def test_a_sideways_swipe_or_no_swipe_does_not(self):
        self.assertFalse(collage.scrolls({"steps": [["tap", 0.5, 0.4], ["swipe", 0.5, 0.45, 0.99, 0.45, 150]]}))
        self.assertFalse(collage.scrolls({"steps": []}))
        self.assertFalse(collage.scrolls({"steps": [["swipe"]]}))

    def test_status_bar_height(self):
        self.assertEqual(48, collage.content_top({"device": "tall", "density": 320}))
        self.assertEqual(0, collage.content_top({"device": "round", "density": 320}))


if __name__ == "__main__":
    unittest.main()
