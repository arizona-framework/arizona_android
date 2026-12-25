package dev.arizona.client

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Connection state, surfaced as Compose state so the UI can show a placeholder. */
enum class ConnStatus { CONNECTING, CONNECTED, DISCONNECTED }

/**
 * Reconnect backoff: step delays (ms) by attempt, capped at 10s, with ±20%
 * jitter. Mirrors assets/js/arizona-core.js (and e2e/utils/json_client.js).
 * Pure -> JVM-testable without an emulator.
 */
fun backoffDelayMs(attempt: Int): Long {
    val delays = longArrayOf(1000, 2000, 5000, 10000)
    val base = if (attempt < delays.size) delays[attempt] else 10000L
    return Math.round(base * (0.8 + Math.random() * 0.4))
}

// Heartbeat (mirror assets/js/arizona-worker.js): ping "0" every 30s, pong "1";
// a pong still pending at the next tick means the socket is silently dead.
private const val SYS_PING = "0"
private const val SYS_PONG = "1"
private const val HEARTBEAT_MS = 30_000L
private const val TAG = "AzClient"

// The first reconnect attempt index whose backoff delay is the cap (10 s).
private const val BACKOFF_CAP_ATTEMPT = 3

// The fresh connections that answer navigates issued with no user input are
// bounded (mirrors navLoadDelay in assets/js/arizona-connection.js): past
// NAV_LOAD_MAX within NAV_LOAD_WINDOW each waits NAV_LOAD_FAILSAFE, and that slow
// state sticks until NAV_LOAD_QUIET passes with none. Two pages whose navigates
// fail over the socket but mount fresh, each navigating to the other on connect,
// would otherwise reconnect to each other as fast as the server answers.
private const val NAV_LOAD_WINDOW = 300_000L
private const val NAV_LOAD_MAX = 10
private const val NAV_LOAD_FAILSAFE = 30_000L
private const val NAV_LOAD_QUIET = 30_000L

/**
 * Where the client's callbacks and timers run: the main looper in the app. A
 * seam so the JVM tests can drive the reconnect paths on a virtual clock (the
 * android.jar stubs make a real Handler a no-op there).
 */
internal interface Scheduler {
    fun now(): Long

    fun post(task: () -> Unit)

    /** Run [task] after [delayMs]; the returned token cancels it. */
    fun postDelayed(delayMs: Long, task: () -> Unit): Any

    fun cancel(token: Any)
}

private class MainScheduler : Scheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun now(): Long = System.currentTimeMillis()

    override fun post(task: () -> Unit) {
        handler.post(task)
    }

    override fun postDelayed(delayMs: Long, task: () -> Unit): Any {
        val r = Runnable(task)
        handler.postDelayed(r, delayMs)
        return r
    }

    override fun cancel(token: Any) {
        handler.removeCallbacks(token as Runnable)
    }
}

// A navigate sent on the open socket, owed a reply. `acted`: the view had user
// input when it was issued (see `userActed`).
private class OwedNav(val path: String, val qs: String, val acted: Boolean)

// The navigation a down socket could not carry: issued while down, or owed a
// reply a close lost (`lost`). `dials` is the connect attempts started when it
// was pended.
private class PendingNav(
    val path: String,
    val qs: String,
    val dials: Int,
    val lost: Boolean,
    val acted: Boolean,
) {
    val target: String get() = if (qs.isEmpty()) path else "$path?$qs"
}

// A fresh connection answering a navigate issued with no user input.
private class NavLoad(val t: Long, val slow: Boolean)

/**
 * Connects to an Arizona server's WebSocket and renders its `?json` view.
 *
 * Native has no SSR page, so we connect with `_az_reconnect=1` to make the live
 * process emit its `mount_and_render` output as the first `OP_REPLACE`. Incoming
 * ops mutate the [root] node tree (Compose snapshot state) on the main thread,
 * driving recomposition. Mirrors e2e/utils/json_client.js.
 */
class AzClient(baseUrl: String, path: String) {
    private val wsBase = baseUrl.replaceFirst("http", "ws") + "/ws"

    // The page on screen, the path and query as a navigate asked for them (as
    // written, the way the web client keeps `_shownPath`/`_shownQs`).
    private var shownPath = path.split("?", limit = 2)[0]
    private var shownQs = path.split("?", limit = 2).getOrElse(1) { "" }

    // The reconnect URL: the page on screen, path and query. It moves only when a
    // navigate's reply arrives that put its page on screen (see [dialPage]), never
    // when a navigate is sent: a navigate the server refuses or redirects must not
    // leave the reconnect dialing a page that was never shown.
    private var wsUrl = reconnectUrl(wsBase, path)

    /** The current root widget node; `null` until the first frame arrives. */
    val root: MutableState<Node?> = mutableStateOf(null)

    /** Connection state, for a "connecting"/"no connection" UI placeholder. */
    val status: MutableState<ConnStatus> = mutableStateOf(ConnStatus.CONNECTING)

    private val cache = FingerprintCache()
    private val interleaver = Interleaver(cache)

