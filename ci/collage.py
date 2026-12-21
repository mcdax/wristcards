#!/usr/bin/env python3
"""Before/after collages from two screens.py runs, with automatic change detection.

Usage: collage.py <before dir> <after dir> <output dir>   (needs Pillow)
Writes one <screen>.jpg per screen (rows = watch sizes; columns = before, after, changes) and changes.json:
{"<screen>": ["<size>", ...]} with the watch sizes on which the screen looks different.
Round displays are cut to the circle a round watch shows; the others keep their rectangle.
A <screen>.failed instead of a PNG (screens.py could not open the screen) is not compared. If only the "before" side
failed and "after" has a screenshot (e.g. a screen the pull request adds), the size counts as changed and shows as
"new"; otherwise its cells show "failed". failed.json lists every such size, only for screens with failures:
{"<screen>": {"<size>": {"side": "before" | "after" | "both", "reason": "<error, shortened>"}}}.
A size counts as changed only if its screenshots still differ after small offsets (changes(); ci/collage_test.py checks
it with made-up pictures): screens that scroll a list end a few pixels apart from run to run.
"""
import json
import os
import sys

from PIL import Image, ImageChops, ImageDraw, ImageFilter, ImageFont

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, DEVICES, displays, short_reason, slug  # noqa: E402

SIZE, LABEL, PAD = 300, 190, 14
# A pixel counts as changed if a colour channel differs by more than this; a size counts as changed if more
# than this share of the display changed. Both keep anti-aliasing noise out.
PIXEL_THRESHOLD, AREA_THRESHOLD = 40, 0.0015
# Largest offsets (px) between before and after that still count as the same picture, tried per band of
# BAND rows: vertical for scroll positions, sideways for list items that Wear OS scales by position.
MAX_SHIFT, MAX_SIDE_SHIFT, BAND = 8, 2, 24
# Screens whose steps scroll a list (a vertical swipe) end up to about 8 px apart from run to run, and the rows of a
# round list then also move sideways by different amounts (Wear OS shapes them by their position). For them each tile
# of BAND rows and SCROLL_TILE columns gets its own offset, up to these. Other screens are pixel-identical from run to
# run and keep the stricter offsets above, one per band, so small layout changes still show there.
SCROLL_SHIFT, SCROLL_SIDE_SHIFT, SCROLL_TILE = 12, 6, 32
# Height (dp) of the status bar of an emulator that has one (ci/screens_config.py). Content scrolls under it, so the
# area below it is compared on its own: rows that an offset moves in under the bar's edge are not compared, like those
# at the edge of the display.
STATUS_BAR_DP = 24
# Blur radius (px) applied to both screenshots before comparing; hides sub-pixel text rendering differences.
BLUR = 1.5


def font(size, bold=False):
    path = f"/usr/share/fonts/truetype/dejavu/DejaVuSans{'-Bold' if bold else ''}.ttf"
    return ImageFont.truetype(path, size) if os.path.exists(path) else ImageFont.load_default()


def display_mask(size, is_round):
    """The visible part of a display of (width, height) px: the inscribed circle if round, else all of it."""
    if not is_round:
        return Image.new("L", size, 255)
    mask = Image.new("L", (size[0] * 4, size[1] * 4), 0)
    ImageDraw.Draw(mask).ellipse((0, 0, size[0] * 4 - 1, size[1] * 4 - 1), fill=255)
    return mask.resize(size, Image.LANCZOS)


def load(path):
    return Image.open(path).convert("RGB") if os.path.exists(path) else None


def failed(folder, display, key):
    return os.path.exists(os.path.join(folder, slug(display["name"]), key + ".failed"))


def reason(folder, display, key):
    """The error screens.py recorded for a screen it could not open, shortened (it ends up in the PR comment)."""
    with open(os.path.join(folder, slug(display["name"]), key + ".failed"), errors="replace") as f:
        return short_reason(f.read(4096))


def cell(display):
    """Size of a display in the collage: SIZE wide, as high as its aspect ratio asks for."""
    return SIZE, round(SIZE * display["height"] / display["width"])


def watch(image, display):
    """The screenshot as on the watch (round displays cut to the circle); dark red if it is missing."""
    size = cell(display)
    face = Image.new("RGB", size, (30, 30, 30))
    shot = image.resize(size, Image.LANCZOS) if image else Image.new("RGB", size, (90, 40, 40))
    face.paste(shot, (0, 0), display_mask(size, display["round"]))
    return face


