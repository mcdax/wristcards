package de.mcdax.wristcards

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// The watch's side of relay/PROTOCOL.md ("Set up on phone"), version 1. Pure functions; there is deliberately no
// encrypting code here (the tests have their own).

/** Lengths of the canonical base64url texts: session id (16 bytes), key and token (32 bytes). */
internal const val SID_CHARS = 22
internal const val KEY_CHARS = 43

private const val SID_BYTES = 16
private const val SECRET_BYTES = 32
internal const val ENVELOPE_BYTES = 4096
private const val PAYLOAD_BYTES = 4067
private const val NONCE_BYTES = 12
private const val TAG_BITS = 128
private const val MAX_SERVER_BYTES = 2048
private const val MAX_USER_BYTES = 256
private const val MAX_PASSWORD_BYTES = 1024
private const val VERSION: Byte = 1

/** Longest text frame the relay may send. */
private const val MAX_TEXT_CHARS = 32

/** Session length at the relay in seconds: the largest value of `ready <n>`. */
internal const val SESSION_SECONDS = 600

/**
 * The secrets of one code: [token] (proves to the relay who may read) and [key] (decrypts, never leaves the watch
 * except in the QR code). Not a data class, and [toString] names only the class, so neither can end up in a log.
 */
internal class SetupSession(val token: ByteArray, val key: ByteArray) {
    /** Public name of the session at the relay, derived from the token. */
    val sid: String = sidForToken(token)
    override fun toString() = "SetupSession"
}

internal fun newSetupSession(random: SecureRandom): SetupSession =
    SetupSession(ByteArray(SECRET_BYTES).also(random::nextBytes), ByteArray(SECRET_BYTES).also(random::nextBytes))

/** What the phone sent. As [SetupSession], never printed. */
internal class SetupCredentials(val server: String, val user: String, val password: String) {
    override fun toString() = "SetupCredentials"
}

internal fun sidForToken(token: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("wristcards-setup-sid-v1".toByteArray(Charsets.US_ASCII))
    return base64Url(digest.digest(token).copyOf(SID_BYTES))
}

/** Canonical base64url without padding. */
internal fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

/** The bytes of a canonical base64url [text] of exactly [chars] characters, or null. */
internal fun base64UrlOrNull(text: String, chars: Int): ByteArray? {
    if (text.length != chars) return null
    val bytes = try {
        Base64.getUrlDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        return null
    }
    // The last character can carry unused bits: only the one spelling the encoder produces is accepted.
    return bytes.takeIf { base64Url(it) == text }
}

/** Content of the QR code. The key is in the fragment, which a browser never sends to a server. */
internal fun setupUrl(pageOrigin: String, rid: String, session: SetupSession): String =
    "$pageOrigin/#r=$rid&id=${session.sid}&key=${base64Url(session.key)}"

/** [CREATE] opens the session at the relay, [RESUME] only comes back to an existing one. */
internal enum class WatchMode { CREATE, RESUME }

internal fun watchSocketUrl(relayUrl: String, sid: String, mode: WatchMode): String =
    "$relayUrl/v1/sessions/$sid/watch?mode=${mode.name.lowercase()}"

/** Seconds of a `ready <n>` frame, or null for any other text. */
internal fun parseRelayText(text: String): Int? {
    if (text.length > MAX_TEXT_CHARS) return null
    val digits = Regex("^ready ([1-9][0-9]{0,2})$").matchEntire(text)?.groupValues?.get(1) ?: return null
    return digits.toInt().takeIf { it <= SESSION_SECONDS }
}

internal sealed interface EnvelopeResult {
    class Ok(val credentials: SetupCredentials) : EnvelopeResult
    /** Another protocol version: the app needs an update. */
    data object Unsupported : EnvelopeResult
    /** Wrong size, wrong key, tampered with or a broken payload; these cannot be told apart. */
    data object Invalid : EnvelopeResult
}

/** Decrypts the one message of [session]. */
internal fun openEnvelope(envelope: ByteArray, session: SetupSession): EnvelopeResult =
    openEnvelope(envelope, session.key, session.sid)

internal fun openEnvelope(envelope: ByteArray, key: ByteArray, sid: String): EnvelopeResult {
    if (envelope.size != ENVELOPE_BYTES) return EnvelopeResult.Invalid
    if (envelope[0] != VERSION) return EnvelopeResult.Unsupported
    val payload = try {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, envelope, 1, NONCE_BYTES))
            updateAAD("wristcards-setup/v1|$sid".toByteArray(Charsets.US_ASCII))
            doFinal(envelope, 1 + NONCE_BYTES, envelope.size - 1 - NONCE_BYTES)
        }
    } catch (_: GeneralSecurityException) {
        return EnvelopeResult.Invalid
    }
    return parsePayload(payload)
}

internal fun parsePayload(payload: ByteArray): EnvelopeResult {
    if (payload.size != PAYLOAD_BYTES) return EnvelopeResult.Invalid
    if (payload[0] != VERSION) return EnvelopeResult.Unsupported
    val buffer = ByteBuffer.wrap(payload, 1, payload.size - 1)
    val server = buffer.text(0..MAX_SERVER_BYTES) ?: return EnvelopeResult.Invalid
    val user = buffer.text(1..MAX_USER_BYTES) ?: return EnvelopeResult.Invalid
    val password = buffer.text(1..MAX_PASSWORD_BYTES) ?: return EnvelopeResult.Invalid
    while (buffer.hasRemaining()) if (buffer.get() != 0.toByte()) return EnvelopeResult.Invalid
    if (hasControlCharacters(server) || hasControlCharacters(user)) return EnvelopeResult.Invalid
    return EnvelopeResult.Ok(SetupCredentials(server, user, password))
}

/** Next length-prefixed UTF-8 text; null if the length is outside [allowed] or the bytes are not valid UTF-8. */
private fun ByteBuffer.text(allowed: IntRange): String? {
    if (remaining() < 2) return null
    val length = short.toInt() and 0xffff
    if (length !in allowed || length > remaining()) return null
    val bytes = slice().apply { limit(length) }
    position(position() + length)
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(bytes).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun hasControlCharacters(text: String): Boolean = text.codePoints().anyMatch {
    val type = Character.getType(it).toByte()
    type == Character.CONTROL || type == Character.FORMAT
}
