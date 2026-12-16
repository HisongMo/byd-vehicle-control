package com.qcby.vehiclecontrol.legacy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

data class WatchQrMaterial(
    val family: String,
    val carMac: String,
    val password28Hex: String,
    val ownerPhone: String,
    val phoneCandidates: List<String>,
    val dkHexLen: Int = 0,
    val keySlot: Int? = null,
    val expireTime: Long? = null,
    val diagnosticsJson: String = "",
    val dkHex: String = "",
    val protocol: Int? = null
) {
    val keyFamily get() = family
    override fun toString() = "WatchQrMaterial($family)"
}

internal object WatchKeyExtractor {
    private val DK_KEYS = arrayOf("dk", "dkey", "dKey", "digitalKey", "bluetoothDk", "watchDk", "watchBlueToothKey", "empowerBluetoothKey")
    private val PWD_KEYS = arrayOf("blueToothPassword", "bluetoothPassword", "btPassword", "shared_bt_password")
    private val PROTO_KEYS = arrayOf("authBluetoothProtocol", "bluetoothAuthProtocol", "bluetooth_protocol")
    private val MAC_KEYS = arrayOf("bluetoothMacAddress", "btMacAddress", "macAddress", "bleMac", "carMac")
    private val PHONE_KEYS = arrayOf(
        "shared_bt_phone", "phone", "mobile", "phoneNo", "userPhone", "mobilePhone",
        "bluetoothPhone", "btPhone", "account", "username", "phoneNumber"
    )
    private val PHONE_REGEX = Regex("(?<!\\d)1\\d{10}(?!\\d)")

    private val SLOT_KEYS = arrayOf("empowerBluetoothKeyNo", "keyNumber", "keyNo", "bluetoothKeyNo", "dkSlot", "keySlot")
    private val EXPIRY_KEYS = arrayOf("empowerExpireTime", "keyValidTo", "expireTime")
    private val dkPattern = Regex("[0-9a-fA-F]{2,64}")

    private fun objects(node: Any?, depth: Int = 0): Sequence<JSONObject> = sequence {
        if (depth > 32) return@sequence
        when (node) {
            is JSONObject -> {
                yield(node)
                for (name in node.keys()) yieldAll(objects(node.opt(name), depth + 1))
            }
            is JSONArray -> for (i in 0 until node.length()) yieldAll(objects(node.opt(i), depth + 1))
        }
    }

    fun extract(vehicleInfo: JSONObject?, blueInfo: JSONObject?): WatchQrMaterial? {
        if (vehicleInfo == null && blueInfo == null) return null
        val nodes = (objects(vehicleInfo) + objects(blueInfo)).toList()
        fun values(keys: Array<String>) = nodes.asSequence().flatMap { obj ->
            keys.asSequence().mapNotNull { name ->
                when (val value = obj.opt(name)) {
                    is String, is Number -> value.toString().trim()
                    else -> null
                }
            }
        }
        fun byteField(keys: Array<String>) = values(keys).firstNotNullOfOrNull {
            it.toIntOrNull()?.takeIf { n -> n in 0..255 }
        }

        var dkHex = ""
        var dkHexLen = 0
        var emptyDk = false
        for (obj in nodes) for (name in DK_KEYS) {
            if (!obj.has(name)) continue
            val value = obj.opt(name)
            if (obj.isNull(name) || value is String && value.isBlank()) emptyDk = true
            if (dkHexLen == 0 && value is String) {
                val cleaned = value.trim()
                if (cleaned.length % 2 == 0 && dkPattern.matches(cleaned)) {
                    dkHex = cleaned.lowercase(java.util.Locale.ROOT)
                    dkHexLen = dkHex.length
                }
            }
        }
        val normalizedPwd = values(PWD_KEYS).map(::resolvePwd28Hex).firstOrNull { it.isNotEmpty() }.orEmpty()
        val normalizedMac = values(MAC_KEYS).firstNotNullOfOrNull(LegacyKeyConfig::normalizeMac).orEmpty()
        val protocol = byteField(PROTO_KEYS)
        val state = byteField(arrayOf("authBluetoothProtocolState"))
        val slot = byteField(SLOT_KEYS)
        val expiry = values(EXPIRY_KEYS).firstNotNullOfOrNull { it.toLongOrNull()?.takeIf { n -> n > 0 } }
        val family = when {
            dkHexLen > 0 -> "dk"
            normalizedPwd.isNotEmpty() -> "legacy"
            protocol == 1 || emptyDk -> "dk_unissued"
            else -> "unknown"
        }
        val diagnostics = JSONObject()
            .put("keyFamily", family)
            .put("protocol", protocol ?: JSONObject.NULL)
            .put("state", state ?: JSONObject.NULL)
            .put("hasDk", dkHexLen > 0)
            .put("dkHexLen", dkHexLen)
            .put("keySlot", slot ?: JSONObject.NULL)
            .put("hasMac", normalizedMac.isNotEmpty())
            .put("hasPassword", normalizedPwd.isNotEmpty())
            .put("hasExpiry", expiry != null)
            .put("vinLen", values(arrayOf("vin", "VIN")).firstOrNull { it.isNotEmpty() }?.length ?: 0)
            .toString()
        if (family != "legacy") {
            return WatchQrMaterial(family, normalizedMac, "", "", emptyList(), dkHexLen, slot, expiry, diagnostics, dkHex, protocol)
        }
        val phoneDirect = values(PHONE_KEYS).map { it.filter(Char::isDigit) }
            .firstOrNull(LegacyKeyConfig::validPhone).orEmpty()
        val cands = LinkedHashSet<String>()
        if (LegacyKeyConfig.validPhone(phoneDirect)) cands.add(phoneDirect)
        collectPhones(vehicleInfo, cands)
        collectPhones(blueInfo, cands)
        val candList = cands.toList()
        val effectivePhone = if (LegacyKeyConfig.validPhone(phoneDirect)) phoneDirect else candList.firstOrNull().orEmpty()
        return WatchQrMaterial(
            family = family,
            carMac = normalizedMac,
            password28Hex = normalizedPwd,
            ownerPhone = effectivePhone,
            phoneCandidates = candList,
            diagnosticsJson = diagnostics
        )
    }

