#!/usr/bin/env bash
# Boots the AVD "wear" (ci/create_avd.sh, or restored from the warm-up's cache) for the /screens screenshots.
#
# Usage: boot_emulator.sh <AVD cache hit: true|false>
# Used by screens.yml and by the warm-up's "before" screenshots (warm-up.yml), so both boot the same way.
# $EMULATOR_OPTIONS must be those the snapshot was taken with. The emulator keeps running in the background and
# never saves a snapshot. Reports the boot time (snapshot or cold) to the log and, on GitHub, the step summary.
set -euo pipefail

start=$(date +%s)
# shellcheck disable=SC2086  # the options are split on purpose
emulator -avd wear $EMULATOR_OPTIONS -no-snapshot-save > emulator.log 2>&1 &
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ]; do sleep 3; done
# "snapshot" only if the emulator loaded one: a cached AVD whose snapshot no longer loads boots cold.
kind=$(grep -q "Successfully loaded snapshot" emulator.log && echo snapshot || echo cold)
echo "boot ($kind, AVD cache hit: ${1:-false}): $(( $(date +%s) - start )) s" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
# A snapshot resumes with the clock of the moment it was taken (possibly weeks ago); the due cards of the demo
# collection depend on the date.
bash "$(dirname "$0")/emulator_clock.sh"
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell am get-config | head -1
