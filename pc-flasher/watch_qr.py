"""BYD official Watch QR authorization & ESP32 LAN legacy-key push for PC Flasher."""

from __future__ import annotations

import base64
import hashlib
import hmac
import http.client
import io
import ipaddress
import json
import os
import re
import secrets
import struct
import threading
import time
import urllib.error
import urllib.request
import uuid as uuid_mod
from pathlib import Path
from typing import Any

from cryptography.hazmat.primitives import padding as sym_padding
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from elftools.elf.elffile import ELFFile
import qrcode
import qrcode.image.svg
from unicorn import UC_ARCH_ARM64, UC_HOOK_CODE, UC_MODE_ARM, Uc
from unicorn.arm64_const import (
    UC_ARM64_REG_LR,
    UC_ARM64_REG_SP,
    UC_ARM64_REG_X0,
    UC_ARM64_REG_X1,
    UC_ARM64_REG_X2,
    UC_ARM64_REG_X3,
    UC_ARM64_REG_X4,
)

QR_PREFIX = "watchQRCode://yangwang=SEC_PRE"
SEED_SIZE = 262_272
SEED_MAGIC = b"BYDSEED1"
ZERO16 = bytes(16)

DEVICE_DEFAULT = {
    "ostype": "and",
    "imei": "BANGCLE01234",
    "mac": "00:00:00:00:00:00",
    "model": "WATCH",
    "sdk": "35",
    "mod": "Xiaomi",
}

DK_KEYS = ("dk", "dkey", "dKey", "digitalKey", "bluetoothDk", "watchDk",
           "watchBlueToothKey", "empowerBluetoothKey")
SLOT_KEYS = ("empowerBluetoothKeyNo", "keyNumber", "keyNo", "bluetoothKeyNo", "dkSlot", "keySlot")
PWD_KEYS = ("blueToothPassword", "bluetoothPassword", "btPassword", "shared_bt_password")
PROTO_KEYS = ("authBluetoothProtocol", "bluetoothAuthProtocol", "bluetooth_protocol")
STATE_KEYS = ("authBluetoothProtocolState",)
EXPIRY_KEYS = ("empowerExpireTime", "keyValidTo", "expireTime")
MAC_KEYS = ("bluetoothMacAddress", "btMacAddress", "macAddress", "bleMac", "carMac")
MODEL_KEYS = ("modelName", "model", "seriesName")
VIN_KEYS = ("vin", "VIN", "vehicleVin")
DK_UNISSUED_MESSAGE = "检测到新钥匙车型，但云端暂未下发蓝牙钥匙（请先在比亚迪官方 APP 的蓝牙钥匙/授权详情中开启授权后重试）"
PHONE_KEYS = (
    "shared_bt_phone", "phone", "mobile", "phoneNo", "userPhone", "mobilePhone",
    "bluetoothPhone", "btPhone", "account", "username", "phoneNumber",
)
DIAGNOSTIC_KEYS = frozenset(
    DK_KEYS + SLOT_KEYS + PWD_KEYS + PROTO_KEYS + STATE_KEYS + EXPIRY_KEYS + MAC_KEYS
    + PHONE_KEYS + MODEL_KEYS + VIN_KEYS
    + ("watchBlueToothKeyStatInfo", "watchBluetoothDto", "watchBluetoothInfo")
)
PHONE_RE = re.compile(r"(?<!\d)1\d{10}(?!\d)")
HEX28_RE = re.compile(r"^[0-9A-Fa-f]{28}$")
HEX12_RE = re.compile(r"^[0-9A-Fa-f]{12}$")


class WatchApiError(RuntimeError):
    """Error raised when the BYD watch cloud API rejects or fails a request."""


def py_json(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(", ", ": "))


def b64d(text: str) -> bytes:
    cleaned = re.sub(r"\s+", "", text)
    pad = (4 - len(cleaned) % 4) % 4
    return base64.b64decode(cleaned + ("=" * pad))


def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def normalize_mac(raw: str) -> str:
    cleaned = re.sub(r"[^0-9A-Fa-f]", "", raw or "").upper()
    if len(cleaned) != 12 or not HEX12_RE.match(cleaned) or cleaned == "000000000000":
        return ""
    return ":".join(cleaned[i : i + 2] for i in range(0, 12, 2))


def valid_phone(raw: str) -> bool:
    return bool(re.fullmatch(r"1\d{10}", (raw or "").strip()))


def valid_password(raw: str) -> bool:
    return bool(HEX28_RE.fullmatch((raw or "").strip()))


def resolve_pwd28_hex(raw: str) -> str:
    trimmed = re.sub(r"\s+", "", raw or "")
    if not trimmed:
        return ""
    if len(trimmed) >= 28 and re.fullmatch(r"[0-9A-Fa-f]+", trimmed):
        return trimmed[:28].upper()
    try:
        decoded = b64d(trimmed)
        if len(decoded) >= 14:
            return decoded[:14].hex().upper()
    except Exception:
        pass
    return ""


class WatchCipher:
    @staticmethod
    def obf_md5(data: str | bytes) -> str:
        raw = data.encode("utf-8") if isinstance(data, str) else data
        d = hashlib.md5(raw).digest()
        out = d[12:16] + d[4:8] + d[8:12] + d[0:4]
        return out.hex()

    @staticmethod
    def hmac_sha256_hex(text: str, key: str) -> str:
        return hmac.new(key.encode("utf-8"), text.encode("utf-8"), hashlib.sha256).hexdigest().upper()

    @staticmethod
    def _key32(key_b64: str) -> bytes:
        raw = b64d(key_b64)
        return raw[:32] if len(raw) >= 32 else raw + bytes(32 - len(raw))

    @classmethod
    def aes256_cbc_encrypt_b64key(cls, plain: str, key_b64: str) -> str:
        padder = sym_padding.PKCS7(128).padder()
        padded = padder.update(plain.encode("utf-8")) + padder.finalize()
        cipher = Cipher(algorithms.AES(cls._key32(key_b64)), modes.CBC(ZERO16))
        enc = cipher.encryptor()
        return (enc.update(padded) + enc.finalize()).hex().upper()

    @classmethod
    def aes256_cbc_decrypt_b64key(cls, cipher_hex: str, key_b64: str) -> str:
        raw = bytes.fromhex(cipher_hex.strip())
        cipher = Cipher(algorithms.AES(cls._key32(key_b64)), modes.CBC(ZERO16))
        dec = cipher.decryptor()
        padded = dec.update(raw) + dec.finalize()
        unpadder = sym_padding.PKCS7(128).unpadder()
        plain = unpadder.update(padded) + unpadder.finalize()
        return plain.decode("utf-8")

    @classmethod
    def build_watch_sign(cls, params: dict[str, str], sign_key: str) -> str:
        parts = [f"{k}={params[k]}&" for k in sorted(params.keys()) if k != "sign"]
        parts.append(f"password={sign_key}")
        return cls.hmac_sha256_hex("".join(parts), sign_key)

    @classmethod
    def selftest(cls) -> str:
        errs: list[str] = []

        def chk(name: str, got: str, exp: str) -> None:
            if got != exp:
                errs.append(f"{name} mismatch")

        chk("obfMd5(abc)", cls.obf_md5("abc"), "28e17f723cd24fb0d6963f7d90015098")
        chk("obfMd5(hello)", cls.obf_md5("hello"), "1017c592bc4b2a76b9719d915d41402a")
        chk(
            "hmacSha256Hex",
            cls.hmac_sha256_hex("hello", "key"),
            "9307B3B915EFB5171FF14D8CB55FBCC798C6C0EF1456D66DED1A6AA723A58B7B",
        )
        kb = b64e(bytes(range(32)))
        chk(
            "aes256Cbc",
            cls.aes256_cbc_encrypt_b64key("HELLO-WORLD-1234", kb),
            "EE4CA93AFD4C8B1E460DFB559D69889A27053AAF1B5C487D3611E5FC45843380",
        )
        chk(
            "buildWatchSign",
            cls.build_watch_sign({"watchImei": "AAA", "reqTimestamp": "123", "watchModel": "WATCH"}, "AAA"),
            "AFAFD978485984C510133463F9C8B3470DB017A0FF273BCB22CCBC9B116DEC91",
        )
        return "; ".join(errs)


