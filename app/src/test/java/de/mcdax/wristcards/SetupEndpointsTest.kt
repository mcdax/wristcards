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

class SetupEndpointsTest {
    private val a = Relay("a", "https://a.example")
    private val b = Relay("b", "https://b.example")
    private val page = "https://setup.page.example"
    private val page2 = "https://setup2.page.example"

    // Made for this run only.
    private val active = newKeys()
    private val reserve = newKeys()
    private val keys = mapOf("k1" to public(active), "k2" to public(reserve))

    private fun newKeys(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }
    private fun public(pair: KeyPair) = Base64.getEncoder().encodeToString(pair.public.encoded)
    private fun sign(body: String, pair: KeyPair) = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private); update(body.toByteArray()); Base64.getEncoder().encodeToString(sign())
    }

    private fun body(
        serial: Long = 3, expires: Long = 2000, relays: Array<String> = arrayOf("a https://a.example", "c https://c.example"), pages: List<String> = emptyList(),
    ) = "wristcards-endpoints 1\nserial $serial\nexpires $expires\n" + relays.joinToString("") { "relay $it\n" } + pages.joinToString("") { "page $it\n" }

    private fun signed(body: String, id: String = "k1", pair: KeyPair = active) = body + "sig $id ${sign(body, pair)}\n"

    private fun accept(text: String, highest: Long = 0, now: Long = 1000, builtIn: List<Relay> = listOf(a, b), with: Map<String, String> = keys) =
        acceptEndpointList(text.toByteArray(), with, highest, now, SetupConfig(builtIn, listOf(page, page2)))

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
        val config = setupConfig(
            BuildConfig.SETUP_PAGE_ORIGIN, BuildConfig.SETUP_PAGE_FALLBACK, BuildConfig.SETUP_RELAY_A, BuildConfig.SETUP_RELAY_B,
        )
        assertNotNull(config)
        assertTrue(Relay("b", BuildConfig.SETUP_RELAY_B) in config!!.relays)
        assertEquals(listOf(BuildConfig.SETUP_PAGE_ORIGIN, BuildConfig.SETUP_PAGE_FALLBACK), config.pages)
        if (BuildConfig.SETUP_RELAY_A.isNotEmpty()) assertEquals(Relay("a", BuildConfig.SETUP_RELAY_A), config.relays.first())
    }

    @Test
    fun `relay a comes first, one of the two is enough, none hides the feature`() {
        assertEquals(listOf(a, b), setupConfig(page, page2, a.url, b.url)?.relays)
        assertEquals(listOf(b), setupConfig(page, page2, "", b.url)?.relays)
        assertEquals(listOf(a), setupConfig(page, page2, a.url, "")?.relays)
        assertNull(setupConfig(page, page2, "", ""))
        assertNull("without the main page", setupConfig("", page2, a.url, b.url))
        assertNull(setupConfig("http://setup.page.example", page2, a.url, b.url))
        assertEquals("the fallback page is optional", listOf(page), setupConfig(page, "", a.url, b.url)?.pages)
    }

    @Test
    fun `no key is pinned yet, so no list is accepted`() {
        // Change this together with the keys: exactly the production keys, never a test key.
        assertEquals(emptyMap<String, String>(), ENDPOINT_LIST_KEYS)
        assertNull(accept(signed(body()), with = ENDPOINT_LIST_KEYS))
    }

    @Test
    fun `a list signed by the active or the reserve key is accepted`() {
        val expected = EndpointList(3, 2000, listOf(a, Relay("c", "https://c.example")), emptyList())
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
        refused(body().replace("endpoints 1", "endpoints 2"))
        refused(body().replace("serial 3", "serial 03"))
        refused(body().replace("\n", "\r\n"))
        refused(body() + "note x\n")
        refused(body(relays = arrayOf()))
        refused(body(relays = arrayOf("a http://a.example")))
        refused(body(relays = arrayOf("toolong https://a.example")))
        refused(body(relays = arrayOf("a https://a.example", "a https://c.example")))
        refused(body(relays = Array(9) { "r$it https://r$it.example" }))
        refused(body(pages = listOf("http://setup3.page.example")))
        refused(body(pages = listOf("$page2/")))
        refused(body(pages = listOf(page2, page2)))
        refused(body(pages = List(5) { "https://setup$it.page.example" }))
        refused(body(pages = listOf(page2)) + "relay d https://d.example\n")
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
    fun `a list can only name pages next to the built-in one`() {
        val good = "https://setup3.page.example"
        val listed = listOf("https://evil.example", good, "https://x.setup.page.example", "https://page.example", "https://setuppage.example", "$good:8443")
        assertEquals(listOf(good), accept(signed(body(pages = listed.take(4))))?.pages)
        assertEquals(listOf(good), listed.filter { allowedListedPage(it, page) })
        assertFalse("no domain of its own to stay in", allowedListedPage("https://evil.example", "https://page.example"))
    }

    @Test
    fun `the first page that answers is used, the built-in one first`() {
        val listed = "https://setup3.page.example"
        fun choose(vararg up: String, list: List<String> = listOf(listed), builtIn: List<String> = listOf(page, page2)) =
            choosePage(builtIn, { list }, { asked -> asked.filter { it in up }.toSet() })
        assertEquals(page, choose(page, page2, listed))
        assertEquals("the list before the last resort", listed, choose(page2, listed))
        assertEquals(page2, choose(page2))
        assertEquals("without a list", page2, choose(page2, listed, list = emptyList()))
        assertEquals("nothing answers", page, choose())
        assertEquals("nothing to choose from", page, choose(list = emptyList(), builtIn = listOf(page)))
        assertEquals("no list is fetched while the page is up", page, choosePage(listOf(page, page2), { error("fetched") }, { it.toSet() }))
    }

    @Test
    fun `only a commit counts as an answer of the page`() {
        val commit = "0123456789abcdef".repeat(3).take(40)
        for (ok in listOf(commit, "$commit\n")) assertTrue(isSetupPageAnswer(ok.toByteArray()))
        for (bad in listOf("", "<html>", commit.dropLast(1), commit + "0", "$commit\n\n", commit.uppercase())) assertFalse(bad, isSetupPageAnswer(bad.toByteArray()))
        assertFalse(isSetupPageAnswer(null))
    }

    @Test
    fun `a stored list is used for three days`() {
        val day = 24L * 60 * 60 * 1000
        assertTrue(endpointListFresh(10 * day, 10 * day))
        assertTrue(endpointListFresh(10 * day, 13 * day - 1))
        assertFalse(endpointListFresh(10 * day, 13 * day))
        assertFalse("clock set back", endpointListFresh(10 * day, 10 * day - 1))
    }
}
