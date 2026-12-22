package de.mcdax.wristcards

import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

// Which relay and which setup page "Set up on phone" uses (relay/PROTOCOL.md): the built-in ones and, only when the
// preferred ones fail, a signed list from the mirrors. Pure functions; RelayClient.kt fetches, PhoneSetup.kt stores.

/** A relay: [rid] goes into the QR code, and the setup page looks up the same [url] in its own table. */
internal data class Relay(val rid: String, val url: String)

/** The relays and the origins of the setup page that are built into the app, each with the preferred one first. */
internal class SetupConfig(val relays: List<Relay>, val pages: List<String>)

/** The config from gradle.properties, or null if "Set up on phone" is not configured: the app then hides it. */
internal fun setupConfig(page: String, fallbackPage: String, relayA: String, relayB: String): SetupConfig? {
    val relays = listOf(Relay("a", relayA), Relay("b", relayB)).filter { validRelayUrl(it.url) }
    val pages = listOf(page, fallbackPage).filter { validPageOrigin(it) }
    return if (relays.isEmpty() || page !in pages) null else SetupConfig(relays, pages)
}

/** `https`, host and optional port, nothing else. [plainHosts]: hosts also allowed over `http` (debug builds only). */
internal fun validRelayUrl(url: String, plainHosts: Set<String> = emptySet()): Boolean {
    val (scheme, host, port) = Regex("^(https?)://([a-z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?$").matchEntire(url)?.destructured ?: return false
    val label = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
    return (scheme == "https" || host in plainHosts) &&
        host.split('.').all(label::matches) &&
        (port.isEmpty() || port.toInt() <= 65535)
}

/** Same form as a relay. */
internal fun validPageOrigin(origin: String, plainHosts: Set<String> = emptySet()): Boolean = validRelayUrl(origin, plainHosts)

/**
 * Whether the signed list may name [origin] as a setup page. The page sees the password, so a list alone, even with a
 * stolen key, must not lead anywhere else: only to a sibling of the [builtIn] page, i.e. a name right below the same
 * domain (setup.wristcards.example → *.wristcards.example), which only the owner of that domain can serve.
 */
internal fun allowedListedPage(origin: String, builtIn: String): Boolean {
    val parent = builtIn.removePrefix("https://").substringAfter('.', "")
    return validPageOrigin(origin) && '.' in parent && origin.removePrefix("https://").substringAfter('.', "") == parent
}

/** What the setup page answers at [PAGE_CHECK_PATH]: the commit it was made from. */
internal const val PAGE_CHECK_PATH = "/version.txt"
internal fun isSetupPageAnswer(bytes: ByteArray?): Boolean =
    bytes != null && Regex("^[0-9a-f]{40}\n?$").matches(bytes.toString(Charsets.ISO_8859_1))

/**
 * The page for the QR code. The preferred built-in one if it answers; else the first that does of those in the signed
 * list ([listed], only called then) and the other built-in ones. If none answers, the preferred one: the relay decides
 * whether there is a connection at all, and the phone may reach what the watch cannot.
 * [answering] returns those of the given pages that answered.
 */
internal fun choosePage(builtIn: List<String>, listed: () -> List<String>, answering: (List<String>) -> Set<String>): String {
    val preferred = builtIn.first()
    if (preferred in answering(listOf(preferred))) return preferred
    val others = (listed() + builtIn).distinct() - preferred
    if (others.isEmpty()) return preferred
    val up = answering(others)
    return others.firstOrNull { it in up } ?: preferred
}

private val RELAY_ID = Regex("^[a-z0-9]{1,4}$")

// ---- Signed list of relays and pages ----

/**
 * Where the signed list with the fallback relays and pages is published (relay/MANIFEST.md): the maintainer's server,
 * and the same file on GitHub Pages for when that server is down. It is public and signed, so any host will do. All
 * are asked at once, and the newest valid answer counts. The main relay and page need no list, they are built in.
 */