class _Arm64WbskEngine:
    """Thread-safe minimal ARM64 Unicorn emulator hosting libwbsk_crypto_tool.so."""

    BASE = 0x10000000
    STACK = 0x20000000
    HEAP = 0x30000000
    HEAP_SIZE = 0x400000
    STUB = 0x50000000
    JNI = 0x60000000
    RET_ADDR = 0x70000000
    ARM64_RET = struct.pack("<I", 0xD65F03C0)

    def __init__(self, so_path: Path) -> None:
        self._lock = threading.Lock()
        self._uc = Uc(UC_ARCH_ARM64, UC_MODE_ARM)
        self._uc.mem_map(self.BASE, 0x200000)
        self._uc.mem_map(self.STACK, 0x100000)
        self._uc.mem_map(self.HEAP, self.HEAP_SIZE)
        self._uc.mem_map(self.STUB, 0x10000)
        self._uc.mem_map(self.JNI, 0x10000)
        self._uc.mem_map(self.RET_ADDR, 0x1000)
        self._uc.mem_write(self.RET_ADDR, self.ARM64_RET)

        self._guard_addr = self.HEAP + 0x20
        self._uc.mem_write(self._guard_addr, b"\x11\x22\x33\x44\x55\x66\x77\x88")
        self._heap_start = self.HEAP + 0x100
        self._heap_ptr = self._heap_start
        self._sym_addrs: dict[str, int] = {}
        self._stub_map: dict[int, str] = {}
        self._jni_hooks: dict[int, int] = {}
        self._j_objs: dict[int, Any] = {}
        self._next_jid = 0x1000

        with so_path.open("rb") as fh:
            elf = ELFFile(fh)
            for seg in elf.iter_segments():
                if seg["p_type"] == "PT_LOAD":
                    self._uc.mem_write(self.BASE + seg["p_vaddr"], seg.data())
            dynsym = elf.get_section_by_name(".dynsym")
            syms = list(dynsym.iter_symbols())
            next_stub = self.STUB
            for sym in syms:
                if sym["st_shndx"] != "SHN_UNDEF":
                    self._sym_addrs[sym.name] = self.BASE + sym["st_value"]
                elif sym.name:
                    if sym.name == "__stack_chk_guard":
                        self._sym_addrs[sym.name] = self._guard_addr
                    else:
                        self._sym_addrs[sym.name] = next_stub
                        self._stub_map[next_stub] = sym.name
                        self._uc.mem_write(next_stub, self.ARM64_RET)
                        next_stub += 4
            for sec_name in (".rela.dyn", ".rela.plt"):
                sec = elf.get_section_by_name(sec_name)
                if not sec:
                    continue
                for rel in sec.iter_relocations():
                    r_type = rel["r_info_type"]
                    r_off = self.BASE + rel["r_offset"]
                    if r_type == 1027:  # R_AARCH64_RELATIVE
                        self._uc.mem_write(r_off, struct.pack("<Q", self.BASE + rel["r_addend"]))
                    elif r_type in (1025, 1026, 257):  # GLOB_DAT, JUMP_SLOT, ABS64
                        sym = syms[rel["r_info_sym"]]
                        val = self._sym_addrs.get(sym.name, 0) + rel["r_addend"]
                        self._uc.mem_write(r_off, struct.pack("<Q", val))

        self._uc.mem_write(self.JNI, struct.pack("<Q", self.JNI + 0x100))
        for idx in range(256):
            haddr = self.JNI + 0x2000 + idx * 4
            self._uc.mem_write(self.JNI + 0x100 + idx * 8, struct.pack("<Q", haddr))
            self._uc.mem_write(haddr, self.ARM64_RET)
            self._jni_hooks[haddr] = idx

        self._uc.hook_add(UC_HOOK_CODE, self._on_hook, begin=self.STUB, end=self.STUB + 0x10000)
        self._uc.hook_add(UC_HOOK_CODE, self._on_hook, begin=self.JNI + 0x2000, end=self.JNI + 0x3000)

    def _alloc(self, size: int) -> int:
        aligned = (max(1, int(size)) + 15) & ~15
        if self._heap_ptr + aligned > self.HEAP + self.HEAP_SIZE:
            raise MemoryError("Emulated heap exhausted")
        ptr = self._heap_ptr
        self._heap_ptr += aligned
        return ptr

    def _read_cstr(self, addr: int) -> bytes:
        out = bytearray()
        while True:
            b = self._uc.mem_read(addr + len(out), 1)[0]
            if b == 0:
                break
            out.append(b)
        return bytes(out)

    def _add_jobj(self, value: Any) -> int:
        jid = self._next_jid
        self._next_jid += 8
        self._j_objs[jid] = value
        return jid

    def _on_hook(self, uc: Uc, addr: int, _size: int, _user: Any) -> None:
        name = self._stub_map.get(addr)
        if name is not None:
            x0 = uc.reg_read(UC_ARM64_REG_X0)
            x1 = uc.reg_read(UC_ARM64_REG_X1)
            x2 = uc.reg_read(UC_ARM64_REG_X2)
            if name == "malloc":
                uc.reg_write(UC_ARM64_REG_X0, self._alloc(x0))
            elif name == "calloc":
                total = max(1, x0 * x1)
                ptr = self._alloc(total)
                uc.mem_write(ptr, bytes(total))
                uc.reg_write(UC_ARM64_REG_X0, ptr)
            elif name == "free":
                pass
            elif name == "memcpy":
                if x2 > 0:
                    uc.mem_write(x0, bytes(uc.mem_read(x1, x2)))
                uc.reg_write(UC_ARM64_REG_X0, x0)
            elif name == "memset":
                if x2 > 0:
                    uc.mem_write(x0, bytes([x1 & 0xFF]) * x2)
                uc.reg_write(UC_ARM64_REG_X0, x0)
            elif name == "strcmp":
                a, b = self._read_cstr(x0), self._read_cstr(x1)
                uc.reg_write(UC_ARM64_REG_X0, 0 if a == b else (1 if a > b else 0xFFFFFFFFFFFFFFFF))
            elif name == "strchr":
                s = self._read_cstr(x0)
                pos = s.find(bytes([x1 & 0xFF]))
                uc.reg_write(UC_ARM64_REG_X0, x0 + pos if pos >= 0 else 0)
            elif name == "strtoul":
                s = self._read_cstr(x0).decode("ascii", "ignore").strip()
                base = x2 if x2 else 10
                val = int(s, base) if s else 0
                uc.reg_write(UC_ARM64_REG_X0, val & 0xFFFFFFFFFFFFFFFF)
            elif name == "__android_log_print":
                uc.reg_write(UC_ARM64_REG_X0, 0)
            elif name in ("getpid", "random", "srandom", "gettimeofday", "__cxa_finalize"):
                uc.reg_write(UC_ARM64_REG_X0, 1)
            elif name == "__stack_chk_fail":
                raise RuntimeError("Emulated stack check failed")
            else:
                raise RuntimeError(f"Unhandled libc import: {name}")
            return

        jidx = self._jni_hooks.get(addr)
        if jidx is not None:
            x1 = uc.reg_read(UC_ARM64_REG_X1)
            x2 = uc.reg_read(UC_ARM64_REG_X2)
            x3 = uc.reg_read(UC_ARM64_REG_X3)
            x4 = uc.reg_read(UC_ARM64_REG_X4)
            if jidx == 168:  # GetStringUTFLength
                uc.reg_write(UC_ARM64_REG_X0, len(self._j_objs[x1]))
            elif jidx == 169:  # GetStringUTFChars
                raw = self._j_objs[x1]
                ptr = self._alloc(len(raw) + 1)
                uc.mem_write(ptr, raw + b"\x00")
                if x2:
                    uc.mem_write(x2, b"\x00")
                uc.reg_write(UC_ARM64_REG_X0, ptr)
            elif jidx == 170:  # ReleaseStringUTFChars
                pass
            elif jidx == 171:  # GetArrayLength
                uc.reg_write(UC_ARM64_REG_X0, len(self._j_objs[x1]))
            elif jidx == 176:  # NewByteArray
                uc.reg_write(UC_ARM64_REG_X0, self._add_jobj(bytearray(x1)))
            elif jidx == 184:  # GetByteArrayElements
                raw = bytes(self._j_objs[x1])
                ptr = self._alloc(len(raw) + 16)
                uc.mem_write(ptr, raw)
                if x2:
                    uc.mem_write(x2, b"\x00")
                uc.reg_write(UC_ARM64_REG_X0, ptr)
            elif jidx == 192:  # ReleaseByteArrayElements
                if x3 != 2:  # not JNI_ABORT
                    self._j_objs[x1] = bytearray(uc.mem_read(x2, len(self._j_objs[x1])))
            elif jidx == 200:  # GetByteArrayRegion
                uc.mem_write(x4, bytes(self._j_objs[x1][x2 : x2 + x3]))
            elif jidx == 208:  # SetByteArrayRegion
                self._j_objs[x1][x2 : x2 + x3] = bytes(uc.mem_read(x4, x3))
            else:
                raise RuntimeError(f"Unhandled JNI table index: {jidx}")

    def call_bytes_fn(self, symbol: str, data: bytes, key_str: str, iv: bytes) -> bytes:
        with self._lock:
            # Reset ephemeral per-call arena so long-running sessions never leak heap.
            self._heap_ptr = self._heap_start
            self._j_objs.clear()
            self._next_jid = 0x1000

            j_data = self._add_jobj(bytearray(data))
            j_key = self._add_jobj(key_str.encode("utf-8"))
            j_iv = self._add_jobj(bytearray(iv))
            self._uc.reg_write(UC_ARM64_REG_SP, self.STACK + 0x80000)
            self._uc.reg_write(UC_ARM64_REG_X0, self.JNI)
            self._uc.reg_write(UC_ARM64_REG_X1, 0)
            self._uc.reg_write(UC_ARM64_REG_X2, j_data)
            self._uc.reg_write(UC_ARM64_REG_X3, j_key)
            self._uc.reg_write(UC_ARM64_REG_X4, j_iv)
            self._uc.reg_write(UC_ARM64_REG_LR, self.RET_ADDR)
            self._uc.emu_start(self._sym_addrs[symbol], self.RET_ADDR)
            ret_id = self._uc.reg_read(UC_ARM64_REG_X0)
            return bytes(self._j_objs[ret_id])


