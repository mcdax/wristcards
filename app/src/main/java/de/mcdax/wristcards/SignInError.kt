package de.mcdax.wristcards

import androidx.annotation.StringRes
import net.ankiweb.rsdroid.exceptions.BackendNetworkException
import net.ankiweb.rsdroid.exceptions.BackendSyncException

/**
 * Why a sign-in failed, as far as the user needs to know. The sign-in never shows or logs the exception's message:
 * messages of the network layer can contain the server address, and server answers can contain anything.
 */
enum class SignInError(@param:StringRes val text: Int) {
    /** Refused by [checkSyncUrl] before anything was sent. */
    BAD_ADDRESS(R.string.sign_in_error_address),
    WRONG_CREDENTIALS(R.string.sign_in_error_credentials),
    /** No Wi-Fi and no phone connection (or only cellular while that is switched off). */
    NO_NETWORK(R.string.no_wifi),
    /**
     * No usable answer: unknown host, refused connection, timeout, but also an HTTP status the core does not know
     * (e.g. 404 for a wrong path), which it reports as a network error.
     */
    NO_CONNECTION(R.string.sign_in_error_connection),
    CERTIFICATE(R.string.sign_in_error_certificate),
    /** The server answered with an error the core knows: 400, 409, 501, 5xx or a message from the server. */
    SERVER(R.string.sign_in_error_server),
    OTHER(R.string.sign_in_error_other),
}

/** Thrown when there is no network the sync may use; its message is the translated text of [R.string.no_wifi]. */
class NoNetworkException(message: String) : IllegalStateException(message)

/**
 * Class of a failed sign-in, from the exception's type. The backend (anki-backend-android) turns the core's error
 * kinds into exception types: SYNC_AUTH_ERROR (HTTP 403) → BackendSyncAuthFailedException, SYNC_SERVER_MESSAGE →
 * BackendSyncServerMessageException, SYNC_OTHER_ERROR → BackendSyncException, NETWORK_ERROR →
 * BackendNetworkException. It does not expose the network error's own kind, so a certificate problem is recognised
 * by the word "certificate" in the message (the core appends the TLS layer's text); the message is read here and
 * never passed on.
 */
fun classifySignInError(e: Throwable): SignInError = when (e) {
    is NoNetworkException -> SignInError.NO_NETWORK
    is BackendSyncException.BackendSyncAuthFailedException -> SignInError.WRONG_CREDENTIALS
    is BackendSyncException -> SignInError.SERVER
    is BackendNetworkException ->
        if (e.message?.contains("certificate", ignoreCase = true) == true) SignInError.CERTIFICATE else SignInError.NO_CONNECTION
    else -> SignInError.OTHER
}

/**
 * The one log line of a failed sign-in: the class and the exception's class name. No message, no cause, no stack
 * trace, so neither the address nor the user name nor anything the server sent ends up in the log.
 */
fun signInLogLine(error: SignInError, cause: String): String = "sign-in failed: $error ($cause)"
