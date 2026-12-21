#!/usr/bin/env python3
"""Checks the files a /screens run passes between jobs before they are used.

Usage: screens_check.py shots <dir>       screenshots, before the collages job decodes them
       screens_check.py collages <dir>    collages, before the publish job (which can write) posts them
The screenshots come from runners that ran the pull request's APKs, possibly from a fork, so they are untrusted
data, and so are the collages made from them. Accepted is only
  shots:    <dir>/<before|after>/<display>/<screen>.png, real PNGs of limited file and pixel size, or
            <dir>/<before|after>/<display>/<screen>.failed (a screen that could not be opened; small, never parsed)
  collages: <dir>/<screen>.jpg (real JPEGs of limited size), <dir>/changes.json, {"<screen>": ["<display>", ...]},
            and optionally <dir>/failed.json,
            {"<screen>": {"<display>": {"side": "before" | "after" | "both", "reason": <text matching REASON>}}}
for screens and displays of the checked ci/screens.json, as regular files (no links). Anything else fails the run.
"""
import json
import os
import struct
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, REASON, displays, slug  # noqa: E402

MAX_BYTES = 8 * 1024 * 1024
MAX_FAILED_BYTES = 64 * 1024
MAX_SIDE = 4096
MAX_FILES = 2000
PNG = b"\x89PNG\r\n\x1a\n"
JPEG = b"\xff\xd8\xff"

mode, root = sys.argv[1:3]
display_names = [d["name"] for d in displays()]
display_slugs = {slug(n) for n in display_names}
screen_slugs = {slug(s["name"]) for s in CONFIG["screens"]}
problems = []
files = []
if not os.path.isdir(root) or os.path.islink(root):
    sys.exit(f"{root}: missing")
# Directories allowed at each depth below root, and the depth at which files are.
dir_levels = {"shots": [{"before", "after"}, display_slugs], "collages": []}[mode]
for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
    rel = os.path.relpath(dirpath, root)
    depth = 0 if rel == "." else len(rel.split(os.sep))
    for name in dirnames:
        path = os.path.join(dirpath, name)
        allowed = dir_levels[depth] if depth < len(dir_levels) else set()
        if os.path.islink(path) or name not in allowed:
            problems.append(f"unexpected directory {os.path.relpath(path, root)}")
    dirnames[:] = [d for d in dirnames if not os.path.islink(os.path.join(dirpath, d))]
    for name in filenames:
        path = os.path.join(dirpath, name)
        shown = os.path.relpath(path, root)
        if depth != len(dir_levels) or os.path.islink(path) or not os.path.isfile(path):
            problems.append(f"unexpected file {shown}")
        elif os.path.getsize(path) > MAX_BYTES:
            problems.append(f"{shown}: larger than {MAX_BYTES} bytes")
        else:
            files.append((name, path, shown))
if len(files) > MAX_FILES:
    problems.append(f"{len(files)} files, at most {MAX_FILES}")
    files = []

jpgs = set()
changes = None
failures = {}
for name, path, shown in files:
    with open(path, "rb") as f:
        head = f.read(24)
    if mode == "shots" and name.endswith(".png") and name[:-4] in screen_slugs:
        if len(head) < 24 or head[:8] != PNG or head[12:16] != b"IHDR":
            problems.append(f"{shown}: not a PNG")
            continue
        width, height = struct.unpack(">II", head[16:24])
        if not (0 < width <= MAX_SIDE and 0 < height <= MAX_SIDE):
            problems.append(f"{shown}: {width} x {height} px")
    elif mode == "shots" and name.endswith(".failed") and name[:-7] in screen_slugs:
        if os.path.getsize(path) > MAX_FAILED_BYTES:
            problems.append(f"{shown}: larger than {MAX_FAILED_BYTES} bytes")
    elif mode == "collages" and name.endswith(".jpg") and name[:-4] in screen_slugs:
        if head[:3] != JPEG:
            problems.append(f"{shown}: not a JPEG")
        jpgs.add(name[:-4])
    elif mode == "collages" and name == "changes.json" and os.path.getsize(path) <= 256 * 1024:
        try:
            changes = json.load(open(path))
        except ValueError:
            problems.append(f"{shown}: not JSON")
    elif mode == "collages" and name == "failed.json" and os.path.getsize(path) <= 256 * 1024:
        try:
            failures = json.load(open(path))
        except ValueError:
            problems.append(f"{shown}: not JSON")
    else:
        problems.append(f"unexpected file {shown}")

if mode == "collages" and not problems:
    ok = isinstance(changes, dict) and all(
        key in screen_slugs and isinstance(sizes, list) and all(s in display_names for s in sizes)
        for key, sizes in changes.items())
    if not ok:
        problems.append("changes.json: not {screen: [display, ...]} of known screens and displays")
    elif set(changes) != jpgs:
        problems.append("changes.json and the collages name different screens")
    # The reason ends up in the PR comment: only the plain characters of REASON (screens_config.py).
    ok = isinstance(failures, dict) and all(
        key in jpgs and isinstance(sizes, dict) and all(
            s in display_names and isinstance(f, dict) and set(f) == {"side", "reason"}
            and f["side"] in ("before", "after", "both")
            and isinstance(f["reason"], str) and REASON.fullmatch(f["reason"])
            for s, f in sizes.items())
        for key, sizes in failures.items())
    if not ok:
        problems.append("failed.json: not {screen: {display: {side, reason}}} of screens with a collage, known"
                        " displays and plain reasons")
if problems:
    sys.exit(f"{mode} rejected:\n  " + "\n  ".join(problems))
print(f"{mode} checked:", len(files))
