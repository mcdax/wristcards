#!/usr/bin/env bash
# Prints what a /screens screenshot depends on besides the APK, the screen, the scripts and the demo collection: the
# system image, the emulator, its options ($EMULATOR_OPTIONS of the workflow) and the anki package that built the
# demo collection (sdkmanager and pip install the newest ones).
#
# Usage: screens_env.sh <system image package> <python with anki installed>
# Part of every screenshot's key (ci/screens.py --env): a "before" screenshot the warm-up stored is reused only if
# these are the same as in the run that reuses it. The demo collection's content and the day it is used on are added
# by ci/screens.py itself.
set -euo pipefail

image=$1
python=$2
revision() { sed -n 's/^Pkg.Revision=//p' "$1/source.properties"; }
anki=$("$python" -I -c 'import importlib.metadata as m; print(m.version("anki"))')
image_revision=$(revision "$ANDROID_HOME/$(tr ';' '/' <<< "$image")")
echo "image $image $image_revision, emulator $(revision "$ANDROID_HOME/emulator"), anki $anki, options ${EMULATOR_OPTIONS:-}"
