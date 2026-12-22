package com.qcby.vehiclecontrol.flasher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidStubProvider(private val context: Context) : StubProvider {
    override fun loadStub(chip: EspChipTarget): StubBinary? {
        val assetPath = "esptool-stubs/${chip.id}.json"
        return try {
            val json = context.assets.open(assetPath).use { it.readBytes().toString(Charsets.UTF_8) }
            StubBinary.fromJson(json)
        } catch (_: IOException) {
            null
        }
    }
}

internal class AndroidBundleManager(private val context: Context) {
    val importedDir: File
        get() = File(context.filesDir, "imported-firmware-bundles")

    fun hasBuiltInBundle(): Boolean = try {
        context.assets.open("firmware-bundles/manifest.json").use { true }
    } catch (_: IOException) {
        false
    }

    fun hasImportedBundle(): Boolean = File(importedDir, "manifest.json").isFile

    fun loadActiveBundle(): FirmwareBundle? {
        if (hasImportedBundle()) {
            try {
                return FirmwareBundle(DirectoryFirmwareSource(importedDir, "已导入固件包"))
            } catch (_: ManifestError) {
                // Fall back to built-in if imported directory is damaged.
            }
        }
        return loadBuiltInBundle()
    }

    fun loadBuiltInBundle(): FirmwareBundle? {
        if (!hasBuiltInBundle()) return null
        return try {
            FirmwareBundle(StreamMapFirmwareSource("内置固件包") { rel ->
                context.assets.open("firmware-bundles/$rel")
            })
        } catch (_: ManifestError) {
            null
        }
    }

    fun clearImportedBundle() {
        if (importedDir.exists()) {
            importedDir.deleteRecursively()
        }
    }
}

