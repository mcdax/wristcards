# AGENTS.md

Notes for coding agents working on this repository. Humans: see [README.md](README.md) and
[CONTRIBUTING.md](CONTRIBUTING.md).

## Read first

- [CONTRIBUTING.md](CONTRIBUTING.md): every change comes with a test, and which kind of test.
- [architecture.md](architecture.md): layers, files and the rules under "Rules you need to know".

## Commands

```sh
./gradlew testDebugUnitTest      # JVM unit tests, run before every push
./gradlew assembleDebug          # debug build
```

The emulator tests and screenshots run on GitHub only: comment `/test` or `/screens` on the pull request. The
`tests` status must be green before merging.

## Rules

- Never weaken or delete a test to make a change pass. If a test is wrong, say so in the pull request.
- Keep the core behind `AnkiRepository` and its `lock` (see architecture.md).
- Do not change the swipe logic in `MainActivity.kt` / `Gestures.kt` without `GesturesTest` and
  `ci/swipe_test.py` passing before and after; it is tuned on real hardware.
- User-visible strings go into every `app/src/main/res/values*/strings.xml` (16 languages), not only English.
- Never commit `local.properties` or credentials; debug builds read the test account from there.
- English for commits, comments and docs.
