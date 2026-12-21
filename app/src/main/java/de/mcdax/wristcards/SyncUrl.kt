package de.mcdax.wristcards

import java.net.IDN

/** Result of [checkSyncUrl]. */
sealed interface SyncUrlCheck {
    /**
     * [url] is the normalised address: "" for AnkiWeb, otherwise `scheme://host[:port]/path/` in ASCII only.
     * Show this value and sign in with this value, so what the user sees is what is used.
     * [encrypted] is false for `http://`.
     */
    data class Ok(val url: String, val encrypted: Boolean) : SyncUrlCheck

    /** The address is refused. Only the reason is kept: the address itself must not end up in a log. */
    data class Refused(val reason: UrlRefusal) : SyncUrlCheck
}

enum class UrlRefusal { TOO_LONG, CHARACTERS, SCHEME, PLAIN_HTTP, USER_INFO, QUERY, FRAGMENT, HOST, PORT, PATH }

/**
 * Whether a sync server may be reached over plain `http://` (unencrypted). Self-hosted servers in a home network
 * often have no certificate, and the manual sign-in has always accepted them. This is the one place to change if
 * `http://` is to be refused later (issue #69, open decision on `http://` servers).
 */
fun plainHttpAllowed(): Boolean = true

/** Upper bound for an address, in UTF-8 bytes. */
private const val MAX_URL_BYTES = 2048

/**
 * The sign-in's policy for a sync server address. Lenient where it does not matter (no scheme → `https://`,
 * upper-case host, missing trailing slash) and strict where an address could hide what it really does:
 *
 * - only `https` and `http` (see [plainHttpAllowed]), a host is required;
 * - refused: user info (`user:pass@`), query, fragment, whitespace, control and format characters (e.g. bidi
 *   overrides, zero-width characters), a backslash, `.`/`..` path segments, more than 2048 bytes;
 * - the host is lower-cased and international names are converted to their ASCII form (`xn--…`), so a look-alike
 *   letter cannot pass for another host; numeric hosts must be plain dotted IPv4 (no `127.1` or `0x7f.0.0.1`,
 *   which the network layer would read as a different address); IPv6 literals are allowed;
 * - an explicit port and the path are kept; non-ASCII in the path is percent-encoded; a trailing slash is added.
 *
 * Applying it to an accepted [SyncUrlCheck.Ok.url] gives the same url again, and so does [normalizeEndpoint].
 */
fun checkSyncUrl(input: String): SyncUrlCheck {
    val s = input.trim()
    if (s.isEmpty()) return SyncUrlCheck.Ok("", encrypted = true)
    if (s.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES) return SyncUrlCheck.Refused(UrlRefusal.TOO_LONG)
    if (s.codePoints().anyMatch { forbiddenCodePoint(it) }) return SyncUrlCheck.Refused(UrlRefusal.CHARACTERS)

    val schemeMatch = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://").find(s)
    val scheme = schemeMatch?.groupValues?.get(1)?.lowercase() ?: "https"
    val rest = if (schemeMatch != null) s.substring(schemeMatch.range.last + 1) else s
    when (scheme) {
        "https" -> Unit
        "http" -> if (!plainHttpAllowed()) return SyncUrlCheck.Refused(UrlRefusal.PLAIN_HTTP)
        else -> return SyncUrlCheck.Refused(UrlRefusal.SCHEME)
    }
    if ('#' in rest) return SyncUrlCheck.Refused(UrlRefusal.FRAGMENT)
    if ('?' in rest) return SyncUrlCheck.Refused(UrlRefusal.QUERY)

    val slash = rest.indexOf('/')
    val authority = if (slash < 0) rest else rest.substring(0, slash)
    val path = if (slash < 0) "" else rest.substring(slash)
    if ('@' in authority) return SyncUrlCheck.Refused(UrlRefusal.USER_INFO)

    val hostPort = splitHostPort(authority) ?: return SyncUrlCheck.Refused(UrlRefusal.HOST)
    val host = normalHost(hostPort.first) ?: return SyncUrlCheck.Refused(UrlRefusal.HOST)
    val port = hostPort.second?.let { normalPort(it) ?: return SyncUrlCheck.Refused(UrlRefusal.PORT) }
    val normalPath = normalPath(path) ?: return SyncUrlCheck.Refused(UrlRefusal.PATH)

    val url = "$scheme://$host${port?.let { ":$it" } ?: ""}$normalPath"
    return SyncUrlCheck.Ok(url, encrypted = scheme == "https")
}

