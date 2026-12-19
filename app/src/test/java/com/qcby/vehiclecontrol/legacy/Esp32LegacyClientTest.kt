package com.qcby.vehiclecontrol.legacy

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** Runs on JDK 17 with the repository's offline Kotlin and org.json jars. */
object Esp32LegacyClientTest {
    private val phone = "0".repeat(11)
    private val password = "ab".repeat(14)
    private const val mac = "02:00:00:00:00:01"
    private const val code = "test-fixture"

    @JvmStatic
    fun main(args: Array<String>) {
        testInputs()
        testConfigurationAndAuth()
        testDkConfigAndAuth()
        testSeedUpload()
        testErrorsAndRedirect()
        println("PASS: input validation, ESP32 Legacy+DK configuration, seed upload, and HTTP error handling")
    }

    private fun testInputs() {
        check(LegacyKeyConfig.normalizeMac("02-00-00-00-00-a1") == "02:00:00:00:00:A1")
        check(LegacyKeyConfig.normalizeMac("020000000001") == mac)
        for (invalid in listOf("", "00:00:00:00:00:00", "02:00-00:00:00:01", "02:00:00:00:00:0g")) {
            check(LegacyKeyConfig.normalizeMac(invalid) == null)
        }
        for (invalid in listOf("", phone.drop(1), phone + "0", " $phone", "０".repeat(11))) {
            expect<IllegalArgumentException> { LegacyKeyConfig.fromInput(mac, invalid, password, LegacyMode.BLE_FIRST) }
        }
        for (invalid in listOf("", password + "f", password.replace('a', 'z'), "$password\n")) {
            expect<IllegalArgumentException> { LegacyKeyConfig.fromInput(mac, phone, invalid, LegacyMode.BLE_FIRST) }
        }
        for (invalid in listOf("203.0.113.8", "127.0.0.1", "172.15.3.1", "172.32.1.1", "192.168.256.1",
            "192.168.01.1", "192.168.1.1:8080", "192.168.1.1/", "localhost", "::1")) {
            expect<IllegalArgumentException> { Esp32LegacyClient.Target.lan(invalid, code) }
        }
        for (valid in listOf("192.168.1.3", "10.0.1.2", "172.16.3.4", "172.31.3.4")) {
            check(Esp32LegacyClient.Target.lan(valid, code).ip == valid)
        }
        expect<IllegalArgumentException> { Esp32LegacyClient.Target.lan("192.168.1.3", "") }
    }

    private fun testConfigurationAndAuth() = FakeBoard().use { board ->
        val hotspot = board.client(Esp32LegacyClient.Target.hotspot())
        val config = LegacyKeyConfig.fromInput(mac, phone, password, LegacyMode.BLE_FIRST)
        check(!hotspot.status().hasSeed)
        check(hotspot.write(config) is Esp32LegacyClient.WriteResult.SeedRequired)
        check(board.events == listOf("GET /api/status", "GET /api/status"))
        board.hasSeed = true
        board.events.clear()
        val written = hotspot.write(config)
        check(written is Esp32LegacyClient.WriteResult.Verified)
        check(written.status.ready && written.status.hasSeed)
        check(written.status.seedSize == Esp32LegacyClient.SEED_SIZE && written.status.partition == "ota_0")
        check(board.events == listOf("GET /api/status", "POST /api/legacy/config", "GET /api/status"))

        board.requiredAuth = "Basic " + Base64.getEncoder().encodeToString("admin:$code".toByteArray())
        val lan = board.client(Esp32LegacyClient.Target.lan("192.168.1.135", code))
        board.expectedMode = LegacyMode.BLE_ONLY.wireValue
        check(lan.write(LegacyKeyConfig.fromInput(mac, phone, password, LegacyMode.BLE_ONLY)).status.ready)
        board.confirmWrite = false
        board.expectedMode = LegacyMode.BLE_FIRST.wireValue
        val unverified = expect<Esp32LegacyClient.BoardError> { lan.write(config) }
        check(unverified.message.orEmpty().contains("未确认"))

        board.confirmWrite = true
        board.seedBuiltin = true
        board.events.clear()
        val seedless = lan.write(config)
        check(seedless is Esp32LegacyClient.WriteResult.Verified)
        check(seedless.status.ready && seedless.status.hasSeed && seedless.status.seedBuiltin)
        check(seedless.status.seedSize == 0 && seedless.status.seedMode == "builtin")
        check(board.events == listOf("GET /api/status", "POST /api/legacy/config", "GET /api/status"))
    }