internal class AndroidUsbSerialProvider(
    private val context: Context
) : SerialDeviceProvider {
    private val usbManager: UsbManager? = context.getSystemService(UsbManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val permissionAction = "${context.packageName}.USB_PERMISSION"

    override fun listDevices(): List<UsbDeviceDescriptor> {
        val mgr = usbManager ?: return emptyList()
        return mgr.deviceList.values
            .mapNotNull { dev -> toDescriptor(mgr, dev) }
            .sortedWith(compareByDescending<UsbDeviceDescriptor> { it.priority }.thenBy { it.id })
    }

    fun hasUsbHost(): Boolean = usbManager != null

    fun findRawDevice(id: String): UsbDevice? =
        usbManager?.deviceList?.values?.singleOrNull { "${it.deviceName}#${it.deviceId}" == id }

    fun hasPermission(deviceId: String): Boolean {
        val mgr = usbManager ?: return false
        val dev = findRawDevice(deviceId) ?: return false
        return mgr.hasPermission(dev)
    }

    /**
     * Ensures USB Host permission on the calling (background) thread by triggering Android's
     * permission dialog on the main thread when needed and awaiting the broadcast response.
     */
    @Throws(IOException::class)
    fun ensurePermission(device: UsbDevice, timeoutSeconds: Long = 30L) {
        val mgr = usbManager ?: throw FlasherError("当前设备不支持 USB OTG 主机模式。")
        if (mgr.hasPermission(device)) return

        val latch = CountDownLatch(1)
        val granted = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != permissionAction) return
                val target: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (target != null && target.deviceId == device.deviceId &&
                    target.vendorId == device.vendorId && target.productId == device.productId) {
                    granted.set(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || mgr.hasPermission(device))
                    latch.countDown()
                }
            }
        }
        val filter = IntentFilter(permissionAction)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        try {
            val piIntent = Intent(permissionAction).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, device.deviceId, piIntent, flags)
            mainHandler.post {
                try {
                    mgr.requestPermission(device, pendingIntent)
                } catch (_: Throwable) {
                    latch.countDown()
                }
            }
            val completed = try {
                latch.await(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw FlasherError("已取消 USB 权限申请。")
            }
            if (!completed || (!granted.get() && !mgr.hasPermission(device))) {
                throw UsbPermissionError("未获得 USB 设备访问权限，请在系统弹窗中点击「允许」后重试。")
            }
        } finally {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // ignore
            }
        }
    }

    override fun open(device: UsbDeviceDescriptor, baudRate: Int): SerialConnection {
        val mgr = usbManager ?: throw FlasherError("当前设备不支持 USB OTG 主机模式。")
        val raw = findRawDevice(device.id)
            ?: throw FlasherError("找不到所选 USB 设备，请检查 OTG 连接并刷新列表。")
        ensurePermission(raw)
        val live = findRawDevice(device.id) ?: throw FlasherError("设备已断开，请重新选择。")
        if (!mgr.hasPermission(live)) throw UsbPermissionError("USB 授权已失效，请重新选择。")
        val enriched = toDescriptor(mgr, live) ?: throw FlasherError("请重新选择设备。")
        requireBoard(device, enriched, grantingPermission = true)
        val conn = mgr.openDevice(live)
            ?: throw FlasherError("无法打开 USB 设备，请重新插拔数据线并重试。")
        return try {
            val anchor = PortAnchor(enriched.id, listOf(enriched))
            requireBoard(enriched, anchor.resolve(listDevices()))
            when (enriched.driverKind) {
                UsbDriverKind.ESPRESSIF_USB_JTAG, UsbDriverKind.CDC_ACM ->
                    CdcAcmConnection(raw, conn, enriched, baudRate)
                UsbDriverKind.CH34X ->
                    Ch34xConnection(raw, conn, enriched, baudRate)
                UsbDriverKind.CP210X ->
                    Cp210xConnection(raw, conn, enriched, baudRate)
                UsbDriverKind.FTDI ->
                    FtdiConnection(raw, conn, enriched, baudRate)
            }
        } catch (error: IOException) {
            conn.close()
            throw error
        }
    }

    fun registerHotplugReceiver(onChange: () -> Unit): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                onChange()
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        return receiver
    }

    fun unregisterHotplugReceiver(receiver: BroadcastReceiver) {
        try {
            context.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // ignore
        }
    }

    private fun toDescriptor(mgr: UsbManager, dev: UsbDevice): UsbDeviceDescriptor? {
        val kind = probeDriver(dev) ?: return null
        val product = try {
            dev.productName?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: SecurityException) {
            null
        } ?: kind.displayHint
        val serial = if (mgr.hasPermission(dev)) {
            try {
                dev.serialNumber?.trim()?.takeIf { it.isNotEmpty() }
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }
        return UsbDeviceDescriptor(
            id = "${dev.deviceName}#${dev.deviceId}",
            displayName = product,
            vendorId = dev.vendorId,
            productId = dev.productId,
            serialNumber = serial,
            driverKind = kind
        )
    }

    companion object {
        fun probeDriver(device: UsbDevice): UsbDriverKind? {
            val vid = device.vendorId
            val pid = device.productId
            if (vid == UsbDeviceDescriptor.ESPRESSIF_VID && pid in setOf(0x1001, 0x0002, 0x0009)) {
                return UsbDriverKind.ESPRESSIF_USB_JTAG
            }
            if (vid == 0x1A86) {
                return when (pid) {
                    0x7523, 0x5523, 0x7522 -> UsbDriverKind.CH34X
                    0x55D4, 0x55D3, 0x55D2, 0x55D8 -> UsbDriverKind.CDC_ACM
                    else -> null
                }
            }
            if (vid == 0x10C4 && pid in setOf(0xEA60, 0xEA70, 0xEA71)) {
                return UsbDriverKind.CP210X
            }
            if (vid == 0x0403 && pid in setOf(0x6001, 0x6010, 0x6011, 0x6014, 0x6015)) {
                return UsbDriverKind.FTDI
            }
            // Fallback: generic CDC-ACM device with a COMM interface and bulk IN/OUT endpoints
            var hasComm = false
            var hasDataBulk = false
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM) hasComm = true
                if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                    if (findBulkEndpoints(iface) != null) hasDataBulk = true
                }
            }
            return if (hasComm && hasDataBulk) UsbDriverKind.CDC_ACM else null
        }

        internal fun findBulkEndpoints(iface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
            var readEp: UsbEndpoint? = null
            var writeEp: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) readEp = ep else writeEp = ep
                }
            }
            return if (readEp != null && writeEp != null) readEp to writeEp else null
        }
    }
}

