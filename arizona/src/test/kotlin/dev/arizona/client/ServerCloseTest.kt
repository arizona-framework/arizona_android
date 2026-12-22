package dev.arizona.client

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A close the server starts, over a real OkHttp socket: OkHttp reports it only
 * through onClosing, and calls onClosed only once the client has sent its own
 * close frame. The server here is a bare WebSocket over a loopback socket, just
 * enough to complete the handshake, read the client's frames and close.
 *
 * Run with ./gradlew :arizona:testDebugUnitTest
 */
class ServerCloseTest {
    /** Runs posted tasks at once, on the caller's thread; records delayed ones. */
    private class RecordingScheduler : Scheduler {
        val delays = java.util.Collections.synchronizedList(mutableListOf<Long>())

        override fun now() = System.currentTimeMillis()

        @Synchronized
        override fun post(task: () -> Unit) = task()

        override fun postDelayed(delayMs: Long, task: () -> Unit): Any = Any().also { delays += delayMs }

        override fun cancel(token: Any) {}

        /** The reconnect timers started: every delayed task but the 30 s heartbeat. */
        fun reconnects() = synchronized(delays) { delays.filter { it < 30_000 } }
    }

    private class Peer(private val socket: Socket) {
        private val input = DataInputStream(socket.getInputStream())
        private val output: OutputStream = socket.getOutputStream()

        init {
            socket.soTimeout = 5_000
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.readUnsignedByte().toChar())
            val key = head.lines().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                .substringAfter(':').trim()
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            )
            output.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
            )
            output.flush()
        }

        /** The next frame from the client (always masked): its opcode and payload. */
        fun frame(): Pair<Int, ByteArray> {
            val b0 = input.readUnsignedByte()
            var len = input.readUnsignedByte() and 0x7f
            if (len == 126) len = input.readUnsignedShort()
            check(len < 127) { "frame too large for this test" }
            val mask = ByteArray(4).also(input::readFully)
            val payload = ByteArray(len).also(input::readFully)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            return (b0 and 0x0f) to payload
        }

        /** The code of the client's close frame, skipping the frames before it. */
        fun closeCode(): Int {
            while (true) {
                val (op, payload) = frame()
                if (op == 0x8) return ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff)
            }
        }

        fun close(code: Int) {
            output.write(byteArrayOf(0x88.toByte(), 2, (code shr 8).toByte(), code.toByte()))
            output.flush()
        }
    }

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sched = RecordingScheduler()
    private val client = AzClient("http://127.0.0.1:${server.localPort}", "/native/x").also {
        it.scheduler = sched
    }

    @After
    fun tearDown() {
        client.close()
        server.close()
    }

    /** Connected: the handshake done and the client's open frame read. */
    private fun connected(): Peer {
        client.connect()
        val peer = Peer(server.accept())
        assertEquals(1, peer.frame().first) // the cached_fps announcement
        return peer
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    @Test
    fun aCrashCloseTheServerStartsIsEchoedAndReconnects() {
        val peer = connected()
        peer.close(4500)
        assertEquals(1000, peer.closeCode())
        waitFor("a reconnect") { sched.reconnects().size == 1 }
        assertEquals(ConnStatus.DISCONNECTED, client.status.value)
        Thread.sleep(200) // onClosed follows the echo: it must not be handled again
        assertEquals(1, sched.reconnects().size)
    }

    @Test
    fun aDeliberateEndTheServerStartsIsEchoedAndReconnectsNot() {
        val peer = connected()
        peer.close(1000)
        assertEquals(1000, peer.closeCode())
        waitFor("the close") { client.status.value == ConnStatus.DISCONNECTED }
        Thread.sleep(200) // onClosed follows the echo: it must not be handled again
        assertEquals(emptyList<Long>(), sched.reconnects())
    }
}
