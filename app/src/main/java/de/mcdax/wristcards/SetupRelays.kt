package de.mcdax.wristcards

import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

// Which relay "Set up on phone" uses (relay/PROTOCOL.md): the built-in table and, only when that fails, a signed
// list from the mirrors. Pure functions; RelayClient.kt fetches and stores the list.

/** A relay: [rid] goes into the QR code, and the setup page looks up the same [url] in its own table. */
internal data class Relay(val rid: String, val url: String)

/** The relays built into the app (first = preferred) and the origin of the setup page. */
internal class SetupConfig(val relays: List<Relay>, val pageOrigin: String)

/** The config from gradle.properties, or null if "Set up on phone" is not configured: the app then hides it. */
internal fun setupConfig(pageOrigin: String, relayA: String, relayB: String): SetupConfig? {
    val relays = listOf(Relay("a", relayA), Relay("b", relayB)).filter { validRelayUrl(it.url) }
    return if (relays.isEmpty() || !validPageOrigin(pageOrigin)) null else SetupConfig(relays, pageOrigin)
}

/** `https`, host and optional port, nothing else. [plainHosts]: hosts also allowed over `http` (debug builds only). */
internal fun validRelayUrl(url: String, plainHosts: Set<String> = emptySet()): Boolean {
    val (scheme, host, port) = Regex("^(https?)://([a-z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?$").matchEntire(url)?.destructured ?: return false
    val label = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
    return (scheme == "https" || host in plainHosts) &&
        host.split('.').all(label::matches) &&
        (port.isEmpty() || port.toInt() <= 65535)
}

/** Same form as a relay. The page sees the password, so its origin is always the built-in one. */
internal fun validPageOrigin(origin: String, plainHosts: Set<String> = emptySet()): Boolean = validRelayUrl(origin, plainHosts)

private val RELAY_ID = Regex("^[a-z0-9]{1,4}$")

// ---- Signed relay list ----

/**
 * Where the signed list with the fallback relays is published (relay/MANIFEST.md): the maintainer's server, and the
 * same file on GitHub Pages for when that server is down. It is public and signed, so any host will do. All are asked
 * at once, and the newest valid answer counts. The main relay needs no list, its address is built in.
 */
internal val RELAY_LIST_MIRRORS = listOf(
    "https://relays.wristcards.mcdax.de/relays-v1.txt",
    "https://mcdax.github.io/wristcards/relays-v1.txt",
)

/**
 * Public keys (ECDSA P-256, X.509 DER in base64) that may sign the relay list, by key id. Two slots:
 * - "k1": the active key;
 * - "k2": the reserve key, kept in another place, so that losing or exposing k1 needs no app update.
 *
 * Empty until the maintainer has created the keys: no list is then accepted or even fetched, and the built-in
 * relays are used. Only public keys belong here.
 */
internal val RELAY_LIST_KEYS: Map<String, String> = emptyMap()

/** How long a fetched list is used without fetching it again. */
internal const val RELAY_LIST_CACHE_MS = 3L * 24 * 60 * 60 * 1000

private const val MAX_LIST_BYTES = 4096
private const val MAX_LIST_RELAYS = 8

/** An accepted relay list. */
internal data class RelayList(val serial: Long, val expiresSeconds: Long, val relays: List<Relay>)

/**
 * The relay list in [bytes], or null unless all of this holds: format version 1 without anything unknown, signed by
 * one of the pinned [keys], a serial not below [highestSerial] (the highest one this watch ever accepted, against
 * replaying an old list), not expired at [nowSeconds], and at least one relay left. Entries that give the id of a
 * [builtIn] relay another address are dropped: the setup page knows the built-in address.
 *
 * ```
 * wristcards-relays 1
 * serial 3
 * expires 1798675200
 * relay a https://…
 * sig k1 <base64 of the DER signature over every byte before the first sig line>
 * ```
 */
internal fun acceptRelayList(
    bytes: ByteArray,
    keys: Map<String, String>,
    highestSerial: Long,
    nowSeconds: Long,
    builtIn: List<Relay>,
): RelayList? {
    if (keys.isEmpty() || bytes.size > MAX_LIST_BYTES) return null
    val text = try {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        return null
    }
    if (!text.endsWith("\n")) return null
    val lines = text.dropLast(1).split('\n')
    val signatures = lines.takeLastWhile { it.startsWith("sig ") }
    val body = lines.dropLast(signatures.size)
    if (signatures.isEmpty() || body.size !in 4..3 + MAX_LIST_RELAYS || body[0] != "wristcards-relays 1") return null
    val serial = Regex("^serial ([1-9][0-9]{0,17})$").matchEntire(body[1])?.groupValues?.get(1)?.toLong() ?: return null
    val expires = Regex("^expires ([1-9][0-9]{0,17})$").matchEntire(body[2])?.groupValues?.get(1)?.toLong() ?: return null
    val relays = body.drop(3).map { line ->
        val parts = line.split(' ')
        if (parts.size != 3 || parts[0] != "relay" || !RELAY_ID.matches(parts[1]) || !validRelayUrl(parts[2])) return null
        Relay(parts[1], parts[2])
    }
    if (relays.distinctBy { it.rid }.size != relays.size) return null

    val signed = body.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8)
    if (signatures.none { verified(signed, it, keys) }) return null
    if (serial < highestSerial || expires <= nowSeconds) return null
    val usable = relays.filter { relay -> builtIn.none { it.rid == relay.rid && it.url != relay.url } }
    return if (usable.isEmpty()) null else RelayList(serial, expires, usable)
}

private fun verified(signed: ByteArray, line: String, keys: Map<String, String>): Boolean {
    val parts = line.split(' ')
    if (parts.size != 3) return false
    val key = keys[parts[1]] ?: return false
    return try {
        val public = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key)))
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(public)
            update(signed)
            verify(Base64.getDecoder().decode(parts[2]))
        }
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** Whether a list fetched at [fetchedMs] may still be used at [nowMs] (wall clock; one from the "future" may not). */
internal fun relayListFresh(fetchedMs: Long, nowMs: Long): Boolean = nowMs - fetchedMs in 0 until RELAY_LIST_CACHE_MS
