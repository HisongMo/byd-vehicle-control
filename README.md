# 比亚迪无感控车套件 v2.1

可从 [GitHub Releases](https://github.com/Ling-G/byd-vehicle-control/releases) 直接下载 `QCBY-ESP32-Flasher.exe`、独立网页 OTA 升级包（`ota-*-v2.1.0.bin`）和 `vehicle-control.apk`。请使用同一版本的 `SHA256SUMS.txt` 校验文件。

公开版 4G 固件的 `CONFIG_QCBY_GATEWAY_URL` 默认为 `https://gateway.example.com/byd`（占位地址）。使用 4G 兜底前，请在 ESP-IDF menuconfig 的 `QCBY board application` 中设置自建网关的 HTTPS 地址（末尾不加斜杠），重新编译并刷入固件。纯蓝牙版无需配置网关。

## v2.1 核心特性
- **老钥匙（Legacy）+ 新钥匙（DK）双协议共存**：同一份固件同时内置两套蓝牙直连协议；PC 刷机向导第 5 步扫码自动识别钥匙类型（新钥匙无需 `bydseed.bin`，并提供「仅测鉴权不控车」安全自检与脱敏诊断信息；*新钥匙实车兼容性仍在持续收集车友反馈*）。
- **纯蓝牙自动锁车扩展（熄火 + 关车窗）**：远离自动锁车可选开启「锁车前自动熄火（默认 `0x08`，宋PLUS DM-i 实车验证整车下电，备选 `0x09`）」与「锁车后自动关车窗（默认 `0x0C`，需熄火后生效，备选 `0x0B`）」，单连接顺序执行 `熄火 → 锁车 → 关车窗`，均默认关闭，后台提供车旁手动实测按钮与断电持久日志。
- **车旁失联兜底自动锁车**：确认人在车旁（`NEAR`）后彻底断连满「信号丢失超时」（8～300 秒可调）也会兜底触发自动锁车，彻底避免高灵敏度阈值或遮挡断连导致的漏锁。
- **蓝牙多设备绑定（最多 4 台）**：支持最多 4 台手机/设备同时绑定（兼容安卓与 iPhone HID `0x1812` IRK 配对，老绑定无损自动迁移）；任意一台靠近即解锁，必须**所有在车设备全部离开**才自动锁车，防止车内留人误锁误熄火。

## 零门槛上手流程

准备 Windows 10/11 x64 电脑、USB 数据线和装有比亚迪官方 App 的手机。**Android 和 iOS 都能扫电脑屏幕上的码，无需另装手机助手。**

1. **连接开发板。** 双击单文件 `QCBY-ESP32-Flasher.exe`，在浏览器向导中连接原生 USB 接口，自动识别 ESP32-C3 或 ESP32-S3。
2. **一键刷入。** 三选一，C3 带 ML307A 选 `c3-4g-ble`，裸 C3 选 `c3-bleonly`，裸 S3 选 `s3-bleonly`。保留默认勾选的共享种子表 `bydseed.bin`。默认保留 NVS 配置。（已有 `v2.0.x` 板子也可直接到网页后台上传对应 `ota-*.bin` 完成 OTA 升级。）
3. **通过 USB 配网。** 选择 2.4 GHz Wi-Fi 并写入，电脑无需切换热点。已联网可点「直接扫码写入钥匙 →」。
4. **查看管理信息。** 联网后向导显示局域网管理地址、用户名 `admin`、局域网访问口令和板载热点 `QCBY-XXXXXX` 的名称与密码，并尝试自动打开管理后台。
5. **扫码写入并验证。** 让电脑能访问开发板和互联网。回到向导生成 BYD Watch 授权二维码，用比亚迪官方 App 扫码确认。向导会自动识别 **老钥匙（Legacy）** 或 **新钥匙（DK）** 并一键写入开发板（老钥匙按需补传 `bydseed.bin`，新钥匙自动跳过种子表）。

已配好网络的板子可从第 1 步直达第 5 步。绑定 iPhone 时请在后台「蓝牙」页点击 **开启配对模式**，再到 iPhone「设置 → 蓝牙」中点击 `QCBY-Key-XXXXXX` 配对。详见[刷机助手指南](pc-flasher/README.md)。公开仓库为 [Ling-G/byd-vehicle-control](https://github.com/Ling-G/byd-vehicle-control)。

## 四个模块

| 模块 | 用途 |
| --- | --- |
| [pc-flasher/](pc-flasher/) | Windows x64 单文件助手。内置三套固件、共享种子表、USB 配网及基于 Unicorn 的 ARM64 Watch 扫码（自动识别老钥匙/新钥匙 DK）与 ESP32 写入功能。运行免装 Python 和 ESP-IDF。 |
| [app/](app/) | 可选的「车控配网助手」2.0.0，支持 Android 8.0+。提供 Watch 扫码授权（当前覆盖老钥匙），使用 AndroidKeyStore 管理密钥，以 AES-GCM 加密本地缓存，内置 `bydseed.bin` 并支持一键写入。仅声明 `android.permission.INTERNET`，无定位、蓝牙或后台服务权限。 |
| [firmware/pppos-probe/](firmware/pppos-probe/README.md) | 三种板型均支持 BYD Legacy + DK 双协议蓝牙直控、远距预连、纯蓝牙自动熄火/关窗、车旁失联兜底锁车、最多 4 台多设备绑定、iOS HID `0x1812` 配对和 USB 配网。BOOT 控制 Wi-Fi，C3 用 GPIO9，S3 用 GPIO0。4 MB 双槽 Web OTA 保留 NVS 和 `smsdata` 种子表。仅 ML307A 版支持 4G 兜底。 |
| [gateway/](gateway/) | Java 17 独立 4G 兜底网关。源码和资源均在 `gateway/src/main/`，构建不依赖 Android 工程。 |

USB 配网使用 `QCBY_HELLO`、`QCBY_WIFI_SCAN`、`QCBY_WIFI_SET` 和 `QCBY_NET_INFO`。纯 BLE 版仍有 Wi-Fi 管理页，无需部署网关。

## 从源码构建

以下 PowerShell 命令均从仓库根目录执行。仅使用成品 EXE 可跳过本节。

### Android 与网关

设置 `JAVA_HOME` 指向 JDK 17。Android 还需 SDK Platform 36、Build-Tools 36.1.0 和 Kotlin 2.0.21。脚本默认从 Gradle 缓存查找编译器，另备编译器及运行库时可用 `-KotlinLib` 指定目录。

```powershell
.\build-apk.ps1 -JavaHome $env:JAVA_HOME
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

使用 Python 3.13 x64 和已准备好的 `pc-flasher/firmware-bundles/`。打包前如有固件更新，先同步镜像和清单。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\pc-flasher\build_exe.ps1
.\pc-flasher\dist\QCBY-ESP32-Flasher.exe --self-check
```

## 使用边界与许可

仅为本人有权管理的车辆配网。请在可信网络操作，勿公开串口输出、授权二维码或带凭据的截图。首次上车请在现场确认锁车与解锁结果。

比亚迪账号协议及 WBSK 实现沿用 `byd-android`，见 [MIT 许可声明](gateway/src/main/resources/META-INF/licenses/byd-android-MIT.txt)。
