package dev.arizona.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reconnect to the page on screen: what the reconnect dials moves only when a
 * navigate's reply arrives that put its page there, and a navigation a down
 * socket could not carry goes out once the reconnect has put that page back.
 * Driven through a fake transport on a virtual clock, socket callbacks and all.
 * Mirrors the "reconnect to the page on screen" cases of arizona's
 * e2e/utils/json_client.test.js.
 *
 * Run with ./gradlew :arizona:testDebugUnitTest
 */
class NavigationTest {
    private val rootStatics =
        """["{\"type\":\"Column\",\"az\":\"R-0\",\"az_view\":true,\"id\":",""" +
            """",\"children\":[{\"type\":\"#slot\",\"az\":\"R-0t0\",\"children\":[","]}]}"]"""

    /** A virtual clock: [post] runs at once, delayed tasks run as [advance] reaches them. */
    private class FakeScheduler : Scheduler {
        var time = 1_000_000L
        private var seq = 0
        private val tasks = mutableListOf<Task>()

        private class Task(val at: Long, val seq: Int, val run: () -> Unit)

        override fun now() = time

        override fun post(task: () -> Unit) = task()

        override fun postDelayed(delayMs: Long, task: () -> Unit): Any =
            Task(time + delayMs, seq++, task).also { tasks += it }

        override fun cancel(token: Any) {
            tasks.remove(token)
        }

        fun advance(ms: Long) {
            val end = time + ms
            while (true) {
                val next =
                    tasks.filter { it.at <= end }.minWithOrNull(compareBy({ it.at }, { it.seq })) ?: break
                tasks.remove(next)
                time = next.at
                next.run()
            }
            time = end
        }
    }

    /** One dialed socket: records what the client sends, and plays the server's side. */
    private class FakeSocket(val url: String, private val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<String>()
        var closedWith: Int? = null

        override fun send(text: String): Boolean = sent.add(text)

        override fun send(bytes: ByteString): Boolean = error("unexpected binary frame")

        override fun request(): Request = Request.Builder().url(url.replaceFirst("ws", "http")).build()

        override fun queueSize(): Long = 0

        override fun close(code: Int, reason: String?): Boolean {
            closedWith = code
            return true
        }

        override fun cancel() {}

        fun open() =
            listener.onOpen(
                this,
                Response.Builder().request(request()).protocol(Protocol.HTTP_1_1).code(101).message("").build(),
            )

        fun message(text: String) = listener.onMessage(this, text)

        /**
         * The server closes with [code], the way OkHttp reports it: onClosing, and
         * onClosed only once the client has sent its own close frame.
         */
        fun close(code: Int) {
            listener.onClosing(this, code, "")
            if (closedWith != null) listener.onClosed(this, code, "")
        }

        /** An attempt that fails without opening (or an abrupt drop). */
        fun fail() = listener.onFailure(this, java.io.IOException("refused"), null)

        /** The `navigate` frames sent on this socket. */
        fun navs(): List<JsonArray> =
            sent.filter { it.startsWith("[") }
                .map { Json.parseToJsonElement(it).jsonArray }
                .filter { (it[0] as? JsonPrimitive)?.content == "navigate" }

        /** The paths of the navigate frames sent on this socket. */
        fun navPaths(): List<String> = navs().map { it[1].jsonObject["path"]!!.jsonPrimitive.content }

        fun lastNavRef(): Int = navs().last()[2].jsonPrimitive.content.toInt()
    }

    private class Harness(path: String = "/json/x") {
        val sched = FakeScheduler()
        val sockets = mutableListOf<FakeSocket>()
        val client = AzClient("http://h", path).also {
            it.scheduler = sched
            it.dialer = { url, listener -> FakeSocket(url, listener).also(sockets::add) }
        }

        fun latest() = sockets.last()
    }

    private fun replace(id: String, ref: Int? = null, effects: String? = null): String =
        "{" + (ref?.let { """"r":$it,""" } ?: "") + (effects?.let { """"e":$it,""" } ?: "") +
            """"o":[[8,"$id",{"f":"R","s":$rootStatics,"d":["$id",""]}]]}"""

