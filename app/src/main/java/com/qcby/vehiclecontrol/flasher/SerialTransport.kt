package com.qcby.vehiclecontrol.flasher

import java.io.IOException

internal enum class UsbDriverKind(val displayHint: String) {
    ESPRESSIF_USB_JTAG("Espressif USB"),
    CDC_ACM("USB CDC 串口"),
    CH34X("CH340/CH341 串口"),
    CP210X("CP210x 串口"),
    FTDI("FTDI 串口")
}

internal data class UsbDeviceDescriptor(
    val id: String,
    val displayName: String,
    val vendorId: Int,
    val productId: Int,
    val serialNumber: String?,
    val driverKind: UsbDriverKind
) {
    val isEspressifNative: Boolean
        get() = vendorId == ESPRESSIF_VID

    val isNativeUsbJtag: Boolean
        get() = vendorId == ESPRESSIF_VID && productId == ESPRESSIF_JTAG_PID

    val isNativeUsbOtg: Boolean
        get() = vendorId == ESPRESSIF_VID && (productId == 0x0002 || productId == 0x0009)

    val likelyEsp: Boolean
        get() = vendorId == ESPRESSIF_VID || vendorId in BRIDGE_VIDS

    val priority: Int
        get() = when {
            isEspressifNative -> 2
            likelyEsp -> 1
            else -> 0
        }

    fun summaryLabel(): String {
        val vidPid = String.format("%04X:%04X", vendorId, productId)
        val suffix = if (isEspressifNative) " · Espressif USB" else if (likelyEsp) " · ${driverKind.displayHint}" else ""
        return "$displayName ($vidPid)$suffix"
    }

    companion object {
        const val ESPRESSIF_VID = 0x303A
        const val ESPRESSIF_JTAG_PID = 0x1001
        val BRIDGE_VIDS: Set<Int> = setOf(0x1A86, 0x10C4, 0x0403)
    }
}

/**
 * Tracks a USB board across hard-reset re-enumeration (matching pc-flasher's PortAnchor),
 * without guessing blindly when multiple identical boards are connected.
 */
internal class PortAnchor(
    val originalId: String,
    snapshot: List<UsbDeviceDescriptor>
) {
    val original = snapshot.singleOrNull { it.id == originalId }

    // Permission may hide a known serial after reset. Only open this candidate for
    // permission, then compare the newly visible serial before sending any command.
    fun permissionCandidate(current: List<UsbDeviceDescriptor>): UsbDeviceDescriptor? {
        val board = original ?: return null
        if (board.serialNumber.isNullOrBlank()) return null
        return current.singleOrNull()?.takeIf {
            it.serialNumber.isNullOrBlank() && it.vendorId == board.vendorId && it.productId == board.productId
        }
    }

    fun resolve(current: List<UsbDeviceDescriptor>): UsbDeviceDescriptor? {
        val board = original ?: return null
        val serial = board.serialNumber?.takeIf { it.isNotBlank() }
        if (serial == null && current.size != 1) return null
        val match = current.singleOrNull {
            it.vendorId == board.vendorId && it.productId == board.productId &&
                if (serial != null) it.serialNumber == serial
                else it.id == board.id && it.serialNumber.isNullOrBlank()
        } ?: return null
        if (match.id != board.id && current.any { it.id == board.id }) return null
        return match
    }
}

internal fun requireBoard(expected: UsbDeviceDescriptor, actual: UsbDeviceDescriptor?,
                          grantingPermission: Boolean = false) {
    if (actual == null || actual.id != expected.id || actual.vendorId != expected.vendorId ||
        actual.productId != expected.productId ||
        (actual.serialNumber != expected.serialNumber && !(grantingPermission && expected.serialNumber.isNullOrBlank()))) {
        throw FlasherError("USB 设备身份发生变化，请返回重新选择设备。")
    }
}

internal fun keepEraseConsent(board: UsbDeviceDescriptor?, current: UsbDeviceDescriptor?): Boolean =
    board != null && board == current

internal fun maskedCredential(value: String, visible: Boolean = false): String =
    if (visible || value.isEmpty()) value else "••••••••"

internal fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

/** One guard per open port. A negative bulk read need not mean the board disappeared. */
internal class UsbReadGuard(private val driver: UsbDriverKind, private val deviceResponds: () -> Boolean) {
    private var immediateErrors = 0

    fun checkedRead(count: Int, elapsedMs: Long, timeoutMs: Int): Int {
        if (count >= 0) {
            immediateErrors = 0
            return count
        }
        // Some hosts return -1 slightly early, especially during the 10 ms input drain.
        // Only a timed read can represent an idle port. Never retry writes here.
        if ((count == -1 || count == -110) && timeoutMs > 0) {
            if (elapsedMs >= timeoutMs) {
                immediateErrors = 0
                return 0
            }
            // A working control endpoint alone cannot rule out a stalled bulk endpoint.
            if (elapsedMs * 2 < timeoutMs) immediateErrors++ else immediateErrors = 0
            if (immediateErrors <= 2 && deviceResponds()) return 0
        }
        throw UsbReadError("USB 读取失败（${driver.displayHint}，返回 $count，${elapsedMs}/${timeoutMs} ms）。请关闭其他串口应用，重新插拔 OTG 后再试。")
    }
}

internal interface SerialConnection : AutoCloseable {
    val descriptor: UsbDeviceDescriptor
    val baudRate: Int

    @Throws(IOException::class)
    fun setBaudRate(baudRate: Int)

    @Throws(IOException::class)
    fun setDtrRts(dtr: Boolean, rts: Boolean)

    @Throws(IOException::class)
    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size, timeoutMs: Int = 3000)

    /** Returns number of bytes read, or 0 on timeout. Throws IOException if disconnected. */
    @Throws(IOException::class)
    fun read(dest: ByteArray, offset: Int = 0, length: Int = dest.size, timeoutMs: Int = 150): Int

    @Throws(IOException::class)
    fun purgeInput()
}

internal interface SerialDeviceProvider {
    fun listDevices(): List<UsbDeviceDescriptor>

    @Throws(IOException::class)
    fun open(device: UsbDeviceDescriptor, baudRate: Int = 115200): SerialConnection
}

internal open class FlasherError(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class UsbReadError(message: String) : FlasherError(message)

internal class UsbPermissionError(message: String) : FlasherError(message)