    fun resolvePwd28Hex(raw: String): String {
        val trimmed = raw.filter { !it.isWhitespace() }
        if (trimmed.isEmpty()) return ""
        if (trimmed.length >= 28 && trimmed.all { Character.digit(it, 16) >= 0 }) {
            return trimmed.substring(0, 28).uppercase()
        }
        return try {
            val decoded = WatchPy.b64d(trimmed)
            if (decoded.size >= 14) WatchPy.bytesToHexUpper(decoded.copyOf(14)) else ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun collectPhones(node: Any?, out: MutableSet<String>) {
        if (node == null) return
        PHONE_REGEX.findAll(node.toString()).forEach { out.add(it.value) }
    }
}

object WatchQrManager {
    interface Listener {
        fun onStatus(message: String, error: Boolean = false)
        fun onQrReady(qrPayload: String, round: Int)
        fun onSuccess(material: WatchQrMaterial)
        fun onStopped()
    }

    const val QR_PREFIX = "watchQRCode://yangwang=SEC_PRE"
    private const val PREF_NAME = "qcby_watch_qr_pending"
    private const val KEY_UUID = "uuid"
    private const val KEY_IMEI = "imei"
    private const val KEY_TS = "ts"
    private const val POLL_MS = 2500L
    private const val ROUND_MS = 110_000L
    private const val RESUME_MAX_AGE_MS = 180_000L
    private const val MAX_ROUNDS = 4

    private val executor = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)

    @Volatile private var activeFuture: Future<*>? = null
    @Volatile private var listener: Listener? = null
    @Volatile private var running = false
    @Volatile private var lastStatus: String = ""
    @Volatile private var lastError: Boolean = false
    @Volatile private var currentQrPayload: String? = null
    @Volatile private var currentRound: Int = 0
    @Volatile private var completedMaterial: WatchQrMaterial? = null

    @JvmStatic
    fun isRunning(): Boolean = running

    @JvmStatic
    fun isResumeNeeded(context: Context): Boolean {
        if (running || completedMaterial != null) return true
        return loadPending(context.applicationContext) != null
    }

    @Synchronized
    fun attach(context: Context, l: Listener) {
        listener = l
        val mat = completedMaterial
        if (mat != null) {
            completedMaterial = null
            clearPending(context.applicationContext)
            l.onSuccess(mat)
            return
        }
        val qr = currentQrPayload
        if (running && !qr.isNullOrEmpty()) {
            l.onQrReady(qr, currentRound.coerceAtLeast(1))
        }
        if (lastStatus.isNotEmpty()) {
            l.onStatus(lastStatus, lastError)
        }
        if (!running) {
            resumePendingIfIdle(context.applicationContext)
        }
    }

    @Synchronized
    fun detach(l: Listener) {
        if (listener === l) listener = null
    }

    @Synchronized
    fun startFresh(context: Context) {
        val appCtx = context.applicationContext
        completedMaterial = null
        currentQrPayload = null
        currentRound = 0
        clearPending(appCtx)
        val myGen = generation.incrementAndGet()
        activeFuture?.cancel(true)
        running = true
        postStatus(myGen, "正在准备授权二维码…", false)
        activeFuture = executor.submit { runWrapper(appCtx, myGen, null) }
    }

    @Synchronized
    fun resumePendingIfIdle(context: Context) {
        if (running || completedMaterial != null) return
        val appCtx = context.applicationContext
        val pending = loadPending(appCtx) ?: return
        val myGen = generation.incrementAndGet()
        activeFuture?.cancel(true)
        running = true
        postStatus(myGen, "检测到上次扫码会话，正在恢复查询授权结果…", false)
        activeFuture = executor.submit { runWrapper(appCtx, myGen, pending) }
    }

    @Synchronized
    fun cancel(context: Context) {
        generation.incrementAndGet()
        activeFuture?.cancel(true)
        activeFuture = null
        running = false
        currentQrPayload = null
        currentRound = 0
        completedMaterial = null
        lastStatus = ""
        lastError = false
        clearPending(context.applicationContext)
    }

    @Synchronized
    fun clearAutoResume(context: Context) {
        completedMaterial = null
        if (!running) {
            clearPending(context.applicationContext)
        }
    }

    private fun isCurrent(myGen: Int): Boolean =
        generation.get() == myGen && !Thread.currentThread().isInterrupted

    private fun postStatus(myGen: Int, message: String, error: Boolean = false) {
        if (!isCurrent(myGen)) return
        lastStatus = message
        lastError = error
        listener?.onStatus(message, error)
    }

    private fun postQr(myGen: Int, payload: String, round: Int) {
        if (!isCurrent(myGen)) return
        currentQrPayload = payload
        currentRound = round
        listener?.onQrReady(payload, round)
    }

    @Synchronized
    private fun postSuccess(appCtx: Context, myGen: Int, material: WatchQrMaterial) {
        if (!isCurrent(myGen)) return
        clearPending(appCtx)
        currentQrPayload = null
        running = false
        val l = listener
        if (l != null) {
            completedMaterial = null
            l.onSuccess(material)
        } else {
            completedMaterial = material
        }
    }

    @Synchronized
    private fun savePending(appCtx: Context, myGen: Int, uuid: String, imei: String): Boolean {
        if (!isCurrent(myGen)) return false
        appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_UUID, uuid)
            .putString(KEY_IMEI, imei)
            .putLong(KEY_TS, System.currentTimeMillis())
            .apply()
        return true
    }