    // viewId -> (az -> node). Per-view so two instances of the same stateful
    // child (which share a fingerprint's az values) don't collide.
    @VisibleForTesting
    internal val views = HashMap<String, MutableMap<String, Node>>()
    // Where callbacks and timers run (the main looper); replaced by the JVM tests.
    @VisibleForTesting
    internal var scheduler: Scheduler = MainScheduler()
    private val http by lazy { OkHttpClient() }

    // Opens a socket to a URL, reporting to the listener; replaced by the JVM
    // tests with a fake transport.
    @VisibleForTesting
    internal var dialer: (String, WebSocketListener) -> WebSocket = { url, listener ->
        http.newWebSocket(Request.Builder().url(url).build(), listener)
    }

    // Settable by tests so a JVM test can assert on what the client TRANSMITS
    // (a frame's effects, as opposed to the open handshake [handleOpen] covers).
    @VisibleForTesting
    internal var ws: WebSocket? = null
    private var viewId: String? = null

    // Reconnect bookkeeping. `closing` (set on an intentional close) suppresses
    // reconnect; `reconnectAttempt` indexes the backoff and is touched only on
    // the main thread (reset on a healthy frame, bumped when scheduling).
    @Volatile
    private var closing = false
    private var reconnectAttempt = 0
    private var reconnectTimer: Any? = null

    // When the open socket's view last mounted (an OP_REPLACE), or null before it
    // has: only a working session resets the backoff (see [resetsBackoff]).
    @VisibleForTesting
    internal var mountedAt: Long? = null

    // Reconnect to the page on screen (mirrors the web client). `live`: the
    // current socket is open. `mountProof`: its first mount has not arrived yet.
    // `ended`: the last socket closed with a deliberate end (1000), so no reconnect
    // is coming. `navOwed` holds the navigates sent on the open socket by reply
    // ref; `pendingNav` is the one a down socket could not carry -- issued while
    // down, or owed a reply a close lost -- sent once the reconnect's OP_REPLACE has
    // put the page on screen back.
    private var live = false
    private var mountProof = false
    private var ended = false
    private var nextRef = 1
    private val navOwed = LinkedHashMap<Int, OwedNav>()
    private var pendingNav: PendingNav? = null

    // The reply ref of the last navigate sent: a reply to an older one runs no
    // navigation (newer wins).
    private var lastNavRef: Int? = null

    // Connect attempts started so far, and whether the last one was scheduled at
    // the backoff's cap: a pending navigation records the count when pended, and
    // once an attempt started after it fails without opening, no socket is about to
    // carry it, so it connects fresh to its page -- one a close lost only once an
    // attempt at the cap fails, so a restart has time to come back.
    private var dials = 0
    private var dialCapped = false
    private var nextCapped = false

    // While a server frame's effects run: what they send is no user input.
    private var inFrame = false

    // A person acted on the view on screen since it mounted: the UI layer called
    // [noteUserInput] from a real touch or key handler ([tap] does). A bare app
    // [navigate]/[pushEvent] is no person. Set to the issuing navigate's own
    // `acted` when its reply mounts the view, cleared at any other mount.
    private var userActed = false

    // While the effects of the reply to a navigate issued with no input run.
    private var answeringNav = false

    // The fresh connection of a bounded full navigate is waiting its delay.
    private var delayedReopen = false

    // The fresh connections answering navigates issued with no input.
    private var navLoads: List<NavLoad> = emptyList()

    // Heartbeat state, touched only on the main thread (like reconnectAttempt).
    // A self-rescheduling task is the Handler equivalent of setInterval.
    private var heartbeatPending = false
    private var heartbeatTimer: Any? = null

    private fun heartbeatTick() {
        heartbeatTimer = null
        val sock = ws ?: return
        if (heartbeatPending) {
            sock.cancel() // missed pong -> drop -> reconnect via onFailure
            return
        }
        heartbeatPending = true
        sock.send(SYS_PING)
        heartbeatTimer = scheduler.postDelayed(HEARTBEAT_MS, ::heartbeatTick)
    }

    // A connect after [close] starts a new session: the closed socket's own
    // callbacks are still dropped, as they no longer belong to the current one.
    fun connect() {
        closing = false
        open()
    }

