package de.mcdax.wristcards

import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay

internal const val SETUP_ROUTE = "setup/phone"

/** How long the code and the confirmation keep the screen on; after that the watch's own timeout applies again. */
private const val SCREEN_ON_MS = 90_000L

/**
 * "Set up on phone": draws the state of [PhoneSetup]. The start screen's button starts the setup; this screen never
 * does, so one that finds no setup (restored after the process died) goes back to the start screen.
 */
@Composable
internal fun PhoneSetupScreen(nav: NavController) {
    HideClock()
    val config = PhoneSetup.config
    val context = LocalContext.current
    val setup = remember { PhoneSetup.get(context) }
    val live by setup.state.collectAsState()
    val preview = SetupDebug.preview
    val state = preview ?: live
    val dispatch: (SetupEvent) -> Unit = if (preview == null) setup::dispatch else { _ -> }

    val done = config == null || state is SetupState.Idle || state is SetupState.Done
    LaunchedEffect(done) {
        // Also after "Sign in on watch", which has already gone on to another screen.
        if (done && nav.currentDestination?.route == SETUP_ROUTE) nav.popBackStack("decks", inclusive = false)
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val activity = context as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> dispatch(SetupEvent.Shown)
                // Rotating rebuilds the activity: the setup goes on.
                Lifecycle.Event.ON_STOP -> if (activity?.isChangingConfigurations != true) dispatch(SetupEvent.Hidden)
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            // An activity the system destroys comes back with this screen, so the setup is kept (until its deadline).
            val rebuilt = activity != null && !activity.isFinishing && activity.lifecycle.currentState == Lifecycle.State.DESTROYED
            if (!rebuilt) dispatch(SetupEvent.Leave)
        }
    }

    val signInOnWatch = {
        dispatch(SetupEvent.Leave)
        nav.navigate("settings/account") { popUpTo("decks") }
    }
    Box(Modifier.fillMaxSize().background(LocalAnkiColors.current.background)) {
        when (state) {
            SetupState.Idle, SetupState.Done -> {}
            is SetupState.Connecting -> CentredNote(stringResource(if (state.local) R.string.setup_connecting_wifi else R.string.setup_connecting))
            is SetupState.Waiting -> if (state.page == null) CentredNote(stringResource(R.string.setup_connecting)) else {
                KeepScreenOn(state.session)
                val url = remember(state.session, state.page) { setupUrl(state.page, state.relay.rid, state.session) }
                DisposableEffect(url) {
                    SetupDebug.codeShown(context, url)
                    onDispose { SetupDebug.codeShown(context, null) }
                }
                val status = when {
                    state.local -> R.string.setup_on_wifi
                    state.connected -> R.string.setup_waiting
                    else -> R.string.setup_reconnecting
                }
                CodePage(url, stringResource(status), state.local) { way -> dispatch(SetupEvent.Switch(way)) }
            }
            is SetupState.Confirm -> {
                KeepScreenOn(state)
                ConfirmPage(state, onDecline = { dispatch(SetupEvent.Decline) }, onAccept = { dispatch(SetupEvent.Accept) })
            }
            is SetupState.SigningIn -> CentredNote(stringResource(R.string.signing_in))
            is SetupState.Problem -> ProblemPage(state.kind, onNewCode = { dispatch(SetupEvent.NewCode) }, onWay = { dispatch(SetupEvent.Switch(it)) }, signInOnWatch)
        }
    }
}

/** Keeps the screen on for [SCREEN_ON_MS] from now, and again each time the app comes back or [key] changes. */
@Composable
private fun KeepScreenOn(key: Any) {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(key, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            view.keepScreenOn = true
            try {
                delay(SCREEN_ON_MS)
            } finally {
                view.keepScreenOn = false
            }
        }
    }
}

@Composable
private fun CentredNote(text: String) {
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
        Text(
            text, color = LocalAnkiColors.current.text, fontSize = 15.sp * pageTextScale(), textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

private val TITLE_SIZE = 13.sp
private val STATUS_SIZE = 12.sp

/** Smallest size of the two lines around the code, in sp at the normal system font. */
private const val CODE_TEXT_MIN = 8f

/** The arrow under the status line: the page goes on. */
private val CUE_HEIGHT = 5.dp
private val CUE_GAP = 4.dp

/** Room for the arrow under the status line. */
internal val CUE_ROOM = CUE_GAP + CUE_HEIGHT

/**
 * The code with a title above and [status] below, see [qrLayout]. A scanner needs all of it, so it has the whole
 * display; the other way for the message ([local]: this one is the Wi-Fi) is offered further down.
 */
@Composable
private fun CodePage(url: String, status: String, local: Boolean, onWay: (SetupWay) -> Unit) {
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screen = maxHeight
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                .verticalScroll(scroll),
        ) {
            Code(url, status, Modifier.fillMaxWidth().height(screen))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = screen * 0.3f),
            ) {
                PillButton(
                    stringResource(if (local) R.string.setup_over_internet else R.string.setup_on_wifi), ButtonDefaults.filledTonalButtonColors(),
                    onClick = { onWay(if (local) SetupWay.INTERNET else SetupWay.WIFI) },
                )
                if (!local) TrustedNote()
            }
        }
        ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
    }
}

