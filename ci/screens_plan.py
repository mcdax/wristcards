#!/usr/bin/env python3
"""Which screens a /screens run takes: all, or the groups and screen names given after the command.

Usage: screens_plan.py "<comment or selection>"   e.g. "/screens study image"
Prints a JSON matrix for GitHub Actions, one entry per runner:
[{"name": "study", "screens": "question,answer,...", "device": "round", "image": ..., "profile": ..., ...}, ...]
The round displays get one runner per group. Every other emulator (ci/screens_config.py) has few displays and
takes all chosen screens on one runner, named after the emulator.
Unknown words are reported on stderr and make the run fail, so typos do not silently take everything.
"""
import json
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, DEVICES, displays, slug  # noqa: E402

screens = CONFIG["screens"]
# screens.json comes from the pull request (possibly a fork). Its names end up in file names, artifact names, job
# names and the PR comment, so only plain names are accepted; the other jobs get this checked copy.
SCREEN_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 .%()+-]{0,59}")  # no comma: the matrix lists screens with commas
DISPLAY_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9 ,.%()+-]{0,59}")
GROUP_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,29}")
problems = []
if not isinstance(screens, list) or not 0 < len(screens) <= 100:
    problems.append("screens must be a list of 1 to 100 screens")
    screens = []
for s in screens:
    if not isinstance(s, dict) or not isinstance(s.get("name"), str) or not SCREEN_NAME.fullmatch(s["name"]):
        problems.append(f"screen name {s.get('name') if isinstance(s, dict) else s!r} (allowed: {SCREEN_NAME.pattern})")
    elif not isinstance(s.get("group"), str) or not GROUP_NAME.fullmatch(s["group"]):
        problems.append(f"group {s.get('group')!r} of {s['name']!r} (allowed: {GROUP_NAME.pattern})")
try:
    all_displays = displays()
except (KeyError, TypeError, AttributeError) as e:
    sys.exit(f"screens.json: invalid displays ({e!r})")
if not 0 < len(all_displays) <= 20:
    problems.append("1 to 20 displays")
for d in all_displays:
    if not isinstance(d.get("name"), str) or not DISPLAY_NAME.fullmatch(d["name"]):
        problems.append(f"display name {d.get('name')!r} (allowed: {DISPLAY_NAME.pattern})")
if not problems:
    for kind, items in (("screen", [s["name"] for s in screens]), ("display", [d["name"] for d in all_displays])):
        slugs = [slug(n) for n in items]
        if len(set(slugs)) != len(slugs):
            problems.append(f"two {kind}s with the same file name: {', '.join(sorted(items))}")
if problems:
    sys.exit("screens.json rejected: " + "; ".join(problems))

words = [w.lower() for w in sys.argv[1].replace("/screens", " ").split()]
groups = sorted({s["group"] for s in screens}, key=[s["group"] for s in screens].index)
names = {s["name"].lower().replace(" ", "-"): s["name"] for s in screens}

chosen = set()
unknown = []
for w in words:
    if w in groups:
        chosen |= {s["name"] for s in screens if s["group"] == w}
    elif w.replace(" ", "-") in names:
        chosen.add(names[w.replace(" ", "-")])
    else:
        unknown.append(w)
if unknown:
    print(f"Unknown screens or groups: {', '.join(unknown)}. Groups: {', '.join(groups)}; "
          f"screens: {', '.join(names)}", file=sys.stderr)
    sys.exit(1)
if not chosen:
    chosen = {s["name"] for s in screens}
runners = [(g, "round", [s["name"] for s in screens if s["group"] == g and s["name"] in chosen]) for g in groups]
others = sorted({d["device"] for d in displays()} - {"round"}, key=list(DEVICES).index)
if set(others) & set(groups):
    sys.exit(f"A group has the name of an emulator: {', '.join(set(others) & set(groups))}")
runners += [(device, device, [s["name"] for s in screens if s["name"] in chosen]) for device in others]
print(json.dumps([{"name": name, "screens": ",".join(taken), "device": device,
                   **{key: DEVICES[device][key] for key in ("image", "profile", "cache", "config")}}
                  for name, device, taken in runners if taken]))
