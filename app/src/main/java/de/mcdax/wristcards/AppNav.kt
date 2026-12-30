package de.mcdax.wristcards

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.LocalContentColor
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.currentBackStackEntryAsState
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/**
 * The destinations to open one after the other for the debug extra "debugRoute" (MainActivity, used by the screenshots
 * in ci/screens.json): a settings page comes with the settings overview below it, as when a user taps there, so back
 * leads to the same place. [pages] are the names of the settings pages, [parents] the pages reached from another
 * page than the overview, with that page. Empty for anything else, including a page
 * that does not exist.
 */
internal fun debugBackStack(route: String, pages: Collection<String>, parents: Map<String, String> = emptyMap()): List<String> = when {
    route == "settings" -> listOf("settings")
    route.startsWith("settings/page/") && route.removePrefix("settings/page/") in pages ->
        listOfNotNull("settings", parents[route.removePrefix("settings/page/")]?.let { "settings/page/$it" }, route)
    else -> emptyList()
}

@Composable
internal fun App(
    startup: Deferred<Result<AnkiRepository>>,
    openDeck: String? = null,
    previewCard: Long? = null,
    openRoute: String? = null,
    restoring: Boolean = false,
    onReady: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(startup) }
    var result by remember { mutableStateOf<Result<AnkiRepository>?>(null) }
    LaunchedEffect(pending) { result = pending.await() }
    val r = result
    if (r != null) SideEffect(onReady)
    when {
        // The system splash covers loading (MainActivity); only a retry after an error lands here.
        r == null -> Box(Modifier.fillMaxSize().background(Color.Black))
        r.isFailure -> ErrorNote(
            stringResource(R.string.open_failed),
            r.exceptionOrNull()?.message,
            onRetry = {
                result = null
                pending = scope.async(Dispatchers.IO) { openRepository(context.applicationContext) }
            },
        )
        else -> LoadedApp(r.getOrThrow(), openDeck, previewCard, openRoute, restoring)
    }
}

