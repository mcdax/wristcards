package de.mcdax.wristcards

import android.content.Context
import android.content.Intent
import java.io.File

/**
 * Test hooks for "Set up on phone". Only in the debug source set: a release contains the empty object of the same
 * name (ci/release_check.py checks that). Activity extras, kept until the process ends:
 * - `--es relays "a=http://10.0.2.2:8787,b=…"`: these relays instead of the built-in ones;
 * - `--es setupPage "<origin>,…"`: these setup pages instead of the built-in ones, checked in this order;
 * - `--es setup <state>`: shows one state of the setup screen without any network, for screenshots.
 *
 * With `relays` the content of the code on the screen is also in the app-private file [CODE_FILE], where the
 * emulator test fetches it with run-as; never in the log, and never for a code of a real relay.
 */
internal object SetupDebug {
    private const val CODE_FILE = "setup-code.txt"

    /** The emulator's host and the watch itself: the only places a debug build may reach without TLS. */
    private val plainHosts = setOf("10.0.2.2", "127.0.0.1")

    var config: SetupConfig? = null
        private set
    var preview: SetupState? = null
        private set
    private var overridden = false

    fun start(context: Context, intent: Intent?) {
        val relays = intent?.getStringExtra("relays")?.split(',')?.map { Relay(it.substringBefore('='), it.substringAfter('=', "")) }
        val setupPages = intent?.getStringExtra("setupPage")?.split(',')
        if (relays != null || setupPages != null) {
            // Only the preferred one: the code then never depends on whether the real page is up.
            val pages = setupPages ?: listOf(BuildConfig.SETUP_PAGE_ORIGIN)
            val used = relays ?: PhoneSetup.config?.relays.orEmpty()
            require(used.isNotEmpty() && used.all { validRelayUrl(it.url, plainHosts) } && pages.all { validPageOrigin(it, plainHosts) }) {
                "Bad relays or setupPage extra"
            }
            config = SetupConfig(used, pages)
            overridden = relays != null
            codeShown(context, null)
        }
        intent?.getStringExtra("setup")?.let { name ->
            preview = previewState(name)
            // A reserved name: scanning a published screenshot leads nowhere.
            config = SetupConfig(listOf(DEMO_RELAY), listOf(DEMO_PAGE))
        }
    }

    fun codeShown(context: Context, url: String?) {
        if (!overridden) return
        val file = File(context.filesDir, CODE_FILE)
        if (url == null) file.delete() else file.writeText(url)
    }

    private const val DEMO_PAGE = "https://wristcards-setup.invalid"
    private val DEMO_RELAY = Relay("a", "https://relay.invalid")

    private fun previewState(name: String): SetupState? {
        val session = SetupSession(ByteArray(32), ByteArray(32))
        fun waiting(connected: Boolean) = SetupState.Waiting(session, DEMO_RELAY, Long.MAX_VALUE, connected, retries = 0, DEMO_PAGE)
        fun confirm(user: String, url: String, encrypted: Boolean = true) =
            SetupState.Confirm(SetupCredentials(url, user, ""), url, encrypted, Long.MAX_VALUE)
        return when (name) {
            "connecting" -> SetupState.Connecting(null, Long.MAX_VALUE, emptyList(), emptySet(), null, null, fetched = false, answered = false, page = null)
            "qr" -> waiting(connected = true)
            "reconnecting" -> waiting(connected = false)
            "connecting-wifi" -> SetupState.Connecting(null, Long.MAX_VALUE, listOf(LOCAL_RELAY), emptySet(), null, null, fetched = true, answered = false, page = null)
            // An address for documentation, as long as they get.
            "qr-wifi" -> SetupState.Waiting(session, LOCAL_RELAY, Long.MAX_VALUE, connected = true, retries = 0, "http://203.0.113.200:40123")
            "confirm" -> confirm("anna@example.com", "")
            "confirm-long" -> confirm("anna.katharina.beispiel@mail.example.com", "https://anki.home.example.com:27701/some/longer/path/")
            "confirm-http" -> confirm("anna", "http://192.168.1.20:27701/", encrypted = false)
            "signing-in" -> SetupState.SigningIn()
            "expired" -> SetupState.Problem(SetupProblem.Expired)
            "offline" -> SetupState.Problem(SetupProblem.Offline)
            "no-wifi" -> SetupState.Problem(SetupProblem.NoWifi)
            "unavailable" -> SetupState.Problem(SetupProblem.Unavailable)
            "failed" -> SetupState.Problem(SetupProblem.SignInFailed(SignInError.WRONG_CREDENTIALS))
            else -> null
        }
    }
}
