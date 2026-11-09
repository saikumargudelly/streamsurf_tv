package dev.veyra.tv.browser.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class NextDnsResolverTest {

    private lateinit var resolver: NextDnsResolver

    @Before
    fun setUp() {
        resolver = NextDnsResolver("https://dns.nextdns.io/test_profile/dns-query")
        resolver.clearCache()
    }

    @Test
    fun testLocalhostBypass() {
        val resLocalhost = resolver.resolve("localhost")
        assertNotNull(resLocalhost.address)
        assertTrue(resLocalhost.address!!.isLoopbackAddress)
        assertFalse(resLocalhost.isBlocked)

        val resIpv4Loopback = resolver.resolve("127.0.0.1")
        assertNotNull(resIpv4Loopback.address)
        assertTrue(resIpv4Loopback.address!!.isLoopbackAddress)
        assertFalse(resIpv4Loopback.isBlocked)

        val resIpv6Loopback = resolver.resolve("::1")
        assertNotNull(resIpv6Loopback.address)
        assertTrue(resIpv6Loopback.address!!.isLoopbackAddress)
        assertFalse(resIpv6Loopback.isBlocked)
    }

    @Test
    fun testDirectIpAddressBypass() {
        val res = resolver.resolve("8.8.8.8")
        assertNotNull(res.address)
        assertEquals("8.8.8.8", res.address!!.hostAddress)
        assertFalse(res.isBlocked)
        assertFalse(res.fromCache)
    }

    @Test
    fun testEmptyAndBlankHostnameHandling() {
        val emptyRes = resolver.resolve("")
        assertNull(emptyRes.address)
        assertFalse(emptyRes.isBlocked)

        val blankRes = resolver.resolve("   ")
        assertNull(blankRes.address)
        assertFalse(blankRes.isBlocked)
    }

    @Test
    fun testCacheOperations() {
        resolver.clearCache()
        // Localhost bypass does not populate remote cache
        val localRes = resolver.resolve("localhost")
        assertFalse(localRes.fromCache)
    }
}