class WatchChannel:
    def __init__(self, assets_dir: Path) -> None:
        self.assets_dir = assets_dir
        self._pre = json.loads((assets_dir / "predata_tables.json").read_text(encoding="utf-8"))
        self._keys = json.loads((assets_dir / "wb_keys.json").read_text(encoding="utf-8"))
        self._engine = _Arm64WbskEngine(assets_dir / "libwbsk_crypto_tool.so")

    def _map_bytes(self, data: bytes, table: str) -> bytes:
        t = self._pre[table]
        return bytes(t[b] for b in data)

    def _in1(self, data: bytes) -> bytes:
        t = self._pre["T_PRE_DATA_IN1"]
        out = bytearray(len(data) + 256)
        for i, b in enumerate(data):
            out[i] = t[b]
        return bytes(out)

    def _out1(self, data: bytes, n0: int) -> bytes:
        t = self._pre["T_PRE_DATA_OUT1"]
        out = bytes(t[data[k]] for k in range(n0))
        pad = out[-1] or 256
        return out[: n0 - pad] if n0 > pad else out

    @staticmethod
    def append_field(body: str, key: str, value: str) -> str:
        if body.endswith("]"):
            return f'{body[:-2]},"{key}":"{value}"}}]'
        if body.endswith("}"):
            return f'{body[:-1]},"{key}":"{value}"}}'
        return body

    @classmethod
    def wrap_device(cls, body: str, device: dict[str, str] | None = None, service_time: str | None = None) -> str:
        d = dict(DEVICE_DEFAULT)
        if device:
            d.update(device)
        st = service_time or str(int(time.time() * 1000))
        b = body
        for k in ("ostype", "imei", "mac", "model", "sdk"):
            b = cls.append_field(b, k, d.get(k, ""))
        b = cls.append_field(b, "serviceTime", st)
        b = cls.append_field(b, "mod", d.get("mod", ""))
        b = cls.append_field(b, "checkcode", WatchCipher.obf_md5(b))
        return b

    def encrypt(self, msg: str, prefix: str = "F", device: dict[str, str] | None = None, service_time: str | None = None) -> str:
        variant = 1 if prefix == "S" else 0
        body = self.wrap_device(msg, device, service_time)
        x = self._map_bytes(body.encode("utf-8"), "T_PRE_DATA_IN0")
        y = self._engine.call_bytes_fn(
            "Java_com_wbsk_CryptoTool_aesEncryptByteArr",
            x,
            self._keys[f"wb_enc{variant}"],
            self._map_bytes(ZERO16, "T_PRE_IV0"),
        )
        return prefix + b64e(self._map_bytes(y, "T_PRE_DATA_OUT0"))

    def decrypt(self, cipher: str) -> str:
        if not cipher:
            return ""
        head = cipher[0]
        variant = 1 if head == "S" else 0
        b64 = cipher[1:] if head in ("F", "S") else cipher
        c_bytes = b64d(b64)
        x = self._in1(c_bytes)
        y = self._engine.call_bytes_fn(
            "Java_com_wbsk_CryptoTool_aesDecryptByteArr",
            x,
            self._keys[f"wb_dec{variant}"],
            self._map_bytes(ZERO16, "T_PRE_IV1"),
        )
        return self._out1(y, len(c_bytes)).decode("utf-8")

    def selftest(self) -> str:
        errs: list[str] = []
        cipher_err = WatchCipher.selftest()
        if cipher_err:
            errs.append(cipher_err)
        e1 = self.encrypt("hello", "F", None, "1758800000000")
        if e1 != "FsFbBBn9/qw4cYEF9S1Jk6w==":
            errs.append("ct.b(hello) mismatch")
        if self.decrypt(e1) != "hello":
            errs.append("ct.c(roundtrip) mismatch")
        wrapped = self.wrap_device('{"a":1}', None, "1758800000000")
        expected_wrapped = (
            '{"a":1,"ostype":"and","imei":"BANGCLE01234","mac":"00:00:00:00:00:00",'
            '"model":"WATCH","sdk":"35","serviceTime":"1758800000000","mod":"Xiaomi",'
            '"checkcode":"9991925181762596d46bc8da347d2fff"}'
        )
        if wrapped != expected_wrapped:
            errs.append("wrapDevice mismatch")
        return "; ".join(errs)


