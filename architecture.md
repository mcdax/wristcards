# Wristcards for Anki – Architecture

Standalone Wear OS app (Kotlin, Compose for Wear OS). The Anki core (Rust, via
`io.github.david-allison:anki-backend-android`) holds the collection on the watch and syncs directly with the
sync server. No WebView: cards are translated from the rendered HTML into custom blocks.

## Layers

| Layer | Files | Purpose |
|---|---|---|
| Data | `AnkiRepository.kt` | The only access to the core. All core calls are serialized via `lock` on `Dispatchers.IO`. Renders cards (with a small cache), rating, bury and suspend, undo, flag and mark, sync, sign-in, sign-out (deletes everything of the account; a marker file finishes it at the next start), deck list as `StateFlow`. |
| | `UndoSteps.kt` | The one step undo may take back (the app's last rating, bury or suspend) and what ends it. No core access, covered by the JVM tests. |
| | `SyncController.kt` | Starts syncs in the process scope (they survive an activity rebuild), holds `SyncState`. |
| | `SyncNetwork.kt` | Which connection a sync uses: a normal sync starts at once on the one the watch has (usually the phone) and tries Wi-Fi if the server is not reachable from there; a first or full sync, new media and, without "Also sync over cellular", a sync through a VPN (which can move to cellular unseen) ask for Wi-Fi first. Each part is repeated at most once, over another allowed connection, and only if the server could not be reached. The watch's own cellular only with "Also sync over cellular". Logs duration and transport of each part. Decisions covered by the JVM tests. |
| | `BackgroundSync.kt` | WorkManager: normal sync every 6 h and shortly after Anki's day rollover (no full sync, no media, not while the app is shown), then refreshes the complication; rollover planning as pure functions. |
| | `CardText.kt` | HTML of a card page → `CardSide` made of `Block`s (text, image, IO image, audio). Pure functions. |
| | `Ruby.kt` | Takes the readings of `<ruby>` (Anki's `{{furigana:Field}}`) out of the HTML and marks what they stand above. Pure functions, covered by the JVM tests. |
| | `CardCss.kt` | Text colors, sizes and decorations from inline styles and the note type's CSS, readable on the dark display. Pure functions, covered by the JVM tests. |
| | `Media.kt` | `CardImages` (decoding, masks, native IO, LRU cache), `CardAudio` (playback, headphone rules). |
| | `Settings.kt`, `Login.kt` | Watch settings (`SettingsStore`, `StateFlow`), host key in the Keystore. |
| | `SyncUrl.kt`, `SignInError.kt` | Sign-in: policy for the server address (`checkSyncUrl`, stricter for an address from the phone than for one typed on the watch, `plainHttpAllowed`), `endpointSwitchAllowed` (whether a new address the server names during sync is kept: only the same server or AnkiWeb's own hosts) and error classes instead of raw messages on screen and in the log. Pure functions, covered by the JVM tests. |
| | `SetupProtocol.kt` | "Set up on phone" (issue #69): secrets, session id, content of the QR code, opening the message from the phone. Pure functions, covered by the JVM tests with `relay/vectors-v1.txt`. |
| | `SetupEndpoints.kt` | Which relays and setup pages there are: built in (`gradle.properties`; no relay = the feature is hidden) or from a signed list; which page goes into the code. Pure functions, covered by the JVM tests. |
| | `RelayClient.kt` | WebSocket to the relay; the only place that uses OkHttp. |
| | `WifiRelay.kt`, `WifiServer.kt` | "On the same Wi-Fi": the watch takes the place of relay and setup page. The one finds the Wi-Fi and reports the same events as `RelayClient`; the other is the small HTTP server, covered by the JVM tests. |
| State | `SetupFlow.kt` | "Set up on phone" as a pure state machine (state, event → state, effects), covered by the JVM tests. |
| | `PhoneSetup.kt` | Carries out its effects in the process scope and keeps the last accepted signed list. The secrets stay in memory. |
| | `ReviewSession.kt` | Study flow of a deck without UI: card, revealed, rate, bury and suspend, undo, flag and mark, errors; one write at a time. Gets the cards through `ReviewCards`, so the JVM tests run it without the core. |
| UI | `MainActivity.kt` | Activity, touch interception for the right swipe (`dispatchTouchEvent`), constants of the swipe logic. |
| | `Orientation.kt` | Orientation the activity requests, from "Lock orientation" and the system's auto-rotate. Pure function, covered by the JVM tests. |
| | `AppNav.kt` | Startup (with error screen), navigation, connection to sync and deck list. |
| | `DeckListScreen.kt`, `DeckListPrefs.kt` | Deck list, legend, conflict prompt; filtering/pinning/collapsing. |
| | `ReviewScreen.kt` | Study view: gestures (swipe, double tap, long press), overlay with undo, done screen. |
| | `CardMenu.kt` | The card's menu (long press): flag with its ring of colors, mark, bury, suspend, undo; its layout per display size (pure functions, covered by the JVM tests) and the long press on a card (`cardLongPress`). |
| | `GradeBar.kt` | Rating buttons: what both styles have in common (`GradeSpec`, `GradeGeometry`), the geometry of the bar (ring segments on a round display, a row on others), drawing, taps (`gradeBarTaps`, on the container so scrolling and swiping still start there; in the invisible room around the buttons the card's own controls come first), screen reader nodes. |
| | `RoundButtons.kt` | The other style, separate round buttons: their geometry, and `fitRoundButtons`, the only place that limits size and distance to the edge to what the display has room for. |
| | `GradeBarSettings.kt` | The rating buttons' settings pages (which buttons in which order, style, what is written on them, how far the bar's colour fades inwards, and per style height or size, distance to the edge, tap area and transparency) with the real buttons as a live preview. |
| | `ButtonWizard.kt` | "Set up buttons", in the rating settings and by itself when the first deck is opened: a few questions in a row (arrows or the crown go through the options) above the real buttons, on a draft that is stored at the end. "Normal" for the tap area makes up for what the buttons, as drawn on this display, lack to a comfortable target. It works out the bar's height for the labels and the fade itself (pure functions, covered by the JVM tests); steps left untouched change nothing. |
| | `CardBlocks.kt` | Rendering of the blocks (text, images, zoom, audio button, hint). |
| | `RubyText.kt` | Text with readings above it (ruby, furigana): makes room for them and draws them. |
| | `Tips.kt` | Intro mode: which one-time tip shows on which screen visit, which gestures a tip lets through, where its text goes. Pure functions, covered by the JVM tests. |
| | `TipOverlay.kt` | Intro mode on screen: seen tips (`TipStore`, in the UI hints next to the reveal counter), targets measured from the layout (`tipTarget`), the overlay (`TipHost`: blur/scrim, ring, text, touch handling) and the tips. |
| | `SettingsScreen.kt`, `CommonUi.kt`, `RoundList.kt`, `Theme.kt` | Settings pages, shared building blocks, round scrolling lists, colors. |
| | `PhoneSetupScreen.kt`, `QrCode.kt` | "Set up on phone": code, confirmation, problems; the QR code's modules and its place on the display (pure functions, covered by the JVM tests). |
| | `FlatTransformation.kt`, `ScrollBar.kt` | Lists without edge effects and a straight scroll bar on displays that are not round. |
| | `DueComplication.kt` | Watch-face complication (stored numbers, fresh while the app is running, at the next visible intraday count change, after 2 h or once the Anki day rolls over). |

`SetupDebug.kt` exists twice: the debug build's has test hooks (other relays, single states for screenshots), the
release's is empty. `ci/release_check.py` checks a release for traces of the former.

## Setup relay (`relay/`)

Not part of the app: a Cloudflare Worker (plain JavaScript) for "Set up on phone" (issue #69). It passes one
end-to-end encrypted sign-in from the setup page on the phone to the watch. Protocol:
[relay/PROTOCOL.md](relay/PROTOCOL.md); code, tests and deployment: [relay/README.md](relay/README.md).

| File | Purpose |
|---|---|
| `relay/src/index.js` | Front Worker: routing, validation, CORS, rate limits, token check, reading the POST body. |
| `relay/src/session.js` | Durable Object `SetupSession`: one session, the watch's WebSocket, expiry. |
| `relay/src/protocol.js` | Constants and small helpers (canonical base64url, session id from the token, capped body reader). |
| `relay/vectors-v1.txt`, `relay/tools/make-vectors.mjs` | Test vectors shared by relay, page and app, and their generator. |
| `relay/tools/probe-watch.mjs` | Post-deploy check: connects to a relay like a watch and expects `ready <n>`. |
| `relay/selfhost/` | The same relay as a container on workerd, for the fallback relay: configuration, image, smoke test. |

The signed list of relays and setup pages (`docs/endpoints-v1.txt` once published), its keys and scripts:
[relay/MANIFEST.md](relay/MANIFEST.md).

## Setup page (`setup-page/`)

Not part of the app: the static page the watch's QR code opens on the phone. It encrypts the sign-in and sends it
through the relay. No framework, no build step for what is uploaded, nothing loaded from elsewhere. The app contains
the page too, for "On the same Wi-Fi" (`watchPageAssets` in `app/build.gradle.kts`). Tests and deployment:
[setup-page/README.md](setup-page/README.md).

| File | Purpose |
|---|---|
| `setup-page/public/app.js` | Takes the code out of the address bar, switches the states, handles the form. |
| `setup-page/public/protocol.js` | The page's side of the protocol: parses the code, encrypts, sends, reads the status. No DOM. |
| `setup-page/public/config.js`, `_headers` | Relay table, and the security headers that allow exactly those relays. |
| `setup-page/public/strings.js` | Texts in the app's languages; field names and button names are the app's. |
| `setup-page/watch/`, `build.mjs` | What is different when the watch serves the page: its `config.js`, and AES-GCM for browsers without WebCrypto over plain HTTP. |
| `setup-page/deploy.sh`, `ci/setup_page_verify.sh` | Upload to Cloudflare (`wrangler.jsonc`) with the commit in `version.txt`; comparison of the live page with that commit. |
| `setup-page/Dockerfile`, `nginx.conf` | Container with the same page, the fallback on the maintainer's server. |
| `ci/setup_send.mjs` | Sends a sign-in like the page, for the emulator test. |

## Rules

The binding rules (core access, sync, rating, undo, masks, file access, swipe logic) are in
[AGENTS.md](AGENTS.md#architecture-rules).

## Build and test

- Debug (emulator + watch, with the built-in test account from `local.properties`): `./gradlew assembleDebug`
- Release (R8, armeabi-v7a + arm64-v8a; `-Pemulator` adds x86_64): `./gradlew assembleRelease`; app bundle for
  Google Play: `./gradlew bundleRelease`
- JVM tests: `./gradlew testDebugUnitTest`
- Baseline profile: `app/src/main/baselineProfiles/baseline-prof.txt` makes Android compile the app's own code and the
  libraries it leans on most when it installs the app, instead of while it is being used. `ci/profile_check.py` checks
  in CI that the release contains it.
- Emulator tests live in `ci/` (`flow_test.py`, `swipe_test.py`) and run on GitHub via `/test`. Which test a change
  needs: [CONTRIBUTING.md](CONTRIBUTING.md).

## Open

- After a process restart, `shownAtMillis` starts anew on the answer side (answer time slightly too short).
- The screen stays on while studying as long as `keepScreenOn` applies; no switch-off after idling.