    private fun reply(ref: Int, effects: String) = """{"r":$ref,"e":$effects}"""

    private fun fullNav(to: String) = """[[10,"$to",{"full":true,"replace":true}]]"""

    private fun path(url: String) = url.replaceFirst("ws", "http").toHttpUrl().queryParameter("_az_path")

    private fun param(url: String, name: String) = url.replaceFirst("ws", "http").toHttpUrl().queryParameter(name)

    /** Connected, with the launch page mounted. */
    private fun connected(path: String = "/json/x"): Harness =
        Harness(path).also {
            it.client.connect()
            it.latest().open()
            it.latest().message(replace("json_x"))
        }

    /** Drop the socket abnormally and open the reconnect. */
    private fun Harness.redial(code: Int = 1006): FakeSocket {
        if (code == 1006) latest().fail() else latest().close(code)
        sched.advance(15_000)
        latest().open()
        return latest()
    }

    /** Let the reconnect timer start the next attempt, then fail it without opening. */
    private fun Harness.failNextAttempt() {
        val n = sockets.size
        sched.advance(15_000)
        assertEquals(n + 1, sockets.size)
        latest().fail()
    }

    /** The open socket's view navigates on its own (a push), answered with a full one. */
    private fun Harness.bounceOnce(to: String) {
        val sock = latest()
        sock.message("""{"e":[[10,"$to",{}]]}""")
        sock.message(reply(sock.lastNavRef(), fullNav(to)))
    }

    /** Ten no-person bounces: the next fresh connection answering one is past the bound. */
    private fun Harness.fillNavLoads() {
        repeat(10) { i ->
            val n = sockets.size
            bounceOnce(if (i % 2 == 0) "/json/b" else "/json/a")
            assertEquals(n + 1, sockets.size)
            latest().open()
            latest().message(replace("json_x"))
        }
    }

    // --- R5: a navigate carries a reply ref ---

    @Test
    fun tagsANavigateWithAReplyRef() {
        val h = connected()
        h.client.navigate("/json/b?x=1")
        assertEquals("""["navigate",{"path":"/json/b","qs":"x=1"},1]""", h.latest().sent.last())
    }

    // --- R4: the reconnect dials the page on screen, path and query ---

    @Test
    fun doesNotMoveTheReconnectWhenANavigateIsSent() {
        val h = connected()
        h.client.navigate("/json/b?x=1")
        val sock = h.redial()
        assertEquals("/json/x", path(sock.url))
        assertNull(param(sock.url, "x"))
    }

    @Test
    fun movesTheReconnectWhenTheReplyPutThePageOnScreen() {
        val h = connected()
        h.client.navigate("/json/b?x=1")
        h.latest().message(replace("json_b", ref = h.latest().lastNavRef()))
        val sock = h.redial()
        assertEquals("/json/b", path(sock.url))
        assertEquals("1", param(sock.url, "x"))
    }

    @Test
    fun keepsTheLaunchQueryOnEveryReconnect() {
        val h = connected("/json/x?tab=b")
        assertEquals("/json/x", path(h.sockets[0].url))
        assertEquals("b", param(h.sockets[0].url, "tab"))
        val sock = h.redial()
        assertEquals("/json/x", path(sock.url))
        assertEquals("b", param(sock.url, "tab"))
    }

    @Test
    fun keepsTheReconnectFlagWhenTheQueryHoldsAHash() {
        val h = connected("/json/x?q=1#sec")
        assertEquals("1#sec", param(h.sockets[0].url, "q"))
        assertEquals("1", param(h.sockets[0].url, "_az_reconnect"))
        h.client.navigate("/json/b?q=1#sec")
        h.latest().message(replace("json_b", ref = h.latest().lastNavRef()))
        val sock = h.redial()
        assertEquals("/json/b", path(sock.url))
        assertEquals("1#sec", param(sock.url, "q"))
        assertEquals("1", param(sock.url, "_az_reconnect"))
    }

