package de.mcdax.wristcards

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointSwitchTest {
    private fun allowed(requested: String, returned: String) =
        assertTrue("$requested → $returned", endpointSwitchAllowed(requested, returned))

    private fun refused(requested: String, returned: String) =
        assertFalse("$requested → $returned", endpointSwitchAllowed(requested, returned))

    @Test fun `same server`() {
        allowed("https://anki.example.org/", "https://anki.example.org/")
        allowed("https://anki.example.org/", "https://anki.example.org/new/path/")
        allowed("https://anki.example.org:8443/", "https://anki.example.org:8443/sync/")
        allowed("https://anki.example.org/", "HTTPS://Anki.Example.ORG/")
        allowed("https://anki.example.org/", "https://anki.example.org:443/")
        allowed("http://anki.lan:80/", "http://anki.lan/")
        allowed("http://10.0.2.2:27701/", "http://10.0.2.2:27701/other/")
        // User info typed on the watch is not part of the origin.
        allowed("https://user:pw@anki.example.org/", "https://anki.example.org/")
    }

    @Test fun `another port is another server`() {
        refused("https://anki.example.org/", "https://anki.example.org:8443/")
        refused("https://anki.example.org:8443/", "https://anki.example.org:8444/")
        refused("https://anki.example.org:8443/", "https://anki.example.org/")
        refused("http://10.0.2.2:27701/", "http://10.0.2.2:27702/")
    }

    @Test fun `upgrade to https on the same host`() {
        allowed("http://anki.lan/", "https://anki.lan/")
        allowed("http://anki.lan:8080/", "https://anki.lan:8080/")
        allowed("http://192.168.1.2:27701/", "https://192.168.1.2:27701/sync/")
        refused("http://anki.lan:8080/", "https://anki.lan/")
        refused("http://anki.lan/", "https://anki.lan:8443/")
        refused("http://anki.lan/", "https://other.lan/")
    }

    @Test fun `downgrade to http is refused`() {
        refused("https://anki.example.org/", "http://anki.example.org/")
        refused("https://anki.example.org:8080/", "http://anki.example.org:8080/")
        refused("", "http://sync.ankiweb.net/")
        refused("https://sync12.ankiweb.net/", "http://sync12.ankiweb.net/")
    }

    @Test fun `AnkiWeb may move the sync between its hosts`() {
        allowed("", "https://sync12.ankiweb.net/")
        allowed("", "https://sync.ankiweb.net/")
        allowed("", "https://ankiweb.net/")
        allowed("", "https://SYNC3.AnkiWeb.NET/")
        allowed("https://sync.ankiweb.net/", "https://sync7.ankiweb.net/")
        allowed("https://sync12.ankiweb.net/", "https://sync3.ankiweb.net/")
        allowed("", "https://sync12.ankiweb.net:443/")
        refused("", "https://sync12.ankiweb.net:8443/")
    }

    @Test fun `AnkiWeb may not move the sync elsewhere`() {
        refused("", "https://anki.example.org/")
        refused("", "https://ankiweb.net.example.com/")
        refused("", "https://sync.ankiweb.net.example.com/")
        refused("", "https://evilankiweb.net/")
        refused("", "https://sync.ankiweb.network/")
        refused("", "https://ankiweb.com/")
        refused("", "https://sync12.ankiweb.net./")
        refused("https://sync12.ankiweb.net/", "https://anki.example.org/")
    }

    @Test fun `only AnkiWeb may move the sync to AnkiWeb`() {
        refused("https://anki.example.org/", "https://sync12.ankiweb.net/")
        refused("https://anki.example.org/", "")
        refused("http://anki.lan/", "https://sync.ankiweb.net/")
        // A self-hosted server whose name only ends like AnkiWeb's is not AnkiWeb.
        refused("https://ankiweb.net.example.com/", "https://sync.ankiweb.net/")
    }

    @Test fun `look-alike and international names`() {
        // Cyrillic е: a different host in ASCII form (xn--…).
        refused("", "https://sync.ankiwеb.net/")
        refused("https://anki.example.org/", "https://аnki.example.org/")
        // The same international name in either form is the same host.
        allowed("https://bücher.example/", "https://xn--bcher-kva.example/sync/")
        allowed("https://xn--bcher-kva.example/", "https://BÜCHER.example/")
        refused("https://bücher.example/", "https://bucher.example/")
    }

    @Test fun `IP literals`() {
        allowed("https://192.168.1.2/", "https://192.168.1.2/sync/")
        refused("https://192.168.1.2/", "https://192.168.1.3/")
        allowed("https://[::1]:27701/", "https://[::1]:27701/")
        allowed("https://[2001:DB8::1]/", "https://[2001:db8::1]/sync/")
        refused("https://[::1]:27701/", "https://[::2]:27701/")
        // Compared as text: another spelling of the same address only ever refuses.
        refused("https://[::1]/", "https://[0:0:0:0:0:0:0:1]/")
        refused("https://127.0.0.1/", "https://[::ffff:127.0.0.1]/")
        // Short and numeric forms are refused like any address the phone could not send.
        refused("https://127.0.0.1/", "https://127.1/")
        refused("https://127.0.0.1/", "https://2130706433/")
        refused("https://127.0.0.1/", "https://0x7f.0.0.1/")
    }

    @Test fun `answers the phone policy would refuse are refused`() {
        // User info would put a trusted name in front of another host.
        refused("https://anki.example.org/", "https://anki.example.org@evil.example/")
        refused("", "https://sync.ankiweb.net@evil.example/")
        refused("https://anki.example.org/", "https://user@anki.example.org/")
        refused("https://anki.example.org/", "https://anki.example.org/?x=1")
        refused("https://anki.example.org/", "https://anki.example.org/#x")
        refused("https://anki.example.org/", "ftp://anki.example.org/")
        refused("https://anki.example.org/", "/relative/")
        refused("https://anki.example.org/", "https://anki.example.org/‮gro.elpmaxe/")
        refused("https://anki.example.org/", "https://anki.example.org\\@evil.example/")
    }

    @Test fun `a broken stored address never allows a switch`() {
        refused("ftp://anki.example.org/", "ftp://anki.example.org/")
        refused("https://anki.example.org/?x", "https://anki.example.org/")
    }
}
