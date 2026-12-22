package de.mcdax.wristcards

import java.net.IDN

/** Result of [checkSyncUrl]. */
sealed interface SyncUrlCheck {
    /**
     * [url] is the normalised address: "" for AnkiWeb, otherwise `scheme://[user info@]host[:port]/path/` in ASCII
     * only (user info only in [SyncUrlMode.MANUAL]). Show this value and sign in with this value, so what the user
     * sees is what is used. [encrypted] is false for `http://`.
     */
    data class Ok(val url: String, val encrypted: Boolean) : SyncUrlCheck

    /** The address is refused. Only the reason is kept: the address itself must not end up in a log. */
    data class Refused(val reason: UrlRefusal) : SyncUrlCheck
}

enum class UrlRefusal { TOO_LONG, CHARACTERS, SCHEME, PLAIN_HTTP, USER_INFO, QUERY, FRAGMENT, HOST, PORT, PATH }

/**
 * Where an address comes from. The policy is the same for both except for user info (`user:pass@host`).
 */
enum class SyncUrlMode {
    /**
     * Typed into the sign-in form on the watch. User info is allowed: the network layer sends it as HTTP Basic
     * auth, which a server behind a proxy with Basic auth needs, and the user typed it themselves.
     */
    MANUAL,

    /**
     * Arrived from another device (set up on the phone). User info is refused: `https://ankiweb.net@other.example/`
     * puts a trusted name in front of another host.
     */
    PHONE,
}

/**
 * Whether a sync server may be reached over plain `http://` (unencrypted). Self-hosted servers in a home network
 * often have no certificate, and the manual sign-in has always accepted them. This is the one place to change if
 * `http://` is to be refused later (issue #69, open decision on `http://` servers).
 */
fun plainHttpAllowed(): Boolean = true

/** Upper bound for an address, in UTF-8 bytes, both as entered and normalised (which can be longer). */
private const val MAX_URL_BYTES = 2048

/**
 * The sign-in's policy for a sync server address. Lenient where it does not matter (no scheme → `https://`,
 * upper-case host, missing trailing slash) and strict where an address could hide what it really does:
 *
 * - only `https` and `http` (see [plainHttpAllowed]), a host is required;
 * - refused: query, fragment, whitespace, control and format characters (e.g. bidi overrides, zero-width
 *   characters), a backslash, `.`/`..` path segments, more than 2048 bytes; user info (`user:pass@`) only from
 *   the phone ([SyncUrlMode]);
 * - the host is lower-cased and international names are converted to their ASCII form (`xn--…`), so a look-alike
 *   letter cannot pass for another host; numeric hosts must be plain dotted IPv4 (no `127.1` or `0x7f.0.0.1`,
 *   which the network layer would read as a different address); IPv6 literals must be valid IPv6 addresses;
 * - an explicit port and the path are kept; non-ASCII in the path and the user info is percent-encoded; a
 *   trailing slash is added.
 *
 * The ASCII form comes from [java.net.IDN], which implements IDNA2003 (on Android too, where ICU backs it). It
 * differs from IDNA2008 in today's browsers for a few letters: `ß` becomes `ss` (`faß.de` → `fass.de`, a browser
 * goes to `xn--fa-hia.de`). The ASCII name shown is the one used, so the difference is visible, and such a server
 * can be typed in its `xn--` form.
 *
 * Applying it to an accepted [SyncUrlCheck.Ok.url] with the same [mode] gives the same url again.
 */
