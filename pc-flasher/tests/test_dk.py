import base64
import hashlib
import hmac
import io
import json
import tempfile
import threading
import time
import unittest
import urllib.error
from contextlib import redirect_stderr, redirect_stdout
from http.client import HTTPConnection
from pathlib import Path
from unittest.mock import Mock, patch

from bundles import FirmwareBundles, RESOURCE_ROOT
from flasher_app import LocalServer, Wizard
from watch_qr import WatchApiClient, WatchQrSessionManager, extract_watch_material


MAC = "AA:BB:CC:DD:EE:FF"
DK = "abcd1234" * 4
LEGACY_PWD = "A1B2" * 7
PHONE = "13800138000"
VIN = "L1234567890123456"
TOKEN = "mock-watch-token"
LAN_CODE = "fixture-lan-code"
EXPIRY = 1799999999000


class WatchMaterialTests(unittest.TestCase):
    def test_vehicle_info_only_issuance_survives_status_only_watch_response(self):
        material = extract_watch_material(
            {"modelName": "测试车型", "vin": VIN, "watchBlueToothKeyStatInfo": {
                "dk": "AB-CD:12 34", "empowerBluetoothKeyNo": "0", "bluetoothMacAddress": MAC.lower(),
            }},
            {"watchBluetoothInfo": {"dk": "", "keyNumber": None, "macAddress": "",
                                    "authBluetoothProtocol": "1", "authBluetoothProtocolState": "1"}},
        )
        self.assertEqual(material["keyFamily"], "dk")
        self.assertEqual((material["dk"], material["dkHexLen"], material["keySlot"]), ("abcd1234", 8, 0))
        self.assertEqual((material["carMac"], material["protocol"], material["modelName"]), (MAC, 1, "测试车型"))
        self.assertEqual(material["diagnostics"]["authBluetoothProtocolState"], 1)
        self.assertEqual(material["diagnostics"]["vinLength"], len(VIN))

    def test_watch_info_issues_dk_with_expiry_and_prefers_its_slot(self):
        for alias in ("dkey", "dk", "dKey", "digitalKey", "bluetoothDk", "watchDk"):
            with self.subTest(alias=alias):
                material = extract_watch_material(
                    {"dk": "invalid", "keyNumber": 20, "blueToothPassword": LEGACY_PWD},
                    [{"watchBluetoothDto": {alias: DK.upper(), "keyNumber": "255",
                                            "macAddress": "aabbccddeeff", "empowerExpireTime": str(EXPIRY)}}],
                )
                self.assertEqual(material["keyFamily"], "dk")
                self.assertEqual((material["dk"], material["keySlot"], material["carMac"]), (DK, 255, MAC))
                self.assertEqual(material["expireTime"], EXPIRY)

    def test_issuing_record_priority_and_conflict(self):
        first = {"carMac": "02:00:00:00:00:01", "keySlot": 7, "authBluetoothProtocol": 1}
        issued = {"carMac": MAC, "keySlot": 9, "dk": DK, "authBluetoothProtocol": 0}
        for previous in (first, dict(first, carMac=MAC)):
            material = extract_watch_material(previous, issued)
            self.assertEqual((material["carMac"], material["keySlot"], material["protocol"]), (MAC, 9, 0))
        partial = extract_watch_material(first, {"dk": DK})
        self.assertIsNone(partial["keySlot"])
        self.assertEqual(partial["carMac"], "")
        siblings = extract_watch_material(None, {"vehicles": [first, {"dk": DK, "carMac": MAC}]})
        self.assertIsNone(siblings["keySlot"])
        child = extract_watch_material(None, {"carMac": MAC, "keySlot": 9, "info": {"dk": DK}})
        self.assertEqual((child["carMac"], child["keySlot"]), (MAC, 9))
        for other in (dict(issued, dk="ff"), dict(issued, keySlot=10)):
            ambiguous = extract_watch_material(other, issued)
            self.assertEqual(ambiguous["keyFamily"], "conflict")
            self.assertNotIn(DK, json.dumps(ambiguous))

    def test_missing_slot_and_display_only_expiry(self):
        expiry = "2027-01-15T12:00:00+08:00"
        material = extract_watch_material([{"dk": DK, "keySlot": 256, "keyValidTo": expiry}], None)
        self.assertEqual(material["keyFamily"], "dk")
        self.assertIsNone(material["keySlot"])
        self.assertIsNone(material["expireTime"])
        self.assertEqual(material["expireTimeText"], expiry)
        self.assertFalse(material["diagnostics"]["hasKeySlot"])

    def test_legacy_and_unissued_classification(self):
        legacy = extract_watch_material({"phone": PHONE}, {
            "dk": "", "blueToothPassword": LEGACY_PWD.lower(), "btMacAddress": MAC.lower(),
            "authBluetoothProtocol": "0",
        })
        self.assertEqual(legacy["keyFamily"], "legacy")
        self.assertEqual((legacy["ownerPhone"], legacy["carMac"], legacy["password28Hex"]), (PHONE, MAC, LEGACY_PWD))
        for payload in ({"dk": ""}, {"dk": None}, {"dk": "abc", "authBluetoothProtocol": 1}):
            with self.subTest(payload=payload):
                self.assertEqual(extract_watch_material({}, payload)["keyFamily"], "dk_unissued")
        for invalid in ("abc", "a" * 66, "0x01", True):
            with self.subTest(invalid=invalid):
                self.assertEqual(extract_watch_material(None, {"dk": invalid})["keyFamily"], "unknown")

    def test_only_vehicle_business_responses_allow_top_level_lists(self):
        client = WatchApiClient(Mock())
        client.encry_token = "fixture-token"
        with (patch.object(client, "_body_login_params", return_value="fixture"),
              patch.object(client, "_post", return_value='{"code":0,"respondData":"fixture"}'),
              patch("watch_qr.WatchCipher.aes256_cbc_decrypt_b64key", return_value='[{"dk":"ab"}]')):
            self.assertEqual(client.vehicle_info(), [{"dk": "ab"}])
            self.assertEqual(client.watch_blue_info(), [{"dk": "ab"}])
            self.assertEqual(client._business('{"code":0,"respondData":"fixture"}', "fixture"), {})


