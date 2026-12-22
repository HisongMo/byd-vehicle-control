package com.qcby.vehiclecontrol.flasher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

internal class UsbFlasherPanel(
    private val activity: Activity,
    private val onSwitchToKeySync: (ip: String?, lanCode: String?, bleOnly: Boolean?) -> Unit
) {
    private val appContext: Context = activity.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val usbProvider = AndroidUsbSerialProvider(appContext)
    private val bundleManager = AndroidBundleManager(appContext)
    private val flasher = Esp32Flasher(stubProvider = AndroidStubProvider(appContext))
    private val provisioner = UsbProvisionClient(usbProvider)

    private var hotplugReceiver: BroadcastReceiver? = null
    private var destroyed = false

    // Wizard state (single owner)
    private var step = 1
    private var busy = false
    private var flashing = false
    private var flashed = false
    private var devices: List<UsbDeviceDescriptor> = emptyList()
    private var selectedDeviceId: String = ""
        set(value) {
            if (field != value) eraseNvsCheck.isChecked = false
            field = value
        }
    private var reveal = false
    @Volatile private var deviceGeneration = 0L
    private var portAnchor: PortAnchor? = null
    private var detectedChip: String = ""
    private var detectedMac: String = ""
    private var activeBundle: FirmwareBundle? = null
    private var selectedBundleId: String = ""
    private var boardHello: UsbBoardHello? = null
    private var provisionResult: WifiProvisionResult? = null
    private val flashLogs = ArrayList<String>()

    // Root views
    val rootView: LinearLayout
    private lateinit var stepIndicator: TextView
    private lateinit var deviceSummary: TextView
    private lateinit var noticeView: TextView

    // Step 1 views
    private lateinit var step1Card: LinearLayout
    private lateinit var portStatus: TextView
    private lateinit var deviceSpinner: Spinner
    private lateinit var refreshBtn: Button
    private lateinit var detectBtn: Button
    private lateinit var skipConnectBtn: Button
    private lateinit var directKeyBtn: Button
    private lateinit var helpToggle: TextView
    private lateinit var helpBody: TextView

    // Step 2 views
    private lateinit var step2Card: LinearLayout
    private lateinit var chipBadge: TextView
    private lateinit var bundleSourceStatus: TextView
    private lateinit var importZipBtn: Button
    private lateinit var clearImportBtn: Button
    private lateinit var profileContainer: LinearLayout
    private lateinit var eraseNvsCheck: CheckBox
    private lateinit var flashStateBox: LinearLayout
    private lateinit var flashMessage: TextView
    private lateinit var flashPercent: TextView
    private lateinit var flashProgress: ProgressBar
    private lateinit var flashLogToggle: TextView
    private lateinit var flashLogView: TextView
    private lateinit var flashBtn: Button
    private lateinit var skipFlashBtn: Button
    private lateinit var backFlashBtn: Button

    // Step 3 views
    private lateinit var step3Card: LinearLayout
    private lateinit var usbStatusTag: TextView
    private lateinit var usbMessage: TextView
    private lateinit var retryUsbBtn: Button
    private lateinit var wifiHotspotBox: LinearLayout
    private lateinit var wifiApSsid: TextView
    private lateinit var wifiApPassword: TextView
    private lateinit var wifiCopyApBtn: Button
    private lateinit var alreadyOnlineBox: LinearLayout
    private lateinit var onlineUrlText: TextView
    private lateinit var onlineCredText: TextView
    private lateinit var onlineToKeyBtn: Button
    private lateinit var openOnlineBtn: Button
    private lateinit var copyOnlineCodeBtn: Button
    private lateinit var wifiFieldsBox: LinearLayout
    private lateinit var scanBtn: Button
    private lateinit var scanStatus: TextView
    private lateinit var networksBox: LinearLayout
    private lateinit var ssidInput: EditText
    private lateinit var wifiPassInput: EditText
    private lateinit var showWifiPassCheck: CheckBox
    private lateinit var writeWifiBtn: Button
    private lateinit var wifiProgressText: TextView
    private lateinit var backWifiBtn: Button

    // Step 4 views
    private lateinit var step4Card: LinearLayout
    private lateinit var completeStatus: TextView
    private lateinit var adminUrlText: TextView
    private lateinit var openAdminBtn: Button
    private lateinit var lanUserText: TextView
    private lateinit var copyUserBtn: Button
    private lateinit var lanCodeText: TextView
    private lateinit var copyCodeBtn: Button
    private lateinit var doneHotspotBox: LinearLayout
    private lateinit var doneApSsid: TextView
    private lateinit var doneApPassword: TextView
    private lateinit var doneCopyApBtn: Button
    private lateinit var gotoKeyBtn: Button
    private lateinit var backDoneBtn: Button

    init {
        rootView = column()
        buildHeaderStrip(rootView)
        buildStep1(rootView)
        buildStep2(rootView)
        buildStep3(rootView)
        buildStep4(rootView)
        loadStoredBundle()
        refreshDevices()
        showStep(1)
    }

    fun isFlashing(): Boolean = flashing

    fun hasAttachedUsbDevice(): Boolean = usbProvider.listDevices().isNotEmpty()

    fun onStart() {
        if (hotplugReceiver == null) {
            hotplugReceiver = usbProvider.registerHotplugReceiver {
                main.post {
                    if (destroyed) return@post
                    deviceGeneration++
                    eraseNvsCheck.isChecked = false
                    if (step == 1 && !busy) {
                        refreshDevices()
                    }
                }
            }
        }
        resetConsentIfChanged()
        if (step == 1 && !busy) {
            refreshDevices()
        }
    }

    private fun resetConsentIfChanged() {
        val board = portAnchor?.original
        val live = usbProvider.listDevices().singleOrNull { it.id == board?.id }
        if (!keepEraseConsent(board, live)) eraseNvsCheck.isChecked = false
    }

    fun onStop() {
        eraseNvsCheck.isChecked = false
        reveal = false
        renderSecrets()
        hotplugReceiver?.let {
            usbProvider.unregisterHotplugReceiver(it)
            hotplugReceiver = null
        }
    }

    fun onDestroy() {
        destroyed = true
        onStop()
        setKeepScreenOn(false)
        executor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        wifiPassInput.text.clear()
    }

    fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_PICK_BUNDLE_ZIP) return false
        if (resultCode != Activity.RESULT_OK) return true
        val uri = data?.data ?: return true
        importBundleZipUri(uri)
        return true
    }

    private fun buildHeaderStrip(parent: LinearLayout) {
        val bar = column().apply {
            background = shape(PANEL, EDGE, 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        stepIndicator = label("步骤 1/4 · 连接开发板", 14, ACCENT, true)
        deviceSummary = label("等待 USB OTG 开发板连接", 13, MUTED)
        bar.addView(stepIndicator)
        add(bar, deviceSummary, 4)
        add(parent, bar, 0)

        noticeView = label("", 13, ERROR).apply {
            visibility = View.GONE
            background = shape(0x28FFA698, ERROR, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        add(parent, noticeView, 10)
    }

    private fun buildStep1(parent: LinearLayout) {
        step1Card = card(parent, "1. 连接开发板（USB OTG）")
        portStatus = label("等待 USB", 13, ACCENT, true)
        add(step1Card, portStatus, 4)
        add(
            step1Card,
            label(
                "用 Type-C / OTG 数据线连接 ESP32-C3 或 ESP32-S3。双口固件支持原生 USB 及连接 UART0 的 CH340、CP2102、FTDI 等转串口。",
                13,
                MUTED
            ),
            6
        )
        add(step1Card, label("USB 串口设备", 14, TEXT, true), 12)

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        deviceSpinner = Spinner(activity).apply {
            background = shape(BACKGROUND, EDGE, 13)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            minimumHeight = dp(48)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    selectedDeviceId = devices.getOrNull(pos)?.id.orEmpty()
                    updateControls()
                }

                override fun onNothingSelected(p: AdapterView<*>?) {
                    selectedDeviceId = ""
                    updateControls()
                }
            }
        }
        refreshBtn = button("刷新") { refreshDevices() }
        row.addView(deviceSpinner, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(refreshBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        add(step1Card, row, 6)

        detectBtn = button("检测芯片 →", true) { startDetect() }
        add(step1Card, detectBtn, 12)

        skipConnectBtn = button("跳过刷机，直接配 Wi-Fi") {
            val dev = currentSelectedDevice() ?: return@button
            portAnchor = PortAnchor(dev.id, devices)
            startWifiSetup()
        }
        add(step1Card, skipConnectBtn, 8)

        directKeyBtn = button("已有开发板？直接扫码写钥匙") {
            onSwitchToKeySync(null, null, null)
        }
        add(step1Card, directKeyBtn, 8)

        helpToggle = label("▸ 找不到设备或检测失败？点击查看排查提示", 13, MUTED).apply {
            setPadding(0, dp(6), 0, dp(4))
            setOnClickListener {
                val show = helpBody.visibility != View.VISIBLE
                helpBody.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "▾ 找不到设备或检测失败？" else "▸ 找不到设备或检测失败？点击查看排查提示"
            }
        }
        helpBody = label(
            "1. 请确认手机已开启 OTG（部分手机需在系统设置中开启 OTG 供电），并使用支持数据传输的线缆。\n" +
                "2. 请先断开其他烧录器或串口监视器。检测仍失败时，按住 BOOT，短按 RESET，松开 BOOT 后点「检测芯片」。\n" +
                "3. 刷入双口固件后，原生 USB 和 UART/COM 口都可以直接配 Wi-Fi，无需换线。旧版固件请使用原生 USB 口。",
            12,
            MUTED
        ).apply { visibility = View.GONE }
        add(step1Card, helpToggle, 8)
        add(step1Card, helpBody, 4)
    }

    private fun buildStep2(parent: LinearLayout) {
        step2Card = card(parent, "2. 选择固件并刷入")
        chipBadge = label("", 14, ACCENT, true)
        add(step2Card, chipBadge, 4)
        add(step2Card, label("选择与开发板一致的固件方案。刷写期间请保持 OTG 线连接且勿切出应用。", 13, MUTED), 6)

        val srcBox = column().apply {
            background = shape(BACKGROUND, EDGE, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        bundleSourceStatus = label("正在检查固件包…", 13, TEXT)
        srcBox.addView(bundleSourceStatus)
        val srcRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        importZipBtn = button("导入固件包 ZIP") { launchFilePicker(REQ_PICK_BUNDLE_ZIP, arrayOf("application/zip", "application/octet-stream", "*/*")) }
        srcRow.addView(importZipBtn, LinearLayout.LayoutParams(0, -2, 1f))
        add(srcBox, srcRow, 8)

        clearImportBtn = button("清除导入 / 切换回固件包") { clearCustomFirmware() }.apply {
            visibility = View.GONE
        }
        add(srcBox, clearImportBtn, 8)
        add(step2Card, srcBox, 10)

        profileContainer = column()
        add(step2Card, profileContainer, 10)

        eraseNvsCheck = CheckBox(activity).apply {
            text = "清空旧配置（擦除 NVS 0x9000，包括已保存的 Wi-Fi 等设置）"
            setTextColor(TEXT)
            buttonTintList = ColorStateList.valueOf(ACCENT)
        }
        add(step2Card, eraseNvsCheck, 4)

        flashStateBox = column().apply {
            visibility = View.GONE
            background = shape(BACKGROUND, EDGE, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val progRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        flashMessage = label("正在准备刷机…", 13, TEXT)
        flashPercent = label("0%", 13, ACCENT, true)
        progRow.addView(flashMessage, LinearLayout.LayoutParams(0, -2, 1f))
        progRow.addView(flashPercent, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        flashStateBox.addView(progRow)

        flashProgress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(ACCENT)
        }
        add(flashStateBox, flashProgress, 8)

        flashLogToggle = label("▸ 查看刷机日志", 12, MUTED).apply {
            setPadding(0, dp(4), 0, dp(2))
            setOnClickListener {
                val show = flashLogView.visibility != View.VISIBLE
                flashLogView.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "▾ 收起刷机日志" else "▸ 查看刷机日志"
            }
        }
        flashLogView = label("", 11, MUTED).apply {
            visibility = View.GONE
            typeface = Typeface.MONOSPACE
        }
        add(flashStateBox, flashLogToggle, 6)
        add(flashStateBox, flashLogView, 4)
        add(step2Card, flashStateBox, 10)

        flashBtn = button("一键刷入固件 →", true) { startFlash() }
        skipFlashBtn = button("跳过刷机，直接配 Wi-Fi") { startWifiSetup() }
        backFlashBtn = button("← 返回设备选择") { resetToStep1() }
        add(step2Card, flashBtn, 12)
        add(step2Card, skipFlashBtn, 8)
        add(step2Card, backFlashBtn, 8)
    }

    private fun buildStep3(parent: LinearLayout) {
        step3Card = card(parent, "3. 通过 USB 连接家庭 Wi-Fi")
        usbStatusTag = label("等待 USB", 13, ACCENT, true)
        add(step3Card, usbStatusTag, 4)
        add(step3Card, button("显示/隐藏口令与热点密码") { reveal = !reveal; renderSecrets() }, 6)
        wifiHotspotBox = column().apply {
            visibility = View.GONE
            background = shape(BACKGROUND, EDGE, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        wifiHotspotBox.addView(label("板载热点（AP · 192.168.4.1）", 12, MUTED))
        wifiApSsid = label("", 14, TEXT, true)
        wifiApPassword = label("", 13, ACCENT)
        wifiCopyApBtn = button("复制热点密码") {
            boardHello?.apPassword?.takeIf { it.isNotEmpty() }?.let { copyText(it, "热点密码") }
        }
        add(wifiHotspotBox, wifiApSsid, 4)
        add(wifiHotspotBox, wifiApPassword, 2)
        add(wifiHotspotBox, wifiCopyApBtn, 8)
        add(step3Card, wifiHotspotBox, 8)

        alreadyOnlineBox = column().apply {
            visibility = View.GONE
            background = shape(0x22F6BD77, ACCENT, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        alreadyOnlineBox.addView(label("板子已连入 Wi-Fi，可直接写钥匙", 14, ACCENT, true))
        onlineUrlText = label("", 13, TEXT)
        onlineCredText = label("", 12, MUTED)
        add(alreadyOnlineBox, onlineUrlText, 4)
        add(alreadyOnlineBox, onlineCredText, 2)
        onlineToKeyBtn = button("直接扫码写入蓝牙钥匙 →", true) {
            val h = boardHello ?: return@button
            handoffToKeySync(h.ip, h.lanCode, !h.has4g)
        }
        val onlineRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        openOnlineBtn = button("打开管理后台") {
            boardHello?.url?.takeIf { it.isNotEmpty() }?.let { openBrowser(it) }
        }
        copyOnlineCodeBtn = button("复制口令") {
            boardHello?.lanCode?.takeIf { it.isNotEmpty() }?.let { copyText(it, "局域网访问口令") }
        }
        onlineRow.addView(openOnlineBtn, LinearLayout.LayoutParams(0, -2, 1f))
        onlineRow.addView(copyOnlineCodeBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
        add(alreadyOnlineBox, onlineToKeyBtn, 8)
        add(alreadyOnlineBox, onlineRow, 8)
        add(step3Card, alreadyOnlineBox, 10)

        usbMessage = label("正在等待开发板的 USB 配网服务…", 13, MUTED)
        add(step3Card, usbMessage, 8)
        retryUsbBtn = button("重新连接 USB") { retryWifiUsbConnect() }.apply { visibility = View.GONE }
        add(step3Card, retryUsbBtn, 8)

        wifiFieldsBox = column().apply { visibility = View.GONE }
        val scanHead = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scanHead.addView(label("开发板仅支持 2.4 GHz Wi-Fi，可点选或手填：", 13, MUTED), LinearLayout.LayoutParams(0, -2, 1f))
        scanBtn = button("重新扫描") { startWifiScan() }
        scanHead.addView(scanBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        wifiFieldsBox.addView(scanHead)

        scanStatus = label("", 12, MUTED)
        add(wifiFieldsBox, scanStatus, 6)
        networksBox = column().apply { visibility = View.GONE }
        add(wifiFieldsBox, networksBox, 6)

        ssidInput = field(wifiFieldsBox, "Wi-Fi 名称（SSID）", "输入 2.4 GHz Wi-Fi 名称", InputType.TYPE_CLASS_TEXT)
        wifiPassInput = field(wifiFieldsBox, "Wi-Fi 密码（开放网络可留空）", "输入 Wi-Fi 密码", SECRET_INPUT)
        showWifiPassCheck = CheckBox(activity).apply {
            text = "显示 Wi-Fi 密码"
            setTextColor(TEXT)
            buttonTintList = ColorStateList.valueOf(ACCENT)
            setOnCheckedChangeListener { _, show ->
                wifiPassInput.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
                wifiPassInput.setSelection(wifiPassInput.text.length)
            }
        }
        add(wifiFieldsBox, showWifiPassCheck, 4)

        writeWifiBtn = button("写入 Wi-Fi 并联网 →", true) { startWriteWifi() }
        wifiProgressText = label("", 13, ACCENT).apply { visibility = View.GONE }
        add(wifiFieldsBox, writeWifiBtn, 10)
        add(wifiFieldsBox, wifiProgressText, 8)
        add(step3Card, wifiFieldsBox, 8)

        backWifiBtn = button("← 返回设备选择") { resetToStep1() }
        add(step3Card, backWifiBtn, 10)
    }

    private fun buildStep4(parent: LinearLayout) {
        step4Card = card(parent, "4. 配网完成")
        completeStatus = label("开发板已成功接入局域网。", 13, ACCENT, true)
        add(step4Card, completeStatus, 6)
        add(step4Card, button("显示/隐藏口令与热点密码") { reveal = !reveal; renderSecrets() }, 6)
        val resultBox = column().apply {
            background = shape(BACKGROUND, EDGE, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        resultBox.addView(label("局域网管理后台", 12, MUTED))
        adminUrlText = label("", 15, TEXT, true)
        openAdminBtn = button("在浏览器打开管理后台 ↗") {
            provisionResult?.url?.takeIf { it.isNotEmpty() }?.let { openBrowser(it) }
        }
        add(resultBox, adminUrlText, 2)
        add(resultBox, openAdminBtn, 6)

        add(resultBox, label("局域网访问用户名", 12, MUTED), 10)
        val userRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lanUserText = label("admin", 14, TEXT, true)
        copyUserBtn = button("复制") { copyText(lanUserText.text.toString(), "用户名") }
        userRow.addView(lanUserText, LinearLayout.LayoutParams(0, -2, 1f))
        userRow.addView(copyUserBtn, LinearLayout.LayoutParams(-2, -2))
        add(resultBox, userRow, 2)

        add(resultBox, label("局域网访问口令", 12, MUTED), 10)
        val codeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lanCodeText = label("", 14, ACCENT, true).apply { typeface = Typeface.MONOSPACE }
        copyCodeBtn = button("复制口令") {
            provisionResult?.lanCode?.takeIf { it.isNotEmpty() }?.let { copyText(it, "局域网访问口令") }
        }
        codeRow.addView(lanCodeText, LinearLayout.LayoutParams(0, -2, 1f))
        codeRow.addView(copyCodeBtn, LinearLayout.LayoutParams(-2, -2))
        add(resultBox, codeRow, 2)

        doneHotspotBox = column().apply { visibility = View.GONE }
        add(doneHotspotBox, label("板载热点（车旁调试用）", 12, MUTED), 10)
        doneApSsid = label("", 14, TEXT, true)
        doneApPassword = label("", 13, ACCENT)
        doneCopyApBtn = button("复制热点密码") {
            val pwd = provisionResult?.apPassword?.ifEmpty { boardHello?.apPassword.orEmpty() }.orEmpty()
            if (pwd.isNotEmpty()) copyText(pwd, "热点密码")
        }
        add(doneHotspotBox, doneApSsid, 2)
        add(doneHotspotBox, doneApPassword, 2)
        add(doneHotspotBox, doneCopyApBtn, 6)
        add(resultBox, doneHotspotBox, 4)

        add(step4Card, resultBox, 10)

        gotoKeyBtn = button("下一步：扫码写入蓝牙钥匙 →", true) {
            val r = provisionResult ?: return@button
            val bleOnly = (boardHello != null && !boardHello!!.has4g) || selectedBundleId.contains("bleonly")
            handoffToKeySync(r.ip, r.lanCode, bleOnly)
        }
        backDoneBtn = button("← 连接另一块开发板") { resetToStep1() }
        add(step4Card, gotoKeyBtn, 12)
        add(step4Card, backDoneBtn, 8)
    }

    private fun loadStoredBundle() {
        activeBundle = bundleManager.loadActiveBundle()
        renderFirmwareSection()
    }

    private fun refreshDevices() {
        if (!usbProvider.hasUsbHost()) {
            devices = emptyList()
            portStatus.text = "当前设备不支持 USB OTG"
            deviceSpinner.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, listOf("此手机不支持 USB OTG"))
            selectedDeviceId = ""
            updateControls()
            return
        }
        devices = usbProvider.listDevices()
        val labels = if (devices.isEmpty()) {
            listOf("未检测到 USB 串口设备（请插入 OTG 线）")
        } else {
            devices.map { it.summaryLabel() }
        }
        val adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        deviceSpinner.adapter = adapter
        if (devices.isNotEmpty()) {
            val keepIndex = devices.indexOfFirst { it.id == selectedDeviceId }
            val chosen = if (keepIndex >= 0) keepIndex else 0
            deviceSpinner.setSelection(chosen)
            selectedDeviceId = devices[chosen].id
            portStatus.text = "已发现 ${devices.size} 个 USB 串口"
        } else {
            selectedDeviceId = ""
            portStatus.text = "等待 USB OTG 连接"
        }
        updateControls()
    }

    private fun currentSelectedDevice(): UsbDeviceDescriptor? =
        devices.firstOrNull { it.id == selectedDeviceId }

    private fun startDetect() {
        val dev = currentSelectedDevice() ?: return
        portAnchor = PortAnchor(dev.id, devices)
        showNotice("")
        runSerialWork("正在检测芯片型号（首次连接请允许 USB 权限）…") {
            usbProvider.open(dev, 115200).use { conn ->
                val newAnchor = PortAnchor(conn.descriptor.id, listOf(conn.descriptor))
                val result = flasher.detect(conn)
                result to newAnchor
            }
        }.then { (result, newAnchor) ->
            portAnchor = newAnchor
            detectedChip = result.chip
            detectedMac = result.mac.orEmpty()
            selectedBundleId = result.recommendedBundle.orEmpty()
            chipBadge.text = buildString {
                append("已识别芯片：").append(result.chipDisplayName)
                if (detectedMac.isNotEmpty()) append(" · MAC ").append(detectedMac)
            }
            flashStateBox.visibility = View.GONE
            renderFirmwareSection()
            showStep(2)
            if (result.recommendedBundle == null) {
                showNotice("当前芯片（${result.chip}）没有匹配的内置方案。", true)
            }
        }
    }

    private fun renderFirmwareSection() {
        profileContainer.removeAllViews()
        val bundle = activeBundle

        clearImportBtn.visibility = if (bundleManager.hasImportedBundle()) View.VISIBLE else View.GONE

        if (bundle == null) {
            bundleSourceStatus.text = "请导入含 manifest.json 的标准固件包 ZIP。"
            profileContainer.visibility = View.GONE
            updateControls()
            return
        }

        bundleSourceStatus.text = "当前固件源：${bundle.sourceLabel}（3 套方案）"
        profileContainer.visibility = View.VISIBLE

        if (selectedBundleId.isEmpty() || bundle.profiles[selectedBundleId]?.chip != detectedChip) {
            selectedBundleId = FirmwareBundle.recommendedProfileForChip(detectedChip)
                ?.takeIf { bundle.profiles[it]?.chip == detectedChip }
                .orEmpty()
        }

        for (profile in bundle.profiles.values) {
            val matchesChip = detectedChip.isEmpty() || profile.chip == detectedChip
            val selected = matchesChip && profile.id == selectedBundleId
            val cardView = column().apply {
                background = shape(
                    if (selected) 0x24F6BD77 else BACKGROUND,
                    if (selected) ACCENT else EDGE,
                    14
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                alpha = if (matchesChip) 1f else 0.45f
                isEnabled = matchesChip
                setOnClickListener {
                    if (!busy && matchesChip) {
                        selectedBundleId = profile.id
                        renderFirmwareSection()
                    }
                }
            }
            val titleRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            titleRow.addView(
                label((if (selected) "● " else "○ ") + profile.name, 14, if (selected) ACCENT else TEXT, true),
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            titleRow.addView(
                label(if (matchesChip) "芯片匹配" else "芯片不匹配", 12, if (matchesChip) ACCENT else MUTED)
            )
            cardView.addView(titleRow)
            add(cardView, label(profile.description, 12, MUTED), 4)
            add(profileContainer, cardView, 8)
        }
        updateControls()
    }

    private fun startFlash() {
        val anchor = portAnchor ?: run {
            showNotice("未选择 USB 设备，请返回重新选择。", true)
            return
        }
        val bundle = activeBundle
        resetConsentIfChanged()
        val generation = deviceGeneration
        val eraseNvs = eraseNvsCheck.isChecked
        eraseNvsCheck.isChecked = false
        val profileId = selectedBundleId

        if (bundle == null || profileId.isEmpty()) {
            showNotice("请先导入固件包或选择匹配的固件方案。", true)
            return
        }

        showNotice("")
        flashLogs.clear()
        flashStateBox.visibility = View.VISIBLE
        flashProgress.progress = 0
        flashPercent.text = "0%"
        flashMessage.text = "正在校验固件文件…"
        flashLogView.text = ""
        flashing = true
        setKeepScreenOn(true)

        val progressCb = FlashProgressListener { _, percent, msg, record ->
            main.post {
                if (destroyed) return@post
                flashProgress.progress = maxOf(flashProgress.progress, percent.coerceIn(0, 100))
                flashPercent.text = "${flashProgress.progress}%"
                flashMessage.text = msg
                if (record) {
                    flashLogs.add(msg)
                    flashLogView.text = flashLogs.joinToString("\n")
                }
            }
        }

        runSerialWork("正在刷入固件…") {
            val resolved = anchor.resolve(usbProvider.listDevices())
                ?: throw FlasherError("找不到目标开发板，请返回重新选择设备并检测芯片。")
            if (eraseNvs) requireBoard(resolved, anchor.original)
            val prof = bundle.profile(profileId)
            bundle.verifyAll()
            val images = bundle.loadImagesForFlash(profileId)
            usbProvider.open(resolved, 115200).use { conn ->
                val checkBoard = {
                    requireBoard(resolved, conn.descriptor)
                    requireBoard(resolved, anchor.resolve(usbProvider.listDevices()))
                }
                checkBoard()
                flasher.flash(conn, prof.chip, prof.flashMode, prof.flashFreq, prof.flashSize,
                    images, eraseNvs, checkBoard, { generation == deviceGeneration }, progressCb)
            }
            Unit
        }.always {
            flashing = false
            setKeepScreenOn(false)
        }.then {
            flashed = true
            flashProgress.progress = 100
            flashPercent.text = "100%"
            flashMessage.text = "刷写与 MD5 校验通过，等待重启后 USB 握手。"
            startWifiSetup()
        }
    }

    private fun retryWifiUsbConnect() {
        val currentAnchor = portAnchor
        if (currentAnchor != null && currentAnchor.original?.isEspressifNative == false) {
            val liveDevices = usbProvider.listDevices()
            val nativeOnly = liveDevices.filter { it.isEspressifNative }
            if (nativeOnly.size == 1 && currentAnchor.resolve(liveDevices) == null) {
                portAnchor = PortAnchor(nativeOnly[0].id, liveDevices)
            }
        }
        startWifiSetup()
    }

    private fun startWifiSetup() {
        val anchor = portAnchor ?: run {
            showNotice("未选择 USB 设备。", true)
            return
        }
        val viaUartBridge = anchor.original?.isEspressifNative == false
        showStep(3)
        boardHello = null
        wifiHotspotBox.visibility = View.GONE
        alreadyOnlineBox.visibility = View.GONE
        wifiFieldsBox.visibility = View.GONE
        retryUsbBtn.visibility = View.GONE
        usbStatusTag.text = if (flashed) "刷写与 MD5 校验通过，等待 QCBY_HELLO" else "等待 USB 重连"
        val portName = if (viaUartBridge) "USB 转串口" else "原生 USB"
        usbMessage.text = "正在通过 $portName 连接配网服务。如弹出 USB 权限框，请点击允许。"
        showNotice("")

        runSerialWork("正在等待开发板 USB 配网响应…") {
            provisioner.hello(anchor).also { hello ->
                if (flashed && hello.chip != detectedChip) throw FlasherError("重启后芯片不匹配，请重新选择设备。")
            }
        }.onError { err ->
            usbStatusTag.text = if (flashed) "刷写与 MD5 校验通过，重启后 USB 握手未确认" else "连接失败"
            usbMessage.text = "松开 BOOT，短按 RESET 后点「重新连接 USB」。若使用旧版固件，请改用原生 USB 口并重新选择设备。"
            retryUsbBtn.visibility = View.VISIBLE
            showNotice(err.message.orEmpty(), true)
        }.then { hello ->
            boardHello = hello
            detectedChip = hello.chip
            portAnchor = PortAnchor(hello.device.id, listOf(hello.device))
            reveal = false
            renderSecrets()
            usbStatusTag.text = (if (flashed) "刷写与 MD5 校验通过，重启后 " else "") + "USB 握手 QCBY_HELLO 已确认"
            updateDeviceSummary()

            wifiHotspotBox.visibility = View.VISIBLE
            wifiApSsid.text = hello.apSsid.ifEmpty { "开发板未提供热点名称" }
            wifiCopyApBtn.isEnabled = hello.apPassword.isNotEmpty()
            wifiCopyApBtn.alpha = if (wifiCopyApBtn.isEnabled) 1f else 0.5f

            val online = hello.staConnected && hello.url.isNotEmpty()
            alreadyOnlineBox.visibility = if (online) View.VISIBLE else View.GONE
            if (online) {
                onlineUrlText.text = hello.url + if (hello.staSsid.isNotEmpty()) "（Wi-Fi：${hello.staSsid}）" else ""
                copyOnlineCodeBtn.visibility = if (hello.lanCode.isNotEmpty()) View.VISIBLE else View.GONE
            }

            usbMessage.text = "请选择或手动输入开发板要连接的 2.4 GHz Wi-Fi："
            ssidInput.setText(hello.staSsid)
            wifiPassInput.text.clear()
            showWifiPassCheck.isChecked = false
            wifiPassInput.hint = if (online) "已保存当前密码（仅更换网络时需填写）" else "输入 Wi-Fi 密码（开放网络可留空）"
            wifiFieldsBox.visibility = View.VISIBLE
            startWifiScan()
        }
    }

    private fun startWifiScan() {
        val dev = boardHello?.device ?: return
        scanStatus.text = "正在扫描附近的 2.4 GHz 网络…"
        networksBox.removeAllViews()
        networksBox.visibility = View.GONE
        runSerialWork("正在扫描 Wi-Fi…") {
            provisioner.scanWifi(dev)
        }.onError { err ->
            scanStatus.text = err.message.orEmpty()
        }.then { aps ->
            networksBox.removeAllViews()
            if (aps.isEmpty()) {
                networksBox.visibility = View.GONE
                scanStatus.text = "未找到可见网络，可手动输入 Wi-Fi 名称。"
            } else {
                scanStatus.text = "点击下方网络自动填充名称："
                networksBox.visibility = View.VISIBLE
                for (ap in aps.take(10)) {
                    val item = button("${ap.ssid}  (${if (ap.auth) "加密" else "开放"} · ${ap.rssi} dBm)") {
                        if (ssidInput.text.toString() != ap.ssid) {
                            wifiPassInput.text.clear()
                        }
                        ssidInput.setText(ap.ssid)
                        wifiPassInput.requestFocus()
                    }
                    add(networksBox, item, 6)
                }
            }
        }
    }

    private fun startWriteWifi() {
        val dev = boardHello?.device ?: return
        val ssid = ssidInput.text.toString()
        val password = wifiPassInput.text.toString()
        // Validate eagerly on UI thread for immediate feedback
        try {
            UsbProvisionClient.encodeWifiCommand(ssid, password).fill(0)
        } catch (err: FlasherError) {
            showNotice(err.message.orEmpty(), true)
            return
        }
        showNotice("")
        wifiProgressText.text = "正在通过 USB 发送 Wi-Fi 设置…"
        wifiProgressText.visibility = View.VISIBLE

        runSerialWork("正在写入 Wi-Fi 并等待联网…") {
            provisioner.setWifi(dev, ssid, password) {
                main.post {
                    if (!destroyed) {
                        wifiProgressText.text = "开发板已接受设置，正在连接家庭 Wi-Fi…"
                    }
                }
            }
        }.always {
            wifiProgressText.visibility = View.GONE
        }.then { result ->
            wifiPassInput.text.clear()
            showWifiPassCheck.isChecked = false
            provisionResult = result
            showCompleteStep(result)
        }
    }

    private fun showCompleteStep(result: WifiProvisionResult) {
        completeStatus.text = "开发板已连入「${result.ssid}」，可打开管理后台或直接下一步写钥匙。"
        adminUrlText.text = result.url
        lanUserText.text = result.lanUser
        reveal = false
        renderSecrets()
        copyCodeBtn.isEnabled = result.lanCode.isNotEmpty()
        copyCodeBtn.alpha = if (copyCodeBtn.isEnabled) 1f else 0.5f

        val apSsid = result.apSsid.ifEmpty { boardHello?.apSsid.orEmpty() }
        val apPass = result.apPassword.ifEmpty { boardHello?.apPassword.orEmpty() }
        if (apSsid.isNotEmpty() || apPass.isNotEmpty()) {
            doneHotspotBox.visibility = View.VISIBLE
            doneApSsid.text = apSsid.ifEmpty { "开发板未提供名称" }
            doneCopyApBtn.isEnabled = apPass.isNotEmpty()
            doneCopyApBtn.alpha = if (doneCopyApBtn.isEnabled) 1f else 0.5f
        } else {
            doneHotspotBox.visibility = View.GONE
        }
        showStep(4)
    }

    private fun handoffToKeySync(ip: String, lanCode: String, bleOnly: Boolean) {
        onSwitchToKeySync(ip, lanCode, bleOnly)
    }

    private fun launchFilePicker(requestCode: Int, mimeTypes: Array<String>) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
        }
        try {
            activity.startActivityForResult(intent, requestCode)
        } catch (_: Throwable) {
            showNotice("无法打开系统文件选择器。", true)
        }
    }

    private fun importBundleZipUri(uri: Uri) {
        val fileName = resolveDisplayName(uri) ?: "firmware-bundles.zip"
        showNotice("")
        runSerialWork("正在校验并导入固件包 $fileName…") {
            val stream = activity.contentResolver.openInputStream(uri)
                ?: throw ManifestError("无法读取所选文件。")
            stream.use { input ->
                FirmwareBundleArchive.importZip(input, bundleManager.importedDir, "已导入：$fileName")
            }
        }.then { imported ->
            activeBundle = imported
            renderFirmwareSection()
            Toast.makeText(activity, "固件包校验并导入成功", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearCustomFirmware() {
        bundleManager.clearImportedBundle()
        activeBundle = bundleManager.loadActiveBundle()
        renderFirmwareSection()
        Toast.makeText(activity, "已清除导入的固件包", Toast.LENGTH_SHORT).show()
    }

    private fun resetToStep1() {
        eraseNvsCheck.isChecked = false
        portAnchor = null
        boardHello = null
        provisionResult = null
        detectedChip = ""
        detectedMac = ""
        flashed = false
        wifiPassInput.text.clear()
        showNotice("")
        showStep(1)
        refreshDevices()
    }

    private fun showStep(target: Int) {
        step = target
        step1Card.visibility = if (target == 1) View.VISIBLE else View.GONE
        step2Card.visibility = if (target == 2) View.VISIBLE else View.GONE
        step3Card.visibility = if (target == 3) View.VISIBLE else View.GONE
        step4Card.visibility = if (target == 4) View.VISIBLE else View.GONE
        val title = when (target) {
            1 -> "步骤 1/4 · 连接开发板"
            2 -> "步骤 2/4 · 刷入固件"
            3 -> "步骤 3/4 · 通过 USB 配 Wi-Fi"
            else -> "步骤 4/4 · 配网完成"
        }
        stepIndicator.text = title
        updateDeviceSummary()
        updateControls()
    }

    private fun updateDeviceSummary() {
        if (step == 1) {
            val port = currentSelectedDevice()
            deviceSummary.text = when {
                port == null -> "等待 USB OTG 开发板连接"
                busy -> "${port.driverKind.displayHint} · 正在检测芯片"
                else -> "${port.driverKind.displayHint} · 待检测芯片"
            }
            return
        }
        val parts = ArrayList<String>(3)
        if (detectedChip.isNotEmpty()) parts.add(chipDisplayName(detectedChip))
        if (detectedMac.isNotEmpty()) parts.add(detectedMac)
        if (flashed) parts.add("已刷入")
        deviceSummary.text = if (parts.isEmpty()) "等待 USB OTG 开发板连接" else parts.joinToString(" · ")
    }

    private fun updateControls() {
        if (step == 1) updateDeviceSummary()
        val idle = !busy
        val hasDevice = currentSelectedDevice() != null
        deviceSpinner.isEnabled = idle && devices.isNotEmpty()
        refreshBtn.isEnabled = idle
        detectBtn.isEnabled = idle && hasDevice
        skipConnectBtn.isEnabled = idle && hasDevice
        directKeyBtn.isEnabled = idle

        val canFlash = idle && activeBundle != null && selectedBundleId.isNotEmpty()
        importZipBtn.isEnabled = idle
        clearImportBtn.isEnabled = idle
        eraseNvsCheck.isEnabled = idle
        flashBtn.isEnabled = canFlash
        skipFlashBtn.isEnabled = idle
        backFlashBtn.isEnabled = idle

        retryUsbBtn.isEnabled = idle
        scanBtn.isEnabled = idle
        ssidInput.isEnabled = idle
        wifiPassInput.isEnabled = idle
        showWifiPassCheck.isEnabled = idle
        writeWifiBtn.isEnabled = idle
        onlineToKeyBtn.isEnabled = idle
        openOnlineBtn.isEnabled = idle
        backWifiBtn.isEnabled = idle

        openAdminBtn.isEnabled = idle
        gotoKeyBtn.isEnabled = idle
        backDoneBtn.isEnabled = idle

        listOf(
            refreshBtn, detectBtn, skipConnectBtn, directKeyBtn,
            importZipBtn, clearImportBtn, flashBtn, skipFlashBtn, backFlashBtn,
            retryUsbBtn, scanBtn, writeWifiBtn, onlineToKeyBtn, openOnlineBtn, backWifiBtn,
            openAdminBtn, gotoKeyBtn, backDoneBtn
        ).forEach { it.alpha = if (it.isEnabled) 1f else 0.5f }
    }

    private inner class WorkHandle<T> {
        var onSuccess: ((T) -> Unit)? = null
        var onFailure: ((Throwable) -> Unit)? = null
        var onAlways: (() -> Unit)? = null

        fun then(block: (T) -> Unit): WorkHandle<T> {
            onSuccess = block
            return this
        }

        fun onError(block: (Throwable) -> Unit): WorkHandle<T> {
            onFailure = block
            return this
        }

        fun always(block: () -> Unit): WorkHandle<T> {
            onAlways = block
            return this
        }
    }

    private fun <T> runSerialWork(progressText: String, task: () -> T): WorkHandle<T> {
        val handle = WorkHandle<T>()
        busy = true
        updateControls()
        if (progressText.isNotEmpty()) {
            showNotice(progressText, false)
        }
        executor.execute {
            val outcome = try {
                Result.success(task())
            } catch (error: Throwable) {
                Result.failure(error)
            }
            main.post {
                if (destroyed) return@post
                busy = false
                handle.onAlways?.invoke()
                outcome.fold(
                    onSuccess = { value ->
                        showNotice("")
                        handle.onSuccess?.invoke(value)
                    },
                    onFailure = { error ->
                        val handler = handle.onFailure
                        if (handler != null) {
                            handler(error)
                        } else {
                            showNotice(error.message ?: "操作未完成，请检查 USB 连接后重试。", true)
                        }
                    }
                )
                updateControls()
            }
        }
        return handle
    }

    private fun showNotice(text: String, error: Boolean = false) {
        if (text.isEmpty()) {
            noticeView.visibility = View.GONE
            noticeView.text = ""
            return
        }
        noticeView.visibility = View.VISIBLE
        noticeView.text = text
        noticeView.setTextColor(if (error) ERROR else ACCENT)
        noticeView.background = shape(if (error) 0x26FFA698 else 0x22F6BD77, if (error) ERROR else ACCENT, 12)
    }

    private fun renderSecrets() {
        val hello = boardHello
        val result = provisionResult
        val ap = hello?.apPassword.orEmpty()
        wifiApPassword.text = "热点密码：" + maskedCredential(ap, reveal)
        onlineCredText.text = "管理后台用户名：${hello?.lanUser.orEmpty()} · 局域网访问口令：" +
            maskedCredential(hello?.lanCode.orEmpty(), reveal)
        lanCodeText.text = maskedCredential(result?.lanCode.orEmpty(), reveal)
        doneApPassword.text = "热点密码：" + maskedCredential(result?.apPassword.orEmpty().ifEmpty { ap }, reveal)
    }

    private fun copyText(value: String, label: String) {
        val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(label, value)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        Toast.makeText(activity, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    private fun openBrowser(url: String) {
        try {
            val safe = UsbProvisionClient.validateAdminUrl(url)
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(safe)))
        } catch (error: Throwable) {
            showNotice(error.message ?: "无法打开浏览器。", true)
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun setKeepScreenOn(keepOn: Boolean) {
        if (keepOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun chipDisplayName(chip: String): String = when (chip) {
        "esp32c3" -> "ESP32-C3"
        "esp32s3" -> "ESP32-S3"
        else -> chip.uppercase(Locale.ROOT)
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout = column().apply {
        background = shape(PANEL, EDGE, 20)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(label(title, 18, TEXT, true))
        add(parent, this, 12)
    }

    private fun field(parent: LinearLayout, name: String, placeholder: String, type: Int): EditText {
        val edit = EditText(activity).apply {
            id = View.generateViewId()
            inputType = type
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NEXT
            isSaveEnabled = false
            isSingleLine = true
            if (type == SECRET_INPUT) transformationMethod = PasswordTransformationMethod.getInstance()
            hint = placeholder
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            textSize = 15f
            minHeight = dp(48)
            background = shape(BACKGROUND, EDGE, 13)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        add(parent, label(name, 14, TEXT, true).apply { labelFor = edit.id }, 10)
        add(parent, edit, 6)
        return edit
    }

    private fun button(title: String, primary: Boolean = false, action: () -> Unit) = Button(activity).apply {
        text = title
        textSize = 14f
        isAllCaps = false
        setTextColor(if (primary) BACKGROUND else TEXT)
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = RippleDrawable(
            ColorStateList.valueOf(0x30FFFFFF),
            shape(if (primary) ACCENT else PANEL, if (primary) 0 else EDGE, 13),
            shape(Color.WHITE, 0, 13)
        )
        setOnClickListener { action() }
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun add(parent: LinearLayout, view: View, top: Int) {
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun shape(fill: Int, border: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (border != 0) setStroke(dp(1), border)
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        const val REQ_PICK_BUNDLE_ZIP = 4101

        private const val BACKGROUND = 0xff0d141b.toInt()
        private const val PANEL = 0xff17232d.toInt()
        private const val EDGE = 0xff2b3a46.toInt()
        private const val TEXT = 0xfff2f4ee.toInt()
        private const val MUTED = 0xffa2b2bf.toInt()
        private const val ACCENT = 0xfff6bd77.toInt()
        private const val ERROR = 0xffffa698.toInt()
        private const val SECRET_INPUT = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
}
