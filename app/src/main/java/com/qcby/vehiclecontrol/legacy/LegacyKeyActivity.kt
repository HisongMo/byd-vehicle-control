package com.qcby.vehiclecontrol.legacy

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ContentValues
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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.qcby.vehiclecontrol.SettingsStore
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
    private lateinit var qrStatus: TextView
    private lateinit var qrFrame: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var phoneCandBox: LinearLayout
    private lateinit var mac: EditText
    private lateinit var phone: EditText
    private lateinit var password: EditText
    private lateinit var phoneHelp: TextView
    private lateinit var passwordHelp: TextView
    private lateinit var showPassword: CheckBox
    private lateinit var bleOnly: Switch
    private lateinit var keyCacheHint: TextView
    private lateinit var clearKey: Button
    private lateinit var lanMode: Switch
    private lateinit var lanFields: LinearLayout
    private lateinit var ip: EditText
    private lateinit var lanCode: EditText
    private lateinit var boardMessage: TextView
    private lateinit var detect: Button
    private lateinit var chooseSeed: Button
    private lateinit var write: Button
    private var boardStatus: Esp32LegacyClient.Status? = null
    private var busy = false
    private var keyCacheBusy = true
    private var hasSavedLegacyKey = false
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
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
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
            add(this, label("比亚迪老钥匙扫码 · 一键同步 ESP32", 14, MUTED), 4)
        }
        root.addView(header)
        val content = column().apply { setPadding(dp(16), dp(8), dp(16), dp(28)) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        buildQrCard(content)
        buildKeyCard(content)
        buildBoardCard(content)
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::handleBack
            )
        }
        root.requestFocus()
        watchEdits(mac, phone, password) { updateControls() }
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
        qrRunning = WatchQrManager.isRunning()
        WatchQrManager.attach(applicationContext, qrListener)
        updateControls()
    }

    override fun onResume() {
        super.onResume()
        setTaskExcludedFromRecents(false)
    }

    override fun onStop() {
        WatchQrManager.detach(qrListener)
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    private fun handleBack() {
        if (WatchQrManager.isRunning()) {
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
        if (material.carMac.isNotEmpty()) mac.setText(material.carMac)
        if (material.password28Hex.isNotEmpty()) password.setText(material.password28Hex)
        if (material.ownerPhone.isNotEmpty()) phone.setText(material.ownerPhone)
        if (material.carMac.isNotEmpty() || material.password28Hex.isNotEmpty()) {
            saveLegacyKey(SettingsStore.LegacyKeyCache(
                mac.text.toString(), phone.text.toString(), password.text.toString(), bleOnly.isChecked
            ))
        }
        renderPhoneCandidates(material.phoneCandidates)
        qrCancelBtn.visibility = View.GONE
        qrStartBtn.text = "重新扫码获取"

        val summary = when {
            material.family == "dk" && material.password28Hex.isEmpty() ->
                "扫码成功，但云端仅返回新钥匙（DK）且无老钥匙蓝牙密码，当前 ESP32 仅支持老钥匙直连。"
            material.password28Hex.isEmpty() ->
                "扫码成功，但云端未返回 28 位老钥匙蓝牙密码，请确认车辆已开通蓝牙钥匙。"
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

    private fun loadLegacyKey() {
        val context = applicationContext
        keyCacheExecutor.execute {
            val saved = SettingsStore.readLegacyKey(context)
            main.post {
                if (isDestroyed || isFinishing) return@post
                hasSavedLegacyKey = saved.isPresent()
                if (hasSavedLegacyKey) {
                    if (pendingScan == null) {
                        mac.setText(saved.mac())
                        password.setText(saved.password())
                    }
                    phone.setText(saved.phone())
                    bleOnly.isChecked = saved.bleOnly()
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

    private fun confirmClearLegacyKey() {
        AlertDialog.Builder(this)
            .setTitle("清除本地保存的钥匙")
            .setMessage("仅清除手机本机保存的老钥匙缓存，不影响已写入 ESP32 开发板的钥匙。确定清除？")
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
                            listOf(mac, phone, password).forEach { it.text.clear() }
                            showPassword.isChecked = false
                            bleOnly.isChecked = false
                            renderPhoneCandidates(emptyList())
                            showKeyCacheHint("已清除本机保存的老钥匙。")
                            Toast.makeText(this, "已清除本机保存的老钥匙", Toast.LENGTH_SHORT).show()
                        } else {
                            showKeyCacheHint("无法清除本机保存的老钥匙，请重试。")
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
        val panel = card(content, "核对老钥匙三要素")
        add(panel, label("可由上方扫码自动回填，也可手动核对/补填。", 14, MUTED), 8)
        keyCacheHint = label("", 13, MUTED).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        add(panel, keyCacheHint, 6)
        mac = field(panel, "车机 MAC", "12 位十六进制，可带冒号", InputType.TYPE_CLASS_TEXT)
        mac.setOnFocusChangeListener { _, focused ->
            if (!focused) LegacyKeyConfig.normalizeMac(mac.text.toString())?.let { mac.setText(it) }
        }
        phone = field(panel, "车主手机号", "11 位数字", InputType.TYPE_CLASS_NUMBER)
        phoneCandBox = column().apply { visibility = View.GONE }
        add(panel, phoneCandBox, 6)
        phoneHelp = label("请补填车主 11 位手机号", 13, ERROR)
        add(panel, phoneHelp, 6)
        password = field(panel, "蓝牙密码", "28 位十六进制", SECRET_INPUT)
        passwordHelp = label("", 13, MUTED)
        add(panel, passwordHelp, 6)
        showPassword = CheckBox(this).apply {
            text = "显示蓝牙密码"
            setTextColor(TEXT)
            buttonTintList = ColorStateList.valueOf(ACCENT)
            setOnCheckedChangeListener { _, show ->
                password.transformationMethod = if (show) null else PasswordTransformationMethod.getInstance()
                password.setSelection(password.text.length)
            }
        }
        add(panel, showPassword, 4)
        bleOnly = Switch(this).apply {
            text = "蓝牙优先 + 4G 兜底"
            setTextColor(TEXT)
            setOnCheckedChangeListener { _, only -> text = if (only) "仅蓝牙" else "蓝牙优先 + 4G 兜底" }
        }
        add(panel, bleOnly, 8)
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
        ip = field(lanFields, "开发板 IPv4", "192.168.x.x", InputType.TYPE_CLASS_PHONE)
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
        chooseSeed = button("写入内置种子表") { chooseBuiltInSeed() }
        add(panel, chooseSeed, 12)
        write = button("一键写入并验证", true) { writeKey() }
        add(panel, write, 10)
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
        val mode = if (bleOnly.isChecked) LegacyMode.BLE_ONLY else LegacyMode.BLE_FIRST
        val keyPhone = phone.text.toString()
        val keyPassword = password.text.toString()
        val key = LegacyKeyConfig.fromInput(mac.text.toString(), keyPhone, keyPassword, mode)
        val cache = SettingsStore.LegacyKeyCache(key.mac, keyPhone, keyPassword.uppercase(Locale.ROOT),
            key.mode == LegacyMode.BLE_ONLY)
        mac.setText(key.mac)
        withBoard(selected, "正在检查开发板种子表…", { client ->
            val status = client.status()
            val seed = if (status.hasSeed) {
                Esp32LegacyClient.SeedResult(status, uploaded = false)
            } else {
                postBoardProgress(status, "检测到开发板缺少种子表，正在自动写入内置 bydseed.bin…")
                uploadBuiltInSeed(client, replace = false)
            }
            postBoardProgress(seed.status, "正在写入并验证三要素…")
            val verified = client.writeConfig(key)
            saveLegacyKey(cache)
            verified to seed.uploaded
        }) { (status, uploaded), saved ->
            val seedSummary = if (uploaded) "已自动写入内置种子表。" else "开发板已有种子表，已跳过上传。"
            showBoardStatus(status, "写入成功，老钥匙已就绪（ready=true）。$seedSummary", saved)
        }
    }

    private fun chooseBuiltInSeed() {
        val selected = selection() ?: return
        if (boardStatus?.hasSeed == true) {
            AlertDialog.Builder(this)
                .setTitle("重刷内置种子表")
                .setMessage("开发板已有种子表，确定用内置 bydseed.bin 重新写入吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("重新写入") { _, _ -> writeBuiltInSeed(selected, replace = true) }
                .show()
        } else {
            writeBuiltInSeed(selected, replace = false)
        }
    }

    private fun writeBuiltInSeed(selected: BoardSelection, replace: Boolean) {
        withBoard(selected, "正在校验并写入内置种子表…", { uploadBuiltInSeed(it, replace) }) { result, saved ->
            val message = if (result.uploaded) "内置种子表写入成功。" else "开发板已有种子表，已跳过上传。"
            showBoardStatus(result.status, message, saved)
        }
    }

    private fun uploadBuiltInSeed(client: Esp32LegacyClient, replace: Boolean): Esp32LegacyClient.SeedResult =
        applicationContext.assets.open("byd/bydseed.bin").use { client.uploadSeed(it, cacheDir, replace) }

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
    ) = runWork(progress, "无法读取或暂存内置种子表。", {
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
                Result.failure(Esp32LegacyClient.BoardError("系统拒绝访问种子表或安全存储。"))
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
        val seed = if (status.hasSeed) "种子表已就绪（${status.seedSize} B）" else "种子表未上传"
        val key = if (status.ready) "老钥匙已就绪" else "老钥匙未就绪"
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
        val idle = !busy
        val keyIdle = idle && !keyCacheBusy
        val hasMac = LegacyKeyConfig.normalizeMac(mac.text.toString()) != null
        listOf(lanMode, ip, lanCode, detect, chooseSeed).forEach { it.isEnabled = idle }
        listOf(mac, phone, password, bleOnly, showPassword).forEach { it.isEnabled = keyIdle }
        write.isEnabled = keyIdle && hasMac && phoneValid && passwordValid
        val hasKeyData = hasSavedLegacyKey || mac.length() > 0 || phone.length() > 0 || password.length() > 0 ||
            phoneCandBox.childCount > 0
        clearKey.visibility = if (hasKeyData) View.VISIBLE else View.GONE
        clearKey.isEnabled = keyIdle && hasKeyData
        listOf(detect, chooseSeed, write, clearKey).forEach { it.alpha = if (it.isEnabled) 1f else .5f }
        qrStartBtn.isEnabled = keyIdle
        qrStartBtn.alpha = if (qrStartBtn.isEnabled) 1f else .5f
        qrCancelBtn.visibility = if (qrRunning) View.VISIBLE else View.GONE
        chooseSeed.text = if (boardStatus?.hasSeed == true) "重刷内置种子表" else "写入内置种子表"
    }

    override fun onDestroy() {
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