    private fun clearPending(appCtx: Context) {
        appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun loadPending(appCtx: Context): Pair<String, String>? {
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val uuid = prefs.getString(KEY_UUID, null)?.trim().orEmpty()
        val imei = prefs.getString(KEY_IMEI, null)?.trim().orEmpty()
        val ts = prefs.getLong(KEY_TS, 0L)
        if (uuid.isEmpty() || imei.isEmpty() || ts <= 0L) return null
        if (System.currentTimeMillis() - ts > RESUME_MAX_AGE_MS) {
            clearPending(appCtx)
            return null
        }
        return uuid to imei
    }

    private fun runWrapper(appCtx: Context, myGen: Int, resume: Pair<String, String>?) {
        try {
            runFlow(appCtx, myGen, resume)
        } catch (_: InterruptedException) {
            // cancelled
        } catch (t: Throwable) {
            if (isCurrent(myGen)) {
                postStatus(myGen, "扫码流程异常：" + (t.message ?: t.javaClass.simpleName), true)
            }
        } finally {
            if (isCurrent(myGen)) {
                running = false
                listener?.onStopped()
            }
        }
    }

    private fun runFlow(appCtx: Context, myGen: Int, resume: Pair<String, String>?) {
        postStatus(myGen, "正在初始化手表加密通道…")
        WatchChan.init(appCtx)
        if (!WatchChan.isReady) {
            postStatus(myGen, "加密通道不可用：" + WatchChan.lastError, true)
            clearPending(appCtx)
            return
        }
        val selfErr = WatchChan.selftest(appCtx)
        if (selfErr.isNotEmpty()) {
            postStatus(myGen, "加密通道自检失败：$selfErr", true)
            clearPending(appCtx)
            return
        }

        if (resume != null) {
            val (savedUuid, savedImei) = resume
            val resumed = pollAndFetch(appCtx, myGen, WatchApiClient(watchImei = savedImei), savedUuid, 1, 60_000L)
            if (resumed || !isCurrent(myGen)) return
            clearPending(appCtx)
            postStatus(myGen, "上次二维码已超时，正在自动生成新二维码…")
        }

        for (round in 1..MAX_ROUNDS) {
            if (!isCurrent(myGen)) return
            val client = WatchApiClient()
            try {
                try {
                    client.serverTime()
                } catch (_: Throwable) {
                    // continue with local clock
                }
                if (!isCurrent(myGen)) return
                postStatus(myGen, "正在向比亚迪云端申请授权二维码（第 $round 轮）…")
                val qrInfo = try {
                    client.createQrCode()
                } catch (t: Throwable) {
                    postStatus(myGen, "申请二维码失败：${t.message}，稍后重试…", true)
                    Thread.sleep(3000)
                    continue
                }
                val uuid = qrInfo.optString("uuid", "").trim()
                if (uuid.isEmpty()) {
                    postStatus(myGen, "云端未返回二维码会话，稍后重试…", true)
                    Thread.sleep(3000)
                    continue
                }
                if (!savePending(appCtx, myGen, uuid, client.watchImei)) return
                postQr(myGen, QR_PREFIX + uuid, round)
                postStatus(myGen, "请用「比亚迪官方 App」扫码并点击确认（可先保存到相册再从相册扫）")

                val done = pollAndFetch(appCtx, myGen, client, uuid, round, ROUND_MS)
                if (done || !isCurrent(myGen)) return
                clearPending(appCtx)
                postStatus(myGen, "二维码已过期，正在自动刷新…")
            } finally {
                client.clearSession()
            }
        }
        if (isCurrent(myGen)) {
            clearPending(appCtx)
            postStatus(myGen, "二维码连续多次超时未确认，请点击重新生成。", true)
        }
    }

    private fun pollAndFetch(
        appCtx: Context,
        myGen: Int,
        client: WatchApiClient,
        uuid: String,
        round: Int,
        windowMs: Long
    ): Boolean {
        try {
            try {
                client.serverTime()
            } catch (_: Throwable) {
                // ignore
            }
            val deadline = System.currentTimeMillis() + windowMs
            var confirmed = false
            while (System.currentTimeMillis() < deadline) {
                if (!isCurrent(myGen)) return true
                try {
                    val st = client.qrCodeStatus(uuid)
                    val cs = st.optString("codeStatus", "")
                    if (!client.appChannel.isNullOrEmpty()) {
                        confirmed = true
                        break
                    }
                    if (cs.isNotEmpty() && cs != "0") {
                        postStatus(myGen, "等待确认中（状态 $cs）…")
                    }
                } catch (_: Throwable) {
                    // transient poll error, keep waiting
                }
                Thread.sleep(POLL_MS)
            }
            if (!confirmed) return false
            if (!isCurrent(myGen)) return true
            postStatus(myGen, "已确认授权，正在换取手表会话…")

            var tokenOk = false
            for (attempt in 1..3) {
                if (!isCurrent(myGen)) return true
                try {
                    client.getToken(uuid)
                    tokenOk = true
                    break
                } catch (t: Throwable) {
                    if (attempt == 3) postStatus(myGen, "换取会话失败：${t.message}", true)
                    Thread.sleep(1500)
                }
            }
            if (!tokenOk) return false

            postStatus(myGen, "正在拉取车辆蓝牙钥匙资料…")
            var material: WatchQrMaterial? = null
            for (attempt in 1..3) {
                if (!isCurrent(myGen)) return true
                val v = try { client.vehicleInfo() } catch (_: Throwable) { null }
                val w = try { client.watchBlueInfo() } catch (_: Throwable) { null }
                material = WatchKeyExtractor.extract(v, w) ?: material
                if (material?.family in listOf("dk", "legacy")) break
                Thread.sleep(1500)
            }
            if (material == null) {
                clearPending(appCtx)
                postStatus(myGen, "授权已确认，但云端未返回可用蓝牙钥匙资料，请先在官方 App 开通蓝牙钥匙后再试。", true)
                return true
            }
            postSuccess(appCtx, myGen, material)
            return true
        } finally {
            client.clearSession()
        }
    }
}