    @Test
    fun carriesAQueryWithSpacesAndNonAsciiValuesToTheReconnect() {
        val h = connected()
        h.client.navigate("/json/b?q=a b&n=café&p=a+b")
        h.latest().message(replace("json_b", ref = h.latest().lastNavRef()))
        val sock = h.redial()
        assertEquals("a b", param(sock.url, "q"))
        assertEquals("café", param(sock.url, "n"))
        assertEquals("a b", param(sock.url, "p"))
        assertEquals("1", param(sock.url, "_az_reconnect"))
    }

    @Test
    fun doesNotMoveTheReconnectWhenTheReplyNavigatesAgain() {
        val h = connected()
        h.client.navigate("/json/gated")
        h.latest().message(reply(h.latest().lastNavRef(), """[[10,"/json/login",{"replace":true}]]"""))
        val sock = h.redial()
        assertEquals("/json/x", path(sock.url))
        // The redirect's own navigate, lost with the socket, goes out after the mount.
        sock.message(replace("json_x"))
        assertEquals(listOf("/json/login"), sock.navPaths())
    }

    // --- R10: a fragment of the page on screen asks the server nothing ---

    @Test
    fun movesTheReconnectWhenTheReplyOnlyNavigatesToAFragmentOfThePage() {
        val h = connected()
        h.client.navigate("/json/b?x=1")
        h.latest().message(
            replace("json_b", ref = h.latest().lastNavRef(), effects = """[[10,"#bottom",{}]]"""),
        )
        // A fragment has nothing to ask the server: no frame goes out for it.
        assertEquals(1, h.latest().navs().size)
        assertEquals("/json/b", path(h.redial().url))
    }

    @Test
    fun sendsNoNavigateToAFragmentOfThePageOnScreen() {
        val h = connected("/json/x?tab=b")
        h.latest().message("""{"e":[[10,"#top",{}],[10,"/json/x?tab=b#top",{}],[10,"?tab=b#top",{}]]}""")
        assertEquals(emptyList<String>(), h.latest().navPaths())
        // A different query, or a full navigate, is no fragment of it.
        h.latest().message("""{"e":[[10,"/json/x?tab=c#top",{}]]}""")
        assertEquals(listOf("/json/x"), h.latest().navPaths())
    }

    @Test
    fun tellsAFragmentOfThePageFromAnotherPage() {
        val page = pageUrl("/json/b", "x=1")
        assertTrue(fragmentOf("#a", page))
        assertTrue(fragmentOf("/json/b?x=1#a", page))
        assertTrue(fragmentOf("#", page))
        assertFalse(fragmentOf("/json/b?x=2#a", page))
        assertFalse(fragmentOf("/json/b#a", page))
        assertFalse(fragmentOf("/json/b?x=1", page))
        assertFalse(fragmentOf("/json/c#a", page))
        // An empty query is not an absent one.
        assertTrue(fragmentOf("/json/c#a", pageUrl("/json/c", "")))
        assertFalse(fragmentOf("/json/c?#a", pageUrl("/json/c", "")))
        assertTrue(fragmentOf("/json/c?#a", pageUrl("/json/c", "").plus("?")))
        // A query-only reference keeps the page's path (RFC 3986, as the JS URL).
        assertTrue(fragmentOf("?q=1#x", pageUrl("/a", "q=1")))
        assertFalse(fragmentOf("?q=2#x", pageUrl("/a", "q=1")))
        assertFalse(fragmentOf("?#x", pageUrl("/a", "")))
        // A page whose path needs encoding still resolves.
        assertTrue(fragmentOf("#x", pageUrl("/a b", "")))
        assertTrue(fragmentOf("/a%20b#x", pageUrl("/a b", "")))
        assertFalse(fragmentOf("/a#x", pageUrl("/a b", "")))
    }

    // --- R6: a navigate a down socket cannot carry is held for the reconnect ---

    @Test
    fun sendsANavigateWhoseReplyACloseLostAgainAfterTheReconnectMounts() {
        val h = connected()
        h.client.navigate("/json/b")
        val sock = h.redial()
        assertEquals(emptyList<String>(), sock.navPaths())
        sock.message(replace("json_x"))
        assertEquals(listOf("/json/b"), sock.navPaths())
    }

