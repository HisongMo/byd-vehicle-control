# 比亚迪无感控车套件 v2.2

可从 [GitHub Releases](https://github.com/Ling-G/byd-vehicle-control/releases) 直接下载 `vehicle-control.apk`（安卓手机 OTG 一体化刷机 + 配网 + 写钥匙）、`QCBY-ESP32-Flasher.exe`（Windows 单文件刷机助手）和独立网页 OTA 升级包（`ota-*-v2.2.2.bin`）。请使用同一版本的 `SHA256SUMS.txt` 校验文件。

公开版 4G 固件的 `CONFIG_QCBY_GATEWAY_URL` 默认为 `https://gateway.example.com/byd`（占位地址）。使用 4G 兜底前，请在 ESP-IDF menuconfig 的 `QCBY board application` 中设置自建网关的 HTTPS 地址（末尾不加斜杠），重新编译并刷入固件。纯蓝牙版无需配置网关。

## v2.2 核心特性
- **首页「解锁组合自动测试」（最多 8 组）+ 息屏 HID 快连优化（v2.2.2 新增）**：网页后台首页支持依次自动实测 `老钥匙/新钥匙 × 公开/随机 × 主解锁(0x05)/备解锁(0x06)` 全部可用组合（未配置钥匙自动跳过、测试期间不改原配置），测完一键应用生效钥匙、地址类型与默认解锁码；同时将 HID 后台回连广播提速至 `152.5–211.25 ms`（`HID Flags=0x03`），大幅改善小米 HyperOS 2 / iPhone 息屏走近回连体验。
- **彻底告别 `bydseed.bin`（无种子表老钥匙算法内置）**：固件端通过内置 16 位 DH 模幂与 CRC-32 实时派生老钥匙会话密钥（全 65,536 项 100% 字节一致验证，实车实测通过），不再需要刷写、上传或携带 256 KB 的 `bydseed.bin`；保持 `partitions.csv` 布局不变，旧版板子可直接通过网页 OTA 无损升级。
- **安卓手机 USB OTG 一键刷机与配网（免电脑）**：一体化 `vehicle-control.apk` 内置三套最新无种子表固件（`c3-4g-ble`、`c3-bleonly`、`s3-bleonly`），支持 Type-C / OTG 直连 ESP32-C3/S3 自动识别芯片、高速 Stub 刷写、MD5 校验、标准 4 分区 ZIP 导入、USB 串口配网及双 Type-C 接口切换提示与一键重连（实机验证小米手机直刷 ESP32-S3 + USB 配网通过）。
- **安卓端 & PC 端双端支持新钥匙（DK）与老钥匙（Legacy）**：Watch 扫码授权自动识别老钥匙与新钥匙（DK），安卓端本地通过 `AndroidKeyStore` AES-GCM 加密缓存，支持一键推送开发板及「仅测新钥匙鉴权（不控车）」自检。
- **延续 v2.1 全套实车稳定能力**：纯蓝牙自动锁车扩展（锁车前自动熄火 `0x08` + 锁车后自动关车窗 `0x0C`，单连接顺序执行）、车旁失联兜底自动锁车（8～300 秒可调）、蓝牙最多 4 台多设备绑定（兼容安卓与 iPhone HID `0x1812` IRK 配对，OR 解锁 / AND 锁车防车内留人误锁）。

## 两种零门槛上手方式

### 方式一：纯安卓手机 OTG（无需电脑）
准备 Android 8.0+ 手机、支持数据传输的 Type-C / OTG 数据线、ESP32-C3 或 ESP32-S3 开发板，以及装有比亚迪官方 App 的手机：
1. 安装 `vehicle-control.apk`，在「USB 刷机与配网」页插入开发板（**双 Type-C 口的 ESP32-S3 建议优先插标有 `USB` 的原生接口**），点击「检测芯片」。
2. 选择对应内置固件方案一键刷入并自动 MD5 校验（默认保留旧配置 NVS）。
3. 刷完重启后通过 USB 选择 2.4 GHz Wi-Fi 配网（如前面刷机插在 `UART/COM` 口，按页面提示换插到标有 `USB` 的 Type-C 口再点「重新连接 USB」即可）。
4. 切换到「扫码写钥匙」页，生成比亚迪 Watch 授权二维码并用比亚迪官方 App 扫码，自动识别老钥匙或新钥匙并一键推送到开发板。

### 方式二：Windows 电脑助手（兼容 Android / iOS 手机）
准备 Windows 10/11 x64 电脑、USB 数据线和装有比亚迪官方 App 的手机（**Android 和 iOS 都能直接扫电脑屏幕上的二维码**）：
1. 双击单文件 `QCBY-ESP32-Flasher.exe`，连接开发板原生 USB 接口并识别 ESP32-C3 或 ESP32-S3。
2. 选择方案（`c3-4g-ble` / `c3-bleonly` / `s3-bleonly`）一键刷入（无需 `bydseed.bin`，默认保留 NVS；已有 `v2.0.x`/`v2.1.x` 板子也可直接在网页后台上传 `ota-*-v2.2.2.bin` 完成 OTA 升级）。
3. 通过 USB 写入 2.4 GHz Wi-Fi 并查看局域网管理后台地址、用户名 `admin`、局域网访问口令与板载热点 `QCBY-XXXXXX` 密码。
4. 在第 5 步生成 BYD Watch 授权二维码，用比亚迪官方 App 扫码，自动识别老钥匙（Legacy）或新钥匙（DK）并一键写入开发板。

已配好网络的板子可从第 1 步直达写钥匙步骤。绑定 iPhone 时请在后台「蓝牙」页点击 **开启配对模式**，再到 iPhone「设置 → 蓝牙」中点击 `QCBY-Key-XXXXXX` 配对。详见[刷机助手指南](pc-flasher/README.md)。公开仓库为 [Ling-G/byd-vehicle-control](https://github.com/Ling-G/byd-vehicle-control)。

## 四个模块

| 模块 | 用途 |
| --- | --- |
| [app/](app/) | 「车控配网助手」`v2.2.2`（Android 8.0+）。支持 USB OTG 直刷 ESP32-C3/S3（内置 3 套无种子表固件 + 标准 4 分区 ZIP 导入）、USB 串口配网，以及 Watch 扫码自动识别老钥匙（Legacy）/ 新钥匙（DK）、AndroidKeyStore AES-GCM 本地加密缓存与一键推送。仅声明 `android.permission.INTERNET`（USB Host 为可选硬件特性）。 |
| [pc-flasher/](pc-flasher/) | Windows x64 单文件刷机助手 `v2.2.2`。内置 3 套无种子表固件（12 个分区镜像）、USB 配网及基于 Unicorn 的 ARM64 Watch 扫码（自动识别老钥匙/新钥匙 DK）与 ESP32 写入功能。运行免装 Python 和 ESP-IDF。 |
| [firmware/pppos-probe/](firmware/pppos-probe/README.md) | 三种板型均内置无种子表 BYD Legacy + DK 双协议蓝牙直控、远距预连、纯蓝牙自动熄火/关窗、车旁失联兜底锁车、最多 4 台多设备绑定、iOS HID `0x1812` 配对和 USB 配网。BOOT 控制 Wi-Fi，C3 用 GPIO9，S3 用 GPIO0。4 MB 双槽 Web OTA 保持既有分区布局并保留 NVS。仅 ML307A 版支持 4G 兜底。 |
| [gateway/](gateway/) | Java 17 独立 4G 兜底网关。源码和资源均在 `gateway/src/main/`，构建不依赖 Android 工程。 |

USB 配网使用 `QCBY_HELLO`、`QCBY_WIFI_SCAN`、`QCBY_WIFI_SET` 和 `QCBY_NET_INFO`。纯 BLE 版仍有 Wi-Fi 管理页，无需部署网关。

## 从源码构建

以下 PowerShell 命令均从仓库根目录执行。仅使用成品 APK / EXE 可跳过本节。

### Android 与网关

设置 `JAVA_HOME` 指向 JDK 17。Android 还需 SDK Platform 36、Build-Tools 36.1.0 和 Kotlin 2.0.21。脚本默认从 Gradle 缓存查找编译器，另备编译器及运行库时可用 `-KotlinLib` 指定目录；传入 `-FirmwareBundles` 可将三套无种子表固件一并内置到 APK 中：

```powershell
# 仅构建应用（刷机时可通过系统文件选择器导入固件 ZIP）
.\build-apk.ps1 -JavaHome $env:JAVA_HOME

# 构建内置三套无种子表固件的一体化 APK
.\build-apk.ps1 -JavaHome $env:JAVA_HOME -FirmwareBundles .\pc-flasher\firmware-bundles

# 构建独立 4G 兜底网关
.\gradlew.bat -p gateway gatewayJar
```

产物分别为 `app/build/outputs/apk/debug/vehicle-control.apk` 和 `gateway/build/libs/qcby-gateway.jar`。

### 固件

在 ESP-IDF 5.5.6 环境中按板型选择一条命令。三套配置使用独立构建目录。

```powershell
# c3-4g-ble
idf.py -C firmware/pppos-probe -B build/vehicle-status -D IDF_TARGET=esp32c3 -D SDKCONFIG=sdkconfig.status -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults" build

# c3-bleonly
idf.py -C firmware/pppos-probe -B build/vehicle-ble-c3 -D IDF_TARGET=esp32c3 -D SDKCONFIG=sdkconfig.ble-c3 -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults;sdkconfig.bleonly.defaults" build

# s3-bleonly
idf.py -C firmware/pppos-probe -B build/vehicle-ble-s3 -D IDF_TARGET=esp32s3 -D SDKCONFIG=sdkconfig.ble-s3 -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults;sdkconfig.bleonly.defaults" build
```

### Windows 刷机助手

使用 Python 3.13 x64 和已准备好的 `pc-flasher/firmware-bundles/`（12 个无种子表镜像 + `manifest.json`）。打包前如有固件更新，先同步镜像和清单。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\pc-flasher\build_exe.ps1
.\pc-flasher\dist\QCBY-ESP32-Flasher.exe --self-check
```

## 使用边界与许可

仅为本人有权管理的车辆配网。请在可信网络操作，勿公开串口输出、授权二维码或带凭据的截图。首次上车请在现场确认锁车与解锁结果。

比亚迪账号协议及 WBSK 实现沿用 `byd-android`，见 [MIT 许可声明](gateway/src/main/resources/META-INF/licenses/byd-android-MIT.txt)。