    private fun testDkConfigAndAuth() = FakeBoard().use { board ->
        expect<IllegalArgumentException> { Esp32LegacyClient.DkConfig.fromInput(mac, 0, -1, "00112233445566778899aabbccddeeff") }
        expect<IllegalArgumentException> { Esp32LegacyClient.DkConfig.fromInput(mac, 0, 256, "00112233445566778899aabbccddeeff") }
        expect<IllegalArgumentException> { Esp32LegacyClient.DkConfig.fromInput(mac, 0, 1, "abc") }
        expect<IllegalArgumentException> { Esp32LegacyClient.DkConfig.fromInput(mac, 2, 1, "aabb") }
        val dkHex = "0123456789abcdef0123456789abcdef"
        val cfg0 = Esp32LegacyClient.DkConfig.fromInput(mac, 0, 0, dkHex.uppercase(), 1, 1799999999000L)
        check(cfg0.dkHex == dkHex && cfg0.keySlot == 0 && !cfg0.toString().contains(dkHex))

        val lan = Esp32LegacyClient.Target.lan("192.168.1.3", code)
        board.requiredAuth = "Basic " + Base64.getEncoder().encodeToString("admin:$code".toByteArray())
        val client = board.client(lan)
        val status = client.writeDkConfig(cfg0)
        check(status.configured && status.ready && status.keySlot == 0 && status.dkLen == 16 && status.keyFamily == "dk")
        check(board.events == listOf("GET /api/status", "POST /api/dk/config", "GET /api/status"))
        for ((field, value) in listOf("active" to false, "carMac" to "", "carAddrType" to true,
            "configured" to false, "keySlot" to 1, "protocol" to 0, "dkLen" to 15,
            "expireTime" to JSONObject.NULL, "keyWriteId" to "stale", "keyFamily" to "legacy")) {
            board.override = field to value
            expect<Esp32LegacyClient.BoardError> { client.writeDkConfig(cfg0) }
        }
        board.override = null
        board.oldFirmware = true
        board.events.clear()
        expect<Esp32LegacyClient.BoardError> { client.writeDkConfig(cfg0) }
        check(board.events == listOf("GET /api/status"))
        board.oldFirmware = false
        val random = cfg0.copy(carAddrType = 1)
        check(client.writeDkConfig(random).carAddrType == 1)
        check(client.writeDkConfig(cfg0.copy(carAddrType = -1)).carAddrType == 1)

        val authOk = client.testDkAuth()
        check(authOk.ok && authOk.stage == "D8_auth" && authOk.status == 1 && authOk.elapsedMs == 612L)
        board.dkAuthOk = false
        val authFail = client.testDkAuth()
        check(!authFail.ok && authFail.stage == "D6_exchange" && authFail.status == 2)

        board.responseCode = 409
        board.responsePath = "/api/dk/test-auth"
        val busyErr = expect<Esp32LegacyClient.BoardError> { client.testDkAuth() }
        check(busyErr.httpStatus == 409)
    }

    private fun testSeedUpload() = FakeBoard().use { board ->
        val client = board.client(Esp32LegacyClient.Target.hotspot())
        val cache = Files.createTempDirectory("qcby-seed-test-").toFile()
        try {
            val valid = seedBytes()
            val badMagic = valid.clone().apply { this[0] = 0 }
            val short = valid.copyOf(valid.size - 1)
            val long = valid.copyOf(valid.size + 1)
            for (bad in listOf(badMagic, short, long)) {
                expect<Esp32LegacyClient.BoardError> { upload(client, bad, cache) }
                check(board.events.isEmpty()) { "Invalid seed reached the board" }
            }
            val uploaded = upload(client, valid, cache)
            check(uploaded.uploaded && uploaded.status.hasSeed)
            check(board.events == listOf("GET /api/status", "POST /api/legacy/seed", "GET /api/status"))
            val config = LegacyKeyConfig.fromInput(mac, phone, password, LegacyMode.BLE_FIRST)
            check(client.write(config) is Esp32LegacyClient.WriteResult.Verified)
            board.events.clear()
            check(!upload(client, valid, cache).uploaded)
            check(board.events == listOf("GET /api/status"))
            board.responseCode = 415
            board.responsePath = "/api/legacy/seed"
            val rejected = expect<Esp32LegacyClient.BoardError> { upload(client, valid, cache, replace = true) }
            check(rejected.httpStatus == 415)
            board.responseCode = 200
            check(upload(client, valid, cache, replace = true).uploaded)
            check(cache.list().orEmpty().isEmpty()) { "Seed snapshot was not removed" }
        } finally {
            check(cache.delete())
        }
    }

