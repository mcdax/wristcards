package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncUrlTest {
    private fun ok(input: String): SyncUrlCheck.Ok {
        val r = checkSyncUrl(input)
        assertTrue("$input → $r", r is SyncUrlCheck.Ok)
        return r as SyncUrlCheck.Ok
    }

    private fun refused(input: String, reason: UrlRefusal) =
        assertEquals("refusal of ${input.map { "%04x".format(it.code) }}", SyncUrlCheck.Refused(reason), checkSyncUrl(input))

    @Test fun `empty means AnkiWeb`() {
        assertEquals(SyncUrlCheck.Ok("", encrypted = true), checkSyncUrl(""))
        assertEquals(SyncUrlCheck.Ok("", encrypted = true), checkSyncUrl("   "))
    }

    @Test fun `accepted addresses are normalised`() {
        val table = listOf(
            "anki.example.org" to "https://anki.example.org/",
            "  anki.example.org  " to "https://anki.example.org/",
            "https://anki.example.org" to "https://anki.example.org/",
            "HTTPS://Anki.Example.ORG/" to "https://anki.example.org/",
            "anki.example.org:8080" to "https://anki.example.org:8080/",
            "https://anki.example.org:08080" to "https://anki.example.org:8080/",
            "anki.example.org/sync" to "https://anki.example.org/sync/",
            "https://anki.example.org/a/b/" to "https://anki.example.org/a/b/",
            "https://anki.example.org/a%20b" to "https://anki.example.org/a%20b/",
            "https://anki.example.org/ä" to "https://anki.example.org/%C3%A4/",
            "192.168.1.2:27701" to "https://192.168.1.2:27701/",
            "http://10.0.2.2:27701/" to "http://10.0.2.2:27701/",
            "http://[::1]:8080" to "http://[::1]:8080/",
            "https://[2001:DB8::1]/" to "https://[2001:db8::1]/",
            "https://[::ffff:192.168.1.2]" to "https://[::ffff:192.168.1.2]/",
            "localhost" to "https://localhost/",
            "sync_server.lan" to "https://sync_server.lan/",
            // International names in their ASCII form, so a look-alike letter is visible.
            "bücher.example" to "https://xn--bcher-kva.example/",
            "https://аpple.com" to "https://xn--pple-43d.com/",
            // A trailing dot is a different spelling of the same name; it stays visible.
            "https://anki.example.org./" to "https://anki.example.org./",
        )
        for ((input, want) in table) assertEquals(input, want, ok(input).url)
    }

    @Test fun `http is allowed but not encrypted`() {
        assertTrue(plainHttpAllowed())
        assertEquals(false, ok("http://anki.example.org").encrypted)
        assertEquals(true, ok("https://anki.example.org").encrypted)
        assertEquals(true, ok("anki.example.org").encrypted)
    }

    @Test fun `addresses that could hide something are refused`() {
        refused("https://user:pass@anki.example.org/", UrlRefusal.USER_INFO)
        refused("user@anki.example.org", UrlRefusal.USER_INFO)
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
        refused("https://anki.example.org/a/%2E%2e/b", UrlRefusal.PATH)
        refused("https://anki.example.org/a<b", UrlRefusal.PATH)
        refused("https://anki.example.org/a\"b", UrlRefusal.PATH)
        refused("https://anki.example.org/100%", UrlRefusal.PATH)
        refused("https://anki.example.org/%zz", UrlRefusal.PATH)
        refused("https://" + "a".repeat(2050), UrlRefusal.TOO_LONG)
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
        }
        // The trick of a reversed file name: "https://evil.com/gro.elpmaxe" shown backwards.
        refused("https://evil.com/‮gro.elpmaxe", UrlRefusal.CHARACTERS)
    }

    @Test fun `an accepted url stays the same when checked again or normalised`() {
        val inputs = listOf(
            "anki.example.org", "HTTPS://Anki.Example.ORG:0443/x/y", "http://10.0.2.2:27701/", "http://[2001:DB8::1]",
            "bücher.example/ä/ö", "https://anki.example.org./", "sync_server.lan/a%20b", "localhost:8080",
        )
        for (input in inputs) {
            val url = ok(input).url
            assertEquals(input, url, ok(url).url)
            assertEquals(input, url, normalizeEndpoint(url))
            assertTrue(input, url.all { it.code in 0x21..0x7e })
        }
    }
}
