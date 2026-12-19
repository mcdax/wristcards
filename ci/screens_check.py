#!/usr/bin/env python3
"""Checks the screenshots of a /screens run before the publish job uses them.

Usage: screens_check.py <shots dir>
The screenshots come from runners that ran the pull request's APKs, possibly from a fork, so the publish job
(which can write to the repository) treats them as untrusted data. Accepted is only
<shots dir>/<before|after>/<display>/<screen>.png for displays and screens of the checked ci/screens.json,
as regular files (no links), real PNGs of limited file and pixel size. Anything else fails the run.
"""
import os
import struct
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, displays, slug  # noqa: E402

MAX_BYTES = 8 * 1024 * 1024
MAX_SIDE = 4096
PNG = b"\x89PNG\r\n\x1a\n"

root = sys.argv[1]
display_slugs = {slug(d["name"]) for d in displays()}
screen_slugs = {slug(s["name"]) for s in CONFIG["screens"]}
problems = []
count = 0
if not os.path.isdir(root) or os.path.islink(root):
    sys.exit(f"{root}: no screenshots")
for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
    rel = os.path.relpath(dirpath, root)
    parts = [] if rel == "." else rel.split(os.sep)
    for name in dirnames:
        path = os.path.join(dirpath, name)
        allowed = {0: {"before", "after"}, 1: display_slugs}.get(len(parts), set())
        if os.path.islink(path) or name not in allowed:
            problems.append(f"unexpected directory {os.path.relpath(path, root)}")
    dirnames[:] = [d for d in dirnames if not os.path.islink(os.path.join(dirpath, d))]
    for name in filenames:
        path = os.path.join(dirpath, name)
        shown = os.path.relpath(path, root)
        if len(parts) != 2 or os.path.islink(path) or not os.path.isfile(path) \
                or not name.endswith(".png") or name[:-4] not in screen_slugs:
            problems.append(f"unexpected file {shown}")
            continue
        if os.path.getsize(path) > MAX_BYTES:
            problems.append(f"{shown}: larger than {MAX_BYTES} bytes")
            continue
        with open(path, "rb") as f:
            head = f.read(24)
        if len(head) < 24 or head[:8] != PNG or head[12:16] != b"IHDR":
            problems.append(f"{shown}: not a PNG")
            continue
        width, height = struct.unpack(">II", head[16:24])
        if not (0 < width <= MAX_SIDE and 0 < height <= MAX_SIDE):
            problems.append(f"{shown}: {width} x {height} px")
            continue
        count += 1
if problems:
    sys.exit("Screenshots rejected:\n  " + "\n  ".join(problems))
print("screenshots checked:", count)
