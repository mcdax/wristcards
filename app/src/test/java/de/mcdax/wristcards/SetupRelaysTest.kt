package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class SetupRelaysTest {
    private val a = Relay("a", "https://a.example")
    private val b = Relay("b", "https://b.example")
    private val page = "https://page.example"

    // Made for this run only.
    private val active = newKeys()
    private val reserve = newKeys()
    private val keys = mapOf("k1" to public(active), "k2" to public(reserve))

    private fun newKeys(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }
    private fun public(pair: KeyPair) = Base64.getEncoder().encodeToString(pair.public.encoded)
    private fun sign(body: String, pair: KeyPair) = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private); update(body.toByteArray()); Base64.getEncoder().encodeToString(sign())
    }

    private fun body(serial: Long = 3, expires: Long = 2000, vararg relays: String = arrayOf("a https://a.example", "c https://c.example")) =
        "wristcards-relays 1\nserial $serial\nexpires $expires\n" + relays.joinToString("") { "relay $it\n" }

    private fun signed(body: String, id: String = "k1", pair: KeyPair = active) = body + "sig $id ${sign(body, pair)}\n"

    private fun accept(text: String, highest: Long = 0, now: Long = 1000, builtIn: List<Relay> = listOf(a, b), with: Map<String, String> = keys) =
        acceptRelayList(text.toByteArray(), with, highest, now, builtIn)

    @Test
    fun `relay addresses`() {
        for (ok in listOf("https://a.example", "https://a-b.example:8443", "https://x")) assertTrue(ok, validRelayUrl(ok))
        for (bad in listOf(
            "", "http://a.example", "https://a.example/", "https://a.example/x", "https://a.example?x", "https://a.example#x", "https://u@a.example",
            "https://A.example", "https://a..example", "https://-a.example", "https://a.example:0", "https://a.example:65536", "https://a.example\n", "wss://a.example",
        )) assertFalse(bad, validRelayUrl(bad))
        assertTrue(validRelayUrl("http://10.0.2.2:8787", setOf("10.0.2.2")))
        assertFalse(validRelayUrl("http://10.0.2.3:8787", setOf("10.0.2.2")))
    }

    @Test
    fun `the committed configuration is usable`() {
        val config = setupConfig(BuildConfig.SETUP_PAGE_ORIGIN, BuildConfig.SETUP_RELAY_A, BuildConfig.SETUP_RELAY_B)
        assertNotNull(config)
        assertTrue(Relay("b", BuildConfig.SETUP_RELAY_B) in config!!.relays)
        if (BuildConfig.SETUP_RELAY_A.isNotEmpty()) assertEquals(Relay("a", BuildConfig.SETUP_RELAY_A), config.relays.first())
    }

    @Test
    fun `relay a comes first, one of the two is enough, none hides the feature`() {
        assertEquals(listOf(a, b), setupConfig(page, a.url, b.url)?.relays)
        assertEquals(listOf(b), setupConfig(page, "", b.url)?.relays)
        assertEquals(listOf(a), setupConfig(page, a.url, "")?.relays)
        assertNull(setupConfig(page, "", ""))
        assertNull(setupConfig("", a.url, b.url))
        assertNull(setupConfig("http://page.example", a.url, b.url))
    }

    @Test
    fun `no key is pinned yet, so no list is accepted`() {
        // Change this together with the keys: exactly the production keys, never a test key.
        assertEquals(emptyMap<String, String>(), RELAY_LIST_KEYS)
        assertNull(accept(signed(body()), with = RELAY_LIST_KEYS))
    }

    @Test
    fun `a list signed by the active or the reserve key is accepted`() {
        val expected = RelayList(3, 2000, listOf(a, Relay("c", "https://c.example")))
        assertEquals(expected, accept(signed(body())))
        assertEquals(expected, accept(signed(body(), "k2", reserve)))
        // One good signature is enough.
        val both = body().let { it + "sig k9 ${sign(it, reserve)}\nsig k1 ${sign(it, active)}\n" }
        assertEquals(expected, accept(both))
    }

    @Test
    fun `bad signatures are refused`() {
        assertNull("none", accept(body()))
        assertNull("unknown key id", accept(signed(body(), "k9")))
        assertNull("other key", accept(signed(body(), "k1", reserve)))
        assertNull("changed text", accept(signed(body()).replace("c.example", "d.example")))
        assertNull("not base64", accept(body() + "sig k1 !!!\n"))
        assertNull("text after the signature", accept(signed(body()) + "relay d https://d.example\n"))
    }

    @Test
    fun `broken formats are refused although signed`() {
        fun refused(body: String) = assertNull(body, accept(signed(body)))
        refused(body().replace("relays 1", "relays 2"))
        refused(body().replace("serial 3", "serial 03"))
        refused(body().replace("\n", "\r\n"))
        refused(body() + "note x\n")
        refused(body(relays = arrayOf()))
        refused(body(relays = arrayOf("a http://a.example")))
        refused(body(relays = arrayOf("toolong https://a.example")))
        refused(body(relays = arrayOf("a https://a.example", "a https://c.example")))
        refused(body(relays = Array(9) { "r$it https://r$it.example" }))
        assertNull("no newline at the end", accept(signed(body()).dropLast(1)))
        assertNull("too long", accept(signed(body()) + "sig k9 ${"A".repeat(5000)}\n"))
    }

    @Test
    fun `an older serial is refused, the same one is not`() {
        assertNull(accept(signed(body(serial = 3)), highest = 4))
        assertNotNull(accept(signed(body(serial = 3)), highest = 3))
    }

    @Test
    fun `an expired list is refused`() {
        assertNotNull(accept(signed(body(expires = 1001))))
        assertNull(accept(signed(body(expires = 1000))))
    }

    @Test
    fun `a list cannot give a built-in relay another address`() {
        assertEquals(listOf(Relay("c", "https://c.example")), accept(signed(body(relays = arrayOf("a https://evil.example", "c https://c.example"))))?.relays)
        assertNull(accept(signed(body(relays = arrayOf("a https://evil.example")))))
    }

    @Test
    fun `a stored list is used for three days`() {
        val day = 24L * 60 * 60 * 1000
        assertTrue(relayListFresh(10 * day, 10 * day))
        assertTrue(relayListFresh(10 * day, 13 * day - 1))
        assertFalse(relayListFresh(10 * day, 13 * day))
        assertFalse("clock set back", relayListFresh(10 * day, 10 * day - 1))
    }
}
