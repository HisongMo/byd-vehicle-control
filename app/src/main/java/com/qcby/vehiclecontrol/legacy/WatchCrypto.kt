package com.qcby.vehiclecontrol.legacy

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object WatchPy {
    private const val HEX = "0123456789abcdef"

    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun value(o: Any?): String = when (o) {
        null -> "null"
        is String -> quote(o)
        is Boolean -> if (o) "true" else "false"
        is Number -> o.toString()
        is Map<*, *> -> o.entries.joinToString(", ", "{", "}") { (k, v) ->
            quote(k.toString()) + ": " + value(v)
        }
        is Iterable<*> -> o.joinToString(", ", "[", "]") { value(it) }
        else -> quote(o.toString())
    }

    fun obj(vararg pairs: Pair<String, Any?>): String =
        pairs.joinToString(", ", "{", "}") { (k, v) -> quote(k) + ": " + value(v) }

    fun bytesToHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 15])
        }
        return sb.toString()
    }

    fun bytesToHexUpper(b: ByteArray): String = bytesToHex(b).uppercase()

    fun hexToBytes(s: String): ByteArray {
        val t = s.trim()
        require(t.length % 2 == 0) { "invalid hex length" }
        val out = ByteArray(t.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(t[i * 2], 16)
            val lo = Character.digit(t[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex char" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun b64d(s: String): ByteArray {
        val cleaned = s.filter { !it.isWhitespace() }
        val pad = (4 - cleaned.length % 4) % 4
        val fixed = if (pad > 0) cleaned + "=".repeat(pad) else cleaned
        return Base64.getDecoder().decode(fixed)
    }

    fun b64e(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

    fun s(v: Any?): String = if (v == null) "" else v.toString()
}

internal object WatchCipher {
    private val ZERO16 = ByteArray(16)

    fun obfMd5(s: String): String = obfMd5(s.toByteArray(Charsets.UTF_8))

    fun obfMd5(s: ByteArray): String {
        val d = MessageDigest.getInstance("MD5").digest(s)
        val out = ByteArray(16)
        System.arraycopy(d, 12, out, 0, 4)
        System.arraycopy(d, 4, out, 4, 4)
        System.arraycopy(d, 8, out, 8, 4)
        System.arraycopy(d, 0, out, 12, 4)
        return WatchPy.bytesToHex(out)
    }

    fun hmacSha256Hex(text: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return WatchPy.bytesToHexUpper(mac.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    private fun key32(keyB64: String): ByteArray {
        val raw = WatchPy.b64d(keyB64)
        return if (raw.size >= 32) raw.copyOf(32) else raw + ByteArray(32 - raw.size)
    }

    fun aes256CbcEncryptBase64Key(plain: String, keyB64: String): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32(keyB64), "AES"), IvParameterSpec(ZERO16))
        return WatchPy.bytesToHexUpper(c.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    fun aes256CbcDecryptBase64Key(cipherHex: String, keyB64: String): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32(keyB64), "AES"), IvParameterSpec(ZERO16))
        return String(c.doFinal(WatchPy.hexToBytes(cipherHex)), Charsets.UTF_8)
    }

    fun buildWatchSign(params: Map<String, String>, signKey: String): String {
        val sb = StringBuilder()
        for (k in params.keys.sorted()) {
            if (k == "sign") continue
            sb.append(k).append('=').append(params[k]).append('&')
        }
        sb.append("password=").append(signKey)
        return hmacSha256Hex(sb.toString(), signKey)
    }

    fun selftest(): String {
        val sb = StringBuilder()
        fun chk(name: String, got: String, exp: String) {
            if (got != exp) sb.append(name).append(" mismatch; ")
        }
        chk("obfMd5(abc)", obfMd5("abc"), "28e17f723cd24fb0d6963f7d90015098")
        chk("obfMd5(hello)", obfMd5("hello"), "1017c592bc4b2a76b9719d915d41402a")
        chk(
            "hmacSha256Hex",
            hmacSha256Hex("hello", "key"),
            "9307B3B915EFB5171FF14D8CB55FBCC798C6C0EF1456D66DED1A6AA723A58B7B"
        )
        val kb = WatchPy.b64e(ByteArray(32) { it.toByte() })
        chk(
            "aes256Cbc",
            aes256CbcEncryptBase64Key("HELLO-WORLD-1234", kb),
            "EE4CA93AFD4C8B1E460DFB559D69889A27053AAF1B5C487D3611E5FC45843380"
        )
        chk(
            "buildWatchSign",
            buildWatchSign(
                linkedMapOf("watchImei" to "AAA", "reqTimestamp" to "123", "watchModel" to "WATCH"),
                "AAA"
            ),
            "AFAFD978485984C510133463F9C8B3470DB017A0FF273BCB22CCBC9B116DEC91"
        )
        return sb.toString()
    }
}

internal object WatchChan {
    private val ZERO16 = ByteArray(16)

    @Volatile private var ready = false
    @Volatile private var initErr = ""
    private var pre: Map<String, IntArray> = emptyMap()
    private var keys: Map<String, String> = emptyMap()

    val isReady: Boolean get() = ready
    val lastError: String get() = initErr

    val DEVICE_DEFAULT: Map<String, String> = linkedMapOf(
        "ostype" to "and",
        "imei" to "BANGCLE01234",
        "mac" to "00:00:00:00:00:00",
        "model" to "WATCH",
        "sdk" to "35",
        "mod" to "Xiaomi"
    )

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        try {
            val preTxt = context.assets.open("byd/predata_tables.json")
                .use { it.readBytes().toString(Charsets.UTF_8) }
            val preObj = JSONObject(preTxt)
            val preMap = HashMap<String, IntArray>()
            val it1 = preObj.keys()
            while (it1.hasNext()) {
                val k = it1.next()
                val arr = preObj.getJSONArray(k)
                val v = IntArray(arr.length()) { i -> arr.getInt(i) }
                require(v.size == 256) { "$k size=${v.size}" }
                preMap[k] = v
            }
            pre = preMap

            val keyTxt = context.assets.open("byd/wb_keys.json")
                .use { it.readBytes().toString(Charsets.UTF_8) }
            val keyObj = JSONObject(keyTxt)
            val keyMap = HashMap<String, String>()
            val it2 = keyObj.keys()
            while (it2.hasNext()) {
                val k = it2.next()
                keyMap[k] = keyObj.getString(k)
            }
            keys = keyMap

            com.wbsk.CryptoTool.ensureLoaded()
            if (!com.wbsk.CryptoTool.isLoaded()) {
                throw IllegalStateException("原生加密库加载失败：" + com.wbsk.CryptoTool.lastError())
            }
            ready = true
            initErr = ""
        } catch (t: Throwable) {
            ready = false
            initErr = t.javaClass.simpleName + ": " + (t.message ?: "init failed")
        }
    }

    private fun requireReady() {
        check(ready) { "加密通道未就绪：$initErr" }
    }

    private fun mapBytes(b: ByteArray, table: String): ByteArray {
        val t = pre.getValue(table)
        return ByteArray(b.size) { t[b[it].toInt() and 0xFF].toByte() }
    }

    private fun in1(b: ByteArray): ByteArray {
        val t = pre.getValue("T_PRE_DATA_IN1")
        val out = ByteArray(b.size + 256)
        for (i in b.indices) out[i] = t[b[i].toInt() and 0xFF].toByte()
        return out
    }

    private fun out1(b: ByteArray, n0: Int): ByteArray {
        val t = pre.getValue("T_PRE_DATA_OUT1")
        var n = n0
        val out = ByteArray(n)
        for (k in 0 until n) out[k] = t[b[k].toInt() and 0xFF].toByte()
        var p = out[n - 1].toInt() and 0xFF
        if (p == 0) p = 256
        if (n > p) n -= p
        return out.copyOf(n)
    }

    fun appendField(body: String, key: String, value: String): String = when {
        body.endsWith("]") -> body.substring(0, body.length - 2) + ",\"$key\":\"$value\"}]"
        body.endsWith("}") -> body.substring(0, body.length - 1) + ",\"$key\":\"$value\"}"
        else -> body
    }

    fun wrapDevice(body: String, device: Map<String, String>? = null, serviceTime: String? = null): String {
        val d = LinkedHashMap(DEVICE_DEFAULT)
        device?.let { d.putAll(it) }
        val st = serviceTime ?: System.currentTimeMillis().toString()
        var b = body
        for (k in listOf("ostype", "imei", "mac", "model", "sdk")) {
            b = appendField(b, k, d[k].orEmpty())
        }
        b = appendField(b, "serviceTime", st)
        b = appendField(b, "mod", d["mod"].orEmpty())
        b = appendField(b, "checkcode", WatchCipher.obfMd5(b))
        return b
    }

    fun b(msg: String, prefix: String = "F", device: Map<String, String>? = null, serviceTime: String? = null): String {
        requireReady()
        val variant = if (prefix == "S") 1 else 0
        val body = wrapDevice(msg, device, serviceTime)
        val x = mapBytes(body.toByteArray(Charsets.UTF_8), "T_PRE_DATA_IN0")
        val y = com.wbsk.CryptoTool.aesEncryptByteArr(x, keys.getValue("wb_enc$variant"), mapBytes(ZERO16, "T_PRE_IV0"))
        return prefix + WatchPy.b64e(mapBytes(y, "T_PRE_DATA_OUT0"))
    }

    fun c(cipher: String): String {
        requireReady()
        if (cipher.isEmpty()) return ""
        val head = cipher[0]
        val variant = if (head == 'S') 1 else 0
        val b64 = if (head == 'F' || head == 'S') cipher.substring(1) else cipher
        val cBytes = WatchPy.b64d(b64)
        val x = in1(cBytes)
        val y = com.wbsk.CryptoTool.aesDecryptByteArr(x, keys.getValue("wb_dec$variant"), mapBytes(ZERO16, "T_PRE_IV1"))
        return String(out1(y, cBytes.size), Charsets.UTF_8)
    }

    fun selftest(context: Context): String {
        init(context)
        if (!ready) return "通道未就绪：$initErr"
        val errs = StringBuilder()
        fun chk(name: String, got: String, exp: String) {
            if (got != exp) errs.append(name).append(" 校验不通过；")
        }
        val cipherSelf = WatchCipher.selftest()
        if (cipherSelf.isNotEmpty()) errs.append(cipherSelf)
        val e1 = b("hello", "F", null, "1758800000000")
        chk("ct.b(hello)", e1, "FsFbBBn9/qw4cYEF9S1Jk6w==")
        chk("ct.c(roundtrip)", c(e1), "hello")
        val wrapped = wrapDevice("{\"a\":1}", null, "1758800000000")
        chk(
            "wrapDevice",
            wrapped,
            "{\"a\":1,\"ostype\":\"and\",\"imei\":\"BANGCLE01234\",\"mac\":\"00:00:00:00:00:00\"," +
                "\"model\":\"WATCH\",\"sdk\":\"35\",\"serviceTime\":\"1758800000000\",\"mod\":\"Xiaomi\"," +
                "\"checkcode\":\"9991925181762596d46bc8da347d2fff\"}"
        )
        val e2 = b("{\"appVersion\":\"470\",\"softType\":\"0\"}", "F", null, "1758800000000")
        chk(
            "ct.b(appVersion)",
            e2,
            "FcP2mCMhuTTclKaBGJg2MyZx7Q4RxJlCF3oCp9UIvXPuGeLOFQ93P3Bu3wi0Ev+ODGvQBZ4HBclNJyg+TYablWIHzl4" +
                "If8W5t6+rKcVkdz+IlNblRvIUfDfpN0TkdmZVK/ASxT3zWQcj0IFjsE64pkd0JnaOBlqb5M+PrAYZW0lsIPvtGd" +
                "2yPgEz49/FN4QOm5sGhkURJJ/3HvWHEXYy0hDqNbc+eUeJMWANHzEUs036cdkZOetMBQGYLyvJzKn806gvh1Vozi" +
                "7foo+0hn1yT16g9HdSjVLMGbrCMJ5pSK7M="
        )
        return errs.toString()
    }
}
