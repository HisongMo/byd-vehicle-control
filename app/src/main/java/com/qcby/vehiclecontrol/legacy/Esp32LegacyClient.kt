package com.qcby.vehiclecontrol.legacy

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class Esp32LegacyClient(
    private val target: Target,
    private val openConnection: (URL) -> HttpURLConnection = {
        it.openConnection(Proxy.NO_PROXY) as HttpURLConnection
    }
) {
    class Target private constructor(val ip: String, private val lanCode: String?) {
        internal fun authorization(): String? = lanCode?.let {
            val credentials = "admin:$it".toByteArray(Charsets.UTF_8)
            try {
                "Basic " + Base64.getEncoder().encodeToString(credentials)
            } finally {
                credentials.fill(0)
            }
        }

        companion object {
            const val HOTSPOT_IP = "192.168.4.1"
            private val ipv4Pattern = Regex("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")

            fun hotspot(): Target = Target(HOTSPOT_IP, null)

            fun lan(ip: String, code: String): Target {
                require(isPrivateIpv4(ip)) { "请输入私有网段的 IPv4 地址，端口固定为 80。" }
                require(code.isNotBlank() && code.length <= 128 && code.none { it.isISOControl() }) {
                    "请输入有效的开发板 LAN 口令。"
                }
                return Target(ip, code)
            }

            private fun isPrivateIpv4(ip: String): Boolean {
                if (!ipv4Pattern.matches(ip)) return false
                val octets = ip.split('.').map(String::toInt)
                if (octets.any { it > 255 }) return false
                val (first, second) = octets
                return first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168
            }
        }
    }

    data class Status(
        val ready: Boolean,
        val hasSeed: Boolean,
        val seedSize: Int,
        val mode: String,
        val carMac: String,
        val partition: String,
        val seedMode: String = "",
        val keyFamily: String = "",
        val dkReady: Boolean = false,
        val keyWriteVersion: Int = 0,
        val storageReady: Boolean = true,
        val carAddrType: Int = 0
    ) {
        val seedBuiltin: Boolean
            get() = seedMode == "builtin" || (hasSeed && seedSize == 0)
    }

    data class DkConfig(
        val carMac: String,
        val carAddrType: Int,
        val keySlot: Int,
        val dkHex: String,
        val protocol: Int = 1,
        val expireTime: Long? = null
    ) {
        init {
            require(LegacyKeyConfig.normalizeMac(carMac) == carMac) { "车机 MAC 格式无效。" }
            require(carAddrType in -1..1) { "车机地址类型无效。" }
            require(expireTime == null || expireTime in 1L..9007199254740991L) { "有效期无效。" }
            require(keySlot in 0..255) { "密钥槽位（Key Slot）必须在 0–255 之间。" }
            require(dkHex.length in 2..64 && dkHex.length % 2 == 0 && dkHex.matches(Regex("[0-9a-f]+"))) {
                "DK 密钥必须为 2–64 位偶数长度十六进制字符串。"
            }
            require(protocol in 0..255) { "协议版本号无效。" }
        }

        override fun toString() = "DkConfig(slot=$keySlot, addrType=$carAddrType, dkLen=${dkHex.length / 2})"

        companion object {
            fun fromInput(
                macInput: String,
                addrType: Int,
                slotInput: Int,
                dkInput: String,
                protocol: Int = 1,
                expireTime: Long? = null
            ): DkConfig {
                val normalizedMac = LegacyKeyConfig.normalizeMac(macInput)
                    ?: throw IllegalArgumentException("请输入有效的 12 位车机 MAC。")
                val normalizedDk = dkInput.trim().lowercase(java.util.Locale.ROOT)
                return DkConfig(normalizedMac, addrType, slotInput, normalizedDk, protocol, expireTime?.takeIf { it > 0L })
            }
        }
    }

    data class DkStatus(
        val configured: Boolean,
        val ready: Boolean,
        val active: Boolean,
        val carMac: String,
        val carAddrType: Int,
        val keySlot: Int,
        val dkLen: Int,
        val protocol: Int,
        val expireTime: Long?,
        val keyFamily: String
    )

    data class DkAuthResult(
        val ok: Boolean,
        val stage: String,
        val message: String,
        val status: Int?,
        val elapsedMs: Long
    )

    sealed interface WriteResult {
        val status: Status

        data class SeedRequired(override val status: Status) : WriteResult
        data class Verified(override val status: Status) : WriteResult
    }

    data class SeedResult(val status: Status, val uploaded: Boolean)

    class BoardError(message: String, val httpStatus: Int? = null, val connectionLost: Boolean = false) :
        IOException(message)

    private fun parseJson(input: InputStream): JSONObject = try {
        JSONObject(readStatus(input))
    } catch (_: JSONException) {
        throw BoardError("开发板响应格式异常，无法确认结果。")
    }

    private fun readBoard(): JSONObject = request("/api/status", read = ::parseJson)

    fun status(): Status = parseStatus(readBoard())

    private fun parseStatus(root: JSONObject): Status = try {
        val legacy = root.getJSONObject("legacy")
        val dkObj = root.optJSONObject("dk")
        Status(
            legacy.get("ready") as? Boolean ?: throw JSONException("Invalid readiness"),
            legacy.get("hasSeed") as? Boolean ?: throw JSONException("Invalid seed status"),
            legacy.getInt("seedSize"), legacy.getString("mode"), legacy.getString("carMac"),
            root.getJSONObject("firmware").getString("partition"), legacy.optString("seedMode", ""),
            root.optString("keyFamily", ""), dkObj?.optBoolean("ready", false) ?: false,
            root.optInt("keyWriteVersion", 0), root.optBoolean("keyStorageReady", true),
            legacy.optInt("carAddrType", 0)
        )
    } catch (_: JSONException) {
        throw BoardError("开发板状态响应格式异常，请确认固件版本。")
    }

    private fun checkSupport(root: JSONObject) {
        if (root.opt("keyStorageReady") == false)
            throw BoardError("开发板钥匙存储待恢复，请重启开发板并检查状态。")
        if (root.opt("keyWriteVersion") != 1 || root.opt("keyStorageReady") != true)
            throw BoardError("当前固件不支持写入校验，请先升级开发板至 v2.3.0 或更新版本。")
    }

    private fun resolveAddress(requested: Int, current: JSONObject?, mac: String): Int {
        if (requested in 0..1) return requested
        val previous = current?.opt("carMac") as? String ?: throw BoardError("无法读取原车机地址，请核对开发板。")
        if (!mac.equals(previous, ignoreCase = true)) return 0
        return (current.opt("carAddrType") as? Int)?.takeIf { it in 0..1 }
            ?: throw BoardError("未取得原地址类型，请手动选择 Public 或 Random。")
    }

    private fun ByteArray.hex(): String = buildString(size * 2) {
        val digits = "0123456789abcdef"
        for (v in this@hex) {
            append(digits[(v.toInt() and 255) ushr 4])
            append(digits[v.toInt() and 15])
        }
    }

    private fun verifiedWrite(
        family: String, contentType: String, body: ByteArray, canonical: String, expected: Map<String, Any?>
    ): JSONObject {
        val writeId = ByteArray(16).also { random.nextBytes(it) }.hex()
        fun verify(reply: JSONObject, full: Boolean) {
            checkSupport(reply)
            val record = if (full) reply.optJSONObject(family) else reply
            if (reply.opt("keyWriteId") != writeId || reply.opt("keyFamily") != family ||
                (full && reply.opt("activeKey") != family) ||
                (!full && family == "legacy" && reply.opt("ok") != true) || record == null
            ) throw BoardError("未确认本次写入或钥匙未启用，请核对开发板当前配置。")
            for ((field, value) in expected) {
                val actual = record.opt(field)
                val matches = when (value) {
                    null -> actual === JSONObject.NULL
                    is Long -> (actual is Long && actual == value) || (actual is Int && actual.toLong() == value)
                    else -> actual == value
                }
                if (!matches) throw BoardError("开发板回读不一致（$field），未确认写入，请核对当前配置。")
            }
        }

        val message = canonical.toByteArray(Charsets.US_ASCII)
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(writeId.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
            val header = "$writeId.${mac.doFinal(message).hex()}"
            val reply = try {
                request("/api/$family/config", contentType, body.size, 15_000,
                    proof = header, body = { it.write(body) }, read = ::parseJson)
            } catch (e: BoardError) {
                if (!e.connectionLost) throw e
                null // Never repeat a POST if the acknowledgement was lost.
            }
            if (reply != null) verify(reply, false)
        } finally {
            message.fill(0)
            body.fill(0)
        }
        val after = try {
            readBoard()
        } catch (e: BoardError) {
            throw BoardError("已提交写入，回读失败，结果待确认。未自动重发。", e.httpStatus)
        }
        verify(after, true)
        return after
    }

    fun write(config: LegacyKeyConfig): WriteResult {
        val before = readBoard()
        val status = parseStatus(before)
        if (!status.hasSeed) return WriteResult.SeedRequired(status)
        return WriteResult.Verified(writeConfig(config, before))
    }

    fun writeConfig(config: LegacyKeyConfig, before: JSONObject = readBoard()): Status {
        checkSupport(before)
        val current = before.optJSONObject("legacy")
        if (current?.opt("hasSeed") != true) throw BoardError("老钥匙算法尚未就绪，请先检查固件。")
        val addr = resolveAddress(config.addrType, current, config.mac)
        val preconnect = current.opt("carMac") != config.mac || current.opt("preconnect") != false
        val expected = mapOf("ready" to true, "active" to true, "hasSeed" to true, "hasUid" to true,
            "hasPwd" to true, "pwdLen" to 14, "carMac" to config.mac, "carAddrType" to addr,
            "mode" to config.mode.wireValue, "preconnect" to preconnect)
        return parseStatus(verifiedWrite("legacy", "text/plain; charset=utf-8", config.requestBody(addr, preconnect),
            config.verificationText(addr, preconnect), expected))
    }

    fun writeDkConfig(config: DkConfig): DkStatus {
        val before = readBoard()
        checkSupport(before)
        val addr = resolveAddress(config.carAddrType, before.optJSONObject("dk"), config.carMac)
        val payload = JSONObject()
            .put("carMac", config.carMac).put("carAddrType", addr).put("keySlot", config.keySlot)
            .put("dk", config.dkHex).put("protocol", config.protocol)
            .put("expireTime", config.expireTime ?: JSONObject.NULL).put("activate", true).put("verify", true)
        val canonical = "qcby-key-v1|dk|${config.carMac}|$addr|${config.keySlot}|${config.protocol}|" +
            "${config.expireTime ?: 0L}|${config.dkHex}"
        val expected = mapOf("configured" to true, "ready" to true, "active" to true, "carMac" to config.carMac,
            "carAddrType" to addr, "keySlot" to config.keySlot, "dkLen" to config.dkHex.length / 2,
            "protocol" to config.protocol, "expireTime" to config.expireTime)
        verifiedWrite("dk", "application/json; charset=utf-8", payload.toString().toByteArray(Charsets.UTF_8),
            canonical, expected)
        return DkStatus(true, true, true, config.carMac, addr, config.keySlot, config.dkHex.length / 2,
            config.protocol, config.expireTime, "dk")
    }

    fun testDkAuth(): DkAuthResult {
        val body = "{}".toByteArray(Charsets.UTF_8)
        val responseText = request(
            "/api/dk/test-auth",
            "application/json; charset=utf-8",
            body.size,
            35_000,
            body = { it.write(body) }
        ) { readStatus(it) }
        return try {
            val obj = JSONObject(responseText)
            DkAuthResult(
                ok = obj.optBoolean("ok", false),
                stage = obj.optString("stage", ""),
                message = obj.optString("message", ""),
                status = if (obj.has("status") && !obj.isNull("status")) obj.optInt("status") else null,
                elapsedMs = obj.optLong("elapsedMs", 0L)
            )
        } catch (_: JSONException) {
            throw BoardError("开发板新钥匙鉴权响应格式异常。")
        }
    }

    fun uploadSeed(source: InputStream, cacheDirectory: File, replace: Boolean): SeedResult {
        val snapshot = File.createTempFile("legacy-seed-", ".bin", cacheDirectory)
        try {
            snapshot.outputStream().use { output ->
                val header = ByteArray(SEED_MAGIC.size)
                var offset = 0
                while (offset < header.size) {
                    val count = source.read(header, offset, header.size - offset)
                    if (count < 0) throw BoardError("种子表文件必须为 262,272 B。")
                    offset += count
                }
                if (!header.contentEquals(SEED_MAGIC)) throw BoardError("种子表文件头必须为 BYDSEED1。")
                output.write(header)
                val buffer = ByteArray(8192)
                var remaining = SEED_SIZE - header.size
                while (remaining > 0) {
                    checkInterrupted()
                    val count = source.read(buffer, 0, minOf(buffer.size, remaining))
                    if (count < 0) throw BoardError("种子表文件必须为 262,272 B。")
                    output.write(buffer, 0, count)
                    remaining -= count
                }
                if (source.read() != -1) throw BoardError("种子表文件必须为 262,272 B。")
            }
            val before = status()
            if (before.hasSeed && !replace) return SeedResult(before, false)
            request("/api/legacy/seed", "application/octet-stream", SEED_SIZE, 45_000, body = { output ->
                snapshot.inputStream().use { input -> input.copyTo(output) }
            }) { }
            val verified = verifyStatus("开发板已接受种子表，复查失败")
            if (!verified.hasSeed || verified.seedSize != SEED_SIZE) {
                throw BoardError("开发板已接受种子表，复查时种子表未就绪。")
            }
            return SeedResult(verified, true)
        } finally {
            snapshot.delete()
        }
    }

    private fun verifyStatus(message: String): Status = try {
        status()
    } catch (error: BoardError) {
        throw BoardError("$message。${error.message}", error.httpStatus)
    }

    private fun <T> request(
        path: String,
        contentType: String? = null,
        length: Int = 0,
        readTimeoutMs: Int = 8_000,
        proof: String? = null,
        body: ((OutputStream) -> Unit)? = null,
        read: (InputStream) -> T
    ): T {
        checkInterrupted()
        var connection: HttpURLConnection? = null
        try {
            val http = openConnection(URL("http", target.ip, 80, path))
            connection = http
            http.connectTimeout = 5_000
            http.readTimeout = readTimeoutMs
            http.instanceFollowRedirects = false
            http.useCaches = false
            target.authorization()?.let { http.setRequestProperty("Authorization", it) }
            if (body != null) {
                http.requestMethod = "POST"
                http.doOutput = true
                http.setRequestProperty("X-QCBY-Local", "1")
                http.setRequestProperty("Content-Type", contentType)
                if (proof != null) http.setRequestProperty("X-QCBY-Write", proof)
                http.setFixedLengthStreamingMode(length)
                http.outputStream.use(body)
            }
            val response = http.responseCode
            if (response !in 200..299) throw httpError(response)
            return http.inputStream.use(read)
        } catch (error: BoardError) {
            throw error
        } catch (_: SocketTimeoutException) {
            throw BoardError("连接开发板超时，请检查网络后重试。", connectionLost = true)
        } catch (_: IOException) {
            throw BoardError("无法与开发板通信，请检查 Wi-Fi 和目标 IP。", connectionLost = true)
        } finally {
            connection?.disconnect()
        }
    }

    private fun readStatus(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toString("UTF-8")
            if (output.size() + count > 65_536) throw BoardError("开发板状态响应过大。")
            output.write(buffer, 0, count)
        }
    }

    private fun httpError(code: Int): BoardError = BoardError(
        when (code) {
            in 300..399 -> "开发板返回重定向，请核对目标 IP。"
            400 -> "开发板拒绝了配置或文件，请核对三要素和种子表。"
            401 -> "开发板拒绝访问，请核对 LAN 口令。"
            403 -> "开发板拒绝当前网络来源，请连接板子热点或同一局域网。"
            408 -> "开发板接收超时，请检查 Wi-Fi 后重试。"
            409 -> "开发板正在控车、升级或维护，请稍后重试。"
            415 -> "开发板不接受种子表的文件类型。"
            500 -> "开发板保存失败，请检查固件和分区。"
            else -> "开发板请求失败（HTTP $code）。"
        }, code
    )

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("操作已取消。")
    }

    companion object {
        private val random = SecureRandom()
        const val SEED_SIZE = 262_272
        private val SEED_MAGIC = "BYDSEED1".toByteArray(Charsets.US_ASCII)
    }
}
