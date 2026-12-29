# AGENTS.md

Instructions for coding agents. Humans: see [README.md](README.md) and [CONTRIBUTING.md](CONTRIBUTING.md).

Wristcards for Anki is a standalone Wear OS app: Kotlin, Compose for Wear OS, one Gradle module (`app`), AGPL.
[architecture.md](architecture.md) maps every source file to a layer.

## Commands

```sh
./gradlew testDebugUnitTest                            # all JVM unit tests
./gradlew testDebugUnitTest --tests "*.GesturesTest"   # one test class
./gradlew assembleDebug                                # debug build
./gradlew lintDebug                                    # Android lint; errors fail the `tests` check
```

Run the unit tests before every push. Also run `assembleDebug` when you change resources or build files.

## Tests

Every change that alters behaviour or appearance comes with a test that would fail without the change. The table in
[CONTRIBUTING.md](CONTRIBUTING.md) says which kind. In short:

- Logic: JUnit 4 test in `app/src/test/`. Plain JVM, no Robolectric, no Android classes. Move the logic out of
  composables and Android classes into plain functions first.
- Behaviour on the watch: a step in `ci/flow_test.py` or `ci/swipe_test.py`.
- Appearance only: a screen in `ci/screens.json`.
- Bug fixes: first a test that reproduces the bug, then the fix.
- Changes to docs, comments or CI only need no new test. Say so in the pull request.

The emulator tests and screenshots run on GitHub only. Do not try to run `ci/*.py` locally.

- Every push to a pull request runs unit tests, lint and the build; the commit status `tests` then stays pending.
  The emulator tests (Wear OS 7, 5, 4, 3, Android 11 without Wear OS, round display) run only on request: a comment
  `/test` runs all of them and is the quality gate – only that run sets `tests` to success, and merging requires it.
  `/test wear-os-7` (one or more of `wear-os-7`, `wear-os-5`, `wear-os-4`, `wear-os-3`, `android-11-watch`,
  `round`) is a quick partial check in between and never sets success; it, a new push or reopening the pull
  request sets `tests` back to pending, so run the full `/test` last. A push that
  only changes docs gets the status right away.
- A comment `/screens` produces before/after collages on three round watch sizes, a square Wear OS watch and an
  upright Android watch without Wear OS.
- Pull requests from forks: pushes run the unit tests read-only and cannot set `tests`; a maintainer's `/test` does.
  CI jobs that run pull request code never get write permissions, secrets or (for forks) cache writes; keep it
  that way when you touch `.github/workflows/`.
- After your last push, wait for the unit tests and build and report the result. Comment `/test` only when the work
  is ready for merging (or when asked), then wait for it and report. If anything visible changed and you are allowed to
  comment on the pull request, comment `/screens`; otherwise state in the pull request that it has not run.
- Never report a check as passed unless you have seen it pass.

## Architecture rules

These are binding.

- Access the core only through `AnkiRepository` and only under its `lock`. Waiting for Wi-Fi and the media sync
  deliberately run outside it (`networkLock`) so studying can go on meanwhile; do not move them under `lock`.
- Never start a full upload on your own. On a conflict (`FULL_SYNC`) the deck list lets the user choose: download
  the server version, upload the watch version (with a second warning) or decide later. Only `FULL_DOWNLOAD`
  (watch empty) runs automatically.
- Rating: saving the rating and removing the card run together in `NonCancellable`. If only the reload fails
  afterwards, the view shows "Try again", which only reloads and does not rate again.
- Undo only reverts what its pill names: the app's own last rating, bury or suspend (`UndoSteps`, checked against the
  core's undo status). A flag or mark change moves the core's undo step and a sync clears its history, so both withdraw
  the pill. Undoing and loading the card again are separate, as with rating: if only the load fails, only that is repeated.
- If an IOE mask is missing, show no image (otherwise the answer would be on the question).
- File access (e.g. `mediaFile`) only on the IO dispatcher; audio files are already resolved during rendering.
- The swipe logic (`dispatchTouchEvent`, `swipedRight`, `BACK_ZONE`, `RATE_LOCK_MS`, `PredictiveBackHandler` in
  `MainActivity.kt`, `Gestures.kt` and `ReviewScreen.kt`) is tuned on real hardware. Change it only if the task asks
  for it. Then run `GesturesTest` before and after your change, get a green `tests` status on the pull request (it includes
  `ci/swipe_test.py`; `main` is the baseline), and say in the pull request that the swipe logic changed.

## Working rules

- Never weaken, skip or delete a test to make a change pass. If a test itself is wrong, explain why in the pull
  request before you change it.
- Do not change `.github/workflows/` or the scripts in `ci/` to get a check green. Adding test steps and screens is
  expected.
- User-visible text goes into `strings.xml`, never into Kotlin code. Add every new or changed string to every
  `app/src/main/res/values*/strings.xml`, translated, not copied from English. Keep format placeholders identical.
- `minSdk` is 30 (Android 11, Wear OS 3), and no emulator test runs that old. Put every call to a newer API behind
  a `Build.VERSION.SDK_INT` check, in a class of its own (see `Android12` in `ReviewScreen.kt`). Lint (`NewApi`)
  fails otherwise. Debug builds hide a missing class (D8 adds a stub for it); release builds crash.
- Do not add dependencies unless the task asks for it. New dependencies must be compatible with the AGPL.
- Stay within the task. No unrelated refactoring or reformatting.
- When you add, remove or rename a source file, update the layer table in `architecture.md`.
- Never commit `local.properties`, and never print its contents in logs, commits or pull requests. Debug builds read
  the test account from it.
- English for code, comments, commits, pull requests and docs. Translations in `strings.xml` are the only exception.

## Pull requests

- Use the sections of `.github/pull_request_template.md` as the pull request body and fill in every one.
- Pull requests are squash-merged. Write the title as the final commit message: a short imperative sentence.
- Merge only when the maintainer asks you to, and only once `tests` is green.

## Code Review Rules

When reviewing, flag:

- Core access outside `AnkiRepository` or outside `lock`, or network waits moved under `lock`.
- Any path that can start a full upload without the user choosing it.
- Changes to the swipe logic that the pull request does not mention.
- File access off the IO dispatcher.
- User-visible text hard-coded in Kotlin or missing from a `values*/strings.xml`.
- A behaviour change without a test, or a test that was weakened, skipped or deleted.
- Credentials or contents of `local.properties`.
