package dev.veyra.tv.browser.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeEncoderTest {

    @Test
    fun formatInfoBits_matchStandardEcLevelL() {
        assertEquals(0x77C4, QrCodeEncoder.computeFormatInfoBits(0))
        assertEquals(0x72F3, QrCodeEncoder.computeFormatInfoBits(1))
        assertEquals(0x7DAA, QrCodeEncoder.computeFormatInfoBits(2))
        assertEquals(0x789D, QrCodeEncoder.computeFormatInfoBits(3))
        assertEquals(0x662F, QrCodeEncoder.computeFormatInfoBits(4))
        assertEquals(0x6318, QrCodeEncoder.computeFormatInfoBits(5))
        assertEquals(0x6C41, QrCodeEncoder.computeFormatInfoBits(6))
        assertEquals(0x6976, QrCodeEncoder.computeFormatInfoBits(7))
    }

    @Test
    fun encode_remoteUrl_selectsValidVersionAndFinderPatterns() {
        val url = "http://192.168.1.42:8765/?t=AB12CD"
        val matrix = QrCodeEncoder.encode(url)
        // 34 bytes -> Version 3 (29x29)
        assertEquals(29, matrix.size)
        assertEquals(29, matrix[0].size)

        // Verify top-left, top-right, bottom-left finder corners are dark
        assertTrue(matrix[0][0])
        assertTrue(matrix[0][6])
        assertTrue(matrix[6][0])
        assertTrue(matrix[3][3])
        assertFalse(matrix[1][1])

        val last = matrix.size - 1
        assertTrue(matrix[0][last])
        assertTrue(matrix[last][0])
        // Verify dark module at (4*version + 9, 8) = (21, 8)
        assertTrue(matrix[21][8])
    }

    @Test
    fun encode_longestRemoteUrlWithMaxIpv4PortAndToken_succeeds() {
        val url = "http://255.255.255.255:65535/?t=${"A".repeat(LanRemoteServer.DEFAULT_TOKEN_LENGTH)}"
        assertEquals(48, url.toByteArray(Charsets.UTF_8).size)
        val matrix = QrCodeEncoder.encode(url)
        // 48 bytes -> Version 3 (29x29)
        assertEquals(29, matrix.size)
        assertEquals(29, matrix[0].size)
        assertTrue(matrix[0][0])
        assertTrue(matrix[0][6])
        assertTrue(matrix[6][0])
        assertTrue(matrix[3][3])
        assertFalse(matrix[1][1])
        val last = matrix.size - 1
        assertTrue(matrix[0][last])
        assertTrue(matrix[last][0])
        assertTrue(matrix[21][8])
    }

    @Test
    fun encode_shortPayload_usesVersion1() {
        val matrix = QrCodeEncoder.encode("http://a.co")
        assertEquals(21, matrix.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun encode_tooLongPayload_throws() {
        QrCodeEncoder.encode("x".repeat(120))
    }
}
