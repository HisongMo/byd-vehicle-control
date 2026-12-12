# 比亚迪无感控车套件 v2.0

可从 [GitHub Releases](https://github.com/Ling-G/byd-vehicle-control/releases) 直接下载 `QCBY-ESP32-Flasher.exe` 和 `vehicle-control.apk`。请使用同一版本的 SHA256SUMS.txt 校验文件。

公开版 4G 固件的 CONFIG_QCBY_GATEWAY_URL 默认为 https://gateway.example.com/byd（占位地址）。使用 4G 兜底前，请在 ESP-IDF menuconfig 的 QCBY board application 中设置自建网关的 HTTPS 地址（末尾不加斜杠），重新编译并刷入固件。纯蓝牙版无需配置网关。

## 零门槛上手流程

准备 Windows 10/11 x64 电脑、USB 数据线和装有比亚迪官方 App 的手机。**Android 和 iOS 都能扫电脑屏幕上的码，无需另装手机助手。**

1. **连接开发板。** 双击单文件 `QCBY-ESP32-Flasher.exe`，在浏览器向导中连接原生 USB 接口，自动识别 ESP32-C3 或 ESP32-S3。
2. **一键刷入。** 三选一，C3 带 ML307A 选 `c3-4g-ble`，裸 C3 选 `c3-bleonly`，裸 S3 选 `s3-bleonly`。保留默认勾选的共享种子表 `bydseed.bin`。默认保留 NVS 配置。
3. **通过 USB 配网。** 选择 2.4 GHz Wi-Fi 并写入，电脑无需切换热点。已联网可点「直接扫码写入老钥匙 →」。
4. **查看管理信息。** 联网后向导显示局域网管理地址、用户名 `admin`、局域网访问口令和板载热点 `QCBY-XXXXXX` 的名称与密码，并尝试自动打开管理后台。
5. **扫码写入并验证。** 让电脑能访问开发板和互联网。回到向导生成 BYD Watch 授权二维码，用比亚迪官方 App 扫码确认。核对自动回填的车机 MAC、车主手机号和 28 位十六进制蓝牙密码，点击「一键写入开发板并验证」。助手会按需补传种子表，回读就绪状态并核对车机 MAC。

已配好网络的板子可从第 1 步直达第 5 步。详见[刷机助手指南](pc-flasher/README.md)。公开仓库为 [Ling-G/byd-vehicle-control](https://github.com/Ling-G/byd-vehicle-control)。

## 四个模块

| 模块 | 用途 |
| --- | --- |
| [pc-flasher/](pc-flasher/) | v1.1.0 Windows x64 单文件助手。内置三套固件、共享种子表、USB 配网及基于 Unicorn 的 ARM64 Watch 扫码与 ESP32 写入功能。运行免装 Python 和 ESP-IDF。 |
| [app/](app/) | 可选的「车控配网助手」2.0.0，支持 Android 8.0+。提供 Watch 扫码授权，使用 AndroidKeyStore 管理密钥，以 AES-GCM 加密本地缓存，内置 `bydseed.bin` 并支持一键写入。仅声明 `android.permission.INTERNET`，无定位、蓝牙或后台服务权限。 |
| [firmware/pppos-probe/](firmware/pppos-probe/README.md) | 三种板型均支持 BYD Legacy 老钥匙 BLE 直控、远距预连和 USB 配网。BOOT 控制 Wi-Fi，C3 用 GPIO9，S3 用 GPIO0。4 MB 双槽 Web OTA 保留 NVS 和 `smsdata` 种子表。仅 ML307A 版支持 4G 兜底。 |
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
