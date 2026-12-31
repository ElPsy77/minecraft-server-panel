import io
import json
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import importlib.util

AGENT_PATH = Path(__file__).resolve().parent.parent / "aws-agent" / "panel_agent.py"


def load_agent_module():
    import sys
    spec = importlib.util.spec_from_file_location("panel_agent", AGENT_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules["panel_agent"] = module
    spec.loader.exec_module(module)
    return module


def make_valid_jar_bytes(name="plugin.yml", content=b"name: Test\nversion: 1.0\n"):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(name, content)
    return buf.getvalue()


def multipart_body(filename, payload, boundary="----BlockPanelTestBoundary"):
    parts = [
        f"--{boundary}\r\n".encode("utf-8"),
        f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'.encode("utf-8"),
        b"Content-Type: application/java-archive\r\n\r\n",
        payload,
        f"\r\n--{boundary}--\r\n".encode("utf-8"),
    ]
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


class MockPluginState:
    def __init__(self):
        self.scheduled = False
        self.remaining = 0
        self.stop_called = False
        self.whitelist_enabled = False
        self.players = [
            {"name": "Steve", "id": "550e8400-e29b-41d4-a716-446655440000", "online": True, "bedrock": False, "whitelisted": True, "mode": "Выживание", "role": "Администратор", "keepInventory": True, "seen": "Сейчас"},
            {"name": ".PhoneAlex", "id": "00000000-0000-0000-0009-01f012345678", "online": True, "bedrock": True, "whitelisted": False, "mode": "Выживание", "role": "Игрок", "keepInventory": False, "seen": "Сейчас"},
        ]
        self.online = 2
        self.view_distance = 8
        self.simulation_distance = 6
        self.cancel_called = False
        self.on_stop = None


def start_mock_plugin(state, token="plugin-tok"):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def _json(self, code, data):
            raw = json.dumps(data).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _auth(self):
            return self.headers.get("Authorization") == f"Bearer {token}"

        def do_GET(self):
            if not self._auth():
                return self._json(401, {"error": "unauth"})
            if self.path == "/api/metrics":
                return self._json(200, {
                    "ok": True,
                    "online": state.online,
                    "maxPlayers": 20,
                    "tps": [20.0, 19.95, 19.9],
                    "mspt": 11.4,
                    "world": "world",
                    "geyser": True,
                    "floodgate": True,
                    "whitelistEnabled": state.whitelist_enabled,
                    "viewDistance": state.view_distance,
                    "simulationDistance": state.simulation_distance,
                    "seed": None,
                })
            if self.path == "/api/players":
                return self._json(200, {"players": state.players, "online": state.online, "maxPlayers": 20, "whitelistEnabled": state.whitelist_enabled})
            if self.path == "/api/whitelist":
                return self._json(200, {"ok": True, "enabled": state.whitelist_enabled, "count": sum(1 for p in state.players if p.get("whitelisted"))})
            if self.path == "/api/stop/schedule":
                return self._json(200, {"ok": True, "scheduled": state.scheduled, "remainingSeconds": state.remaining})
            if self.path == "/api/settings/chunks":
                return self._json(200, {"viewDistance": state.view_distance, "simulationDistance": state.simulation_distance})
            return self._json(404, {"error": "not found"})

        def do_POST(self):
            if not self._auth():
                return self._json(401, {"error": "unauth"})
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8") or "{}") if length else {}
            if self.path == "/api/stop/schedule":
                state.scheduled = True
                state.remaining = body.get("delaySeconds", 60)
                return self._json(200, {"ok": True, "scheduled": True, "remainingSeconds": state.remaining})
            if self.path == "/api/stop/cancel":
                state.scheduled = False
                state.remaining = 0
                state.cancel_called = True
                return self._json(200, {"ok": True, "scheduled": False, "remainingSeconds": 0})
            if self.path == "/api/stop":
                state.stop_called = True
                if state.on_stop:
                    state.on_stop()
                return self._json(200, {"ok": True})
            if self.path == "/api/settings/chunks":
                state.view_distance = body["viewDistance"]
                state.simulation_distance = body["simulationDistance"]
                return self._json(200, {"ok": True, "viewDistance": state.view_distance, "simulationDistance": state.simulation_distance, "pendingRestart": False})
            if self.path == "/api/whitelist/toggle":
                state.whitelist_enabled = bool(body["enabled"])
                return self._json(200, {"ok": True, "enabled": state.whitelist_enabled, "kicked": 0, "pendingRestart": False})
            if self.path == "/api/whitelist/player":
                for p in state.players:
                    if p["name"] == body.get("name"):
                        p["whitelisted"] = bool(body.get("whitelisted"))
                return self._json(200, {"ok": True, "whitelisted": bool(body.get("whitelisted"))})
            return self._json(404, {"error": "not found"})

    srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv


class TestPanelAgent(unittest.TestCase):
    def setUp(self):
        self.mod = load_agent_module()
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / "world").mkdir()
        (self.root / "world" / "level.dat").write_bytes(b"x" * 2048)
        (self.root / "plugins").mkdir()
        (self.root / "plugins" / "Geyser-Spigot.jar").write_bytes(make_valid_jar_bytes())
        (self.root / "logs").mkdir()
        (self.root / "logs" / "latest.log").write_text(
            "\x1b[32m[12:00:01 INFO]: Server started\x1b[0m\n"
            "[12:00:02 WARN]: Legacy biome fallback\n"
            "[12:00:03 ERROR]: Could not reach remote\n"
            "[12:00:04 INFO]: Done!\n",
            encoding="utf-8",
        )
        (self.root / "server.properties").write_text("level-name=world\nview-distance=8\nsimulation-distance=6\n", encoding="utf-8")
        self.meminfo = self.root / "meminfo"
        self.meminfo.write_text(
            "MemTotal:       7969176 kB\n"
            "MemAvailable:   2621440 kB\n"
            "SwapTotal:      2097152 kB\n"
            "SwapFree:       1835008 kB\n",
            encoding="utf-8",
        )

        self.plugin_state = MockPluginState()
        self.plugin_state.on_stop = lambda: self._fake_service_action("stop")
        self.plugin_srv = start_mock_plugin(self.plugin_state, token="plugin-tok")
        self.plugin_url = f"http://127.0.0.1:{self.plugin_srv.server_port}"

        self.mc_active = True
        self.service_calls = []
        self.poweroff_called = threading.Event()
        self.secret = "agent-secret-123"

        self.config = self.mod.AgentConfig(
            mc_root=self.root,
            mc_service="minecraft.service",
            bind="127.0.0.1",
            port=0,
            plugin_api_url=self.plugin_url,
            shared_secret=self.secret,
            plugin_api_token="plugin-tok",
            max_upload_bytes=1024 * 1024,
            allow_system_actions=True,
            meminfo_path=self.meminfo,
            service_is_active=lambda: self.mc_active,
            service_action=self._fake_service_action,
            poweroff_fn=lambda: self.poweroff_called.set(),
            uptime_fn=lambda: 1200.0,
            loadavg_fn=lambda: (0.25, 0.35, 0.2),
        )
        self.agent_srv, self.controller = self.mod.create_server(self.config)
        self.base_url = f"http://127.0.0.1:{self.agent_srv.server_port}"
        self.thread = threading.Thread(target=self.agent_srv.serve_forever, daemon=True)
        self.thread.start()

    def _fake_service_action(self, action):
        self.service_calls.append(action)
        if action == "stop":
            self.mc_active = False
        elif action == "start":
            self.mc_active = True
        elif action == "restart":
            self.mc_active = True
        return True

    def tearDown(self):
        self.controller.shutdown()
        self.agent_srv.shutdown()
        self.agent_srv.server_close()
        self.plugin_srv.shutdown()
        self.plugin_srv.server_close()
        self.tmp.cleanup()

    def _req(self, method, path, data=None, headers=None):
        hdrs = dict(headers or {})
        if "X-Panel-Secret" not in hdrs and hdrs.pop("_no_secret", False) is False:
            hdrs["X-Panel-Secret"] = self.secret
        if isinstance(data, dict):
            raw = json.dumps(data).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        else:
            raw = data
        req = urllib.request.Request(self.base_url + path, data=raw, headers=hdrs, method=method)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            return err.code, json.loads(err.read().decode("utf-8"))

    def test_rejects_unauthorized_requests_and_blank_secret(self):
        code, _ = self._req("GET", "/api/status", headers={"_no_secret": True})
        self.assertEqual(code, 401)
        code2, _ = self._req("GET", "/api/status", headers={"X-Panel-Secret": "bad"})
        self.assertEqual(code2, 401)
        with self.assertRaises(ValueError):
            self.mod.AgentConfig(mc_root=self.root, shared_secret="")

    def test_status_returns_vitals_world_and_paper_metrics(self):
        code, body = self._req("GET", "/api/status")
        self.assertEqual(code, 200)
        self.assertTrue(body["minecraftActive"])
        self.assertTrue(body["pluginReady"])
        self.assertEqual(body["world"]["name"], "world")
        self.assertGreater(body["system"]["ramTotalMb"], 7000)
        self.assertEqual(body["system"]["swapTotalMb"], 2048)
        self.assertEqual(body["system"]["swapUsedMb"], 256)
        self.assertTrue(body["paper"]["geyser"])
        self.assertTrue(body["paper"]["floodgate"])

    def test_plugin_upload_validates_zip_and_rejects_traversal_and_oversize(self):
        raw_ok, ctype_ok = multipart_body("../CoolPlugin.jar", make_valid_jar_bytes())
        code, body = self._req("POST", "/api/plugins/upload", data=raw_ok, headers={"Content-Type": ctype_ok})
        self.assertEqual(code, 201)
        self.assertEqual(body["name"], "CoolPlugin.jar")
        self.assertTrue((self.root / "pending-plugins" / "CoolPlugin.jar").is_file())

        raw_bad, ctype_bad = multipart_body("Fake.jar", b"not-a-zip-archive")
        code_bad, _ = self._req("POST", "/api/plugins/upload", data=raw_bad, headers={"Content-Type": ctype_bad})
        self.assertEqual(code_bad, 400)
        self.assertEqual(list((self.root / "pending-plugins").glob("*.tmp")), [])
        self.assertFalse((self.root / "pending-plugins" / "Fake.jar").exists())

        raw_big, ctype_big = multipart_body("Huge.jar", b"PK\x03\x04" + b"0" * (1024 * 1024 + 50))
        code_big, _ = self._req("POST", "/api/plugins/upload", data=raw_big, headers={"Content-Type": ctype_big})
        self.assertEqual(code_big, 413)

        del_code, _ = self._req("DELETE", "/api/plugins/CoolPlugin.jar")
        self.assertEqual(del_code, 200)
        self.assertFalse((self.root / "pending-plugins" / "CoolPlugin.jar").exists())

    def test_plugin_upload_chunked_and_reversed_disposition(self):
        import http.client
        boundary = "----ChunkedBoundary"
        jar_bytes = make_valid_jar_bytes()
        body = (
            f"--{boundary}\r\n"
            'Content-Disposition: form-data; filename="ChunkedMod.jar"; name="file"\r\n'
            "Content-Type: application/java-archive\r\n\r\n"
        ).encode("utf-8") + jar_bytes + f"\r\n--{boundary}--\r\n".encode("utf-8")

        conn = http.client.HTTPConnection("127.0.0.1", self.agent_srv.server_port, timeout=5)
        conn.putrequest("POST", "/api/plugins/upload")
        conn.putheader("X-Panel-Secret", self.secret)
        conn.putheader("Content-Type", f"multipart/form-data; boundary={boundary}")
        conn.putheader("Transfer-Encoding", "chunked")
        conn.endheaders()
        step = 64
        for i in range(0, len(body), step):
            chunk = body[i : i + step]
            conn.send(f"{len(chunk):x}\r\n".encode("ascii") + chunk + b"\r\n")
        conn.send(b"0\r\n\r\n")
        resp = conn.getresponse()
        data = json.loads(resp.read().decode("utf-8"))
        conn.close()

        self.assertEqual(resp.status, 201, f"Expected 201, got {resp.status}: {data}")
        self.assertEqual(data["name"], "ChunkedMod.jar")
        self.assertTrue((self.root / "pending-plugins" / "ChunkedMod.jar").is_file())
        self.assertEqual((self.root / "pending-plugins" / "ChunkedMod.jar").read_bytes(), jar_bytes)

    def test_plugin_apply_guards_running_server_and_supports_restart(self):
        raw_ok, ctype_ok = multipart_body("Chunky.jar", make_valid_jar_bytes())
        self._req("POST", "/api/plugins/upload", data=raw_ok, headers={"Content-Type": ctype_ok})

        code_conflict, _ = self._req("POST", "/api/plugins/apply", data={"restart": False})
        self.assertEqual(code_conflict, 409)

        code_apply, body = self._req("POST", "/api/plugins/apply", data={"restart": True})
        self.assertEqual(code_apply, 200)
        self.assertEqual(body["applied"], ["Chunky.jar"])
        self.assertTrue((self.root / "plugins" / "Chunky.jar").is_file())
        self.assertIn("stop", self.service_calls)
        self.assertIn("start", self.service_calls)

    def test_scheduled_sleep_cancel_prevents_poweroff(self):
        code, body = self._req("POST", "/api/stop/schedule", data={"delaySeconds": 30, "sleepEc2": True})
        self.assertEqual(code, 200)
        self.assertTrue(body["scheduled"])
        self.assertTrue(body["sleepEc2"])

        code_cancel, cancel_body = self._req("POST", "/api/stop/cancel", data={})
        self.assertEqual(code_cancel, 200)
        self.assertFalse(cancel_body["scheduled"])
        self.assertTrue(self.plugin_state.cancel_called)
        self.assertFalse(self.poweroff_called.is_set())

    def test_maintenance_caps_at_120_minutes_and_autostop_state_loopback(self):
        code, body = self._req("POST", "/api/maintenance", data={"enabled": True, "durationMinutes": 999})
        self.assertEqual(code, 200)
        self.assertTrue(body["maintenanceActive"])
        self.assertLessEqual(body["maintenanceRemainingSeconds"], 7200)

        code_auto, auto = self._req("GET", "/api/autostop-state", headers={"_no_secret": True})
        self.assertEqual(code_auto, 200)
        self.assertTrue(auto["maintenanceActive"])
        self.assertEqual(auto["onlinePlayers"], 2)

    def test_logs_strip_ansi_and_filter_warnings(self):
        code_all, all_logs = self._req("GET", "/api/logs?lines=10&level=all")
        self.assertEqual(code_all, 200)
        self.assertEqual(len(all_logs["lines"]), 4)
        self.assertNotIn("\x1b[", all_logs["lines"][0])

        code_warn, warn_logs = self._req("GET", "/api/logs?lines=10&level=warn")
        self.assertEqual(code_warn, 200)
        self.assertEqual(len(warn_logs["lines"]), 2)

    def test_proxies_players_and_updates_chunks_when_stopped(self):
        code_p, pdata = self._req("GET", "/api/players")
        self.assertEqual(code_p, 200)
        self.assertTrue(pdata["players"][1]["bedrock"])

        self.mc_active = False
        code_c, cdata = self._req("POST", "/api/settings/chunks", data={"viewDistance": 10, "simulationDistance": 5})
        self.assertEqual(code_c, 200)
        self.assertEqual(cdata["viewDistance"], 10)
        self.assertIn("view-distance=10", (self.root / "server.properties").read_text(encoding="utf-8"))

    def test_rejects_negative_chunk_length_and_forwarded_autostop_and_bad_ints(self):
        import http.client
        conn = http.client.HTTPConnection("127.0.0.1", self.agent_srv.server_port, timeout=5)
        conn.putrequest("POST", "/api/plugins/upload")
        conn.putheader("X-Panel-Secret", self.secret)
        conn.putheader("Content-Type", "multipart/form-data; boundary=neg")
        conn.putheader("Transfer-Encoding", "chunked")
        conn.endheaders()
        conn.send(b"-5\r\nhello\r\n0\r\n\r\n")
        resp = conn.getresponse()
        body = json.loads(resp.read().decode("utf-8"))
        conn.close()
        self.assertEqual(resp.status, 400, f"Expected 400 on negative chunk length, got {resp.status}: {body}")

        code_fwd, _ = self._req("GET", "/api/autostop-state", headers={"_no_secret": True, "X-Forwarded-For": "1.2.3.4"})
        self.assertEqual(code_fwd, 401)

        code_delay, _ = self._req("POST", "/api/stop/schedule", data={"delaySeconds": "abc"})
        self.assertEqual(code_delay, 400)
        code_maint, _ = self._req("POST", "/api/maintenance", data={"enabled": True, "durationMinutes": "nope"})
        self.assertEqual(code_maint, 400)

    def test_apply_plugins_returns_500_when_restart_fails(self):
        raw_ok, ctype_ok = multipart_body("AfterRestart.jar", make_valid_jar_bytes())
        self._req("POST", "/api/plugins/upload", data=raw_ok, headers={"Content-Type": ctype_ok})

        orig_action = self.config.service_action
        def fail_start(action):
            if action == "start":
                return False
            return orig_action(action)
        self.config.service_action = fail_start
        try:
            code, data = self._req("POST", "/api/plugins/apply", data={"restart": True})
            self.assertEqual(code, 500, f"Expected 500 when restart fails, got {code}: {data}")
        finally:
            self.config.service_action = orig_action

    def test_whitelist_toggle_live_and_offline_and_player_proxy(self):
        code_bad, _ = self._req("POST", "/api/whitelist/toggle", data={"enabled": "yes"})
        self.assertEqual(code_bad, 400)

        code_on, body_on = self._req("POST", "/api/whitelist/toggle", data={"enabled": True})
        self.assertEqual(code_on, 200)
        self.assertTrue(body_on["enabled"])

        code_get, body_get = self._req("GET", "/api/whitelist")
        self.assertEqual(code_get, 200)
        self.assertTrue(body_get["enabled"])

        code_pl, body_pl = self._req("POST", "/api/whitelist/player", data={"name": ".PhoneAlex", "whitelisted": True})
        self.assertEqual(code_pl, 200)
        self.assertTrue(body_pl["whitelisted"])
        self.assertTrue(self.plugin_state.players[1]["whitelisted"])

        # Offline Paper fallback writes white-list and enforce-whitelist to server.properties
        self.mc_active = False
        code_off, body_off = self._req("POST", "/api/whitelist/toggle", data={"enabled": False})
        self.assertEqual(code_off, 200)
        self.assertFalse(body_off["enabled"])
        props_text = (self.root / "server.properties").read_text(encoding="utf-8")
        self.assertIn("white-list=false", props_text)
        self.assertIn("enforce-whitelist=false", props_text)


if __name__ == "__main__":
    unittest.main()
