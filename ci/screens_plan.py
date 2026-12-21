#!/usr/bin/env python3
"""Which screens a /screens run takes: all, or the groups and screen names given after the command.

Usage: screens_plan.py "<comment or selection>" [--by-emulator]   e.g. "/screens study image"
Prints a JSON matrix for GitHub Actions, one entry per runner:
[{"name": "study", "screens": "question,answer,...", "device": "round", "image": ..., "profile": ..., ...}, ...]
The round displays get one runner per group. Every other emulator (ci/screens_config.py) has few displays and
takes all chosen screens on SHARDS runners (whole groups each, so screens taken in one sequence stay together), named
after the emulator ("square-1", "square-2"; just "square" if the chosen screens are in one group).
--by-emulator: one runner per emulator instead (the warm-up's "before" screenshots, .github/workflows/warm-up.yml).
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
# A page the debug build opens directly (ci/screens.py, ROUTE).
ROUTE = re.compile(r"[A-Za-z]+(/[A-Za-z]+)*")
SHARDS = 2
problems = []
if not isinstance(screens, list) or not 0 < len(screens) <= 100:
    problems.append("screens must be a list of 1 to 100 screens")
    screens = []
for s in screens:
    if not isinstance(s, dict) or not isinstance(s.get("name"), str) or not SCREEN_NAME.fullmatch(s["name"]):
        problems.append(f"screen name {s.get('name') if isinstance(s, dict) else s!r} (allowed: {SCREEN_NAME.pattern})")
    elif not isinstance(s.get("group"), str) or not GROUP_NAME.fullmatch(s["group"]):
        problems.append(f"group {s.get('group')!r} of {s['name']!r} (allowed: {GROUP_NAME.pattern})")
    elif "route" in s and not (isinstance(s["route"], str) and ROUTE.fullmatch(s["route"])):
        problems.append(f"route {s['route']!r} of {s['name']!r} (allowed: {ROUTE.pattern})")
    elif not all(isinstance(s.get(k, []), list) for k in ("steps", "steps_without_route")):
        problems.append(f"steps of {s['name']!r} must be lists")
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
by_emulator = "--by-emulator" in sys.argv[2:]
runners = [(g, "round", [s["name"] for s in screens if s["group"] == g and s["name"] in chosen]) for g in groups]
if by_emulator:
    runners = [("round", "round", [s["name"] for s in screens if s["name"] in chosen])]


def shards(device):
    """The chosen screens of one emulator, split by group into up to SHARDS runners of about equal size."""
    taken = [(g, [s["name"] for s in screens if s["group"] == g and s["name"] in chosen]) for g in groups]
    taken = [(g, names) for g, names in taken if names]
    total = sum(len(names) for _, names in taken)
    parts = [[] for _ in range(1 if by_emulator else min(SHARDS, len(taken)))]
    done = 0
    for g, names in taken:  # groups in order, cut where the share of screens taken so far crosses 1/n, 2/n ...
        parts[min(len(parts) - 1, done * len(parts) // total)] += names
        done += len(names)
    parts = [p for p in parts if p]
    return [(device if len(parts) == 1 else f"{device}-{i}", device, p) for i, p in enumerate(parts, 1)]


others = sorted({d["device"] for d in displays()} - {"round"}, key=list(DEVICES).index)
for device in others:
    runners += shards(device)
names_used = [name for name, _, _ in runners]
if len(set(names_used)) != len(names_used):
    twice = sorted({n for n in names_used if names_used.count(n) > 1})
    sys.exit(f"A group has the name of an emulator's runner: {', '.join(twice)}")
print(json.dumps([{"name": name, "screens": ",".join(taken), "device": device,
                   **{key: DEVICES[device][key] for key in ("image", "profile", "cache", "config")}}
                  for name, device, taken in runners if taken]))
