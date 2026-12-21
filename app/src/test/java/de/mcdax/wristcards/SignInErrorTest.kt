package de.mcdax.wristcards

import anki.backend.BackendError
import net.ankiweb.rsdroid.BackendException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SignInErrorTest {
    // Marker strings stand for what a real message can carry: the address, the user name, a server answer.
    private val marker = "https://mk-host.example/mk-path/ mk-user mk-answer"

    /** The exception the backend throws for an error of this kind, built by the backend's own mapping. */
    private fun backend(kind: BackendError.Kind, message: String = marker): BackendException =
        BackendException.fromError(BackendError.newBuilder().setKind(kind).setMessage(message).build())

    @Test fun `backend error kinds map to sign-in classes`() {
        val table = listOf(
            BackendError.Kind.SYNC_AUTH_ERROR to SignInError.WRONG_CREDENTIALS,
            BackendError.Kind.SYNC_SERVER_MESSAGE to SignInError.SERVER,
            BackendError.Kind.SYNC_OTHER_ERROR to SignInError.SERVER,
            BackendError.Kind.NETWORK_ERROR to SignInError.NO_CONNECTION,
            BackendError.Kind.INTERRUPTED to SignInError.OTHER,
            BackendError.Kind.INVALID_INPUT to SignInError.OTHER,
            BackendError.Kind.IO_ERROR to SignInError.OTHER,
        )
        for ((kind, want) in table) assertEquals(kind.name, want, classifySignInError(backend(kind)))
    }

    @Test fun `certificate problems are told apart from other network errors`() {
        val tls = "A network error occurred.\n\nError details: error sending request: invalid peer certificate: UnknownIssuer"
        assertEquals(SignInError.CERTIFICATE, classifySignInError(backend(BackendError.Kind.NETWORK_ERROR, tls)))
        assertEquals(SignInError.NO_CONNECTION, classifySignInError(backend(BackendError.Kind.NETWORK_ERROR, "Connection refused")))
        assertEquals(SignInError.NO_CONNECTION, classifySignInError(backend(BackendError.Kind.NETWORK_ERROR, "")))
    }

    @Test fun `no network and unknown exceptions`() {
        assertEquals(SignInError.NO_NETWORK, classifySignInError(NoNetworkException("No Wi-Fi")))
        assertEquals(SignInError.OTHER, classifySignInError(IllegalStateException(marker)))
        assertEquals(SignInError.OTHER, classifySignInError(RuntimeException(marker, RuntimeException(marker))))
    }

    @Test fun `log line has the class and the exception type but nothing from the message`() {
        val e = backend(BackendError.Kind.SYNC_AUTH_ERROR)
        val line = signInLogLine(classifySignInError(e), e.javaClass.name)
        assertEquals("sign-in failed: WRONG_CREDENTIALS (${e.javaClass.name})", line)
        for (part in marker.split(" ")) assertFalse(line, part in line)
    }

    @Test fun `every class has its own sentence, no network keeps the existing one`() {
        assertEquals(SignInError.entries.size, SignInError.entries.map { it.text }.toSet().size)
        assertEquals(R.string.no_wifi, SignInError.NO_NETWORK.text)
    }
}
