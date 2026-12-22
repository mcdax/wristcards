package de.mcdax.wristcards

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.SecureRandom

/** The watch's side of relay/PROTOCOL.md against the vectors the relay and the setup page are tested with, too. */
class SetupProtocolTest {
    private val vectors: List<Map<String, String>> =
        File("../relay/vectors-v1.txt").readText().split("\n\n")
            .map { block -> block.lines().filter { '=' in it && !it.startsWith("#") }.associate { it.substringBefore('=') to it.substringAfter('=') } }
            .filter { "case" in it }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun Map<String, String>.bytes(name: String) = hex(getValue(name))

    @Test
    fun `sealed messages open as the vectors say`() {
        val seals = vectors.filter { it["kind"] == "seal" }
        assertTrue(seals.size >= 20)
        for (v in seals) {
            val result = openEnvelope(v.bytes("envelope"), v.bytes("key"), v.getValue("sid_text"))
            when (v["expect"]) {
                "ok" -> {
                    val credentials = (result as EnvelopeResult.Ok).credentials
                    assertArrayEquals(v["case"], v.bytes("server"), credentials.server.toByteArray())
                    assertArrayEquals(v["case"], v.bytes("user"), credentials.user.toByteArray())
                    assertArrayEquals(v["case"], v.bytes("password"), credentials.password.toByteArray())
                }
                "unsupported" -> assertEquals(v["case"], EnvelopeResult.Unsupported, result)
                "invalid" -> assertEquals(v["case"], EnvelopeResult.Invalid, result)
                else -> error("unknown expect in ${v["case"]}")
            }
        }
    }

    @Test
    fun `session id, texts and url are derived as in the vectors`() {
        val sessions = vectors.filter { "token" in it && "url" in it && it["expect"] == "ok" }
        assertTrue(sessions.isNotEmpty())
        for (v in sessions) {
            val session = SetupSession(v.bytes("token"), v.bytes("key"))
            assertEquals(v["case"], v["sid_text"], session.sid)
            assertEquals(v["case"], v["token_text"], base64Url(session.token))
            assertEquals(v["case"], v["key_text"], base64Url(session.key))
            assertEquals(v["case"], v["url"], setupUrl("https://setup.wristcards.mcdax.de", v.getValue("rid"), session))
        }
    }

    @Test
    fun `only canonical base64url is accepted`() {
        val cases = vectors.filter { it["kind"] == "b64" }
        assertTrue(cases.size >= 10)
        for (v in cases) {
            val bytes = base64UrlOrNull(v["text"].orEmpty(), if (v["type"] == "sid") SID_CHARS else KEY_CHARS)
            if (v["expect"] == "ok") assertArrayEquals(v["case"], v.bytes("hex"), bytes) else assertNull(v["case"], bytes)
        }
    }

    @Test
    fun `new sessions differ in id and key`() {
        val a = newSetupSession(SecureRandom())
        val b = newSetupSession(SecureRandom())
        assertNotEquals(a.sid, b.sid)
        assertNotEquals(base64Url(a.key), base64Url(b.key))
        assertNotEquals(base64Url(a.key), base64Url(a.token))
        assertTrue(Regex("[A-Za-z0-9_-]{$SID_CHARS}").matches(a.sid))
    }

    @Test
    fun `the url stays short enough for a 41 module code`() {
        for (page in listOf(BuildConfig.SETUP_PAGE_ORIGIN, BuildConfig.SETUP_PAGE_FALLBACK)) {
            val url = setupUrl(page, "zzzz", newSetupSession(SecureRandom()))
            assertTrue("${url.length}", url.length <= 134)
        }
    }

    @Test
    fun `socket url`() {
        assertEquals("https://r.example/v1/sessions/abc/watch?mode=create", watchSocketUrl("https://r.example", "abc", WatchMode.CREATE))
        assertEquals("https://r.example/v1/sessions/abc/watch?mode=resume", watchSocketUrl("https://r.example", "abc", WatchMode.RESUME))
    }

    @Test
    fun `only a plain ready with 1 to 600 seconds counts`() {
        assertEquals(600, parseRelayText("ready 600"))
        assertEquals(1, parseRelayText("ready 1"))
        for (text in listOf("ready 0", "ready 601", "ready 007", "ready", "ready -5", "READY 5", "ready 5 ", "ready 5\n", " ready 5", "", "x".repeat(5000))) {
            assertNull(text.take(20), parseRelayText(text))
        }
    }

    @Test
    fun `payload of another size is invalid`() {
        assertEquals(EnvelopeResult.Invalid, parsePayload(ByteArray(0)))
        assertEquals(EnvelopeResult.Invalid, parsePayload(ByteArray(4068) { 1 }))
        assertEquals(EnvelopeResult.Invalid, openEnvelope(ByteArray(0), ByteArray(32), "x"))
    }

    @Test
    fun `secrets are not in any string form`() {
        val session = newSetupSession(SecureRandom())
        val credentials = SetupCredentials("https://server.example/", "marker-user", "marker-password")
        val relay = Relay("a", "https://r.example")
        val tag = SetupTag(1, 1)
        val texts = listOf<Any>(
            session, credentials, EnvelopeResult.Ok(credentials),
            SetupState.Connecting(session, 0, listOf(relay), setOf(relay), null, null, fetched = false, answered = false, page = null),
            SetupState.Waiting(session, relay, 0, connected = true, retries = 0, page = null),
            SetupState.Confirm(credentials, credentials.server, true, 0),
            SetupModel(SetupState.Confirm(credentials, credentials.server, true, 0)),
            SetupEffect.Connect(tag, relay, session, WatchMode.CREATE), SetupEffect.SignIn(tag, credentials, credentials.server),
        ).joinToString()
        for (secret in listOf("marker", "server.example", session.sid, base64Url(session.key), base64Url(session.token))) assertFalse(secret in texts)
    }
}