@Composable
private fun LoadedApp(repo: AnkiRepository, openDeck: String?, previewCard: Long?, openRoute: String?, restoring: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nav = rememberSwipeDismissableNavController()
    // Lives here instead of in the deck list so the scroll position survives studying.
    val listState = rememberTransformingLazyColumnState()
    // Sync and deck list live outside the UI and survive an activity rebuild.
    val syncer = remember { SyncController.get(context) }
    val sync by syncer.state.collectAsState()
    val decks by repo.deckTree.collectAsState()
    val account by repo.accountState.collectAsState()
    val signedOut = account == Account.SignedOut
    // Null if no relay is configured: the start screen then offers only the manual sign-in.
    val phoneSetup = remember { if (PhoneSetup.config == null) null else PhoneSetup.get(context) }
    val phoneSetupState = phoneSetup?.state?.collectAsState()?.value
    var decksLoaded by remember { mutableStateOf(false) }
    var startupDrawn by remember { mutableStateOf(false) }
    // Watch settings
    val store = remember { SettingsStore.get(context) }
    val settings by store.flow.collectAsState()
    // Hidden decks do not count in the watch-face complication.
    LaunchedEffect(settings.hiddenDecks) { refreshDueComplication(context) }

    fun runSync() = syncer.sync()

    LaunchedEffect(Unit) {
        decksLoaded = true
        syncer.previewConflictIfRequested()
        // NavController restores its study view itself. Neither navigate again
        // nor put the startup sync in the shared backend queue before it.
        if (restoring) return@LaunchedEffect
        when {
            SetupDebug.preview != null -> nav.navigate(SETUP_ROUTE)
            previewCard != null -> nav.navigate("preview/$previewCard")
            openRoute != null -> {
                val stack = debugBackStack(openRoute, settingsPageNames, settingsPageParents)
                // ci/screens.py reads this line: for a route this build does not know, it takes the screen through
                // taps instead of the deck list it would otherwise capture.
                if (BuildConfig.DEBUG) {
                    android.util.Log.i("WristcardsRoute", (if (stack.isEmpty()) "unknown " else "opened ") + openRoute)
                }
                stack.forEach { nav.navigate(it) }
            }
            else -> decks.firstOrNull { it.name == openDeck }?.let { nav.navigate("review/${it.deckId}") }
                ?: run { if (store.current.syncOnOpen && !signedOut) runSync() } // Auto-sync on open
        }
    }

    // Right after signing in: fetch the collection without waiting for a manual sync.
    var wasSignedOut by remember { mutableStateOf(signedOut) }
    LaunchedEffect(signedOut) {
        if (wasSignedOut && !signedOut) runSync()
        // Right after signing out: back to the start screen, which offers signing in again.
        if (!wasSignedOut && signedOut) nav.popBackStack("decks", inclusive = false)
        wasSignedOut = signedOut
    }

    if (decksLoaded) LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }
        (context as? android.app.Activity)?.reportFullyDrawn()
        startupDrawn = true
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiPerf", "decks ready")
    }

    LaunchedEffect(decks, startupDrawn) {
        // Draw the filled deck list first; preloading is not part of the startup path.
        if (!startupDrawn) return@LaunchedEffect
        kotlinx.coroutines.delay(250)
        try { repo.preloadUpcomingCards() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { android.util.Log.w("AnkiPerf", "Optional preloading skipped", e) }
    }

    // Swiping right shows the deck list underneath when going back, instead of a black screen.
    // Swipe shortcuts need the right swipe; then leave the deck only via the back button.
    val backStack = nav.currentBackStackEntryAsState()
    val route = backStack.value?.destination?.route
    // Intro tips on the deck list (Tips.kt): at most one per visit, a visit starting whenever the deck list comes
    // to the front. The complication tip needs a watch face (Wear OS) and a sync that worked.
    val tipStore = remember { TipStore.get(context) }
    val tipsSeen by tipStore.seen.collectAsState()
    val syncedOnce by tipStore.syncedOnce.collectAsState()
    LaunchedEffect(sync) { if (sync == SyncState.Done) tipStore.synced() }
    val watch = remember { context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH) }
    var deckTip by remember { mutableStateOf<Tip?>(null) }
    var deckTipDone by remember { mutableStateOf(false) }
    LaunchedEffect(route) {
        if (route == "decks") {
            deckTip = null
            deckTipDone = false
        }
    }
    // A deck row to point at: hidden or filtered-out decks don't count (DeckListPrefs.kt).
    val hasDeckRow = remember(decks, settings) { arrangeDecks(decks, settings).isNotEmpty() }
    val deckTipCandidate = if (route == "decks" && !signedOut && sync != SyncState.NeedsConfirmation) {
        Tips.deckList(tipsSeen, hasDeckRow, watch, syncedOnce, tipInVisit = deckTipDone || deckTip != null)
    } else null
    LaunchedEffect(deckTipCandidate) {
        if (deckTipCandidate != null && deckTip == null && !deckTipDone) deckTip = deckTipCandidate
    }
    fun closeDeckTip(skipAll: Boolean) {
        deckTip?.let { tipStore.markSeen(it) }
        if (skipAll) tipStore.skipAll()
        deckTip = null
        deckTipDone = true
    }
    // Make leaving harder: only pressing back twice within 2 s closes the app.
    var exitArmed by remember { mutableStateOf(false) }
    LaunchedEffect(exitArmed) {
        if (exitArmed) {
            kotlinx.coroutines.delay(2000)
            exitArmed = false
        }
    }
    val clockCover = remember { ClockCover() }
    CompositionLocalProvider(LocalSettings provides settings, LocalClockCover provides clockCover) {
    AppScaffold(
        timeText = { if (showsClock() && clockCover.count == 0) Clock() },
        containerColor = LocalAnkiColors.current.background,
        contentColor = LocalContentColor.current,
    ) {
    SwipeDismissableNavHost(
        navController = nav,
        startDestination = "decks",
        // On newer Wear OS versions the back swipe arrives as a system edge gesture;
        // swipe-to-rate in the middle of the card doesn't interfere, so always on.
        userSwipeEnabled = true,
    ) {
        composable("decks") {
            Box(Modifier.fillMaxSize()) {
            // Nothing to study without an account: show only the sign-in prompt.
            if (signedOut) WelcomeScreen(
                onSignIn = { nav.navigate("settings/account") },
                onPhoneSetup = phoneSetup?.let { setup -> { setup.open(); nav.navigate(SETUP_ROUTE) { launchSingleTop = true } } },
                signingIn = phoneSetupState is SetupState.SigningIn,
            ) else
                DeckList(
                    listState, sync, decks, onSync = ::runSync, onOpen = { nav.navigate("review/${it.deckId}") },
                    onResolveConflict = { syncer.sync(resolve = it) },
                    onDismissFullDownload = syncer::dismissConfirmation,
                    // Filter/pin/collapse and access to the settings
                    settings = settings, onSettingsChange = store::update, onSettings = { nav.navigate("settings") },
                    // Read live here, not the `route` captured above: the destination's content may outlive the
                    // composition that built it (seen on Wear OS 7), and a captured value would stay stale.
                    tip = deckTip.takeIf { backStack.value?.destination?.route == "decks" }, onTipClose = ::closeDeckTip,
                )

            if (exitArmed) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    Toast(stringResource(R.string.back_again_to_exit), Modifier.padding(bottom = TOAST_BOTTOM))
                }
            }
            }
        }
        // Settings pages (SettingsScreen.kt)
        settingsGraph(nav, repo) { decks }
        composable(SETUP_ROUTE) { PhoneSetupScreen(nav) }
        composable("review/{deckId}") { entry ->
            val deckId = entry.arguments?.getString("deckId")?.toLongOrNull()
            val deck = decks.firstOrNull { it.deckId == deckId } ?: return@composable
            ReviewScreen(repo, deck, onBack = {
                nav.popBackStack()
                // Reload the numbers locally right away, not only after the sync.
                scope.launch { runCatching { repo.decks() } }
                // Only when actually leaving the deck, not when Wear OS tears down
                // the activity in the background.
                if (store.current.syncOnDeckExit) runSync()
            })
        }
        composable("preview/{cardId}") { entry ->
            val cid = entry.arguments?.getString("cardId")?.toLongOrNull() ?: return@composable
            ReviewScreen(repo, deck = null, previewCard = cid, onBack = { nav.popBackStack() })
        }
    }
    // Outside the NavHost: in its start destination, back doesn't reach us on the watch.
    // Back button and back swipe both end up here.
    val activity = context as? android.app.Activity
    androidx.activity.compose.BackHandler(enabled = route == "decks" && settings.confirmExit) {
        if (exitArmed) activity?.finish() else exitArmed = true
    }
    }
    }
}
