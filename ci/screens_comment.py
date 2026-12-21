#!/usr/bin/env python3
"""PR comment with the before/after collages: new collages replace their screen's block, the others stay.

Usage: screens_comment.py <existing comment file or ""> <collage dir> <image base URL> <short sha> > comment.md
The collage dir contains <screen>.jpg, changes.json and failed.json from collage.py (checked by screens_check.py).
Changed screens and screens that could not be opened on some size are listed at the top and shown expanded;
unchanged ones are collapsed. A size on which only the base branch could not open the screen (e.g. a screen the
pull request adds) counts as changed ("new"); a size on which the pull request could not open it counts as failed.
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
SIDES = {"before": "base branch only", "after": "this pull request", "both": "base branch and this pull request"}


def plural(count, word):
    return f"{count} {word}{'' if count == 1 else 's'}"


def sizes(text):
    return text.split("|") if text else []


old = open(EXISTING).read() if EXISTING and os.path.exists(EXISTING) else ""
# key -> {"changed": sizes that look different, "new": sizes only the pull request could open,
#         "failed": sizes the pull request could not open, "body": block text}
blocks = {}
for key, changed, new, failed, body in re.findall(
        r"<!-- screen:([a-z0-9-]+) changed:([^\n]*?)(?: new:([^\n]*?))?(?: failed:([^\n]*?))? -->\n(.*?)<!-- /screen -->",
        old, re.S):
    blocks[key] = {"changed": sizes(changed), "new": sizes(new), "failed": sizes(failed), "body": body}


def read(name):
    path = os.path.join(COLLAGES, name)
    return json.load(open(path)) if os.path.exists(path) else {}


changes, failures = read("changes.json"), read("failed.json")
for screen in SCREENS:
    key = slug(screen["name"])
    if key not in changes:
        continue
    fails = failures.get(key, {})
    new = [s for s in changes[key] if fails.get(s, {}).get("side") == "before"]
    changed = [s for s in changes[key] if s not in new]
    failed = [s for s in fails if s not in changes[key]]
    note = " · ".join(([f"changed on {'; '.join(changed)}"] if changed else [])
                      + ([f"new on {'; '.join(new)}"] if new else [])
                      + ([f"could not be opened on {'; '.join(failed)}"] if failed else [])) or "no change"
    # Why it could not be opened, per size (the reason is plain text, see screens_config.REASON).
    why = "".join(f"- {s}, {SIDES[f['side']]}" + (f": `{f['reason']}`" if f["reason"] else "") + "\n"
                  for s, f in fails.items())
    body = (f"<details{' open' if changed or new or failed else ''}><summary>{screen['name']} — {note} ({SHA})"
            f"</summary>\n\n" + (f"Could not be opened:\n\n{why}\n" if why else "")
            + f"![{screen['name']}]({BASE}/{key}.jpg)\n\n</details>\n")
    blocks[key] = {"changed": changed, "new": new, "failed": failed, "body": body}

names = {slug(s["name"]): s["name"] for s in SCREENS}
taken = [k for k in names if k in blocks]
changed = [k for k in taken if blocks[k]["changed"] or blocks[k]["new"]]
new = [k for k in taken if blocks[k]["new"]]
failed = [k for k in taken if blocks[k]["failed"]]


def where(key, kinds):
    return " · ".join(f"{label}{'; '.join(blocks[key][kind])}" for kind, label in kinds if blocks[key][kind])


print(MARKER)
print("### Screenshots before / after")
if changed:
    print(f"**{len(changed)} of {plural(len(taken), 'screen')} changed:** "
          + ", ".join(f"{names[k]} ({where(k, (('changed', ''), ('new', 'new on ')))})" for k in changed))
elif failed:
    print("**No visible changes** on the screens that could be opened.")
else:
    print("**No visible changes** on any of the screens taken.")
if new:
    print()
    print(f"**{plural(len(new), 'screen')} could only be opened with this pull request** (new screens, or screens the"
          " base branch could not open; counted as changed): "
          + ", ".join(f"{names[k]} ({where(k, (('new', ''),))})" for k in new))
if failed:
    print()
    print(f"**{plural(len(failed), 'screen')} could not be opened** (no screenshot, marked \"failed\"; the reason is in"
          " the screen's block): " + ", ".join(f"{names[k]} ({where(k, (('failed', ''),))})" for k in failed))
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
        b = blocks[key]
        print(f"<!-- screen:{key} changed:{'|'.join(b['changed'])}" + (f" new:{'|'.join(b['new'])}" if b["new"] else "")
              + (f" failed:{'|'.join(b['failed'])}" if b["failed"] else "") + f" -->\n{b['body']}<!-- /screen -->")
    print()
