package dev.veyra.tv.browser.remote

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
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
                    return """{"title":"HiAnime","url":"https://hianime.to","isHome":false,"toolbarOpen":true,"fullscreen":false,"playing":true,"muted":false,"inputFocused":true}"""
                }
            }
        )
        server = srv

        val startRes = srv.start(bindAddress = "127.0.0.1")
        assertTrue(startRes.isSuccess)
        val info = startRes.getOrThrow()
        assertEquals(6, info.token.length)
        assertTrue(srv.isRunning)

        // GET / injects session token and sends strict no-store Cache-Control
        val htmlConn = URL("http://${info.host}:${info.port}/?t=${info.token}").openConnection() as HttpURLConnection
        assertEquals(200, htmlConn.responseCode)
        assertEquals("no-store, no-cache, must-revalidate", htmlConn.getHeaderField("Cache-Control"))
        val htmlBody = htmlConn.inputStream.bufferedReader().readText()
        assertEquals("<html>${info.token}</html>", htmlBody)

        // GET /manifest.json and /icon.svg work without token
        val manifestConn = URL("http://${info.host}:${info.port}/manifest.json").openConnection() as HttpURLConnection
        assertEquals(200, manifestConn.responseCode)
        assertTrue(manifestConn.inputStream.bufferedReader().readText().contains("standalone"))
        val iconConn = URL("http://${info.host}:${info.port}/icon.svg").openConnection() as HttpURLConnection
        assertEquals(200, iconConn.responseCode)
        assertTrue(iconConn.inputStream.bufferedReader().readText().contains("#8F94FF"))

        // GET /api/state requires auth
        val unauthState = (URL("http://${info.host}:${info.port}/api/state").openConnection() as HttpURLConnection).responseCode
        assertEquals(401, unauthState)
        val stateConn = (URL("http://${info.host}:${info.port}/api/state").openConnection() as HttpURLConnection).apply {
            setRequestProperty("X-Remote-Token", info.token)
        }
        assertEquals(200, stateConn.responseCode)
        assertEquals("no-store, no-cache, must-revalidate", stateConn.getHeaderField("Cache-Control"))
        assertTrue(stateConn.inputStream.bufferedReader().readText().contains("HiAnime"))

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
            post("http://${info.host}:${info.port}/api/navigate", """{"input":"hianime.to"}""", info.token)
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

        // Unknown action -> 400
        assertEquals(
            400,
            post("http://${info.host}:${info.port}/api/action", """{"action":"invalid"}""", info.token)
        )

        assertEquals(
            listOf(
                "nav:hianime.to",
                "type:naruto:true",
                "type:none:false",
                "ptr:12.5:-4.0:true:20.0",
                "act:play_pause",
                "act:seek_back",
                "act:dpad_center"
            ),
            calls
        )

        srv.stop()
        assertFalse(srv.isRunning)
        assertEquals("", srv.sessionToken)

        // Restarting with existingToken preserves the session token
        val restartRes = srv.start(bindAddress = "127.0.0.1", preferredPort = info.port, existingToken = info.token)
        assertTrue(restartRes.isSuccess)
        assertEquals(info.token, restartRes.getOrThrow().token)
        srv.stop()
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
