package com.qcby.vehiclecontrol.legacy

import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.security.SecureRandom
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs

internal class WatchApiError(message: String) : IOException(message)

internal class WatchApiClient(
    var watchImei: String = newWatchImei(),
    private val watchModel: String = "WATCH",
    private val watchBrand: String = "byd",
    private val watchName: String = "WATCH",
    private val timeoutMs: Int = 20_000
) {
    companion object {
        const val BASE = "https://dilinkwatchapp-cn.byd.auto/"
        const val P_CREATE_QR = "watch/watchApp/login/watchLogin/createQrCode"
        const val P_TIME = "watch/watchApp/login/watchLogin/getServerCurrentTime"
        const val P_QR_STATUS = "watch/watchApp/login/watchLogin/getQRCodeStatus"
        const val P_TOKEN = "watch/watchApp/login/watchLogin/getToken"
        const val P_VEHICLE = "watch/watchApp/login/watchLogin/getVehicleInfo"
        const val P_BLUE = "watch/discern/bluetooth/getWatchBlueInfo"
        const val WATCH_APP_VERSION = "470"
        const val WATCH_OS = "ANDROID"

        fun newWatchImei(): String {
            val b = ByteArray(32)
            SecureRandom().nextBytes(b)
            return WatchPy.b64e(b)
        }
    }

    var timeBase: Long = 0L
    var signToken: String? = null
    var encryToken: String? = null
    var appChannel: String? = null
    var identifier: String? = null
    var identifierType: String? = null
    var objective: String? = null
    var vehicleBrand: String? = null
    var appVersion: String? = WATCH_APP_VERSION
    var softType: String? = "0"
    var terminalType: String? = null

    fun clearSession() {
        signToken = null
        encryToken = null
        appChannel = null
        identifier = null
        identifierType = null
        objective = null
        vehicleBrand = null
        terminalType = null
    }

    private fun reqTs(): String = (timeBase + System.currentTimeMillis()).toString()

    private fun post(path: String, bodyJson: String): String {
        val inner = WatchChan.b(bodyJson, "F")
        val outer = WatchPy.obj("request" to inner).toByteArray(Charsets.UTF_8)
        val conn = (URL(BASE + path).openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("X-Request-id", "android-" + UUID.randomUUID())
            setRequestProperty("User-Agent", "okhttp/4.9.1")
            setFixedLengthStreamingMode(outer.size)
        }
        try {
            conn.outputStream.use { it.write(outer) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            if (code !in 200..299) {
                throw WatchApiError("云端接口返回 HTTP $code")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun safeJson(s: String): JSONObject? =
        try {
            JSONObject(s.ifBlank { "{}" })
        } catch (_: Throwable) {
            null
        }

    private fun firstStr(o: JSONObject, keys: List<String>): String? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.opt(k) ?: continue
            if (v is String && v.isNotEmpty()) return v
        }
        return null
    }

    private fun unwrap(raw: String): JSONObject {
        val res = safeJson(raw) ?: throw WatchApiError("云端响应格式异常")
        val code = res.opt("code")
        val hasCode = code != null && code.toString().isNotEmpty()
        val rdOuter = firstStr(res, listOf("respondData", "response"))
        if (hasCode || rdOuter.isNullOrEmpty()) return res
        val innerTxt = try {
            WatchChan.c(rdOuter)
        } catch (_: Throwable) {
            throw WatchApiError("云端外层解密失败")
        }
        if (innerTxt.isEmpty()) return res
        val inner = safeJson(innerTxt) ?: return res
        val out = JSONObject(inner.toString())
        val rdIn = firstStr(inner, listOf("respondData", "response"))
        if (!rdIn.isNullOrEmpty()) out.put("respondData", rdIn)
        return out
    }

    private fun business(raw: String, aesKey: String): JSONObject {
        val res = unwrap(raw)
        val code = res.opt("code")?.toString().orEmpty()
        if (code.isNotEmpty() && code != "0") {
            val msg = res.optString("message", "").take(80)
            throw WatchApiError("云端拒绝（code=$code${if (msg.isNotEmpty()) "：$msg" else ""}）")
        }
        val rd = firstStr(res, listOf("respondData")) ?: return JSONObject()
        val plain = WatchCipher.aes256CbcDecryptBase64Key(rd, aesKey)
        return safeJson(plain) ?: JSONObject()
    }

    private fun bodyWatchInfo(extra: Map<String, String>? = null): String {
        val tm = LinkedHashMap<String, String>()
        tm["watchImei"] = watchImei
        tm["watchModel"] = watchModel
        tm["watchBrand"] = watchBrand
        tm["watchName"] = watchName
        tm["reqTimestamp"] = reqTs()
        tm["watchAppVersion"] = WATCH_APP_VERSION
        tm["watchOs"] = WATCH_OS
        extra?.let { tm.putAll(it) }
        tm["sign"] = WatchCipher.buildWatchSign(tm, watchImei)
        return WatchPy.value(tm)
    }

    private fun bodyParams(
        innerMap: Map<String, String>,
        encKey: String,
        signKey: String,
        withIdentity: Boolean,
        withAppChannel: Boolean
    ): String {
        val encryData = WatchCipher.aes256CbcEncryptBase64Key(WatchPy.value(innerMap), encKey)
        val ts = reqTs()
        val body = LinkedHashMap<String, String>()
        body["encryData"] = encryData
        body["reqTimestamp"] = ts
        body["watchImei"] = watchImei

        val signMap = LinkedHashMap<String, String>(innerMap)
        signMap["watchImei"] = watchImei
        signMap["reqTimestamp"] = ts
        if (withIdentity) {
            signMap["identifierType"] = WatchPy.s(identifierType)
            signMap["objective"] = WatchPy.s(objective)
            signMap["identifier"] = WatchPy.s(identifier)
            signMap["appChannel"] = WatchPy.s(appChannel)
            signMap["vehicleBrand"] = WatchPy.s(vehicleBrand)
        } else if (withAppChannel) {
            signMap["appChannel"] = WatchPy.s(appChannel)
        }
        body["sign"] = WatchCipher.buildWatchSign(signMap, signKey)

        if (withIdentity) {
            val pairs = listOf(
                "identifier" to identifier,
                "identifierType" to identifierType,
                "objective" to objective,
                "vehicleBrand" to vehicleBrand,
                "appChannel" to appChannel
            )
            for ((k, v) in pairs) if (v != null) body[k] = WatchPy.s(v)
        } else if (withAppChannel && appChannel != null) {
            body["appChannel"] = WatchPy.s(appChannel)
        }
        return WatchPy.value(body)
    }

    private fun bodyLoginParams(): String {
        val inner = LinkedHashMap<String, String>()
        inner["appVersion"] = WatchPy.s(appVersion)
        inner["softType"] = WatchPy.s(softType)
        val tt = terminalType
        if (tt != null && tt.trim().isNotEmpty()) inner["terminalType"] = tt
        return bodyParams(inner, encryToken ?: "", signToken ?: watchImei, withIdentity = true, withAppChannel = true)
    }

    fun serverTime() {
        val body = bodyWatchInfo(linkedMapOf("objective" to "", "identifier" to ""))
        val res = unwrap(post(P_TIME, body))
        val rd = firstStr(res, listOf("respondData")) ?: return
        val obj = safeJson(WatchCipher.aes256CbcDecryptBase64Key(rd, watchImei)) ?: return
        val st = obj.optString("serverTime", "0").toLongOrNull() ?: 0L
        val span = obj.optString("timeSpan", "0").toLongOrNull() ?: 0L
        if (st != 0L) {
            var diff = st - System.currentTimeMillis()
            if (abs(diff) <= span) diff = 0L
            timeBase = diff
        }
    }

    fun createQrCode(): JSONObject = business(post(P_CREATE_QR, bodyWatchInfo()), watchImei)

    fun qrCodeStatus(qrUuid: String): JSONObject {
        val body = bodyParams(
            linkedMapOf("uuid" to qrUuid),
            watchImei,
            watchImei,
            withIdentity = false,
            withAppChannel = false
        )
        val st = business(post(P_QR_STATUS, body), watchImei)
        val ch = st.optString("appChannel", "")
        if (ch.isNotEmpty()) appChannel = ch
        return st
    }

    fun getToken(qrUuid: String): JSONObject {
        val body = bodyParams(
            linkedMapOf("uuid" to qrUuid),
            watchImei,
            watchImei,
            withIdentity = false,
            withAppChannel = true
        )
        val info = business(post(P_TOKEN, body), watchImei)
        info.optString("signToken", "").takeIf { it.isNotEmpty() }?.let { signToken = it }
        info.optString("encryToken", "").takeIf { it.isNotEmpty() }?.let { encryToken = it }
        info.optString("appChannel", "").takeIf { it.isNotEmpty() }?.let { appChannel = it }
        info.optString("identifier", "").takeIf { it.isNotEmpty() }?.let { identifier = it }
        info.optString("identifierType", "").takeIf { it.isNotEmpty() }?.let { identifierType = it }
        info.optString("objective", "").takeIf { it.isNotEmpty() }?.let { objective = it }
        info.optString("vehicleBrand", "").takeIf { it.isNotEmpty() }?.let { vehicleBrand = it }
        info.optString("appVersion", "").takeIf { it.isNotEmpty() }?.let { appVersion = it }
        info.optString("softType", "").takeIf { it.isNotEmpty() }?.let { softType = it }
        info.optString("terminalType", "").takeIf { it.isNotEmpty() }?.let { terminalType = it }
        return info
    }

    fun vehicleInfo(): JSONObject {
        val key = encryToken?.takeIf { it.isNotEmpty() } ?: throw WatchApiError("缺少手表会话令牌")
        return business(post(P_VEHICLE, bodyLoginParams()), key)
    }

    fun watchBlueInfo(): JSONObject {
        val key = encryToken?.takeIf { it.isNotEmpty() } ?: throw WatchApiError("缺少手表会话令牌")
        return business(post(P_BLUE, bodyLoginParams()), key)
    }
}
