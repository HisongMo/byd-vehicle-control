package com.qcby.vehiclecontrol.flasher

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.Deflater

internal enum class EspChipTarget(
    val id: String,
    val displayName: String,
    val imageChipId: Int,
    val magicValues: Set<Int>,
    val macEfuseReg: Int,
    val rtcWdtConfig0Reg: Int,
    val rtcWdtConfig1Reg: Int,
    val rtcWdtWprotectReg: Int,
    val rtcSwdConfReg: Int,
    val rtcSwdWprotectReg: Int,
    val rtcOption1Reg: Int? = null
) {
    ESP32_C3(
        id = "esp32c3",
        displayName = "ESP32-C3",
        imageChipId = 5,
        magicValues = setOf(0x6921506F, 0x1B31506F),
        macEfuseReg = 0x60008800 + 0x044,
        rtcWdtConfig0Reg = 0x60008000 + 0x0090,
        rtcWdtConfig1Reg = 0x60008000 + 0x0094,
        rtcWdtWprotectReg = 0x60008000 + 0x00A8,
        rtcSwdConfReg = 0x60008000 + 0x00AC,
        rtcSwdWprotectReg = 0x60008000 + 0x00B0
    ),
    ESP32_S3(
        id = "esp32s3",
        displayName = "ESP32-S3",
        imageChipId = 9,
        magicValues = setOf(0x00000009),
        macEfuseReg = 0x60007000 + 0x044,
        rtcWdtConfig0Reg = 0x60008000 + 0x0098,
        rtcWdtConfig1Reg = 0x60008000 + 0x009C,
        rtcWdtWprotectReg = 0x60008000 + 0x00B0,
        rtcSwdConfReg = 0x60008000 + 0x00B4,
        rtcSwdWprotectReg = 0x60008000 + 0x00B8,
        rtcOption1Reg = 0x6000812C
    );

    companion object {
        fun fromChipId(chipId: Int): EspChipTarget? = values().firstOrNull { it.imageChipId == chipId }
        fun fromMagic(magic: Int): EspChipTarget? = values().firstOrNull { magic in it.magicValues }
        fun fromId(id: String): EspChipTarget? = values().firstOrNull { it.id == id }
    }
}

internal data class StubBinary(
    val entry: Int,
    val textStart: Int,
    val text: ByteArray,
    val dataStart: Int,
    val data: ByteArray
) {
    companion object {
        fun fromJson(jsonText: String): StubBinary {
            val obj = JSONObject(jsonText)
            val entry = obj.getInt("entry")
            val textStart = obj.getInt("text_start")
            val text = Base64.getDecoder().decode(obj.getString("text"))
            val dataStart = obj.optInt("data_start", 0)
            val data = if (obj.has("data") && !obj.isNull("data")) {
                Base64.getDecoder().decode(obj.getString("data"))
            } else {
                ByteArray(0)
            }
            return StubBinary(entry, textStart, text, dataStart, data)
        }
    }
}

internal fun interface StubProvider {
    fun loadStub(chip: EspChipTarget): StubBinary?
}

internal data class ChipDetectResult(
    val chip: String,
    val chipDisplayName: String,
    val mac: String?,
    val recommendedBundle: String?,
    val secureDownloadMode: Boolean
)

internal fun interface FlashProgressListener {
    fun onProgress(phase: String, percent: Int, message: String, recordLog: Boolean)
}

/**
 * Pure-JVM ESP32-C3 / ESP32-S3 ROM & Stub bootloader flasher with 1:1 protocol parity
 * to esptool 5.3.1 (SLIP framing, USB-Serial/JTAG & Classic auto-reset, stub upload,
 * watchdog disable, compressed deflate flashing, bootloader header patching, MD5 verification,
 * NVS region erase, and hard reset).
 */