    private fun testErrorsAndRedirect() = FakeBoard().use { board ->
        board.requiredAuth = "Basic " + Base64.getEncoder().encodeToString("admin:$code".toByteArray())
        val target = Esp32LegacyClient.Target.lan("10.0.0.4", code)
        val client = board.client(target)
        for (status in listOf(400, 401, 403, 408, 409, 415, 500, 302, 307)) {
            board.events.clear()
            board.responseCode = status
            val error = expect<Esp32LegacyClient.BoardError> { client.status() }
            check(error.httpStatus == status && !error.message.orEmpty().contains(code))
            check(!error.message.orEmpty().contains("response-body-fixture"))
            check(board.events == listOf("GET /api/status")) { "Request followed a redirect" }
        }
        val config = LegacyKeyConfig.fromInput(mac, phone, password, LegacyMode.BLE_FIRST)
        board.responsePath = "/api/legacy/config"
        board.hasSeed = true
        for (status in listOf(409, 307)) {
            board.events.clear()
            board.responseCode = status
            val rejected = expect<Esp32LegacyClient.BoardError> { client.write(config) }
            check(rejected.httpStatus == status)
            check(board.events == listOf("GET /api/status", "POST /api/legacy/config"))
        }
        board.responseCode = 200
        board.statusOverride = "{}"
        expect<Esp32LegacyClient.BoardError> { client.status() }
        val timeout = Esp32LegacyClient(target) { throw SocketTimeoutException("response-body-fixture") }
        val timeoutError = expect<Esp32LegacyClient.BoardError> { timeout.status() }
        check(timeoutError.message.orEmpty().contains("超时"))
        check(!timeoutError.message.orEmpty().contains("response-body-fixture"))
    }

    private fun upload(client: Esp32LegacyClient, bytes: ByteArray, cache: File, replace: Boolean = false) =
        bytes.inputStream().use { client.uploadSeed(it, cache, replace) }

    private fun seedBytes() = ByteArray(Esp32LegacyClient.SEED_SIZE) { (it % 251).toByte() }.apply {
        "BYDSEED1".toByteArray().copyInto(this)
    }

    private inline fun <reified T : Throwable> expect(block: () -> Unit): T {
        try {
            block()
        } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        error("Expected ${T::class.simpleName}")
    }

    private class FakeBoard : AutoCloseable {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var hasSeed = false
        @Volatile var seedBuiltin = false
        @Volatile var requiredAuth: String? = null
        @Volatile var responseCode = 200
        @Volatile var responsePath: String? = null
        @Volatile var expectedMode = "ble_first"
        @Volatile var confirmWrite = true
        @Volatile var dkAuthOk = true
        @Volatile var statusOverride: String? = null
        @Volatile var oldFirmware = false
        @Volatile var override: Pair<String, Any>? = null
        private var family = "none"
        private var writeId = ""
        private var dk = JSONObject().put("carMac", "").put("carAddrType", 0)
        private var configured = false
        private fun envelope(record: JSONObject): JSONObject {
            if (!oldFirmware) record.put("keyWriteVersion", 1).put("keyStorageReady", true)
                .put("keyWriteId", writeId)
            return record.put("keyFamily", family)
        }

        private fun legacy(): JSONObject = JSONObject()
            .put("mode", mode).put("ready", hasSeed && configured && confirmWrite)
            .put("hasSeed", hasSeed).put("hasUid", configured).put("hasPwd", configured)
            .put("pwdLen", if (configured) 14 else 0).put("active", family == "legacy")
            .put("carAddrType", 0).put("preconnect", true)
            .put("seedSize", if (seedBuiltin) 0 else if (hasSeed) Esp32LegacyClient.SEED_SIZE else 0)
            .put("seedMode", if (seedBuiltin) "builtin" else "")
            .put("carMac", if (configured) mac else "")

        private fun receipt(request: HttpExchange, name: String, canonical: String) {
            val header = request.requestHeaders.getFirst("X-QCBY-Write")
            val nonce = header.substringBefore(".")
            check(nonce.length == 32 && nonce != writeId)
            val hmac = javax.crypto.Mac.getInstance("HmacSHA256")
            hmac.init(javax.crypto.spec.SecretKeySpec(nonce.toByteArray(), "HmacSHA256"))
            val expected = hmac.doFinal(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
            check(header.substringAfter(".") == expected)
            writeId = nonce
            family = name
        }
        private var mode = "ble_first"
        private val handlerFailure = AtomicReference<Throwable>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/", ::handle)
            start()
        }

        fun client(target: Esp32LegacyClient.Target) = Esp32LegacyClient(target) { actual ->
            check(actual.host == target.ip && actual.protocol == "http" && actual.port == 80)
            URL("http", "127.0.0.1", server.address.port, actual.file)
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection
        }