fun checkSyncUrl(input: String, mode: SyncUrlMode): SyncUrlCheck {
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
    // The last "@" ends the user info, as in the network layer; a "@" inside it must be written as %40.
    val at = authority.lastIndexOf('@')
    val userInfo = if (at < 0) null else when (mode) {
        SyncUrlMode.PHONE -> return SyncUrlCheck.Refused(UrlRefusal.USER_INFO)
        SyncUrlMode.MANUAL -> normalUserInfo(authority.substring(0, at)) ?: return SyncUrlCheck.Refused(UrlRefusal.USER_INFO)
    }

    val hostPort = splitHostPort(authority.substring(at + 1)) ?: return SyncUrlCheck.Refused(UrlRefusal.HOST)
    val host = normalHost(hostPort.first) ?: return SyncUrlCheck.Refused(UrlRefusal.HOST)
    val port = hostPort.second?.let { normalPort(it) ?: return SyncUrlCheck.Refused(UrlRefusal.PORT) }
    val normalPath = normalPath(path) ?: return SyncUrlCheck.Refused(UrlRefusal.PATH)

    val url = "$scheme://${userInfo?.let { "$it@" } ?: ""}$host${port?.let { ":$it" } ?: ""}$normalPath"
    if (url.toByteArray(Charsets.UTF_8).size > MAX_URL_BYTES) return SyncUrlCheck.Refused(UrlRefusal.TOO_LONG)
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
private val DOTTED_IPV4 = Regex("^(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$")
private val HEX_GROUP = Regex("^[0-9a-f]{1,4}$")

/** Lower-cased ASCII host, or null if it is not a host name, a dotted IPv4 address or an IPv6 literal. */
private fun normalHost(raw: String): String? {
    if (raw.isEmpty()) return null
    if (raw.startsWith("[")) {
        // Zone ids ("%25eth0") are not valid here.
        val v6 = raw.lowercase()
        return v6.takeIf { it.endsWith("]") && validIpv6(it.substring(1, it.length - 1)) }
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

/**
 * Whether [s] (lower case, without brackets) is an IPv6 address in RFC 4291 text form: eight groups of one to four
 * hex digits, at most one "::" standing for one or more zero groups, and optionally a dotted IPv4 address as the
 * last two groups. Refuses e.g. `::::`, `12345::` and `1:2:3:4:5:6:7:8:9`, which the network layer would refuse
 * only after the sign-in was started.
 */
private fun validIpv6(s: String): Boolean {
    val halves = s.split("::")
    if (halves.size > 2) return false
    val head = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
    val tail = if (halves.size < 2 || halves[1].isEmpty()) emptyList() else halves[1].split(':')
    val groups = head + tail
    // The IPv4 part must end the address: not in front of a "::" that ends it.
    val lastEndsAddress = halves.size == 1 || tail.isNotEmpty()
    var count = 0
    for ((i, group) in groups.withIndex()) {
        count += when {
            HEX_GROUP.matches(group) -> 1
            i == groups.lastIndex && lastEndsAddress && DOTTED_IPV4.matches(group) -> 2
            else -> return false
        }
    }
    return if (halves.size == 2) count <= 7 else count == 8
}

/** Port without leading zeros, or null if it is not 1–65535. */
private fun normalPort(raw: String): String? {
    if (raw.isEmpty() || raw.length > 5 || !raw.all { it in '0'..'9' }) return null
    return raw.toInt().takeIf { it in 1..65535 }?.toString()
}

private const val UNRESERVED_AND_SUB_DELIMS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~!$&'()*+,;="
private const val PATH_CHARS = "$UNRESERVED_AND_SUB_DELIMS:@/%"
private const val USER_INFO_CHARS = "$UNRESERVED_AND_SUB_DELIMS:%"

/**
 * Path with a trailing slash and non-ASCII percent-encoded; null if it has characters that would be changed by the
 * network layer (`"`, `<`, `>`, …), a broken percent escape or a `.`/`..` segment (also written as `%2e`), which
 * would make the used path differ from the shown one.
 */
private fun normalPath(raw: String): String? {
    val path = percentEncoded(raw, PATH_CHARS) ?: return null
    val segments = path.split('/')
    if (segments.any { it.replace("%2e", ".", ignoreCase = true) in setOf(".", "..") }) return null
    return when {
        path.isEmpty() -> "/"
        path.endsWith("/") -> path
        else -> "$path/"
    }
}

/**
 * User info (`user` or `user:password`) as it is, non-ASCII percent-encoded; null if empty, with a character
 * outside RFC 3986's user info (a second `@`, `/`, `"`, …) or a broken percent escape.
 */
private fun normalUserInfo(raw: String): String? = if (raw.isEmpty()) null else percentEncoded(raw, USER_INFO_CHARS)

/** [raw] with non-ASCII percent-encoded as UTF-8; null if it has an ASCII character outside [allowed] or a broken escape. */
private fun percentEncoded(raw: String, allowed: String): String? {
    val out = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        when {
            cp >= 0x80 -> for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) {
                out.append('%').append("%02X".format(b.toInt() and 0xff))
            }
            cp.toChar() in allowed -> out.append(cp.toChar())
            else -> return null
        }
        i += Character.charCount(cp)
    }
    val encoded = out.toString()
    return encoded.takeUnless { Regex("%(?![0-9A-Fa-f]{2})").containsMatchIn(it) }
}

/**
 * Whether the app may keep using [returned], an endpoint the server named during a sync, instead of [requested],
 * the endpoint it sent the sync to (both as stored: "" for AnkiWeb, otherwise a [checkSyncUrl] address).
 *
 * Allowed:
 * - the same server: same scheme, host and port (an explicit default port counts as no port); the path may differ;
 * - an upgrade from `http` to `https` on the same host and the same port (both without a port also counts);
 * - AnkiWeb moving the sync to its own hosts: [requested] is AnkiWeb (empty, or an `https` host `ankiweb.net` /
 *   `*.ankiweb.net` on the default port) and [returned] is such a host too. This is the normal case: on the first
 *   sync AnkiWeb names the numbered sync host responsible for the account, and may name another one later.
 *
 * Everything else is refused, also any [returned] that [checkSyncUrl] would not accept from the phone (user info,
 * query, fragment, odd characters, numeric hosts other than dotted IPv4). Hosts are compared in their ASCII form, so
 * an international look-alike name (`ankiwеb.net` with a Cyrillic `е`) is a different host, and so is a trailing dot
 * (`ankiweb.net.`) or a suffix (`ankiweb.net.example.com`). IP literals are compared as text: `[::1]` and
 * `[0:0:0:0:0:0:0:1]` count as different, which only ever refuses.
 */
fun endpointSwitchAllowed(requested: String, returned: String): Boolean {
    val from = originOf(requested, SyncUrlMode.MANUAL) ?: return false
    val to = originOf(returned, SyncUrlMode.PHONE) ?: return false
    if (from == to) return true
    if (from.scheme == "http" && to.scheme == "https" && from.host == to.host) {
        if (from.port == to.port || (from.port == 80 && to.port == 443)) return true
    }
    return from.isAnkiWeb && to.isAnkiWeb
}

/** The core's endpoint when none is set (`HttpSyncClient::new` in rslib). */
private const val ANKIWEB_DEFAULT_ENDPOINT = "https://sync.ankiweb.net/"

private data class Origin(val scheme: String, val host: String, val port: Int) {
    val isAnkiWeb: Boolean
        get() = scheme == "https" && port == 443 && (host == "ankiweb.net" || host.endsWith(".ankiweb.net"))
}

/** Scheme, host and effective port of [endpoint] after [checkSyncUrl]; "" is AnkiWeb; null if refused. */
private fun originOf(endpoint: String, mode: SyncUrlMode): Origin? {
    val url = when (val check = checkSyncUrl(endpoint, mode)) {
        is SyncUrlCheck.Ok -> check.url.ifEmpty { ANKIWEB_DEFAULT_ENDPOINT }
        is SyncUrlCheck.Refused -> return null
    }
    val scheme = url.substringBefore("://")
    val authority = url.substringAfter("://").substringBefore('/').substringAfterLast('@')
    val (host, port) = if (authority.startsWith("[")) {
        authority.substringBefore(']') + "]" to authority.substringAfter(']').removePrefix(":")
    } else {
        authority.substringBefore(':') to authority.substringAfter(':', "")
    }
    val defaultPort = if (scheme == "https") 443 else 80
    return Origin(scheme, host, port.toIntOrNull() ?: defaultPort)
}