class WatchApiClient:
    BASE = "https://dilinkwatchapp-cn.byd.auto/"
    P_CREATE_QR = "watch/watchApp/login/watchLogin/createQrCode"
    P_TIME = "watch/watchApp/login/watchLogin/getServerCurrentTime"
    P_QR_STATUS = "watch/watchApp/login/watchLogin/getQRCodeStatus"
    P_TOKEN = "watch/watchApp/login/watchLogin/getToken"
    P_VEHICLE = "watch/watchApp/login/watchLogin/getVehicleInfo"
    P_BLUE = "watch/discern/bluetooth/getWatchBlueInfo"
    WATCH_APP_VERSION = "470"
    WATCH_OS = "ANDROID"

    def __init__(self, channel: WatchChannel, watch_imei: str | None = None, timeout: float = 20.0) -> None:
        self.channel = channel
        self.watch_imei = watch_imei or b64e(secrets.token_bytes(32))
        self.timeout = timeout
        self.time_base = 0
        self.sign_token: str | None = None
        self.encry_token: str | None = None
        self.app_channel: str | None = None
        self.identifier: str | None = None
        self.identifier_type: str | None = None
        self.objective: str | None = None
        self.vehicle_brand: str | None = None
        self.app_version: str = self.WATCH_APP_VERSION
        self.soft_type: str = "0"
        self.terminal_type: str | None = None

    def clear_session(self) -> None:
        self.sign_token = None
        self.encry_token = None
        self.app_channel = None
        self.identifier = None
        self.identifier_type = None
        self.objective = None
        self.vehicle_brand = None
        self.terminal_type = None

    def _req_ts(self) -> str:
        return str(self.time_base + int(time.time() * 1000))

    def _post(self, path: str, body_json: str) -> str:
        inner = self.channel.encrypt(body_json, "F")
        outer = py_json({"request": inner}).encode("utf-8")
        req = urllib.request.Request(
            self.BASE + path,
            data=outer,
            method="POST",
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "X-Request-id": f"android-{uuid_mod.uuid4()}",
                "User-Agent": "okhttp/4.9.1",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            raise WatchApiError(f"云端接口返回 HTTP {exc.code}") from exc
        except Exception as exc:
            raise WatchApiError(f"请求比亚迪云端失败：{exc}") from exc

    @staticmethod
    def _safe_json(text: str, *, allow_list: bool = False) -> dict[str, Any] | list[Any] | None:
        try:
            parsed = json.loads(text or "{}")
            return parsed if isinstance(parsed, dict) or (allow_list and isinstance(parsed, list)) else None
        except Exception:
            return None

    @staticmethod
    def _first_str(obj: dict[str, Any], keys: tuple[str, ...]) -> str | None:
        for k in keys:
            v = obj.get(k)
            if isinstance(v, str) and v:
                return v
        return None

    def _unwrap(self, raw: str) -> dict[str, Any]:
        res = self._safe_json(raw)
        if res is None:
            raise WatchApiError("云端响应格式异常")
        code = res.get("code")
        has_code = code is not None and str(code) != ""
        rd_outer = self._first_str(res, ("respondData", "response"))
        if has_code or not rd_outer:
            return res
        try:
            inner_txt = self.channel.decrypt(rd_outer)
        except Exception as exc:
            raise WatchApiError("云端外层解密失败") from exc
        if not inner_txt:
            return res
        inner = self._safe_json(inner_txt)
        if inner is None:
            return res
        out = dict(inner)
        rd_in = self._first_str(inner, ("respondData", "response"))
        if rd_in:
            out["respondData"] = rd_in
        return out

    def _business(self, raw: str, aes_key: str, *, allow_list: bool = False) -> dict[str, Any] | list[Any]:
        res = self._unwrap(raw)
        code = "" if res.get("code") is None else str(res.get("code"))
        if code and code != "0":
            msg = str(res.get("message") or "")[:80]
            raise WatchApiError(f"云端拒绝（code={code}{('：' + msg) if msg else ''}）")
        rd = self._first_str(res, ("respondData",))
        if not rd:
            return {}
        plain = WatchCipher.aes256_cbc_decrypt_b64key(rd, aes_key)
        parsed = self._safe_json(plain, allow_list=allow_list)
        return {} if parsed is None else parsed

    def _body_watch_info(self, extra: dict[str, str] | None = None) -> str:
        tm: dict[str, str] = {
            "watchImei": self.watch_imei,
            "watchModel": "WATCH",
            "watchBrand": "byd",
            "watchName": "WATCH",
            "reqTimestamp": self._req_ts(),
            "watchAppVersion": self.WATCH_APP_VERSION,
            "watchOs": self.WATCH_OS,
        }
        if extra:
            tm.update(extra)
        tm["sign"] = WatchCipher.build_watch_sign(tm, self.watch_imei)
        return py_json(tm)

    def _body_params(
        self,
        inner_map: dict[str, str],
        enc_key: str,
        sign_key: str,
        with_identity: bool,
        with_app_channel: bool,
    ) -> str:
        encry_data = WatchCipher.aes256_cbc_encrypt_b64key(py_json(inner_map), enc_key)
        ts = self._req_ts()
        body: dict[str, str] = {
            "encryData": encry_data,
            "reqTimestamp": ts,
            "watchImei": self.watch_imei,
        }
        sign_map = dict(inner_map)
        sign_map["watchImei"] = self.watch_imei
        sign_map["reqTimestamp"] = ts
        if with_identity:
            sign_map["identifierType"] = "" if self.identifier_type is None else str(self.identifier_type)
            sign_map["objective"] = "" if self.objective is None else str(self.objective)
            sign_map["identifier"] = "" if self.identifier is None else str(self.identifier)
            sign_map["appChannel"] = "" if self.app_channel is None else str(self.app_channel)
            sign_map["vehicleBrand"] = "" if self.vehicle_brand is None else str(self.vehicle_brand)
        elif with_app_channel:
            sign_map["appChannel"] = "" if self.app_channel is None else str(self.app_channel)
        body["sign"] = WatchCipher.build_watch_sign(sign_map, sign_key)

        if with_identity:
            for k, v in (
                ("identifier", self.identifier),
                ("identifierType", self.identifier_type),
                ("objective", self.objective),
                ("vehicleBrand", self.vehicle_brand),
                ("appChannel", self.app_channel),
            ):
                if v is not None:
                    body[k] = str(v)
        elif with_app_channel and self.app_channel is not None:
            body["appChannel"] = str(self.app_channel)
        return py_json(body)

    def _body_login_params(self) -> str:
        inner: dict[str, str] = {
            "appVersion": str(self.app_version or ""),
            "softType": str(self.soft_type or ""),
        }
        if self.terminal_type and str(self.terminal_type).strip():
            inner["terminalType"] = str(self.terminal_type)
        return self._body_params(
            inner,
            self.encry_token or "",
            self.sign_token or self.watch_imei,
            with_identity=True,
            with_app_channel=True,
        )

    def server_time(self) -> None:
        body = self._body_watch_info({"objective": "", "identifier": ""})
        res = self._unwrap(self._post(self.P_TIME, body))
        rd = self._first_str(res, ("respondData",))
        if not rd:
            return
        obj = self._safe_json(WatchCipher.aes256_cbc_decrypt_b64key(rd, self.watch_imei))
        if not obj:
            return
        try:
            st = int(str(obj.get("serverTime") or "0"))
            span = int(str(obj.get("timeSpan") or "0"))
        except ValueError:
            return
        if st:
            diff = st - int(time.time() * 1000)
            if abs(diff) <= span:
                diff = 0
            self.time_base = diff

    def create_qr_code(self) -> dict[str, Any]:
        return self._business(self._post(self.P_CREATE_QR, self._body_watch_info()), self.watch_imei)

    def qr_code_status(self, qr_uuid: str) -> dict[str, Any]:
        body = self._body_params({"uuid": qr_uuid}, self.watch_imei, self.watch_imei, False, False)
        st = self._business(self._post(self.P_QR_STATUS, body), self.watch_imei)
        ch = str(st.get("appChannel") or "").strip()
        if ch:
            self.app_channel = ch
        return st

    def get_token(self, qr_uuid: str) -> dict[str, Any]:
        body = self._body_params({"uuid": qr_uuid}, self.watch_imei, self.watch_imei, False, True)
        info = self._business(self._post(self.P_TOKEN, body), self.watch_imei)
        for field, attr in (
            ("signToken", "sign_token"),
            ("encryToken", "encry_token"),
            ("appChannel", "app_channel"),
            ("identifier", "identifier"),
            ("identifierType", "identifier_type"),
            ("objective", "objective"),
            ("vehicleBrand", "vehicle_brand"),
            ("appVersion", "app_version"),
            ("softType", "soft_type"),
            ("terminalType", "terminal_type"),
        ):
            val = info.get(field)
            if val is not None and str(val) != "":
                setattr(self, attr, str(val))
        return info

    def vehicle_info(self) -> dict[str, Any] | list[Any]:
        if not self.encry_token:
            raise WatchApiError("缺少手表会话令牌")
        return self._business(self._post(self.P_VEHICLE, self._body_login_params()), self.encry_token, allow_list=True)

    def watch_blue_info(self) -> dict[str, Any] | list[Any]:
        if not self.encry_token:
            raise WatchApiError("缺少手表会话令牌")
        return self._business(self._post(self.P_BLUE, self._body_login_params()), self.encry_token, allow_list=True)


def normalize_dk(raw: Any) -> str:
    if not isinstance(raw, str):
        return ""
    cleaned = re.sub(r"[\s:-]+", "", raw)
    return cleaned.lower() if re.fullmatch(r"(?:[0-9a-fA-F]{2}){1,32}", cleaned) else ""


def normalize_dk_mac(raw: Any) -> str:
    if not isinstance(raw, str) or not re.fullmatch(r"[0-9a-fA-F:\s-]+", raw):
        return ""
    mac = normalize_mac(raw)
    return "" if mac == "FF:FF:FF:FF:FF:FF" else mac


def parse_uint(raw: Any, maximum: int) -> int | None:
    if isinstance(raw, str):
        digits = raw.strip()
        if not re.fullmatch(r"[0-9]+", digits):
            return None
        digits = digits.lstrip("0") or "0"
        if len(digits) > len(str(maximum)):
            return None
        raw = int(digits)
    return raw if type(raw) is int and 0 <= raw <= maximum else None


def parse_expire_ms(raw: Any) -> int | None:
    if isinstance(raw, float) and raw.is_integer():
        raw = int(raw)
    return parse_uint(raw, 2**53 - 1)


def _watch_paths(payload: Any):
    pending = [(payload, ())]
    while pending:
        node, parents = pending.pop()
        if isinstance(node, dict):
            path = (node, *parents)
            yield path
            pending.extend((child, path) for child in reversed(node.values()))
        elif isinstance(node, list):
            pending.extend((child, parents) for child in reversed(node))


def _first_watch_value(records, keys, parse):
    for record in records:
        for key in keys:
            if key in record:
                value = parse(record[key])
                if value is not None and value != "":
                    return value
    return None


def _watch_text(raw: Any) -> str:
    return raw.strip() if isinstance(raw, str) else ""


def extract_watch_material(vehicle_info: Any, blue_info: Any) -> dict[str, Any]:
    vehicle_paths = list(_watch_paths(vehicle_info))
    blue_paths = list(_watch_paths(blue_info))
    vehicle = [path[0] for path in vehicle_paths]
    blue = [path[0] for path in blue_paths]
    records = vehicle + blue

    # A nested DK may rely on its parent. Do not mix fields from an
    # unrelated response, and stop on conflicting issuances.
    issuance = [path for path in vehicle_paths + blue_paths if any(normalize_dk(path[0].get(k)) for k in DK_KEYS)]
    issuers = [path[0] for path in issuance]
    secrets_seen = {v for r in issuers for k in DK_KEYS if (v := normalize_dk(r.get(k)))}
    dk = next(iter(secrets_seen), "")
    parents = []
    for owner, *ancestors in issuance:
        own_mac = _first_watch_value([owner], MAC_KEYS, normalize_dk_mac)
        own_vin = _first_watch_value([owner], VIN_KEYS, _watch_text)
        for ancestor in ancestors:
            mac = _first_watch_value([ancestor], MAC_KEYS, normalize_dk_mac)
            vin = _first_watch_value([ancestor], VIN_KEYS, _watch_text)
            if (own_mac and mac and own_mac != mac) or (own_vin and vin and own_vin != vin):
                break
            parents.append(ancestor)
    conflict = len(secrets_seen) > 1

    def issued(keys, parse):
        nonlocal conflict
        if not issuers:
            return _first_watch_value(records, keys, parse)
        supplied = [r[k] for r in issuers for k in keys if k in r and r[k] is not None and r[k] != ""]
        raw = supplied or [r[k] for r in parents for k in keys if k in r]
        choices = {value for v in raw if (value := parse(v)) is not None and value != ""}
        if len(choices) > 1:
            conflict = True
        return next(iter(choices), None)

    byte_value = lambda raw: parse_uint(raw, 255)
    slot = issued(SLOT_KEYS, byte_value)
    protocol = issued(PROTO_KEYS, byte_value)
    reports_dk = any(byte_value(record.get(key)) == 1 for record in records for key in PROTO_KEYS)
    if not dk and reports_dk:
        protocol = 1
    protocol_state = _first_watch_value(issuers + records, STATE_KEYS, byte_value)
    pwd = _first_watch_value(records, PWD_KEYS, lambda raw: resolve_pwd28_hex(_watch_text(raw))) or ""
    dk_fields = [record[key] for record in records for key in DK_KEYS if key in record]
    empty_dk = any(value is None or (isinstance(value, str) and value.strip().lower() in ("", "null"))
                   for value in dk_fields)
    if dk:
        family = "dk"
    elif pwd:
        family = "legacy"
    elif protocol == 1 or empty_dk:
        family = "dk_unissued"
    else:
        family = "unknown"

    parse_mac = normalize_dk_mac if dk else lambda raw: normalize_mac(_watch_text(raw))
    mac = issued(MAC_KEYS, parse_mac) or ""
    expiry = issued(EXPIRY_KEYS, lambda x: parse_expire_ms(x) or None)
    expiry_text = issued(EXPIRY_KEYS, lambda raw: (
        raw.strip() if isinstance(raw, str) and re.fullmatch(r"\d{4}[-/]\d{2}[-/]\d{2}[Tt 0-9:.+Zz-]*", raw.strip())
        else ""
    )) if expiry is None else None
    if conflict:
        return {"keyFamily": "conflict", "family": "conflict", "diagnostics": {"keyFamily": "conflict"}}
    direct_phone = _first_watch_value(
        records, PHONE_KEYS, lambda raw: re.sub(r"\D+", "", str(raw)) if type(raw) in (str, int) else ""
    )
    cands = [direct_phone] if valid_phone(direct_phone) else []
    if family == "legacy":
        for src in (vehicle_info, blue_info):
            if src is not None:
                for match in PHONE_RE.findall(json.dumps(src, ensure_ascii=False)):
                    if match not in cands:
                        cands.append(match)

    # Only known schema keys and parsed scalars are safe to copy into diagnostics.
    vin = _first_watch_value(records, VIN_KEYS, _watch_text) or ""
    diagnostics = {
        "vehicleInfoKeys": sorted({key for record in vehicle for key in record.keys() & DIAGNOSTIC_KEYS}),
        "watchBlueInfoKeys": sorted({key for record in blue for key in record.keys() & DIAGNOSTIC_KEYS}),
        "authBluetoothProtocol": protocol,
        "authBluetoothProtocolState": protocol_state,
        "hasDkField": bool(dk_fields),
        "hasDk": bool(dk),
        "dkHexLen": len(dk),
        "hasKeySlot": slot is not None,
        "keySlot": slot,
        "hasMac": bool(mac),
        "hasLegacyPwd": bool(pwd),
        "hasPhone": bool(cands),
        "vinLength": len(vin),
    }
    return {
        "keyFamily": family,
        "family": family,
        "carMac": mac,
        "dk": dk,
        "dkHexLen": len(dk),
        "keySlot": slot,
        "protocol": 1 if dk and protocol is None else protocol,
        "expireTime": expiry,
        "expireTimeText": expiry_text,
        "modelName": _first_watch_value(records, MODEL_KEYS, _watch_text),
        "password28Hex": pwd,
        "ownerPhone": cands[0] if cands else "",
        "phoneCandidates": cands,
        "diagnostics": diagnostics,
    }


def render_qr_svg_data_uri(payload: str) -> str:
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=8,
        border=3,
    )
    qr.add_data(payload)
    qr.make(fit=True)
    img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
    buf = io.BytesIO()
    img.save(buf)
    return "data:image/svg+xml;base64," + b64e(buf.getvalue())