private abstract class BaseAndroidSerialConnection(
    protected val device: UsbDevice,
    protected val connection: UsbDeviceConnection,
    override val descriptor: UsbDeviceDescriptor
) : SerialConnection {
    protected val claimedInterfaces = ArrayList<UsbInterface>()
    protected lateinit var readEndpoint: UsbEndpoint
    protected lateinit var writeEndpoint: UsbEndpoint
    @Volatile protected var currentBaudRate: Int = 115200
    override val baudRate: Int get() = currentBaudRate
    @Volatile private var closed = false
    private val status = ByteArray(2)
    private val readGuard = UsbReadGuard(descriptor.driverKind) {
        // USB standard GET_STATUS (device). Does not consume serial bytes or toggle reset lines.
        !closed && connection.controlTransfer(UsbConstants.USB_DIR_IN, 0, 0, 0,
            status, status.size, 100) == status.size
    }

    protected fun claim(iface: UsbInterface) {
        if (!connection.claimInterface(iface, true)) {
            throw FlasherError("无法独占 USB 串口接口（#${iface.id}），请关闭其他占用 USB 的应用。")
        }
        claimedInterfaces.add(iface)
    }

    override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
        if (closed) throw IOException("USB 串口已关闭。")
        var pos = offset
        val end = offset + length
        val maxChunk = maxOf(writeEndpoint.maxPacketSize, 4096)
        while (pos < end) {
            val chunkLen = minOf(maxChunk, end - pos)
            val written = connection.bulkTransfer(writeEndpoint, data, pos, chunkLen, timeoutMs)
            if (written <= 0) {
                throw IOException("USB 串口写入失败或已断开（written=$written）。")
            }
            pos += written
        }
    }

    protected fun readBulk(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (closed) throw IOException("USB 串口已关闭。")
        val start = monotonicMs()
        val count = connection.bulkTransfer(readEndpoint, dest, offset, length, timeoutMs)
        return readGuard.checkedRead(count, monotonicMs() - start, timeoutMs)
    }

    override fun read(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
        readBulk(dest, offset, length, timeoutMs)

    override fun purgeInput() {
        val junk = ByteArray(1024)
        for (i in 0 until 8) {
            val count = read(junk, timeoutMs = 10)
            if (count <= 0) break
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        for (iface in claimedInterfaces) {
            try {
                connection.releaseInterface(iface)
            } catch (_: Throwable) {
                // ignore
            }
        }
        claimedInterfaces.clear()
        try {
            connection.close()
        } catch (_: Throwable) {
            // ignore
        }
    }
}

private class CdcAcmConnection(
    device: UsbDevice,
    connection: UsbDeviceConnection,
    descriptor: UsbDeviceDescriptor,
    initialBaud: Int
) : BaseAndroidSerialConnection(device, connection, descriptor) {
    private val controlInterfaceId: Int

    init {
        var ctrlIface: UsbInterface? = null
        var dataIface: UsbInterface? = null
        var endpoints: Pair<UsbEndpoint, UsbEndpoint>? = null

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (ctrlIface == null && iface.interfaceClass == UsbConstants.USB_CLASS_COMM) {
                ctrlIface = iface
            }
            if (dataIface == null && iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                val eps = AndroidUsbSerialProvider.findBulkEndpoints(iface)
                if (eps != null) {
                    dataIface = iface
                    endpoints = eps
                }
            }
        }
        if (dataIface == null || endpoints == null) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                val eps = AndroidUsbSerialProvider.findBulkEndpoints(iface)
                if (eps != null) {
                    dataIface = iface
                    endpoints = eps
                    break
                }
            }
        }
        if (dataIface == null || endpoints == null) {
            throw FlasherError("未找到可用的 USB CDC 串口端点。")
        }
        if (ctrlIface != null && ctrlIface.id != dataIface.id) {
            claim(ctrlIface)
        }
        claim(dataIface)
        controlInterfaceId = (ctrlIface ?: dataIface).id
        readEndpoint = endpoints.first
        writeEndpoint = endpoints.second

        // Keep DTR/RTS deasserted before setting line coding so normal open never resets the board.
        setDtrRts(dtr = false, rts = false)
        setBaudRate(initialBaud)
    }

    override fun setBaudRate(baudRate: Int) {
        val msg = byteArrayOf(
            (baudRate and 0xFF).toByte(),
            ((baudRate ushr 8) and 0xFF).toByte(),
            ((baudRate ushr 16) and 0xFF).toByte(),
            ((baudRate ushr 24) and 0xFF).toByte(),
            0, // 1 stop bit
            0, // no parity
            8  // 8 data bits
        )
        val res = connection.controlTransfer(USB_RT_ACM, SET_LINE_CODING, 0, controlInterfaceId, msg, msg.size, CTRL_TIMEOUT_MS)
        if (res < 0) throw IOException("CDC SET_LINE_CODING 失败。")
        currentBaudRate = baudRate
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        val value = (if (dtr) 0x01 else 0) or (if (rts) 0x02 else 0)
        val res = connection.controlTransfer(USB_RT_ACM, SET_CONTROL_LINE_STATE, value, controlInterfaceId, null, 0, CTRL_TIMEOUT_MS)
        if (res < 0) throw IOException("CDC SET_CONTROL_LINE_STATE 失败。")
    }

    companion object {
        private const val USB_RT_ACM = UsbConstants.USB_TYPE_CLASS or 0x01 // Host-to-device, Class, Interface
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
        private const val CTRL_TIMEOUT_MS = 2000
    }
}