    // Open (or reopen) the socket -- the initial connect and each reconnect, which
    // re-mounts via _az_reconnect=1 and re-applies the OP_REPLACE the server sends.
    private fun open() {
        status.value = ConnStatus.CONNECTING
        mountedAt = null
        ended = false
        dials++
        dialCapped = nextCapped
        ws = dialer(
            wsUrl,
            object : WebSocketListener() {
                // This socket's close was handled: OkHttp may report one close
                // twice (onClosing, then onClosed once our echo is written, or
                // onFailure if writing it fails). Touched on main only.
                private var closeHandled = false

                // Every callback runs on main, where it is dropped unless it
                // belongs to the current socket: a socket `reload` retired still
                // reports its frames and its close. An open or frame already
                // queued when [close] ran is dropped too: it would restart the
                // heartbeat on a client that is done.
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // On main so the fingerprint cache is only ever read/written
                    // from one thread (the op applier owns it).
                    scheduler.post { if (webSocket === ws && !closing) handleOpen(webSocket::send) }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    scheduler.post { if (webSocket === ws && !closing) handleText(text) }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    // A failure is an abrupt drop (no close code): treat as non-1000.
                    onClose(webSocket, 1006)
                }

                // A close the server starts reaches only here: OkHttp calls
                // onClosed only once our own close frame is written, so without
                // the echo the socket would sit half-closed until the heartbeat
                // dropped it as 1006, losing the server's code. Echo 1000, not
                // [code]: a received 1005 (no code) is not one a frame may carry.
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    onClose(webSocket, code)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onClose(webSocket, code)
                }

                // Flip to DISCONNECTED and, unless we closed on purpose
                // (`closing`) or it was a normal close (1000), reopen with backoff.
                // On main, so reconnectAttempt is touched from one thread only.
                private fun onClose(webSocket: WebSocket, code: Int) {
                    scheduler.post {
                        if (webSocket === ws && !closeHandled) {
                            closeHandled = true
                            handleClose(code)
                        }
                    }
                }
            },
        )
    }

    /**
     * Apply one received text frame. Synchronous and UI-agnostic (Compose state
     * writes aside), so the JVM unit tests drive it directly -- it is the unit of
     * behavior the socket callbacks marshal onto the main thread. Mirrors iOS's
     * `handleText`.
     */
    @VisibleForTesting
    internal fun handleText(text: String) {
        heartbeatPending = false // any frame -> socket live
        if (text == SYS_PONG) return // pong
        // A frame that will not parse is the same class of problem as an op that
        // will not apply: it is the server's output, not the user's, and dropping
        // it must cost one frame rather than the process. This runs on the main
        // looper, where an escaping exception is not merely a lost frame -- it is
        // the app dying.
        val msg = try {
            Json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            Log.w(TAG, "unparseable frame; skipping", e)
            return
        }
        val ops = msg["o"] as? JsonArray
        val allEffects = msg["e"] as? JsonArray
        // An OP_REPLACE is a mount: the reconnect's first render, or a
        // navigate's new view.
        val mounted =
            ops?.any { (it as? JsonArray)?.getOrNull(0)?.jsonPrimitive?.intOrNull == Op.REPLACE } == true
        val ref = (msg["r"] as? JsonPrimitive)?.intOrNull
        val nav = ref?.let { navOwed[it] }
        if (mounted) {
            mountedAt = scheduler.now()
            // A navigate reply's mount keeps its navigate's input.
            userActed = nav?.acted == true
        }
        // Newer wins: the reply to an older navigate than the last one sent runs
        // no navigation.
        val effects =
            if (nav != null && ref != lastNavRef) allEffects?.filterNot(::isNavigation) else allEffects
        if (nav != null) {
            navOwed.remove(ref)
            // A navigate's reply that put its page on screen moves the reconnect
            // there; one that navigates again moves nothing.
            if (!navigates(allEffects, pageUrl(nav.path, nav.qs))) dialPage(nav.path, nav.qs)
        }
        if (ops != null) {
            applyOps(ops)
            status.value = ConnStatus.CONNECTED
        }
        // Handler-returned effects: dispatch the portable ones, skip web-only
        // effects (set_title, dispatch_event, ...). Isolated per effect, like the
        // ops -- a malformed command must cost that command.
        inFrame = true
        answeringNav = nav != null && !nav.acted
        try {
            effects?.forEach(::runEffectSafe)
        } finally {
            inFrame = false
            answeringNav = false
        }
        // The socket's first mount put the page on screen back: send the
        // navigation it could not carry.
        if (mounted && mountProof) {
            mountProof = false
            replayPendingNav()
        }
    }

    // The server's "e" entries are wire input arriving asynchronously, so one
    // malformed command must cost that command, not the process. A tap keeps the
    // strict, throwing path: it is a synchronous call on the caller's stack and the
    // throw is the development signal that a template built a bad command.
    private fun runEffectSafe(cmd: JsonElement) {
        try {
            runEffect(cmd.jsonArray, strict = false)
        } catch (e: Exception) {
            Log.w(TAG, "effect $cmd failed; skipping", e)
        }
    }

    /**
     * The socket-open handshake, as one testable unit: announce, then arm the
     * heartbeat. [send] is the socket's send function -- taking it as a parameter
     * is what lets a JVM test assert on what is actually TRANSMITTED rather than
     * on what [cachedFpsFrame] returns, so the wiring between the two cannot
     * silently revert to announcing an empty list.
     */
    @VisibleForTesting
    internal fun handleOpen(send: (String) -> Unit) {
        live = true
        mountProof = true
        send(cachedFpsFrame())
        startHeartbeat()
    }

    /**
     * The `["cached_fps", [...]]` announcement: the fingerprints this client holds
     * statics for, so the server can omit them from what it renders next (a
     * reconnect mounts a fresh live process with an empty sent set, so without the
     * announcement every reconnect re-ships every template's statics). Native
     * deliberately does NOT pass `_az_fps_follow`: the server keeps the immediate
     * resync, and this seeds the process for the frames after it.
     */
    private fun cachedFpsFrame(): String =
        buildJsonArray {
            add("cached_fps")
            add(buildJsonArray { cache.announce().forEach { add(it) } })
        }.toString()

    // The current socket closed: reopen with backoff, re-mounting via
    // _az_reconnect=1, unless the close ends the session. Mirrors the JS reference
    // client's onclose.
    private fun handleClose(code: Int) {
        stopHeartbeat() // the old socket is dead; the new one restarts it
        status.value = ConnStatus.DISCONNECTED
        // An attempt that never opened.
        val failedAttempt = !live
        live = false
        mountProof = false
        // The last navigate owed a reply becomes the pending one, whatever the
        // close: the server answers a navigate it could not complete with a full
        // navigate, so one still owed is not one it failed (one whose reply this
        // client lost may run again: a navigation must be idempotent).
        val last = navOwed.values.lastOrNull()
        navOwed.clear()
        if (last != null) pendingNav = PendingNav(last.path, last.qs, dials, lost = true, acted = last.acted)
        if (closing) {
            pendingNav = null
            return
        }
        // No reconnect follows a deliberate end (1000): a pending navigation
        // connects fresh to its page, as the browser loads it.
        if (code == 1000) {
            val pending = pendingNav
            pendingNav = null
            if (pending != null) reload(pending.target) else ended = true
            return
        }
        val pending = pendingNav
        if (failedAttempt && pending != null && dials > pending.dials && (!pending.lost || dialCapped)) {
            reload(pending.target)
            return
        }
        if (resetsBackoff(code, mountedAt, scheduler.now())) reconnectAttempt = 0
        nextCapped = reconnectAttempt >= BACKOFF_CAP_ATTEMPT
        reconnectTimer = scheduler.postDelayed(backoffDelayMs(reconnectAttempt++)) {
            reconnectTimer = null
            if (!closing) open()
        }
    }

    // Ping every 30s; a pong still pending at the next tick means the socket is
    // silently dead. Idempotent -- drops any prior loop before starting one.
    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeatTimer = scheduler.postDelayed(HEARTBEAT_MS, ::heartbeatTick)
    }

    private fun stopHeartbeat() {
        heartbeatTimer?.let(scheduler::cancel)
        heartbeatTimer = null
        heartbeatPending = false
    }

    fun close() {
        closing = true
        stopHeartbeat()
        reconnectTimer?.let(scheduler::cancel)
        reconnectTimer = null
        delayedReopen = false
        ws?.close(1000, null)
    }

    /** Abruptly drop the socket (like a network failure) to exercise reconnect. */
    @VisibleForTesting
    fun forceDrop() {
        ws?.cancel()
    }

    /**
     * A person acted: the UI layer calls this from a real touch or key handler
     * ([tap] does). A navigate issued with no input since the view mounted (one a
     * view makes on connect) is what a reconnect loop is made of, so the fresh
     * connections answering those are bounded; one answering a person's input is
     * theirs and never waits.
     */
    fun noteUserInput() {
        userActed = true
    }

    /** Fire the command read from a node's tap prop (e.g. `on_tap`), routing the
     *  event to the node's enclosing view (the root, or a stateful child). A prop
     *  that is not an array (a disabled command reads `false`) fires nothing. */
    fun tap(node: Node, prop: String = "on_tap") {
        (node.props[prop] as? JsonArray)?.let { cmds ->
            // A tap is a person's touch.
            noteUserInput()
            for (cmd in commands(cmds)) runEffect(cmd, strict = true, target = node.viewId)
        }
    }

    // Run one effect command (a tap prop or a server "e" entry). `strict` errors
    // on an unsupported command (taps); non-strict skips it (web-only effects in
    // the "e" stream don't apply to native). `target` (a tap's enclosing view id)
    // routes the event; the server's "e" effects pass none -> root.
    private fun runEffect(cmd: JsonArray, strict: Boolean, target: String? = null) {
        when (cmd[0].jsonPrimitive.int) {
            Effect.PUSH_EVENT ->
                pushEvent(
                    cmd[1].jsonPrimitive.content,
                    payload = cmd.getOrNull(2)?.jsonObject ?: JsonObject(emptyMap()),
                    target = target,
                )
            Effect.NAVIGATE -> {
                val url = cmd[1].jsonPrimitive.also { require(it.isString) { "malformed command: $cmd" } }.content
                val full = isFullNavigate(cmd)
                // A fragment of the page on screen has nothing to ask the server.
                if (!full && fragmentOf(url, shownUrl())) return
                if (full) reload(url) else navigate(url)
            }
            else -> if (strict) error("unsupported command: $cmd")
        }
    }

    /**
     * SPA navigate: transition to a new view on the same socket (the server's
     * handle_navigate re-mounts and replies with OP_REPLACE). Mirrors the browser
     * sending ['navigate', {path, qs}, ref]. While the socket is down it is not
     * sent: it becomes the pending navigation (the last one wins), sent once the
     * reconnect has put the page on screen back -- once a page has mounted and no
     * deliberate end (1000) stopped the reconnects: otherwise nothing proves a
     * socket will open again, so it connects fresh to its page, as the browser
     * loads it. After [close] nothing runs.
     */
    fun navigate(path: String) {
        // A person navigating does not wait out a bounded fresh connection, nor
        // land on the page it was for: it connects fresh to their page at once.
        if (!inFrame && userActed && delayedReopen) {
            reload(path)
            return
        }
        navigate(path, userActed)
    }

    // `acted`: the view had user input when it was issued (see `userActed`).
    private fun navigate(path: String, acted: Boolean) {
        val parts = path.split("?", limit = 2)
        val p = parts[0]
        val qs = parts.getOrElse(1) { "" }
        if (closing) return
        if (!live && (root.value == null || ended)) {
            reload(path)
            return
        }
        if (!live) {
            // One to the page on screen leaves nothing to carry: drop the pending one.
            pendingNav =
                if (shownUrl() == pageUrl(p, qs)) null
                else PendingNav(p, qs, dials, lost = false, acted = acted)
            return
        }
        val ref = nextRef++
        val frame = buildJsonArray {
            add("navigate")
            addJsonObject {
                put("path", JsonPrimitive(p))
                put("qs", JsonPrimitive(qs))
            }
            add(ref)
        }
        ws?.send(frame.toString())
        // Owed a reply, and it supersedes the pending one.
        lastNavRef = ref
        pendingNav = null
        navOwed[ref] = OwedNav(p, qs, acted)
    }

    // Send the pending navigation, unless it names the page on screen -- the one
    // the reconnect just mounted.
    private fun replayPendingNav() {
        val pending = pendingNav ?: return
        pendingNav = null
        if (shownUrl() == pageUrl(pending.path, pending.qs)) return
        navigate(pending.target, pending.acted)
    }

    // Record a fresh connection answering a navigate issued with no input, and
    // return how long it must wait: 0 within the bound, NAV_LOAD_FAILSAFE past it.
    private fun navLoadDelay(): Long {
        val now = scheduler.now()
        val recent = navLoads.filter { now - it.t < NAV_LOAD_WINDOW }
        val last = recent.maxByOrNull { it.t }
        val slow =
            recent.size >= NAV_LOAD_MAX || (last != null && last.slow && now - last.t < NAV_LOAD_QUIET)
        val delay = if (slow) NAV_LOAD_FAILSAFE else 0L
        navLoads = recent + NavLoad(now + delay, slow)
        return delay
    }

    // The page on screen, as a URL fragments resolve against.
    private fun shownUrl() = pageUrl(shownPath, shownQs)

    // Point the reconnect at the page on screen: the route in `_az_path`, the
    // query as plain params beside the framework ones (the way the browser
    // connect carries them).
    private fun dialPage(path: String, qs: String) {
        shownPath = path
        shownQs = qs
        wsUrl = reconnectUrl(wsBase, if (qs.isEmpty()) path else "$path?$qs")
    }

    /**
     * A `full` navigate: the server cannot serve `path` on this socket (a
     * middleware halt, different layouts, no live route). Sending the navigate
     * back would loop, so do what a browser's full page load does: drop this
     * socket and connect fresh to the path, running its upgrade middlewares and
     * mount anew. A refused upgrade then takes the normal backoff.
     */
    private fun reload(path: String) {
        if (closing) return
        val parts = path.split("?", limit = 2)
        dialPage(parts[0], parts.getOrElse(1) { "" })
        stopHeartbeat()
        val old = ws
        ws = null // retired first, so its close is ignored (see the listener)
        // A fresh page: nothing the old one owed or held back carries over.
        live = false
        mountProof = false
        navOwed.clear()
        pendingNav = null
        old?.close(1000, null)
        // One answering a navigate issued with no input is bounded.
        val delay = if (answeringNav) navLoadDelay() else 0L
        reconnectTimer?.let(scheduler::cancel)
        reconnectTimer = null
        delayedReopen = delay > 0
        if (delay == 0L) {
            open()
        } else {
            reconnectTimer = scheduler.postDelayed(delay) {
                reconnectTimer = null
                delayedReopen = false
                open()
            }
        }
    }

    // Send an event frame [ViewId, Event, Payload]. ViewId defaults to the root
    // view; a tap routes to the tapped node's enclosing view (so events reach a
    // stateful child). The payload is arbitrary JSON (matching the wire and the
    // JS reference client) -- handlers may expect numbers or arrays, not just
    // strings (e.g. a stream move's numeric pos).
    fun pushEvent(
        event: String,
        payload: JsonObject = JsonObject(emptyMap()),
        target: String? = null,
    ) {
        val vid = target ?: viewId ?: return
        val frame = buildJsonArray {
            add(vid)
            add(event)
            add(payload)
        }
        ws?.send(frame.toString())
    }

    private fun applyOps(ops: JsonArray) {
        // Top-level ops address nodes as "ViewId:az" via the per-view registry;
        // OP_REMOVE_NODE searches the whole tree to splice the node out.
        val scope = viewScope()
        for (op in ops) dispatch(op, root.value, scope)
    }

    /**
     * How one op batch addresses and re-indexes nodes: [resolve] maps an op target
     * to a node (null when unknown), and [unindexChildren]/[reindex] keep the
     * registry in step with the tree whenever an op discards a node's children or
     * grafts a new subtree on. Three exist -- the top-level one ("ViewId:az" over
     * the per-view registry), the per-item one in [applyInner], and the child-view
     * one in [applyChildViewOps].
     */
    private class Scope(
        val resolve: (String) -> Node?,
        val unindexSubtree: (Node) -> Unit,
        val unindexChildren: (Node) -> Unit,
        val reindex: (Node) -> Unit,
    )

    private fun viewScope() =
        Scope(::resolve, ::unindexInViews, ::unindexChildrenInViews, ::reindexInViews)

    private fun unindexInViews(node: Node) = unindexByViews(node, views)

    private fun unindexChildrenInViews(node: Node) {
        for (child in node.children) if (child is Node) unindexByViews(child, views)
    }

    private fun reindexInViews(node: Node) = indexByViews(node, views)

    // Apply one op through [scope]. Top-level ops pass "ViewId:az"; an
    // OP_ITEM_PATCH's inner ops pass a bare az resolved within the patched item
    // (mirrors the browser worker's applyItemOps). [scopeRoot] bounds
    // OP_REMOVE_NODE's parent search (the whole tree, or one patched item).
    //
    // Each op is isolated: an unexpected wire shape (or a target this client
    // cannot resolve) must degrade one slot, not take the process down. Mirrors
    // the browser client's per-op try/catch in applyOps.
    private fun dispatch(op: JsonElement, scopeRoot: Node?, scope: Scope) {
        try {
            dispatchOne(op.jsonArray, scopeRoot, scope)
        } catch (e: Exception) {
            Log.w(TAG, "op $op failed; skipping", e)
        }
    }

    private fun dispatchOne(a: JsonArray, scopeRoot: Node?, scope: Scope) {
        // A child view's ops ride in a `[ChildViewId, ChildOps]` wrapper that
        // `flatten_ops/2` unwraps only at TOP level -- so a ?stateful child inside
        // a stream item ships the wrapper as an OP_ITEM_PATCH INNER op, whose first
        // element is a view-id string rather than an op code.
        val head = a[0]
        val code = if (head is JsonPrimitive && !head.isString) head.intOrNull else null
        if (code == null) {
            applyChildViewOps(head.jsonPrimitive.content, a[1].jsonArray, scopeRoot)
            return
        }
        if (code == Op.REPLACE) {
            val json = Json.parseToJsonElement(interleaver.interleave(a[2].jsonObject))
            // The live view id is the rendered root's `id` (== the server's
            // socket.view_id, what it prefixes pushed ops with), NOT a[1] --
            // after a navigate a[1] is the OLD id (the replace target). Mirrors
            // the browser reading the new root's az-view id from the DOM.
            // Build BEFORE committing: a malformed payload must leave the previous
            // tree and registry intact, not half-cleared.
            val node = buildTree(json, json.jsonObject["id"]?.jsonPrimitive?.content)
            viewId = node.viewId
            views.clear()
            indexByViews(node, views)
            root.value = node
            return
        }
        val target = a[1].jsonPrimitive.content
        val node = scope.resolve(target)
        if (node == null) {
            // Loud like the browser client's missing-target warn: a silently
            // dropped op reads as "nothing happened" and costs a debugging trip.
            Log.w(TAG, "op $code target \"$target\" not found; skipping")
            return
        }
        when (code) {
            Op.TEXT -> {
                // OP_TEXT is usually a scalar, but a nested-template dynamic (e.g.
                // a conditional subtree) ships a {f,s,d} payload, and a container
                // full render (a plain-list or stream `?each`) re-renders a node's
                // content wholesale. Either way the children are REPLACED, so the
                // registry has to follow: drop the destroyed subtree's entries and
                // index the new one, or every az the payload introduced -- a
                // nested child view's id included -- is unaddressable.
                scope.unindexChildren(node)
                node.children.clear()
                addChild(node, Json.parseToJsonElement(interleaver.decode(a[2])), node.viewId)
                scope.reindex(node)
            }
            Op.REMOVE_NODE -> {
                // A dynamic returned the `remove` sentinel: drop the node from its
                // parent. One-way -- bringing it back needs a parent re-render.
                //
                // Unindex only on a successful splice: the registry must not lose a
                // node that is still in the tree.
                if (removeFromParent(scopeRoot, node)) scope.unindexSubtree(node)
            }
            Op.SET_ATTR -> {
                node.props[a[2].jsonPrimitive.content] = a[3]
            }
            Op.REM_ATTR -> {
                node.props.remove(a[2].jsonPrimitive.content)
            }
            Op.INSERT -> {
                val pos = a[3].jsonPrimitive.int
                val json = Json.parseToJsonElement(interleaver.decode(a[4]))
                // `enclosingView`, not the container's view outright: an item that is
                // itself a view root owns its subtree under its own id.
                val item = buildTree(json, enclosingView(json, node.viewId))
                // Any out-of-range position appends (the server's tail insert is -1).
                // Spelled as a range test, not `== -1`, so the three clients agree on
                // a value none of them should ever see -- a raw negative index is an
                // exception here, "count from the end" to JS splice, and a TRAP to
                // Swift's Array.insert.
                if (pos < 0 || pos >= node.children.size) node.children.add(item)
                else node.children.add(pos, item)
                // Index the new item, like OP_REPLACE already indexes the items it
                // renders: a ?stateful child inside a stream item owns its own view
                // id, and that view's ops arrive addressed to it.
                scope.reindex(item)
            }
            Op.REMOVE -> {
                val i = indexOfKey(node, a[2].jsonPrimitive.content)
                if (i != -1) {
                    // Drop the item's entries: since OP_INSERT indexes what it grafts
                    // in, not unindexing here would grow the registry -- and pin the
                    // detached subtree -- once per insert/remove cycle for the life
                    // of the connection.
                    scope.unindexSubtree(node.children[i] as Node)
                    node.children.removeAt(i)
                }
            }
            Op.MOVE -> {
                val i = indexOfKey(node, a[2].jsonPrimitive.content)
                if (i == -1) return
                val item = node.children.removeAt(i)
                val afterKey = a[3]
                if (afterKey is JsonNull) {
                    node.children.add(0, item)
                } else {
                    val r = indexOfKey(node, afterKey.jsonPrimitive.content)
                    if (r == -1) node.children.add(item) else node.children.add(r + 1, item)
                }
            }
            Op.ITEM_PATCH -> {
                val i = indexOfKey(node, a[2].jsonPrimitive.content)
                if (i != -1) applyInner(node.children[i] as Node, a[3].jsonArray)
            }
            else -> Log.w(TAG, "unhandled op code $code; skipping")
        }
    }

    // Apply an OP_ITEM_PATCH's inner ops, scoped to one keyed item: inner ops
    // carry bare az indices resolved within the item's own subtree.
    //
    // Addressing is item-local, but index MAINTENANCE is both: an inner op that
    // rebuilds a subtree can introduce a nested `az_view` -- a `?stateful` child a
    // conditional in the item template just switched on -- and that child's own ops
    // arrive as TOP-LEVEL "ChildViewId:az" targets. Keeping them out of the
    // per-view registry leaves the child unaddressable and its slot frozen.
    private fun applyInner(item: Node, innerOps: JsonArray) {
        val local = HashMap<String, Node>()
        indexByAz(item, local)
        val scope = Scope(
            resolve = { az -> local[az] ?: item },
            unindexSubtree = { node ->
                unindexByAz(node, local)
                unindexInViews(node)
            },
            unindexChildren = { node ->
                for (child in node.children) if (child is Node) unindexByAz(child, local)
                unindexChildrenInViews(node)
            },
            reindex = { node ->
                indexByAz(node, local)
                reindexInViews(node)
            },
        )
        for (op in innerOps) dispatch(op, item, scope)
    }

    // Apply a child view's ops (the `[ChildViewId, ChildOps]` wrapper): their
    // targets are bare `az`s resolved inside that child's own registry, exactly as
    // the top-level flattened "ChildViewId:az" form resolves. [scopeRoot] stays the
    // enclosing item so OP_REMOVE_NODE's parent search still finds the node.
    private fun applyChildViewOps(childViewId: String, childOps: JsonArray, scopeRoot: Node?) {
        val scope = Scope(
            resolve = { az -> views[childViewId]?.get(az) },
            unindexSubtree = ::unindexInViews,
            unindexChildren = ::unindexChildrenInViews,
            reindex = ::reindexInViews,
        )
        for (op in childOps) dispatch(op, scopeRoot, scope)
    }

    // Find [target] within [parent]'s subtree and remove it from its parent's
    // children. Used by OP_REMOVE_NODE (the `remove` sentinel).
    private fun removeFromParent(parent: Node?, target: Node): Boolean {
        if (parent == null) return false
        val i = parent.children.indexOf(target)
        if (i != -1) {
            parent.children.removeAt(i)
            return true
        }
        for (c in parent.children) if (c is Node && removeFromParent(c, target)) return true
        return false
    }

    // Index of the keyed child (by its `az_key` prop) in a stream container, or -1.
    private fun indexOfKey(container: Node, key: String): Int =
        container.children.indexOfFirst {
            it is Node && it.props["az_key"]?.jsonPrimitive?.content == key
        }

    // Resolve a top-level op's "ViewId:az" target within that view's own registry,
    // so two instances of the same stateful child (sharing a fingerprint's az
    // values) don't collide. Mirrors the browser scoping az to getElementById.
    // Null when unknown -- the caller warns and skips the op.
    private fun resolve(target: String): Node? =
        splitTarget(target).let { (viewId, az) -> views[viewId]?.get(az) }
}

