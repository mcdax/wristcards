# Wristcards for Anki

<a href="https://play.google.com/store/apps/details?id=de.mcdax.wristcards"><img src="docs/google-play-badge.png" alt="Get it on Google Play" height="80"></a>

A standalone Wear OS app for studying Anki flashcards on your watch. It needs no phone app: cards, media and
review progress come from your Anki server and your reviews are synced back. You need an account on an Anki
server.

**Study only:** Wristcards shows and grades existing cards. Adding or editing cards and decks is not possible on
the watch; do that in Anki on your computer or phone and sync.

It runs the official Anki
scheduler (Anki's Rust core via [anki-backend-android](https://github.com/ankidroid/Anki-Android-Backend)),
keeps the collection on the watch and syncs directly with your Anki server.

Not affiliated with Ankitects or AnkiDroid. "Anki" is a trademark of Ankitects Pty Ltd.

## Video

<a href="https://youtu.be/xZyFYv892Nc"><img src="docs/screenshots/video.jpg" width="720" alt="Watch the Wristcards video on YouTube (1 minute)"></a>

## Screenshots

<table>
<tr><td align="center" width="33%"><img src="docs/screenshots/01-decks.png" width="170" alt="Deck list"><br><sub>Deck list</sub></td><td align="center" width="33%"><img src="docs/screenshots/02-question.png" width="170" alt="Question"><br><sub>Question</sub></td><td align="center" width="33%"><img src="docs/screenshots/03-answer.png" width="170" alt="Answer"><br><sub>Answer</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/04-round-buttons.png" width="170" alt="Cloze card with round answer buttons"><br><sub>Cloze, round buttons</sub></td><td align="center" width="33%"><img src="docs/screenshots/05-undo.png" width="170" alt="Undo"><br><sub>Undo</sub></td><td align="center" width="33%"><img src="docs/screenshots/06-image-occlusion.png" width="170" alt="Image Occlusion"><br><sub>Image Occlusion</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/07-image.png" width="170" alt="Image card"><br><sub>Image card</sub></td><td align="center" width="33%"><img src="docs/screenshots/08-complication.png" width="170" alt="Complication"><br><sub>Complication</sub></td><td align="center" width="33%"><img src="docs/screenshots/09-phone-sign-in.png" width="170" alt="Sign in with your phone"><br><sub>Sign in with your phone</sub></td></tr>
</table>

**Highly configurable:** choose how many answer buttons you see, which ones, in which order and how tall. As a bar along the edge or as separate round buttons, whose size, distance to the edge and tap area you set, and as transparent as you like. Or none, and grade by swipe or double tap.

<img src="docs/screenshots/highly-configurable.png" width="720" alt="Ten watches with different answer buttons: four, slim, two, another order, fading inwards, round, round and large, symbols, just colors and none">

## Features

- Native card rendering (no WebView): cloze, images, audio, Image Occlusion (native and Enhanced), Ultimate Geography
- Grade buttons with words, next interval, both, symbols or just colors, as a bar along the edge of the display or as round buttons; choose which, their order, size, distance to the edge, tap area and transparency, how far the bar fades inwards, or none
- Grading by swipe (left = Again, right = Good, both can be changed or turned off), optionally by double tap, undo
- An assistant sets the buttons up with you when you open your first deck, with a live preview (again any time in the settings)
- Card menu (long press): flag, mark, bury or suspend the card, as in Anki, and undo
- Sign in from your phone: scan the QR code on the watch and enter your account in the browser. It is end-to-end
  encrypted between phone and watch, over the internet or directly in the same Wi-Fi; signing in on the watch works too
- Sync in the background while you study; asks before a full sync could lose data
- Watch face complication with due cards
- 16 languages

## Build

Requires the Android SDK (compileSdk 37.1, build tools 37.0.0) and JDK 17+.

```sh
./gradlew assembleDebug          # debug build (armeabi-v7a + x86_64 for the emulator)
./gradlew assembleRelease        # R8-optimized release (armeabi-v7a + arm64-v8a; add -Pemulator for x86_64)
./gradlew bundleRelease          # app bundle for Google Play
./gradlew assembleRelease -PabiSplits   # one APK per ABI, as attached to GitHub releases
./gradlew testDebugUnitTest      # JVM unit tests
```

The debug build can contain a built-in test account from `local.properties` (`sync.endpoint`, `sync.user`,
`sync.password`); release builds never do.

## Tests

- `./gradlew testDebugUnitTest` runs the JVM unit tests.
- The **Tests** workflow runs the unit tests, Android lint and the build on every push to a pull request, and
  the emulator tests on a `/test` comment (all of them, the merge gate; `/test <job>` for single ones:
  `wear-os-7`, `wear-os-5`, `wear-os-4`, `wear-os-3`, `android-11-watch`, `round`, or only one of the jobs behind them, e.g. `wear-os-7-ui`) or from the
  Actions tab; docs-only changes pass without a run. The emulator tests boot Wear OS 7, 5, 4 and 3 emulators and
  one with Android 11 without Wear OS, install
  the debug build with a demo collection ([ci/make_demo_collection.py](ci/make_demo_collection.py)) and drive the
  app from outside via adb ([ci/swipe_test.py](ci/swipe_test.py), 35 cases for what needs the real system; the full
  gesture grid is a unit test, `GesturesTest`) plus a flow test ([ci/flow_test.py](ci/flow_test.py)) against a real
  Anki sync server: download, cloze/list/image rendering, rating and undo in the collection and on the server, and
  the full-sync conflict prompt. It also runs the tests of the setup relay ([relay/](relay/README.md)) inside the
  Workers runtime and those of the setup page ([setup-page/](setup-page/README.md)) in three browsers. It reports the commit status
  `tests`, which must pass before a pull request can be merged: run it with the pull request's branch as `ref`.
- **Screenshots before/after:** comment `/screens` on a pull request (write access needed). The
  [screens workflow](.github/workflows/screens.yml) builds the base branch and the pull request, takes the screens listed in
  [ci/screens.json](ci/screens.json) on three round watch sizes (227 dp, 192 dp, 192 dp with 130 % font), on a square
  Wear OS watch (192 dp) and on an upright Android watch without Wear OS (201 x 238 dp), and posts before/after
  collages as a PR comment (each run posts a new one at the end of the pull request and removes the previous one;
  `/screens study cards` or `/screens answer` takes only those groups or screens, one runner per group in parallel
  plus two each for the square and the upright watch). Adding a screen is one entry in that file. A screen whose
  steps cannot be carried out shows as "failed" with the reason instead of a screenshot of some other page; one that
  only the base branch cannot open (e.g. a new screen) shows as "new".
- **Warm-up caches:** the [warm-up workflow](.github/workflows/warm-up.yml) runs on every push to `main`, once a
  week and from the Actions tab on `main`. It stores an emulator with a quick-boot snapshot for every emulator of
  `/test` and `/screens`, and the `/screens` debug build of that commit, in the cache of `main`, if they are
  missing. Runs started by a comment cannot write the cache, so they only restore these; without them they boot the
  emulators cold. These entries take most of GitHub's 10 GB per repository; see the workflow for the budget. It also
  takes the "before" screenshots of that commit (kept as artifacts for 30 days): `/screens` reuses those whose
  inputs (APK, screen, display, emulator, scripts, demo collection) are unchanged for a pull request that branched
  off there and takes only the rest. `/screens fresh` (also with groups: `/screens fresh study`) takes all of them
  anew; the warm-up run from the Actions tab with `fresh` does the same for its own.
- **Pull requests from forks** get the same checks. Pushes run the unit tests, lint and build with a read-only
  token, which cannot set
  the `tests` status; a maintainer comments `/test` (and `/screens`) after reading the changes. Jobs that build or
  run pull request code have read-only access, no secrets and do not write caches for forks; only the jobs that
  post results can write, and they treat the results as data.

Which test a change needs: [CONTRIBUTING.md](CONTRIBUTING.md). Architecture notes: [architecture.md](architecture.md).

## License

AGPL-3.0-or-later, see [LICENSE](LICENSE). Anki's core is AGPL-3.0; anki-backend-android is GPL-3.0.
