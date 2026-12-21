#!/usr/bin/env python3
"""One tidy artifact per /screens run, sorted by screen instead of by run step.

Usage: screens_bundle.py <shots dir with before/ and after/> <collage dir> <output dir>
Result:
  README.txt
  <group>/<screen>/collage.jpg            before/after side by side for all watch sizes
  <group>/<screen>/before/<size>.png      raw screenshots of the base branch
  <group>/<screen>/after/<size>.png       raw screenshots of the pull request
  <group>/<screen>/failed.txt             only if the screen could not be opened somewhere: size, side, reason
"""
import os
import shutil
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, displays, short_reason, slug  # noqa: E402

SHOTS, COLLAGES, OUT = sys.argv[1:4]

os.makedirs(OUT, exist_ok=True)
count = 0
for screen in CONFIG["screens"]:
    key = slug(screen["name"])
    target = os.path.join(OUT, screen["group"], key)
    collage = os.path.join(COLLAGES, key + ".jpg")
    if not os.path.exists(collage):
        continue
    os.makedirs(target, exist_ok=True)
    shutil.copy(collage, os.path.join(target, "collage.jpg"))
    reasons = []
    for side in ("before", "after"):
        for display in displays():
            src = os.path.join(SHOTS, side, slug(display["name"]), key + ".png")
            if os.path.exists(src):
                os.makedirs(os.path.join(target, side), exist_ok=True)
                shutil.copy(src, os.path.join(target, side, slug(display["name"]) + ".png"))
            failed = os.path.join(SHOTS, side, slug(display["name"]), key + ".failed")
            if os.path.exists(failed):
                with open(failed, errors="replace") as f:
                    reasons.append(f"{display['name']}, {side}: {short_reason(f.read(4096))}\n")
    if reasons:
        with open(os.path.join(target, "failed.txt"), "w") as f:
            f.writelines(reasons)
    count += 1
with open(os.path.join(OUT, "README.txt"), "w") as f:
    f.write("Screenshots before (base branch) and after (pull request), one folder per screen:\n"
            "  <group>/<screen>/collage.jpg          both versions side by side, all watch sizes\n"
            "  <group>/<screen>/before/<size>.png    raw screenshots of the base branch\n"
            "  <group>/<screen>/after/<size>.png     raw screenshots of the pull request\n"
            "  <group>/<screen>/failed.txt           why the screen could not be opened (size, side, error)\n"
            "A screen that could not be opened on a size has no PNG there: its steps failed twice, and a screenshot\n"
            "would have shown some other page. The collage marks such a size \"failed\", or \"new\" if only the base\n"
            "branch could not open it (e.g. a screen the pull request adds); failed.txt gives the reason.\n"
            "Sizes: " + "; ".join(d["name"] for d in displays()) + "\n")
print("screens bundled:", count)