class WatchQrSessionManager:
    """Single-flight background session for BYD Watch QR scanning on PC."""

    POLL_SEC = 2.5
    ROUND_SEC = 110.0
    MAX_ROUNDS = 4

    def __init__(self, assets_dir: Path, client_factory: Any = None) -> None:
        self._assets_dir = assets_dir
        self._client_factory = client_factory
        self._channel: WatchChannel | None = None
        self._lock = threading.Lock()
        self._gen = 0
        self._stop_event = threading.Event()
        self._state: dict[str, Any] = {
            "state": "idle",
            "message": "尚未开始扫码。",
            "error": False,
            "qrSvg": "",
            "round": 0,
            "material": None,
        }

    def ensure_channel(self) -> WatchChannel:
        with self._lock:
            if self._channel is None:
                self._channel = WatchChannel(self._assets_dir)
            return self._channel

    def selftest(self) -> dict[str, Any]:
        ch = self.ensure_channel()
        err = ch.selftest()
        if err:
            raise RuntimeError(f"Watch QR selftest failed: {err}")
        svg = render_qr_svg_data_uri(QR_PREFIX + "SELFTEST-0123456789ABCDEF")
        if not svg.startswith("data:image/svg+xml;base64,"):
            raise RuntimeError("QR SVG generation failed")
        return {"ok": True, "cipherAndChannel": "PASS", "qrSvgBytes": len(svg)}

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            return dict(self._state)

    def start(self) -> dict[str, Any]:
        with self._lock:
            self._gen += 1
            my_gen = self._gen
            self._stop_event.set()
            stop_ev = threading.Event()
            self._stop_event = stop_ev
            self._state = {
                "state": "running",
                "message": "正在初始化比亚迪手表加密通道…",
                "error": False,
                "qrSvg": "",
                "round": 0,
                "material": None,
            }
        threading.Thread(target=self._run, args=(my_gen, stop_ev), daemon=True).start()
        return self.snapshot()

    def cancel(self) -> dict[str, Any]:
        with self._lock:
            self._gen += 1
            self._stop_event.set()
            self._state = {
                "state": "idle",
                "message": "已取消扫码。",
                "error": False,
                "qrSvg": "",
                "round": 0,
                "material": None,
            }
            return dict(self._state)

    def _update(self, my_gen: int, **kwargs: Any) -> bool:
        with self._lock:
            if self._gen != my_gen:
                return False
            self._state.update(kwargs)
            return True

    def _is_current(self, my_gen: int, stop_ev: threading.Event) -> bool:
        with self._lock:
            return self._gen == my_gen and not stop_ev.is_set()

    def _run(self, my_gen: int, stop_ev: threading.Event) -> None:
        try:
            channel = self.ensure_channel()
            err = channel.selftest()
            if err:
                self._update(my_gen, state="error", message=f"加密通道自检失败：{err}", error=True, qrSvg="")
                return

            for rnd in range(1, self.MAX_ROUNDS + 1):
                if not self._is_current(my_gen, stop_ev):
                    return
                client = self._client_factory(channel) if self._client_factory else WatchApiClient(channel)
                try:
                    try:
                        client.server_time()
                    except Exception:
                        pass
                    if not self._is_current(my_gen, stop_ev):
                        return
                    self._update(my_gen, state="running", message=f"正在向比亚迪云端申请授权二维码（第 {rnd} 轮）…", error=False, round=rnd)
                    try:
                        qr_info = client.create_qr_code()
                    except Exception as exc:
                        self._update(my_gen, message=f"申请二维码失败：{exc}，稍后重试…", error=True)
                        stop_ev.wait(3.0)
                        continue
                    qr_uuid = str(qr_info.get("uuid") or "").strip()
                    if not qr_uuid:
                        self._update(my_gen, message="云端未返回二维码会话，稍后重试…", error=True)
                        stop_ev.wait(3.0)
                        continue
                    svg_uri = render_qr_svg_data_uri(QR_PREFIX + qr_uuid)
                    self._update(
                        my_gen,
                        state="qr_ready",
                        qrSvg=svg_uri,
                        round=rnd,
                        error=False,
                        message="请用手机上的「比亚迪官方 App」（安卓/iOS 均可）直接扫描屏幕上的二维码并点击确认。",
                    )

                    deadline = time.monotonic() + self.ROUND_SEC
                    confirmed = False
                    while time.monotonic() < deadline:
                        if not self._is_current(my_gen, stop_ev):
                            return
                        try:
                            st = client.qr_code_status(qr_uuid)
                            cs = str(st.get("codeStatus") or "")
                            if client.app_channel:
                                confirmed = True
                                break
                            if cs and cs != "0":
                                self._update(my_gen, message=f"等待手机确认中（状态 {cs}）…", error=False)
                        except Exception:
                            pass
                        stop_ev.wait(self.POLL_SEC)
                    if not confirmed:
                        self._update(my_gen, message="二维码已过期，正在自动刷新…", error=False)
                        continue
                    if not self._is_current(my_gen, stop_ev):
                        return
                    self._update(my_gen, state="confirmed", message="手机已确认授权，正在换取手表会话…", error=False, qrSvg="")

                    token_ok = False
                    for attempt in range(1, 4):
                        if not self._is_current(my_gen, stop_ev):
                            return
                        try:
                            client.get_token(qr_uuid)
                            token_ok = True
                            break
                        except Exception as exc:
                            if attempt == 3:
                                self._update(my_gen, message=f"换取会话失败：{exc}", error=True)
                            stop_ev.wait(1.5)
                    if not token_ok:
                        continue

                    self._update(my_gen, message="正在拉取车辆蓝牙钥匙资料…", error=False)
                    for _ in range(3):
                        if not self._is_current(my_gen, stop_ev):
                            return
                        try:
                            v = client.vehicle_info()
                        except Exception:
                            v = None
                        try:
                            w = client.watch_blue_info()
                        except Exception:
                            w = None
                        material = extract_watch_material(v, w)
                        if material["keyFamily"] != "unknown":
                            break
                        stop_ev.wait(1.5)

                    family = material["keyFamily"]
                    success = family in ("dk", "legacy")
                    messages = {
                        "dk": "扫码成功！已自动获取新钥匙资料，请核对后一键写入开发板。",
                        "legacy": "扫码成功！已自动获取老钥匙资料，请核对后一键写入开发板。",
                        "dk_unissued": DK_UNISSUED_MESSAGE,
                        "conflict": "检测到相互冲突的钥匙资料，已停止回填。请确认车辆后重新扫码。",
                        "unknown": "授权已确认，但云端未返回可用蓝牙钥匙资料，请先在官方 App 开通蓝牙钥匙后再试。",
                    }
                    message = messages[family]
                    if family == "dk" and material["keySlot"] is None:
                        message += "云端未返回密钥槽位，请手动填写后再写入。"
                    self._update(
                        my_gen,
                        state="success" if success else "error",
                        error=not success,
                        qrSvg="",
                        material=material,
                        message=message,
                    )
                    return
                finally:
                    client.clear_session()

            if self._is_current(my_gen, stop_ev):
                self._update(my_gen, state="error", error=True, qrSvg="", message="二维码连续多次超时未确认，请点击重新生成。")
        except Exception as exc:
            self._update(my_gen, state="error", error=True, qrSvg="", message=f"扫码流程异常：{exc}")


