package com.qcby.vehiclecontrol.legacy

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Self-contained ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level M, Versions 1..10).
 * Zero third-party dependencies so offline APK builds stay lightweight.
 */
internal object QrCodeEncoder {
    private data class VersionSpec(
        val version: Int,
        val totalDataCodewords: Int,
        val eccPerBlock: Int,
        val blocks1: Int,
        val dataPerBlock1: Int,
        val blocks2: Int,
        val dataPerBlock2: Int,
        val alignCenters: IntArray
    )

    // ISO/IEC 18004 Table 9 (ECC Level M) for Versions 1..10 (supports up to 213 UTF-8 bytes)
    private val SPECS = arrayOf(
        VersionSpec(1, 16, 10, 1, 16, 0, 0, intArrayOf()),
        VersionSpec(2, 28, 16, 1, 28, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 44, 26, 1, 44, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 64, 18, 2, 32, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 86, 24, 2, 43, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 108, 16, 4, 27, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 124, 18, 4, 31, 0, 0, intArrayOf(6, 22, 38)),
        VersionSpec(8, 154, 22, 2, 38, 2, 39, intArrayOf(6, 24, 42)),
        VersionSpec(9, 182, 22, 3, 36, 2, 37, intArrayOf(6, 26, 46)),
        VersionSpec(10, 216, 26, 4, 43, 1, 44, intArrayOf(6, 28, 50))
    )

    // Precomputed 15-bit Format Information strings for ECC Level M (00) and masks 0..7
    private val FORMAT_INFO_M = intArrayOf(
        0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0
    )

    // Precomputed 18-bit Version Information strings for Versions 7..10
    private val VERSION_INFO = intArrayOf(
        0x07C94, 0x085BC, 0x09A99, 0x0A4D3
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

    private fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val factor = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsRemainder(data: ByteArray, eccLen: Int): ByteArray {
        val gen = rsGenerator(eccLen)
        val rem = IntArray(eccLen)
        for (byte in data) {
            val factor = (byte.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, eccLen - 1)
            rem[eccLen - 1] = 0
            for (j in 0 until eccLen) {
                rem[j] = rem[j] xor gfMul(gen[j + 1], factor)
            }
        }
        return ByteArray(eccLen) { rem[it].toByte() }
    }

    fun encodeMatrix(text: String): Array<BooleanArray> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS.firstOrNull { s ->
            val countBits = if (s.version <= 9) 8 else 16
            val capacityBits = s.totalDataCodewords * 8
            4 + countBits + bytes.size * 8 <= capacityBits
        } ?: throw IllegalArgumentException("QR payload too long (${bytes.size} bytes)")

        val dataCodewords = buildDataCodewords(bytes, spec)
        val finalCodewords = interleaveWithEcc(dataCodewords, spec)
        val size = spec.version * 4 + 17

        val isFunction = Array(size) { BooleanArray(size) }
        val base = Array(size) { BooleanArray(size) }
        placeFunctionPatterns(base, isFunction, spec)
        placeDataBits(base, isFunction, finalCodewords)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestMatrix: Array<BooleanArray>? = null
        for (mask in 0..7) {
            val candidate = Array(size) { r -> base[r].copyOf() }
            applyMask(candidate, isFunction, mask)
            writeFormatInfo(candidate, FORMAT_INFO_M[mask])
            val penalty = penaltyScore(candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestMatrix = candidate
            }
        }
        val result = bestMatrix!!
        writeFormatInfo(result, FORMAT_INFO_M[bestMask])
        return result
    }

