# ESP32-C3 / ESP32-S3 车载控车固件

开发板通过比亚迪老钥匙 BLE 直连执行解锁、锁车。ESP32-C3 + ML307A 完整版还支持 4G 网关兜底。手机可通过系统蓝牙配对提供靠近和远离信号，管理页可通过开发板热点或局域网访问。

## 硬件与管理页

- 完整版使用 ESP32-C3 的 UART1 连接 ML307A，TX 为 GPIO3，RX 为 GPIO4，模组使能为 GPIO5。纯蓝牙版支持 Flash ≥ 4 MB 的 ESP32-C3 或 ESP32-S3 裸板。三种构建均使用 USB Serial/JTAG 控制台，速率为 115200。
- 连接开发板加密热点后访问 `http://192.168.4.1/`。在「设置」配置 2.4 GHz 路由器 Wi-Fi。入网后可通过 `http://<board-ip>/` 访问管理页，串口 `LAN_READY` 记录当前地址。
- 局域网使用 HTTP Basic 鉴权，用户名为 `admin`，独立口令从已连接的热点管理页查看。网关令牌和路由器凭据通过热点入口配置。车况与 4G 控车请求走 ML307A 的 PPP 链路。
- 管理页分「总览」「蓝牙」「日志」「设置」四页。BOOT 键可开关板载 Wi-Fi（C3 默认 GPIO9，S3 默认 GPIO0），驱动切换成功后保存开关状态。关闭 Wi-Fi 时热点和局域网入口随之关闭。

## 老钥匙 BLE 与 4G 控车

| 管理页模式 | 行为 |
| --- | --- |
| 蓝牙优先 + 4G 兜底（`ble_first`，完整版默认） | 老钥匙配置就绪时先尝试 BLE。配置未就绪或确定控车帧尚未发出且允许兜底时，可在网关就绪后走 4G。 |
| 仅蓝牙（`ble_only`，纯蓝牙版默认） | 只通过老钥匙 BLE 控车，配置就绪时在无 4G 的环境也可解锁、锁车。 |
| 仅 4G（`cloud_only`） | 通过网关控车，停用车机预连。 |

纯蓝牙版支持 App 老钥匙配网、Wi-Fi 管理、手机 BLE 配对和网页 OTA。已有的老钥匙配置保存在 NVS 中。若之前选择了「仅 4G」，可在管理页保存「仅蓝牙」以启用直连。状态接口的 `system.has4g` 和 `system.chip` 分别表示 4G 编译能力和芯片目标。

方案 B 默认开启预连。收到已绑定设备的远距信号后，开发板提前连接车机并完成鉴权。靠近触发时复用进行中的握手或已鉴权连接。GATT 句柄缓存持久化，符合条件时可跳过重复的服务发现。手机和车机可以各占一个 NimBLE 连接槽。

防重发以控车帧是否已经发出为界。确定尚未发出且满足条件时可重试或兜底。已发无回执（`unknown`）、车机明确拒控或鉴权失败均结束本次操作，禁止切到 4G 再发。4G 控车按 UUID 幂等，提交回执丢失后只按原 UUID 查询。4G 的确认依据操作后新上报的门锁状态，BLE 的确认依据车机回执。

在「蓝牙」可开启 120 秒的手机配对广播 `QCBY-Key-XXXXXX`。NimBLE SMP 绑定会保存 IRK，用于识别手机的随机地址。也可主动扫描绑定固定地址设备。靠近自动解锁和远离自动锁车分别启用，支持「仅记录演练」、近远阈值、冷却、失联超时和 1–3 个靠近确认包（默认 1 个）。远离锁车要求 3 个确认包且持续至少 800 ms。

### 种子表与凭据

在「蓝牙 → 老钥匙车机直连」录入老钥匙配置并上传 `bydseed.bin`。文件内 256 KiB 表数据加 128 B 文件头共 `262,272 B`，魔数为 `BYDSEED1`。数据复用 `0x350000` 处的 `smsdata` 分区，容量 640 KiB。