def _validate_private_ipv4(ip: str) -> str:
    cleaned = (ip or "").strip()
    try:
        addr = ipaddress.IPv4Address(cleaned)
    except ValueError as exc:
        raise ValueError("请输入有效的局域网 IPv4 地址（例如 192.168.4.1 或 192.168.x.x）。") from exc
    if not (addr.is_private and not addr.is_loopback and not addr.is_link_local):
        raise ValueError("出于安全限制，仅允许向私有局域网 IPv4 地址推送钥匙。")
    return str(addr)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "禁止重定向", headers, fp)


class BoardDisconnected(RuntimeError):
    """A write may have reached the board before its response was lost."""


def _board_request(ip: str, path: str, lan_code: str, method: str = "GET", body: bytes | None = None,
                   content_type: str | None = None, timeout: float = 15.0,
                   write_check: str | None = None) -> dict[str, Any]:
    host = _validate_private_ipv4(ip)
    headers = {"X-QCBY-Local": "1"}
    if write_check:
        headers["X-QCBY-Write"] = write_check
    if host != "192.168.4.1":
        if not (lan_code or "").strip():
            raise ValueError("局域网模式必须填写开发板访问口令。")
        token = b64e(f"admin:{lan_code.strip()}".encode("utf-8"))
        headers["Authorization"] = f"Basic {token}"
    if content_type:
        headers["Content-Type"] = content_type
    req = urllib.request.Request(f"http://{host}{path}", data=body, method=method, headers=headers)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoRedirect())
    try:
        with opener.open(req, timeout=timeout) as resp:
            raw = resp.read(65537)
            if len(raw) > 65536:
                raise RuntimeError("开发板响应过长，无法确认结果。")
            parsed = json.loads(raw.decode("utf-8"))
            if not isinstance(parsed, dict):
                raise RuntimeError("开发板响应异常，无法确认结果。")
            return parsed
    except urllib.error.HTTPError as exc:
        if exc.code == 401:
            raise ValueError("开发板拒绝访问，请核对局域网访问口令。") from exc
        # Never relay a device's raw response. It may echo submitted credentials.
        raise RuntimeError(f"开发板拒绝请求（HTTP {exc.code}），请核对配置和固件。") from exc
    except (ValueError, UnicodeError) as exc:
        raise RuntimeError("开发板响应无效，无法确认结果。") from exc
    except (OSError, http.client.HTTPException) as exc:
        raise BoardDisconnected("未收到完整回包，请检查开发板网络。") from exc