/**
 * Whitespace, control and format characters (bidi controls, zero-width characters, BOM), private-use, unassigned
 * and lone surrogate code points, and the backslash (some parsers read it as a slash).
 */
private fun forbiddenCodePoint(cp: Int): Boolean =
    cp == '\\'.code || Character.isWhitespace(cp) || Character.isSpaceChar(cp) ||
        when (Character.getType(cp).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.PRIVATE_USE, Character.UNASSIGNED, Character.SURROGATE -> true
            else -> false
        }

/** "host", "host:port", "[v6]" or "[v6]:port" → (host, port or null); null if malformed. */
private fun splitHostPort(authority: String): Pair<String, String?>? {
    if (authority.startsWith("[")) {
        val end = authority.indexOf(']')
        if (end < 0) return null
        val after = authority.substring(end + 1)
        val port = when {
            after.isEmpty() -> null
            after.startsWith(":") -> after.substring(1)
            else -> return null
        }
        return authority.substring(0, end + 1) to port
    }
    return when (authority.count { it == ':' }) {
        0 -> authority to null
        1 -> authority.substringBefore(':') to authority.substringAfter(':')
        else -> null
    }
}

private val LABEL = Regex("^[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?$")
private val IPV6 = Regex("^\\[[0-9a-f:.]{2,45}]$")
private val DOTTED_IPV4 = Regex("^(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$")

/** Lower-cased ASCII host, or null if it is not a host name, a dotted IPv4 address or an IPv6 literal. */
private fun normalHost(raw: String): String? {
    if (raw.isEmpty()) return null
    if (raw.startsWith("[")) {
        val v6 = raw.lowercase()
        // At least two colons; zone ids ("%eth0") are refused by the character set.
        return v6.takeIf { IPV6.matches(it) && it.count { c -> c == ':' } >= 2 }
    }
    val ascii = try {
        IDN.toASCII(raw).lowercase()
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (ascii.length > 253) return null
    // A trailing dot is a valid, fully qualified name; it is kept and shown.
    val labels = ascii.removeSuffix(".").split('.')
    if (labels.any { !LABEL.matches(it) }) return null
    // The network layer reads a host whose last label is a number as an IPv4 address, also in short or hex forms.
    val last = labels.last()
    if (last.all { it.isDigit() } || Regex("^0x[0-9a-f]*$").matches(last)) {
        return ascii.takeIf { DOTTED_IPV4.matches(it) }
    }
    return ascii
}

/** Port without leading zeros, or null if it is not 1–65535. */
private fun normalPort(raw: String): String? {
    if (raw.isEmpty() || raw.length > 5 || !raw.all { it in '0'..'9' }) return null
    return raw.toInt().takeIf { it in 1..65535 }?.toString()
}

private const val PATH_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~!$&'()*+,;=:@/%"

/**
 * Path with a trailing slash and non-ASCII percent-encoded; null if it has characters that would be changed by the
 * network layer (`"`, `<`, `>`, …), a broken percent escape or a `.`/`..` segment (also written as `%2e`), which
 * would make the used path differ from the shown one.
 */
private fun normalPath(raw: String): String? {
    val out = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        when {
            cp >= 0x80 -> for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) {
                out.append('%').append("%02X".format(b.toInt() and 0xff))
            }
            cp.toChar() in PATH_CHARS -> out.append(cp.toChar())
            else -> return null
        }
        i += Character.charCount(cp)
    }
    val path = out.toString()
    if (Regex("%(?![0-9A-Fa-f]{2})").containsMatchIn(path)) return null
    val segments = path.split('/')
    if (segments.any { it.replace("%2e", ".", ignoreCase = true) in setOf(".", "..") }) return null
    return when {
        path.isEmpty() -> "/"
        path.endsWith("/") -> path
        else -> "$path/"
    }
}