    fun renderBitmap(text: String, pixelSize: Int = 720, quietModules: Int = 4): Bitmap {
        val matrix = encodeMatrix(text)
        val count = matrix.size
        val totalModules = count + quietModules * 2
        val scale = maxOf(4, pixelSize / totalModules)
        val imgSize = totalModules * scale
        val pixels = IntArray(imgSize * imgSize) { Color.WHITE }
        for (r in 0 until count) {
            val pyBase = (r + quietModules) * scale
            for (c in 0 until count) {
                if (!matrix[r][c]) continue
                val pxBase = (c + quietModules) * scale
                for (dy in 0 until scale) {
                    val rowOff = (pyBase + dy) * imgSize + pxBase
                    for (dx in 0 until scale) {
                        pixels[rowOff + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, imgSize, imgSize, Bitmap.Config.ARGB_8888)
    }

    private fun buildDataCodewords(payload: ByteArray, spec: VersionSpec): ByteArray {
        val bits = ArrayList<Boolean>(spec.totalDataCodewords * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add(((value ushr i) and 1) != 0)
        }
        pushBits(0b0100, 4) // Byte mode
        pushBits(payload.size, if (spec.version <= 9) 8 else 16)
        for (b in payload) pushBits(b.toInt() and 0xFF, 8)
        val maxBits = spec.totalDataCodewords * 8
        val terminator = minOf(4, maxBits - bits.size)
        pushBits(0, terminator)
        while (bits.size % 8 != 0) bits.add(false)
        var padByte = 0xEC
        while (bits.size < maxBits) {
            pushBits(padByte, 8)
            padByte = if (padByte == 0xEC) 0x11 else 0xEC
        }
        return ByteArray(spec.totalDataCodewords) { i ->
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or if (bits[i * 8 + b]) 1 else 0
            }
            v.toByte()
        }
    }

    private fun interleaveWithEcc(data: ByteArray, spec: VersionSpec): ByteArray {
        val blocks = ArrayList<ByteArray>(spec.blocks1 + spec.blocks2)
        val eccs = ArrayList<ByteArray>(spec.blocks1 + spec.blocks2)
        var offset = 0
        repeat(spec.blocks1) {
            val blk = data.copyOfRange(offset, offset + spec.dataPerBlock1)
            offset += spec.dataPerBlock1
            blocks.add(blk)
            eccs.add(rsRemainder(blk, spec.eccPerBlock))
        }
        repeat(spec.blocks2) {
            val blk = data.copyOfRange(offset, offset + spec.dataPerBlock2)
            offset += spec.dataPerBlock2
            blocks.add(blk)
            eccs.add(rsRemainder(blk, spec.eccPerBlock))
        }
        val maxData = maxOf(spec.dataPerBlock1, spec.dataPerBlock2)
        val total = spec.totalDataCodewords + blocks.size * spec.eccPerBlock
        val out = ByteArray(total)
        var pos = 0
        for (i in 0 until maxData) {
            for (blk in blocks) {
                if (i < blk.size) out[pos++] = blk[i]
            }
        }
        for (i in 0 until spec.eccPerBlock) {
            for (ecc in eccs) {
                out[pos++] = ecc[i]
            }
        }
        return out
    }

    private fun placeFunctionPatterns(m: Array<BooleanArray>, fn: Array<BooleanArray>, spec: VersionSpec) {
        val n = m.size
        fun setFn(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until n && c in 0 until n) {
                m[r][c] = dark
                fn[r][c] = true
            }
        }
        fun placeFinder(r0: Int, c0: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val dark = dr in 0..6 && dc in 0..6 &&
                        (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4))
                    setFn(r0 + dr, c0 + dc, dark)
                }
            }
        }
        placeFinder(0, 0)
        placeFinder(0, n - 7)
        placeFinder(n - 7, 0)

        for (i in 8 until n - 8) {
            setFn(6, i, i % 2 == 0)
            setFn(i, 6, i % 2 == 0)
        }
        setFn(n - 8, 8, true) // Dark module