    @Test
    fun holdsANavigateIssuedWhileDownTheLastOneWinningForTheReconnect() {
        val h = connected()
        h.latest().fail()
        h.client.navigate("/json/a")
        h.client.navigate("/json/b")
        h.sched.advance(15_000)
        val sock = h.latest()
        sock.open()
        assertEquals("/json/x", path(sock.url))
        sock.message(replace("json_x"))
        assertEquals(listOf("/json/b"), sock.navPaths())
        assertEquals("""["navigate",{"path":"/json/b","qs":""},1]""", sock.sent.last())
    }

    @Test
    fun dropsAPendingNavigateNamingThePageOnScreen() {
        val h = connected()
        h.latest().fail()
        h.client.navigate("/json/x")
        // Nothing goes out on the dead socket.
        assertEquals(emptyList<String>(), h.sockets[0].navPaths())
        h.sched.advance(15_000)
        h.latest().open()
        h.latest().message(replace("json_x"))
        assertEquals(emptyList<String>(), h.latest().navs())
    }

    @Test
    fun dropsAPendingNavigateWhenOneToThePageOnScreenFollowsIt() {
        val h = connected()
        h.latest().fail()
        h.client.navigate("/json/b")
        h.client.navigate("/json/x")
        assertEquals(emptyList<String>(), h.sockets[0].navPaths())
        h.failNextAttempt()
        assertEquals("/json/x", path(h.latest().url))
        // No fresh connect: nothing was pending.
        assertEquals(2, h.sockets.size)
        h.sched.advance(15_000)
        h.latest().open()
        h.latest().message(replace("json_x"))
        assertEquals(emptyList<String>(), h.latest().navs())
    }

    @Test
    fun sendsAgainANavigateACrashLostOnceThePageOnScreenIsBack() {
        for (code in listOf(4500, 4501)) {
            val h = connected()
            h.client.navigate("/json/b")
            val sock = h.redial(code)
            assertEquals("/json/x", path(sock.url))
            sock.message(replace("json_x"))
            assertEquals(listOf("/json/b"), sock.navPaths())
        }
    }

    @Test
    fun sendsNotAgainANavigateToThePageOnScreenACloseLost() {
        val h = connected()
        h.client.navigate("/json/x")
        assertEquals(listOf("/json/x"), h.latest().navPaths())
        // The reply is lost; the reconnect mounts that very page.
        val sock = h.redial()
        sock.message(replace("json_x"))
        assertEquals(emptyList<String>(), sock.navs())
    }

    // --- R7: when no socket is coming, a pending navigate connects fresh ---

    @Test
    fun connectsFreshToAPendingNavigateAfterADeliberateEnd() {
        val h = connected()
        h.client.navigate("/json/b?x=1")
        h.latest().close(1000)
        assertEquals(2, h.sockets.size)
        assertEquals("/json/b", path(h.latest().url))
        assertEquals("1", param(h.latest().url, "x"))
    }

    @Test
    fun connectsFreshToANavigateIssuedAfterADeliberateEnd() {
        val h = connected()
        h.latest().close(1000)
        h.sched.advance(60_000)
        assertEquals(1, h.sockets.size)
        h.client.navigate("/json/b")
        assertEquals(2, h.sockets.size)
        assertEquals("/json/b", path(h.latest().url))
    }

    @Test
    fun connectsFreshToANavigateBeforeTheFirstMount() {
        for (failed in listOf(false, true)) {
            val h = Harness()
            h.client.connect()
            if (failed) h.latest().fail()
            h.client.navigate("/json/b")
            assertEquals(2, h.sockets.size)
            assertEquals("/json/b", path(h.latest().url))
            h.latest().open()
            h.latest().message(replace("json_b"))
            assertEquals(emptyList<String>(), h.latest().navs())
            assertEquals("json_b", h.client.root.value!!.viewId)
        }
    }

    @Test
    fun connectsFreshToANavigateIssuedWhileDownOnceALaterAttemptFails() {
        val h = connected()
        h.latest().fail()
        h.client.navigate("/json/b")
        // Nothing goes out on the dead socket.
        assertEquals(emptyList<String>(), h.sockets[0].navPaths())
        h.failNextAttempt()
        // The attempt that failed still dialed the page on screen ...
        assertEquals("/json/x", path(h.sockets[1].url))
        // ... and, no socket being about to carry it, a fresh connect to the
        // pending page follows at once, as the browser loads it.
        assertEquals(3, h.sockets.size)
        assertEquals("/json/b", path(h.latest().url))
    }

