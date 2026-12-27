package dev.veyra.tv.browser.remote

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency, on-demand local-LAN HTTP/1.1 server for the Phone Web Remote.
 * Does NOT allocate sockets or threads until [start] is explicitly invoked.
 */
class LanRemoteServer(
    private val htmlProvider: () -> String,
    private val listener: Listener,
    private val onStateChanged: ((running: Boolean, info: ServerInfo?, error: String?) -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    interface Listener {
        fun onNavigate(input: String)
        fun onType(text: String, submit: Boolean)
        fun onTypeWithTarget(text: String, submit: Boolean): String {
            onType(text, submit)
            return "web"
        }
        fun onTypeWithOptions(text: String, submit: Boolean, forceNavigate: Boolean): String {
            return onTypeWithTarget(text, submit)
        }
        fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float)
        fun onAction(action: String)
        fun onGetState(): String = DEFAULT_STATE_JSON
        fun onGetQuick(): String = DEFAULT_QUICK_JSON
        fun onTabAction(action: String, tabId: String?): Boolean = false
    }

    data class ServerInfo(
        val host: String,
        val port: Int,
        val token: String,
        val usingFallbackPort: Boolean = false
    ) {
        val url: String get() = "http://$host:$port/?t=$token"
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    var sessionToken: String = ""
        private set

    @Volatile
    var serverInfo: ServerInfo? = null
        private set

    @Volatile
    var usingFallbackPort: Boolean = false
        private set

    internal val boundAddress: InetAddress?
        get() = serverSocket?.inetAddress

    internal val boundReuseAddress: Boolean
        get() = try {
            serverSocket?.reuseAddress == true
        } catch (_: Throwable) {
            false
        }

    private data class AuthFailureState(
        val count: Int,
        val lastFailureMs: Long,
        val nextAllowedMs: Long
    )

    private val running = AtomicBoolean(false)
    private val authFailures = LinkedHashMap<String, AuthFailureState>(16, 0.75f, true)

    fun isActuallyRunning(): Boolean =
        running.get() &&
            serverSocket?.isClosed == false &&
            acceptThread?.isAlive == true &&
            (serverInfo?.port ?: 0) > 0

    val isRunning: Boolean
        get() = isActuallyRunning()

    @Synchronized
    fun start(
        bindAddress: String? = resolveLanIpv4(),
        preferredPort: Int = DEFAULT_PORT,
        existingToken: String? = null
    ): Result<ServerInfo> {
        if (isRunning) {
            serverInfo?.let { return Result.success(it) }
        }
        val host = bindAddress?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("No active Wi-Fi or Ethernet LAN IPv4 address"))

        return try {
            val socket = bindPreferredPort(preferredPort)
            val fallbackUsed = preferredPort in 1024..65535 && socket.localPort != preferredPort
            val token = existingToken
                ?.takeIf { it.length >= MIN_TOKEN_LENGTH }
                ?: generateToken(DEFAULT_TOKEN_LENGTH)
            val info = ServerInfo(
                host = host,
                port = socket.localPort,
                token = token,
                usingFallbackPort = fallbackUsed
            )

            val pool = Executors.newFixedThreadPool(MAX_WORKERS) { runnable ->
                Thread(runnable, "LanRemote-Worker").apply { isDaemon = true }
            }

            serverSocket = socket
            executor = pool
            sessionToken = token
            serverInfo = info
            usingFallbackPort = fallbackUsed
            running.set(true)

            val thread = Thread({ acceptLoop(socket, pool) }, "LanRemote-Accept").apply {
                isDaemon = true
            }
            acceptThread = thread
            thread.start()

            val warning = if (fallbackUsed) {
                "Port $preferredPort busy — using fallback port ${info.port}".also {
                    LOGGER.warning(it)
                }
            } else {
                null
            }
            onStateChanged?.invoke(true, info, warning)

            Result.success(info)
        } catch (t: Throwable) {
            LOGGER.warning("LanRemoteServer bind failed: ${t.javaClass.simpleName}: ${t.message}")
            stop()
            Result.failure(t)
        }
    }

    /**
     * Updates the advertised LAN IPv4 host on [serverInfo] without closing or rebinding
     * the live wildcard `0.0.0.0` listening socket.
     */
    @Synchronized
    fun refreshAdvertisedHost(liveIp: String?): ServerInfo? {
        if (!isActuallyRunning()) return null
        val current = serverInfo ?: return null
        val candidate = liveIp?.trim()?.takeIf { it.isNotEmpty() && it != "0.0.0.0" } ?: return current
        if (current.host == candidate) return current
        val updated = current.copy(host = candidate)
        serverInfo = updated
        return updated
    }

    @Synchronized
    fun stop() {
        running.set(false)
        sessionToken = ""
        serverInfo = null
        usingFallbackPort = false

        val socket = serverSocket
        serverSocket = null
        try {
            socket?.close()
        } catch (_: Throwable) {}

        val thread = acceptThread
        acceptThread = null
        thread?.interrupt()

        val pool = executor
        executor = null
        pool?.shutdownNow()

        synchronized(authFailures) {
            authFailures.clear()
        }
    }

    private fun bindPreferredPort(preferredPort: Int = DEFAULT_PORT): ServerSocket {
        val port = if (preferredPort in 1024..65535) preferredPort else DEFAULT_PORT
        for (attempt in 0..1) {
            var candidate: ServerSocket? = null
            try {
                candidate = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port), 16)
                }
                return candidate
            } catch (t: Throwable) {
                try { candidate?.close() } catch (_: Throwable) {}
                LOGGER.warning("LanRemoteServer bind attempt ${attempt + 1} failed on port $port: ${t.javaClass.simpleName}")
                if (attempt == 0) {
                    try { Thread.sleep(60L) } catch (_: InterruptedException) {}
                }
            }
        }
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(0), 16)
        }
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        var unexpectedError: String? = null
        try {
            while (running.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    client.soTimeout = CLIENT_TIMEOUT_MS
                    client.tcpNoDelay = true
                    pool.execute { handleClient(client) }
                } catch (_: SocketException) {
                    if (running.get() && !socket.isClosed) {
                        unexpectedError = "Remote socket closed unexpectedly"
                    }
                    break
                } catch (t: Throwable) {
                    if (!running.get() || socket.isClosed) break
                    unexpectedError = t.message ?: "Remote accept loop error"
                    break
                }
            }
        } finally {
            var notifyStop = false
            synchronized(this) {
                if (serverSocket === socket && running.compareAndSet(true, false)) {
                    serverSocket = null
                    serverInfo = null
                    usingFallbackPort = false
                    notifyStop = true
                }
            }
            if (notifyStop) {
                try { socket.close() } catch (_: Throwable) {}
                onStateChanged?.invoke(false, null, unexpectedError ?: "Remote server stopped")
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            try {
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val request = parseRequest(input) ?: return
                val keepAlive = false

                if (request.method.equals("OPTIONS", ignoreCase = true)) {
                    writeResponse(out, 204, "No Content", "text/plain", ByteArray(0), keepAlive)
                    return
                }

                when {
                    request.method == "GET" && (request.path == "/" || request.path == "/index.html") -> {
                        val clientKey = sock.inetAddress?.hostAddress ?: "unknown"
                        val authorized = isAuthorized(request)
                        if (authorized) {
                            clearAuthFailures(clientKey)
                        } else if (hasProvidedToken(request)) {
                            val remainingMs = checkBackoffRemainingMs(clientKey)
                            if (remainingMs > 0L) {
                                writeTooManyRequests(out, remainingMs)
                                return
                            }
                            recordAuthFailure(clientKey)
                        }
                        val injectedToken = if (authorized) sessionToken else ""
                        val html = htmlProvider().replace(TOKEN_PLACEHOLDER, injectedToken)
                        writeResponse(
                            out,
                            200,
                            "OK",
                            "text/html; charset=utf-8",
                            html.toByteArray(StandardCharsets.UTF_8),
                            keepAlive
                        )
                    }
                    request.method == "GET" && request.path == "/manifest.json" -> {
                        writeResponse(
                            out,
                            200,
                            "OK",
                            "application/manifest+json; charset=utf-8",
                            MANIFEST_JSON_BYTES,
                            keepAlive
                        )
                    }
                    request.method == "GET" && request.path == "/icon.svg" -> {
                        writeResponse(
                            out,
                            200,
                            "OK",
                            "image/svg+xml; charset=utf-8",
                            ICON_SVG_BYTES,
                            keepAlive
                        )
                    }
                    request.path.startsWith("/api/") -> {
                        val clientKey = sock.inetAddress?.hostAddress ?: "unknown"
                        if (!isAuthorized(request)) {
                            val remainingMs = checkBackoffRemainingMs(clientKey)
                            if (remainingMs > 0L) {
                                writeTooManyRequests(out, remainingMs)
                            } else {
                                recordAuthFailure(clientKey)
                                writeJson(out, 401, "Unauthorized", """{"ok":false,"error":"unauthorized"}""", keepAlive)
                            }
                        } else {
                            clearAuthFailures(clientKey)
                            if (request.path == "/api/ping" && request.method == "GET") {
                                val port = serverInfo?.port ?: 0
                                writeJson(out, 200, "OK", """{"ok":true,"port":$port}""", keepAlive)
                            } else if (request.path == "/api/state" && request.method == "GET") {
                                writeJson(out, 200, "OK", listener.onGetState(), keepAlive)
                            } else if (request.path == "/api/quick" && request.method == "GET") {
                                writeJson(out, 200, "OK", listener.onGetQuick(), keepAlive)
                            } else if (request.method != "POST") {
                                writeJson(out, 405, "Method Not Allowed", """{"ok":false,"error":"method_not_allowed"}""", keepAlive)
                            } else {
                                handleApiRequest(request.path, request.body, out, keepAlive)
                            }
                        }
                    }
                    else -> {
                        writeJson(out, 404, "Not Found", """{"ok":false,"error":"not_found"}""", keepAlive)
                    }
                }
            } catch (_: Throwable) {
                // Ignore client disconnect / malformed payload errors
            }
        }
    }

    private fun handleApiRequest(path: String, body: String, out: OutputStream, keepAlive: Boolean) {
        val json = try {
            if (body.isBlank()) JSONObject() else JSONObject(body)
        } catch (_: Throwable) {
            writeJson(out, 400, "Bad Request", """{"ok":false,"error":"invalid_json"}""", keepAlive)
            return
        }

        when (path) {
            "/api/navigate" -> {
                val input = json.optString("input", "").trim()
                if (input.isEmpty()) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"empty_input"}""", keepAlive)
                    return
                }
                listener.onNavigate(input)
                writeJson(out, 200, "OK", """{"ok":true}""", keepAlive)
            }
            "/api/type" -> {
                val text = json.optString("text", "")
                val submit = json.optBoolean("submit", false)
                val forceNavigate = json.optBoolean("forceNavigate", false)
                val target = listener.onTypeWithOptions(text, submit, forceNavigate)
                val resp = JSONObject().put("ok", true).put("target", target).toString()
                writeJson(out, 200, "OK", resp, keepAlive)
            }
            "/api/pointer" -> {
                val dx = json.optDouble("dx", 0.0).toFloat()
                val dy = json.optDouble("dy", 0.0).toFloat()
                val click = json.optBoolean("click", false)
                val scrollY = json.optDouble("scrollY", 0.0).toFloat()
                listener.onPointer(dx, dy, click, scrollY)
                writeJson(out, 200, "OK", """{"ok":true}""", keepAlive)
            }
            "/api/action" -> {
                val action = json.optString("action", "").trim().lowercase()
                if (action !in ALLOWED_ACTIONS) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"unknown_action"}""", keepAlive)
                    return
                }
                listener.onAction(action)
                writeJson(out, 200, "OK", """{"ok":true}""", keepAlive)
            }
            "/api/tabs" -> {
                val action = json.optString("action", "").trim().lowercase()
                if (action !in ALLOWED_TAB_ACTIONS) {
                    writeJson(out, 400, "Bad Request", """{"ok":false,"error":"unknown_tab_action"}""", keepAlive)
                    return
                }
                val tabId = json.optString("id", "").takeIf { it.isNotBlank() }
                val ok = listener.onTabAction(action, tabId)
                writeJson(out, 200, "OK", """{"ok":$ok}""", keepAlive)
            }
            else -> {
                writeJson(out, 404, "Not Found", """{"ok":false,"error":"not_found"}""", keepAlive)
            }
        }
    }

    private fun hasProvidedToken(request: ParsedRequest): Boolean {
        return !request.headers["x-remote-token"].isNullOrEmpty() ||
            !request.queryParams["t"].isNullOrEmpty()
    }

    private fun checkBackoffRemainingMs(clientKey: String): Long {
        val now = clockMs()
        synchronized(authFailures) {
            val state = authFailures[clientKey] ?: return 0L
            if (now - state.lastFailureMs > AUTH_FAILURE_WINDOW_MS) {
                authFailures.remove(clientKey)
                return 0L
            }
            return (state.nextAllowedMs - now).coerceAtLeast(0L)
        }
    }

    private fun recordAuthFailure(clientKey: String) {
        val now = clockMs()
        synchronized(authFailures) {
            val prev = authFailures[clientKey]
            val count = if (prev != null && now - prev.lastFailureMs <= AUTH_FAILURE_WINDOW_MS) {
                prev.count + 1
            } else {
                1
            }
            val backoffMs = if (count >= AUTH_FAILURE_THRESHOLD) {
                val shift = (count - AUTH_FAILURE_THRESHOLD).coerceAtMost(4)
                minOf(AUTH_MAX_BACKOFF_MS, AUTH_BASE_BACKOFF_MS shl shift)
            } else {
                0L
            }
            authFailures[clientKey] = AuthFailureState(
                count = count,
                lastFailureMs = now,
                nextAllowedMs = if (backoffMs > 0L) now + backoffMs else 0L
            )
            while (authFailures.size > MAX_TRACKED_CLIENTS) {
                val it = authFailures.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }
    }

    private fun clearAuthFailures(clientKey: String) {
        synchronized(authFailures) {
            authFailures.remove(clientKey)
        }
    }

    private fun isAuthorized(request: ParsedRequest): Boolean {
        val expected = sessionToken
        if (expected.isEmpty()) return false
        val candidate = request.headers["x-remote-token"]
            ?.takeIf { it.isNotEmpty() }
            ?: request.queryParams["t"]
            ?: return false
        return constantTimeEquals(expected, candidate)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    private data class ParsedRequest(
        val method: String,
        val path: String,
        val queryParams: Map<String, String>,
        val headers: Map<String, String>,
        val body: String
    )

    private fun parseRequest(input: BufferedInputStream): ParsedRequest? {
        val headerBytes = readUntilHeaderEnd(input) ?: return null
        val headerText = String(headerBytes, StandardCharsets.US_ASCII)
        val lines = headerText.split("\r\n")
        if (lines.isEmpty()) return null

        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val method = parts[0].trim().uppercase()
        val rawTarget = parts[1].trim()
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryParams = if (qIdx >= 0 && qIdx + 1 < rawTarget.length) {
            parseQueryParams(rawTarget.substring(qIdx + 1))
        } else {
            emptyMap()
        }

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n <= 0) break
                read += n
            }
            String(buf, 0, read, StandardCharsets.UTF_8)
        } else {
            ""
        }

        return ParsedRequest(method, path, queryParams, headers, body)
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val result = HashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq)
                val v = pair.substring(eq + 1)
                result[k] = v
            }
        }
        return result
    }

    private fun writeTooManyRequests(out: OutputStream, remainingMs: Long) {
        val retryAfterSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
        val body = """{"ok":false,"error":"too_many_requests"}""".toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 429 Too Many Requests\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Retry-After: ").append(retryAfterSec).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("Expires: 0\r\n")
            append("Connection: close\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun writeJson(out: OutputStream, status: Int, reason: String, json: String, keepAlive: Boolean) {
        writeResponse(
            out,
            status,
            reason,
            "application/json; charset=utf-8",
            json.toByteArray(StandardCharsets.UTF_8),
            keepAlive
        )
    }

    private fun writeResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        keepAlive: Boolean
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("Expires: 0\r\n")
            append("Connection: close\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    enum class SubmitDecision {
        IN_PAGE_SUBMIT,
        NAVIGATE
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val MIN_TOKEN_LENGTH = 16
        const val DEFAULT_TOKEN_LENGTH = 16
        const val TOKEN_PLACEHOLDER = "{{SESSION_TOKEN}}"
        private val LOGGER = java.util.logging.Logger.getLogger("LanRemoteServer")

        fun isExplicitHttpUrl(rawInput: String): Boolean {
            val lower = rawInput.trim().lowercase()
            return lower.startsWith("http://") || lower.startsWith("https://")
        }

        /**
         * Pure routing helper for Phone Remote omnibox submission.
         * Prefers live TV input submission unless [forceNavigate] is set or input is an explicit URL.
         */
        fun resolveSubmitDecision(
            rawInput: String,
            forceNavigate: Boolean,
            hasActiveTvInput: Boolean,
            wasMirroringToWebInput: Boolean
        ): SubmitDecision {
            if (forceNavigate) return SubmitDecision.NAVIGATE
            if (isExplicitHttpUrl(rawInput)) return SubmitDecision.NAVIGATE
            if (hasActiveTvInput || wasMirroringToWebInput) return SubmitDecision.IN_PAGE_SUBMIT
            return SubmitDecision.NAVIGATE
        }
        private const val MAX_WORKERS = 4
        private const val CLIENT_TIMEOUT_MS = 5_000
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 32 * 1024
        private const val AUTH_FAILURE_THRESHOLD = 3
        private const val AUTH_FAILURE_WINDOW_MS = 60_000L
        private const val AUTH_BASE_BACKOFF_MS = 500L
        private const val AUTH_MAX_BACKOFF_MS = 5_000L
        private const val MAX_TRACKED_CLIENTS = 64
        private const val TOKEN_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val DEFAULT_STATE_JSON =
            """{"title":"","url":"","isHome":true,"toolbarOpen":false,"fullscreen":false,"playing":false,"muted":false,"inputFocused":false,"inputTarget":"none","inputText":""}"""
        private const val DEFAULT_QUICK_JSON =
            """{"bookmarks":[],"continueWatching":[],"tabs":[],"inputMode":"POINTER","zoomPercent":100,"canUndoTab":false}"""
        private val ALLOWED_TAB_ACTIONS = setOf("switch", "close", "new", "undo")
        private val ALLOWED_ACTIONS = setOf(
            "back", "forward", "home", "reload", "toolbar", "tabs",
            "play_pause", "seek_back", "seek_fwd", "mute", "fullscreen",
            "vol_up", "vol_down",
            "dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center",
            "mode_dpad", "mode_pointer", "zoom_in", "zoom_out"
        )
        private val MANIFEST_JSON_BYTES = """{"name":"StreamSurf Remote","short_name":"StreamSurf","display":"standalone","orientation":"portrait","theme_color":"#0B0B0B","background_color":"#0B0B0B","start_url":"/","icons":[{"src":"/icon.svg","sizes":"any","type":"image/svg+xml","purpose":"any maskable"}]}"""
            .toByteArray(StandardCharsets.UTF_8)
        private val ICON_SVG_BYTES = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512"><rect width="512" height="512" rx="3" fill="#0B0B0B"/><path fill="#FFFFFF" d="M 145.8,164.8 Q 145.8,124.6 182.1,141.9 L 295.9,195.7 C 249.0,217.7 213.7,258.1 145.8,258.1 Z"/><path fill="#737373" d="M 145.8,300.5 C 239.0,300.5 270.8,224.2 355.6,224.2 L 385.0,238.6 Q 421.4,256.0 385.0,273.4 L 182.1,370.1 Q 145.8,387.4 145.8,347.2 Z"/></svg>"""
            .toByteArray(StandardCharsets.UTF_8)
        private val RANDOM = SecureRandom()

        fun generateToken(length: Int = DEFAULT_TOKEN_LENGTH): String {
            val sb = StringBuilder(length)
            repeat(length) {
                sb.append(TOKEN_CHARS[RANDOM.nextInt(TOKEN_CHARS.length)])
            }
            return sb.toString()
        }

        /**
         * Resolves the device's active LAN IPv4 address via [NetworkInterface].
         * Prefers `wlan0` / `eth0`, skipping loopback and link-local `169.254.x.x`.
         */
        fun resolveLanIpv4(): String? {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                var fallback: String? = null
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                    val name = ni.name?.lowercase().orEmpty()
                    val preferred = name.startsWith("wlan") || name.startsWith("eth")
                    for (addr in ni.inetAddresses) {
                        if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("169.254.")) continue
                        if (preferred) return ip
                        if (fallback == null && (ip.startsWith("192.168.") || ip.startsWith("10.") || is172Private(ip))) {
                            fallback = ip
                        } else if (fallback == null) {
                            fallback = ip
                        }
                    }
                }
                fallback
            } catch (_: Throwable) {
                null
            }
        }

        private fun is172Private(ip: String): Boolean {
            if (!ip.startsWith("172.")) return false
            val second = ip.substringAfter("172.").substringBefore('.').toIntOrNull() ?: return false
            return second in 16..31
        }
    }
}