def scrolls(screen):
    """Whether a screen's steps scroll a list (a vertical swipe), so its scroll position varies by a few pixels."""
    try:
        return any(step[0] == "swipe" and abs(step[4] - step[2]) > abs(step[3] - step[1]) for step in screen["steps"])
    except (IndexError, KeyError, TypeError):
        return False


def content_top(display):
    """Rows (px) of the status bar on an emulator that has one (ci/screens_config.py), else 0."""
    if not DEVICES.get(display.get("device"), {}).get("status_bar"):
        return 0
    try:
        return max(0, round(STATUS_BAR_DP * float(display["density"]) / 160))
    except (KeyError, TypeError, ValueError):
        return 0


def best_match(before, after, visible, shift, side, tile):
    """Mask of the pixels that still differ once `after` is moved by the offset (up to `shift` px up or down and
    `side` px sideways) that fits best, chosen for each tile of BAND rows and `tile` columns on its own. Rows and
    columns that an offset moves in from outside the area are not compared."""
    w, h = before.size
    factor = (min(tile, w), min(BAND, h))
    grid = (-(-w // factor[0]) * factor[0], -(-h // factor[1]) * factor[1])
    best = score = None
    for dy in range(-shift, shift + 1):
        for dx in range(-side, side + 1):
            shifted = ImageChops.offset(after, dx, dy)
            diff = ImageChops.difference(before, shifted).convert("L").point(lambda v: 255 if v > PIXEL_THRESHOLD else 0)
            diff = ImageChops.multiply(diff, visible)
            # Ignore the rows and columns that the shift wrapped around.
            if dy > 0:
                diff.paste(0, (0, 0, w, dy))
            elif dy < 0:
                diff.paste(0, (0, h + dy, w, h))
            if dx > 0:
                diff.paste(0, (0, 0, dx, h))
            elif dx < 0:
                diff.paste(0, (w + dx, 0, w, h))
            tiles = diff.reduce(factor)  # share of differing pixels per tile
            if best is None:
                best, score = diff, tiles
                continue
            # Tiles this offset fits better than every one before take its pixels.
            better = ImageChops.subtract(score, tiles).point(lambda v: 255 if v else 0)
            best.paste(diff, (0, 0), better.resize(grid, Image.NEAREST).crop((0, 0, w, h)))
            score = ImageChops.darker(score, tiles)
    return best


def changes(before, after, is_round, scrolled=False, top=0):
    """(changed?, mask of changed pixels) for two screenshots, only inside the visible part of the display.

    After a light blur, small offsets are tried and the best match is kept, so only content that really differs counts:
    for each band of BAND rows (MAX_SHIFT, MAX_SIDE_SHIFT), or for a screen that scrolls a list (`scrolled`) for each
    tile of a band (SCROLL_SHIFT, SCROLL_SIDE_SHIFT, SCROLL_TILE), since its rows can move by different amounts.
    `top`: rows of a status bar, compared apart from the content below it and always strictly (it does not scroll).
    """
    if before is None or after is None:
        return before is not after, None
    if before.size != after.size:
        after = after.resize(before.size)
    # A light blur first, so text that lands a fraction of a pixel elsewhere is not a change.
    before, after = (image.filter(ImageFilter.GaussianBlur(BLUR)) for image in (before, after))
    w, h = before.size
    visible = display_mask((w, h), is_round).point(lambda v: 255 if v > 128 else 0)
    mask = Image.new("L", (w, h), 0)
    regions = (((0, 0, w, top), False), ((0, top, w, h), scrolled)) if 0 < top < h else (((0, 0, w, h), scrolled),)
    for box, scrolling in regions:
        offsets = (SCROLL_SHIFT, SCROLL_SIDE_SHIFT, SCROLL_TILE) if scrolling else (MAX_SHIFT, MAX_SIDE_SHIFT, w)
        mask.paste(best_match(*(image.crop(box) for image in (before, after, visible)), *offsets), box[:2])
    share = mask.histogram()[255] / visible.histogram()[255]
    return share > AREA_THRESHOLD, mask


def highlight(after, mask):
    """The new screenshot, dimmed, with the changed areas in red."""
    base = Image.blend(after, Image.new("RGB", after.size, (0, 0, 0)), 0.55)
    if mask is not None:
        grown = mask.filter(ImageFilter.MaxFilter(9))
        base.paste(Image.new("RGB", after.size, (235, 60, 60)), (0, 0), grown.point(lambda v: 150 if v else 0))
    return base


def main(before_dir, after_dir, out):
    """Collages of all screens taken in a run, changes.json and failed.json (see the top)."""
    os.makedirs(out, exist_ok=True)
    DISPLAYS = displays()
    changed = {}
    failures = {}
    for screen in CONFIG["screens"]:
        key = slug(screen["name"])
        # Only screens taken in this run (a /screens run may cover just some groups).
        if not any(os.path.exists(os.path.join(side, slug(d["name"]), key + ext))
                   for d in DISPLAYS for side in (before_dir, after_dir) for ext in (".png", ".failed")):
            continue
        width = LABEL + 3 * (SIZE + PAD) + PAD
        height = 64 + sum(cell(d)[1] + PAD for d in DISPLAYS) + PAD
        sheet = Image.new("RGB", (width, height), (30, 30, 30))
        draw = ImageDraw.Draw(sheet)
        draw.text((PAD, 8), screen["name"], fill=(255, 255, 255), font=font(24, bold=True))
        for col, title in enumerate(("before", "after", "changes")):
            draw.text((LABEL + PAD + col * (SIZE + PAD) + SIZE // 2 - 45, 36), title, fill=(255, 220, 0), font=font(22, bold=True))
        changed[key] = []
        y = 64
        for display in DISPLAYS:
            rows = cell(display)[1]
            fail = [side for side, folder in (("before", before_dir), ("after", after_dir)) if failed(folder, display, key)]
            before = None if "before" in fail else load(os.path.join(before_dir, slug(display["name"]), key + ".png"))
            after = None if "after" in fail else load(os.path.join(after_dir, slug(display["name"]), key + ".png"))
            # Opens with the pull request but not before it: a change ("new"), not a failure.
            new = fail == ["before"] and after is not None
            # Otherwise a failed side has no picture to compare with: neither "changed" nor "no change".
            is_changed, mask = (new, None) if fail else changes(before, after, display["round"], scrolls(screen),
                                                                content_top(display))
            if is_changed:
                changed[key].append(display["name"])
            if fail:
                side = "both" if len(fail) == 2 else fail[0]
                failures.setdefault(key, {})[display["name"]] = {
                    "side": side, "reason": reason(after_dir if "after" in fail else before_dir, display, key)}
            label = display["name"].replace(", ", "\n") + ("\nnew" if new else "\nchanged" if is_changed else "") + (
                "\nfailed" if fail and not new else "")
            draw.multiline_text((PAD, y + rows // 2 - 20), label,
                                fill=(255, 110, 110) if is_changed or fail else (230, 230, 230), font=font(20))
            sheet.paste(watch(before, display), (LABEL + PAD, y))
            sheet.paste(watch(after, display), (LABEL + PAD + SIZE + PAD, y))
            third = watch(highlight(after, mask) if (is_changed and after is not None) else
                          (Image.blend(after, Image.new("RGB", after.size), 0.55) if after else None), display)
            sheet.paste(third, (LABEL + PAD + 2 * (SIZE + PAD), y))
            for col, side in enumerate(("before", "after")):
                if side in fail:
                    text, dx, dy = ("could not\nopen", 60, 28) if new else ("failed", 40, 14)
                    draw.multiline_text((LABEL + PAD + col * (SIZE + PAD) + SIZE // 2 - dx, y + rows // 2 - dy), text,
                                        fill=(255, 200, 200), font=font(26, bold=True))
            if new:
                draw.multiline_text((LABEL + PAD + 2 * (SIZE + PAD) + SIZE // 2 - 75, y + rows // 2 - 24),
                                    "new: could not\nopen before", fill=(255, 110, 110), font=font(20))
            elif fail:
                note = "could not open\n" + " and ".join(fail)
                draw.multiline_text((LABEL + PAD + 2 * (SIZE + PAD) + SIZE // 2 - 75, y + rows // 2 - 24), note,
                                    fill=(255, 110, 110), font=font(20))
            elif not is_changed:
                draw.text((LABEL + PAD + 2 * (SIZE + PAD) + SIZE // 2 - 55, y + rows // 2 - 12), "no change", fill=(200, 200, 200), font=font(20))
            y += rows + PAD
        sheet.save(os.path.join(out, key + ".jpg"), quality=85)
    json.dump(changed, open(os.path.join(out, "changes.json"), "w"), indent=1)
    json.dump(failures, open(os.path.join(out, "failed.json"), "w"), indent=1)
    print("collages:", len(changed), "changed or new:", sum(1 for v in changed.values() if v), "with failures:", len(failures))


if __name__ == "__main__":
    main(*sys.argv[1:4])