def check_write_support(status, *, submitted=False):
    if status.get("keyStorageReady") is False:
        raise RuntimeError("开发板钥匙存储待恢复，请重启开发板并检查状态。")
    if (type(status.get("keyWriteVersion")) is not int or status["keyWriteVersion"] != 1
            or status.get("keyStorageReady") is not True):
        if submitted:
            raise RuntimeError("本次已提交，但缺少有效校验回包。请核对板上配置。")
        raise RuntimeError("当前固件不支持写入校验，请先升级开发板至 v2.3.0 或更新版本。未发送钥匙。")


def resolve_address_type(requested, current, mac):
    if type(requested) is int and requested in (0, 1):
        return requested
    if type(requested) is not int or requested != -1:
        raise ValueError("车机地址类型无效。")
    if not isinstance(current, dict) or type(current.get("carMac")) is not str:
        raise RuntimeError("无法读取原车机地址，请确认开发板配置。")
    if current["carMac"].upper() != mac:
        return 0
    addr = current.get("carAddrType")
    if type(addr) is not int or addr not in (0, 1):
        raise RuntimeError("无法读取原车机地址类型，请明确选择 Public 或 Random。")
    return addr


def verified_key_write(ip, lan_code, family, payload, content_type, canonical, expected):
    write_id = secrets.token_hex(16)
    tag = hmac.new(write_id.encode("ascii"), canonical.encode("ascii"), hashlib.sha256).hexdigest()

    def verify(reply, full_status):
        if not isinstance(reply, dict):
            raise RuntimeError("未确认写入，开发板回包格式异常。")
        check_write_support(reply, submitted=True)
        record = reply.get(family) if full_status else reply
        if (reply.get("keyWriteId") != write_id or reply.get("keyFamily") != family
                or full_status and reply.get("activeKey") != family
                or not full_status and family == "legacy" and reply.get("ok") is not True
                or not isinstance(record, dict)):
            raise RuntimeError("未确认本次写入或钥匙未启用，请核对开发板当前配置。")
        for key, value in expected.items():
            if key not in record or type(record[key]) is not type(value) or record[key] != value:
                raise RuntimeError(f"开发板回读不一致（{key}），未确认写入，请核对当前配置。")

    try:
        receipt = _board_request(ip, f"/api/{family}/config", lan_code, method="POST", body=payload,
                                 content_type=content_type, timeout=15.0, write_check=f"{write_id}.{tag}")
    except BoardDisconnected:
        # Query exactly once. A matching fresh receipt also resolves a lost reply.
        pass
    else:
        verify(receipt, False)
    try:
        after = _board_request(ip, "/api/status", lan_code, timeout=10.0)
    except (ValueError, RuntimeError) as exc:
        raise RuntimeError("已提交写入，状态回读失败，结果待确认。未自动重发。") from exc
    verify(after, True)
    return after


