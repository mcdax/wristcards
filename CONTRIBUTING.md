# Contributing

## Every change comes with a test

Pick the cheapest test that would fail without the change:

| Change | Test | Where |
|---|---|---|
| Logic: calculations, decisions, defaults, parsing | JVM unit test | `app/src/test/…` |
| Behaviour on the watch: gestures, sync, what appears or disappears | Step in the emulator tests | `ci/flow_test.py` or `ci/swipe_test.py` |
| Appearance only: layout, spacing, colours, text | Screen in the screenshot run | `ci/screens.json` |

- Move logic out of composables and classes with Android dependencies into plain functions so it can be unit
  tested (see `Gestures.kt`, `gradeButtonWidth`, `centeredContent`, `showsRevealHint`).
- Bug fixes: first a test that reproduces the bug, then the fix.
- If a change really cannot be tested, say why in the pull request.

## Pull requests

- Comment `/test` to run the required check (unit + emulator tests, Wear OS 7 and 5).
- Comment `/screens` for before/after collages when anything visible changes.
- Commits and code comments in English.