/** The page comes to the phone over plain HTTP, see docs/privacy.md. */
@Composable
private fun TrustedNote() = Text(
    stringResource(R.string.setup_trusted), color = LocalAnkiColors.current.textDim, fontSize = 12.sp * pageTextScale(), textAlign = TextAlign.Center,
)

@Composable
private fun Code(url: String, status: String, modifier: Modifier) {
    val c = LocalAnkiColors.current
    val matrix = remember(url) { qrMatrix(url) }
    val title = stringResource(R.string.setup_scan_title)
    val density = LocalDensity.current
    val minSize = (CODE_TEXT_MIN / density.fontScale.coerceAtLeast(1f)).sp
    val titleStyle = TextStyle(color = c.text, fontSize = TITLE_SIZE, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    val statusStyle = TextStyle(color = c.accent, fontSize = STATUS_SIZE, textAlign = TextAlign.Center)
    val measurer = rememberTextMeasurer()
    val round = LocalConfiguration.current.isScreenRound
    fun height(style: TextStyle) = measurer.measure("X", style, maxLines = 1).size.height
    val statusHeight = height(statusStyle)
    BoxWithConstraints(modifier) {
        val layout = remember(matrix, title, constraints, round, density, measurer) {
            with(density) {
                qrLayout(
                    constraints.maxWidth, constraints.maxHeight, round, matrix.size,
                    titleHeight = height(titleStyle),
                    titleMinWidth = measurer.measure(title, titleStyle.copy(fontSize = minSize), maxLines = 1, softWrap = false).size.width + 1,
                    statusHeight = statusHeight,
                    gap = 4.dp.roundToPx(),
                    margin = 4.dp.roundToPx(),
                    below = CUE_ROOM.roundToPx(),
                )
            }
        }
        // Whole pixels, so every module is equally large and sharp.
        fun Modifier.top(px: Int, width: Int) = absoluteOffset { IntOffset((constraints.maxWidth - width) / 2, px) }
        layout.titleTop?.let {
            CodeLine(title, titleStyle, minSize, Modifier.top(it, layout.titleWidth).width(with(density) { layout.titleWidth.toDp() }).semantics { heading() })
        }
        val description = stringResource(R.string.setup_qr_description)
        Canvas(
            Modifier.top(layout.codeTop, layout.side).size(with(density) { layout.side.toDp() })
                // A fixed text: the content of the code is a secret.
                .semantics { contentDescription = description; role = Role.Image },
        ) {
            val m = layout.module
            drawRoundRect(Color.White, size = Size(layout.side.toFloat(), layout.side.toFloat()), cornerRadius = CornerRadius(2f * m))
            for (y in 0 until matrix.size) for (x in 0 until matrix.size) {
                if (matrix.dark(x, y)) {
                    val at = Offset(((x + QR_QUIET_ZONE) * m).toFloat(), ((y + QR_QUIET_ZONE) * m).toFloat())
                    drawRect(Color.Black, at, Size(m.toFloat(), m.toFloat()))
                }
            }
        }
        CodeLine(
            "● $status", statusStyle, minSize,
            Modifier.top(layout.statusTop, layout.statusWidth).width(with(density) { layout.statusWidth.toDp() })
                // Without the dot, which is decoration.
                .clearAndSetSemantics { text = AnnotatedString(status); liveRegion = LiveRegionMode.Polite },
        )
        val cue = with(density) { Size((CUE_HEIGHT * 2).toPx(), CUE_HEIGHT.toPx()) }
        val cueTop = with(density) { layout.statusTop + statusHeight + CUE_GAP.roundToPx() }
        Canvas(Modifier.top(cueTop, cue.width.toInt()).size(CUE_HEIGHT * 2, CUE_HEIGHT)) {
            val line = 1.5.dp.toPx()
            val tip = Offset(size.width / 2, size.height - line / 2)
            for (x in listOf(line / 2, size.width - line / 2)) drawLine(c.textDim, Offset(x, line / 2), tip, line, StrokeCap.Round)
        }
    }
}

/** One line that shrinks down to [minSize] to fit its width. */
@Composable
private fun CodeLine(text: String, style: TextStyle, minSize: TextUnit, modifier: Modifier) = BasicText(
    text, modifier, style = style, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
    autoSize = TextAutoSize.StepBased(minFontSize = minSize, maxFontSize = style.fontSize, stepSize = 0.25.sp),
)

/** "Sign in?" with everything that will be used, in full: the user decides by it, so nothing is cut off. */
@Composable
private fun ConfirmPage(confirm: SetupState.Confirm, onDecline: () -> Unit, onAccept: () -> Unit) {
    val c = LocalAnkiColors.current
    val scale = pageTextScale()
    val round = LocalConfiguration.current.isScreenRound
    val scroll = rememberScrollState()
    val scrollFocus = remember { FocusRequester() }
    val titleFocus = remember { FocusRequester() }
    // The title takes the focus, so a screen reader starts there; the crown still reaches the column around it.
    LaunchedEffect(confirm) { titleFocus.requestFocus() }
    val title = stringResource(R.string.setup_confirm_title)
    BoxWithConstraints(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), scrollFocus)
                .verticalScroll(scroll)
                .heightIn(min = this.maxHeight)
                .padding(horizontal = if (round) 24.dp else 12.dp, vertical = if (round) 22.dp else 12.dp),
        ) {
            Text(
                title, color = c.text, fontSize = 15.sp * scale,
                fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
                modifier = Modifier.focusRequester(titleFocus).focusable().semantics { heading() },
            )
            Text(confirm.credentials.user, color = c.text, fontSize = 13.sp * scale, textAlign = TextAlign.Center)
            Text(
                confirm.url.ifEmpty { stringResource(R.string.setup_ankiweb) },
                color = c.textDim, fontSize = 12.sp * scale, textAlign = TextAlign.Center,
            )
            if (!confirm.encrypted) {
                Text(stringResource(R.string.setup_not_encrypted), color = c.hard, fontSize = 12.sp * scale, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.size(3.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                AnswerButton("✕", stringResource(R.string.setup_decline), c.again, onDecline)
                AnswerButton("✓", stringResource(R.string.sign_in), c.good, onAccept)
            }
        }
        val minScroll = with(LocalDensity.current) { 1.dp.toPx() }
        if (scroll.maxValue > minScroll) ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
    }
}