def push_dk_to_board(ip, lan_code, config):
    before = _board_request(ip, "/api/status", lan_code, timeout=10.0)
    check_write_support(before)
    mac = config["carMac"]
    addr = resolve_address_type(config["carAddrType"], before.get("dk"), mac)
    config = dict(config, carAddrType=addr, verify=True)
    args = f"{config['keySlot']}|{config['protocol']}|{config['expireTime'] or 0}"
    expected = {k: config[k] for k in ("carMac", "carAddrType", "keySlot", "protocol", "expireTime")}
    expected.update(ready=True, active=True, configured=True, dkLen=len(config["dk"]) // 2)
    verified_key_write(ip, lan_code, "dk", json.dumps(config).encode("ascii"), "application/json",
                       f"qcby-key-v1|dk|{mac}|{addr}|{args}|{config['dk']}", expected)
    return {"ok": True, "keyFamily": "dk", "active": True, "configured": True, "ready": True,
            "carAddrType": addr, "keySlot": config["keySlot"], "seedSkipped": True,
            "message": "新钥匙无需上传 bydseed.bin"}


def push_legacy_key_to_board(
    *,
    ip: str,
    lan_code: str,
    car_mac: str,
    owner_phone: str,
    password_28: str,
    ble_only: bool,
    seed_path: Path | None = None,
    car_addr_type: int = -1,
) -> dict[str, Any]:
    mac = normalize_dk_mac(car_mac)
    if not mac:
        raise ValueError("车机 MAC 格式无效，请输入 12 位十六进制字符。")
    phone = (owner_phone or "").strip()
    if not valid_phone(phone):
        raise ValueError("请输入 11 位车主手机号。")
    pwd = (password_28 or "").strip().upper()
    if not valid_password(pwd):
        raise ValueError("请输入 28 位十六进制蓝牙密码。")

    status = _board_request(ip, "/api/status", lan_code, method="GET", timeout=10.0)
    check_write_support(status)
    legacy_before = status.get("legacy") or {}
    addr = resolve_address_type(car_addr_type, legacy_before, mac)
    preconnect = not (legacy_before.get("carMac") == mac and legacy_before.get("preconnect") is False)
    seed_uploaded = False
    if not legacy_before.get("hasSeed"):
        if seed_path is None or not seed_path.is_file():
            raise RuntimeError("旧版开发板固件缺少种子表，且当前助手未内置 bydseed.bin；请先升级无种子表固件。")
        seed_bytes = seed_path.read_bytes()
        if len(seed_bytes) != SEED_SIZE or seed_bytes[:8] != SEED_MAGIC:
            raise RuntimeError("内置 bydseed.bin 校验失败。")
        _board_request(
            ip,
            "/api/legacy/seed",
            lan_code,
            method="POST",
            body=seed_bytes,
            content_type="application/octet-stream",
            timeout=45.0,
        )
        seed_uploaded = True

    mode = "ble_only" if ble_only else "ble_first"
    payload = (
        f"verify=1\nmode={mode}\n"
        f"car_mac={mac}\n"
        f"car_addr_type={addr}\n"
        f"uid11={phone}\n"
        f"pwd14={pwd}\n"
        f"preconnect={int(preconnect)}\n"
    ).encode("ascii")
    expected = dict(ready=True, active=True, hasSeed=True, hasUid=True, hasPwd=True, pwdLen=14,
                    carMac=mac, carAddrType=addr, preconnect=preconnect, mode=mode)
    verified = verified_key_write(
        ip, lan_code, "legacy", payload, "text/plain; charset=utf-8",
        f"qcby-key-v1|legacy|{mac}|{addr}|{mode}|{int(preconnect)}|{phone}|{pwd.lower()}", expected,
    )
    legacy_after = verified["legacy"]
    seed_mode = str(legacy_after.get("seedMode") or ("builtin" if legacy_after.get("seedSize") == 0 else "table"))
    return {
        "ok": True,
        "ready": True,
        "mode": mode,
        "active": True,
        "carAddrType": addr,
        "hasSeed": bool(legacy_after.get("hasSeed")),
        "seedMode": seed_mode,
        "seedUploaded": seed_uploaded,
        "partition": str((verified.get("firmware") or {}).get("partition") or ""),
    }
