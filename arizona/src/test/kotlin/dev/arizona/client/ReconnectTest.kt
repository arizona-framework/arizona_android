package dev.arizona.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reconnect decisions, as pure functions plus the frame handler that feeds them.
 * Mirrors arizona_ios Tests/AzWireTests/ReconnectTests.swift and
 * e2e/utils/json_client.test.js.
 *
 * Run with ./gradlew :arizona:testDebugUnitTest
 */
class ReconnectTest {
    private val rootStatics =
        """["{\"type\":\"Column\",\"az\":\"R-0\",\"az_view\":true,\"id\":",""" +
            """",\"children\":[]}"]"""

    // A view that crashes right after every remount must keep backing off.
    @Test
    fun aCrashRightAfterTheMountKeepsBackingOff() {
        assertFalse(resetsBackoff(4500, mountedAt = 1_000, now = 1_000 + 9_999))
        assertTrue(resetsBackoff(4500, mountedAt = 1_000, now = 1_000 + 10_000))
    }

    @Test
    fun aMountFailureNeverResetsTheBackoff() {
        assertFalse(resetsBackoff(4501, mountedAt = 1_000, now = 1_000 + 60_000))
    }

    @Test
    fun onlyAMountedSessionResetsTheBackoff() {
        assertFalse(resetsBackoff(1006, mountedAt = null, now = 1_000))
        assertTrue(resetsBackoff(1006, mountedAt = 1_000, now = 1_000))
    }

    // The mount is the OP_REPLACE, not any frame carrying ops.
    @Test
    fun anOpReplaceMarksTheMount() {
        val client = AzClient("http://localhost:4040", "/json/x")
        client.handleText("""{"o":[]}""")
        assertNull(client.mountedAt)
        client.handleText(
            """{"o":[[8,"json_x",{"f":"R","s":$rootStatics,"d":["json_x"]}]]}""",
        )
        assertNotNull(client.mountedAt)
    }

    // A full navigate keeps the query: it rides as plain params, as the browser
    // connect carries it.
    @Test
    fun theReconnectUrlCarriesPathAndQuery() {
        assertEquals(
            "ws://h/ws?_az_reconnect=1&_az_path=%2Fgated&tab=b&x=1",
            reconnectUrl("ws://h/ws", "/gated?tab=b&x=1"),
        )
        assertEquals(
            "ws://h/ws?_az_reconnect=1&_az_path=%2Fgated",
            reconnectUrl("ws://h/ws", "/gated"),
        )
    }

    // Each name and value is re-encoded as the JS client's URLSearchParams does
    // (decoded with `+` as a space, then percent-encoded), so a `#` in the query
    // cannot cut off the params after it.
    @Test
    fun theReconnectUrlEncodesTheQuery() {
        val url = { target: String -> reconnectUrl("ws://h/ws", target) }
        assertEquals("ws://h/ws?_az_reconnect=1&_az_path=%2Fp&q=1%23sec", url("/p?q=1#sec"))
        assertEquals(
            "ws://h/ws?_az_reconnect=1&_az_path=%2Fp&q=a%20b&n=caf%C3%A9",
            url("/p?q=a b&n=café"),
        )
        assertEquals(
            "ws://h/ws?_az_reconnect=1&_az_path=%2Fp&q=a%20b&r=%2B&t=100%25&u=%25zz",
            url("/p?q=a+b&r=%2B&t=100%&u=%zz"),
        )
        assertEquals("ws://h/ws?_az_reconnect=1&_az_path=%2Fp&a=&b=", url("/p?a&&b="))
    }

    // The framework keys lead, so a page query naming one cannot override them
    // (the server reads a key's first value); the page's own pairs ride as
    // written after them, as the JS reference client dials.
    @Test
    fun theReconnectUrlPutsTheFrameworkKeysFirst() {
        assertEquals(
            "ws://h/ws?_az_reconnect=1&_az_path=%2Fp&_az_reconnect=0&_az_path=%2Fother&x=1",
            reconnectUrl("ws://h/ws", "/p?_az_reconnect=0&_az_path=/other&x=1"),
        )
    }
}