/**
 * The view id and the az of a "ViewId:az" target. Split at the last `:`: a view id is
 * the app's and may hold one, an az of the JSON target never does.
 */
internal fun splitTarget(target: String): Pair<String, String> =
    target.substringBeforeLast(':') to target.substringAfterLast(':')

// A command value holds one command (`[0, "inc"]`) or a list of them
// (`[[0, "inc"], [10, "/n"]]`), told apart by the first element exactly as the
// web client's executeJS does: a command opens with its op code, a list with a
// command.
/** Close codes (must match arizona_socket.erl): a crash after the mount, a failed mount. */
private const val WS_CLOSE_CRASH = 4500
private const val WS_CLOSE_MOUNT_FAILED = 4501

/** A view that crashes within this long of its mount does not reset the backoff. */
private const val CRASH_STABLE_MS = 10_000L

/**
 * Whether a close resets the reconnect backoff: only after a working session --
 * one that mounted ([mountedAt] non-null), did not fail to mount, and did not
 * crash right after its last mount -- so a view that crashes right after every
 * remount keeps backing off. Mirrors the browser worker.
 */
@VisibleForTesting
internal fun resetsBackoff(code: Int, mountedAt: Long?, now: Long): Boolean =
    mountedAt != null &&
        code != WS_CLOSE_MOUNT_FAILED &&
        (code != WS_CLOSE_CRASH || now - mountedAt >= CRASH_STABLE_MS)

