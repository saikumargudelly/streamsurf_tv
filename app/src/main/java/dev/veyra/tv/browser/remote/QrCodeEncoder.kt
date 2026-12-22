package dev.veyra.tv.browser.remote

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.charset.StandardCharsets

/**
 * Minimal pure-Kotlin QR Code encoder (ISO/IEC 18004, Byte Mode, EC Level L, Versions 1–5).
 * Supports payloads up to 106 UTF-8 bytes with zero external dependencies.
 */
object QrCodeEncoder {

    private data class VersionSpec(
        val version: Int,
        val size: Int,
        val dataCodewords: Int,
        val ecCodewords: Int,
        val alignmentCoords: IntArray
    )

    // Single-block EC Level L specifications (Versions 1..5).
    private val VERSIONS = arrayOf(
        VersionSpec(1, 21, 19, 7, intArrayOf()),
        VersionSpec(2, 25, 34, 10, intArrayOf(6, 18)),
        VersionSpec(3, 29, 55, 15, intArrayOf(6, 22)),
        VersionSpec(4, 33, 80, 20, intArrayOf(6, 26)),
        VersionSpec(5, 37, 108, 26, intArrayOf(6, 30))
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x >= 256) x = x xor 0x11D
        }
        for (i in 255 until 512) {
            GF_EXP[i] = GF_EXP[i - 255]
        }
    }

    /**
     * Encodes [content] into a square boolean matrix (true = dark module, false = light module).
     */
    fun encode(content: String): Array<BooleanArray> {
        val data = content.toByteArray(StandardCharsets.UTF_8)
        val spec = VERSIONS.firstOrNull { data.size + 2 <= it.dataCodewords }
            ?: throw IllegalArgumentException("Payload too long for QR v1-v5 (${data.size} bytes)")

        val dataCodewords = buildDataCodewords(data, spec)
        val ecCodewords = computeReedSolomon(dataCodewords, spec.ecCodewords)
        val allCodewords = IntArray(dataCodewords.size + ecCodewords.size)
        System.arraycopy(dataCodewords, 0, allCodewords, 0, dataCodewords.size)
        System.arraycopy(ecCodewords, 0, allCodewords, dataCodewords.size, ecCodewords.size)

        val size = spec.size
        val baseMatrix = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }

        placeFinderPatterns(baseMatrix, isFunction, size)
        placeTimingPatterns(baseMatrix, isFunction, size)
        placeAlignmentPatterns(baseMatrix, isFunction, spec.alignmentCoords)
        // Dark module at (4*version + 9, 8)
        baseMatrix[4 * spec.version + 9][8] = true
        isFunction[4 * spec.version + 9][8] = true
        reserveFormatInfo(isFunction, size)

        placeDataBits(baseMatrix, isFunction, allCodewords, size)

        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        var bestMatrix: Array<BooleanArray>? = null
        for (mask in 0..7) {
            val candidate = applyMask(baseMatrix, isFunction, mask, size)
            placeFormatInfo(candidate, computeFormatInfoBits(mask), size)
            val score = penaltyScore(candidate, size)
            if (score < bestScore) {
                bestScore = score
                bestMask = mask
                bestMatrix = candidate
            }
        }
        return bestMatrix ?: applyMask(baseMatrix, isFunction, bestMask, size)
    }

    /**
     * Renders [content] into a crisp black-on-white ARGB_8888 [Bitmap] with quiet-zone padding.
     */
    fun renderBitmap(
        content: String,
        moduleSizePx: Int = 12,
        quietZoneModules: Int = 4
    ): Bitmap {
        val matrix = encode(content)
        val n = matrix.size
        val totalModules = n + quietZoneModules * 2
        val dim = totalModules * moduleSizePx
        val pixels = IntArray(dim * dim) { Color.WHITE }

        for (r in 0 until n) {
            val row = matrix[r]
            val pyStart = (r + quietZoneModules) * moduleSizePx
            for (c in 0 until n) {
                if (!row[c]) continue
                val pxStart = (c + quietZoneModules) * moduleSizePx
                for (dy in 0 until moduleSizePx) {
                    val rowOffset = (pyStart + dy) * dim + pxStart
                    for (dx in 0 until moduleSizePx) {
                        pixels[rowOffset + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, dim, dim, Bitmap.Config.ARGB_8888)
    }

    internal fun computeFormatInfoBits(maskPattern: Int): Int {
        // EC Level L = 01
        val data = (0b01 shl 3) or (maskPattern and 0x7)
        var rem = data shl 10
        val poly = 0x537
        for (i in 14 downTo 10) {
            if ((rem ushr i) and 1 != 0) {
                rem = rem xor (poly shl (i - 10))
            }
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun buildDataCodewords(data: ByteArray, spec: VersionSpec): IntArray {
        val bits = StringBuilder(spec.dataCodewords * 8)
        // Byte mode indicator: 0100
        bits.append("0100")
        // Character count indicator (8 bits for versions 1–9)
        appendBits(bits, data.size, 8)
        for (b in data) {
            appendBits(bits, b.toInt() and 0xFF, 8)
        }
        val maxBits = spec.dataCodewords * 8
        val terminatorLen = minOf(4, maxBits - bits.length)
        repeat(terminatorLen) { bits.append('0') }
        while (bits.length % 8 != 0) {
            bits.append('0')
        }

        val out = IntArray(spec.dataCodewords)
        val byteCount = bits.length / 8
        for (i in 0 until byteCount) {
            var v = 0
            val base = i * 8
            for (j in 0 until 8) {
                v = (v shl 1) or if (bits[base + j] == '1') 1 else 0
            }
            out[i] = v
        }
        var padIndex = 0
        for (i in byteCount until spec.dataCodewords) {
            out[i] = if (padIndex % 2 == 0) 0xEC else 0x11
            padIndex++
        }
        return out
    }

    private fun appendBits(sb: StringBuilder, value: Int, bitCount: Int) {
        for (i in bitCount - 1 downTo 0) {
            sb.append(if (((value ushr i) and 1) != 0) '1' else '0')
        }
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun computeReedSolomon(data: IntArray, ecCount: Int): IntArray {
        // Generator polynomial in descending degree order, leading term 1 omitted or included
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) {
            val next = IntArray(gen.size + 1)
            val root = GF_EXP[i]
            for (j in gen.indices) {
                next[j] = next[j] xor gen[j]
                next[j + 1] = next[j + 1] xor gfMul(gen[j], root)
            }
            gen = next
        }

        val rem = IntArray(ecCount)
        for (byte in data) {
            val factor = byte xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecCount - 1)
            rem[ecCount - 1] = 0
            if (factor != 0) {
                for (i in 0 until ecCount) {
                    rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
                }
            }
        }
        return rem
    }

    private fun placeFinderPatterns(
        matrix: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        size: Int
    ) {
        val origins = arrayOf(0 to 0, 0 to (size - 7), (size - 7) to 0)
        for ((row0, col0) in origins) {
            for (dr in -1..7) {
                val r = row0 + dr
                if (r !in 0 until size) continue
                for (dc in -1..7) {
                    val c = col0 + dc
                    if (c !in 0 until size) continue
                    val dark = dr in 0..6 && dc in 0..6 && (
                        dr == 0 || dr == 6 || dc == 0 || dc == 6 ||
                            (dr in 2..4 && dc in 2..4)
                        )
                    matrix[r][c] = dark
                    isFunc[r][c] = true
                }
            }
        }
    }

    private fun placeTimingPatterns(
        matrix: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        size: Int
    ) {
        for (i in 8 until size - 8) {
            val dark = (i % 2 == 0)
            if (!isFunc[6][i]) {
                matrix[6][i] = dark
                isFunc[6][i] = true
            }
            if (!isFunc[i][6]) {
                matrix[i][6] = dark
                isFunc[i][6] = true
            }
        }
    }

    private fun placeAlignmentPatterns(
        matrix: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        coords: IntArray
    ) {
        for (cy in coords) {
            for (cx in coords) {
                // Skip corners overlapping finder patterns
                if (isFunc[cy][cx]) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val r = cy + dr
                        val c = cx + dc
                        val dark = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                        matrix[r][c] = dark
                        isFunc[r][c] = true
                    }
                }
            }
        }
    }

    private fun reserveFormatInfo(isFunc: Array<BooleanArray>, size: Int) {
        for (i in 0..8) {
            if (i != 6) {
                isFunc[8][i] = true
                isFunc[i][8] = true
            }
        }
        for (i in 0 until 8) {
            isFunc[8][size - 1 - i] = true
        }
        for (i in 0 until 7) {
            isFunc[size - 1 - i][8] = true
        }
    }

    private fun placeFormatInfo(matrix: Array<BooleanArray>, bits: Int, size: Int) {
        for (i in 0..5) {
            matrix[8][i] = ((bits ushr (14 - i)) and 1) != 0
        }
        matrix[8][7] = ((bits ushr 8) and 1) != 0
        matrix[8][8] = ((bits ushr 7) and 1) != 0
        matrix[7][8] = ((bits ushr 6) and 1) != 0
        for (i in 9..14) {
            matrix[14 - i][8] = ((bits ushr (14 - i)) and 1) != 0
        }

        // Second copy
        for (i in 0..6) {
            matrix[size - 1 - i][8] = ((bits ushr (14 - i)) and 1) != 0
        }
        for (i in 7..14) {
            matrix[8][size - 15 + i] = ((bits ushr (14 - i)) and 1) != 0
        }
    }

    private fun placeDataBits(
        matrix: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        codewords: IntArray,
        size: Int
    ) {
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var upward = true
        var col = size - 1
        while (col > 0) {
            if (col == 6) col-- // Skip vertical timing column
            for (step in 0 until size) {
                val r = if (upward) size - 1 - step else step
                for (dc in 0..1) {
                    val c = col - dc
                    if (isFunc[r][c]) continue
                    val dark = if (bitIdx < totalBits) {
                        val cw = codewords[bitIdx ushr 3]
                        ((cw ushr (7 - (bitIdx and 7))) and 1) != 0
                    } else {
                        false
                    }
                    matrix[r][c] = dark
                    bitIdx++
                }
            }
            upward = !upward
            col -= 2
        }
    }

    private fun applyMask(
        base: Array<BooleanArray>,
        isFunc: Array<BooleanArray>,
        mask: Int,
        size: Int
    ): Array<BooleanArray> {
        val out = Array(size) { r -> base[r].copyOf() }
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (isFunc[r][c]) continue
                val flip = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> ((r / 2) + (c / 3)) % 2 == 0
                    5 -> ((r * c) % 2) + ((r * c) % 3) == 0
                    6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
                    7 -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
                    else -> false
                }
                if (flip) out[r][c] = !out[r][c]
            }
        }
        return out
    }

    private fun penaltyScore(matrix: Array<BooleanArray>, size: Int): Int {
        var score = 0
        // Rule 1: runs of 5+ same color in rows and columns
        for (r in 0 until size) {
            var run = 1
            for (c in 1 until size) {
                if (matrix[r][c] == matrix[r][c - 1]) {
                    run++
                } else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (c in 0 until size) {
            var run = 1
            for (r in 1 until size) {
                if (matrix[r][c] == matrix[r - 1][c]) {
                    run++
                } else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        // Rule 2: 2x2 blocks of same color
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val v = matrix[r][c]
                if (matrix[r][c + 1] == v && matrix[r + 1][c] == v && matrix[r + 1][c + 1] == v) {
                    score += 3
                }
            }
        }
        return score
    }
}