class DkHttpTests(unittest.TestCase):
    def setUp(self):
        self.bundles = FirmwareBundles(RESOURCE_ROOT / "firmware-bundles")
        self.wizard = Wizard(self.bundles)
        self.server = LocalServer(self.wizard, RESOURCE_ROOT)
        worker = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        worker.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(worker.join, 2)
        self.addCleanup(self.server.shutdown)
        self.board = Mock()
        opener = patch("watch_qr.urllib.request.build_opener")
        opener.start().return_value.open.side_effect = self.board
        self.addCleanup(opener.stop)

    def request(self, path, body=None):
        conn = HTTPConnection("127.0.0.1", self.server.server_port, timeout=5)
        try:
            if body is None:
                conn.request("GET", path)
            else:
                conn.request("POST", path, json.dumps(body), {
                    "Content-Type": "application/json", "X-CSRF-Token": self.wizard.token,
                })
            response = conn.getresponse()
            return response.status, json.load(response)
        finally:
            conn.close()

    @staticmethod
    def json_response(data):
        return io.BytesIO(json.dumps(data).encode("utf-8"))

    def dk_body(self, **overrides):
        return {"ip": "192.168.50.11", "lanCode": LAN_CODE, "keyFamily": "dk",
                "carMac": MAC.lower(), "dk": DK.upper(), "keySlot": "0", **overrides}

    def responses(self, family="dk", previous=None, modify=None, update=None, lost=False, seed=True):
        common = dict(keyWriteVersion=1, keyStorageReady=True, keyWriteId="", keyFamily=family)
        default = dict(carMac="", carAddrType=0, hasSeed=seed)
        before = dict(common, **{family: previous or default})
        target = {}
        def handle(request, timeout):
            if request.selector == "/api/status":
                return self.json_response(target or before)
            if request.selector == "/api/legacy/seed":
                return self.json_response({"ok": True})
            write_id, tag = request.get_header("X-qcby-write").split(".")
            self.assertRegex(write_id, r"^[0-9a-f]{32}$")
            common["keyWriteId"] = write_id
            if family == "dk":
                body = json.loads(request.data)
                args = f"{body['keySlot']}|{body['protocol']}|{body['expireTime'] or 0}"
                canonical = f"qcby-key-v1|dk|{MAC}|{body['carAddrType']}|{args}|{DK}"
                record = dict(ready=True, active=True, configured=True, carMac=MAC, carAddrType=body["carAddrType"],
                              keySlot=body["keySlot"], protocol=body["protocol"], dkLen=16, expireTime=body["expireTime"])
            else:
                body = dict(line.split("=", 1) for line in request.data.decode().splitlines())
                args = f"{body['mode']}|{body['preconnect']}|{PHONE}|{LEGACY_PWD.lower()}"
                canonical = f"qcby-key-v1|legacy|{MAC}|{body['car_addr_type']}|{args}"
                record = dict(ready=True, active=True, hasSeed=True, hasUid=True, hasPwd=True, pwdLen=14,
                              seedMode="builtin", seedSize=0, mode=body["mode"], carMac=MAC,
                              carAddrType=int(body["car_addr_type"]), preconnect=body["preconnect"]=="1")
            self.assertEqual(tag, hmac.new(write_id.encode(), canonical.encode(), hashlib.sha256).hexdigest())
            target.update(common, activeKey=family, **{family: dict(record, **(update or {}))})
            if lost:
                raise ConnectionResetError()
            result = dict(common, ok=True, **record)
            result.update(modify or {})
            return self.json_response(result)
        self.board.side_effect = handle

    def test_dk_config_posts_json_with_lan_auth_and_skips_seed(self):
        self.responses()
        stdout, stderr = io.StringIO(), io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            status, result = self.request("/api/board/push-key", self.dk_body(carAddrType="1", expireTime=str(EXPIRY)))
        self.assertEqual(status, 200)
        self.assertTrue(result["ready"] and result["seedSkipped"])
        self.assertIn("新钥匙无需上传 bydseed.bin", result["message"])
        self.assertEqual([c.args[0].selector for c in self.board.call_args_list],
                         ["/api/status", "/api/dk/config", "/api/status"])
        request = self.board.call_args_list[1].args[0]
        self.assertEqual((request.method, request.selector), ("POST", "/api/dk/config"))
        self.assertEqual(request.get_header("X-qcby-local"), "1")
        self.assertEqual(request.get_header("Content-type"), "application/json")
        encoded_auth = base64.b64encode(f"admin:{LAN_CODE}".encode()).decode()
        self.assertEqual(request.get_header("Authorization"), f"Basic {encoded_auth}")
        self.assertEqual(json.loads(request.data), {
            "carMac": MAC, "carAddrType": 1, "keySlot": 0, "dk": DK,
            "protocol": 1, "expireTime": EXPIRY, "activate": True, "verify": True,
        })
        self.assertNotIn(DK, json.dumps(result) + stdout.getvalue() + stderr.getvalue())

    def test_dk_hotspot_clears_unavailable_expiry_and_checks_readiness(self):
        self.responses(modify={"ready": False})
        status, result = self.request("/api/board/push-key", self.dk_body(ip="192.168.4.1", lanCode="",
                                                                         expireTime="2027-01-15"))
        self.assertEqual(status, 502)
        self.assertIn("未确认", result["error"])
        request = self.board.call_args.args[0]
        self.assertIsNone(request.get_header("Authorization"))
        self.assertIsNone(json.loads(request.data)["expireTime"])
        self.assertEqual(json.loads(request.data)["carAddrType"], 0)

    def test_mismatches_fail_closed(self):
        for key, value in [("keySlot", 1), ("active", False), ("configured", False), ("dkLen", 12),
                           ("protocol", 0), ("expireTime", 1), ("carMac", None), ("carAddrType", True)]:
            for stage in ("modify", "update"):
                with self.subTest(key=key, stage=stage):
                    self.responses(**{stage: {key: value}})
                    status, result = self.request("/api/board/push-key", self.dk_body())
                    self.assertEqual(status, 502)
                    self.assertNotIn(DK, result["error"])
        for change in (dict(keyWriteId="stale"), dict(keyFamily="legacy")):
            self.responses(modify=change)
            self.assertEqual(self.request("/api/board/push-key", self.dk_body())[0], 502)

    def test_unknown_firmware_does_not_receive_credentials(self):
        self.board.return_value = self.json_response({"dk": {"ready": True}})
        status, result = self.request("/api/board/push-key", self.dk_body())
        self.assertEqual(status, 502)
        self.assertIn("升级", result["error"])
        self.board.assert_called_once()
        self.assertEqual(self.board.call_args.args[0].method, "GET")

    def test_recover_lost_receipt_and_preserve_random_address(self):
        self.responses(previous={"carMac": MAC, "carAddrType": 1}, lost=True)
        status, result = self.request("/api/board/push-key", self.dk_body())
        self.assertEqual((status, result["carAddrType"]), (200, 1))
        self.assertEqual([x.args[0].method for x in self.board.call_args_list], ["GET", "POST", "GET"])

    def test_invalid_dk_inputs_do_not_reach_board(self):
        for invalid in ({"dk": "abc"}, {"dk": "zz"}, {"dk": "ff" * 33}, {"carMac": "FFFF.FFFF.FFFF"},
                        {"keySlot": None}, {"keySlot": True}, {"keySlot": 256}, {"carAddrType": 2},
                        {"keyFamily": "unknown"}, {"ip": "8.8.8.8"}):
            with self.subTest(invalid=invalid):
                self.assertEqual(self.request("/api/board/push-key", self.dk_body(**invalid))[0], 400)
        self.board.assert_not_called()

    def test_board_http_error_cannot_echo_dk(self):
        self.board.side_effect = urllib.error.HTTPError(
            "http://192.168.50.11/api/dk/config", 400, "Bad Request", {}, io.BytesIO(DK.encode())
        )
        status, result = self.request("/api/board/push-key", self.dk_body())
        self.assertEqual(status, 502)
        self.assertNotIn(DK, result["error"])

    def test_legacy_default_still_uploads_missing_seed_and_verifies(self):
        with tempfile.TemporaryDirectory() as directory:
            seed_bytes = b"BYDSEED1" + bytes(262264)
            seed_path = Path(directory) / "bydseed.bin"
            seed_path.write_bytes(seed_bytes)
            orig_dir, orig_seed = self.bundles.directory, self.bundles.seed
            self.bundles.directory = Path(directory)
            self.bundles.seed = {
                "path": "bydseed.bin",
                "offset": "0x350000",
                "size": len(seed_bytes),
                "sha256": hashlib.sha256(seed_bytes).hexdigest(),
            }
            try:
                self.responses("legacy", seed=False)
                status, result = self.request("/api/board/push-key", {
                    "ip": "192.168.4.1", "carMac": MAC, "ownerPhone": PHONE, "password28Hex": LEGACY_PWD,
                })
                self.assertEqual(status, 200)
                self.assertTrue(result["seedUploaded"] and result["ready"])
                before, seed, config, after = [call.args[0] for call in self.board.call_args_list]
                self.assertEqual([(req.method, req.selector) for req in (before, seed, config, after)], [
                    ("GET", "/api/status"), ("POST", "/api/legacy/seed"),
                    ("POST", "/api/legacy/config"), ("GET", "/api/status"),
                ])
                self.assertEqual(seed.data, seed_bytes)
                self.assertIn(f"pwd14={LEGACY_PWD}\n".encode(), config.data)
            finally:
                self.bundles.directory = orig_dir
                self.bundles.seed = orig_seed

    def test_legacy_seedless_board_skips_seed_upload_even_without_seed_bundle(self):
        self.bundles.seed = None
        self.responses("legacy")
        status, result = self.request("/api/board/push-key", {
            "ip": "192.168.4.1", "carMac": MAC, "ownerPhone": PHONE,
            "password28Hex": LEGACY_PWD, "bleOnly": True,
        })
        self.assertEqual(status, 200)
        self.assertTrue(result["ready"] and result["hasSeed"] and not result["seedUploaded"])
        self.assertEqual(result["seedMode"], "builtin")
        before, config, after = [call.args[0] for call in self.board.call_args_list]
        self.assertEqual([(req.method, req.selector) for req in (before, config, after)], [
            ("GET", "/api/status"), ("POST", "/api/legacy/config"), ("GET", "/api/status"),
        ])
        self.assertIn(b"mode=ble_only\n", config.data)

    def test_dk_auth_proxies_empty_body_and_returns_board_result(self):
        failure = {"ok": False, "stage": "connect", "message": "timeout", "status": 0, "elapsedMs": 15000}
        self.board.return_value = self.json_response(failure)
        status, result = self.request("/api/board/test-dk-auth", {"ip": "192.168.4.1"})
        self.assertEqual((status, result), (200, failure))
        self.board.assert_called_once()
        request = self.board.call_args.args[0]
        self.assertEqual((request.method, request.selector, request.data), ("POST", "/api/dk/test-auth", b""))
        self.assertEqual(request.get_header("X-qcby-local"), "1")
        self.assertEqual(self.board.call_args.kwargs["timeout"], 35.0)

    def test_qr_status_returns_issued_dk_and_unissued_guidance_with_safe_diagnostics(self):
        for key, expected_state, family in ((DK, "success", "dk"), ("", "error", "dk_unissued")):
            with self.subTest(family=family):
                client = Mock(app_channel="cn")
                client.create_qr_code.return_value = {"uuid": "fixture"}
                client.vehicle_info.return_value = {
                    "watchBlueToothKeyStatInfo": {"dk": key, "empowerBluetoothKeyNo": None, "carMac": MAC},
                    "authBluetoothProtocol": "1", "phone": PHONE, "vin": VIN, "token": TOKEN,
                    LEGACY_PWD: "unknown field name", DK: "unknown field name",
                }
                client.watch_blue_info.return_value = {
                    "authBluetoothProtocolState": TOKEN, "watchBluetoothDto": {"dk": ""},
                    "modelName": TOKEN, "note": LEGACY_PWD,
                }
                qr = WatchQrSessionManager(RESOURCE_ROOT / "watch-assets", client_factory=lambda channel: client)
                self.wizard.qr = qr
                with patch.object(qr, "ensure_channel", return_value=Mock(selftest=lambda: None)):
                    self.assertEqual(self.request("/api/qr/start", {})[0], 200)
                    deadline = time.monotonic() + 3
                    while time.monotonic() < deadline:
                        status, snap = self.request("/api/qr/status")
                        if snap["state"] in ("success", "error"):
                            break
                        time.sleep(0.01)
                self.assertEqual((status, snap["state"]), (200, expected_state))
                self.assertIn("授权详情" if not key else "手动填写", snap["message"])
                material = snap["material"]
                self.assertEqual((material["keyFamily"], material["dk"]), (family, key))
                diagnostics = material["diagnostics"]
                self.assertEqual(diagnostics["hasDk"], bool(key))
                self.assertFalse(diagnostics["hasKeySlot"])
                self.assertIsNone(diagnostics["authBluetoothProtocolState"])
                self.assertEqual(diagnostics["vinLength"], len(VIN))
                for secret in (MAC, DK, PHONE, LEGACY_PWD, VIN, TOKEN):
                    self.assertNotIn(secret, json.dumps(diagnostics))
