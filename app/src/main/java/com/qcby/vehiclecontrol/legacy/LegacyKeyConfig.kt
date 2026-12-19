package com.qcby.vehiclecontrol.legacy

import java.util.Locale

internal enum class LegacyMode(val wireValue: String) {
    BLE_FIRST("ble_first"),
    BLE_ONLY("ble_only")
}

internal class LegacyKeyConfig private constructor(
    val mac: String,
    private val phone: String,
    private val password: String,
    val mode: LegacyMode,
    val addrType: Int
) {
    fun verificationText(addr: Int, preconnect: Boolean): String =
        "qcby-key-v1|legacy|$mac|$addr|${mode.wireValue}|${if (preconnect) 1 else 0}|$phone|${password.lowercase(Locale.ROOT)}"

    fun requestBody(addr: Int, preconnect: Boolean): ByteArray = buildString {
        append("verify=1\nmode=${mode.wireValue}\n")
        append("car_mac=$mac\ncar_addr_type=$addr\n")
        append("uid11=$phone\npwd14=$password\npreconnect=${if (preconnect) 1 else 0}\n")
    }.toByteArray(Charsets.US_ASCII)

    companion object {
        private val compactMac = Regex("[0-9A-Fa-f]{12}")
        private val separatedMac = Regex("[0-9A-Fa-f]{2}([:-])[0-9A-Fa-f]{2}(?:\\1[0-9A-Fa-f]{2}){4}")
        private val phonePattern = Regex("[0-9]{11}")
        private val passwordPattern = Regex("[0-9A-Fa-f]{28}")

        fun normalizeMac(input: String): String? {
            val raw = input.trim()
            if (!compactMac.matches(raw) && !separatedMac.matches(raw)) return null
            val hex = raw.replace(":", "").replace("-", "").uppercase(Locale.ROOT)
            if (hex == "000000000000" || hex == "FFFFFFFFFFFF") return null
            return hex.chunked(2).joinToString(":")
        }

        fun validPhone(input: String): Boolean = phonePattern.matches(input)

        fun validPassword(input: String): Boolean = passwordPattern.matches(input)

        fun fromInput(mac: String, phone: String, password: String, mode: LegacyMode, addrType: Int = -1): LegacyKeyConfig {
            require(addrType in -1..1) { "车机地址类型无效。" }
            val canonicalMac = normalizeMac(mac) ?: throw IllegalArgumentException("请输入有效的车机 MAC 地址。")
            require(validPhone(phone)) { "请补填车主 11 位手机号。" }
            require(validPassword(password)) { "请输入 28 位十六进制蓝牙密码。" }
            return LegacyKeyConfig(canonicalMac, phone, password.uppercase(Locale.ROOT), mode, addrType)
        }
    }
}