/**
 * The socket URL for `target` (a path, optionally with a query), the way the
 * browser connect carries it: the route in `_az_path`, the query as plain params.
 * The framework keys come first: the server reads a key's first value, so a page
 * query carrying `_az_reconnect` or `_az_path` cannot override them.
 */
@VisibleForTesting
internal fun reconnectUrl(wsBase: String, target: String): String {
    val parts = target.split("?", limit = 2)
    val params = queryParams(parts.getOrElse(1) { "" })
        .joinToString("") { (k, v) -> "&${encodeUriComponent(k)}=${encodeUriComponent(v)}" }
    return wsBase + "?_az_reconnect=1&_az_path=" + java.net.URLEncoder.encode(parts[0], "UTF-8") + params
}

/**
 * A query's name/value pairs, decoded the way the JS client's `URLSearchParams`
 * reads them: `+` is a space, a `%XX` a byte, and anything else -- a `#`, a lone
 * `%` -- itself. Empty pairs are skipped; a name with no `=` has an empty value.
 */
private fun queryParams(qs: String): List<Pair<String, String>> =
    qs.split('&').filter { it.isNotEmpty() }.map {
        val kv = it.split('=', limit = 2)
        formDecode(kv[0]) to formDecode(kv.getOrElse(1) { "" })
    }