private class Ch34xConnection(
    device: UsbDevice,
    connection: UsbDeviceConnection,
    descriptor: UsbDeviceDescriptor,
    initialBaud: Int
) : BaseAndroidSerialConnection(device, connection, descriptor) {
    init {
        for (i in 0 until device.interfaceCount) {
            claim(device.getInterface(i))
        }
        val dataIface = device.getInterface(device.interfaceCount - 1)
        val eps = AndroidUsbSerialProvider.findBulkEndpoints(dataIface)
            ?: throw FlasherError("CH34x 未找到有效的收发端点。")
        readEndpoint = eps.first
        writeEndpoint = eps.second

        val buf = ByteArray(2)
        controlIn(0x5F, 0, 0, buf)
        if (controlOut(0xA1, 0, 0) < 0) throw IOException("CH34x 初始化失败 (#2)。")
        applyBaud(initialBaud)
        controlIn(0x95, 0x2518, 0, buf)
        if (controlOut(0x9A, 0x2518, LCR_8N1) < 0) throw IOException("CH34x 串口参数设置失败。")
        controlIn(0x95, 0x0706, 0, buf)
        if (controlOut(0xA1, 0x501F, 0xD90A) < 0) throw IOException("CH34x 初始化失败 (#7)。")
        applyBaud(initialBaud)
        setDtrRts(dtr = false, rts = false)
        controlIn(0x95, 0x0706, 0, buf)
        controlOut(0x9A, 0x2727, 0x0000) // no hardware flow control
    }

    private fun controlOut(request: Int, value: Int, index: Int): Int =
        connection.controlTransfer(REQ_OUT, request, value, index, null, 0, CTRL_TIMEOUT_MS)

    private fun controlIn(request: Int, value: Int, index: Int, buf: ByteArray): Int =
        connection.controlTransfer(REQ_IN, request, value, index, buf, buf.size, CTRL_TIMEOUT_MS)

    private fun applyBaud(baud: Int) {
        val factor: Long
        var divisor: Long
        when (baud) {
            921600 -> {
                divisor = 7L
                factor = 0xF300L
            }
            307200 -> {
                divisor = 7L
                factor = 0xD900L
            }
            else -> {
                var f = 1532620800L / baud.toLong()
                var d = 3L
                while (f > 0xFFF0L && d > 0L) {
                    f = f ushr 3
                    d--
                }
                if (f > 0xFFF0L) throw IOException("CH34x 不支持波特率 $baud。")
                factor = 0x10000L - f
                divisor = d
            }
        }
        divisor = divisor or 0x0080L
        val val1 = ((factor and 0xFF00L) or divisor).toInt()
        val val2 = (factor and 0xFFL).toInt()
        if (controlOut(0x9A, 0x1312, val1) < 0 || controlOut(0x9A, 0x0F2C, val2) < 0) {
            throw IOException("CH34x 设置波特率失败。")
        }
        currentBaudRate = baud
    }

    override fun setBaudRate(baudRate: Int) {
        applyBaud(baudRate)
        if (controlOut(0x9A, 0x2518, LCR_8N1) < 0) {
            throw IOException("CH34x 更新 8N1 失败。")
        }
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        val bits = (if (dtr) SCL_DTR else 0) or (if (rts) SCL_RTS else 0)
        if (controlOut(0xA4, bits.inv(), 0) < 0) {
            throw IOException("CH34x 设置 DTR/RTS 失败。")
        }
    }

    companion object {
        private const val REQ_OUT = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT
        private const val REQ_IN = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_IN
        private const val LCR_8N1 = 0x80 or 0x40 or 0x03 // RX_EN | TX_EN | CS8
        private const val SCL_DTR = 0x20
        private const val SCL_RTS = 0x40
        private const val CTRL_TIMEOUT_MS = 2000
    }
}

