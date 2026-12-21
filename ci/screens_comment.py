#!/usr/bin/env python3
"""PR comment with the before/after collages: new collages replace their screen's block, the others stay.

Usage: screens_comment.py <existing comment file or ""> <collage dir> <image base URL> <short sha> > comment.md
The collage dir contains <screen>.jpg, changes.json and failed.json from collage.py. Changed screens and screens
that could not be opened on some size are listed at the top and shown expanded; unchanged ones are collapsed.
"""
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, displays, slug  # noqa: E402

MARKER = "<!-- wristcards-screens -->"
EXISTING, COLLAGES, BASE, SHA = sys.argv[1:5]
SCREENS = CONFIG["screens"]
GROUPS = sorted({s["group"] for s in SCREENS}, key=[s["group"] for s in SCREENS].index)

old = open(EXISTING).read() if EXISTING and os.path.exists(EXISTING) else ""
# key -> (changed sizes, sizes on which it could not be opened, block text)
blocks = {}
for key, sizes, fails, body in re.findall(
        r"<!-- screen:([a-z0-9-]+) changed:(.*?)(?: failed:(.*?))? -->\n(.*?)<!-- /screen -->", old, re.S):
    blocks[key] = (sizes.split("|") if sizes else [], fails.split("|") if fails else [], body)


def read(name):
    path = os.path.join(COLLAGES, name)
    return json.load(open(path)) if os.path.exists(path) else {}


changes, failures = read("changes.json"), read("failed.json")
for screen in SCREENS:
    key = slug(screen["name"])
    if key not in changes:
        continue
    sizes, fails = changes[key], failures.get(key, [])
    note = "; ".join(([f"changed on {'; '.join(sizes)}"] if sizes else [])
                     + ([f"failed on {'; '.join(fails)}"] if fails else [])) or "no change"
    body = (f"<details{' open' if sizes or fails else ''}><summary>{screen['name']} — {note} ({SHA})</summary>\n\n"
            f"![{screen['name']}]({BASE}/{key}.jpg)\n\n</details>\n")
    blocks[key] = (sizes, fails, body)

names = {slug(s["name"]): s["name"] for s in SCREENS}
changed = [k for k in names if k in blocks and blocks[k][0]]
failed = [k for k in names if k in blocks and blocks[k][1]]
print(MARKER)
print("### Screenshots before / after")
if changed:
    print(f"**{len(changed)} of {len([k for k in names if k in blocks])} screens changed:** "
          + ", ".join(f"{names[k]} ({'; '.join(blocks[k][0])})" for k in changed))
else:
    print("**No visible changes** on any of the screens taken.")
if failed:
    print()
    print(f"**{len(failed)} screens could not be opened** (no screenshot, marked \"failed\"): "
          + ", ".join(f"{names[k]} ({'; '.join(blocks[k][1])})" for k in failed))
print()
print("Watch sizes: " + "; ".join(d["name"] for d in displays()) + ". `/screens` takes all screens, "
      "`/screens <group or screen> …` only those (groups: " + ", ".join(GROUPS) + "). Changed areas are red in the "
      "third column; the commit in each title shows when that screen was last taken.")
print()
for group in GROUPS:
    keys = [slug(s["name"]) for s in SCREENS if s["group"] == group and slug(s["name"]) in blocks]
    if not keys:
        continue
    print(f"**{group}**")
    print()
    for key in keys:
        sizes, fails, body = blocks[key]
        print(f"<!-- screen:{key} changed:{'|'.join(sizes)}{' failed:' + '|'.join(fails) if fails else ''} -->\n"
              f"{body}<!-- /screen -->")
    print()
