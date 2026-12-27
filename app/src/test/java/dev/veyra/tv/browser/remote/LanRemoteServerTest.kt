package dev.veyra.tv.browser.remote

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets

class LanRemoteServerTest {

    private var server: LanRemoteServer? = null

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    @Test
    fun server_enforcesTokenAndDispatchesAllEndpoints() {
        val calls = mutableListOf<String>()
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {
                    calls.add("nav:$input")
                }

                override fun onType(text: String, submit: Boolean) {
                    calls.add("type:$text:$submit")
                }

                override fun onTypeWithTarget(text: String, submit: Boolean): String {
                    calls.add("type:$text:$submit")
                    return if (text == "none") "none" else "native"
                }

                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {
                    calls.add("ptr:$dx:$dy:$click:$scrollY")
                }

                override fun onAction(action: String) {
                    calls.add("act:$action")
                }

                override fun onGetState(): String {
                    return """{"title":"Example","url":"https://example.com","isHome":false,"toolbarOpen":true,"fullscreen":false,"playing":true,"muted":false,"inputFocused":true}"""
                }

                override fun onGetQuick(): String {
                    return """{"bookmarks":[{"title":"YT","url":"https://youtube.com/tv"}],"continueWatching":[],"tabs":[{"id":"1","title":"YT","url":"https://youtube.com/tv","active":true}],"inputMode":"POINTER","zoomPercent":110,"canUndoTab":true}"""
                }

                override fun onTabAction(action: String, tabId: String?): Boolean {
                    calls.add("tab:$action:${tabId.orEmpty()}")
                    return true
                }
            }
        )
        server = srv

        val startRes = srv.start(bindAddress = "127.0.0.1")
        assertTrue(startRes.isSuccess)
        val info = startRes.getOrThrow()
        assertEquals(LanRemoteServer.DEFAULT_TOKEN_LENGTH, info.token.length)
        assertTrue(srv.isRunning)

        // GET / without token does NOT leak session token
        val unauthHtmlConn = URL("http://${info.host}:${info.port}/").openConnection() as HttpURLConnection
        assertEquals(200, unauthHtmlConn.responseCode)
        val unauthHtmlBody = unauthHtmlConn.inputStream.bufferedReader().readText()
        assertFalse(unauthHtmlBody.contains(info.token))
        assertEquals("<html></html>", unauthHtmlBody)

        // GET /index.html without token does NOT leak session token
        val unauthIndexConn = URL("http://${info.host}:${info.port}/index.html").openConnection() as HttpURLConnection
        assertEquals(200, unauthIndexConn.responseCode)
        val unauthIndexBody = unauthIndexConn.inputStream.bufferedReader().readText()
        assertFalse(unauthIndexBody.contains(info.token))
        assertEquals("<html></html>", unauthIndexBody)

        // GET / with valid token injects session token and sends strict no-store Cache-Control
        val htmlConn = URL("http://${info.host}:${info.port}/?t=${info.token}").openConnection() as HttpURLConnection
        assertEquals(200, htmlConn.responseCode)
        assertEquals("no-store, no-cache, must-revalidate", htmlConn.getHeaderField("Cache-Control"))
        val htmlBody = htmlConn.inputStream.bufferedReader().readText()
        assertEquals("<html>${info.token}</html>", htmlBody)

        // GET / with valid X-Remote-Token header also injects session token
        val hdrHtmlConn = (URL("http://${info.host}:${info.port}/").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", info.token)
        }
        assertEquals(200, hdrHtmlConn.responseCode)
        assertEquals("<html>${info.token}</html>", hdrHtmlConn.inputStream.bufferedReader().readText())

        // GET /manifest.json and /icon.svg work without token
        val manifestConn = URL("http://${info.host}:${info.port}/manifest.json").openConnection() as HttpURLConnection
        assertEquals(200, manifestConn.responseCode)
        assertTrue(manifestConn.inputStream.bufferedReader().readText().contains("standalone"))
        val iconConn = URL("http://${info.host}:${info.port}/icon.svg").openConnection() as HttpURLConnection
        assertEquals(200, iconConn.responseCode)
        val iconSvg = iconConn.inputStream.bufferedReader().readText()
        assertTrue(iconSvg.contains("#0B0B0B") && iconSvg.contains("#FFFFFF") && iconSvg.contains("#737373"))

        // GET /api/state requires auth
        val unauthState = (URL("http://${info.host}:${info.port}/api/state").openConnection() as HttpURLConnection).responseCode
        assertEquals(401, unauthState)
        val stateConn = (URL("http://${info.host}:${info.port}/api/state").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", info.token)
        }
        assertEquals(200, stateConn.responseCode)
        assertEquals("no-store, no-cache, must-revalidate", stateConn.getHeaderField("Cache-Control"))
        assertTrue(stateConn.inputStream.bufferedReader().readText().contains("Example"))

        // Missing token -> 401
        val unauthCode = post(
            "http://${info.host}:${info.port}/api/navigate",
            """{"input":"https://example.com"}""",
            token = null
        )
        assertEquals(401, unauthCode)

        // Wrong token -> 401
        val badTokenCode = post(
            "http://${info.host}:${info.port}/api/navigate",
            """{"input":"https://example.com"}""",
            token = "WRONG1"
        )
        assertEquals(401, badTokenCode)

        // Authorized calls
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/navigate", """{"input":"example.com"}""", info.token)
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/type", """{"text":"naruto","submit":true}""", info.token)
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/type", """{"text":"none","submit":false}""", info.token)
        )
        assertEquals(
            200,
            post(
                "http://${info.host}:${info.port}/api/pointer",
                """{"dx":12.5,"dy":-4.0,"click":true,"scrollY":20}""",
                info.token
            )
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/action", """{"action":"play_pause"}""", info.token)
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/action", """{"action":"seek_back"}""", info.token)
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/action", """{"action":"dpad_center"}""", info.token)
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/action", """{"action":"mode_pointer"}""", info.token)
        )
        assertEquals(
            400,
            post("http://${info.host}:${info.port}/api/action", """{"action":"mode_spatial"}""", info.token)
        )
        assertEquals(
            200,
            post("http://${info.host}:${info.port}/api/tabs", """{"action":"switch","id":"1"}""", info.token)
        )
        val quickConn = (URL("http://${info.host}:${info.port}/api/quick").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", info.token)
        }
        assertEquals(200, quickConn.responseCode)
        assertTrue(quickConn.inputStream.bufferedReader().readText().contains("POINTER"))

        // Unknown action -> 400
        assertEquals(
            400,
            post("http://${info.host}:${info.port}/api/action", """{"action":"invalid"}""", info.token)
        )

        assertEquals(
            listOf(
                "nav:example.com",
                "type:naruto:true",
                "type:none:false",
                "ptr:12.5:-4.0:true:20.0",
                "act:play_pause",
                "act:seek_back",
                "act:dpad_center",
                "act:mode_pointer",
                "tab:switch:1"
            ),
            calls
        )

        srv.stop()
        assertFalse(srv.isRunning)
        assertEquals("", srv.sessionToken)

        // Restarting with existingToken preserves the session token and rebinds exact same port
        val restartRes = srv.start(bindAddress = "127.0.0.1", preferredPort = info.port, existingToken = info.token)
        assertTrue(restartRes.isSuccess)
        assertEquals(info.port, restartRes.getOrThrow().port)
        assertEquals(info.token, restartRes.getOrThrow().token)
        assertTrue(srv.isActuallyRunning())

        // GET /api/ping returns ok + actualPort
        val pingConn = (URL("http://${info.host}:${info.port}/api/ping").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", info.token)
        }
        assertEquals(200, pingConn.responseCode)
        assertTrue(pingConn.getHeaderField("Cache-Control").contains("no-store"))
        assertEquals("""{"ok":true,"port":${info.port}}""", pingConn.inputStream.bufferedReader().readText())

        srv.stop()
        assertFalse(srv.isActuallyRunning())
    }

    @Test
    fun rapidStopAndStart_rebindsSamePortCleanly() {
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            }
        )
        server = srv

        val first = srv.start(bindAddress = "127.0.0.1", preferredPort = 0).getOrThrow()
        val exactPort = first.port
        assertTrue(srv.isActuallyRunning())
        assertTrue(srv.boundAddress?.isAnyLocalAddress == true)
        assertTrue(srv.boundReuseAddress)
        assertFalse(first.usingFallbackPort)
        assertFalse(srv.usingFallbackPort)

        repeat(3) {
            srv.stop()
            assertFalse(srv.isActuallyRunning())
            val next = srv.start(bindAddress = "127.0.0.1", preferredPort = exactPort, existingToken = first.token).getOrThrow()
            assertEquals(exactPort, next.port)
            assertTrue(srv.isActuallyRunning())
            assertTrue(srv.boundAddress?.isAnyLocalAddress == true)
            assertTrue(srv.boundReuseAddress)
            assertFalse(next.usingFallbackPort)
        }
    }

    @Test
    fun occupiedPreferredPort_fallsBackAndSurfacesFallbackState() {
        var callbackWarning: String? = null
        var callbackFallbackFlag = false
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            },
            onStateChanged = { running, info, error ->
                if (running) {
                    callbackWarning = error
                    callbackFallbackFlag = info?.usingFallbackPort == true
                }
            }
        )
        server = srv

        ServerSocket().use { blocker ->
            blocker.reuseAddress = false
            blocker.bind(InetSocketAddress(0), 1)
            val occupiedPort = blocker.localPort

            val info = srv.start(bindAddress = "127.0.0.1", preferredPort = occupiedPort).getOrThrow()
            assertTrue(srv.isActuallyRunning())
            assertTrue(info.port > 0)
            assertTrue(info.port != occupiedPort)
            assertTrue(info.usingFallbackPort)
            assertTrue(srv.usingFallbackPort)
            assertTrue(callbackFallbackFlag)
            assertTrue(callbackWarning?.contains(occupiedPort.toString()) == true)
        }
    }

    @Test
    fun refreshAdvertisedHost_updatesUrlWithoutDroppingLiveSocket() {
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            }
        )
        server = srv

        val initial = srv.start(bindAddress = "127.0.0.1", preferredPort = 0).getOrThrow()
        assertEquals("127.0.0.1", initial.host)

        val refreshed = srv.refreshAdvertisedHost("192.0.2.42")
        assertEquals("192.0.2.42", refreshed?.host)
        assertEquals("192.0.2.42", srv.serverInfo?.host)
        assertEquals("http://192.0.2.42:${initial.port}/?t=${initial.token}", srv.serverInfo?.url)
        assertEquals(initial.port, srv.serverInfo?.port)
        assertTrue(srv.isActuallyRunning())

        // Ignoring wildcard 0.0.0.0 and blank host updates
        assertEquals("192.0.2.42", srv.refreshAdvertisedHost("0.0.0.0")?.host)
        assertEquals("192.0.2.42", srv.refreshAdvertisedHost("   ")?.host)

        // Live socket still serves traffic on the same port without rebind
        val pingConn = (URL("http://127.0.0.1:${initial.port}/api/ping").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", initial.token)
        }
        assertEquals(200, pingConn.responseCode)

        srv.stop()
        assertFalse(srv.isActuallyRunning())
        assertEquals(null, srv.refreshAdvertisedHost("192.0.2.99"))
    }

    @Test
    fun resolveSubmitDecision_routesActiveWebAndMirrorToInPageSubmit() {
        // Plain text while a WebView input is focused -> in-page submit (NOT DuckDuckGo)
        assertEquals(
            LanRemoteServer.SubmitDecision.IN_PAGE_SUBMIT,
            LanRemoteServer.resolveSubmitDecision(
                rawInput = "mirzapur",
                forceNavigate = false,
                hasActiveTvInput = true,
                wasMirroringToWebInput = false
            )
        )
        // Plain text while mirroring to a WebView input even if focus momentarily dropped -> in-page submit
        assertEquals(
            LanRemoteServer.SubmitDecision.IN_PAGE_SUBMIT,
            LanRemoteServer.resolveSubmitDecision(
                rawInput = "special ops",
                forceNavigate = false,
                hasActiveTvInput = false,
                wasMirroringToWebInput = true
            )
        )
        // Plain text with NO active TV input and NOT mirroring -> DuckDuckGo / navigate
        assertEquals(
            LanRemoteServer.SubmitDecision.NAVIGATE,
            LanRemoteServer.resolveSubmitDecision(
                rawInput = "latest movies",
                forceNavigate = false,
                hasActiveTvInput = false,
                wasMirroringToWebInput = false
            )
        )
        // Explicit https URL always navigates
        assertEquals(
            LanRemoteServer.SubmitDecision.NAVIGATE,
            LanRemoteServer.resolveSubmitDecision(
                rawInput = "https://example.com/watch",
                forceNavigate = false,
                hasActiveTvInput = true,
                wasMirroringToWebInput = true
            )
        )
        // Explicit forceNavigate override navigates even when TV input is focused
        assertEquals(
            LanRemoteServer.SubmitDecision.NAVIGATE,
            LanRemoteServer.resolveSubmitDecision(
                rawInput = "duckduckgo query",
                forceNavigate = true,
                hasActiveTvInput = true,
                wasMirroringToWebInput = true
            )
        )
    }

    @Test
    fun apiType_forwardsForceNavigateFlagToListener() {
        val seen = mutableListOf<Triple<String, Boolean, Boolean>>()
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onTypeWithOptions(text: String, submit: Boolean, forceNavigate: Boolean): String {
                    seen.add(Triple(text, submit, forceNavigate))
                    return if (forceNavigate) "none" else "web"
                }
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            }
        )
        server = srv
        val info = srv.start(bindAddress = "127.0.0.1", preferredPort = 0).getOrThrow()

        assertEquals(
            200,
            post("http://127.0.0.1:${info.port}/api/type", """{"text":"pushpa","submit":true,"forceNavigate":false}""", info.token)
        )
        assertEquals(
            200,
            post("http://127.0.0.1:${info.port}/api/type", """{"text":"https://example.com","submit":true,"forceNavigate":true}""", info.token)
        )
        assertEquals(
            listOf(
                Triple("pushpa", true, false),
                Triple("https://example.com", true, true)
            ),
            seen
        )
    }

    @Test
    fun stalledClientSocket_doesNotBlockConcurrentPingOrState() {
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
                override fun onGetState(): String = """{"title":"LiveTV","isHome":false}"""
            }
        )
        server = srv
        val info = srv.start(bindAddress = "127.0.0.1", preferredPort = 0).getOrThrow()

        // Open a silent socket that sends nothing
        Socket(info.host, info.port).use { _ ->
            val pingConn = (URL("http://${info.host}:${info.port}/api/ping").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1_500
                readTimeout = 1_500
                setRequestProperty("X-Remote-Token", info.token)
            }
            assertEquals(200, pingConn.responseCode)
            assertTrue(pingConn.inputStream.bufferedReader().readText().contains(""""ok":true"""))

            val stateConn = (URL("http://${info.host}:${info.port}/api/state").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1_500
                readTimeout = 1_500
                setRequestProperty("X-Remote-Token", info.token)
            }
            assertEquals(200, stateConn.responseCode)
            assertTrue(stateConn.inputStream.bufferedReader().readText().contains("LiveTV"))
        }
    }

    @Test
    fun start_replacesSavedShorterTokenWithAtLeast16CharToken() {
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            }
        )
        server = srv

        val info = srv.start(bindAddress = "127.0.0.1", preferredPort = 0, existingToken = "AB12CD").getOrThrow()
        assertTrue(info.token.length >= 16)
        assertTrue(info.token != "AB12CD")
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        assertTrue(info.token.all { it in alphabet })
    }

    @Test
    fun allApiRoutes_rejectMissingAndWrongToken() {
        var nowMs = 1_000L
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            },
            clockMs = { nowMs }
        )
        server = srv
        val info = srv.start(bindAddress = "127.0.0.1", preferredPort = 0).getOrThrow()
        val wrong = "WRONGTOKEN123456"

        val getRoutes = listOf("/api/ping", "/api/state", "/api/quick")
        for (route in getRoutes) {
            nowMs += 60_001L
            val missing = getStatus("http://${info.host}:${info.port}$route", token = null)
            assertEquals("Expected 401 for missing token on GET $route", 401, missing)
            nowMs += 60_001L
            val bad = getStatus("http://${info.host}:${info.port}$route", token = wrong)
            assertEquals("Expected 401 for wrong token on GET $route", 401, bad)
        }

        val postRoutes = listOf(
            "/api/navigate" to """{"input":"https://example.com"}""",
            "/api/type" to """{"text":"hi","submit":false}""",
            "/api/pointer" to """{"dx":1,"dy":1,"click":false,"scrollY":0}""",
            "/api/action" to """{"action":"home"}""",
            "/api/tabs" to """{"action":"new"}"""
        )
        for ((route, body) in postRoutes) {
            nowMs += 60_001L
            val missing = post("http://${info.host}:${info.port}$route", body, token = null)
            assertEquals("Expected 401 for missing token on POST $route", 401, missing)
            nowMs += 60_001L
            val bad = post("http://${info.host}:${info.port}$route", body, token = wrong)
            assertEquals("Expected 401 for wrong token on POST $route", 401, bad)
        }
    }

    @Test
    fun authBackoff_throttlesRepeatedFailuresWithoutLockingOutValidToken() {
        var nowMs = 10_000L
        val srv = LanRemoteServer(
            htmlProvider = { "<html>{{SESSION_TOKEN}}</html>" },
            listener = object : LanRemoteServer.Listener {
                override fun onNavigate(input: String) {}
                override fun onType(text: String, submit: Boolean) {}
                override fun onPointer(dx: Float, dy: Float, click: Boolean, scrollY: Float) {}
                override fun onAction(action: String) {}
            },
            clockMs = { nowMs }
        )
        server = srv
        val info = srv.start(bindAddress = "127.0.0.1", preferredPort = 0).getOrThrow()
        val wrong = "BADTOKEN12345678"

        // Unauthenticated GET / without any token must not trigger backoff
        repeat(5) {
            val conn = URL("http://${info.host}:${info.port}/").openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            assertFalse(conn.inputStream.bufferedReader().readText().contains(info.token))
        }

        // First 3 wrong tokens return 401; 3rd starts 500ms backoff
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))

        // Immediate retry with wrong token is backed off (429)
        val throttledConn = (URL("http://${info.host}:${info.port}/api/ping").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", wrong)
        }
        assertEquals(429, throttledConn.responseCode)
        assertTrue((throttledConn.getHeaderField("Retry-After")?.toIntOrNull() ?: 0) >= 1)

        // Valid token still succeeds immediately during backoff and clears failure state
        assertEquals(200, getStatus("http://${info.host}:${info.port}/api/ping", info.token))

        // Backoff state was cleared, so next wrong token returns 401 again (not 429)
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        assertEquals(429, getStatus("http://${info.host}:${info.port}/api/ping", wrong))

        // Advancing past 500ms window allows next attempt (401) and doubles backoff to 1000ms
        nowMs += 500L
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        nowMs += 600L
        assertEquals(429, getStatus("http://${info.host}:${info.port}/api/ping", wrong))
        nowMs += 400L
        assertEquals(401, getStatus("http://${info.host}:${info.port}/api/ping", wrong))

        // Repeated GET /?t=WRONG also triggers backoff without leaking token
        nowMs += 60_001L
        repeat(3) {
            val badHome = URL("http://${info.host}:${info.port}/?t=$wrong").openConnection() as HttpURLConnection
            assertEquals(200, badHome.responseCode)
            assertFalse(badHome.inputStream.bufferedReader().readText().contains(info.token))
        }
        val throttledHome = URL("http://${info.host}:${info.port}/?t=$wrong").openConnection() as HttpURLConnection
        assertEquals(429, throttledHome.responseCode)
    }

    private fun getStatus(urlStr: String, token: String?): Int {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            if (token != null) setRequestProperty("X-Remote-Token", token)
        }
        return conn.responseCode
    }

    private fun post(urlStr: String, body: String, token: String?): Int {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        if (token != null) {
            conn.setRequestProperty("X-Remote-Token", token)
        }
        OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { it.write(body) }
        return conn.responseCode
    }
}