- 管理页通过 `POST /api/legacy/seed` 流式上传。固件先验证总长度，收齐前 128 B 后校验魔数，再擦除旧表。错误长度、坏魔数或未收齐表头时保留旧表。有效表头通过后若传输中断，需要重新上传完整文件。
- 也可通过串口工具执行 `esptool write_flash 0x350000 bydseed.bin`，写入前核对设备分区表。
- 老钥匙凭据、模式、预连开关和 GATT 缓存存于默认 NVS 的 `qcby_byd`。状态接口以 `hasUid`、`hasPwd`、`hasIrk`、`tokenConfigured` 等标志表示配置情况，日志记录阶段、结果和耗时。已授权的本地状态响应及部分 BLE 日志可包含蓝牙地址，分享输出前需遮盖车机和手机地址。

## 双分区网页 OTA

`app0 @0x10000` 和 `app1 @0x1b0000` 都可启动自研固件，每个容量为 `0x1a0000`。已移除原厂启动入口及固定槽位限制。

1. 从热点或已通过 Basic 鉴权的局域网打开「设置 → 固件升级 (OTA)」，选择构建生成的 `qcby-pppos-probe.bin` 应用镜像。
2. 页面向 `POST /api/system/ota` 发送原始二进制。设备暂停 BLE 扫描，检查镜像长度、`0xE9` 魔数及内嵌 SHA-256 标志，然后通过 4 KiB 缓冲流式写入备用槽，由 ESP-IDF 校验完整镜像及 SHA-256。
3. 校验成功后，接口返回目标槽及 `rebooting: true`，设备自动重启并切换至备用槽。两槽共用 NVS 和 `smsdata`，因此 OTA 保留配置、绑定和种子表。升级失败时继续使用当前启动槽。重启入网后可通过 `GET /api/status` 的 `firmware.partition` 和 `firmware.nextPartition` 核对。

## 模块结构

下表对应 `main/CMakeLists.txt` 注册的源文件和嵌入页面。

| 模块 | 职责 |
| --- | --- |
| `probe.c` | ML307A 串口、PPP 拨号与重连、SNTP、4G 主循环、启动。 |
| `vehicle_status.c` | 车况解析、网关 HTTP/TLS 客户端、令牌。 |
| `vehicle_control.c` | 控车队列、BLE/4G 路由、4G UUID 追踪和结果。 |
| `vehicle_operation.c` | 控车、OTA、老钥匙维护、Wi-Fi 操作共用互斥。 |
| `ble_monitor.c` | NimBLE 扫描、手机配对与绑定、信号追踪及自动化调度。 |
| `ble_proximity.c` | 近远判定、信号超时、防抖及蓝牙名称清洗。 |
| `byd_legacy_ble.c` | 老钥匙车机连接、预连、GATT 发现与复用、鉴权和控车。 |
| `byd_legacy_crypto.c`、`byd_legacy_frames.c` | 老钥匙加解密与协议帧构造、解析。 |
| `byd_legacy_table.c` | 种子表流式上传、凭据和模式配置、GATT 缓存。 |
| `local_wifi.c` | 加密热点、STA 入网与重试、BOOT 键和 Wi-Fi 状态持久化。 |
| `local_admin.c`、`local_http.c` | 本地路由、状态与日志接口，以及鉴权、请求读入、响应等共用 HTTP 逻辑。 |
| `local_ota.c` | 自研应用镜像 OTA、种子表上传入口。 |
| `event_log.c` | 内存日志环与 NVS 双持久化池。 |
| `admin.html` | 嵌入固件的管理页及交互。 |

### 内存与运行稳定性

