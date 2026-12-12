# QCBY ESP32 刷机与配网助手 v1.1.0

可从 [GitHub Releases](https://github.com/Ling-G/byd-vehicle-control/releases) 直接下载 `QCBY-ESP32-Flasher.exe` 和 `vehicle-control.apk`。请使用同一版本的 SHA256SUMS.txt 校验文件。

公开版 4G 固件的 CONFIG_QCBY_GATEWAY_URL 默认为 https://gateway.example.com/byd（占位地址）。使用 4G 兜底前，请在 ESP-IDF menuconfig 的 QCBY board application 中设置自建网关的 HTTPS 地址（末尾不加斜杠），重新编译并刷入固件。纯蓝牙版无需配置网关。

在 Windows 10/11 x64 上双击 `dist/QCBY-ESP32-Flasher.exe`，默认浏览器会打开本机向导。只需复制这一个 EXE，无需安装 Python、ESP-IDF 或额外手机助手。使用时保持助手窗口打开。

## 连接准备

- 使用 USB 数据线。C3/S3 原生 USB Serial/JTAG 通常免驱。CH340、CP2102 转串口可能需要对应驱动。固件的 USB 配网协议使用原生接口，能经转串口刷机的板子也应接到原生 USB 口配网。
- 首次运行若 SmartScreen 提示未知发布者，请先核实文件来源。确认可信后可在「更多信息」中选择「仍要运行」。
- 扫码需要联网，写入时电脑应能访问开发板。请使用可信网络，避免访客网络的设备隔离。

## 五步向导

### 1. 识别串口与芯片

连接开发板，向导会尝试选择唯一候选串口并识别 C3 或 S3。连接多块板时手动选择目标。检测失败时先关闭串口监视器、检查数据线，再刷新串口。必要时按住 BOOT，短按 RESET，松开 BOOT 后重试。

已刷入兼容固件可选「跳过刷机，直接配 Wi-Fi」。已配网且知道管理地址和口令，可点「已有开发板？直接扫码写钥匙」直达第 5 步，手动填写连接信息。

### 2. 选择固件并刷入

| 硬件 | 内置方案 | 控车方式 |
| --- | --- | --- |
| ESP32-C3 + ML307A | `c3-4g-ble` | BLE 优先，4G 兜底 |
| ESP32-C3 裸板 | `c3-bleonly` | 纯 BLE |
| ESP32-S3 裸板 | `s3-bleonly` | 纯 BLE |

芯片不匹配会阻止擦除和写入。两种 C3 方案需按是否装有 ML307A 选择。默认保留 NVS，只有确需重置配置时才勾选「清空旧配置」。建议保持勾选共享的 `bydseed.bin`，写入地址为 `0x350000`。点击「一键刷入固件」，保持连接直至重启。

### 3. 通过 USB 配置 Wi-Fi

向导重连后立即显示板载热点 `QCBY-XXXXXX` 和密码字段 `apPassword`，可点「复制热点密码」。即使尚未联网也能查看。若固件未返回密码，复制按钮会禁用。

选择或手填 2.4 GHz Wi-Fi，输入密码后点「写入 Wi-Fi 并联网」。电脑无需切换到板载热点。已在线的开发板可点「直接扫码写入老钥匙 →」，沿用当前网络并跳到第 5 步。

### 4. 查看联网结果

完成卡片显示局域网管理 URL、用户名 `admin`、局域网访问口令 `lanCode`，以及板载热点 SSID 和可复制的热点密码。助手自动尝试在默认浏览器打开管理后台。如果未打开，可从完成页手动打开。**局域网访问口令用于后台登录，热点密码用于连接板载 Wi-Fi。**

### 5. 在电脑上生成 BYD Watch 二维码并写入

1. 在向导中生成二维码，用 Android 或 iOS 上的比亚迪官方 App 扫描电脑屏幕并确认授权。助手通过 Unicorn 运行 ARM64 Watch 协议代码。
2. 核对回填的车机 MAC、车主手机号和 28 位十六进制蓝牙密码。若有多个号码，选择对应车主号码，未返回号码时手动补填。若只返回新钥匙（DK）且缺少老钥匙密码，当前固件无法完成老钥匙直连。确认开发板地址与局域网口令。
3. 点击「一键写入开发板并验证」。助手先检查种子表，缺失时自动补传 `bydseed.bin`，再写入老钥匙，回读 `legacy.ready` 并核对车机 MAC。成功表示板端配置就绪，实际控车仍需现场确认。

完成后点「退出助手」。请勿分享二维码、凭据截图或原始串口记录。

## 自检与重新打包

在 `pc-flasher/` 目录打开 PowerShell。以下两个参数分别使用。

```powershell
.\dist\QCBY-ESP32-Flasher.exe --self-check
.\dist\QCBY-ESP32-Flasher.exe --no-browser
```

`--self-check` 离线检查运行依赖、网页、Watch QR 和清单内 13 个二进制文件。`--no-browser` 启动本地服务并打印向导地址，启动时不打开浏览器。

源码打包建议使用 Python 3.13 x64。脚本创建或复用 `.venv`，安装 `requirements.txt` 中的依赖和 PyInstaller，打包 `web/`、`watch-assets/`、`firmware-bundles/` 等资源。更新镜像时须同步 `firmware-bundles/manifest.json` 中的大小与 SHA-256。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build_exe.ps1
.\.venv\Scripts\python.exe -m unittest discover -v
```

为兼容 Unicorn JIT 动态代码，脚本在打包后清除生成 EXE 的 PE 标志 `IMAGE_DLLCHARACTERISTICS_GUARD_CF`（`GUARD_CF`），重算校验和并运行成品自检。此操作仅针对该 EXE。模拟设备测试不覆盖实板刷写。
