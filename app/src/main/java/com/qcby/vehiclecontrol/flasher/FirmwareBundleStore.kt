package com.qcby.vehiclecontrol.flasher

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

internal class ManifestError(message: String, cause: Throwable? = null) : IOException(message, cause)

internal data class FirmwareEntry(
    val path: String,
    val offset: Int,
    val size: Int,
    val sha256: String
) {
    val fileName: String
        get() = path.substringAfterLast('/')
}

internal data class FirmwareProfile(
    val id: String,
    val name: String,
    val description: String,
    val chip: String,
    val has4g: Boolean,
    val flashMode: String,
    val flashFreq: String,
    val flashSize: String,
    val files: List<FirmwareEntry>
)

internal data class FlashImage(
    val address: Int,
    val name: String,
    val payload: ByteArray
)

internal data class Esp32ImageHeaderInfo(
    val isEsp32Image: Boolean,
    val chip: String?,
    val flashModeByte: Int,
    val flashSizeFreqByte: Int,
    val hashAppended: Boolean
)

internal interface FirmwareByteSource {
    val label: String
    @Throws(IOException::class)
    fun readBytes(relativePath: String): ByteArray
}

internal class DirectoryFirmwareSource(
    private val directory: File,
    override val label: String = "已导入固件包"
) : FirmwareByteSource {
    private val canonicalRoot: File = directory.canonicalFile

    override fun readBytes(relativePath: String): ByteArray {
        val clean = sanitizeRelativePath(relativePath)
            ?: throw ManifestError("固件文件路径无效（$relativePath）。")
        val target = File(canonicalRoot, clean).canonicalFile
        val rootPath = canonicalRoot.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        if (!target.path.startsWith(rootPath) || !target.isFile) {
            throw ManifestError("无法读取固件文件（$relativePath）。")
        }
        if (target.length() > MAX_SINGLE_FILE_BYTES) throw ManifestError("文件过大。")
        return target.readBytes()
    }
}

internal class StreamMapFirmwareSource(
    override val label: String,
    private val opener: (String) -> InputStream
) : FirmwareByteSource {
    override fun readBytes(relativePath: String): ByteArray {
        val clean = sanitizeRelativePath(relativePath)
            ?: throw ManifestError("固件文件路径无效（$relativePath）。")
        return try {
            opener(clean).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buf)
                    if (count < 0) break
                    total += count
                    if (total > MAX_SINGLE_FILE_BYTES) {
                        throw ManifestError("固件文件超过大小限制（$relativePath）。")
                    }
                    out.write(buf, 0, count)
                }
                out.toByteArray()
            }
        } catch (error: ManifestError) {
            throw error
        } catch (error: IOException) {
            throw ManifestError("无法读取固件文件（$relativePath）。", error)
        }
    }
}

internal class FirmwareBundle(private val source: FirmwareByteSource) {
    val sourceLabel: String get() = source.label
    val profiles: LinkedHashMap<String, FirmwareProfile>
    init {
        val rawManifest = try {
            source.readBytes("manifest.json").toString(Charsets.UTF_8)
        } catch (error: ManifestError) {
            throw error
        } catch (error: Exception) {
            throw ManifestError("无法读取固件清单 manifest.json。", error)
        }
        try {
            val root = JSONObject(rawManifest)
            val profilesArray = root.getJSONArray("profiles")
            val parsedProfiles = LinkedHashMap<String, FirmwareProfile>()
            for (i in 0 until profilesArray.length()) {
                val obj = profilesArray.getJSONObject(i)
                val id = obj.getString("id")
                if (parsedProfiles.containsKey(id)) {
                    throw ManifestError("固件清单存在重复方案（$id）。")
                }
                parsedProfiles[id] = parseProfile(id, obj)
            }
            if (profilesArray.length() != PROFILE_CHIPS.size || parsedProfiles.keys != PROFILE_CHIPS.keys) {
                throw ManifestError("固件清单必须包含三个指定方案（c3-4g-ble、c3-bleonly、s3-bleonly）。")
            }

            for (profile in parsedProfiles.values) {
                profile.files.forEachIndexed { index, file ->
                    checkRange(index, file.offset, file.size)
                }
            }
            this.profiles = parsedProfiles
        } catch (error: ManifestError) {
            throw error
        } catch (error: JSONException) {
            throw ManifestError("固件清单格式无效。", error)
        } catch (error: RuntimeException) {
            throw ManifestError("无法解析固件清单。", error)
        }
    }