- `sdkconfig.status.defaults` 启用 mbedTLS 动态缓冲，并及时释放 TLS 配置和 CA 数据。用于解决双 BLE 连接与 Wi-Fi 并行时 4096 位 RSA 验签内存不足（`0x4290`）。4G 使用 TLS Session Ticket，首次上线或更换令牌后查询一次车况，其余按需刷新。
- `GET /api/logs` 每次只在锁内复制一条日志，逐条输出 HTTP 分块 JSON，消除约 12 KiB 的响应堆峰值。内存环最多 80 条，NVS 的 `qcby_log/crit` 保留 20 条关键事件，`qcby_log/err` 保留 15 条错误事件。BLE 控车日志的 `ms` 表示耗时，`preconn` 表示是否命中预连。
- 附近设备表按需分配，绑定完成或留存到期后释放。关闭 Wi-Fi 时，常态被动扫描占空比为 95%，开启 Wi-Fi 时约 40%。STA 入网及 OTA 期间暂停 BLE 扫描。
- OTA、种子表和老钥匙设置、Wi-Fi 操作及控车通过统一互斥避免冲突，STA 入网期间持有 Wi-Fi 预留。

## 本地 API

热点客户端和通过 Basic 鉴权的局域网客户端可访问管理接口。所有 `POST` 要求 `X-QCBY-Local: 1`。两个上传接口使用 `Content-Type: application/octet-stream`。

| 路径 | 用途 |
| --- | --- |
| `GET /`、`GET /api/status` | 管理页和运行状态。 |
| `POST /api/refresh`、`POST /api/control` | 刷新 4G 车况，或请求 `unlock` / `lock`。 |
| `GET /api/ble/devices` | 附近设备扫描结果。 |
| `POST /api/ble/scan`、`POST /api/ble/pair`、`POST /api/ble/bind`、`POST /api/ble/config` | 扫描、配对、绑定、自动化配置。 |
| `POST /api/legacy/config`、`POST /api/legacy/disconnect`、`POST /api/legacy/seed`、`POST /api/legacy/clear` | 老钥匙配置、断开车机、上传种子表、清除配置或种子表。 |
| `POST /api/wifi/radio` | 以 `on` 或 `off` 开关板载 Wi-Fi。 |
| `POST /api/token`、`POST /api/wifi` | 配置网关令牌和路由器凭据，仅热点入口可修改。 |
| `POST /api/system/ota` | 上传应用镜像至备用槽，校验成功后重启。 |
| `GET /api/logs`、`POST /api/logs/clear` | 分块读取或清理日志。 |

### 本地串口命令

带 4G 的车况模式下，`WAIT_TOKEN` 表示可输入设备令牌并回车。车况会话中，`p` 触发刷新，`d` 临时隔离 PPP 流量以观察自动重拨，`q` 停止车况读取并清除令牌，`w` 切换板载 Wi-Fi。

## 构建

使用 ESP-IDF 5.5.6 并先激活构建环境。以下命令均从仓库根目录运行。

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

每种构建使用独立的 `SDKCONFIG` 和输出目录。应用镜像 `qcby-pppos-probe.bin` 位于对应的 `-B` 目录，可用于同芯片目标的网页 OTA。纯蓝牙版最后加载 `sdkconfig.bleonly.defaults`，关闭 ML307A 与 LWIP PPP。ESP-IDF 5.5.6 的 C3 和 S3 控制器共用 BLE 发射功率配置，均接受 `CONFIG_BT_CTRL_DFT_TX_POWER_LEVEL_P18=y`。

首次构建会从 `sdkconfig.defaults` 和 `sdkconfig.status.defaults` 生成本地 `sdkconfig.status`。自托管 4G 网关时，将命令末尾的 `build` 改为 `menuconfig`，在「QCBY board application → Gateway HTTPS base URL」设置自己的 HTTPS 入口。路径可以包含代理前缀，末尾省略斜杠，然后保存配置并重新构建。公网 HTTPS 证书需通过固件证书包验证。修改默认配置前可备份本地设置。需要重新应用默认值时，删除本地生成的 `sdkconfig.status`，再构建并重新设置网关地址。

Windows 路径过长时，可将 ESP-IDF 安装目录和工具链安置在较短的路径，或将其父目录映射为短盘符后再激活环境。

仅做拨号、SNTP 和 HTTPS 健康检查时，可在固件目录执行 `idf.py set-target esp32c3` 和 `idf.py build`。配置同一网关 HTTPS 入口后查看 `PROBE_RESULT`。
