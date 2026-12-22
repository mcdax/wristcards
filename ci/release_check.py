#!/usr/bin/env python3
"""Checks that a release has none of the debug build's test hooks for "Set up on phone" (app/src/debug).

Usage: release_check.py <debug apk> <release apk or aab> [...]
Looks for the hooks' texts in the code and for the names of the network security config in the manifest and among the
files. R8 renames classes but keeps such texts, so they show whether the code is in there. The debug APK is the
counterpart: a trace that is missing there would prove nothing about the release, so that fails too.
"""
import re
import sys
import zipfile

# Extras, the file with the content of the code, a state and the page of the screenshots (SetupDebug.kt).
CODE = ("setupPage", "setup-code.txt", "confirm-long", "wristcards-setup.invalid")
# Binary XML and protobuf (app bundle) keep attribute names as UTF-8 or UTF-16.
MANIFEST = ("networkSecurityConfig",)
# Hosts a debug build may reach without TLS. In the compiled resource, whatever its file is called.
FILES = ("10.0.2.2",)


def contains(data, text):
    return text.encode() in data or text.encode("utf-16-le") in data


def traces(path):
    found = set()
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        dex = [n for n in names if re.search(r"(^|/)classes\d*\.dex$", n)]
        manifests = [n for n in names if re.search(r"(^|/)AndroidManifest\.xml$", n)]
        if not dex or not manifests:
            sys.exit(f"{path}: no code or no manifest found")
        for files, texts in ((dex, CODE), (manifests, MANIFEST), ([n for n in names if n.endswith(".xml")], FILES)):
            for name in files:
                data = z.read(name)
                found |= {text for text in texts if contains(data, text)}
    return found


debug, *releases = sys.argv[1:]
if not releases:
    sys.exit(__doc__)
if missing := {*CODE, *MANIFEST, *FILES} - traces(debug):
    sys.exit(f"{debug}: {sorted(missing)} not found, so this check would not notice them in a release either")
for release in releases:
    if found := traces(release):
        sys.exit(f"{release}: contains test hooks of the debug build: {sorted(found)}")
    print(f"{release}: no test hooks")
