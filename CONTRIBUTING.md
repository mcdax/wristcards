# Contributing

Coding agents: read [AGENTS.md](AGENTS.md) as well.

## Every change comes with a test

Pick the cheapest test that would fail without the change:

| Change | Test | Where |
|---|---|---|
| Logic: calculations, decisions, defaults, parsing | JVM unit test (JUnit 4, no Robolectric) | `app/src/test/…` |
| Behaviour on the watch: gestures, sync, whether something appears or disappears | Step in the emulator tests | `ci/flow_test.py` or `ci/swipe_test.py` |
| Appearance only: layout, spacing, colours, wording | Screen in the screenshot run | `ci/screens.json` |

- If a change fits more than one row, use the first row that fits.
- Move logic out of composables and classes with Android dependencies into plain functions so it can be unit
  tested (see `Gestures.kt`, `gradeButtonWidth`, `centeredContent`, `showsRevealHint`).
- Bug fixes: first a test that reproduces the bug, then the fix.
- Changes to docs, comments or CI only need no new test. Say so in the pull request.
- Never weaken or delete a test to make a change pass. If a test is wrong, say why in the pull request.
- If a change really cannot be tested, say why in the pull request.

## Pull requests

- Run `./gradlew testDebugUnitTest` before you push.
- Every push to a pull request runs unit tests, lint and the build. The emulator tests (Wear OS 7, 5, 4, 3, Android
  11 without Wear OS, round display) run when a maintainer comments `/test`; that full run sets the required check
  `tests` and is needed before merging. `/test wear-os-7` runs only the named jobs (`wear-os-7`, `wear-os-5`,
  `wear-os-4`, `wear-os-3`, `android-11-watch`, `round-display`), as a quick check in between.
  Docs-only changes pass right away.
- Comment `/screens` for before/after collages when anything visible changes.
- Pull requests from forks: the unit tests run on every push, but only a maintainer's `/test` sets the `tests` status
  (and only maintainers can comment `/test` or `/screens`). Ask for it in the pull request when you are done.
- New or changed strings go into every `app/src/main/res/values*/strings.xml`.
- Pull requests are squash-merged.
- Commits and code comments in English.