internal class Esp32Flasher(
    private val stubProvider: StubProvider = StubProvider { null },
    private val clockMs: () -> Long = ::monotonicMs,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val highSpeedUartBaud: Int = 460800
) {
    fun detect(connection: SerialConnection): ChipDetectResult {
        val session = connectAndIdentify(connection)
        try {
            val mac = if (!session.secureDownloadMode) {
                try {
                    session.readMac()
                } catch (e: UsbReadError) {
                    throw e
                } catch (_: IOException) {
                    null
                }
            } else {
                null
            }
            return ChipDetectResult(
                chip = session.chip.id,
                chipDisplayName = session.chip.displayName,
                mac = mac,
                recommendedBundle = FirmwareBundle.recommendedProfileForChip(session.chip.id),
                secureDownloadMode = session.secureDownloadMode
            )
        } finally {
            try {
                session.hardReset()
            } catch (_: IOException) {
                // Native USB can drop immediately on hard reset.
            }
        }
    }

    fun flash(
        connection: SerialConnection,
        expectedChipId: String,
        flashMode: String,
        flashFreq: String,
        flashSize: String,
        images: List<FlashImage>,
        eraseNvs: Boolean,
        checkBoard: () -> Unit,
        consentValid: () -> Boolean = { true },
        listener: FlashProgressListener
    ) {
        if (images.isEmpty()) {
            throw FlasherError("没有可刷写的固件镜像。")
        }
        listener.onProgress("detecting", 5, "正在连接开发板并验证芯片型号…", true)
        var session = connectAndIdentify(connection)
        if (session.chip.id != expectedChipId) {
            try {
                session.hardReset()
            } catch (_: IOException) {
                // ignore
            }
            throw FlasherError("芯片不匹配：检测到 ${session.chip.id}，此固件要求 $expectedChipId。已阻止刷写。")
        }
        FirmwareBundle.validateImages(images, session.chip.id)
        listener.onProgress("preparing", 10, "已验证 ${session.chip.displayName}，正在准备写入…", true)
        if (!session.isStub) {
            val stub = stubProvider.loadStub(session.chip)
            if (stub != null && !session.secureDownloadMode) {
                listener.onProgress("preparing", 11, "正在加载高速刷写引导程序（Stub）…", true)
                session.runStub(stub)
            }
        }
        session.attachFlash(flashSizeBytes(flashSize))

        if (session.isStub &&
            !connection.descriptor.isNativeUsbJtag &&
            !connection.descriptor.isNativeUsbOtg &&
            highSpeedUartBaud > 115200
        ) {
            try {
                session.changeBaud(highSpeedUartBaud)
                session.attachFlash(flashSizeBytes(flashSize))
                listener.onProgress("preparing", 12, "串口已提速至 $highSpeedUartBaud bps。", true)
            } catch (_: IOException) {
                listener.onProgress("preparing", 12, "提速失败，正在以 115200 重新连接…", true)
                connection.setBaudRate(115200)
                checkBoard()
                session = connectAndIdentify(connection)
                if (session.chip.id != expectedChipId) throw FlasherError("重连芯片不匹配，请重新选择设备。")
                if (!session.isStub && !session.secureDownloadMode) {
                    stubProvider.loadStub(session.chip)?.let { session.runStub(it) }
                }
                session.attachFlash(flashSizeBytes(flashSize))
            }
        }

        val prepared = images.sortedBy { it.address }.map { img ->
            val patched = patchBootloaderHeader(img.address, img.payload, flashMode, flashFreq, flashSize)
            val padded = padTo4Bytes(patched)
            FlashImage(img.address, img.name, padded)
        }
        if (eraseNvs) {
            listener.onProgress("erasing", 13, "正在清空旧配置（NVS 0x9000，长度 0x5000）…", true)
            checkBoard()
            if (!consentValid()) throw FlasherError("USB 连接已变化，请重新选择设备。")
            session.eraseRegion(NVS_OFFSET, NVS_SIZE)
        }

        val totalBytes = prepared.sumOf { it.payload.size.toLong() }.coerceAtLeast(1L)
        for (img in prepared) {
            listener.onProgress(
                "writing",
                15,
                String.format(Locale.US, "准备写入 %s @ 0x%x（%,d 字节）。", img.name, img.address, img.payload.size),
                true
            )
        }

        var completedBefore = 0L
        for (img in prepared) {
            checkInterrupted()
            checkBoard()
            val expectedMd5 = md5Hex(img.payload)
            session.flashDeflated(img.address, img.payload) { portion ->
                val clamped = portion.coerceIn(0.0, 1.0)
                val percent = 15 + ((80.0 * (completedBefore + img.payload.size * clamped)) / totalBytes).toInt()
                val pctInt = (clamped * 100.0).toInt()
                listener.onProgress("writing", percent.coerceIn(15, 95), "正在写入 ${img.name}（${pctInt}%）", false)
            }
            val actualMd5 = session.spiFlashMd5(img.address, img.payload.size)
            if (!actualMd5.equals(expectedMd5, ignoreCase = true)) {
                throw FlasherError("固件 MD5 校验失败（${img.name}）：期望 $expectedMd5，实际 $actualMd5。")
            }
            completedBefore += img.payload.size
            val donePercent = 15 + ((80.0 * completedBefore) / totalBytes).toInt()
            listener.onProgress("writing", donePercent.coerceIn(15, 95), "${img.name} 写入并校验通过。", true)
        }

        if (session.isStub) {
            session.flashDeflFinish(reboot = false)
        }
        listener.onProgress("resetting", 98, "固件已全部写入并校验通过，正在重启开发板…", true)
        try {
            session.hardReset()
        } catch (_: IOException) {
            listener.onProgress("resetting", 98, "固件已校验，重启时 USB 串口短暂断开，正在等待重连…", true)
        }
    }

    private fun connectAndIdentify(connection: SerialConnection): BootloaderSession {
        val session = BootloaderSession(connection, clockMs, sleepMs)
        var synced = false
        val nativeUsb = connection.descriptor.isNativeUsbJtag
        val strategies: List<() -> Unit> = if (nativeUsb) {
            listOf(
                { session.usbJtagSerialReset() },
                { session.usbJtagSerialReset() },
                { /* already in download mode */ }
            )
        } else {
            listOf(
                { session.classicReset(50L) },
                { session.classicReset(200L) },
                { /* manual BOOT+RESET */ }
            )
        }
        for (resetStep in strategies) {
            checkInterrupted()
            try {
                resetStep()
            } catch (_: IOException) {
                // Keep trying sync even if a modem control line fails.
            }
            connection.purgeInput()
            session.resetSlipBuffer()
            if (session.trySync(attempts = 7)) {
                synced = true
                break
            }
        }
        if (!synced) {
            throw FlasherError("无法检测芯片。请检查 OTG 数据线、USB 权限，或按住 BOOT 后短按 RESET 再试。")
        }

        val (chip, secureDownload) = session.identifyChip()
        session.chip = chip
        session.secureDownloadMode = secureDownload
        if (!secureDownload && !session.isStub && nativeUsb) {
            try {
                session.disableWatchdogs()
            } catch (_: IOException) {
                // Best effort; proceed even if WDT registers are already clear.
            }
        }
        return session
    }

    private class BootloaderSession(
        private val conn: SerialConnection,
        private val clockMs: () -> Long,
        private val sleepMs: (Long) -> Unit
    ) {
        lateinit var chip: EspChipTarget
        var isStub: Boolean = false
        var secureDownloadMode: Boolean = false
        private val slip = SlipReader(conn, clockMs)

        fun resetSlipBuffer() {
            slip.clear()
        }

        fun classicReset(resetDelayMs: Long) {
            conn.setDtrRts(dtr = false, rts = true) // IO0=HIGH, EN=LOW (chip in reset)
            sleepMs(100L)
            conn.setDtrRts(dtr = true, rts = false) // IO0=LOW, EN=HIGH (release reset into bootloader)
            sleepMs(resetDelayMs)
            conn.setDtrRts(dtr = false, rts = false) // IO0=HIGH, done
        }

        fun usbJtagSerialReset() {
            conn.setDtrRts(dtr = false, rts = false)
            sleepMs(100L)
            conn.setDtrRts(dtr = true, rts = false)  // Set download mode flag
            sleepMs(100L)
            conn.setDtrRts(dtr = true, rts = true)
            conn.setDtrRts(dtr = false, rts = true)
            sleepMs(100L)
            conn.setDtrRts(dtr = false, rts = false) // Release reset
        }

        fun hardReset() {
            val optReg = if (this::chip.isInitialized) chip.rtcOption1Reg else null
            if (optReg != null) {
                try {
                    // Clear RTC_CNTL_FORCE_DOWNLOAD_BOOT_MASK on ESP32-S3 so chip exits download mode cleanly.
                    writeReg(optReg, 0, 0x1)
                } catch (_: IOException) {
                    // ignore
                }
            }
            val nativeUsb = conn.descriptor.isNativeUsbJtag || conn.descriptor.isNativeUsbOtg
            conn.setDtrRts(dtr = false, rts = true)
            sleepMs(if (nativeUsb) 200L else 100L)
            conn.setDtrRts(dtr = false, rts = false)
            if (nativeUsb) {
                sleepMs(200L)
            }
        }

        fun trySync(attempts: Int): Boolean {
            val syncPayload = ByteArray(36)
            syncPayload[0] = 0x07
            syncPayload[1] = 0x07
            syncPayload[2] = 0x12
            syncPayload[3] = 0x20
            for (i in 4 until 36) syncPayload[i] = 0x55
            for (i in 0 until attempts) {
                checkInterrupted()
                try {
                    val first = sendCommand(CMD_SYNC, syncPayload, checksum = 0, timeoutMs = 150L)
                    var allZero = first.value == 0
                    // Drain up to 7 trailing SYNC responses that ROM bootloader sends back.
                    for (j in 0 until 7) {
                        val extra = try {
                            readResponse(CMD_SYNC, 80L)
                        } catch (e: UsbReadError) {
                            throw e
                        } catch (_: IOException) {
                            break
                        }
                        allZero = allZero && (extra.value == 0)
                    }
                    isStub = allZero
                    return true
                } catch (e: UsbReadError) {
                    throw e
                } catch (_: IOException) {
                    sleepMs(50L)
                }
            }
            return false
        }

        fun identifyChip(): Pair<EspChipTarget, Boolean> {
            // Try GET_SECURITY_INFO (0x14) first — works even in Secure Download Mode on C3/S3.
            // Response payload is 20 bytes: flags(4) + crypt_cnt(1) + key_purposes(7) + chip_id(4) + api_version(4).
            val resp = try {
                checkCommand("读取安全信息", CMD_GET_SECURITY_INFO, ByteArray(0), respDataLen = 20, timeoutMs = 1500L)
            } catch (e: UsbReadError) {
                throw e
            } catch (_: IOException) {
                null // Older stubs may only support register-based identification.
            }
            if (resp != null) {
                val secureDownload = (readLe32(resp.data, 0) and (1 shl 2)) != 0
                val chipId = readLe32(resp.data, 12)
                val target = EspChipTarget.fromChipId(chipId)
                    ?: throw FlasherError("不支持的芯片 ID：$chipId。")
                return target to secureDownload
            }
            val magic = readReg(CHIP_DETECT_MAGIC_REG_ADDR)
            val target = EspChipTarget.fromMagic(magic)
                ?: throw FlasherError(String.format(Locale.US, "检测到暂不支持的芯片型号（Magic=0x%08X），本助手仅支持 ESP32-C3 与 ESP32-S3。", magic))
            return target to false
        }

        fun disableWatchdogs() {
            writeReg(chip.rtcWdtWprotectReg, RTC_CNTL_WDT_WKEY)
            writeReg(chip.rtcWdtConfig0Reg, 0)
            writeReg(chip.rtcWdtWprotectReg, 0)

            writeReg(chip.rtcSwdWprotectReg, RTC_CNTL_SWD_WKEY)
            val swd = readReg(chip.rtcSwdConfReg)
            writeReg(chip.rtcSwdConfReg, swd or (1 shl 31))
            writeReg(chip.rtcSwdWprotectReg, 0)
        }

        fun readMac(): String {
            val mac0 = readReg(chip.macEfuseReg)
            val mac1 = readReg(chip.macEfuseReg + 4)
            val bytes = byteArrayOf(
                ((mac1 ushr 8) and 0xFF).toByte(),
                (mac1 and 0xFF).toByte(),
                ((mac0 ushr 24) and 0xFF).toByte(),
                ((mac0 ushr 16) and 0xFF).toByte(),
                ((mac0 ushr 8) and 0xFF).toByte(),
                (mac0 and 0xFF).toByte()
            )
            return bytes.joinToString(":") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
        }

        fun runStub(stub: StubBinary) {
            uploadRamSegment(stub.text, stub.textStart)
            if (stub.data.isNotEmpty()) {
                uploadRamSegment(stub.data, stub.dataStart)
            }
            val endPayload = packLe32(0, stub.entry)
            try {
                checkCommand("启动刷写引导程序", CMD_MEM_END, endPayload, timeoutMs = 500L)
            } catch (_: IOException) {
                // ROM loader may jump immediately before completing MEM_END response.
            }
            val greeting = slip.readFrame(3000L)
            if (greeting == null || !greeting.contentEquals(OHAI)) {
                throw FlasherError("刷写引导程序（Stub）启动失败，未收到 OHAI 响应。")
            }
            isStub = true
        }

        private fun uploadRamSegment(segment: ByteArray, startAddr: Int) {
            val blocks = (segment.size + ESP_RAM_BLOCK - 1) / ESP_RAM_BLOCK
            checkCommand(
                "准备写入 RAM",
                CMD_MEM_BEGIN,
                packLe32(segment.size, blocks, ESP_RAM_BLOCK, startAddr),
                timeoutMs = 3000L
            )
            for (seq in 0 until blocks) {
                checkInterrupted()
                val from = seq * ESP_RAM_BLOCK
                val to = minOf(segment.size, from + ESP_RAM_BLOCK)
                val chunk = segment.copyOfRange(from, to)
                val header = packLe32(chunk.size, seq, 0, 0)
                val packet = ByteArray(header.size + chunk.size)
                System.arraycopy(header, 0, packet, 0, header.size)
                System.arraycopy(chunk, 0, packet, header.size, chunk.size)
                checkCommand("写入 RAM 块 $seq", CMD_MEM_DATA, packet, checksum = xorChecksum(chunk), timeoutMs = 3000L)
            }
        }

        fun attachFlash(flashSizeBytes: Int) {
            val attachArg = if (isStub) packLe32(0) else packLe32(0, 0)
            checkCommand("初始化 SPI Flash 引脚", CMD_SPI_ATTACH, attachArg, timeoutMs = 3000L)
            val params = packLe32(
                0,              // fl_id
                flashSizeBytes, // total_size
                64 * 1024,      // block_size
                4 * 1024,       // sector_size
                256,            // page_size
                0xFFFF          // status_mask
            )
            checkCommand("设置 SPI Flash 参数", CMD_SPI_SET_PARAMS, params, timeoutMs = 3000L)
        }

        fun changeBaud(newBaud: Int) {
            val oldBaud = if (isStub) conn.baudRate else 0
            checkCommand("切换串口波特率", CMD_CHANGE_BAUDRATE, packLe32(newBaud, oldBaud), timeoutMs = 2000L)
            conn.setBaudRate(newBaud)
            sleepMs(50L)
            conn.purgeInput()
            slip.clear()
        }

        fun eraseRegion(offset: Int, size: Int) {
            if (isStub) {
                val timeoutMs = maxOf(5000L, (size.toLong() * 30_000L) / (1024L * 1024L))
                checkCommand("擦除 Flash 分区", CMD_ERASE_REGION, packLe32(offset, size), timeoutMs = timeoutMs)
            } else {
                throw FlasherError("擦除 NVS 需要 Stub，已停止刷写。")
            }
        }

        fun flashDeflated(offset: Int, uncompressed: ByteArray, onFraction: (Double) -> Unit) {
            val compressed = zlibCompress(uncompressed)
            val blockSize = if (isStub) STUB_FLASH_WRITE_SIZE else ROM_FLASH_WRITE_SIZE
            val numBlocks = (compressed.size + blockSize - 1) / blockSize
            val writeSize = if (isStub) {
                uncompressed.size
            } else {
                ((uncompressed.size + blockSize - 1) / blockSize) * blockSize
            }
            val beginTimeoutMs = if (isStub) {
                5000L
            } else {
                maxOf(5000L, (writeSize.toLong() * 30_000L) / (1024L * 1024L))
            }
            // ESP32-C3/S3 ROM & Stub both expect the 5th encrypted_write=0 word.
            val beginPayload = packLe32(writeSize, numBlocks, blockSize, offset, 0)
            checkCommand("进入压缩刷写模式", CMD_FLASH_DEFL_BEGIN, beginPayload, timeoutMs = beginTimeoutMs)
            onFraction(0.0)

            for (seq in 0 until numBlocks) {
                checkInterrupted()
                val from = seq * blockSize
                val to = minOf(compressed.size, from + blockSize)
                val chunk = compressed.copyOfRange(from, to)
                val header = packLe32(chunk.size, seq, 0, 0)
                val packet = ByteArray(header.size + chunk.size)
                System.arraycopy(header, 0, packet, 0, header.size)
                System.arraycopy(chunk, 0, packet, header.size, chunk.size)
                val chk = xorChecksum(chunk)

                checkCommand("写入压缩数据块 $seq", CMD_FLASH_DEFL_DATA, packet, checksum = chk, timeoutMs = 5000L)
                onFraction((seq + 1).toDouble() / numBlocks.toDouble())
            }
        }

        fun flashDeflFinish(reboot: Boolean) {
            val stayInBootloader = if (reboot) 0 else 1
            checkCommand("结束压缩刷写模式", CMD_FLASH_DEFL_END, packLe32(stayInBootloader), timeoutMs = 3000L)
        }

        fun spiFlashMd5(offset: Int, size: Int): String {
            val expectedLen = if (isStub) 16 else 32
            val timeoutMs = maxOf(5000L, (size.toLong() * 12_000L) / (1024L * 1024L))
            val resp = checkCommand(
                "校验 Flash MD5",
                CMD_SPI_FLASH_MD5,
                packLe32(offset, size, 0, 0),
                respDataLen = expectedLen,
                timeoutMs = timeoutMs
            )
            return if (isStub) {
                resp.data.copyOfRange(0, 16).joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
            } else {
                resp.data.copyOfRange(0, 32).toString(Charsets.US_ASCII).lowercase(Locale.ROOT)
            }
        }

        fun readReg(addr: Int): Int {
            val resp = checkCommand("读取寄存器", CMD_READ_REG, packLe32(addr), timeoutMs = 1500L)
            return resp.value
        }

        fun writeReg(addr: Int, value: Int, mask: Int = -1, delayUs: Int = 0) {
            checkCommand("写入寄存器", CMD_WRITE_REG, packLe32(addr, value, mask, delayUs), timeoutMs = 1500L)
        }

        private data class CommandResponse(val value: Int, val data: ByteArray)

        private fun checkCommand(
            description: String,
            opcode: Int,
            payload: ByteArray,
            checksum: Int = 0,
            respDataLen: Int = 0,
            timeoutMs: Long = 3000L
        ): CommandResponse {
            val resp = sendCommand(opcode, payload, checksum, timeoutMs)
            val body = resp.data
            if (body.size < respDataLen + STATUS_BYTES_LENGTH) {
                if (body.size >= 2 && body[0].toInt() != 0) {
                    val code = body[1].toInt() and 0xFF
                    throw FlasherError("${description}失败（芯片返回状态码 0x${code.toString(16)}）。")
                }
                throw FlasherError("${description}失败（芯片返回数据长度不足）。")
            }
            val status0 = body[respDataLen].toInt() and 0xFF
            val status1 = body[respDataLen + 1].toInt() and 0xFF
            if (status0 != 0) {
                throw FlasherError("${description}失败（芯片返回错误码 0x${status1.toString(16)}）。")
            }
            return CommandResponse(resp.value, body.copyOfRange(0, respDataLen))
        }

        private fun sendCommand(
            opcode: Int,
            payload: ByteArray,
            checksum: Int,
            timeoutMs: Long
        ): CommandResponse {
            val raw = ByteArray(8 + payload.size)
            raw[0] = 0x00 // direction: request
            raw[1] = (opcode and 0xFF).toByte()
            raw[2] = (payload.size and 0xFF).toByte()
            raw[3] = ((payload.size ushr 8) and 0xFF).toByte()
            writeLe32(raw, 4, checksum)
            System.arraycopy(payload, 0, raw, 8, payload.size)
            val framed = encodeSlip(raw)
            conn.write(framed, timeoutMs = maxOf(2000, timeoutMs.toInt()))
            return readResponse(opcode, timeoutMs)
        }

        private fun readResponse(expectedOpcode: Int, timeoutMs: Long): CommandResponse {
            val deadline = clockMs() + timeoutMs
            while (true) {
                val remaining = deadline - clockMs()
                if (remaining <= 0) {
                    throw FlasherError("等待芯片指令 0x${expectedOpcode.toString(16)} 响应超时。")
                }
                val frame = slip.readFrame(remaining)
                    ?: throw FlasherError("等待芯片指令 0x${expectedOpcode.toString(16)} 响应超时。")
                if (frame.size < 8) throw FlasherError("SLIP 响应头截断。")
                val direction = frame[0].toInt() and 0xFF
                val op = frame[1].toInt() and 0xFF
                val len = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
                val value = readLe32(frame, 4)
                if (direction == 0x01 && op == expectedOpcode) {
                    if (len != frame.size - 8) throw FlasherError("SLIP 响应长度不符。")
                    return CommandResponse(value, frame.copyOfRange(8, frame.size))
                }
            }
        }
    }

    internal class SlipReader(
        private val conn: SerialConnection,
        private val clockMs: () -> Long
    ) {
        private val rxBuf = ByteArray(4096)
        private var rxPos = 0
        private var rxLen = 0

        fun clear() {
            rxPos = 0
            rxLen = 0
        }

        fun readFrame(timeoutMs: Long): ByteArray? {
            val deadline = clockMs() + timeoutMs
            var inPacket = false
            var escaping = false
            val out = ByteArrayOutputStream(64)

            while (true) {
                if (rxPos >= rxLen) {
                    val remaining = deadline - clockMs()
                    if (remaining <= 0) {
                        if (inPacket && (out.size() > 0 || escaping)) throw FlasherError("SLIP 数据截断。")
                        return null
                    }
                    val readTimeout = minOf(remaining, 150L).toInt().coerceAtLeast(1)
                    val count = conn.read(rxBuf, 0, rxBuf.size, readTimeout)
                    if (count < 0) throw FlasherError("USB 读取失败。")
                    if (count == 0) continue
                    rxPos = 0
                    rxLen = count
                }
                if (out.size() > 65543) throw FlasherError("SLIP 数据过长。")
                val b = rxBuf[rxPos++].toInt() and 0xFF
                if (!inPacket) {
                    if (b == SLIP_END) {
                        inPacket = true
                        escaping = false
                        out.reset()
                    }
                    continue
                }
                if (escaping) {
                    escaping = false
                    when (b) {
                        SLIP_ESC_END -> out.write(SLIP_END)
                        SLIP_ESC_ESC -> out.write(SLIP_ESC)
                        else -> {
                            throw FlasherError("SLIP 转义无效。")
                        }
                    }
                } else {
                    when (b) {
                        SLIP_END -> {
                            if (out.size() > 0) {
                                return out.toByteArray()
                            }
                            // Empty framing boundary (back-to-back 0xC0): stay ready for frame start
                        }
                        SLIP_ESC -> escaping = true
                        else -> out.write(b)
                    }
                }
            }
        }
    }

    companion object {
        const val NVS_OFFSET = 0x9000
        const val NVS_SIZE = 0x5000
        const val BOOTLOADER_OFFSET = 0x0

        internal const val SLIP_END = 0xC0
        internal const val SLIP_ESC = 0xDB
        internal const val SLIP_ESC_END = 0xDC
        internal const val SLIP_ESC_ESC = 0xDD

        internal const val CMD_FLASH_BEGIN = 0x02
        internal const val CMD_FLASH_DATA = 0x03
        internal const val CMD_FLASH_END = 0x04
        internal const val CMD_MEM_BEGIN = 0x05
        internal const val CMD_MEM_END = 0x06
        internal const val CMD_MEM_DATA = 0x07
        internal const val CMD_SYNC = 0x08
        internal const val CMD_WRITE_REG = 0x09
        internal const val CMD_READ_REG = 0x0A
        internal const val CMD_SPI_SET_PARAMS = 0x0B
        internal const val CMD_SPI_ATTACH = 0x0D
        internal const val CMD_CHANGE_BAUDRATE = 0x0F
        internal const val CMD_FLASH_DEFL_BEGIN = 0x10
        internal const val CMD_FLASH_DEFL_DATA = 0x11
        internal const val CMD_FLASH_DEFL_END = 0x12
        internal const val CMD_SPI_FLASH_MD5 = 0x13
        internal const val CMD_GET_SECURITY_INFO = 0x14
        internal const val CMD_ERASE_REGION = 0xD1

        private const val CHIP_DETECT_MAGIC_REG_ADDR = 0x40001000
        private const val RTC_CNTL_WDT_WKEY = 0x50D83AA1
        private const val RTC_CNTL_SWD_WKEY = 0x8F1D312A.toInt()
        private const val ESP_RAM_BLOCK = 0x1800
        private const val STUB_FLASH_WRITE_SIZE = 0x4000
        private const val ROM_FLASH_WRITE_SIZE = 0x400
        private const val STATUS_BYTES_LENGTH = 2
        private const val CHECKSUM_MAGIC = 0xEF
        private val OHAI = "OHAI".toByteArray(Charsets.US_ASCII)

        internal fun encodeSlip(payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(payload.size + 16)
            out.write(SLIP_END)
            for (b in payload) {
                when (b.toInt() and 0xFF) {
                    SLIP_END -> {
                        out.write(SLIP_ESC)
                        out.write(SLIP_ESC_END)
                    }
                    SLIP_ESC -> {
                        out.write(SLIP_ESC)
                        out.write(SLIP_ESC_ESC)
                    }
                    else -> out.write(b.toInt() and 0xFF)
                }
            }
            out.write(SLIP_END)
            return out.toByteArray()
        }

        internal fun xorChecksum(data: ByteArray): Int {
            var chk = CHECKSUM_MAGIC
            for (b in data) {
                chk = chk xor (b.toInt() and 0xFF)
            }
            return chk
        }

        internal fun packLe32(vararg values: Int): ByteArray {
            val out = ByteArray(values.size * 4)
            for (i in values.indices) {
                writeLe32(out, i * 4, values[i])
            }
            return out
        }

        internal fun writeLe32(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        internal fun readLe32(buf: ByteArray, offset: Int): Int =
            (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)

        internal fun patchBootloaderHeader(
            address: Int,
            image: ByteArray,
            flashMode: String,
            flashFreq: String,
            flashSize: String
        ): ByteArray {
            if (address != BOOTLOADER_OFFSET || image.size < 24 || (image[0].toInt() and 0xFF) != 0xE9) {
                return image
            }
            val modeByte = when (flashMode) {
                "qio" -> 0x00
                "qout" -> 0x01
                "dio" -> 0x02
                "dout" -> 0x03
                else -> return image
            }
            val sizeNibble = when (flashSize) {
                "1MB" -> 0x00
                "2MB" -> 0x10
                "4MB" -> 0x20
                "8MB" -> 0x30
                "16MB" -> 0x40
                else -> return image
            }
            val freqNibble = when (flashFreq) {
                "80m" -> 0x0F
                "40m" -> 0x00
                "26m" -> 0x01
                "20m" -> 0x02
                else -> return image
            }
            val sizeFreqByte = sizeNibble or freqNibble
            if ((image[2].toInt() and 0xFF) == modeByte && (image[3].toInt() and 0xFF) == sizeFreqByte) {
                return image
            }
            val copy = image.clone()
            copy[2] = modeByte.toByte()
            copy[3] = sizeFreqByte.toByte()
            val hashAppended = (copy[23].toInt() and 0xFF) == 1
            if (hashAppended && copy.size >= 56) {
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(copy, 0, copy.size - 32)
                System.arraycopy(digest.digest(), 0, copy, copy.size - 32, 32)
            }
            return copy
        }

        private fun padTo4Bytes(data: ByteArray): ByteArray {
            val rem = data.size % 4
            if (rem == 0) return data
            val padded = ByteArray(data.size + (4 - rem)) { 0xFF.toByte() }
            System.arraycopy(data, 0, padded, 0, data.size)
            return padded
        }

        private fun flashSizeBytes(flashSize: String): Int = when (flashSize) {
            "1MB" -> 1 * 1024 * 1024
            "2MB" -> 2 * 1024 * 1024
            "4MB" -> 4 * 1024 * 1024
            "8MB" -> 8 * 1024 * 1024
            "16MB" -> 16 * 1024 * 1024
            else -> 4 * 1024 * 1024
        }

        internal fun zlibCompress(input: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.BEST_COMPRESSION)
            try {
                deflater.setInput(input)
                deflater.finish()
                val out = ByteArrayOutputStream(maxOf(256, input.size / 2))
                val buf = ByteArray(8192)
                while (!deflater.finished()) {
                    val count = deflater.deflate(buf)
                    if (count > 0) out.write(buf, 0, count)
                }
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        internal fun md5Hex(data: ByteArray): String {
            val digest = MessageDigest.getInstance("MD5").digest(data)
            return digest.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
        }

        private fun checkInterrupted() {
            if (Thread.currentThread().isInterrupted) {
                throw FlasherError("操作已取消。")
            }
        }
    }
}