    fun profile(id: String): FirmwareProfile =
        profiles[id] ?: throw ManifestError("请选择有效的固件方案。")

    fun verify(entry: FirmwareEntry): ByteArray {
        val payload = try {
            source.readBytes(entry.path)
        } catch (error: ManifestError) {
            throw error
        } catch (error: IOException) {
            throw ManifestError("无法读取固件文件（${entry.path}）。", error)
        }
        if (payload.size != entry.size) {
            throw ManifestError("固件文件大小不符（${entry.path}）。")
        }
        val actualHash = sha256Hex(payload)
        if (!actualHash.equals(entry.sha256, ignoreCase = true)) {
            throw ManifestError("固件文件 SHA-256 不符（${entry.path}）。")
        }
        return payload
    }

    fun verifyAll(): Int {
        profiles.keys.forEach { loadImagesForFlash(it) }
        return profiles.values.sumOf { it.files.size }
    }

    fun loadImagesForFlash(profileId: String): List<FlashImage> {
        val profile = profile(profileId)
        return profile.files.map { FlashImage(it.offset, it.fileName, verify(it)) }
            .also { validateImages(it, profile.chip) }
    }

    companion object {
        private val starts = intArrayOf(0, 0x8000, 0xe000, 0x10000)
        private val ends = intArrayOf(0x8000, 0x9000, 0x10000, 0x1b0000)

        private fun checkRange(index: Int, address: Int, size: Int) {
            if (address != starts[index] || size !in 1..(ends[index] - starts[index])) {
                throw ManifestError("分区地址或大小无效：${IMAGE_NAMES[index]}")
            }
        }

        fun validateImages(images: List<FlashImage>, chip: String) {
            if (images.map { it.name } != IMAGE_NAMES) throw ManifestError("必须使用标准四分区固件包。")
            images.forEachIndexed { index, image ->
                val data = image.payload
                checkRange(index, image.address, data.size)
                when (image.address) {
                    0, 0x10000 -> if (FirmwareBundleArchive.inspectEsp32Image(data).chip != chip) {
                        throw ManifestError("${image.name} 镜像头无效或芯片不匹配。")
                    }
                    0x8000 -> if (data.size < 2 || data[0] != 0xaa.toByte() || data[1] != 0x50.toByte()) {
                        throw ManifestError("分区表标头无效。")
                    }
                }
            }
        }

        private val OFFSET_REGEX = Regex("0x[0-9a-fA-F]+")
        private val SHA256_REGEX = Regex("[0-9a-fA-F]{64}")
        private val VALID_FLASH_MODES = setOf("dio", "qio", "dout", "qout")
        private val VALID_FLASH_FREQS = setOf("20m", "26m", "40m", "80m")

        val PROFILE_CHIPS: Map<String, String> = linkedMapOf(
            "c3-4g-ble" to "esp32c3",
            "c3-bleonly" to "esp32c3",
            "s3-bleonly" to "esp32s3"
        )

        val IMAGE_NAMES: List<String> = listOf(
            "bootloader.bin",
            "partition-table.bin",
            "ota_data_initial.bin",
            "app.bin"
        )

        fun recommendedProfileForChip(chip: String): String? = when (chip) {
            "esp32c3" -> "c3-bleonly"
            "esp32s3" -> "s3-bleonly"
            else -> null
        }

        private fun parseProfile(profileId: String, obj: JSONObject): FirmwareProfile {
            val expectedChip = PROFILE_CHIPS[profileId]
                ?: throw ManifestError("固件方案配置无效（$profileId）。")
            val chip = obj.optString("chip", "")
            val has4g = obj.opt("has4g") as? Boolean
                ?: throw ManifestError("固件方案配置无效（$profileId）。")
            val name = obj.opt("name") as? String
                ?: throw ManifestError("固件方案配置无效（$profileId）。")
            val description = obj.opt("description") as? String
                ?: throw ManifestError("固件方案配置无效（$profileId）。")
            val flashMode = obj.optString("flashMode", "")
            val flashFreq = obj.optString("flashFreq", "")
            val flashSize = obj.optString("flashSize", "")
            if (chip != expectedChip ||
                has4g != (profileId == "c3-4g-ble") ||
                flashMode !in VALID_FLASH_MODES ||
                flashFreq !in VALID_FLASH_FREQS ||
                flashSize != "4MB"
            ) {
                throw ManifestError("固件方案配置无效（$profileId）。")
            }

            val filesJson = obj.getJSONArray("files")
            if (filesJson.length() != IMAGE_NAMES.size) {
                throw ManifestError("固件文件数量不正确（$profileId）。")
            }
            val byPath = LinkedHashMap<String, FirmwareEntry>()
            for (i in 0 until filesJson.length()) {
                val entryObj = filesJson.getJSONObject(i)
                val path = entryObj.optString("path", "")
                byPath[path] = parseEntry(entryObj, path)
            }
            if (byPath.size != IMAGE_NAMES.size) {
                throw ManifestError("固件文件数量不正确（$profileId）。")
            }
            val orderedFiles = IMAGE_NAMES.map { fileName ->
                val expectedPath = "$profileId/$fileName"
                byPath[expectedPath] ?: throw ManifestError("固件文件清单无效（$expectedPath）。")
            }
            return FirmwareProfile(
                id = profileId,
                name = name,
                description = description,
                chip = chip,
                has4g = has4g,
                flashMode = flashMode,
                flashFreq = flashFreq,
                flashSize = flashSize,
                files = orderedFiles
            )
        }

        private fun parseEntry(obj: JSONObject, expectedPath: String): FirmwareEntry {
            val path = obj.opt("path") as? String
            val sizeNum = obj.opt("size")
            val size = if (sizeNum is Int) sizeNum else if (sizeNum is Number && sizeNum.toDouble() == sizeNum.toInt().toDouble()) sizeNum.toInt() else -1
            val offsetStr = obj.opt("offset") as? String
            val sha256 = obj.opt("sha256") as? String
            if (path != expectedPath ||
                size <= 0 ||
                offsetStr == null || !OFFSET_REGEX.matches(offsetStr) ||
                sha256 == null || !SHA256_REGEX.matches(sha256)
            ) {
                throw ManifestError("固件文件清单无效（$expectedPath）。")
            }
            val offset = try {
                offsetStr.substring(2).toInt(16)
            } catch (error: NumberFormatException) {
                throw ManifestError("固件文件地址无效（$expectedPath）。", error)
            }
            return FirmwareEntry(path, offset, size, sha256.lowercase(Locale.ROOT))
        }

    }
}

