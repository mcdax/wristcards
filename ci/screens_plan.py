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
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from screens_config import CONFIG, DEVICES, displays  # noqa: E402

words = [w.lower() for w in sys.argv[1].replace("/screens", " ").split()]
screens = CONFIG["screens"]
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
