package com.qcby.vehiclecontrol.legacy

import org.json.JSONObject
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

object WatchQrUnitTest {
    @JvmStatic
    fun main(args: Array<String>) {
        checkProtocolSummary()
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

    private fun checkProtocolSummary() {
        val secret = "AABBCCDDEEFF11223344556677889900"
        val password = "0123456789ABCDEF0123456789AB"
        val vehicle = JSONObject("""{
            "watchBlueToothKeyStatInfo":{"dk":"$secret","empowerBluetoothKeyNo":0},
            "authBluetoothProtocol":1,"authBluetoothProtocolState":0,
            "bluetoothMacAddress":"aabbccddeeff","empowerExpireTime":"1799999999000",
            "vin":"VIN_PRIVATE","phone":"13812345678","token":"TOKEN_PRIVATE",
            "blueToothPassword":"$password"
        }""")
        val status = JSONObject("""{"dk":"","keySlot":null}""")
        val result = checkNotNull(WatchKeyExtractor.extract(vehicle, status))
        check(result.keyFamily == "dk" && result.dkHexLen == 32 && result.keySlot == 0)
        check(result.carMac == "AA:BB:CC:DD:EE:FF" && result.expireTime == 1799999999000L)
        check(result.phoneCandidates.isEmpty() && result.password28Hex.isEmpty())
        val summary = JSONObject(result.diagnosticsJson)
        check(summary.getInt("state") == 0 && summary.getInt("protocol") == 1)
        check(summary.getInt("vinLen") == 11 && summary.getInt("keySlot") == 0)
        for (value in listOf(secret, password, "13812345678", "VIN_PRIVATE", "TOKEN_PRIVATE",
            result.carMac, "aabbccddeeff")) {
            check(!result.diagnosticsJson.contains(value, ignoreCase = true))
            check(!result.toString().contains(value, ignoreCase = true))
        }
        for (name in listOf("dkey", "dKey", "digitalKey", "bluetoothDk", "watchDk")) {
            val blue = JSONObject("""{"watchBluetoothDto":[{"$name":"ff","keyNo":"255"}]}""")
            val scan = checkNotNull(WatchKeyExtractor.extract(status, blue))
            check(scan.keyFamily == "dk" && scan.dkHexLen == 2 && scan.keySlot == 255)
        }
        check(WatchKeyExtractor.extract(status, null)?.family == "dk_unissued")
        check(WatchKeyExtractor.extract(null, JSONObject().put("authBluetoothProtocol", 1))?.family == "dk_unissued")
        for (invalid in listOf("abc", "aa bb", "zz", "00".repeat(33))) {
            check(WatchKeyExtractor.extract(JSONObject().put("dk", invalid), null)?.family == "unknown")
        }
        val stale = JSONObject().put("carMac", "02:00:00:00:00:02").put("keySlot", 7).put("authBluetoothProtocol", 1)
        val issuing = JSONObject().put("carMac", "02:00:00:00:00:03").put("keySlot", 9).put("dk", secret)
            .put("authBluetoothProtocol", 0)
        for (previous in listOf(stale, JSONObject(stale.toString()).put("carMac", issuing.getString("carMac")))) {
            val chosen = checkNotNull(WatchKeyExtractor.extract(previous, issuing))
            check(chosen.carMac == "02:00:00:00:00:03" && chosen.keySlot == 9 && chosen.protocol == 0)
        }
        val partial = checkNotNull(WatchKeyExtractor.extract(stale, JSONObject().put("dk", secret)))
        check(partial.carMac.isEmpty() && partial.keySlot == null)
        val siblingData = JSONObject().put("vehicles", org.json.JSONArray().put(stale).put(
            JSONObject().put("dk", secret).put("carMac", issuing.getString("carMac"))))
        check(checkNotNull(WatchKeyExtractor.extract(null, siblingData)).keySlot == null)
        val conflict = checkNotNull(WatchKeyExtractor.extract(issuing, JSONObject().put("dk", "aa")))
        check(conflict.family == "conflict" && conflict.dkHex.isEmpty() && !conflict.diagnosticsJson.contains(secret))
        vehicle.remove("watchBlueToothKeyStatInfo")
        val legacy = checkNotNull(WatchKeyExtractor.extract(vehicle, status))
        check(legacy.family == "legacy" && legacy.password28Hex == password && legacy.ownerPhone == "13812345678")
    }
}
