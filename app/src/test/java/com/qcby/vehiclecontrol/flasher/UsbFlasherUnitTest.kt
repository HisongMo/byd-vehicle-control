package com.qcby.vehiclecontrol.flasher

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-JVM verification suite covering firmware bundles, ZIP archive import,
 * ESP32-C3/S3 SLIP bootloader & stub flashing protocol, PortAnchor tracking,
 * and QCBY USB Wi-Fi provisioning.
 */
object UsbFlasherUnitTest {
    private const val SSID = """家里 Wi-Fi "客厅""""
    private const val PASSWORD = "mock-password-3921"
    private const val LAN_CODE = "mock-code-84291"
    private const val AP_SSID = "QCBY-123ABC"
    private const val AP_PASSWORD = "mock-hotspot-7432"
    private const val ADDRESS = "http://192.168.50.11/"

    @JvmStatic
    fun main(args: Array<String>) {
        val stubsDir = if (args.isNotEmpty()) File(args[0]) else File("app/src/main/assets/esptool-stubs")
        check(File(stubsDir, "esp32c3.json").isFile && File(stubsDir, "esp32s3.json").isFile) {
            "Missing esptool-stubs json files at ${stubsDir.absolutePath}"
        }
        if (args.size > 1) {
            check(FirmwareBundle(DirectoryFirmwareSource(File(args[1]))).verifyAll() == 12)
            println("PASS: supplied firmware bundle")
        }
        testFirmwareBundlesAndZipImport()
        testBootloaderHeaderPatching()
        testUsbReadGuard()
        testEsp32C3DetectAndStubFlash(stubsDir)
        testEsp32S3UartBridgeStubFlashAndChipMismatch(stubsDir)
        testRomFallbackAndAlreadyRunningStub()
        testPortAnchorAndUsbProvisioning()
        println("PASS: firmware bundles, ZIP import, ESP32-C3/S3 SLIP stub+ROM flashing, PortAnchor, and USB Wi-Fi provisioning")
    }

