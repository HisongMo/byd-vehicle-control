package com.qcby.vehiclecontrol.flasher

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64

internal data class UsbBoardHello(
    val device: UsbDeviceDescriptor,
    val chip: String,
    val has4g: Boolean,
    val hasSeed: Boolean,
    val seedMode: String,
    val staConnected: Boolean,
    val staSsid: String,
    val ip: String,
    val url: String,
    val apIp: String,
    val apSsid: String,
    val apPassword: String,
    val lanCode: String,
    val lanUser: String = "admin"
)

internal data class ScannedWifiAp(
    val ssid: String,
    val rssi: Int,
    val auth: Boolean
)

internal data class WifiProvisionResult(
    val ip: String,
    val url: String,
    val ssid: String,
    val lanCode: String,
    val apSsid: String,
    val apPassword: String,
    val lanUser: String = "admin"
)

/**
 * Pure-JVM implementation of the firmware's USB provisioning console protocol
 * (`QCBY_HELLO`, `QCBY_WIFI_SCAN`, `QCBY_WIFI_SET`, `QCBY_NET_INFO`), matching
 * pc-flasher/hardware.py 1:1.
 */
internal class UsbProvisionClient(
    private val provider: SerialDeviceProvider,
    private val clockMs: () -> Long = ::monotonicMs,
    private val sleepMs: (Long) -> Unit = Thread::sleep
) {
    fun hello(anchor: PortAnchor, waitSeconds: Int = 15): UsbBoardHello {
        require(waitSeconds in 1..30) { "串口等待时间须为 1 至 30 秒。" }
        val deadline = clockMs() + waitSeconds * 1000L
        while (clockMs() < deadline) {
            checkInterrupted()
            val devices = provider.listDevices()
            val target = anchor.resolve(devices) ?: anchor.permissionCandidate(devices)
            if (target == null && devices.isNotEmpty()) {
                throw FlasherError("USB 设备身份不明确，请返回重新选择设备。")
            }
            if (target != null) {
                var swappedBoardError: FlasherError? = null
                try {
                    provider.open(target, 115200).use { conn ->
                        val expectedSerial = anchor.original?.serialNumber?.takeIf { it.isNotBlank() }
                        val actualSerial = conn.descriptor.serialNumber?.takeIf { it.isNotBlank() }
                        if (expectedSerial != null && expectedSerial != actualSerial) {
                            swappedBoardError = FlasherError("检测到另一块开发板，已阻止继续配网，请返回重新选择设备。")
                            return@use
                        }
                        val proto = LineProtocol(conn, clockMs)
                        val record = proto.helloUntil(minOf(deadline, clockMs() + 6_000L))
                        if (record != null && record.optBoolean("ok", true)) {
                            val chip = record.optString("chip", "").trim()
                            if (chip.isNotEmpty()) {
                                val rawUrl = record.optString("url", "")
                                val safeUrl = try {
                                    if (rawUrl.isNotEmpty()) validateAdminUrl(rawUrl) else ""
                                } catch (_: FlasherError) {
                                    ""
                                }
                                return UsbBoardHello(
                                    device = conn.descriptor,
                                    chip = chip,
                                    has4g = record.optBoolean("has4g", false),
                                    hasSeed = record.optBoolean("hasSeed", false),
                                    seedMode = record.optString("seedMode", ""),
                                    staConnected = record.optBoolean("staConnected", false),
                                    staSsid = record.optString("staSsid", ""),
                                    ip = if (safeUrl.isNotEmpty()) record.optString("ip", "") else "",
                                    url = safeUrl,
                                    apIp = record.optString("apIp", "192.168.4.1"),
                                    apSsid = record.optString("apSsid", ""),
                                    apPassword = record.optString("apPassword", ""),
                                    lanCode = record.optString("lanCode", "")
                                )
                            }
                        }
                    }
                } catch (perm: UsbPermissionError) {
                    throw perm
                } catch (_: IOException) {
                    // Device may still be booting or re-enumerating.
                }
                swappedBoardError?.let { throw it }
            }
            val remain = deadline - clockMs()
            if (remain > 0) sleepMs(minOf(200L, remain))
        }
        throw FlasherError("等待 USB 配网回应超时。请检查开发板启动状态及 USB 权限。UART0 配网需要双口固件。")
    }

    fun scanWifi(device: UsbDeviceDescriptor): List<ScannedWifiAp> {
        val record = provider.open(device, 115200).use { conn ->
            val proto = LineProtocol(conn, clockMs)
            proto.send("QCBY_WIFI_SCAN")
            proto.response("wifi_scan", clockMs() + 12_000L)
        } ?: throw FlasherError("扫描 Wi-Fi 超时，可以手动输入网络名称。")
        if (record.opt("ok") != true) {
            if (record.optString("error") == "busy") throw FlasherError("开发板正在扫描或配网，完成后请重新扫描。")
            throw FlasherError("开发板暂时无法扫描 Wi-Fi，可以手动输入网络名称。")
        }
        return parseAccessPoints(record)
    }

    fun setWifi(
        device: UsbDeviceDescriptor,
        ssid: String,
        password: String,
        onConfirm: () -> Unit
    ): WifiProvisionResult {
        val command = encodeWifiCommand(ssid, password)
        try {
            return provider.open(device, 115200).use { conn ->
                val proto = LineProtocol(conn, clockMs)
                requireBoard(device, conn.descriptor)
                val anchor = PortAnchor(device.id, listOf(device))
                requireBoard(device, anchor.resolve(provider.listDevices()))
                proto.sendRaw(command)
                waitForNetwork(proto, ssid, onConfirm)
            }
        } finally {
            command.fill(0)
        }
    }

    private fun waitForNetwork(
        proto: LineProtocol,
        ssid: String,
        onConfirm: () -> Unit
    ): WifiProvisionResult {
        var accepted = false
        var event: JSONObject? = null
        val started = clockMs()
        val deadlines = longArrayOf(started + 12_000L, started + 20_000L, started + 25_000L)
        for (index in deadlines.indices) {
            val deadline = deadlines[index]
            while (clockMs() < deadline) {
                checkInterrupted()
                val msg = proto.receive(deadline) ?: break
                val kind = msg.first
                val record = msg.second
                when {
                    kind == "QCBY_RESP" && record.optString("cmd") == "wifi_set" -> {
                        if (record.opt("ok") != true) {
                            if (record.optString("error") == "busy") throw FlasherError("开发板正在扫描或配网，本次设置未写入，请稍后重试。")
                            throw FlasherError("开发板未接受 Wi-Fi 设置。请检查名称和密码，稍后重试。")
                        }
                        if (!accepted) {
                            accepted = true
                            onConfirm()
                        }
                    }
                    kind == "QCBY_EVENT" -> {
                        val ev = record.optString("event")
                        if (ev == "wifi_fail" || (ev == "lan_ready" && record.optString("ssid", ssid) == ssid)) {
                            event = record
                        }
                    }
                    kind == "QCBY_RESP" && record.optString("cmd") == "net_info" && index > 0 -> {
                        val connected = record.opt("staConnected") == true
                        val reportedSsid = record.optString("staSsid", record.optString("ssid", ssid))
                        if (connected && reportedSsid == ssid) {
                            event = record
                        }
                    }
                }
                if (accepted && event != null) {
                    if (event.optString("event") == "wifi_fail") {
                        // Never echo board reason verbatim in case it contains user credentials.
                        throw FlasherError("开发板连接 Wi-Fi 失败。请检查 2.4 GHz 网络、密码和信号后重试。")
                    }
                    val url = validateAdminUrl(event.optString("url", ""))
                    val ip = url.substring(7, url.length - 1)
                    if (event.optString("ip", "") != ip) {
                        throw FlasherError("开发板返回的 IP 和管理后台地址不一致。")
                    }
                    return WifiProvisionResult(
                        ip = ip,
                        url = url,
                        ssid = ssid,
                        lanCode = event.optString("lanCode", ""),
                        apSsid = event.optString("apSsid", ""),
                        apPassword = event.optString("apPassword", "")
                    )
                }
            }
            if (!accepted) {
                throw FlasherError("开发板未确认 Wi-Fi 设置。请检查 USB 连接后重试。")
            }
            if (index < deadlines.lastIndex) {
                proto.send("QCBY_NET_INFO")
            }
        }
        throw FlasherError("等待开发板获取局域网地址超时。请检查 Wi-Fi 信号和密码。")
    }

    private class LineProtocol(
        private val conn: SerialConnection,
        private val clockMs: () -> Long
    ) {
        private val buffer = ByteArrayOutputStream(512)
        private var pending = ByteArray(0)
        private val rxChunk = ByteArray(1024)

        fun send(asciiCommand: String) {
            sendRaw(asciiCommand.toByteArray(Charsets.US_ASCII))
        }

        fun sendRaw(commandBytes: ByteArray) {
            val line = ByteArray(commandBytes.size + 1)
            System.arraycopy(commandBytes, 0, line, 0, commandBytes.size)
            line[commandBytes.size] = '\n'.code.toByte()
            try {
                conn.write(line, timeoutMs = 2000)
            } finally {
                line.fill(0)
            }
        }

        fun receive(deadlineMs: Long): Pair<String, JSONObject>? {
            while (clockMs() < deadlineMs) {
                checkInterrupted()
                val nlIndex = pending.indexOf('\n'.code.toByte())
                if (nlIndex >= 0) {
                    val lineLen = if (nlIndex > 0 && pending[nlIndex - 1] == '\r'.code.toByte()) nlIndex - 1 else nlIndex
                    val lineBytes = pending.copyOfRange(0, lineLen)
                    pending = pending.copyOfRange(nlIndex + 1, pending.size)
                    val parsed = parseLine(lineBytes)
                    if (parsed != null) return parsed
                    continue
                }
                val remain = deadlineMs - clockMs()
                if (remain <= 0) break
                val count = conn.read(rxChunk, 0, rxChunk.size, minOf(remain, 150L).toInt().coerceAtLeast(1))
                if (count < 0) throw FlasherError("USB 读取失败。")
                if (count > 0) {
                    buffer.reset()
                    if (pending.isNotEmpty()) buffer.write(pending)
                    buffer.write(rxChunk, 0, count)
                    var merged = buffer.toByteArray()
                    if (merged.size > 16384) {
                        merged = merged.copyOfRange(merged.size - 4096, merged.size)
                    }
                    pending = merged
                }
            }
            return null
        }

        // Retain partial responses while the board is booting. Only retry the read-only handshake.
        fun helloUntil(deadlineMs: Long): JSONObject? {
            while (clockMs() < deadlineMs) {
                checkInterrupted()
                send("QCBY_HELLO")
                response("hello", minOf(deadlineMs, clockMs() + 1_500L))?.let { return it }
            }
            return null
        }

        fun response(command: String, deadlineMs: Long): JSONObject? {
            while (clockMs() < deadlineMs) {
                val msg = receive(deadlineMs) ?: return null
                if (msg.first == "QCBY_RESP" && msg.second.optString("cmd") == command) {
                    return msg.second
                }
            }
            return null
        }

        private fun parseLine(lineBytes: ByteArray): Pair<String, JSONObject>? {
            val space = lineBytes.indexOf(' '.code.toByte())
            if (space <= 0) return null
            val kind = String(lineBytes, 0, space, Charsets.US_ASCII)
            if (kind != "QCBY_RESP" && kind != "QCBY_EVENT") return null
            val body = String(lineBytes, space + 1, lineBytes.size - space - 1, Charsets.UTF_8)
            return try {
                kind to JSONObject(body)
            } catch (_: JSONException) {
                null
            }
        }
    }

    companion object {
        private val ADMIN_URL_REGEX = Regex("http://((?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3})/")

        fun validateAdminUrl(url: String): String {
            val match = ADMIN_URL_REGEX.matchEntire(url)
                ?: throw FlasherError("管理后台地址必须为 http:// 加私有 IPv4 地址及结尾斜杠。")
            val octets = match.groupValues[1].split('.').map { it.toInt() }
            if (octets.any { it > 255 }) {
                throw FlasherError("管理后台地址必须为 http:// 加私有 IPv4 地址及结尾斜杠。")
            }
            val (first, second) = octets
            val isPrivate = first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
            if (!isPrivate) {
                throw FlasherError("管理后台地址必须为 http:// 加私有 IPv4 地址及结尾斜杠。")
            }
            return url
        }

        fun encodeWifiCommand(ssid: String, password: String): ByteArray {
            val nameBytes = ssid.toByteArray(Charsets.UTF_8)
            val passBytes = password.toByteArray(Charsets.UTF_8)
            try {
                if (nameBytes.isEmpty() || nameBytes.size > 32 || nameBytes.any { it == 0.toByte() }) {
                    throw FlasherError("Wi-Fi 名称须为 1 至 32 个 UTF-8 字节。")
                }
                if (passBytes.isNotEmpty() && (passBytes.size !in 8..63 || passBytes.any { it == 0.toByte() })) {
                    throw FlasherError("Wi-Fi 密码须为 8 至 63 个 UTF-8 字节，开放网络可留空。")
                }
                val b64Name = Base64.getEncoder().encodeToString(nameBytes)
                val b64Pass = if (passBytes.isEmpty()) "-" else Base64.getEncoder().encodeToString(passBytes)
                return "QCBY_WIFI_SET $b64Name $b64Pass".toByteArray(Charsets.US_ASCII)
            } finally {
                passBytes.fill(0)
            }
        }

        fun parseAccessPoints(record: JSONObject): List<ScannedWifiAp> {
            val aps = record.optJSONArray("aps") ?: return emptyList()
            val strongest = LinkedHashMap<String, ScannedWifiAp>()
            for (i in 0 until aps.length()) {
                val ap = aps.optJSONObject(i) ?: continue
                val ssid = ap.opt("ssid") as? String ?: continue
                if (ssid.isEmpty()) continue
                val rssiRaw = ap.opt("rssi")
                val rssi = if (rssiRaw is Int) rssiRaw else continue
                if (ap.has("channel") && !ap.isNull("channel")) {
                    val ch = ap.opt("channel") as? Int ?: continue
                    if (ch !in 1..14) continue
                }
                val auth = ap.opt("auth") == true
                val prev = strongest[ssid]
                if (prev == null || rssi > prev.rssi) {
                    strongest[ssid] = ScannedWifiAp(ssid, rssi, auth)
                }
            }
            return strongest.values.sortedByDescending { it.rssi }
        }

        private fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) {
                throw FlasherError("操作已取消。")
            }
        }
    }
}