/** Round tonal button in the colours of the rating buttons; [label] is what a screen reader says. */
@Composable
private fun AnswerButton(glyph: String, label: String, hue: Color, onClick: () -> Unit) {
    val container = tonalContainer(hue, LocalAnkiColors.current.background)
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(52.dp).semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(containerColor = container, contentColor = hue),
    ) {
        Text(glyph, fontSize = 20.sp, modifier = Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun ProblemPage(problem: SetupProblem, onNewCode: () -> Unit, onWay: (SetupWay) -> Unit, onSignInOnWatch: () -> Unit) {
    val text = when (problem) {
        SetupProblem.Expired -> R.string.setup_expired
        SetupProblem.Offline -> R.string.setup_offline
        SetupProblem.Unavailable -> R.string.setup_unavailable
        SetupProblem.NoWifi -> R.string.setup_no_wifi
        SetupProblem.BadMessage -> R.string.setup_bad_message
        SetupProblem.BadServer -> R.string.setup_bad_server
        SetupProblem.UpdateApp -> R.string.setup_update_app
        is SetupProblem.SignInFailed -> problem.error.text
    }
    val button = when (problem) {
        SetupProblem.Offline, SetupProblem.Unavailable, SetupProblem.NoWifi, SetupProblem.UpdateApp -> R.string.retry
        else -> R.string.setup_new_code
    }
    val firstLine = remember { mutableFloatStateOf(0f) }
    EdgeButtonPage(
        stringResource(button), onNewCode, firstLineWidth = { firstLine.floatValue },
        below = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                when (problem) {
                    SetupProblem.Offline, SetupProblem.Unavailable -> {
                        TextLink(stringResource(R.string.setup_show_wifi)) { onWay(SetupWay.WIFI) }
                        TrustedNote()
                    }
                    SetupProblem.NoWifi -> TextLink(stringResource(R.string.setup_over_internet)) { onWay(SetupWay.INTERNET) }
                    else -> {}
                }
                TextLink(stringResource(R.string.sign_in_on_watch), onSignInOnWatch)
            }
        },
    ) {
        Text(
            stringResource(text), color = LocalAnkiColors.current.text, fontSize = 14.sp * pageTextScale(), textAlign = TextAlign.Center,
            onTextLayout = { firstLine.floatValue = it.getLineRight(0) - it.getLineLeft(0) },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}
