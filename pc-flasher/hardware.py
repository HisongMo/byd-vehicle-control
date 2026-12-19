import base64
import ipaddress
import json
import re
import time
from contextlib import contextmanager

import serial
from esptool import cmds
from esptool.logger import EsptoolLogger, log
from serial.tools import list_ports


BRIDGE_VIDS = {0x1A86, 0x10C4, 0x0403}
ESPRESSIF_VID = 0x303A
USB_JTAG_PID = 0x1001
PRIVATE_NETWORKS = tuple(map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")))
BOARD_KEYS = ("chip", "has4g", "hasSeed", "staConnected", "ip", "url", "apIp", "lanCode", "staSsid")
OPTIONAL_SEED_KEYS = ("seedSize", "seedMode")
HOTSPOT_KEYS = ("apSsid", "apPassword")


def hotspot_details(record):
    details = {}
    for key in HOTSPOT_KEYS:
        value = record.get(key)
        details[key] = value if isinstance(value, str) else ""
    return details


class OperationError(ValueError):
    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


def validate_admin_url(url):
    match = isinstance(url, str) and re.fullmatch(r"http://([0-9.]{7,15})/", url)
    if match:
        try:
            address = ipaddress.IPv4Address(match[1])
        except ipaddress.AddressValueError:
            pass
        else:
            if any(address in network for network in PRIVATE_NETWORKS):
                return url
    raise OperationError("管理后台地址必须为 http:// 加私有 IPv4 地址及结尾斜杠。")


def open_admin(opener, url):
    url = validate_admin_url(url)
    try:
        return bool(opener(url))
    except Exception:
        return False


def available_ports():
    return sorted(list_ports.comports(), key=lambda item: item.device)


def describe_port(item):
    return {"device": item.device, "description": item.description, "vid": item.vid, "pid": item.pid,
            "nativeUsb": (item.vid, item.pid) == (ESPRESSIF_VID, USB_JTAG_PID),
            "usbBridge": item.vid in BRIDGE_VIDS,
            "likelyEsp": item.vid in BRIDGE_VIDS or item.vid == ESPRESSIF_VID}


class PortAnchor:
    def __init__(self, name, ports):
        self.name = name
        self.initial = {item.device for item in ports}
        self.device = next((item for item in ports if item.device == name), None)

    def resolve(self, ports):
        original = self.device
        if original is None:
            return self.name if any(item.device == self.name for item in ports) else None

        # Prefer identifiers that survive a Windows COM number change.
        serial_id = getattr(original, "serial_number", None)
        for attr in ("serial_number", "location"):
            identity = getattr(original, attr, None)
            if identity:
                matches = [item.device for item in ports
                           if item.vid == original.vid and getattr(item, attr, None) == identity
                           and (not serial_id or getattr(item, "serial_number", None) in (None, "", serial_id))]
                if len(matches) == 1:
                    return matches[0]
                if self.name in matches:
                    return self.name

        def compatible(item):
            return (item.vid, item.pid) == (original.vid, original.pid) and all(
                not getattr(original, attr, None) or not getattr(item, attr, None)
                or getattr(original, attr) == getattr(item, attr) for attr in ("serial_number", "location")
            )

        if any(item.device == self.name and compatible(item) for item in ports):
            return self.name
        new_ports = [item.device for item in ports if item.device not in self.initial and compatible(item)]
        if original.vid in BRIDGE_VIDS | {ESPRESSIF_VID} and len(new_ports) == 1:
            return new_ports[0]
        return None


def open_serial(port):
    connection = serial.Serial(port=None, baudrate=115200, bytesize=serial.EIGHTBITS,
                               parity=serial.PARITY_NONE, stopbits=serial.STOPBITS_ONE,
                               timeout=0.15, write_timeout=1, xonxoff=False, rtscts=False, dsrdtr=False)
    connection.port = port
    connection.dtr = False
    connection.rts = False
    connection.open()
    return connection


class FlashLogger(EsptoolLogger):
    report = None

    def print(self, *args, **kwargs):
        pass

    def stage(self, finish=False):
        pass

    def progress_bar(self, cur_iter, total_iters, prefix="", suffix="", bar_length=30):
        if self.report is not None and total_iters > 0:
            match = re.fullmatch(r"Writing at (0x[0-9a-f]+) ", prefix)
            if match:
                self.report(int(match[1], 16), cur_iter, cur_iter / total_iters)


@contextmanager
def flash_logging():
    original = type(log)
    # Esptool's logger is a singleton. set_logger switches its implementation in place.
    log.set_logger(object.__new__(FlashLogger))
    try:
        yield
    finally:
        log.report = None
        log.set_logger(object.__new__(original))


class EspTool:
    def __init__(self, connection_factory=open_serial):
        self.open_serial = connection_factory

    def _identify(self, connection):
        try:
            return cmds.detect_chip(connection, connect_attempts=3)
        except Exception as error:
            raise OperationError("无法检测芯片。请检查数据线、关闭占用串口的软件，或按住 BOOT 后短按 RESET 再试。", 502) from error

    @staticmethod
    def _chip(device):
        return re.sub(r"[^a-z0-9]", "", device.CHIP_NAME.lower())

    def detect(self, port):
        try:
            with self.open_serial(port) as connection, flash_logging():
                device = self._identify(connection)
                try:
                    mac = device.read_mac("BASE_MAC") if not device.secure_download_mode else None
                    return {"chip": self._chip(device), "mac": ":".join(f"{byte:02x}" for byte in mac) if mac else None}
                finally:
                    cmds.reset_chip(device, "hard-reset")
        except OSError as error:
            raise OperationError("串口无法打开或已断开。请检查 USB 连接后重试。", 502) from error

    def flash(self, port, profile, images, erase_nvs, update):
        with self.open_serial(port) as connection, flash_logging():
            self._flash_connected(connection, profile, images, erase_nvs, update)

    def _flash_connected(self, connection, profile, images, erase_nvs, update):
        update("detecting", 5, "正在验证芯片型号。")
        device = self._identify(connection)
        chip = self._chip(device)
        if chip != profile["chip"]:
            try:
                cmds.reset_chip(device, "hard-reset")
            except (OSError, cmds.FatalError):
                pass
            raise OperationError(f"芯片不匹配：检测到 {chip}，此固件要求 {profile['chip']}。已阻止刷写。", 409)

        update("preparing", 10, f"已验证 {chip}，正在准备写入。")
        if not device.IS_STUB:
            device = cmds.run_stub(device)
        cmds.attach_flash(device)
        if erase_nvs:
            update("erasing", 12, "正在清空旧配置（NVS 0x9000，长度 0x5000）。")
            cmds.erase_region(device, 0x9000, 0x5000)

        image_spans = {}
        size = 0
        for address, name, payload in images:
            image_spans[address] = size, name, len(payload)
            size += len(payload)
            update("writing", 15, f"准备写入 {name} @ {address:#x}（{len(payload):,} 字节）。")

        active_span = None

        def report(address, completed, portion):
            nonlocal active_span
            if completed == 0 and address in image_spans:
                active_span = image_spans[address]
            if active_span:
                start, name, length = active_span
                percent = 15 + int(82 * (start + length * min(portion, 1)) / size)
                update("writing", percent, f"正在写入 {name}（{portion:.0%}）", record=False)

        log.report = report
        cmds.write_flash(device, [(address, payload) for address, _, payload in images],
                         flash_mode=profile["flashMode"], flash_freq=profile["flashFreq"],
                         flash_size=profile["flashSize"])
        update("resetting", 98, "固件已写入并校验，正在重启开发板。")
        try:
            cmds.reset_chip(device, "hard-reset")
        except OSError:
            # A native USB device can drop its COM handle during the reset itself.
            update("resetting", 98, "固件已校验，重启时串口断开，正在等待 USB 重新连接。")


class UsbProtocol:
    def __init__(self, connection, clock):
        self.connection = connection
        self.clock = clock
        self.buffer = bytearray()
        self.saw_data = False
        self.boot_issue = None

    def send(self, command):
        self.connection.write(command + b"\n")

    def receive(self, deadline):
        while self.clock() < deadline:
            end = self.buffer.find(b"\n")
            if end < 0:
                count = min(4096, self.connection.in_waiting) or 1
                self.buffer.extend(self.connection.read(count))
                if self.buffer:
                    self.saw_data = True
                if len(self.buffer) > 16384:
                    del self.buffer[:-4096]
                continue
            line = bytes(self.buffer[:end]).rstrip(b"\r")
            del self.buffer[:end + 1]
            kind, _, body = line.partition(b" ")
            if kind in (b"QCBY_RESP", b"QCBY_EVENT"):
                try:
                    record = json.loads(body.decode("utf-8"))
                except (UnicodeError, ValueError, RecursionError):
                    continue
                if isinstance(record, dict):
                    return kind, record
            else:
                # Retain only a fixed diagnosis. Raw serial output can include credentials.
                lower = line.lower()
                if b"waiting for download" in lower or b"download(usb/uart" in lower:
                    self.boot_issue = "download"
                elif b"brownout detector was triggered" in lower or b"brownout_rst" in lower:
                    self.boot_issue = "brownout"
                elif b"guru meditation error" in lower or b"abort() was called" in lower or b"esp_error_check failed" in lower:
                    self.boot_issue = "crash"
        return None, {}

    def response(self, command, deadline):
        while self.clock() < deadline:
            kind, record = self.receive(deadline)
            if kind == b"QCBY_RESP" and record.get("cmd") == command:
                return record
        return None


def encode_wifi(ssid, password):
    try:
        if not isinstance(ssid, str) or not isinstance(password, str):
            raise ValueError
        name, secret = ssid.encode("utf-8"), password.encode("utf-8")
        if not 1 <= len(name) <= 32 or b"\0" in name:
            raise ValueError
    except (ValueError, UnicodeError) as error:
        raise OperationError("Wi-Fi 名称须为 1 至 32 个 UTF-8 字节。") from error
    if secret and (not 8 <= len(secret) <= 63 or b"\0" in secret):
        raise OperationError("Wi-Fi 密码须为 8 至 63 个 UTF-8 字节，开放网络可留空。")
    return b"QCBY_WIFI_SET " + base64.b64encode(name) + b" " + (base64.b64encode(secret) or b"-")


def scan_access_points(record):
    points = {}
    aps = record.get("aps")
    if not isinstance(aps, list):
        return []
    for ap in aps:
        if not isinstance(ap, dict):
            continue
        ssid, rssi = ap.get("ssid"), ap.get("rssi")
        if not isinstance(ssid, str) or not ssid or type(rssi) is not int:
            continue
        channel = ap.get("channel")
        if channel is not None and (type(channel) is not int or not 1 <= channel <= 14):
            continue
        if ssid not in points or rssi > points[ssid]["rssi"]:
            points[ssid] = {"ssid": ssid, "rssi": rssi, "auth": bool(ap.get("auth"))}
    return sorted(points.values(), key=lambda ap: -ap["rssi"])


class UsbSetup:
    def __init__(self, ports=available_ports, connection_factory=open_serial, clock=time.monotonic, sleep=time.sleep):
        self.ports = ports
        self.open_serial = connection_factory
        self.clock = clock
        self.sleep = sleep

    def hello(self, anchor, wait_seconds):
        deadline = self.clock() + wait_seconds
        port = anchor.name
        issue = "missing"
        while self.clock() < deadline:
            try:
                issue = "enumeration"
                ports = self.ports()
                resolved = anchor.resolve(ports)
                if not resolved:
                    issue = "missing"
                else:
                    port = resolved
                    device = next(item for item in ports if item.device == port)
                    issue = "open"
                    with self.open_serial(port) as connection:
                        issue = "io"
                        record, issue = self._probe_hello(connection, device, anchor, deadline)
                        if record is not None:
                            return self._board(port, record)
            except OSError:
                # Port may still be re-enumerating. Re-resolve only the selected board.
                pass
            delay = 0.5 if issue in ("open", "io") else 0.2
            self.sleep(min(delay, max(0, deadline - self.clock())))
        raise self._hello_error(port, issue)

    def _probe_hello(self, connection, device, anchor, deadline):
        # Opening a Windows COM port purges its receive queue. Keep the
        # handle and partial JSON across probes while the board boots.
        usb = UsbProtocol(connection, self.clock)
        reopen_at = self.clock() + 6
        while self.clock() < deadline:
            usb.send(b"QCBY_HELLO")
            record = usb.response("hello", min(deadline, self.clock() + 1.5))
            if record is not None:
                if record.get("ok", True) is not True or not isinstance(record.get("chip"), str) or not record["chip"]:
                    raise self._hello_error(device.device, "invalid")
                return record, None
            if usb.boot_issue:
                raise self._hello_error(device.device, usb.boot_issue)
            # A reboot can replace a silent COM handle without changing its number.
            if self.clock() >= deadline or (not usb.saw_data and self.clock() >= reopen_at):
                break
            if anchor.resolve(self.ports()) != device.device:
                return None, "missing"
        if device.vid in BRIDGE_VIDS:
            return None, "bridge"
        return None, "noise" if usb.saw_data else "silent"

    @staticmethod
    def _hello_error(port, issue):
        messages = {
            "enumeration": "无法读取串口列表。请检查 USB 连接和驱动后刷新串口。",
            "missing": "未找到原开发板。请检查 USB 连接，刷新串口后选择该板新出现的端口。",
            "open": "串口无法打开，可能被占用。请关闭串口监视器和其他刷机助手后重试。",
            "io": "USB 通信中断。请重新插好数据线，等串口重新出现后重试。",
            "download": "检测到下载模式。请松开 BOOT，短按 RESET 或 EN，等开发板启动后重试。",
            "brownout": "检测到供电不足导致的复位。请检查供电和数据线，避免使用无源 USB 集线器。",
            "crash": "检测到固件启动异常。请核对所选板型和固件，保留现场信息，先不要清空配置。",
            "bridge": "USB 转串口未收到配网回应。请确认连接 UART0 并已刷入双口固件。旧版固件可改用原生 USB。",
            "noise": "已收到串口数据，但未识别到配网回应。请核对端口及固件，松开 BOOT 后短按 RESET 再试。",
            "silent": "串口已打开，未收到数据。请检查 USB 或 UART0 接口，松开 BOOT 后短按 RESET 再试。",
            "invalid": "配网服务返回的设备信息不完整，请检查固件版本和板型。",
        }
        return OperationError(f"{port} · {messages[issue]}", 504 if issue in ("silent", "noise", "missing", "bridge") else 502)

    @staticmethod
    def _board(port, record):
        board = {key: record.get(key) for key in BOARD_KEYS}
        if record.get("transport") in ("usb_serial_jtag", "uart0"):
            board["transport"] = record["transport"]
        if type(record.get("uart0Ready")) is bool:
            board["uart0Ready"] = record["uart0Ready"]
        if board["url"]:
            try:
                validate_admin_url(board["url"])
            except OperationError:
                board["url"] = ""
        seed_meta = {key: record[key] for key in OPTIONAL_SEED_KEYS if key in record}
        return {"ok": True, "port": port, **board, **seed_meta, **hotspot_details(record)}

    def scan(self, port):
        with self.open_serial(port) as connection:
            usb = UsbProtocol(connection, self.clock)
            usb.send(b"QCBY_WIFI_SCAN")
            record = usb.response("wifi_scan", self.clock() + 12)
        if record is None:
            raise OperationError("扫描 Wi-Fi 超时，可以手动输入网络名称。", 504)
        if record.get("ok") is not True:
            if record.get("error") == "busy":
                raise OperationError("开发板正在扫描或配网，完成后请重新扫描。", 409)
            raise OperationError("开发板暂时无法扫描 Wi-Fi，可以手动输入网络名称。", 502)
        return {"ok": True, "aps": scan_access_points(record)}

    def set_wifi(self, port, ssid, command, on_confirm):
        with self.open_serial(port) as connection:
            usb = UsbProtocol(connection, self.clock)
            usb.send(command)
            return self._wait_for_network(usb, ssid, on_confirm)

    def _wait_for_network(self, usb, ssid, on_confirm):
        accepted = False
        event = None
        started = self.clock()
        deadlines = [started + seconds for seconds in (12, 20, 25)]
        for index, deadline in enumerate(deadlines):
            while self.clock() < deadline:
                kind, record = usb.receive(deadline)
                if kind == b"QCBY_RESP" and record.get("cmd") == "wifi_set":
                    if record.get("ok") is not True:
                        if record.get("error") == "busy":
                            raise OperationError("开发板正在扫描或配网，本次设置未写入，请稍后重试。", 409)
                        raise OperationError("开发板未接受 Wi-Fi 设置。请检查名称和密码，稍后重试。", 502)
                    if not accepted:
                        accepted = True
                        on_confirm()
                elif kind == b"QCBY_EVENT":
                    if record.get("event") == "wifi_fail" or (
                            record.get("event") == "lan_ready" and record.get("ssid", ssid) == ssid):
                        event = record
                elif (kind == b"QCBY_RESP" and record.get("cmd") == "net_info" and index > 0
                      and record.get("staConnected") is True and record.get("staSsid", record.get("ssid", ssid)) == ssid):
                    event = record
                if accepted and event:
                    if event.get("event") == "wifi_fail":
                        raise OperationError("开发板连接 Wi-Fi 失败。请检查 2.4 GHz 网络、密码和信号后重试。", 502)
                    url = validate_admin_url(event.get("url"))
                    ip = url[7:-1]
                    if event.get("ip") != ip:
                        raise OperationError("开发板返回的 IP 和管理后台地址不一致。", 502)
                    code = event.get("lanCode")
                    return {"ok": True, "ip": ip, "url": url, "ssid": ssid,
                            "lanCode": code if isinstance(code, str) else "", **hotspot_details(event)}
            if not accepted:
                raise OperationError("开发板未确认 Wi-Fi 设置。请检查 USB 连接后重试。", 504)
            if index < len(deadlines) - 1:
                usb.send(b"QCBY_NET_INFO")
        raise OperationError("等待开发板获取局域网地址超时。请检查 Wi-Fi 信号和密码。", 504)
