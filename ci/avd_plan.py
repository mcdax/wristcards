#!/usr/bin/env python3
"""Every AVD the emulator jobs restore from the cache, for the warm-up workflow (.github/workflows/warm-up.yml).

Usage: avd_plan.py <repository root>
Prints a JSON list, one entry per cache key: [{"cache": ..., "image": ..., "profile": ..., "config": ...}, ...]
Sources, so the warm-up follows them without a list of its own:
- ci/screens_config.py (DEVICES): the emulators of the /screens run.
- .github/workflows/tests.yml: the emulator jobs listed in "Select emulator jobs". Their cache key and AVD are
  written in the workflow itself; this script checks that they still look as expected and fails otherwise, so a
  changed key or AVD in tests.yml cannot silently leave the warm-up storing AVDs nobody restores.
The emulator options must be the same in all three workflows: a quick-boot snapshot only loads with the options it
was taken with.
"""
import json
import os
import re
import sys

root = sys.argv[1]
sys.path.insert(0, os.path.join(root, "ci"))
from screens_config import DEVICES  # noqa: E402


def read(path):
    with open(os.path.join(root, path)) as f:
        return f.read()


def fail(message):
    sys.exit(f"avd_plan.py: {message}; update ci/avd_plan.py and .github/workflows/warm-up.yml to match")


tests = read(".github/workflows/tests.yml")
# The AVD tests.yml creates on a cache miss, and its key: both must match what the warm-up builds below.
for expected in ("key: avd-${{ matrix.api }}-${{ matrix.tag }}-2048-v2",
                 "-d wearos_large_round --force",
                 "system-images;android-${{ matrix.api }};${{ matrix.tag }};${{ matrix.arch || 'x86_64' }}"):
    if expected not in tests:
        fail(f"tests.yml no longer contains {expected!r}")
found = re.search(r"\ball='(\[.*?\])'", tests, re.S)
if not found:
    fail("no emulator list (all='[...]') in tests.yml")
avds = {}
for job in json.loads(found.group(1)):
    avds.setdefault(f"avd-{job['api']}-{job['tag']}-2048-v2", {
        "image": f"system-images;android-{job['api']};{job['tag']};{job.get('arch', 'x86_64')}",
        "profile": "wearos_large_round",
        "config": "",
    })
for name, device in DEVICES.items():
    avd = {key: device[key] for key in ("image", "profile", "config")}
    # The round /screens watch shares the AVD of the tests workflow: same key, so it must be the same AVD.
    if avds.setdefault(device["cache"], avd) != avd:
        fail(f"cache key {device['cache']!r} of the {name!r} emulator names another AVD in tests.yml")

options = {path: re.findall(r"^\s*EMULATOR_OPTIONS: (.*)$", read(path), re.M)
           for path in (".github/workflows/tests.yml", ".github/workflows/screens.yml",
                        ".github/workflows/warm-up.yml")}
if len({tuple(o) for o in options.values()}) != 1 or any(len(o) != 1 for o in options.values()):
    fail(f"EMULATOR_OPTIONS differ between the workflows: {options}")

print(json.dumps([{"cache": key, **avd} for key, avd in sorted(avds.items())]))
