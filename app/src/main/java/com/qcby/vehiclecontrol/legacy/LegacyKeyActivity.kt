package com.qcby.vehiclecontrol.legacy

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.qcby.vehiclecontrol.SettingsStore
import com.qcby.vehiclecontrol.flasher.UsbFlasherPanel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

class LegacyKeyActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var qrStartBtn: Button
    private lateinit var qrSaveBtn: Button
    private lateinit var qrCancelBtn: Button
    private lateinit var diagnosticButton: Button
    private lateinit var diagnosticText: TextView
    private lateinit var familyBadge: TextView
    private lateinit var qrStatus: TextView
    private lateinit var qrFrame: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var phoneCandBox: LinearLayout
    private lateinit var modeLegacyBtn: Button
    private lateinit var modeDkBtn: Button
    private lateinit var legacyFieldsBox: LinearLayout
    private lateinit var dkFieldsBox: LinearLayout
    private lateinit var mac: EditText
    private lateinit var phone: EditText
    private lateinit var password: EditText
    private lateinit var phoneHelp: TextView
    private lateinit var passwordHelp: TextView
    private lateinit var showPassword: CheckBox
    private lateinit var bleOnly: Switch
    private lateinit var dkMac: EditText
    private lateinit var dkAddrType: Spinner
    private lateinit var dkSlot: EditText
    private lateinit var dkKeyInput: EditText
    private lateinit var dkKeyHelp: TextView
    private lateinit var showDkKey: CheckBox
    private lateinit var keyCacheHint: TextView
    private lateinit var clearKey: Button
    private lateinit var lanMode: Switch
    private lateinit var lanFields: LinearLayout
    private lateinit var ip: EditText
    private lateinit var lanCode: EditText
    private lateinit var boardMessage: TextView
    private lateinit var detect: Button
    private lateinit var write: Button
    private lateinit var testDkAuthBtn: Button
    private lateinit var tabFlasherBtn: Button
    private lateinit var tabKeySyncBtn: Button
    private lateinit var flasherContainer: LinearLayout
    private lateinit var keySyncContainer: LinearLayout
    private lateinit var flasherPanel: UsbFlasherPanel
    private var showingFlasher = true
    private var editingDkMode = false
    private var dkProtocol = 1
    private var dkExpireTime: Long? = null
    private var boardStatus: Esp32LegacyClient.Status? = null
    private var busy = false
    private var keyCacheBusy = true
    private var hasSavedLegacyKey = false
    private var hasSavedDkKey = false
    private var pendingScan: WatchQrMaterial? = null
    private var qrRunning = false
    private var currentQrBitmap: Bitmap? = null

    private val qrListener = object : WatchQrManager.Listener {
        override fun onStatus(message: String, error: Boolean) {
            main.post {
                if (isDestroyed || isFinishing) return@post
                qrRunning = WatchQrManager.isRunning()
                qrStatus.text = message
                qrStatus.setTextColor(if (error) ERROR else MUTED)
                if (qrRunning) {
                    qrStartBtn.text = "刷新二维码"
                    qrCancelBtn.visibility = View.VISIBLE
                }
                updateControls()
            }
        }

        override fun onQrReady(qrPayload: String, round: Int) {
            val bmp = try {
                QrCodeEncoder.renderBitmap(qrPayload, 760, 4)
            } catch (_: Throwable) {
                null
            }
            main.post {
                if (isDestroyed || isFinishing) return@post
                qrRunning = WatchQrManager.isRunning()
                if (!qrRunning) return@post
                if (bmp != null) {
                    currentQrBitmap = bmp
                    qrImage.setImageBitmap(bmp)
                    qrFrame.visibility = View.VISIBLE
                    qrSaveBtn.visibility = View.VISIBLE
                    qrStartBtn.text = "刷新二维码"
                    qrCancelBtn.visibility = View.VISIBLE
                } else {
                    qrStatus.text = "二维码生成失败，请重试。"
                    qrStatus.setTextColor(ERROR)
                }
                updateControls()
            }
        }

        override fun onSuccess(material: WatchQrMaterial) {
            main.post {
                if (isDestroyed || isFinishing) return@post
                qrRunning = false
                qrFrame.visibility = View.GONE
                qrSaveBtn.visibility = View.GONE
                currentQrBitmap = null
                applyScannedMaterial(material)
                updateControls()
            }
        }

        override fun onStopped() {
            main.post {
                if (isDestroyed || isFinishing) return@post
                qrRunning = false
                updateControls()
            }
        }
    }

    private class BoardSelection(val target: Esp32LegacyClient.Target, val code: String?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val root = column().apply {
            setBackgroundColor(BACKGROUND)
            isFocusableInTouchMode = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val keyboard = insets.getInsets(WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
                WindowInsets.CONSUMED
            }
        }
        val header = column().apply {
            setPadding(dp(16), dp(16), dp(16), dp(8))
            addView(label("车控配网助手", 24, TEXT, true))
            add(this, label("ESP32 USB 刷机配网 · 比亚迪蓝牙钥匙同步", 14, MUTED), 4)
            val tabRow = LinearLayout(this@LegacyKeyActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            tabFlasherBtn = button("USB 刷机与配网", true) { switchTab(true) }
            tabKeySyncBtn = button("扫码写钥匙", false) { switchTab(false) }
            tabRow.addView(tabFlasherBtn, LinearLayout.LayoutParams(0, -2, 1f))
            tabRow.addView(tabKeySyncBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
            add(this, tabRow, 10)
        }
        root.addView(header)
        val content = column().apply { setPadding(dp(16), dp(8), dp(16), dp(28)) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        flasherContainer = column()
        flasherPanel = UsbFlasherPanel(this) { provisionedIp, provisionedCode, provisionedBleOnly ->
            applyProvisionedBoard(provisionedIp, provisionedCode, provisionedBleOnly)
        }
        flasherContainer.addView(flasherPanel.rootView)
        content.addView(flasherContainer)

        keySyncContainer = column()
        buildQrCard(keySyncContainer)
        buildKeyCard(keySyncContainer)
        buildBoardCard(keySyncContainer)
        content.addView(keySyncContainer)
        switchTab(true)
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::handleBack
            )
        }
        root.requestFocus()
        watchEdits(mac, phone, password, dkMac, dkSlot, dkKeyInput) { updateControls() }
        watchEdits(lanCode) { resetBoardStatus() }
        watchEdits(ip) {
            if (lanCode.length() == 0) resetBoardStatus() else lanCode.text.clear()
        }
        updateControls()
        loadLegacyKey()
        runWork("正在读取局域网设置…", "无法读取已保存的 LAN 口令，请重新输入。",
            { SettingsStore.readLegacyLan(applicationContext) }) { saved ->
            ip.setText(saved.ip())
            lanCode.setText(saved.code())
            resetBoardStatus()
        }
    }

    private fun buildQrCard(content: LinearLayout) {
        val panel = card(content, "官方比亚迪 App 扫码获取钥匙")
        add(panel, label("点击生成授权二维码，用手机上的「比亚迪官方 App」扫码并确认；单机可先保存二维码到相册再从相册识别。", 13, MUTED), 6)
        qrStatus = label("尚未开始扫码。", 14, MUTED)
        add(panel, qrStatus, 10)
        familyBadge = label("", 14, ACCENT, true).apply {
            visibility = View.GONE
            setOnClickListener {
                diagnosticText.visibility = if (diagnosticText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        add(panel, familyBadge, 6)
        diagnosticText = label("", 12, MUTED).apply { visibility = View.GONE }
        add(panel, diagnosticText, 4)
        diagnosticButton = button("复制脱敏协议诊断信息") {
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("脱敏协议诊断", diagnosticText.text))
            Toast.makeText(this, "已复制脱敏诊断信息", Toast.LENGTH_SHORT).show()
        }.apply { visibility = View.GONE }
        add(panel, diagnosticButton, 4)

        qrFrame = column().apply {
            visibility = View.GONE
            gravity = Gravity.CENTER_HORIZONTAL
            background = shape(Color.WHITE, 0, 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        qrImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            contentDescription = "比亚迪手表授权二维码"
        }
        qrFrame.addView(qrImage, LinearLayout.LayoutParams(dp(228), dp(228)))
        add(panel, qrFrame, 12)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        qrStartBtn = button("生成授权二维码", true) { startWatchQr() }
        qrCancelBtn = button("取消") { cancelWatchQr() }.apply { visibility = View.GONE }
        row.addView(qrStartBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(qrCancelBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) })
        add(panel, row, 12)

        qrSaveBtn = button("保存二维码到相册") { saveQrToGallery() }.apply { visibility = View.GONE }
        add(panel, qrSaveBtn, 8)
    }

    override fun onStart() {
        super.onStart()
        flasherPanel.onStart()
        qrRunning = WatchQrManager.isRunning()
        WatchQrManager.attach(applicationContext, qrListener)
        updateControls()
    }

    override fun onResume() {
        super.onResume()
        setTaskExcludedFromRecents(false)
    }

    override fun onStop() {
        flasherPanel.onStop()
        WatchQrManager.detach(qrListener)
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (flasherPanel.handleActivityResult(requestCode, resultCode, data)) return
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun switchTab(showFlasher: Boolean) {
        if (!showFlasher && flasherPanel.isFlashing()) {
            Toast.makeText(this, "正在刷入固件，请等待刷写完成后再切换页面。", Toast.LENGTH_SHORT).show()
            return
        }
        showingFlasher = showFlasher
        flasherContainer.visibility = if (showFlasher) View.VISIBLE else View.GONE
        keySyncContainer.visibility = if (showFlasher) View.GONE else View.VISIBLE
        styleTabButton(tabFlasherBtn, showFlasher)
        styleTabButton(tabKeySyncBtn, !showFlasher)
    }

    private fun styleTabButton(btn: Button, selected: Boolean) {
        btn.setTextColor(if (selected) BACKGROUND else TEXT)
        btn.background = RippleDrawable(
            ColorStateList.valueOf(0x30FFFFFF),
            shape(if (selected) ACCENT else PANEL, if (selected) 0 else EDGE, 13),
            shape(Color.WHITE, 0, 13)
        )
    }

    private fun applyProvisionedBoard(provisionedIp: String?, provisionedCode: String?, provisionedBleOnly: Boolean?) {
        switchTab(false)
        if (!provisionedIp.isNullOrEmpty()) {
            lanMode.isChecked = true
            ip.setText(provisionedIp)
            lanCode.setText(provisionedCode.orEmpty())
            if (provisionedBleOnly != null) {
                bleOnly.isChecked = provisionedBleOnly
            }
            showMessage("已自动带入 USB 配网结果（$provisionedIp），请扫码或核对钥匙后一键写入。")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        if (flasherPanel.isFlashing()) {
            Toast.makeText(this, "正在刷入固件，请勿退出应用。", Toast.LENGTH_SHORT).show()
        } else if (WatchQrManager.isRunning()) {
            cancelWatchQr()
        } else {
            moveTaskToBack(true)
        }
    }

    private fun setTaskExcludedFromRecents(hidden: Boolean) {
        val manager = getSystemService(ActivityManager::class.java) ?: return
        try {
            for (task in manager.appTasks) {
                if (task.taskInfo.id == taskId) {
                    task.setExcludeFromRecents(hidden)
                    break
                }
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun startWatchQr() {
        qrRunning = true
        qrStartBtn.text = "刷新二维码"
        qrCancelBtn.visibility = View.VISIBLE
        qrStatus.setTextColor(MUTED)
        familyBadge.visibility = View.GONE
        diagnosticButton.visibility = View.GONE
        diagnosticText.visibility = View.GONE
        diagnosticText.text = ""
        qrStatus.text = "正在准备授权二维码…"
        updateControls()
        WatchQrManager.attach(applicationContext, qrListener)
        WatchQrManager.startFresh(applicationContext)
    }

    private fun cancelWatchQr() {
        WatchQrManager.cancel(applicationContext)
        qrRunning = false
        qrFrame.visibility = View.GONE
        qrSaveBtn.visibility = View.GONE
        qrCancelBtn.visibility = View.GONE
        currentQrBitmap = null
        qrStartBtn.text = "生成授权二维码"
        qrStatus.text = "已取消扫码。"
        qrStatus.setTextColor(MUTED)
        updateControls()
    }

    private fun applyScannedMaterial(material: WatchQrMaterial) {
        if (keyCacheBusy) {
            pendingScan = material
            return
        }
        qrCancelBtn.visibility = View.GONE
        qrStartBtn.text = "重新扫码获取"
        val title = when (material.keyFamily) {
            "legacy" -> "老钥匙 (Legacy)"
            "dk" -> "新钥匙 (DK)"
            "dk_unissued" -> "新钥匙未下发"
            else -> "未知钥匙类型"
        }
        familyBadge.text = "$title · 点击展开或收起诊断"
        diagnosticText.text = material.diagnosticsJson
        diagnosticText.visibility = View.GONE
        diagnosticButton.visibility = if (material.diagnosticsJson.isEmpty()) View.GONE else View.VISIBLE
        familyBadge.visibility = diagnosticButton.visibility
        if (material.keyFamily == "dk") {
            setKeyMode(true)
            if (material.carMac.isNotEmpty()) dkMac.setText(material.carMac)
            if (material.keySlot != null) dkSlot.setText(material.keySlot.toString()) else dkSlot.text.clear()
            if (material.dkHex.isNotEmpty()) dkKeyInput.setText(material.dkHex)
            dkProtocol = material.protocol ?: 1
            dkExpireTime = material.expireTime
            if (material.carMac.isNotEmpty() || material.dkHex.isNotEmpty()) {
                saveDkKey(
                    SettingsStore.DkKeyCache(
                        dkMac.text.toString(),
                        dkAddrType.selectedItemPosition,
                        material.keySlot ?: -1,
                        dkKeyInput.text.toString().trim().lowercase(Locale.ROOT),
                        dkProtocol,
                        dkExpireTime ?: 0L
                    )
                )
            }
            qrStatus.text = buildString {
                append("扫码成功！已自动识别为新钥匙 DK（${material.dkHexLen / 2} 字节 / ${material.dkHexLen} hex）")
                append("\n车机 MAC：${material.carMac.ifEmpty { "未返回" }}")
                append("\n密钥槽位：${material.keySlot ?: "⚠ 云端未返回，请在下方补填 0–255"}")
                material.expireTime?.let {
                    append("\n有效期至：${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))}")
                }
                append("\n可直接向下核对并一键写入 ESP32（无需 bydseed.bin）。")
            }
            qrStatus.setTextColor(if (material.keySlot != null) ACCENT else ERROR)
            updateControls()
            return
        }
        if (material.keyFamily != "legacy") {
            qrStatus.text = when (material.keyFamily) {
                "dk_unissued" -> "检测到新钥匙车型，但云端暂未下发蓝牙钥匙，请先在比亚迪官方 App 的蓝牙钥匙/授权详情中开启授权后重试"
                else -> "云端未返回可识别的蓝牙钥匙资料，请确认授权后重试。"
            }
            qrStatus.setTextColor(ERROR)
            return
        }
        setKeyMode(false)
        if (material.carMac.isNotEmpty()) mac.setText(material.carMac)
        if (material.password28Hex.isNotEmpty()) password.setText(material.password28Hex)
        if (material.ownerPhone.isNotEmpty()) phone.setText(material.ownerPhone)
        if (material.carMac.isNotEmpty() || material.password28Hex.isNotEmpty()) {
            saveLegacyKey(SettingsStore.LegacyKeyCache(
                mac.text.toString(), phone.text.toString(), password.text.toString(), bleOnly.isChecked
            ))
        }
        renderPhoneCandidates(material.phoneCandidates)

        val summary = when {
            material.ownerPhone.isEmpty() && LegacyKeyConfig.validPhone(phone.text.toString()) ->
                "扫码成功，已保留表单中的车主手机号。请核对后写入 ESP32。"
            material.ownerPhone.isEmpty() ->
                "扫码成功，已回填 MAC 与蓝牙密码；云端未返回车主手机号，请在下方补填 11 位车主手机号后推送。"
            else ->
                "扫码成功，已自动回填车机 MAC、车主手机号与 28 位蓝牙密码！可直接向下核对并一键写入 ESP32。"
        }
        qrStatus.text = summary
        qrStatus.setTextColor(if (material.password28Hex.isEmpty()) ERROR else ACCENT)
    }

    private fun setKeyMode(dk: Boolean) {
        editingDkMode = dk
        styleTabButton(modeLegacyBtn, !dk)
        styleTabButton(modeDkBtn, dk)
        legacyFieldsBox.visibility = if (dk) View.GONE else View.VISIBLE
        dkFieldsBox.visibility = if (dk) View.VISIBLE else View.GONE
        write.text = if (dk) "一键写入新钥匙到开发板" else "一键写入并验证"
        testDkAuthBtn.visibility = if (dk) View.VISIBLE else View.GONE
        updateControls()
    }

    private fun loadLegacyKey() {
        val context = applicationContext
        keyCacheExecutor.execute {
            val savedLegacy = SettingsStore.readLegacyKey(context)
            val savedDk = SettingsStore.readDkKey(context)
            main.post {
                if (isDestroyed || isFinishing) return@post
                hasSavedLegacyKey = savedLegacy.isPresent()
                hasSavedDkKey = savedDk.isPresent()
                if (hasSavedLegacyKey) {
                    if (pendingScan == null) {
                        mac.setText(savedLegacy.mac())
                        password.setText(savedLegacy.password())
                    }
                    phone.setText(savedLegacy.phone())
                    bleOnly.isChecked = savedLegacy.bleOnly()
                }
                if (hasSavedDkKey && pendingScan == null) {
                    dkMac.setText(savedDk.mac())
                    dkAddrType.setSelection(if (savedDk.addrType() == 1) 1 else 0)
                    if (savedDk.keySlot() in 0..255) dkSlot.setText(savedDk.keySlot().toString())
                    dkKeyInput.setText(savedDk.dkHex())
                    dkProtocol = savedDk.protocol().takeIf { it in 0..255 } ?: 1
                    dkExpireTime = savedDk.expireTime().takeIf { it > 0L }
                }
                if (hasSavedDkKey && !hasSavedLegacyKey && pendingScan == null) {
                    setKeyMode(true)
                    showKeyCacheHint("已自动加载本机加密保存的新钥匙（DK），可重新扫码覆盖或点击清除。")
                } else if (hasSavedLegacyKey) {
                    showKeyCacheHint("已自动加载本机加密保存的老钥匙，可重新扫码覆盖或点击清除。")
                }
                finishKeyCacheWork()
            }
        }
    }

    private fun saveLegacyKey(key: SettingsStore.LegacyKeyCache) {
        val context = applicationContext
        keyCacheExecutor.execute {
            val saved = SettingsStore.saveLegacyKey(context, key.mac(), key.phone(), key.password(), key.bleOnly())
            main.post {
                if (isDestroyed || isFinishing) return@post
                if (saved) hasSavedLegacyKey = true
                showKeyCacheHint(if (saved) "老钥匙已加密保存到本机。" else "本次老钥匙未能加密保存到本机。")
                updateControls()
            }
        }
    }

    private fun saveDkKey(key: SettingsStore.DkKeyCache) {
        val context = applicationContext
        keyCacheExecutor.execute {
            val saved = SettingsStore.saveDkKey(
                context, key.mac(), key.addrType(), key.keySlot(), key.dkHex(), key.protocol(), key.expireTime()
            )
            main.post {
                if (isDestroyed || isFinishing) return@post
                if (saved) hasSavedDkKey = true
                showKeyCacheHint(if (saved) "新钥匙（DK）已加密保存到本机。" else "本次新钥匙未能加密保存到本机。")
                updateControls()
            }
        }
    }

    private fun confirmClearLegacyKey() {
        AlertDialog.Builder(this)
            .setTitle("清除本地保存的钥匙")
            .setMessage("仅清除手机本机保存的老钥匙与新钥匙（DK）缓存，不影响已写入 ESP32 开发板的钥匙。确定清除？")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                keyCacheBusy = true
                updateControls()
                val context = applicationContext
                keyCacheExecutor.execute {
                    val cleared = try {
                        SettingsStore.clearLegacyKey(context)
                        true
                    } catch (_: RuntimeException) {
                        false
                    }
                    main.post {
                        if (isDestroyed || isFinishing) return@post
                        if (cleared) {
                            hasSavedLegacyKey = false
                            hasSavedDkKey = false
                            dkExpireTime = null
                            dkProtocol = 1
                            listOf(mac, phone, password, dkMac, dkSlot, dkKeyInput).forEach { it.text.clear() }
                            dkAddrType.setSelection(0)
                            showPassword.isChecked = false
                            showDkKey.isChecked = false
                            bleOnly.isChecked = false
                            renderPhoneCandidates(emptyList())
                            showKeyCacheHint("已清除本机保存的钥匙缓存。")
                            Toast.makeText(this, "已清除本机保存的钥匙缓存", Toast.LENGTH_SHORT).show()
                        } else {
                            showKeyCacheHint("无法清除本机保存的钥匙，请重试。")
                        }
                        finishKeyCacheWork()
                    }
                }
            }
            .show()
    }

    private fun finishKeyCacheWork() {
        keyCacheBusy = false
        val scan = pendingScan
        pendingScan = null
        scan?.let(::applyScannedMaterial)
        updateControls()
    }

    private fun showKeyCacheHint(message: String) {
        keyCacheHint.text = message
        keyCacheHint.visibility = View.VISIBLE
    }

    private fun renderPhoneCandidates(candidates: List<String>) {
        phoneCandBox.removeAllViews()
        if (candidates.isEmpty()) {
            phoneCandBox.visibility = View.GONE
            return
        }
        phoneCandBox.visibility = View.VISIBLE
        phoneCandBox.addView(label("扫码候选手机号（点击选用）：", 13, MUTED))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        candidates.take(3).forEachIndexed { idx, num ->
            val masked = if (num.length == 11) num.take(3) + "****" + num.takeLast(4) else num
            val chip = button(masked) { phone.setText(num) }
            row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply {
                if (idx > 0) leftMargin = dp(8)
            })
        }
        add(phoneCandBox, row, 6)
    }

    private fun saveQrToGallery() {
        val bmp = currentQrBitmap ?: return
        val name = "qcby_watch_qr_${System.currentTimeMillis()}.png"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/QCBY")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("无法创建相册图片")
                contentResolver.openOutputStream(uri)?.use { out ->
                    if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG 编码失败")
                } ?: throw IOException("无法写入相册")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                Toast.makeText(this, "二维码已保存到相册 Pictures/QCBY", Toast.LENGTH_SHORT).show()
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: cacheDir
                val file = File(dir, name)
                FileOutputStream(file).use { out ->
                    if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG 编码失败")
                }
                Toast.makeText(this, "二维码已保存：${file.name}", Toast.LENGTH_SHORT).show()
            }
        } catch (t: Throwable) {
            Toast.makeText(this, "保存失败：${t.message ?: "存储不可用"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildKeyCard(content: LinearLayout) {
        val panel = card(content, "核对蓝牙钥匙资料")
        add(panel, label("可由上方扫码自动识别老钥匙或新钥匙（DK）并回填，也可手动切换补填。", 14, MUTED), 8)
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modeLegacyBtn = button("老钥匙 (Legacy)", true) { setKeyMode(false) }
        modeDkBtn = button("新钥匙 (DK)", false) { setKeyMode(true) }
        modeRow.addView(modeLegacyBtn, LinearLayout.LayoutParams(0, -2, 1f))
        modeRow.addView(modeDkBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
        add(panel, modeRow, 10)
        keyCacheHint = label("", 13, MUTED).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(panel, keyCacheHint, 6)

        legacyFieldsBox = column()
        add(panel, legacyFieldsBox, 0)
        mac = field(legacyFieldsBox, "车机 MAC", "12 位十六进制，可带冒号", InputType.TYPE_CLASS_TEXT)
        mac.setOnFocusChangeListener { _, focused ->
            if (!focused) LegacyKeyConfig.normalizeMac(mac.text.toString())?.let { mac.setText(it) }
        }
        phone = field(legacyFieldsBox, "车主手机号", "11 位数字", InputType.TYPE_CLASS_NUMBER)
        phoneCandBox = column().apply { visibility = View.GONE }
        add(legacyFieldsBox, phoneCandBox, 6)
        phoneHelp = label("请补填车主 11 位手机号", 13, ERROR)
        add(legacyFieldsBox, phoneHelp, 6)
        password = field(legacyFieldsBox, "蓝牙密码", "28 位十六进制", SECRET_INPUT)
        passwordHelp = label("", 13, MUTED)
        add(legacyFieldsBox, passwordHelp, 6)
        showPassword = CheckBox(this).apply {
            text = "显示蓝牙密码"
            setTextColor(TEXT)
            buttonTintList = ColorStateList.valueOf(ACCENT)
            setOnCheckedChangeListener { _, show ->
                password.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
                password.setSelection(password.text.length)
            }
        }
        add(legacyFieldsBox, showPassword, 4)
        bleOnly = Switch(this).apply {
            text = "蓝牙优先 + 4G 兜底"
            setTextColor(TEXT)
            setOnCheckedChangeListener { _, only -> text = if (only) "仅蓝牙" else "蓝牙优先 + 4G 兜底" }
        }
        add(legacyFieldsBox, bleOnly, 8)

        dkFieldsBox = column().apply { visibility = View.GONE }
        add(panel, dkFieldsBox, 0)
        dkMac = field(dkFieldsBox, "车机 MAC（DK）", "12 位十六进制，可带冒号", InputType.TYPE_CLASS_TEXT)
        dkMac.setOnFocusChangeListener { _, focused ->
            if (!focused) LegacyKeyConfig.normalizeMac(dkMac.text.toString())?.let { dkMac.setText(it) }
        }
        add(dkFieldsBox, label("车机地址类型", 13, MUTED), 12)
        dkAddrType = Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(
                this@LegacyKeyActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("公开（Public · 推荐默认）", "随机（Random · 仅连不上时切）")
            ) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    return super.getView(position, convertView, parent).also { view ->
                        (view as? TextView)?.setTextColor(TEXT)
                    }
                }
            }
            background = shape(BACKGROUND, EDGE, 13)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        add(dkFieldsBox, dkAddrType, 6)
        add(dkFieldsBox, label("绝大多数比亚迪车机为「公开」，保持默认即可；仅在确认 MAC 无误却一直连接超时或无法控车时再切「随机」。", 12, MUTED), 4)
        dkSlot = field(dkFieldsBox, "密钥槽位（Key Slot）", "0–255", InputType.TYPE_CLASS_NUMBER)
        dkKeyInput = field(dkFieldsBox, "DK 密钥（十六进制）", "2–64 位偶数长度十六进制", SECRET_INPUT)
        dkKeyHelp = label("", 13, MUTED)
        add(dkFieldsBox, dkKeyHelp, 6)
        showDkKey = CheckBox(this).apply {
            text = "显示 DK 密钥"
            setTextColor(TEXT)
            buttonTintList = ColorStateList.valueOf(ACCENT)
            setOnCheckedChangeListener { _, show ->
                dkKeyInput.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
                dkKeyInput.setSelection(dkKeyInput.text.length)
            }
        }
        add(dkFieldsBox, showDkKey, 4)

        clearKey = button("清除本地保存的钥匙", action = ::confirmClearLegacyKey)
        add(panel, clearKey, 8)
    }

    private fun buildBoardCard(content: LinearLayout) {
        val panel = card(content, "一键推送到 ESP32 开发板")
        lanMode = Switch(this).apply {
            text = "开发板热点（192.168.4.1）"
            setTextColor(TEXT)
            setOnCheckedChangeListener { _, localNetwork ->
                text = if (localNetwork) "局域网 IP" else "开发板热点（192.168.4.1）"
                lanFields.visibility = if (localNetwork) View.VISIBLE else View.GONE
                resetBoardStatus()
            }
        }
        add(panel, lanMode, 9)
        lanFields = column().apply { visibility = View.GONE }
        add(panel, lanFields, 0)
        ip = field(lanFields, "开发板 IPv4", "192.168.1.135", InputType.TYPE_CLASS_PHONE)
        ip.setText("192.168.1.135")
        lanCode = field(lanFields, "LAN 口令", "开发板管理页显示的口令", SECRET_INPUT)
        add(lanFields, label("连接成功后加密保存 LAN 口令。", 13, MUTED), 6)
        detect = button("检测板子状态") {
            val selection = selection() ?: return@button
            withBoard(selection, "正在检查开发板状态…", Esp32LegacyClient::status) { status, saved ->
                showBoardStatus(status, storageNotice = saved)
            }
        }
        add(panel, detect, 12)
        boardMessage = label("尚未检测开发板。", 14, MUTED).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(panel, boardMessage, 10)
        write = button("一键写入并验证", true) { writeKey() }
        add(panel, write, 12)
        testDkAuthBtn = button("仅测新钥匙鉴权（不控车）") { testDkAuth() }.apply {
            visibility = View.GONE
        }
        add(panel, testDkAuthBtn, 8)
    }

    private fun selection(): BoardSelection? = try {
        if (lanMode.isChecked) {
            val code = lanCode.text.toString()
            BoardSelection(Esp32LegacyClient.Target.lan(ip.text.toString().trim(), code), code)
        } else {
            BoardSelection(Esp32LegacyClient.Target.hotspot(), null)
        }
    } catch (error: IllegalArgumentException) {
        showMessage(error.message.orEmpty(), true)
        null
    }

    private fun writeKey() {
        val selected = selection() ?: return
        if (editingDkMode) {
            val slotInt = dkSlot.text.toString().trim().toIntOrNull()
            if (slotInt == null || slotInt !in 0..255) {
                showMessage("请输入 0–255 之间的密钥槽位（Key Slot）。", true)
                return
            }
            val addrType = if (dkAddrType.selectedItemPosition == 1) 1 else 0
            val dkCfg = try {
                Esp32LegacyClient.DkConfig.fromInput(
                    dkMac.text.toString(), addrType, slotInt, dkKeyInput.text.toString(), dkProtocol, dkExpireTime
                )
            } catch (e: IllegalArgumentException) {
                showMessage(e.message.orEmpty(), true)
                return
            }
            dkMac.setText(dkCfg.carMac)
            val cache = SettingsStore.DkKeyCache(
                dkCfg.carMac, dkCfg.carAddrType, dkCfg.keySlot, dkCfg.dkHex, dkCfg.protocol, dkCfg.expireTime ?: 0L
            )
            withBoard(selected, "正在写入新钥匙（DK）到开发板…", { client ->
                val result = client.writeDkConfig(dkCfg)
                saveDkKey(cache)
                result
            }) { dkStatus, saved ->
                showMessage(
                    listOf(
                        "新钥匙（DK）写入成功并已激活（槽位 ${dkStatus.keySlot}，${dkStatus.dkLen} 字节，无需 bydseed.bin）。",
                        "请将开发板带到车旁点击「仅测新钥匙鉴权（不控车）」验证握手。",
                        saved
                    ).filter { it.isNotEmpty() }.joinToString("\n")
                )
            }
            return
        }
        val mode = if (bleOnly.isChecked) LegacyMode.BLE_ONLY else LegacyMode.BLE_FIRST
        val keyPhone = phone.text.toString()
        val keyPassword = password.text.toString()
        val key = LegacyKeyConfig.fromInput(mac.text.toString(), keyPhone, keyPassword, mode)
        val cache = SettingsStore.LegacyKeyCache(key.mac, keyPhone, keyPassword.uppercase(Locale.ROOT),
            key.mode == LegacyMode.BLE_ONLY)
        mac.setText(key.mac)
        withBoard(selected, "正在检查开发板状态…", { client ->
            val status = client.status()
            if (!status.hasSeed) {
                throw Esp32LegacyClient.BoardError("开发板为旧版固件且缺少种子表，请先升级无种子表固件。")
            }
            postBoardProgress(status, "正在写入并验证三要素…")
            val verified = client.writeConfig(key)
            saveLegacyKey(cache)
            verified
        }) { status, saved ->
            val seedSummary = if (status.seedBuiltin) "固件内置实时算法，无需 bydseed.bin。" else "开发板已有种子表，已跳过上传。"
            showBoardStatus(status, "写入成功，老钥匙已就绪（ready=true）。$seedSummary", saved)
        }
    }

    private fun testDkAuth() {
        val selected = selection() ?: return
        withBoard(selected, "正在执行新钥匙安全鉴权测试（不控车，最长约 25 秒）…", Esp32LegacyClient::testDkAuth) { res, saved ->
            val summary = buildString {
                append(if (res.ok) "新钥匙鉴权通过！" else "新钥匙鉴权未通过：")
                if (res.stage.isNotEmpty()) append(" 阶段=${res.stage}")
                res.status?.let { append(" status=${String.format(Locale.ROOT, "%02X", it)}") }
                if (res.elapsedMs > 0L) append(" (${res.elapsedMs}ms)")
                if (res.message.isNotEmpty()) append("\n${res.message}")
                if (saved.isNotEmpty()) append("\n$saved")
            }
            showMessage(summary, !res.ok)
        }
    }

    private fun postBoardProgress(status: Esp32LegacyClient.Status, message: String) {
        main.post {
            if (isDestroyed || isFinishing) return@post
            boardStatus = status
            showMessage(message)
            updateControls()
        }
    }

    private fun <T> withBoard(
        selected: BoardSelection,
        progress: String,
        task: (Esp32LegacyClient) -> T,
        complete: (T, String) -> Unit
    ) = runWork(progress, "与开发板通信失败，请检查网络连接。", {
        val result = task(Esp32LegacyClient(selected.target))
        var notice = ""
        if (selected.code != null && !Thread.currentThread().isInterrupted) {
            try {
                SettingsStore.saveLegacyLan(applicationContext, selected.target.ip, selected.code)
            } catch (_: IOException) {
                notice = "本次操作已完成，LAN 口令未能保存。"
            }
        }
        result to notice
    }) { (result, notice) -> complete(result, notice) }

    private fun <T> runWork(progress: String, ioMessage: String, task: () -> T, complete: (T) -> Unit) {
        busy = true
        showMessage(progress)
        updateControls()
        executor.execute {
            val result = try {
                Result.success(task())
            } catch (error: Esp32LegacyClient.BoardError) {
                Result.failure(error)
            } catch (_: IOException) {
                Result.failure(Esp32LegacyClient.BoardError(ioMessage))
            } catch (_: SecurityException) {
                Result.failure(Esp32LegacyClient.BoardError("系统拒绝访问安全存储。"))
            }
            if (!Thread.currentThread().isInterrupted) main.post {
                if (isDestroyed || isFinishing) return@post
                busy = false
                result.fold(complete) { showMessage(it.message.orEmpty(), true) }
                updateControls()
            }
        }
    }

    private fun resetBoardStatus() {
        boardStatus = null
        showMessage("尚未检测开发板。")
        updateControls()
    }

    private fun showBoardStatus(status: Esp32LegacyClient.Status, headline: String = "", storageNotice: String = "") {
        boardStatus = status
        val partition = status.partition.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,24}")) } ?: "未知"
        val seed = when {
            status.seedBuiltin -> "老钥匙算法已内置（无需 bydseed.bin）"
            status.hasSeed -> "种子表已就绪（${status.seedSize} B）"
            else -> "旧版固件缺少种子表（建议升级固件）"
        }
        val key = when {
            status.keyFamily == "dk" && status.dkReady -> "当前激活：新钥匙（DK）已就绪"
            status.ready -> "当前激活：老钥匙已就绪"
            status.dkReady -> "新钥匙（DK）已就绪"
            else -> "钥匙未就绪"
        }
        showMessage(listOf(headline.ifEmpty { key }, "已连接 · 分区 $partition", seed, storageNotice)
            .filter { it.isNotEmpty() }.joinToString("\n"))
    }

    private fun showMessage(text: String, error: Boolean = false) {
        boardMessage.text = text
        boardMessage.setTextColor(if (error) ERROR else MUTED)
    }

    private fun updateControls() {
        val phoneValid = LegacyKeyConfig.validPhone(phone.text.toString())
        val passwordValid = LegacyKeyConfig.validPassword(password.text.toString())
        phoneHelp.visibility = if (phoneValid) View.GONE else View.VISIBLE
        passwordHelp.text = if (passwordValid) "已输入 28 位" else "请输入 28 位十六进制字符。"

        val dkMacValid = LegacyKeyConfig.normalizeMac(dkMac.text.toString()) != null
        val dkSlotInt = dkSlot.text.toString().trim().toIntOrNull()
        val dkSlotValid = dkSlotInt != null && dkSlotInt in 0..255
        val dkRaw = dkKeyInput.text.toString().trim()
        val dkHexValid = dkRaw.length in 2..64 && dkRaw.length % 2 == 0 && dkRaw.matches(Regex("[0-9a-fA-F]+"))
        dkKeyHelp.text = when {
            dkHexValid -> "已输入 ${dkRaw.length / 2} 字节（${dkRaw.length} hex）"
            else -> "请输入 2–64 位偶数长度十六进制 DK 密钥。"
        }
        dkKeyHelp.setTextColor(if (dkHexValid) MUTED else ERROR)

        val idle = !busy
        val keyIdle = idle && !keyCacheBusy
        val hasMac = LegacyKeyConfig.normalizeMac(mac.text.toString()) != null
        listOf(lanMode, ip, lanCode, detect).forEach { it.isEnabled = idle }
        listOf(mac, phone, password, bleOnly, showPassword, dkMac, dkAddrType, dkSlot, dkKeyInput, showDkKey, modeLegacyBtn, modeDkBtn)
            .forEach { it.isEnabled = keyIdle }
        write.isEnabled = if (editingDkMode) {
            keyIdle && dkMacValid && dkSlotValid && dkHexValid
        } else {
            keyIdle && hasMac && phoneValid && passwordValid
        }
        testDkAuthBtn.isEnabled = idle
        val hasKeyData = hasSavedLegacyKey || hasSavedDkKey || mac.length() > 0 || phone.length() > 0 ||
            password.length() > 0 || dkMac.length() > 0 || dkSlot.length() > 0 || dkKeyInput.length() > 0 ||
            phoneCandBox.childCount > 0
        clearKey.visibility = if (hasKeyData) View.VISIBLE else View.GONE
        clearKey.isEnabled = keyIdle && hasKeyData
        listOf(detect, write, testDkAuthBtn, clearKey).forEach { it.alpha = if (it.isEnabled) 1f else .5f }
        qrStartBtn.isEnabled = keyIdle
        qrStartBtn.alpha = if (qrStartBtn.isEnabled) 1f else .5f
        qrCancelBtn.visibility = if (qrRunning) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        flasherPanel.onDestroy()
        WatchQrManager.detach(qrListener)
        currentQrBitmap = null
        pendingScan = null
        executor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        listOf(mac, phone, password, lanCode).forEach { it.text.clear() }
        super.onDestroy()
    }

    private fun watchEdits(vararg fields: EditText, changed: () -> Unit) {
        fields.forEach { field ->
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = changed()
                override fun afterTextChanged(text: Editable?) = Unit
            })
        }
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout = column().apply {
        background = shape(PANEL, EDGE, 20)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(label(title, 18, TEXT, true))
        add(parent, this, 12)
    }

    private fun field(parent: LinearLayout, name: String, placeholder: String, type: Int): EditText {
        val field = EditText(this).apply {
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
        add(parent, label(name, 14, TEXT, true).apply { labelFor = field.id }, 12)
        add(parent, field, 6)
        return field
    }

    private fun button(title: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = title
        textSize = 14f
        isAllCaps = false
        setTextColor(if (primary) BACKGROUND else TEXT)
        minHeight = dp(48)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = RippleDrawable(ColorStateList.valueOf(0x30FFFFFF),
            shape(if (primary) ACCENT else PANEL, if (primary) 0 else EDGE, 13), shape(Color.WHITE, 0, 13))
        setOnClickListener { action() }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()

    companion object {
        private val keyCacheExecutor = Executors.newSingleThreadExecutor()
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