        for (r in spec.alignCenters) {
            for (c in spec.alignCenters) {
                if ((r <= 8 && c <= 8) || (r <= 8 && c >= n - 8) || (r >= n - 8 && c <= 8)) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dark = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                        setFn(r + dr, c + dc, dark)
                    }
                }
            }
        }

        // Reserve format info cells
        for (i in 0..8) {
            if (i != 6) {
                setFn(8, i, false)
                setFn(i, 8, false)
            }
        }
        for (i in 0..7) setFn(8, n - 1 - i, false)
        for (i in 0..6) setFn(n - 1 - i, 8, false)

        if (spec.version >= 7) {
            val bits = VERSION_INFO[spec.version - 7]
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                val a = n - 11 + i % 3
                val b = i / 3
                setFn(b, a, dark)
                setFn(a, b, dark)
            }
        }
    }

    private fun placeDataBits(m: Array<BooleanArray>, fn: Array<BooleanArray>, codewords: ByteArray) {
        val n = m.size
        var bitIndex = 0
        val totalBits = codewords.size * 8
        var col = n - 1
        var upward = true
        while (col > 0) {
            if (col == 6) col--
            for (step in 0 until n) {
                val row = if (upward) n - 1 - step else step
                for (dx in 0..1) {
                    val c = col - dx
                    if (!fn[row][c]) {
                        val dark = if (bitIndex < totalBits) {
                            ((codewords[bitIndex ushr 3].toInt() ushr (7 - (bitIndex and 7))) and 1) != 0
                        } else {
                            false
                        }
                        m[row][c] = dark
                        bitIndex++
                    }
                }
            }
            col -= 2
            upward = !upward
        }
    }

    private fun applyMask(m: Array<BooleanArray>, fn: Array<BooleanArray>, mask: Int) {
        val n = m.size
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (fn[r][c]) continue
                val invert = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> ((r / 2) + (c / 3)) % 2 == 0
                    5 -> ((r * c) % 2) + ((r * c) % 3) == 0
                    6 -> ((((r * c) % 2) + ((r * c) % 3)) % 2) == 0
                    else -> ((((r + c) % 2) + ((r * c) % 3)) % 2) == 0
                }
                if (invert) m[r][c] = !m[r][c]
            }
        }
    }

    private fun writeFormatInfo(m: Array<BooleanArray>, bits: Int) {
        val n = m.size
        fun bit(i: Int) = ((bits ushr i) and 1) != 0
        for (i in 0..5) m[8][i] = bit(14 - i)
        m[8][7] = bit(8)
        m[8][8] = bit(7)
        m[7][8] = bit(6)
        for (i in 0..5) m[5 - i][8] = bit(5 - i)
        for (i in 0..7) m[8][n - 1 - i] = bit(i)
        for (i in 0..6) m[n - 1 - i][8] = bit(14 - i)
    }

    private fun penaltyScore(m: Array<BooleanArray>): Int {
        val n = m.size
        var score = 0
        // Rule 1: runs of 5+
        for (r in 0 until n) {
            var runRow = 1
            var runCol = 1
            for (c in 1 until n) {
                if (m[r][c] == m[r][c - 1]) {
                    runRow++
                    if (runRow == 5) score += 3 else if (runRow > 5) score++
                } else runRow = 1
                if (m[c][r] == m[c - 1][r]) {
                    runCol++
                    if (runCol == 5) score += 3 else if (runCol > 5) score++
                } else runCol = 1
            }
        }
        // Rule 2: 2x2 blocks
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val v = m[r][c]
                if (v == m[r][c + 1] && v == m[r + 1][c] && v == m[r + 1][c + 1]) score += 3
            }
        }
        // Rule 3: finder-like patterns
        fun hasFinder(line: BooleanArray, idx: Int): Boolean {
            if (idx + 10 >= line.size) return false
            val p1 = line[idx] && !line[idx + 1] && line[idx + 2] && line[idx + 3] && line[idx + 4] &&
                !line[idx + 5] && line[idx + 6] && !line[idx + 7] && !line[idx + 8] && !line[idx + 9] && !line[idx + 10]
            val p2 = !line[idx] && !line[idx + 1] && !line[idx + 2] && !line[idx + 3] && line[idx + 4] &&
                !line[idx + 5] && line[idx + 6] && line[idx + 7] && line[idx + 8] && !line[idx + 9] && line[idx + 10]
            return p1 || p2
        }
        val colLine = BooleanArray(n)
        for (r in 0 until n) {
            for (c in 0 until n) colLine[c] = m[c][r]
            for (i in 0..n - 11) {
                if (hasFinder(m[r], i)) score += 40
                if (hasFinder(colLine, i)) score += 40
            }
        }
        // Rule 4: dark ratio
        var dark = 0
        for (r in 0 until n) for (c in 0 until n) if (m[r][c]) dark++
        val pct = dark * 100 / (n * n)
        score += (kotlin.math.abs(pct - 50) / 5) * 10
        return score
    }
}