private class Cp210xConnection(
    device: UsbDevice,
    connection: UsbDeviceConnection,
    descriptor: UsbDeviceDescriptor,
    initialBaud: Int
) : BaseAndroidSerialConnection(device, connection, descriptor) {
    private val portIndex = 0

    init {
        val dataIface = device.getInterface(portIndex)
        claim(dataIface)
        val eps = AndroidUsbSerialProvider.findBulkEndpoints(dataIface)
            ?: throw FlasherError("CP210x 未找到有效的收发端点。")
        readEndpoint = eps.first
        writeEndpoint = eps.second

        setConfigSingle(0x00, 0x0001) // IFC_ENABLE = UART_ENABLE
        setDtrRts(dtr = false, rts = false)
        setBaudRate(initialBaud)
        setConfigSingle(0x03, 0x0800) // SET_LINE_CTL: 8N1
    }

    private fun setConfigSingle(request: Int, value: Int) {
        val res = connection.controlTransfer(REQ_OUT, request, value, portIndex, null, 0, CTRL_TIMEOUT_MS)
        if (res < 0) throw IOException("CP210x 控制命令 0x${request.toString(16)} 失败。")
    }

    override fun setBaudRate(baudRate: Int) {
        val data = byteArrayOf(
            (baudRate and 0xFF).toByte(),
            ((baudRate ushr 8) and 0xFF).toByte(),
            ((baudRate ushr 16) and 0xFF).toByte(),
            ((baudRate ushr 24) and 0xFF).toByte()
        )
        val res = connection.controlTransfer(REQ_OUT, 0x1E, 0, portIndex, data, 4, CTRL_TIMEOUT_MS)
        if (res < 0) throw IOException("CP210x 设置波特率失败。")
        currentBaudRate = baudRate
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        val value = (if (dtr) 0x0101 else 0x0100) or (if (rts) 0x0202 else 0x0200)
        setConfigSingle(0x07, value) // SILABSER_SET_MHS
    }

    override fun close() {
        try {
            connection.controlTransfer(REQ_OUT, 0x00, 0x0000, portIndex, null, 0, 500)
        } catch (_: Throwable) {
            // ignore
        }
        super.close()
    }

    companion object {
        private const val REQ_OUT = 0x41
        private const val CTRL_TIMEOUT_MS = 2000
    }
}