    private fun testFirmwareBundlesAndZipImport() {
        val tempRoot = Files.createTempDirectory("qcby-bundle-test-").toFile()
        try {
            // 1. Seedless 12-image bundle
            val seedlessDir = File(tempRoot, "seedless")
            createFixtureBundle(seedlessDir, includeSeed = false)
            val seedless = FirmwareBundle(DirectoryFirmwareSource(seedlessDir))
            check(seedless.verifyAll() == 12)
            val imgs = seedless.loadImagesForFlash("c3-bleonly")
            check(imgs.map { it.address } == listOf(0x0, 0x8000, 0xE000, 0x10000))

            // 2. Legacy 13-image bundle with bydseed.bin
            val legacyDir = File(tempRoot, "legacy")
            createFixtureBundle(legacyDir, includeSeed = true)
            val legacy = FirmwareBundle(DirectoryFirmwareSource(legacyDir))
            check(legacy.verifyAll() == 12)
            check(legacy.loadImagesForFlash("s3-bleonly").none { it.address == 0x350000 })
            fun reject(i: Int, image: FlashImage) {
                expect<ManifestError> {
                    FirmwareBundle.validateImages(imgs.toMutableList().apply { set(i, image) }, "esp32c3")
                }
            }
            for ((i, size) in listOf(0x8001, 0x1001, 0x2001, 0x1a0001).withIndex()) {
                reject(i, imgs[i].copy(address = 0x9000))
                reject(i, imgs[i].copy(payload = imgs[i].payload.copyOf(size)))
            }
            for (i in listOf(0, 3)) {
                for (id in listOf(9, 0x105, 0)) reject(i, imgs[i].copy(payload = makeFakeEsp32Image(id, 2, 0, false)))
                reject(i, imgs[i].copy(payload = ByteArray(64)))
            }
            reject(1, imgs[1].copy(payload = ByteArray(16)))
            expect<ManifestError> { FirmwareBundle.validateImages(imgs.take(1), "esp32c3") }
            val manifest = File(legacyDir, "manifest.json")
            val invalid = JSONObject(manifest.readText())
            invalid.getJSONArray("profiles").getJSONObject(0).getJSONArray("files").getJSONObject(3).put("offset", "0x11000")
            manifest.writeText(invalid.toString())
            expect<ManifestError> { FirmwareBundle(DirectoryFirmwareSource(legacyDir)) }
            val appBin = File(legacyDir, "c3-4g-ble/app.bin")
            val origApp = appBin.readBytes()
            appBin.writeBytes(origApp.copyOf(origApp.size - 1))
            expect<ManifestError>("大小") { legacy.verifyAll() }
            val flipped = origApp.clone().apply { this[0] = (this[0].toInt() xor 1).toByte() }
            appBin.writeBytes(flipped)
            expect<ManifestError>("SHA-256") { legacy.verifyAll() }
            appBin.writeBytes(origApp)


            // 4. ZIP import (nested directory prefix + Zip Slip defense preserves existing bundle)
            val importedDest = File(tempRoot, "imported")
            val nestedZip = buildZipFromDir(seedlessDir, prefix = "firmware-bundles/")
            val imported = FirmwareBundleArchive.importZip(ByteArrayInputStream(nestedZip), importedDest)
            check(imported.verifyAll() == 12)
            expect<ManifestError> { FirmwareBundleArchive.importZip(imgs.last().payload.inputStream(), importedDest) }
            val oversized = ByteArrayOutputStream()
            ZipOutputStream(oversized).use {
                it.putNextEntry(ZipEntry("manifest.json"))
                it.write(ByteArray(131073))
            }
            expect<ManifestError>("大小") { FirmwareBundleArchive.importZip(oversized.toByteArray().inputStream(), importedDest) }

            val evilZip = ByteArrayOutputStream().use { bos ->
                ZipOutputStream(bos).use { zos ->
                    zos.putNextEntry(ZipEntry("../escape.bin"))
                    zos.write("pwn".toByteArray())
                    zos.closeEntry()
                }
                bos.toByteArray()
            }
            expect<ManifestError>("非法路径") {
                FirmwareBundleArchive.importZip(ByteArrayInputStream(evilZip), importedDest)
            }
            // Existing imported bundle must remain intact after failed import
            check(FirmwareBundle(DirectoryFirmwareSource(importedDest)).verifyAll() == 12)

            // 5. ESP32 image header chip inspection
            val c3Img = makeFakeEsp32Image(chipId = 5, mode = 2, sizeFreq = 0x2F, hashAppended = true)
            val s3Img = makeFakeEsp32Image(chipId = 9, mode = 2, sizeFreq = 0x2F, hashAppended = true)
            check(FirmwareBundleArchive.inspectEsp32Image(c3Img).let { it.isEsp32Image && it.chip == "esp32c3" && it.hashAppended })
            check(FirmwareBundleArchive.inspectEsp32Image(s3Img).let { it.isEsp32Image && it.chip == "esp32s3" && it.hashAppended })
            check(!FirmwareBundleArchive.inspectEsp32Image(ByteArray(32)).isEsp32Image)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun testBootloaderHeaderPatching() {
        val orig = makeFakeEsp32Image(chipId = 5, mode = 0x02, sizeFreq = 0x2F, hashAppended = true)
        // Unchanged params return identical array
        val same = Esp32Flasher.patchBootloaderHeader(0x0, orig, "dio", "80m", "4MB")
        check(same.contentEquals(orig))

        // Changed mode/freq/size patches bytes [2..3] and recomputes trailing SHA-256
        val patched = Esp32Flasher.patchBootloaderHeader(0x0, orig, "qio", "40m", "8MB")
        check((patched[2].toInt() and 0xFF) == 0x00)
        check((patched[3].toInt() and 0xFF) == 0x30)
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(patched.copyOf(patched.size - 32))
        check(patched.copyOfRange(patched.size - 32, patched.size).contentEquals(expectedSha))

        // Non-zero offset (app @ 0x10000) is never modified
        val appUntouched = Esp32Flasher.patchBootloaderHeader(0x10000, orig, "qio", "40m", "8MB")
        check(appUntouched.contentEquals(orig))
    }

    private fun testEsp32C3DetectAndStubFlash(stubsDir: File) {
        val clock = FakeClock()
        val stubProvider = StubProvider { chip ->
            StubBinary.fromJson(File(stubsDir, "${chip.id}.json").readText())
        }
        val flasher = Esp32Flasher(stubProvider = stubProvider, clockMs = clock::now, sleepMs = clock::advance)
        val c3Desc = UsbDeviceDescriptor(
            id = "/dev/bus/usb/001/002",
            displayName = "USB JTAG/serial debug unit",
            vendorId = 0x303A,
            productId = 0x1001,
            serialNumber = "C3-SER-01",
            driverKind = UsbDriverKind.ESPRESSIF_USB_JTAG
        )

        // Detect test
        val detectTarget = FakeEsp32Target(
            chip = EspChipTarget.ESP32_C3,
            macBytes = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55),
            descriptor = c3Desc,
            clock = clock
        )
        val detected = flasher.detect(detectTarget)
        check(detected.chip == "esp32c3")
        check(detected.mac == "00:11:22:33:44:55")
        check(detected.recommendedBundle == "c3-bleonly")
        check(detectTarget.wdtDisabled)
        // USB-JTAG bootloader entry sequence + trailing hard-reset pulse
        check(detectTarget.dtrRtsLog.take(5) == listOf(false to false, true to false, true to true, false to true, false to false))
        check(detectTarget.dtrRtsLog.takeLast(2) == listOf(false to true, false to false))

        // Full stub flash test with real esp32c3.json stub + 4 images + NVS erase
        val flashTarget = FakeEsp32Target(
            chip = EspChipTarget.ESP32_C3,
            macBytes = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55),
            descriptor = c3Desc,
            clock = clock
        )
        // Pre-fill NVS region with non-FF data to prove erase_region wipes it
        for (i in 0x9000 until 0xE000) flashTarget.flashMemory[i] = 0x5A

        val boot = makeFakeEsp32Image(chipId = 5, mode = 2, sizeFreq = 0x2F, hashAppended = true, payloadLen = 4096)
        val part = ByteArray(3072).apply { this[0] = 0xaa.toByte(); this[1] = 0x50 }
        val ota = ByteArray(8192) { 0xFF.toByte() }
        val app = makeFakeEsp32Image(chipId = 5, mode = 2, sizeFreq = 0x2F, hashAppended = true, payloadLen = 40_000)

        expect<FlasherError>("重新选择") {
            flasher.flash(flashTarget, "esp32c3", "dio", "80m", "4MB", standardImages(5),
                eraseNvs = true, checkBoard = {}, consentValid = { false }) { _, _, _, _ -> }
        }
        check(flashTarget.erasedRegions.isEmpty() && flashTarget.md5Checks == 0)
        val progressValues = ArrayList<Int>()
        flasher.flash(
            connection = flashTarget,
            expectedChipId = "esp32c3",
            flashMode = "dio",
            flashFreq = "80m",
            flashSize = "4MB",
            images = listOf(
                FlashImage(0x0, "bootloader.bin", boot),
                FlashImage(0x8000, "partition-table.bin", part),
                FlashImage(0xE000, "ota_data_initial.bin", ota),
                FlashImage(0x10000, "app.bin", app)
            ),
            eraseNvs = true, checkBoard = {}
        ) { _, pct, _, _ -> progressValues.add(pct) }

        check(flashTarget.stubRunning)
        check(flashTarget.baudRate == 115200) { "Native USB-JTAG should keep 115200" }
        check(flashTarget.erasedRegions == listOf(0x9000 to 0x5000))
        check(flashTarget.flashMemory.copyOfRange(0x9000, 0xE000).all { it == 0xFF.toByte() })
        check(flashTarget.flashMemory.copyOfRange(0x0, boot.size).contentEquals(boot))
        check(flashTarget.flashMemory.copyOfRange(0x8000, 0x8000 + part.size).contentEquals(part))
        check(flashTarget.flashMemory.copyOfRange(0xE000, 0xE000 + ota.size).contentEquals(ota))
        check(flashTarget.flashMemory.copyOfRange(0x10000, 0x10000 + app.size).contentEquals(app))
        check(flashTarget.md5Checks == 4)
        check(flashTarget.dtrRtsLog.takeLast(2) == listOf(false to true, false to false))
        check(progressValues.first() == 5 && progressValues.last() == 98)
    }