internal val ENDPOINT_LIST_MIRRORS = listOf(
    "https://endpoints.wristcards.mcdax.de/endpoints-v1.txt",
    "https://mcdax.github.io/wristcards/endpoints-v1.txt",
)

/**
 * Public keys (ECDSA P-256, X.509 DER in base64) that may sign the list, by key id. Two slots:
 * - "k1": the active key;
 * - "k2": the reserve key, kept in another place, so that losing or exposing k1 needs no app update.
 *
 * Empty until the maintainer has created the keys: no list is then accepted or even fetched, and the built-in
 * relays and pages are used. Only public keys belong here.
 */
internal val ENDPOINT_LIST_KEYS: Map<String, String> = emptyMap()

/** How long a fetched list is used without fetching it again. */
internal const val ENDPOINT_LIST_CACHE_MS = 3L * 24 * 60 * 60 * 1000

private const val MAX_LIST_BYTES = 4096
private const val MAX_LIST_RELAYS = 8
private const val MAX_LIST_PAGES = 4

/** An accepted list. */
internal data class EndpointList(val serial: Long, val expiresSeconds: Long, val relays: List<Relay>, val pages: List<String>)

/**
 * The list in [bytes], or null unless all of this holds: format version 1 without anything unknown, signed by
 * one of the pinned [keys], a serial not below [highestSerial] (the highest one this watch ever accepted, against
 * replaying an old list), not expired at [nowSeconds], and at least one relay left. Entries that give the id of a
 * [builtIn] relay another address are dropped: the setup page knows the built-in address. So are pages that
 * [allowedListedPage] refuses. Relays come first, then the pages, if any.
 *
 * ```
 * wristcards-endpoints 1
 * serial 3
 * expires 1798675200
 * relay a https://…
 * page https://…
 * sig k1 <base64 of the DER signature over every byte before the first sig line>
 * ```
 */
internal fun acceptEndpointList(
    bytes: ByteArray,
    keys: Map<String, String>,
    highestSerial: Long,
    nowSeconds: Long,
    builtIn: SetupConfig,
): EndpointList? {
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
    if (signatures.isEmpty() || body.size < 4 || body[0] != "wristcards-endpoints 1") return null
    val serial = Regex("^serial ([1-9][0-9]{0,17})$").matchEntire(body[1])?.groupValues?.get(1)?.toLong() ?: return null
    val expires = Regex("^expires ([1-9][0-9]{0,17})$").matchEntire(body[2])?.groupValues?.get(1)?.toLong() ?: return null
    val (relayLines, pageLines) = body.drop(3).let { entries -> entries.takeWhile { it.startsWith("relay ") }.let { it to entries.drop(it.size) } }
    if (relayLines.size !in 1..MAX_LIST_RELAYS || pageLines.size > MAX_LIST_PAGES) return null
    val relays = relayLines.map { line ->
        val parts = line.split(' ')
        if (parts.size != 3 || !RELAY_ID.matches(parts[1]) || !validRelayUrl(parts[2])) return null
        Relay(parts[1], parts[2])
    }
    val pages = pageLines.map { line ->
        if (!line.startsWith("page ")) return null
        line.removePrefix("page ").also { if (!validPageOrigin(it)) return null }
    }
    if (relays.distinctBy { it.rid }.size != relays.size || pages.distinct().size != pages.size) return null

    val signed = body.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8)
    if (signatures.none { verified(signed, it, keys) }) return null
    if (serial < highestSerial || expires <= nowSeconds) return null
    val usable = relays.filter { relay -> builtIn.relays.none { it.rid == relay.rid && it.url != relay.url } }
    if (usable.isEmpty()) return null
    return EndpointList(serial, expires, usable, pages.filter { allowedListedPage(it, builtIn.pages.first()) })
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
internal fun endpointListFresh(fetchedMs: Long, nowMs: Long): Boolean = nowMs - fetchedMs in 0 until ENDPOINT_LIST_CACHE_MS