internal object FirmwareBundleArchive {
    private const val MAX_ZIP_ENTRIES = 64
    private const val MAX_ZIP_TOTAL_BYTES = 16 * 1024 * 1024

    /**
     * Imports a firmware-bundles ZIP archive into [destDir], supporting either root-level
     * `manifest.json` or a single wrapping directory (e.g. `firmware-bundles/manifest.json`).
     * Validates manifest and all SHA-256 digests before atomically replacing [destDir].
     */
    fun importZip(input: InputStream, destDir: File, label: String = "已导入固件包"): FirmwareBundle {
        val parent = destDir.parentFile ?: throw ManifestError("固件缓存目录无效。")
        if (!parent.exists() && !parent.mkdirs()) {
            throw ManifestError("无法创建固件缓存目录。")
        }
        val staging = File(parent, destDir.name + ".staging-" + System.nanoTime())
        if (!staging.mkdirs()) {
            throw ManifestError("无法创建固件临时目录。")
        }
        try {
            var count = 0
            var total = 0
            var root: File? = null
            val buffer = ByteArray(8192)
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (++count > MAX_ZIP_ENTRIES) throw ManifestError("压缩包条目过多。")
                    if (entry.isDirectory) {
                        if (zip.read() != -1) throw ManifestError("目录包含数据。")
                        continue
                    }
                    val path = sanitizeRelativePath(entry.name) ?: throw ManifestError("非法路径。")
                    val target = File(staging, path)
                    if (target.name == "manifest.json") {
                        if (root != null || path.count { it == '/' } > 1) throw ManifestError("固件清单路径不明确。")
                        root = target.parentFile
                    }
                    target.parentFile?.mkdirs()
                    if (!target.createNewFile()) throw ManifestError("重复文件。")
                    val limit = if (target.name == "manifest.json") 128 * 1024 else MAX_SINGLE_FILE_BYTES
                    var size = 0
                    target.outputStream().use { out ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            size += n
                            total += n
                            if (size > limit || total > MAX_ZIP_TOTAL_BYTES) throw ManifestError("解压超过大小限制。")
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            val bundleRoot = root ?: throw ManifestError("缺少 manifest.json，请导入标准 ZIP。")
            val verified = FirmwareBundle(DirectoryFirmwareSource(bundleRoot, label))
            verified.verifyAll()

            val backup = File(parent, destDir.name + ".old-" + System.nanoTime())
            val hadExisting = destDir.exists()
            if (hadExisting && !destDir.renameTo(backup)) {
                throw ManifestError("无法备份当前固件包。")
            }
            if (!bundleRoot.renameTo(destDir)) {
                if (backup.exists()) backup.renameTo(destDir)
                throw ManifestError("保存导入的固件包失败，请重试。")
            }
            if (backup.exists()) backup.deleteRecursively()
            staging.deleteRecursively()
            return FirmwareBundle(DirectoryFirmwareSource(destDir, label))
        } catch (error: ManifestError) {
            staging.deleteRecursively()
            throw error
        } catch (error: IOException) {
            staging.deleteRecursively()
            throw ManifestError("读取固件压缩包失败：${error.message ?: "格式错误"}", error)
        }
    }

    fun inspectEsp32Image(bytes: ByteArray): Esp32ImageHeaderInfo {
        if (bytes.size < 24 || (bytes[0].toInt() and 0xFF) != 0xE9) {
            return Esp32ImageHeaderInfo(
                isEsp32Image = false,
                chip = null,
                flashModeByte = 0,
                flashSizeFreqByte = 0,
                hashAppended = false
            )
        }
        val chipId = (bytes[12].toInt() and 0xFF) or ((bytes[13].toInt() and 0xFF) shl 8)
        val chip = when (chipId) {
            5 -> "esp32c3"
            9 -> "esp32s3"
            else -> null
        }
        return Esp32ImageHeaderInfo(
            isEsp32Image = true,
            chip = chip,
            flashModeByte = bytes[2].toInt() and 0xFF,
            flashSizeFreqByte = bytes[3].toInt() and 0xFF,
            hashAppended = (bytes[23].toInt() and 0xFF) == 1
        )
    }

}

private const val MAX_SINGLE_FILE_BYTES = 4 * 1024 * 1024

internal fun sanitizeRelativePath(path: String): String? {
    if (path.isEmpty() || path.startsWith("/") || path.startsWith("\\") || path.contains('\u0000')) {
        return null
    }
    val parts = path.replace('\\', '/').split('/')
    if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
    return parts.joinToString("/")
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_CHARS[v ushr 4])
        sb.append(HEX_CHARS[v and 0x0F])
    }
    return sb.toString()
}

private const val HEX_CHARS = "0123456789abcdef"