    private fun standardImages(id: Int, boot: ByteArray = makeFakeEsp32Image(id, 2, 0x2f, false)) = listOf(
        FlashImage(0, "bootloader.bin", boot),
        FlashImage(0x8000, "partition-table.bin", byteArrayOf(0xaa.toByte(), 0x50, 0, 0)),
        FlashImage(0xe000, "ota_data_initial.bin", ByteArray(8192)),
        FlashImage(0x10000, "app.bin", makeFakeEsp32Image(id, 2, 0x2f, false))
    )

    private fun testUsbReadGuard() {
        var probes = 0
        var connected = true
        val guard = UsbReadGuard(UsbDriverKind.CH34X) { probes++; connected }
        check(guard.checkedRead(64, 1, 100) == 64)
        check(guard.checkedRead(0, 1, 10) == 0)
        check(guard.checkedRead(-1, 100, 100) == 0)
        check(probes == 0)
        check(guard.checkedRead(-1, 9, 10) == 0)
        check(guard.checkedRead(-110, 149, 150) == 0)
        check(probes == 2)
        connected = false
        expect<UsbReadError>("CH340") { guard.checkedRead(-1, 9, 10) }
        expect<UsbReadError> { guard.checkedRead(-1, 1, 100) }
        connected = true
        expect<UsbReadError> { guard.checkedRead(-19, 10, 10) }
        expect<UsbReadError> { guard.checkedRead(-1, 1, 0) }
        check(guard.checkedRead(4, 0, 150) == 4)
        repeat(2) { check(guard.checkedRead(-1, 0, 150) == 0) }
        expect<UsbReadError> { guard.checkedRead(-1, 0, 150) }
        println("PASS: early timeout, status check, unplugged USB and persistent endpoint failure")
    }

    private fun testEsp32S3UartBridgeStubFlashAndChipMismatch(stubsDir: File) {
        val clock = FakeClock()
        val stubProvider = StubProvider { chip ->
            StubBinary.fromJson(File(stubsDir, "${chip.id}.json").readText())
        }
        val flasher = Esp32Flasher(stubProvider = stubProvider, clockMs = clock::now, sleepMs = clock::advance)
        val ch340Desc = UsbDeviceDescriptor(
            id = "/dev/bus/usb/001/005",
            displayName = "CH340 Serial",
            vendorId = 0x1A86,
            productId = 0x7523,
            serialNumber = null,
            driverKind = UsbDriverKind.CH34X
        )

        // Simulate a CH340 returning -1 before the 10 ms drain deadline, then once during SLIP.
        val target = FakeEsp32Target(EspChipTarget.ESP32_S3, ByteArray(6), ch340Desc, clock)
        var connected = true
        var probes = 0
        val guarded = object : SerialConnection by target {
            val guard = UsbReadGuard(ch340Desc.driverKind) { probes++; connected }
            var first = true
            override fun purgeInput() {
                clock.advance(9)
                check(guard.checkedRead(-1, 9, 10) == 0)
            }
            override fun read(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
                if (first) {
                    first = false
                    clock.advance(1)
                    return guard.checkedRead(-1, 1, timeoutMs)
                }
                val before = clock.now
                val n = target.read(dest, offset, length, timeoutMs)
                return guard.checkedRead(n, clock.now - before, timeoutMs)
            }
        }
        check(flasher.detect(guarded).chip == "esp32s3" && probes == 2)
        connected = false
        expect<UsbReadError> { flasher.detect(guarded) }
        check(target.erasedRegions.isEmpty() && target.flashMemory.all { it == 0xff.toByte() })
        println("PASS: CH340 1A86:7523 S3 detection after early drain and SYNC timeout, no flash writes")

        // 1. Chip mismatch (C3 firmware targeted at S3 hardware) must abort BEFORE stub/erase/write!
        val mismatchTarget = FakeEsp32Target(
            chip = EspChipTarget.ESP32_S3,
            macBytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            descriptor = ch340Desc,
            clock = clock
        )
        expect<FlasherError>("芯片不匹配") {
            flasher.flash(
                connection = mismatchTarget,
                expectedChipId = "esp32c3",
                flashMode = "dio",
                flashFreq = "80m",
                flashSize = "4MB",
                images = listOf(FlashImage(0x0, "bootloader.bin", ByteArray(1024))),
                eraseNvs = true, checkBoard = {}
            ) { _, _, _, _ -> }
        }
        check(!mismatchTarget.stubRunning)
        check(mismatchTarget.erasedRegions.isEmpty())
        check(mismatchTarget.md5Checks == 0)
        check(mismatchTarget.dtrRtsLog.take(3) == listOf(false to true, true to false, false to false))
        check(mismatchTarget.dtrRtsLog.takeLast(2) == listOf(false to true, false to false))
        check(mismatchTarget.s3Option1Cleared)

        // 2. Matching S3 over CH340 upgrades baud to 460800 and patches bootloader header
        val s3Target = FakeEsp32Target(
            chip = EspChipTarget.ESP32_S3,
            macBytes = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            descriptor = ch340Desc,
            clock = clock
        )
        val origBoot = makeFakeEsp32Image(chipId = 9, mode = 0x02, sizeFreq = 0x2F, hashAppended = true, payloadLen = 2048)
        flasher.flash(
            connection = s3Target,
            expectedChipId = "esp32s3",
            flashMode = "qio",
            flashFreq = "40m",
            flashSize = "4MB",
            images = standardImages(9, origBoot),
            eraseNvs = false, checkBoard = {}
        ) { _, _, _, _ -> }

        check(s3Target.stubRunning)
        check(s3Target.baudRate == 460800) { "UART bridge should upgrade baud rate to 460800" }
        check(s3Target.s3Option1Cleared)
        val expectedPatched = Esp32Flasher.patchBootloaderHeader(0x0, origBoot, "qio", "40m", "4MB")
        check(s3Target.flashMemory.copyOfRange(0, expectedPatched.size).contentEquals(expectedPatched))

        val slow = FakeEsp32Target(EspChipTarget.ESP32_S3, ByteArray(6), ch340Desc, clock)
        val bridge = object : SerialConnection by slow {
            override fun setBaudRate(baudRate: Int) {
                if (baudRate == 460800) throw FlasherError("unsupported")
                slow.setBaudRate(baudRate)
            }
        }
        flasher.flash(bridge, "esp32s3", "dio", "80m", "4MB", standardImages(9), false, {}) { _, _, _, _ -> }
        check(slow.baudRate == 115200 && slow.md5Checks == 4)

        // 3. Corrupted MD5 must fail explicitly
        val badMd5Target = FakeEsp32Target(
            chip = EspChipTarget.ESP32_S3,
            macBytes = byteArrayOf(1, 2, 3, 4, 5, 6),
            descriptor = ch340Desc,
            clock = clock,
            corruptMd5 = true
        )
        expect<FlasherError>("MD5") {
            flasher.flash(
                connection = badMd5Target,
                expectedChipId = "esp32s3",
                flashMode = "dio",
                flashFreq = "80m",
                flashSize = "4MB",
                images = standardImages(9),
                eraseNvs = false, checkBoard = {}
            ) { _, _, _, _ -> }
        }
    }

