package de.mcdax.wristcards

import androidx.annotation.StringRes
import net.ankiweb.rsdroid.exceptions.BackendInvalidInputException
import net.ankiweb.rsdroid.exceptions.BackendNetworkException
import net.ankiweb.rsdroid.exceptions.BackendSyncException

/**
 * Why a sign-in failed, as far as the user needs to know. The sign-in never shows or logs the exception's message:
 * messages of the network layer can contain the server address, and server answers can contain anything.
 * [keepsPassword]: the form keeps the typed password, because nothing was sent and only the address needs fixing.
 */
enum class SignInError(@param:StringRes val text: Int, val keepsPassword: Boolean = false) {
    /**
     * Refused before anything was sent: by [checkSyncUrl], or by the core's own address check (an address that
     * passes [checkSyncUrl] but that the core cannot parse).
     */
    BAD_ADDRESS(R.string.sign_in_error_address, keepsPassword = true),
    WRONG_CREDENTIALS(R.string.sign_in_error_credentials),
    /** No Wi-Fi and no phone connection (or only cellular while that is switched off). */
    NO_NETWORK(R.string.no_wifi),
    /**
     * No usable answer: unknown host, refused connection, timeout, a certificate that is not trusted, but also an
     * HTTP status the core does not know (e.g. 404 for a wrong path), which it reports as a network error. A
     * certificate problem cannot be told apart: the core's message has only the network layer's top-level text
     * ("error sending request for url"), without its cause, so the sentence names the certificate among the things
     * to check.
     */
    NO_CONNECTION(R.string.sign_in_error_connection),
    /**
     * The server answered with an error the core knows: 400, 409, 500, 502–504, a message from the server, and 501,
     * which the core reads as "client too old".
     */
    SERVER(R.string.sign_in_error_server),
    OTHER(R.string.sign_in_error_other),
}

/** Thrown when there is no network the sync may use; its message is the translated text of [R.string.no_wifi]. */
class NoNetworkException(message: String) : IllegalStateException(message)

/**
 * Class of a failed sign-in, from the exception's type alone; the message is never read. The backend
 * (anki-backend-android) turns the core's error kinds into exception types: SYNC_AUTH_ERROR (HTTP 403) →
 * BackendSyncAuthFailedException, SYNC_SERVER_MESSAGE → BackendSyncServerMessageException, SYNC_OTHER_ERROR →
 * BackendSyncException, NETWORK_ERROR → BackendNetworkException, INVALID_INPUT → BackendInvalidInputException.
 * At sign-in the core reports INVALID_INPUT only when it cannot parse the address, before any request.
 */
fun classifySignInError(e: Throwable): SignInError = when (e) {
    is NoNetworkException -> SignInError.NO_NETWORK
    is BackendSyncException.BackendSyncAuthFailedException -> SignInError.WRONG_CREDENTIALS
    is BackendSyncException -> SignInError.SERVER
    is BackendNetworkException -> SignInError.NO_CONNECTION
    is BackendInvalidInputException -> SignInError.BAD_ADDRESS
    else -> SignInError.OTHER
}

/**
 * The one log line of a failed sign-in: the class and the exception's class name. No message, no cause, no stack
 * trace, so neither the address nor the user name nor anything the server sent ends up in the log.
 */
fun signInLogLine(error: SignInError, cause: String): String = "sign-in failed: $error ($cause)"
