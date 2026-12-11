# 车控助手（比亚迪无感控车套件）

本仓库包含 Android 客户端、ESP32-C3 / ESP32-S3 车载固件和自托管 Java 网关。Android App 可以直连比亚迪车云。车载固件优先经老钥匙 BLE 直连车机，并可在符合条件时通过 4G 和网关兜底。

| 目录 | 功能 |
| --- | --- |
| `app/` | Android 8.0+ 原生客户端。支持登录、选车、查看车况、门窗提醒、手动云控和手机端 BLE 靠近解锁／远离锁车。 |
| `firmware/pppos-probe/` | 支持 ESP32-C3 + ML307A 完整版和 C3 / S3 裸板纯蓝牙版。提供老钥匙 BLE、远距预连、靠近解锁／远离锁车、BOOT 键 Wi-Fi 开关和双槽网页 OTA。 |
| `gateway/` | Java 17 自托管网关。通过 HTTPS 接收开发板的查询与控车请求，并转发到比亚迪车云。 |

**仓库说明**。完整构建版包含协议静态表、`wbsk.properties`、ARM 原生 `libwbsk_crypto_tool.so` 和通用 `bydseed.bin`，仅供个人学习研究与自用。请在各客户端的运行环境中配置自己的账号、车辆、网关令牌和 Wi-Fi 凭据。

## Android App

在「设置 → 账号设置」登录并选择车辆。操作 PIN 使用官方比亚迪 App 中设置的六位 PIN。授权账号可开启「授权账号登录」。在「蓝牙」绑定车辆后，可在「自动化设置」配置靠近和远离阈值。

「老钥匙扫码配网」由 `LegacyKeyActivity` 和 `WatchQrManager` 提供。客户端生成比亚迪 Watch 授权二维码，由车主使用官方比亚迪 App 扫码确认。返回的老钥匙信息可回填到表单。若授权响应未提供车主手机号，请手动补填。兼容性取决于车辆和账号是否支持老钥匙 BLE。

老钥匙缓存和保存的 LAN 口令使用 AndroidKeyStore 管理的 AES-GCM 密钥加密。可连接开发板热点 `192.168.4.1`，或输入路由器分配的开发板 IPv4 和 LAN 口令。在「一键写入并验证」中，App 检测板端状态，在缺少种子表时上传内置的通用 `bydseed.bin`，再写入配置并确认板端就绪。

### 构建 APK

在 Windows 安装 JDK 17、Android SDK Platform 36 和 Build Tools 36.1.0。脚本默认从 `ANDROID_HOME` 或当前用户的默认 SDK 目录读取 SDK。Gradle 包装器的发行包包含 Kotlin 2.0.21 编译器。首次构建可先运行 `gradlew.bat --version` 初始化缓存，或给脚本的 `-KotlinLib` 传入包含编译器及运行时 JAR 的目录。以下命令从仓库根目录运行。

```powershell
.\gradlew.bat --version
powershell -ExecutionPolicy Bypass -File .\build-apk.ps1 -JavaHome $env:JAVA_HOME
```

将 `JAVA_HOME` 指向 JDK 17，或在 `-JavaHome` 中填写实际安装目录。SDK 位于其他位置时可传 `-AndroidSdk`。产物为 `app/build/outputs/apk/debug/vehicle-control.apk`，签名使用构建时生成的调试密钥。覆盖安装需要沿用同一签名密钥。

## ESP32-C3 / ESP32-S3 固件

开发板可与手机通过系统蓝牙配对，并识别已配对手机的随机地址。检测到绑定设备的远距信号时，固件预连并鉴权车机。靠近触发时可复用连接。ESP32-C3 + ML307A 完整版默认走 BLE 优先和 4G 兜底。C3 / S3 裸板纯蓝牙版支持 BLE 直连、App 老钥匙配网、Wi-Fi 管理和网页 OTA。当 BLE 指令已发出但结果未知时，固件结束本次操作。BOOT 键切换板载 Wi-Fi（C3 默认 GPIO9，S3 默认 GPIO0）。网页 OTA 写入备用应用槽，保留 NVS 和种子表。

### 构建固件

在已激活的 ESP-IDF 5.5.6 环境中，从仓库根目录运行。

**ESP32-C3 + ML307A 完整版（蓝牙优先 + 4G 兜底，BOOT=GPIO9）**

```sh
idf.py -C firmware/pppos-probe -B build/vehicle-status -D IDF_TARGET=esp32c3 -D SDKCONFIG=sdkconfig.status -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults" build
```

**纯 ESP32-C3（无 4G 裸板，Flash ≥ 4 MB，BOOT=GPIO9）**

```sh
idf.py -C firmware/pppos-probe -B build/vehicle-ble-c3 -D IDF_TARGET=esp32c3 -D SDKCONFIG=sdkconfig.ble-c3 -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults;sdkconfig.bleonly.defaults" build
```

**纯 ESP32-S3（无 4G 裸板，Flash ≥ 4 MB，BOOT=GPIO0）**

```sh
idf.py -C firmware/pppos-probe -B build/vehicle-ble-s3 -D IDF_TARGET=esp32s3 -D SDKCONFIG=sdkconfig.ble-s3 -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults;sdkconfig.bleonly.defaults" build
```

各构建的 `-B` 目录包含应用镜像 `qcby-pppos-probe.bin`。完整版的 4G 车况查询和控车需要自托管网关。通过同一构建命令的 `menuconfig` 目标，在「QCBY board application → Gateway HTTPS base URL」填入自己的 HTTPS 入口，再运行 `build`。板端令牌从管理页配置。接线、构建配置和 OTA 操作见固件文档。[固件 README](firmware/pppos-probe/README.md)

## 自托管 Gateway

网关复用 App 的比亚迪账号和控车协议。车辆静止检查、UUID 幂等、结果回查和账号保活在服务端完成。Java 17 和 Gradle 包装器即可从根目录构建。Windows 可将 `sh ./gradlew` 换为 `.\gradlew.bat`。

```sh
sh ./gradlew -p gateway gatewayJar
```

产物 `gateway/build/libs/qcby-gateway.jar` 包含运行所需的 Java 依赖。`gatewayBundle` 可将 JAR 与本 README 打包成 `gateway/build/distributions/qcby-gateway-linux.tar.gz`。

在 Linux 主机上设置 `GATEWAY_ADMIN_PASSWORD`，使用独立的 16–256 字符密码。将 `GATEWAY_STATE_DIR` 指向仅网关运行账户可访问的持久目录，然后启动服务。

```sh
java -jar gateway/build/libs/qcby-gateway.jar
```

在另一个终端检查网关进程。

```sh
curl -fsS http://127.0.0.1:8080/healthz
```

默认监听 `127.0.0.1:8080`。通过 HTTPS 反向代理暴露 `/admin/` 和 `/v1/`。若采用 `/byd` 作为外部前缀，代理应在转发前移除此前缀，固件中的网关 URL 则需包含该前缀。登录后台配置 BYD 账号、操作 PIN 和车辆，生成设备令牌后在开发板管理页录入。

## 第三方代码

比亚迪账号协议与 WBSK 实现源自 `byd-android`。许可声明见 [byd-android MIT 许可](app/src/main/assets/licenses/byd-android-MIT.txt)。