    private fun testRomFallbackAndAlreadyRunningStub() {
        val clock = FakeClock()
        val romFlasher = Esp32Flasher(stubProvider = StubProvider { null }, clockMs = clock::now, sleepMs = clock::advance)
        val desc = UsbDeviceDescriptor("dev-rom", "ESP32-C3", 0x303A, 0x1001, "ROM-1", UsbDriverKind.ESPRESSIF_USB_JTAG)
        val romTarget = FakeEsp32Target(EspChipTarget.ESP32_C3, byteArrayOf(1, 2, 3, 4, 5, 6), desc, clock)
        for (i in 0x9000 until 0xE000) romTarget.flashMemory[i] = 0x33
        val payload = standardImages(5).last().payload
        expect<FlasherError>("设备变化") {
            romFlasher.flash(romTarget, "esp32c3", "dio", "80m", "4MB", standardImages(5), false,
                { throw FlasherError("设备变化") }) { _, _, _, _ -> }
        }
        check(romTarget.md5Checks == 0)
        expect<ManifestError> {
            romFlasher.flash(romTarget, "esp32c3", "dio", "80m", "4MB", standardImages(9), true, {}) { _, _, _, _ -> }
        }
        expect<FlasherError>("Stub") {
            romFlasher.flash(romTarget, "esp32c3", "dio", "80m", "4MB", standardImages(5), true, {}) { _, _, _, _ -> }
        }
        romFlasher.flash(
            connection = romTarget,
            expectedChipId = "esp32c3",
            flashMode = "dio",
            flashFreq = "80m",
            flashSize = "4MB",
            images = standardImages(5),
            eraseNvs = false, checkBoard = {}
        ) { _, _, _, _ -> }
        check(!romTarget.stubRunning)
        check(romTarget.spiAttachArgLen == 8) { "ROM SPI_ATTACH expects 8 bytes" }
        check(romTarget.flashMemory.copyOfRange(0x9000, 0xE000).all { it == 0x33.toByte() })
        check(romTarget.flashMemory.copyOfRange(0x10000, 0x10000 + payload.size).contentEquals(payload))

        // Already-running stub (SYNC val=0, GET_SECURITY_INFO unsupported -> READ_REG magic fallback)
        val preStubTarget = FakeEsp32Target(
            chip = EspChipTarget.ESP32_C3,
            macBytes = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60),
            descriptor = desc,
            clock = clock,
            alreadyRunningStub = true
        )
        val detected = romFlasher.detect(preStubTarget)
        check(detected.chip == "esp32c3" && detected.mac == "10:20:30:40:50:60")
    }

    private fun testPortAnchorAndUsbProvisioning() {
        fun dev(id: String, serial: String? = "MOCK-123") = UsbDeviceDescriptor(
            id = id, displayName = "USB JTAG/serial", vendorId = 0x303A, productId = 0x1001,
            serialNumber = serial, driverKind = UsbDriverKind.ESPRESSIF_USB_JTAG
        )

        // 1. PortAnchor tests (serial match, Android hidden-serial re-enumeration, ambiguity refusal, swapped board refusal)
        val anchorWithSerial = PortAnchor("usb-1", listOf(dev("usb-1", "SER-A")))
        check(anchorWithSerial.resolve(listOf(dev("usb-2", "SER-A")))?.id == "usb-2")
        check(anchorWithSerial.resolve(listOf(dev("usb-2", null))) == null)
        check(anchorWithSerial.resolve(listOf(dev("usb-2", "SER-B"))) == null)    // Swapped board rejected
        check(anchorWithSerial.resolve(listOf(dev("usb-2", null), dev("usb-3", null))) == null) // Ambiguous rejected

        check(anchorWithSerial.permissionCandidate(listOf(dev("usb-2", null))) != null)
        check(anchorWithSerial.permissionCandidate(listOf(dev("usb-2", null), dev("usb-3"))) == null)
        check(anchorWithSerial.resolve(listOf(dev("usb-2", "SER-A"), dev("usb-3", "SER-A"))) == null)
        val anchorNoSerial = PortAnchor("usb-1", listOf(dev("usb-1", null)))
        check(anchorNoSerial.resolve(listOf(dev("usb-2", null), dev("usb-3", null))) == null)
        check(anchorNoSerial.resolve(listOf(dev("usb-2", null))) == null)
        val board = dev("usb-1")
        check(keepEraseConsent(board, board))
        for (changed in listOf(null, board.copy(id = "2"), board.copy(productId = 0),
            board.copy(vendorId = 0), board.copy(serialNumber = null), board.copy(serialNumber = "other"))) {
            check(!keepEraseConsent(board, changed))
            expect<FlasherError> { requireBoard(board, changed, grantingPermission = true) }
        }
        check(maskedCredential(LAN_CODE) == maskedCredential(AP_PASSWORD))
        check(maskedCredential(AP_PASSWORD, true) == AP_PASSWORD)
        val timer = FakeClock()
        val partial = object : SerialConnection by FakeLineSerial(board, timer, { "" }) {
            var first = true
            override fun read(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
                if (first) {
                    first = false
                    byteArrayOf(0xc0.toByte(), 1, 2).copyInto(dest)
                    return 3
                }
                timer.advance(timeoutMs.toLong())
                return 0
            }
        }
        val reader = Esp32Flasher.SlipReader(partial, timer::now)
        val start = timer.now
        expect<FlasherError>("截断") { reader.readFrame(333) }
        check(timer.now - start == 333L)

        val bridge = board.copy(vendorId = 0x1a86, productId = 0x7523, driverKind = UsbDriverKind.CH34X)
        var opens = 0
        var probes = 0
        val uart = object : SerialDeviceProvider {
            override fun listDevices() = listOf(bridge)
            override fun open(device: UsbDeviceDescriptor, baudRate: Int): SerialConnection {
                check(baudRate == 115200 && device == bridge)
                opens++
                return FakeLineSerial(device, timer) { line ->
                    check(line == "QCBY_HELLO\n")
                    when (++probes) {
                        1, 2 -> "boot\r\n"
                        3 -> "QCBY_RESP {\"cmd\":\"hel"
                        else -> "lo\",\"chip\":\"esp32s3\",\"transport\":\"uart0\"}\r\n"
                    }
                }
            }
        }
        val viaUart = UsbProvisionClient(uart, timer::now, timer::advance)
            .hello(PortAnchor(bridge.id, listOf(bridge)))
        check(viaUart.chip == "esp32s3" && opens == 1 && probes == 4)
        check(reader.readFrame(100) == null)

        // 2. Wi-Fi encoding & admin URL validation
        val cmd = UsbProvisionClient.encodeWifiCommand(SSID, PASSWORD).toString(Charsets.US_ASCII).split(' ')
        check(cmd[0] == "QCBY_WIFI_SET")
        check(String(Base64.getDecoder().decode(cmd[1]), Charsets.UTF_8) == SSID)
        check(String(Base64.getDecoder().decode(cmd[2]), Charsets.UTF_8) == PASSWORD)
        check(UsbProvisionClient.encodeWifiCommand(SSID, "").toString(Charsets.US_ASCII).endsWith(" -"))
        for ((badSsid, badPwd) in listOf("" to "", "中".repeat(11) to "", SSID to "short", SSID to "p".repeat(64))) {
            expect<FlasherError> { UsbProvisionClient.encodeWifiCommand(badSsid, badPwd) }
        }
        for (badUrl in listOf(
            "https://192.168.0.1/", "http://8.8.8.8/", "http://127.0.0.1/", "http://169.254.0.1/",
            "http://192.168.1.1:80/", "http://192.168.1.1/x", "http://192.168.001.1/", "http://192.168.1.1"
        )) {
            expect<FlasherError> { UsbProvisionClient.validateAdminUrl(badUrl) }
        }
        check(UsbProvisionClient.validateAdminUrl("http://10.12.0.5/") == "http://10.12.0.5/")
        check(UsbProvisionClient.validateAdminUrl("http://172.31.0.5/") == "http://172.31.0.5/")
        check(UsbProvisionClient.validateAdminUrl(ADDRESS) == ADDRESS)

        // 3. Full USB provisioning flow with re-enumeration, noise, scan dedup, and 12s/20s NET_INFO fallback
        val clock = FakeClock()
        val snapshots = ArrayDeque(listOf(emptyList(), listOf(dev("usb-2", "SER-A"))))
        val writes = ArrayList<String>()
        val netInfoTicks = ArrayList<Long>()
        var failWifi = false

        val provider = object : SerialDeviceProvider {
            override fun listDevices(): List<UsbDeviceDescriptor> =
                if (snapshots.size > 1) snapshots.removeFirst() else snapshots.first()

            override fun open(device: UsbDeviceDescriptor, baudRate: Int): SerialConnection =
                FakeLineSerial(device, clock) { line ->
                    writes.add(line)
                    when {
                        line == "QCBY_HELLO\n" ->
                            "boot noise\r\nQCBY_RESP {broken}\n" +
                                linePacket("QCBY_RESP", mapOf(
                                    "cmd" to "hello", "chip" to "esp32c3", "has4g" to false,
                                    "hasSeed" to true, "seedMode" to "builtin", "staConnected" to true,
                                    "staSsid" to SSID, "ip" to "192.168.50.11", "url" to ADDRESS,
                                    "apIp" to "192.168.4.1", "apSsid" to AP_SSID, "apPassword" to AP_PASSWORD,
                                    "lanCode" to LAN_CODE
                                ))
                        line == "QCBY_WIFI_SCAN\n" ->
                            linePacket("QCBY_RESP", mapOf(
                                "cmd" to "wifi_scan", "ok" to true,
                                "aps" to JSONArray(listOf(
                                    JSONObject(mapOf("ssid" to SSID, "rssi" to -87, "auth" to true)),
                                    JSONObject(mapOf("ssid" to "开放网络", "rssi" to -64, "auth" to false)),
                                    JSONObject(mapOf("ssid" to SSID, "rssi" to -34, "auth" to true)),
                                    JSONObject(mapOf("ssid" to "five-ghz", "rssi" to -12, "channel" to 40)),
                                    JSONObject(mapOf("ssid" to "", "rssi" to -15))
                                ))
                            ))
                        line.startsWith("QCBY_WIFI_SET ") -> {
                            val ack = linePacket("QCBY_RESP", mapOf("cmd" to "wifi_set", "ok" to true))
                            if (failWifi) {
                                ack + linePacket("QCBY_EVENT", mapOf("event" to "wifi_fail", "reason" to "$PASSWORD $LAN_CODE $AP_PASSWORD"))
                            } else {
                                ack
                            }
                        }
                        line == "QCBY_NET_INFO\n" -> {
                            netInfoTicks.add(clock.now)
                            val reportedSsid = if (netInfoTicks.size == 1) "stale-wifi" else SSID
                            linePacket("QCBY_RESP", mapOf(
                                "cmd" to "net_info", "staConnected" to true, "staSsid" to reportedSsid,
                                "ip" to "192.168.50.11", "url" to ADDRESS, "lanCode" to LAN_CODE,
                                "apSsid" to AP_SSID, "apPassword" to AP_PASSWORD
                            ))
                        }
                        else -> ""
                    }
                }
        }

        val client = UsbProvisionClient(provider, clockMs = clock::now, sleepMs = clock::advance)
        val hello = client.hello(PortAnchor("usb-1", listOf(dev("usb-1", "SER-A"))), waitSeconds = 15)
        check(hello.device.id == "usb-2" && hello.chip == "esp32c3" && !hello.has4g)
        check(hello.hasSeed && hello.seedMode == "builtin" && hello.apSsid == AP_SSID && hello.apPassword == AP_PASSWORD)
        check(hello.lanCode == LAN_CODE && hello.url == ADDRESS)

        val beforeSwap = writes.size
        expect<FlasherError>("重新选择") { client.setWifi(hello.device.copy(serialNumber = "other"), SSID, PASSWORD) {} }
        check(writes.size == beforeSwap)
        val aps = client.scanWifi(hello.device)
        check(aps == listOf(ScannedWifiAp(SSID, -34, true), ScannedWifiAp("开放网络", -64, false)))

        val startAt = clock.now
        var confirmed = false
        val res = client.setWifi(hello.device, SSID, PASSWORD) { confirmed = true }
        check(confirmed)
        check(res.ip == "192.168.50.11" && res.url == ADDRESS && res.lanCode == LAN_CODE && res.apPassword == AP_PASSWORD)
        check(netInfoTicks.size == 2)
        check(netInfoTicks[0] - startAt in 11_800L..12_300L)
        check(netInfoTicks[1] - startAt in 19_800L..20_300L)

        // Secret redaction on wifi_fail
        failWifi = true
        val wifiErr = expect<FlasherError>("失败") { client.setWifi(hello.device, SSID, PASSWORD) {} }
        val errMsg = wifiErr.message.orEmpty()
        check(PASSWORD !in errMsg && LAN_CODE !in errMsg && AP_PASSWORD !in errMsg)
    }

    private fun linePacket(kind: String, fields: Map<String, Any?>): String =
        "$kind ${JSONObject(fields)}\r\n"

    private fun createFixtureBundle(dir: File, includeSeed: Boolean) {
        dir.mkdirs()
        val specs = listOf(
            Triple("c3-4g-ble", "esp32c3", true),
            Triple("c3-bleonly", "esp32c3", false),
            Triple("s3-bleonly", "esp32s3", false)
        )
        val offsets = mapOf(
            "bootloader.bin" to "0x0",
            "partition-table.bin" to "0x8000",
            "ota_data_initial.bin" to "0xe000",
            "app.bin" to "0x10000"
        )
        val profiles = JSONArray()
        for ((id, chip, has4g) in specs) {
            val sub = File(dir, id).apply { mkdirs() }
            val files = JSONArray()
            for ((name, off) in offsets) {
                val content = when (name) {
                    "bootloader.bin", "app.bin" -> makeFakeEsp32Image(if (chip == "esp32c3") 5 else 9, 2, 0, false)
                    "partition-table.bin" -> byteArrayOf(0xaa.toByte(), 0x50, 0, 0)
                    else -> ByteArray(64)
                }
                File(sub, name).writeBytes(content)
                files.put(JSONObject()
                    .put("path", "$id/$name")
                    .put("offset", off)
                    .put("size", content.size)
                    .put("sha256", sha256Hex(content)))
            }
            profiles.put(JSONObject()
                .put("id", id)
                .put("name", id)
                .put("description", "desc-$id")
                .put("chip", chip)
                .put("has4g", has4g)
                .put("flashMode", "dio")
                .put("flashFreq", "80m")
                .put("flashSize", "4MB")
                .put("files", files))
        }
        val manifest = JSONObject().put("profiles", profiles)
        if (includeSeed) {
            val seed = ByteArray(128) { (it % 251).toByte() }.apply { "BYDSEED1".toByteArray().copyInto(this) }
            File(dir, "bydseed.bin").writeBytes(seed)
            manifest.put("seed", JSONObject()
                .put("path", "bydseed.bin")
                .put("offset", "0x350000")
                .put("size", seed.size)
                .put("sha256", sha256Hex(seed)))
        }
        File(dir, "manifest.json").writeText(manifest.toString(2))
    }

    private fun buildZipFromDir(dir: File, prefix: String): ByteArray = ByteArrayOutputStream().use { bos ->
        ZipOutputStream(bos).use { zos ->
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(dir).path.replace('\\', '/')
                zos.putNextEntry(ZipEntry(prefix + rel))
                zos.write(f.readBytes())
                zos.closeEntry()
            }
        }
        bos.toByteArray()
    }

    private fun makeFakeEsp32Image(
        chipId: Int,
        mode: Int,
        sizeFreq: Int,
        hashAppended: Boolean,
        payloadLen: Int = 128
    ): ByteArray {
        val total = 24 + payloadLen + (if (hashAppended) 32 else 0)
        val out = ByteArray(total) { ((it * 13 + 7) and 0xFF).toByte() }
        out[0] = 0xE9.toByte()
        out[1] = 1
        out[2] = mode.toByte()
        out[3] = sizeFreq.toByte()
        out[12] = (chipId and 0xFF).toByte()
        out[13] = ((chipId ushr 8) and 0xFF).toByte()
        out[23] = if (hashAppended) 1 else 0
        if (hashAppended) {
            val sha = MessageDigest.getInstance("SHA-256").digest(out.copyOf(total - 32))
            System.arraycopy(sha, 0, out, total - 32, 32)
        }
        return out
    }

    private inline fun <reified T : Throwable> expect(contains: String? = null, block: () -> Unit): T {
        try {
            block()
        } catch (err: Throwable) {
            if (err is T) {
                if (contains != null) {
                    check(err.message.orEmpty().contains(contains)) {
                        "Expected message containing '$contains', got '${err.message}'"
                    }
                }
                return err
            }
            throw err
        }
        error("Expected ${T::class.simpleName}")
    }

    private class FakeClock {
        var now: Long = 100_000L
        fun advance(ms: Long) {
            now += ms
        }
    }

    private class FakeLineSerial(
        override val descriptor: UsbDeviceDescriptor,
        private val clock: FakeClock,
        private val script: (String) -> String
    ) : SerialConnection {
        private var currentBaud: Int = 115200
        override val baudRate: Int get() = currentBaud
        private val rx = ArrayDeque<Byte>()

        override fun setBaudRate(baudRate: Int) { currentBaud = baudRate }
        override fun setDtrRts(dtr: Boolean, rts: Boolean) = Unit
        override fun purgeInput() { rx.clear() }
        override fun close() = Unit

        override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
            val cmd = String(data, offset, length, Charsets.UTF_8)
            val reply = script(cmd).toByteArray(Charsets.UTF_8)
            for (b in reply) rx.addLast(b)
        }

        override fun read(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            if (rx.isEmpty()) {
                clock.advance(timeoutMs.toLong())
                return 0
            }
            val n = minOf(length, rx.size, 11)
            for (i in 0 until n) dest[offset + i] = rx.removeFirst()
            return n
        }
    }

    /**
     * Byte-accurate mock of ESP32-C3 / ESP32-S3 ROM bootloader & uploaded Flasher Stub,
     * decoding SLIP requests, inflating zlib compressed flash streams into virtual flash,
     * and computing real MD5 digests.
     */
    private class FakeEsp32Target(
        private val chip: EspChipTarget,
        private val macBytes: ByteArray,
        override val descriptor: UsbDeviceDescriptor,
        private val clock: FakeClock,
        private val corruptMd5: Boolean = false,
        alreadyRunningStub: Boolean = false
    ) : SerialConnection {
        private var currentBaud: Int = 115200
        override val baudRate: Int get() = currentBaud
        var stubRunning: Boolean = alreadyRunningStub
        var wdtDisabled: Boolean = false
        var s3Option1Cleared: Boolean = false
        val dtrRtsLog = ArrayList<Pair<Boolean, Boolean>>()
        var spiAttachArgLen: Int = 0
        var md5Checks: Int = 0
        val erasedRegions = ArrayList<Pair<Int, Int>>()
        val flashMemory = ByteArray(512 * 1024) { 0xFF.toByte() }

        private val rxQueue = ArrayDeque<Byte>()
        private val txAccum = ByteArrayOutputStream()
        private var inFrame = false
        private var escaping = false
        private var lastDtr = false
        private var lastRts = false

        private var activeDeflOffset = 0
        private var activeDeflUncompSize = 0
        private val activeDeflStream = ByteArrayOutputStream()
        private var expectedSeq = 0

        override fun setBaudRate(baudRate: Int) { currentBaud = baudRate }
        override fun purgeInput() { rxQueue.clear() }
        override fun close() = Unit

        override fun setDtrRts(dtr: Boolean, rts: Boolean) {
            dtrRtsLog.add(dtr to rts)
        }

        override fun write(data: ByteArray, offset: Int, length: Int, timeoutMs: Int) {
            for (i in offset until offset + length) {
                val b = data[i].toInt() and 0xFF
                if (!inFrame) {
                    if (b == Esp32Flasher.SLIP_END) {
                        inFrame = true
                        escaping = false
                        txAccum.reset()
                    }
                    continue
                }
                if (escaping) {
                    escaping = false
                    when (b) {
                        Esp32Flasher.SLIP_ESC_END -> txAccum.write(Esp32Flasher.SLIP_END)
                        Esp32Flasher.SLIP_ESC_ESC -> txAccum.write(Esp32Flasher.SLIP_ESC)
                        else -> error("Invalid SLIP escape")
                    }
                } else {
                    when (b) {
                        Esp32Flasher.SLIP_END -> {
                            if (txAccum.size() > 0) {
                                handleRequest(txAccum.toByteArray())
                                txAccum.reset()
                            }
                            inFrame = false
                        }
                        Esp32Flasher.SLIP_ESC -> escaping = true
                        else -> txAccum.write(b)
                    }
                }
            }
        }

        override fun read(dest: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
            if (rxQueue.isEmpty()) {
                clock.advance(timeoutMs.toLong())
                return 0
            }
            val n = minOf(length, rxQueue.size, 64)
            for (i in 0 until n) dest[offset + i] = rxQueue.removeFirst()
            return n
        }

        private fun handleRequest(frame: ByteArray) {
            check(frame.size >= 8 && frame[0].toInt() == 0x00)
            val op = frame[1].toInt() and 0xFF
            val size = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
            val chk = Esp32Flasher.readLe32(frame, 4)
            val payload = frame.copyOfRange(8, 8 + size)

            when (op) {
                Esp32Flasher.CMD_SYNC -> {
                    val count = if (stubRunning) 1 else 8
                    val value = if (stubRunning) 0 else 0x07071220
                    repeat(count) { enqueueResp(op, value, ByteArray(0)) }
                }
                Esp32Flasher.CMD_GET_SECURITY_INFO -> {
                    if (stubRunning) {
                        // Stub does not support GET_SECURITY_INFO
                        enqueueError(op, 0x05)
                    } else {
                        val info = ByteArray(20)
                        Esp32Flasher.writeLe32(info, 0, 0) // flags (secure_download=0)
                        Esp32Flasher.writeLe32(info, 12, chip.imageChipId)
                        Esp32Flasher.writeLe32(info, 16, 3) // non-zero ECO/API version!
                        enqueueResp(op, 0, info)
                    }
                }
                Esp32Flasher.CMD_READ_REG -> {
                    val addr = Esp32Flasher.readLe32(payload, 0)
                    val value = when (addr) {
                        0x40001000 -> chip.magicValues.first()
                        chip.macEfuseReg ->
                            ((macBytes[2].toInt() and 0xFF) shl 24) or
                                ((macBytes[3].toInt() and 0xFF) shl 16) or
                                ((macBytes[4].toInt() and 0xFF) shl 8) or
                                (macBytes[5].toInt() and 0xFF)
                        chip.macEfuseReg + 4 ->
                            ((macBytes[0].toInt() and 0xFF) shl 8) or (macBytes[1].toInt() and 0xFF)
                        chip.rtcSwdConfReg -> 0x00000001
                        else -> 0
                    }
                    enqueueResp(op, value, ByteArray(0))
                }
                Esp32Flasher.CMD_WRITE_REG -> {
                    val addr = Esp32Flasher.readLe32(payload, 0)
                    val value = Esp32Flasher.readLe32(payload, 4)
                    if (addr == chip.rtcWdtConfig0Reg && value == 0) wdtDisabled = true
                    if (chip.rtcOption1Reg != null && addr == chip.rtcOption1Reg && value == 0) {
                        s3Option1Cleared = true
                    }
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_MEM_BEGIN -> {
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_MEM_DATA -> {
                    val dataBytes = payload.copyOfRange(16, payload.size)
                    check(Esp32Flasher.xorChecksum(dataBytes) == chk) { "MEM_DATA checksum mismatch" }
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_MEM_END -> {
                    enqueueResp(op, 0, ByteArray(0))
                    stubRunning = true
                    enqueueRawSlip("OHAI".toByteArray(Charsets.US_ASCII))
                }
                Esp32Flasher.CMD_SPI_ATTACH -> {
                    spiAttachArgLen = payload.size
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_SPI_SET_PARAMS -> {
                    check(payload.size == 24)
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_CHANGE_BAUDRATE -> {
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_ERASE_REGION -> {
                    check(stubRunning)
                    val off = Esp32Flasher.readLe32(payload, 0)
                    val len = Esp32Flasher.readLe32(payload, 4)
                    erasedRegions.add(off to len)
                    for (i in off until off + len) flashMemory[i] = 0xFF.toByte()
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_FLASH_DEFL_BEGIN -> {
                    check(payload.size == 20) { "Expected 5-word FLASH_DEFL_BEGIN for C3/S3" }
                    activeDeflUncompSize = Esp32Flasher.readLe32(payload, 0)
                    activeDeflOffset = Esp32Flasher.readLe32(payload, 12)
                    activeDeflStream.reset()
                    expectedSeq = 0
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_FLASH_DEFL_DATA -> {
                    val len = Esp32Flasher.readLe32(payload, 0)
                    val seq = Esp32Flasher.readLe32(payload, 4)
                    check(seq == expectedSeq++) { "Out-of-order FLASH_DEFL_DATA seq" }
                    val chunk = payload.copyOfRange(16, 16 + len)
                    check(Esp32Flasher.xorChecksum(chunk) == chk) { "FLASH_DEFL_DATA checksum mismatch" }
                    activeDeflStream.write(chunk)
                    // Flush decompressed bytes when inflater finishes
                    tryInflateToFlash()
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_FLASH_DEFL_END -> {
                    enqueueResp(op, 0, ByteArray(0))
                }
                Esp32Flasher.CMD_SPI_FLASH_MD5 -> {
                    val addr = Esp32Flasher.readLe32(payload, 0)
                    val len = Esp32Flasher.readLe32(payload, 4)
                    val slice = flashMemory.copyOfRange(addr, addr + len)
                    val md5 = MessageDigest.getInstance("MD5").digest(slice)
                    if (corruptMd5) md5[0] = (md5[0].toInt() xor 0xFF).toByte()
                    md5Checks++
                    val respData = if (stubRunning) {
                        md5
                    } else {
                        md5.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }.toByteArray(Charsets.US_ASCII)
                    }
                    enqueueResp(op, 0, respData)
                }
                else -> enqueueError(op, 0x05)
            }
        }

        private fun tryInflateToFlash() {
            val compressed = activeDeflStream.toByteArray()
            val inflater = Inflater()
            try {
                inflater.setInput(compressed)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    if (n == 0) break
                    out.write(buf, 0, n)
                }
                if (inflater.finished()) {
                    val raw = out.toByteArray()
                    System.arraycopy(raw, 0, flashMemory, activeDeflOffset, raw.size)
                }
            } catch (_: Throwable) {
                // Incomplete stream until final block arrives
            } finally {
                inflater.end()
            }
        }

        private fun enqueueResp(op: Int, value: Int, data: ByteArray) {
            val statusLen = if (stubRunning) 2 else 4
            val bodyLen = data.size + statusLen
            val frame = ByteArray(8 + bodyLen)
            frame[0] = 0x01
            frame[1] = op.toByte()
            frame[2] = (bodyLen and 0xFF).toByte()
            frame[3] = ((bodyLen ushr 8) and 0xFF).toByte()
            Esp32Flasher.writeLe32(frame, 4, value)
            System.arraycopy(data, 0, frame, 8, data.size)
            enqueueRawSlip(frame)
        }

        private fun enqueueError(op: Int, errCode: Int) {
            val frame = ByteArray(10)
            frame[0] = 0x01
            frame[1] = op.toByte()
            frame[2] = 2
            frame[8] = 1
            frame[9] = errCode.toByte()
            enqueueRawSlip(frame)
        }

        private fun enqueueRawSlip(raw: ByteArray) {
            for (b in Esp32Flasher.encodeSlip(raw)) rxQueue.addLast(b)
        }
    }
}
