#!/usr/bin/env bash
# Creates the AVD "wear" in $ANDROID_AVD_HOME for one emulator of the CI.
#
# Usage: create_avd.sh <system image> <device profile> ["key=value ..." overrides of the AVD's config.ini]
# Needs cmdline-tools 22.0 and the system image installed (see .github/workflows/tests.yml for why 22.0).
# Used by the warm-up workflow (.github/workflows/warm-up.yml), which stores the AVD with a quick-boot snapshot,
# and by screens.yml when that cache is missing. tests.yml runs the same commands inline: "/test" runs the default
# branch's workflow against a pull request checkout, which may predate this file. Keep them in step: the AVD the
# warm-up stores is the one tests.yml restores under the same key.
set -euo pipefail

image=$1
profile=$2
overrides=${3:-}
mkdir -p "$ANDROID_AVD_HOME"
echo no | "$ANDROID_HOME/cmdline-tools/22.0/bin/avdmanager" create avd -n wear -k "$image" -d "$profile" --force
# Overrides of the device profile (ci/screens_config.py), e.g. the panel size of the upright watch.
set -f  # the overrides are split on spaces, never expanded as file names
for setting in $overrides; do
  sed -i "/^${setting%%=*} *=/d" "$ANDROID_AVD_HOME/wear.avd/config.ini"
  echo "$setting" >> "$ANDROID_AVD_HOME/wear.avd/config.ini"
done
set +f
cat "$ANDROID_AVD_HOME/wear.ini" "$ANDROID_AVD_HOME/wear.avd/config.ini"
# Older avdmanagers write "target=android-0" for the API 37.0 image, whose guest graphics then crash in a loop.
api=$(cut -d';' -f2 <<< "$image")
grep -q "^target=$api" "$ANDROID_AVD_HOME/wear.ini" || { echo "AVD target is not $api" >&2; exit 1; }
