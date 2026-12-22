package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncUrlTest {
    /** Accepted in [mode]; without a mode, accepted the same way in both. */
    private fun ok(input: String, mode: SyncUrlMode? = null): SyncUrlCheck.Ok {
        val results = (mode?.let { listOf(it) } ?: SyncUrlMode.entries).map { checkSyncUrl(input, it) }
        for (r in results) assertTrue("$input → $r", r is SyncUrlCheck.Ok)
        assertEquals(input, 1, results.toSet().size)
        return results.first() as SyncUrlCheck.Ok
    }

    /** Refused for [reason] in [mode]; without a mode, in both. */
    private fun refused(input: String, reason: UrlRefusal, mode: SyncUrlMode? = null) {
        for (m in mode?.let { listOf(it) } ?: SyncUrlMode.entries) {
            assertEquals("$m refusal of ${input.map { "%04x".format(it.code) }}", SyncUrlCheck.Refused(reason), checkSyncUrl(input, m))
        }
    }

    @Test fun `empty means AnkiWeb`() {
        for (mode in SyncUrlMode.entries) {
            assertEquals(SyncUrlCheck.Ok("", encrypted = true), checkSyncUrl("", mode))
            assertEquals(SyncUrlCheck.Ok("", encrypted = true), checkSyncUrl("   ", mode))
        }
    }

    @Test fun `accepted addresses are normalised`() {
        val table = listOf(
            "anki.example.org" to "https://anki.example.org/",
            "  anki.example.org  " to "https://anki.example.org/",
            "https://anki.example.org" to "https://anki.example.org/",
            "https://x.de/" to "https://x.de/",
            "HTTPS://Anki.Example.ORG/" to "https://anki.example.org/",
            "anki.example.org:8080" to "https://anki.example.org:8080/",
            "https://anki.example.org:08080" to "https://anki.example.org:8080/",
            "anki.example.org/sync" to "https://anki.example.org/sync/",
            "https://anki.example.org/a/b/" to "https://anki.example.org/a/b/",
            "https://anki.example.org/a%20b" to "https://anki.example.org/a%20b/",
            "https://anki.example.org/ä" to "https://anki.example.org/%C3%A4/",
            "https://anki.example.org/a@b" to "https://anki.example.org/a@b/",
            "192.168.1.2:27701" to "https://192.168.1.2:27701/",
            "http://192.168.1.2:8080" to "http://192.168.1.2:8080/",
            "http://10.0.2.2:27701/" to "http://10.0.2.2:27701/",
            "localhost" to "https://localhost/",
            "sync_server.lan" to "https://sync_server.lan/",
            // International names in their ASCII form, so a look-alike letter is visible.
            "bücher.example" to "https://xn--bcher-kva.example/",
            "https://аpple.com" to "https://xn--pple-43d.com/", // Cyrillic а
            // java.net.IDN is IDNA2003: ß becomes ss (IDNA2008 would give xn--fa-hia.de). Shown as used.
            "faß.de" to "https://fass.de/",
            // A trailing dot is a different spelling of the same name; it stays visible.
            "https://anki.example.org./" to "https://anki.example.org./",
        )
        for ((input, want) in table) assertEquals(input, want, ok(input).url)
    }

    @Test fun `IPv6 literals must be valid addresses`() {
        val accepted = listOf(
            "http://[::1]:8080" to "http://[::1]:8080/",
            "https://[2001:DB8::1]/" to "https://[2001:db8::1]/",
            "https://[::]" to "https://[::]/",
            "https://[1:2:3:4:5:6:7:8]" to "https://[1:2:3:4:5:6:7:8]/",
            "https://[1:2:3:4:5:6:7::]" to "https://[1:2:3:4:5:6:7::]/",
            "https://[::ffff:192.168.1.2]" to "https://[::ffff:192.168.1.2]/",
            "https://[64:ff9b::192.0.2.33]" to "https://[64:ff9b::192.0.2.33]/",
        )
        for ((input, want) in accepted) assertEquals(input, want, ok(input).url)
        val bad = listOf(
            "[::::]", "[:::]", "[12345::]", "[1::2::3]", "[:1::]", "[1::2:]", "[1:2:3:4:5:6:7:8:9]", "[1:2:3:4:5:6:7]",
            "[1:2:3:4:5:6:7:8::]", "[g::1]", "[]", "[1.2.3.4]", "[1.2.3.4::]", "[::1.2.3]", "[::01.2.3.4]",
            "[::1.2.3.4:5]", "[::256.1.1.1]",
        )
        for (host in bad) refused("https://$host/", UrlRefusal.HOST)
    }

    @Test fun `http is allowed but not encrypted`() {
        assertTrue(plainHttpAllowed())
        assertEquals(false, ok("http://anki.example.org").encrypted)
        assertEquals(true, ok("https://anki.example.org").encrypted)
        assertEquals(true, ok("anki.example.org").encrypted)
    }

    @Test fun `user info is allowed in the manual form only`() {
        val manual = listOf(
            "https://user:pass@anki.example.org/" to "https://user:pass@anki.example.org/",
            "user@Anki.Example.org" to "https://user@anki.example.org/",
            "http://User:P%40ss@10.0.2.2:27701" to "http://User:P%40ss@10.0.2.2:27701/",
            "https://u:p;a=s!s~@[::1]:8443/sync" to "https://u:p;a=s!s~@[::1]:8443/sync/",
            "https://u:pä@anki.example.org" to "https://u:p%C3%A4@anki.example.org/",
            "https://:pass@anki.example.org" to "https://:pass@anki.example.org/",
        )
        for ((input, want) in manual) {
            assertEquals(input, want, ok(input, SyncUrlMode.MANUAL).url)
            refused(input, UrlRefusal.USER_INFO, SyncUrlMode.PHONE)
        }
        // A trusted name in front of another host: refused from the phone, shown in full when typed by hand.
        refused("https://ankiweb.net@other.example/", UrlRefusal.USER_INFO, SyncUrlMode.PHONE)
        assertEquals("https://ankiweb.net@other.example/", ok("https://ankiweb.net@other.example/", SyncUrlMode.MANUAL).url)
        // Malformed user info is refused in both.
        for (input in listOf("https://@anki.example.org/", "https://u:p@ss@anki.example.org/", "https://u:p\"@anki.example.org/",
            "https://u:p%zz@anki.example.org/", "https://u:p%@anki.example.org/")) {
            refused(input, UrlRefusal.USER_INFO)
        }
        // A "/" ends the host part, so it cannot be inside the user info.
        refused("https://u:p/q@anki.example.org/", UrlRefusal.PORT)
    }

    @Test fun `addresses that could hide something are refused`() {
        refused("https://anki.example.org/#x", UrlRefusal.FRAGMENT)
        refused("https://anki.example.org/?a=b", UrlRefusal.QUERY)
        refused("https://anki.example.org/sync?", UrlRefusal.QUERY)
        refused("ftp://anki.example.org", UrlRefusal.SCHEME)
        refused("javascript://anki.example.org", UrlRefusal.SCHEME)
        refused("https://", UrlRefusal.HOST)
        refused("https://:8080/", UrlRefusal.HOST)
        refused("https://a..b/", UrlRefusal.HOST)
        refused("https://-a.example/", UrlRefusal.HOST)
        refused("https://a%2eb/", UrlRefusal.HOST)
        refused("https://a:b:c/", UrlRefusal.HOST)
        refused("https://[::1/", UrlRefusal.HOST)
        refused("https://[::1]x/", UrlRefusal.HOST)
        refused("https://[fe80::1%25eth0]/", UrlRefusal.HOST)
        refused("https://anki.example.org:/", UrlRefusal.PORT)
        refused("https://anki.example.org:0/", UrlRefusal.PORT)
        refused("https://anki.example.org:65536/", UrlRefusal.PORT)
        refused("https://anki.example.org:80a/", UrlRefusal.PORT)
        refused("https://anki.example.org/a/../b", UrlRefusal.PATH)
        refused("https://anki.example.org/./b", UrlRefusal.PATH)
        refused("https://anki.example.org/sync/../", UrlRefusal.PATH)
        refused("https://anki.example.org/a/%2E%2e/b", UrlRefusal.PATH)
        refused("https://anki.example.org/a<b", UrlRefusal.PATH)
        refused("https://anki.example.org/a\"b", UrlRefusal.PATH)
        refused("https://anki.example.org/100%", UrlRefusal.PATH)
        refused("https://anki.example.org/%zz", UrlRefusal.PATH)
        refused("https://" + "a".repeat(2050), UrlRefusal.TOO_LONG)
    }

    @Test fun `the normalised address has to fit the limit too`() {
        val start = "https://anki.example.org/"
        val longest = start + "a".repeat(2047 - start.length) + "/"
        assertEquals(SyncUrlCheck.Ok(longest, encrypted = true), checkSyncUrl(longest, SyncUrlMode.PHONE))
        // 2048 bytes as entered, 2049 with the trailing slash.
        refused(start + "a".repeat(2048 - start.length), UrlRefusal.TOO_LONG)
        // Two bytes per letter as entered, six once percent-encoded.
        refused(start + "ä".repeat(400), UrlRefusal.TOO_LONG)
    }

    @Test fun `numeric hosts must be plain dotted IPv4`() {
        // The network layer would read these as 127.0.0.1 or fail, so the shown host would not be the used one.
        refused("https://127.1/", UrlRefusal.HOST)
        refused("https://0x7f.0.0.1/", UrlRefusal.HOST)
        refused("https://2130706433/", UrlRefusal.HOST)
        refused("https://127.000.000.001/", UrlRefusal.HOST)
        refused("https://256.1.1.1/", UrlRefusal.HOST)
        assertEquals("https://127.0.0.1/", ok("127.0.0.1").url)
        assertEquals("https://1.example.org/", ok("1.example.org").url)
    }

    @Test fun `control, format and space characters are refused`() {
        val bad = listOf(
            "\u0000", "\u0007", "\u007f", "\u0085", // control
            "‮", "‪", "⁦", "⁩", "‎", "‏", // bidi controls
            "​", "‍", "﻿", "­", // zero-width, BOM, soft hyphen
            " ", "\t", " ", " ", "　", // spaces and separators
            "\\", "", "\ud800", // backslash, private use, lone surrogate
        )
        for (c in bad) {
            refused("https://anki${c}example.org/", UrlRefusal.CHARACTERS)
            refused("https://anki.example.org/sy${c}nc", UrlRefusal.CHARACTERS)
            refused("https://us${c}er:pass@anki.example.org/", UrlRefusal.CHARACTERS)
        }
        // The trick of a reversed file name: "https://evil.com/<RLO>gro.elpmaxe" is shown backwards.
        refused("https://evil.com/‮gro.elpmaxe", UrlRefusal.CHARACTERS)
    }

    @Test fun `an accepted url stays the same when checked again`() {
        val inputs = listOf(
            "anki.example.org", "HTTPS://Anki.Example.ORG:0443/x/y", "http://10.0.2.2:27701/", "http://[2001:DB8::1]",
            "bücher.example/ä/ö", "https://anki.example.org./", "sync_server.lan/a%20b", "localhost:8080", "faß.de",
        )
        for (input in inputs) {
            val url = ok(input).url
            assertEquals(input, url, ok(url).url)
            assertTrue(input, url.all { it.code in 0x21..0x7e })
        }
        for (input in listOf("https://u:pä@Anki.Example.org:0443/x", "user@[::1]")) {
            val url = ok(input, SyncUrlMode.MANUAL).url
            assertEquals(input, url, ok(url, SyncUrlMode.MANUAL).url)
            assertTrue(input, url.all { it.code in 0x21..0x7e })
        }
    }
}
