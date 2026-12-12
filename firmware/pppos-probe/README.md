# ESP32-C3 / ESP32-S3 车控固件

可从 [GitHub Releases](https://github.com/Ling-G/byd-vehicle-control/releases) 直接下载 `QCBY-ESP32-Flasher.exe` 和 `vehicle-control.apk`。请使用同一版本的 SHA256SUMS.txt 校验文件。

公开版 4G 固件的 CONFIG_QCBY_GATEWAY_URL 默认为 https://gateway.example.com/byd（占位地址）。使用 4G 兜底前，请在 ESP-IDF menuconfig 的 QCBY board application 中设置自建网关的 HTTPS 地址（末尾不加斜杠），重新编译并刷入固件。纯蓝牙版无需配置网关。

三种构建都支持 BYD Legacy 老钥匙 BLE 直控、远距预连、USB 配网和 Web OTA。开发板检测到已绑定设备的远距信号后，可提前连接车机并鉴权，靠近触发时复用连接。手机可通过系统蓝牙配对提供靠近与远离信号。

| 方案 | 硬件 | 控车链路 | BOOT |
| --- | --- | --- | --- |
| `c3-4g-ble` | ESP32-C3 + ML307A | BLE 优先，4G 网关兜底 | GPIO9 |
| `c3-bleonly` | ESP32-C3 裸板 | 纯 BLE | GPIO9 |
| `s3-bleonly` | ESP32-S3 裸板 | 纯 BLE | GPIO0 |

完整版使用 UART1 连接 ML307A，TX 为 GPIO3，RX 为 GPIO4，模组使能为 GPIO5。两种裸板构建均保留 Wi-Fi 管理功能。运行中按 BOOT 切换 Wi-Fi，切换成功后保存状态。关闭 Wi-Fi 会同时关闭板载热点与局域网管理入口。

## 构建

在 ESP-IDF 5.5.6 PowerShell 环境中，从仓库根目录按上表顺序选择对应命令。`-B` 指定各自的构建输出目录，由构建工具创建。两种纯 BLE 方案均需最后加载 `sdkconfig.bleonly.defaults`。

```powershell
# c3-4g-ble
idf.py -C firmware/pppos-probe -B build/vehicle-status -D IDF_TARGET=esp32c3 -D SDKCONFIG=sdkconfig.status -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults" build

# c3-bleonly
idf.py -C firmware/pppos-probe -B build/vehicle-ble-c3 -D IDF_TARGET=esp32c3 -D SDKCONFIG=sdkconfig.ble-c3 -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults;sdkconfig.bleonly.defaults" build

# s3-bleonly
idf.py -C firmware/pppos-probe -B build/vehicle-ble-s3 -D IDF_TARGET=esp32s3 -D SDKCONFIG=sdkconfig.ble-s3 -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.status.defaults;sdkconfig.bleonly.defaults" build
```

首次刷写可直接使用 [Windows 刷机助手](../../pc-flasher/README.md)。选择与硬件匹配的方案并保留共享种子表选项。

## USB 串口配网协议

实现见 [main/usb_provision.c](main/usb_provision.c)。接原生 USB Serial/JTAG，主机串口设置为 115200、8N1。每行一条命令，以 LF 结束，兼容 CRLF。读取时按前缀过滤普通日志，`QCBY_RESP ` 后接响应 JSON，`QCBY_EVENT ` 后接异步事件 JSON。

| 命令 | 响应与用途 |
| --- | --- |
| `QCBY_HELLO` | `cmd=hello`，返回 `chip`、`has4g`、当前 `partition`、`hasSeed` 和网络快照。 |
| `QCBY_WIFI_SCAN` | `cmd=wifi_scan`，扫描完成后返回 `aps` 列表，每项含 `ssid`、`rssi`、`auth`。 |
| `QCBY_WIFI_SET <b64_ssid> <b64_pass>` | `cmd=wifi_set`。将 2.4 GHz 网络名和密码分别按 UTF-8 编码后做 Base64，以空格分隔。网络名 1–32 字节，密码 8–63 字节，开放网络的密码参数用 `-`。 |
| `QCBY_NET_INFO` | `cmd=net_info`，读取当前网络快照。可在重连或错过事件后查询。 |

网络快照含 `wifiOn`、`staConnected`、`staSsid`、`ip`、`url`、`apSsid`、`apIp`、`apPassword` 和 `lanCode`。配网协议仅通过本地 USB 返回热点密码和局域网口令。请保护串口访问，Base64 不提供保密性。

- **请求已受理**时，`wifi_set` 返回 `ok=true` 和 `connecting=true`，此时仍需等待入网结果。命令失败时检查 `ok=false` 和 `error`。
- **入网成功**时，`event=lan_ready` 携带 `ip`、`url`、`ssid`、`apSsid`、`apPassword` 和 `lanCode`。在同一局域网打开该 URL，使用 `admin` 和 `lanCode` 登录。连接 `QCBY-XXXXXX` 热点时使用 `apPassword`。
- **入网失败**时，`event=wifi_fail` 给出 `reason`。检查网络与凭据后重试。若未收到事件，可用 `QCBY_NET_INFO` 确认 `staConnected` 和 `url`。

带 ML307A 的完整版兼容原有 `TOKEN` 串口命令，由 4G 控制台处理。请勿保存或分享含凭据的串口记录。

## 4 MB Flash 分区与 Web OTA

[partitions.csv](partitions.csv) 使用以下布局。大小按二进制单位计算，首个分区前为引导程序和分区表等保留空间。

| 分区 | 起始地址 | 大小 | 用途 |
| --- | --- | --- | --- |
| `nvs` | `0x9000` | 20 KiB | 网络、绑定与老钥匙配置 |
| `otadata` | `0xe000` | 8 KiB | OTA 启动槽选择 |
| `app0` | `0x10000` | 1.625 MiB | 应用槽 0 |
| `app1` | `0x1b0000` | 1.625 MiB | 应用槽 1 |
| `smsdata` | `0x350000` | 640 KiB | 共享种子表 |
| `coredump` | `0x3f0000` | 64 KiB | 崩溃转储 |

通用 `bydseed.bin` 含 256 KiB 表数据和 128 字节文件头，共 262,272 字节。首次刷机可将其写入 `0x350000`，扫码写钥匙时助手也能补传缺失的种子表。

在管理页「设置 → 固件升级 (OTA)」上传同板型的应用镜像，可选对应方案目录中的 `app.bin`。升级写入备用槽，校验后重启切换，保留共用的 NVS 和 `smsdata`。重连后可通过 `GET /api/status` 的 `firmware.partition` 和 `firmware.nextPartition` 核对当前槽与备用槽。