private class FtdiConnection(
    device: UsbDevice,
    connection: UsbDeviceConnection,
    descriptor: UsbDeviceDescriptor,
    initialBaud: Int
) : BaseAndroidSerialConnection(device, connection, descriptor) {
    private val channel = 1
    private val rawReadBuf: ByteArray
    private val multiPort: Boolean = device.interfaceCount > 1

    init {
        val dataIface = device.getInterface(0)
        claim(dataIface)
        val eps = AndroidUsbSerialProvider.findBulkEndpoints(dataIface)
            ?: throw FlasherError("FTDI 未找到有效的收发端点。")
        readEndpoint = eps.first
        writeEndpoint = eps.second
        rawReadBuf = ByteArray(maxOf(readEndpoint.maxPacketSize, 64) * 8)

        ctrlOut(0x00, 0x0000, channel) // RESET_ALL
        ctrlOut(0x02, 0x0000, channel) // FLOW_CONTROL = NONE
        ctrlOut(0x09, 2, channel)      // SET_LATENCY_TIMER = 2ms
        setDtrRts(dtr = false, rts = false)
        setBaudRate(initialBaud)
        ctrlOut(0x04, 0x0008, channel) // SET_DATA = 8N1
    }

    private fun ctrlOut(request: Int, value: Int, index: Int) {
        val res = connection.controlTransfer(REQ_OUT, request, value, index, null, 0, CTRL_TIMEOUT_MS)
        if (res < 0) throw IOException("FTDI 控制命令 0x${request.toString(16)} 失败。")
    }

    override fun setBaudRate(baudRate: Int) {
        var divisor: Int
        var subdivisor: Int
        when {
            baudRate >= 2_500_000 -> {
                divisor = 0
                subdivisor = 0
            }
            baudRate >= 1_750_000 -> {
                divisor = 1
                subdivisor = 0
            }
            else -> {
                val raw = ((24_000_000 shl 1) / baudRate + 1) ushr 1
                subdivisor = raw and 0x07
                divisor = raw ushr 3
            }
        }
        var value = divisor
        var index = 0
        when (subdivisor) {
            4 -> value = value or 0x4000
            2 -> value = value or 0x8000
            1 -> value = value or 0xC000
            3 -> index = index or 1
            5 -> {
                value = value or 0x4000
                index = index or 1
            }
            6 -> {
                value = value or 0x8000
                index = index or 1
            }
            7 -> {
                value = value or 0xC000
                index = index or 1
            }
        }
        if (multiPort) {
            index = (index shl 8) or channel
        }
        ctrlOut(0x03, value, index)
        currentBaudRate = baudRate
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        val value = (if (dtr) 0x0101 else 0x0100) or (if (rts) 0x0202 else 0x0200)
        ctrlOut(0x01, value, channel)
    }

    override fun read(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        val maxPkt = maxOf(readEndpoint.maxPacketSize, 64)
        val toRead = minOf(rawReadBuf.size, maxOf(maxPkt, ((length / maxOf(1, maxPkt - 2)) + 1) * maxPkt))
        val rawLen = readBulk(rawReadBuf, 0, toRead, timeoutMs)
        if (rawLen <= 2) return 0
        // Strip the 2-byte FTDI modem status header at the start of every maxPacketSize USB packet.
        var dstPos = offset
        val dstEnd = offset + length
        var srcPos = 0
        while (srcPos < rawLen && dstPos < dstEnd) {
            val pktEnd = minOf(srcPos + maxPkt, rawLen)
            val payloadLen = pktEnd - (srcPos + 2)
            if (payloadLen > 0) {
                val copyLen = minOf(payloadLen, dstEnd - dstPos)
                System.arraycopy(rawReadBuf, srcPos + 2, dest, dstPos, copyLen)
                dstPos += copyLen
            }
            srcPos += maxPkt
        }
        return dstPos - offset
    }

    override fun purgeInput() {
        ctrlOut(0x00, 0x0001, channel) // RESET_PURGE_RX
        super.purgeInput()
    }

    companion object {
        private const val REQ_OUT = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT
        private const val CTRL_TIMEOUT_MS = 2000
    }
}