    @Test
    fun waitsWhileTheAttemptInFlightWhenTheNavigateWasIssuedFails() {
        val h = connected()
        h.latest().fail()
        h.sched.advance(15_000) // an attempt starts
        h.client.navigate("/json/b") // pended while it is in flight
        h.latest().fail() // it fails
        h.sched.advance(15_000)
        assertEquals("/json/x", path(h.latest().url))
        h.latest().fail() // one started after the pend fails
        assertEquals("/json/b", path(h.latest().url))
    }

    @Test
    fun connectsFreshToANavigateACloseLostOnlyOnceAnAttemptAtTheCapFails() {
        val h = connected()
        h.client.navigate("/json/b")
        h.latest().fail() // the reply is lost
        repeat(3) {
            h.failNextAttempt() // 1 s, 2 s, 5 s
            assertEquals("/json/x", path(h.latest().url))
        }
        h.failNextAttempt() // at the 10 s cap
        assertEquals("/json/b", path(h.latest().url))
    }

    @Test
    fun anAttemptThatOpensAndClosesBeforeItsMountConnectsNowhereFresh() {
        val h = connected()
        h.latest().fail()
        h.client.navigate("/json/b")
        h.sched.advance(15_000)
        h.latest().open()
        h.latest().fail()
        h.sched.advance(15_000)
        assertEquals("/json/x", path(h.latest().url))
        // Still pending: it goes out once a reconnect mounts.
        h.latest().open()
        h.latest().message(replace("json_x"))
        assertEquals(listOf("/json/b"), h.latest().navPaths())
    }

    @Test
    fun sendsNothingForANavigateIssuedAfterTheClientWasClosed() {
        val h = connected()
        h.client.close()
        h.latest().close(1000)
        h.client.navigate("/json/b")
        h.sched.advance(60_000)
        assertEquals(1, h.sockets.size)
        assertEquals(emptyList<String>(), h.latest().navPaths())
    }

    // --- a close the server starts is handled once, with its own code ---

    @Test
    fun aDeliberateEndTheServerStartsIsEchoedAndEndsTheSession() {
        val h = connected()
        val sock = h.latest()
        sock.close(1000)
        assertEquals(1000, sock.closedWith)
        assertEquals(ConnStatus.DISCONNECTED, h.client.status.value)
        h.sched.advance(60_000)
        assertEquals(1, h.sockets.size)
    }

    @Test
    fun aCloseTheServerStartsWithNoCodeIsEchoedWith1000AndReconnects() {
        val h = connected()
        val sock = h.latest()
        sock.close(1005)
        assertEquals(1000, sock.closedWith)
        h.sched.advance(1_200)
        assertEquals(2, h.sockets.size)
    }

    /** Backed off to the cap (three failed attempts), then a socket that opens and mounts. */
    private fun backedOff(): Harness {
        val h = connected()
        h.latest().fail()
        h.failNextAttempt() // 1 s
        h.failNextAttempt() // 2 s
        h.sched.advance(15_000) // 5 s
        h.latest().open()
        h.latest().message(replace("json_x"))
        return h
    }

    @Test
    fun aCrashTheServerStartsRightAfterTheMountKeepsBackingOff() {
        for (code in listOf(4500, 4501)) {
            val h = backedOff()
            val n = h.sockets.size
            h.latest().close(code)
            h.sched.advance(7_999)
            assertEquals(n, h.sockets.size)
            h.sched.advance(4_002)
            assertEquals(n + 1, h.sockets.size)
        }
    }

    @Test
    fun aCrashTheServerStartsLongAfterTheMountResetsTheBackoff() {
        val h = backedOff()
        val n = h.sockets.size
        h.sched.advance(10_000)
        h.latest().close(4500)
        h.sched.advance(1_200)
        assertEquals(n + 1, h.sockets.size)
    }

