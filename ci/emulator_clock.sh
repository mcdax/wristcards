#!/usr/bin/env bash
# Sets the emulator's clock to the runner's and prints both clocks.
#
# Usage: emulator_clock.sh [--show]   (the one emulator connected to adb; --show only prints both clocks)
# An emulator resumed from a quick-boot snapshot starts with the clock of the moment the snapshot was taken. The
# warm-up workflow (.github/workflows/warm-up.yml) stores each snapshot once, so that may be weeks ago. Anki sync
# rejects skewed clocks, and which cards of the demo collection are due depends on the date.
# Used after the boot by the emulator jobs of tests.yml and screens.yml; warm-up.yml uses --show to log the clock
# a snapshot is taken with. Fails if the clock is still off by more than 30 s.
set -euo pipefail

max_skew=30

clocks() {
  echo "runner $(date -u +%FT%TZ), emulator $(adb shell date -u +%FT%TZ | tr -d '\r')"
}

# Seconds the emulator's clock is behind the runner's (negative if ahead); empty if adb gave no number.
skew() {
  local guest
  guest=$(adb shell date +%s 2> /dev/null | tr -d '\r') || true
  if [[ "$guest" =~ ^[0-9]+$ ]]; then echo $(( $(date +%s) - guest )); fi
}

in_sync() {
  local s
  s=$(skew)
  [ -n "$s" ] && [ "${s#-}" -le "$max_skew" ]
}

if [ "${1:-}" = --show ]; then
  clocks
  exit 0
fi
echo "before: $(clocks)"
# Set the guest clock from the runner (works without root, also on signed images).
adb shell settings put global auto_time 0
# Right after boot_completed the alarm service sometimes drops the request (seen on the signed Wear OS 7 image,
# where the root fallback below is not allowed): retry before falling back.
for try in 1 2 3 4 5 6 7 8 9 10; do
  adb shell cmd alarm set-time "$(date +%s%3N)" || true
  sleep 2
  if in_sync; then break; fi
  echo "clock still off by $(skew) s after try $try"
done
# Older images ignore set-time; they are not signed, so set the clock as root there. Signed images refuse
# "adb root" (production build), so they have no fallback.
if ! in_sync && adb root; then
  sleep 3
  adb wait-for-device
  adb shell date "@$(date +%s)" > /dev/null || true
fi
echo "after: $(clocks)"
if ! in_sync; then
  echo "The emulator's clock is still off by $(skew) s (more than $max_skew s)" >&2
  exit 1
fi