        private fun handle(exchange: HttpExchange) = exchange.use { request ->
            try {
                val path = request.requestURI.path
                events.add("${request.requestMethod} $path")
                check(request.requestHeaders.getFirst("Authorization") == requiredAuth)
                if (responseCode != 200 && (responsePath == null || responsePath == path)) {
                    request.requestBody.use { it.readAllBytes() }
                    if (responseCode in 300..399) request.responseHeaders.set("Location", "/redirect-trap")
                    respond(request, responseCode, "response-body-fixture")
                    return@use
                }
                when (path) {
                    "/api/status" -> {
                        check(request.requestMethod == "GET")
                        val status = envelope(JSONObject()).put("activeKey", family)
                            .put("legacy", legacy()).put("dk", dk)
                            .put("firmware", JSONObject().put("partition", "ota_0"))
                        respond(request, 200, statusOverride ?: status.toString())
                    }
                    "/api/legacy/config" -> {
                        val body = checkPost(request, "text/plain; charset=utf-8")
                        check(body.size <= 159 && body.none { it == 0.toByte() })
                        val expected = "verify=1\nmode=$expectedMode\ncar_mac=$mac\ncar_addr_type=0\n" +
                            "uid11=$phone\npwd14=${password.uppercase()}\npreconnect=1\n"
                        check(body.toString(Charsets.UTF_8) == expected) { "Unexpected config payload" }
                        configured = true
                        mode = expectedMode
                        receipt(request, "legacy", "qcby-key-v1|legacy|$mac|0|$mode|1|$phone|${password.lowercase()}")
                        respond(request, 200, envelope(legacy()).put("ok", true).toString())
                    }
                    "/api/legacy/seed" -> {
                        val body = checkPost(request, "application/octet-stream")
                        check(body.contentEquals(seedBytes())) { "Unexpected seed payload" }
                        hasSeed = true
                        respond(request, 200, "{}")
                    }
                    "/api/dk/config" -> {
                        val body = checkPost(request, "application/json; charset=utf-8")
                        val obj = JSONObject(body.toString(Charsets.UTF_8))
                        check(obj.getBoolean("activate"))
                        val slot = obj.getInt("keySlot")
                        val dkStr = obj.getString("dk")
                        check(slot in 0..255 && dkStr.length in 2..64 && dkStr.length % 2 == 0)
                        val address = obj.getInt("carAddrType")
                        receipt(request, "dk", "qcby-key-v1|dk|$mac|$address|$slot|${obj.getInt("protocol")}|" +
                            "${obj.optLong("expireTime", 0L)}|$dkStr")
                        val resp = JSONObject()
                            .put("configured", true)
                            .put("ready", confirmWrite)
                            .put("active", true)
                            .put("carMac", obj.getString("carMac"))
                            .put("carAddrType", obj.getInt("carAddrType"))
                            .put("keySlot", slot)
                            .put("dkLen", dkStr.length / 2)
                            .put("protocol", obj.optInt("protocol", 1))
                            .put("expireTime", if (obj.isNull("expireTime")) JSONObject.NULL else obj.optLong("expireTime"))
                            .put("keyFamily", "dk")
                        dk = JSONObject(resp.toString())
                        envelope(resp)
                        override?.let { resp.put(it.first, it.second) }
                        respond(request, 200, resp.toString())
                    }
                    "/api/dk/test-auth" -> {
                        checkPost(request, "application/json; charset=utf-8")
                        val resp = JSONObject()
                            .put("ok", dkAuthOk)
                            .put("stage", if (dkAuthOk) "D8_auth" else "D6_exchange")
                            .put("message", if (dkAuthOk) "auth ok" else "slot inactive")
                            .put("status", if (dkAuthOk) 1 else 2)
                            .put("elapsedMs", 612)
                        respond(request, 200, resp.toString())
                    }
                    else -> error("Unexpected request path")
                }
            } catch (error: Throwable) {
                handlerFailure.compareAndSet(null, error)
                respond(request, 500, "{}")
            }
        }

        private fun checkPost(request: HttpExchange, contentType: String): ByteArray {
            check(request.requestMethod == "POST")
            check(request.requestHeaders.getFirst("X-QCBY-Local") == "1")
            check(request.requestHeaders.getFirst("Content-Type") == contentType)
            val bytes = request.requestBody.use { it.readAllBytes() }
            check(request.requestHeaders.getFirst("Content-Length") == bytes.size.toString())
            return bytes
        }

        private fun respond(request: HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray()
            request.sendResponseHeaders(status, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }

        override fun close() {
            server.stop(0)
            handlerFailure.get()?.let { throw AssertionError("Mock board contract failed", it) }
        }
    }
}