    @Test
    fun aCloseOkHttpReportsTwiceIsHandledOnce() {
        val h = connected()
        val sock = h.latest()
        sock.close(4500) // onClosing, then onClosed after the echo
        sock.fail() // and a failure after it
        h.sched.advance(15_000)
        assertEquals(2, h.sockets.size)
    }

    @Test
    fun ignoresAnOpenAndFramesAlreadyQueuedWhenTheClientWasClosed() {
        val h = Harness()
        h.client.connect()
        h.client.close()
        h.latest().open()
        h.latest().message(replace("json_x"))
        h.sched.advance(60_000)
        // No announcement, no heartbeat, no view.
        assertEquals(emptyList<String>(), h.latest().sent)
        assertNull(h.client.root.value)
    }

    // --- R8: newer wins; only a bare navigate is a navigation ---

    @Test
    fun runsNoNavigationAReplyToAnOlderNavigateCarries() {
        val h = connected()
        h.client.navigate("/json/b")
        h.client.navigate("/json/c")
        val sock = h.latest()
        val b = sock.navs()[0][2].jsonPrimitive.content.toInt()
        sock.message(reply(b, fullNav("/json/b")))
        sock.message(reply(b + 1, """[[10,"/json/login",{}]]"""))
        // The stale full navigate did not replace the socket; the newer reply's
        // redirect went out on it.
        assertEquals(1, h.sockets.size)
        assertEquals(listOf("/json/b", "/json/c", "/json/login"), sock.navPaths())
    }

    @Test
    fun connectsFreshToThePageOfANavigateTheServerAnsweredWithAFullNavigate() {
        val h = connected()
        h.client.navigate("/json/b")
        val sock = h.latest()
        sock.message(reply(sock.lastNavRef(), fullNav("/json/b")))
        assertEquals(2, h.sockets.size)
        assertEquals(1000, sock.closedWith)
        assertEquals("/json/b", path(h.latest().url))
        // The old socket's close is detached: nothing is sent again.
        sock.close(4500)
        h.latest().open()
        h.latest().message(replace("json_b"))
        assertEquals(emptyList<String>(), h.latest().navs())
    }

    @Test
    fun movesTheReconnectWhenTheReplyCarriesANavigationItSkips() {
        for (effect in listOf(
            """[20,{},[10,"/json/c",{}]]""",
            """[20,{},[[10,"/json/c",{}]]]""",
            """[24,"/json/c",{}]""",
        )) {
            val h = connected()
            h.client.navigate("/json/b")
            h.latest().message(replace("json_b", ref = h.latest().lastNavRef(), effects = "[$effect]"))
            assertEquals("json_b", h.client.root.value!!.viewId)
            assertEquals(listOf("/json/b"), h.latest().navPaths())
            assertEquals("/json/b", path(h.redial().url))
        }
    }

    // --- R11: fresh connections answering no-person navigates are bounded ---

    @Test
    fun boundsTheFreshConnectionsAnsweringNavigatesIssuedWithNoPersonActing() {
        val h = connected()
        h.fillNavLoads()
        val n = h.sockets.size
        h.bounceOnce("/json/a")
        assertEquals(n, h.sockets.size)
        h.sched.advance(29_999)
        assertEquals(n, h.sockets.size)
        h.sched.advance(1)
        assertEquals(n + 1, h.sockets.size)
        h.latest().open()
        h.latest().message(replace("json_x"))
        // Still slow: the next comes right after.
        h.bounceOnce("/json/b")
        assertEquals(n + 1, h.sockets.size)
    }

    @Test
    fun theSlowStateOutlastsTheWindowUntilAQuietSpellPasses() {
        val h = connected()
        h.fillNavLoads()
        h.sched.advance(280_000)
        val n = h.sockets.size
        h.bounceOnce("/json/a") // past the bound: slow
        h.sched.advance(30_000)
        assertEquals(n + 1, h.sockets.size)
        h.latest().open()
        h.latest().message(replace("json_x"))
        // The ten have aged out of the window, but the last one was slow and is
        // recent: the next still waits.
        h.bounceOnce("/json/b")
        assertEquals(n + 1, h.sockets.size)
        h.sched.advance(30_000)
        assertEquals(n + 2, h.sockets.size)
    }

