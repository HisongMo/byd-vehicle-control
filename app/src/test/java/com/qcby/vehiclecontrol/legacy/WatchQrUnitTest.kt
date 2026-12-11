package com.qcby.vehiclecontrol.legacy

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

object WatchQrUnitTest {
    @JvmStatic
    fun main(args: Array<String>) {
        // 1. WatchCipher fixed vectors
        val cipherErr = WatchCipher.selftest()
        require(cipherErr.isEmpty()) { "WatchCipher selftest failed: $cipherErr" }

        // 2. WatchChan.wrapDevice fixed vector
        val wrapped = WatchChan.wrapDevice("{\"a\":1}", null, "1758800000000")
        val expectedWrap =
            "{\"a\":1,\"ostype\":\"and\",\"imei\":\"BANGCLE01234\",\"mac\":\"00:00:00:00:00:00\"," +
                "\"model\":\"WATCH\",\"sdk\":\"35\",\"serviceTime\":\"1758800000000\",\"mod\":\"Xiaomi\"," +
                "\"checkcode\":\"9991925181762596d46bc8da347d2fff\"}"
        require(wrapped == expectedWrap) { "wrapDevice mismatch: $wrapped" }

        // 3. Password hex & Base64 normalization
        val hexPwd = "00112233445566778899aabbccddeeff"
        require(WatchKeyExtractor.resolvePwd28Hex(hexPwd) == "00112233445566778899AABBCCDD")
        val b64Pwd = WatchPy.b64e(ByteArray(16) { (it + 1).toByte() })
        require(WatchKeyExtractor.resolvePwd28Hex(b64Pwd) == "0102030405060708090A0B0C0D0E")
        require(WatchKeyExtractor.resolvePwd28Hex("short") == "")

        // 4. QrCodeEncoder cross-verified with ZXing QRCodeReader across Versions 1..10
        val payloads = listOf(
            "HELLO",                                                                 // V1
            "watchQRCode://yangwang=SEC_PRE1234567890",                              // V3
            "watchQRCode://yangwang=SEC_PRE0123456789abcdef0123456789abcdef",        // V5 (typical real UUID!)
            "watchQRCode://yangwang=SEC_PRE" + "a1b2c3d4e5f6".repeat(6),             // V6
            "watchQRCode://yangwang=SEC_PRE" + "0123456789abcdef".repeat(6),         // V7 (version info bits!)
            "watchQRCode://yangwang=SEC_PRE" + "0123456789abcdef".repeat(10)         // V10 (16-bit byte count!)
        )
        val reader = QRCodeReader()
        for (payload in payloads) {
            val matrix = QrCodeEncoder.encodeMatrix(payload)
            val quiet = 4
            val scale = 4
            val total = (matrix.size + quiet * 2) * scale
            val pixels = IntArray(total * total) { 0xFFFFFFFF.toInt() }
            for (r in matrix.indices) {
                for (c in matrix.indices) {
                    if (!matrix[r][c]) continue
                    for (dy in 0 until scale) {
                        val rowOff = ((r + quiet) * scale + dy) * total + (c + quiet) * scale
                        for (dx in 0 until scale) pixels[rowOff + dx] = 0xFF000000.toInt()
                    }
                }
            }
            val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(total, total, pixels)))
            val decoded = reader.decode(bitmap).text
            require(decoded == payload) { "QR decode mismatch: expected=$payload got=$decoded" }
        }
        println("WATCH_QR_UNIT_PASS cipher=5/5 wrapDevice=OK pwdNorm=OK qrZxingDecode=${payloads.size}/${payloads.size}")
    }
}