private fun formDecode(s: String): String {
    val src = s.replace('+', ' ').toByteArray(Charsets.UTF_8)
    val out = java.io.ByteArrayOutputStream(src.size)
    var i = 0
    while (i < src.size) {
        val hi = if (src[i] == '%'.code.toByte() && i + 2 < src.size) hexDigit(src[i + 1]) else -1
        val lo = if (hi >= 0) hexDigit(src[i + 2]) else -1
        if (lo >= 0) {
            out.write(hi * 16 + lo)
            i += 3
        } else {
            out.write(src[i].toInt())
            i++
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

private fun hexDigit(b: Byte): Int = Character.digit((b.toInt() and 0xff).toChar(), 16)

/** `encodeURIComponent`: every UTF-8 byte but the unreserved marks is `%XX`. */
private fun encodeUriComponent(s: String): String {
    val sb = StringBuilder()
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt().toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-_.!~*'()") sb.append(c)
        else sb.append('%').append("%02X".format(b.toInt() and 0xff))
    }
    return sb.toString()
}

/** Whether a navigate command carries the `full` opt (`[10, Path, {"full": true}]`). */
@VisibleForTesting
internal fun isFullNavigate(cmd: JsonArray): Boolean =
    (cmd.getOrNull(2) as? JsonObject)?.get("full")?.jsonPrimitive?.booleanOrNull == true

/**
 * Is [cmd] a navigation this client runs? Only a bare navigate is one: a
 * `transition` (and whatever it wraps) and a `patch` are web-only effects
 * [AzClient] skips, like every effect but push_event and navigate.
 */
private fun isNavigation(cmd: JsonElement): Boolean =
    cmd is JsonArray && (cmd.getOrNull(0) as? JsonPrimitive)?.let { !it.isString && it.intOrNull == Effect.NAVIGATE } == true

/**
 * Does an effect list navigate away from [page] (a URL), the page a navigate's
 * reply answers for? Such a reply is itself a navigation (a redirect, a full
 * navigate), so the page it asked for did not go on screen. One that only names a
 * fragment of that page, and is no full navigate, has nothing to ask the server.
 * A reply whose navigation this client skips put its page on screen.
 */
@VisibleForTesting
internal fun navigates(effects: JsonArray?, page: String): Boolean =
    effects.orEmpty().any { c ->
        isNavigation(c) &&
            (isFullNavigate(c.jsonArray) || !fragmentOf(c.jsonArray.getOrNull(1), page))
    }

/**
 * Does [url], resolved against [page], name a fragment of it (the same path and
 * query, an empty one included)? A native client has no `<base>`: the page is the
 * base its URLs resolve against, by RFC 3986 as the JS client's `URL` does (a
 * query-only reference keeps the page's path).
 */
@VisibleForTesting
internal fun fragmentOf(url: JsonElement?, page: String): Boolean {
    if (url !is JsonPrimitive || !url.isString) return false
    return fragmentOf(url.content, page)
}

@VisibleForTesting
internal fun fragmentOf(url: String, page: String): Boolean {
    val p = page.toHttpUrlOrNull() ?: return false
    val u = p.resolve(url) ?: return false
    return u.fragment != null && u.encodedPath == p.encodedPath && u.encodedQuery == p.encodedQuery
}

/** A page as a URL fragments resolve against. */
@VisibleForTesting
internal fun pageUrl(path: String, qs: String): String =
    "http://page$path" + (if (qs.isEmpty()) "" else "?$qs")

@VisibleForTesting
internal fun commands(cmds: JsonArray): List<JsonArray> =
    if (cmds.firstOrNull() is JsonArray) cmds.map { it.jsonArray } else listOf(cmds)