    @Test
    fun neverBoundsAFullNavigateAnsweringANavigateTheUserIssued() {
        val h = connected()
        repeat(20) {
            val n = h.sockets.size
            h.client.noteUserInput() // a person's touch
            h.client.navigate("/json/b")
            val sock = h.latest()
            sock.message(reply(sock.lastNavRef(), fullNav("/json/b")))
            assertEquals(n + 1, h.sockets.size)
            h.latest().open()
            h.latest().message(replace("json_x"))
        }
    }

    @Test
    fun aTapIsAPersonsTouchItsNavigateIsNeverBounded() {
        val h = connected()
        h.fillNavLoads()
        val button = Node("Button", "B-0").apply {
            props["on_tap"] = Json.parseToJsonElement("""[10,"/json/b",{}]""")
        }
        h.client.tap(button)
        val sock = h.latest()
        val n = h.sockets.size
        sock.message(reply(sock.lastNavRef(), fullNav("/json/b")))
        assertEquals(n + 1, h.sockets.size)
    }

    @Test
    fun aBareAppNavigateIsNoPersonTheLoopStaysBounded() {
        val h = connected()
        h.fillNavLoads()
        val n = h.sockets.size
        h.client.navigate("/json/b") // the app's own, not a person's
        val sock = h.latest()
        sock.message(reply(sock.lastNavRef(), fullNav("/json/b")))
        assertEquals(n, h.sockets.size)
    }

    @Test
    fun aMountClearsTheInputAViewNavigatingOnItsOwnIsBoundedAgain() {
        val h = connected()
        h.fillNavLoads()
        h.client.noteUserInput()
        h.latest().message(replace("json_x")) // a new view, no input since
        val n = h.sockets.size
        h.bounceOnce("/json/b")
        assertEquals(n, h.sockets.size)
    }

    @Test
    fun aPersonsNavigateDuringADelayedFreshConnectionConnectsToTheirPage() {
        val h = connected()
        h.fillNavLoads()
        val n = h.sockets.size
        h.bounceOnce("/json/b")
        assertEquals(n, h.sockets.size)
        h.client.noteUserInput()
        h.client.navigate("/json/c")
        // At once, straight to their page: not the loop's.
        assertEquals(n + 1, h.sockets.size)
        assertEquals("/json/c", path(h.latest().url))
        h.latest().open()
        h.latest().message(replace("json_c"))
        assertEquals(emptyList<String>(), h.latest().navs())
        // The delayed one is gone.
        h.sched.advance(29_000)
        assertEquals(n + 1, h.sockets.size)
    }

    @Test
    fun anAppNavigateDuringADelayedFreshConnectionWaitsItOut() {
        val h = connected()
        h.fillNavLoads()
        val n = h.sockets.size
        h.bounceOnce("/json/b")
        h.client.navigate("/json/c") // the app's own, no person
        assertEquals(n, h.sockets.size)
        h.sched.advance(30_000)
        assertEquals(n + 1, h.sockets.size)
        assertEquals("/json/b", path(h.latest().url))
    }

    @Test
    fun closeCancelsADelayedFreshConnection() {
        val h = connected()
        h.fillNavLoads()
        val n = h.sockets.size
        h.bounceOnce("/json/b")
        h.client.close()
        h.sched.advance(60_000)
        assertEquals(n, h.sockets.size)
    }

    // A close ends that session, not the client: connecting again opens one
    // whose open and frames count, while the closed socket's still do not.
    @Test
    fun connectAfterCloseStartsANewSession() {
        val h = connected()
        val old = h.latest()
        h.client.close()
        h.client.connect()
        assertEquals(2, h.sockets.size)
        val sock = h.latest()
        sock.open()
        assertEquals(1, sock.sent.count { it.startsWith("[\"cached_fps\"") })
        sock.message(replace("json_b"))
        assertEquals("json_b", h.client.root.value!!.viewId)
        old.message(replace("json_old"))
        assertEquals("json_b", h.client.root.value!!.viewId)
    }
}
