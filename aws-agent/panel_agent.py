#!/usr/bin/env python3
"""Lightweight Linux host agent for BlockPanel AWS EC2 (stdlib only)."""

from __future__ import annotations

import dataclasses
import hmac
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Callable, Optional

ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
WARN_LINE_RE = re.compile(r"\b(WARN|WARNING|ERROR|SEVERE|FATAL|Exception|Caused by:)\b")
SAFE_JAR_RE = re.compile(r"^[A-Za-z0-9._+-]{1,120}\.jar$")
SAFE_WORLD_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
BOUNDARY_RE = re.compile(r'multipart/form-data\s*;\s*boundary=(?:"([^"]+)"|([^; ]+))', re.IGNORECASE)
CONTENT_DISP_LINE_RE = re.compile(r'content-disposition:[^\r\n]*', re.IGNORECASE)
FIELD_NAME_RE = re.compile(r'\bname="file"', re.IGNORECASE)
FIELD_FILENAME_RE = re.compile(r'\bfilename="([^"]*)"', re.IGNORECASE)
MAX_JSON_BYTES = 16384
MAX_LOG_READ_BYTES = 65536
MAX_MAINTENANCE_MINUTES = 120
PROXY_POST_PATHS = {"/api/add", "/api/role", "/api/mode", "/api/keep-inventory", "/api/whitelist/player"}


@dataclasses.dataclass
class AgentConfig:
    mc_root: Path
    shared_secret: str
    mc_service: str = "minecraft.service"
    bind: str = "127.0.0.1"
    port: int = 8765
    plugin_api_url: str = "http://127.0.0.1:8766"
    plugin_api_token: str = ""
    max_upload_bytes: int = 100 * 1024 * 1024
    allow_system_actions: bool = True
    meminfo_path: Path = Path("/proc/meminfo")
    service_is_active: Optional[Callable[[], bool]] = None
    service_action: Optional[Callable[[str], bool]] = None
    poweroff_fn: Optional[Callable[[], None]] = None
    uptime_fn: Optional[Callable[[], float]] = None
    loadavg_fn: Optional[Callable[[], tuple[float, float, float]]] = None

    def __post_init__(self) -> None:
        self.mc_root = Path(self.mc_root).resolve()
        if not self.shared_secret or not self.shared_secret.strip():
            raise ValueError("AGENT_SHARED_SECRET must be set and non-empty")
        self.shared_secret = self.shared_secret.strip()
        self.plugin_api_url = self.plugin_api_url.rstrip("/")


def _default_uptime() -> float:
    try:
        return float(Path("/proc/uptime").read_text(encoding="utf-8").split()[0])
    except Exception:
        return 0.0


def _default_loadavg() -> tuple[float, float, float]:
    try:
        return os.getloadavg()
    except Exception:
        return (0.0, 0.0, 0.0)


def _read_props(path: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    if not path.is_file():
        return props
    try:
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#") or stripped.startswith("!"):
                continue
            if "=" in stripped:
                key, val = stripped.split("=", 1)
                props[key.strip()] = val.strip()
            elif ":" in stripped:
                key, val = stripped.split(":", 1)
                props[key.strip()] = val.strip()
    except OSError:
        pass
    return props


def _write_props_atomic(path: Path, updates: dict[str, str], comment: str = "BlockPanel") -> None:
    lines: list[str] = []
    seen: set[str] = set()
    if path.is_file():
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            stripped = line.strip()
            if stripped and not stripped.startswith("#") and "=" in stripped:
                key = stripped.split("=", 1)[0].strip()
                if key in updates:
                    lines.append(f"{key}={updates[key]}")
                    seen.add(key)
                    continue
            lines.append(line)
    else:
        lines.append(f"# {comment}")
    for key, val in updates.items():
        if key not in seen:
            lines.append(f"{key}={val}")
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".panel-tmp")
    tmp.write_text("\n".join(lines) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def _parse_meminfo(path: Path) -> dict[str, int]:
    values: dict[str, int] = {}
    try:
        for line in path.read_text(encoding="utf-8").splitlines():
            parts = line.split()
            if len(parts) >= 2:
                key = parts[0].rstrip(":")
                try:
                    values[key] = int(parts[1])
                except ValueError:
                    pass
    except OSError:
        return {
            "ramTotalMb": 0,
            "ramUsedMb": 0,
            "ramAvailableMb": 0,
            "swapTotalMb": 0,
            "swapUsedMb": 0,
        }
    mem_total_kb = values.get("MemTotal", 0)
    mem_avail_kb = values.get("MemAvailable", values.get("MemFree", 0))
    swap_total_kb = values.get("SwapTotal", 0)
    swap_free_kb = values.get("SwapFree", 0)
    return {
        "ramTotalMb": round(mem_total_kb / 1024),
        "ramUsedMb": round(max(0, mem_total_kb - mem_avail_kb) / 1024),
        "ramAvailableMb": round(mem_avail_kb / 1024),
        "swapTotalMb": round(swap_total_kb / 1024),
        "swapUsedMb": round(max(0, swap_total_kb - swap_free_kb) / 1024),
    }


def _dir_size_bytes(target: Path) -> int:
    total = 0
    if not target.is_dir():
        return 0
    for root, _, files in os.walk(target):
        for fname in files:
            fpath = Path(root) / fname
            try:
                if not fpath.is_symlink():
                    total += fpath.stat().st_size
            except OSError:
                pass
    return total


def _sanitize_jar_name(raw_name: str) -> Optional[str]:
    base = raw_name.replace("\\", "/").rsplit("/", 1)[-1].strip()
    if not base.lower().endswith(".jar"):
        return None
    cleaned = re.sub(r"[^A-Za-z0-9._+-]", "_", base)
    if not SAFE_JAR_RE.match(cleaned) or cleaned in (".jar", "..jar"):
        return None
    return cleaned


def _list_jars(directory: Path) -> list[dict]:
    items: list[dict] = []
    if not directory.is_dir():
        return items
    for entry in sorted(directory.iterdir(), key=lambda p: p.name.lower()):
        if not entry.is_file() or entry.is_symlink() or not entry.name.lower().endswith(".jar"):
            continue
        stat = entry.stat()
        items.append({
            "name": entry.name,
            "size": stat.st_size,
            "modified": datetime.fromtimestamp(stat.st_mtime, tz=timezone.utc).isoformat(),
        })
    return items


class AgentController:
    def __init__(self, config: AgentConfig) -> None:
        self.cfg = config
        self.lock = threading.Lock()
        self.last_activity_at = time.time()
        self.maintenance_until = 0.0
        self.operation_error = ""
        self.sleeping_soon = False
        self.scheduled_sleep_ec2 = False
        self.stop_event = threading.Event()
        self._sleep_cancel_event: Optional[threading.Event] = None
        self._world_cache: tuple[float, str, float] = (0.0, "world", 0.0)

    def shutdown(self) -> None:
        self.stop_event.set()
        with self.lock:
            if self._sleep_cancel_event is not None:
                self._sleep_cancel_event.set()

    def touch_activity(self) -> None:
        with self.lock:
            self.last_activity_at = time.time()

    def is_mc_active(self) -> bool:
        if self.cfg.service_is_active is not None:
            return bool(self.cfg.service_is_active())
        try:
            res = subprocess.run(
                ["systemctl", "is-active", self.cfg.mc_service],
                capture_output=True,
                text=True,
                timeout=4,
            )
            return res.stdout.strip() == "active"
        except Exception:
            return False

    def run_service_action(self, action: str) -> bool:
        if action not in ("start", "stop", "restart"):
            raise ValueError(f"Unsupported action: {action}")
        if self.cfg.service_action is not None:
            return bool(self.cfg.service_action(action))
        if not self.cfg.allow_system_actions:
            raise RuntimeError("System actions are disabled in this environment")
        res = subprocess.run(
            ["sudo", "-n", "/usr/bin/systemctl", action, self.cfg.mc_service],
            capture_output=True,
            text=True,
            timeout=95,
        )
        return res.returncode == 0

    def trigger_poweroff(self) -> None:
        if self.cfg.poweroff_fn is not None:
            self.cfg.poweroff_fn()
            return
        if not self.cfg.allow_system_actions:
            raise RuntimeError("Poweroff disabled in this environment")
        subprocess.run(["sudo", "-n", "/sbin/poweroff"], check=False, timeout=10)

    def call_plugin(self, method: str, path: str, body: Optional[bytes] = None, timeout: float = 4.0) -> tuple[int, dict]:
        headers = {}
        if self.cfg.plugin_api_token:
            headers["Authorization"] = f"Bearer {self.cfg.plugin_api_token}"
        if body is not None:
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(
            f"{self.cfg.plugin_api_url}{path}",
            data=body,
            headers=headers,
            method=method,
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                return resp.status, json.loads(raw) if raw else {"ok": True}
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8", errors="replace")
            try:
                return err.code, json.loads(raw) if raw else {"error": "Ошибка плагина"}
            except json.JSONDecodeError:
                return err.code, {"error": raw or "Ошибка плагина"}

    def world_info(self) -> dict:
        props = _read_props(self.cfg.mc_root / "server.properties")
        world_name = props.get("level-name", "world")
        if not SAFE_WORLD_RE.match(world_name):
            world_name = "world"
        now = time.time()
        ts, cached_name, cached_mb = self._world_cache
        if cached_name == world_name and (now - ts) < 60.0:
            return {"name": world_name, "sizeMb": cached_mb}

        total_bytes = 0
        for suffix in ("", "_nether", "_the_end"):
            candidate = (self.cfg.mc_root / f"{world_name}{suffix}").resolve()
            if candidate.parent == self.cfg.mc_root and candidate.is_dir():
                total_bytes += _dir_size_bytes(candidate)
        size_mb = round(total_bytes / (1024 * 1024), 2)
        self._world_cache = (now, world_name, size_mb)
        return {"name": world_name, "sizeMb": size_mb}

    def system_vitals(self) -> dict:
        mem = _parse_meminfo(self.cfg.meminfo_path)
        load_fn = self.cfg.loadavg_fn or _default_loadavg
        uptime_fn = self.cfg.uptime_fn or _default_uptime
        l1, l5, _ = load_fn()
        usage = shutil.disk_usage(self.cfg.mc_root if self.cfg.mc_root.exists() else Path("/"))
        return {
            **mem,
            "cpuLoad1m": round(l1, 2),
            "cpuLoad5m": round(l5, 2),
            "cpuCores": os.cpu_count() or 2,
            "diskTotalGb": round(usage.total / (1024 ** 3), 2),
            "diskUsedGb": round(usage.used / (1024 ** 3), 2),
            "diskFreeGb": round(usage.free / (1024 ** 3), 2),
            "uptimeSeconds": round(uptime_fn()),
        }

    def read_chunks_fallback(self) -> dict:
        server = _read_props(self.cfg.mc_root / "server.properties")
        panel = _read_props(self.cfg.mc_root / "panel-settings.properties")
        def _int_val(src: dict[str, str], fallback: dict[str, str], key: str, default: int) -> int:
            for d in (src, fallback):
                if key in d:
                    try:
                        return int(d[key])
                    except ValueError:
                        pass
            return default
        return {
            "viewDistance": _int_val(server, panel, "view-distance", 8),
            "simulationDistance": _int_val(server, panel, "simulation-distance", 6),
        }

    def read_whitelist_fallback(self) -> dict:
        server = _read_props(self.cfg.mc_root / "server.properties")
        enabled = server.get("white-list", "false").strip().lower() == "true"
        return {"ok": True, "enabled": enabled}

    def maintenance_state(self) -> tuple[bool, float, int]:
        now = time.time()
        with self.lock:
            until = self.maintenance_until
        if until <= now:
            return False, 0.0, 0
        return True, until, int(until - now)

    def get_status(self) -> dict:
        mc_active = self.is_mc_active()
        plugin_ready = False
        paper = None
        scheduled = {"scheduled": False, "remainingSeconds": 0, "sleepEc2": False}
        chunks = self.read_chunks_fallback()
        whitelist_enabled = self.read_whitelist_fallback()["enabled"]

        if mc_active:
            try:
                code, metrics = self.call_plugin("GET", "/api/metrics", timeout=1.5)
                if code == 200:
                    plugin_ready = True
                    paper = metrics
                    chunks = {
                        "viewDistance": metrics.get("viewDistance", chunks["viewDistance"]),
                        "simulationDistance": metrics.get("simulationDistance", chunks["simulationDistance"]),
                    }
                    if "whitelistEnabled" in metrics:
                        whitelist_enabled = bool(metrics.get("whitelistEnabled"))
            except Exception:
                plugin_ready = False

            if plugin_ready:
                try:
                    scode, sdata = self.call_plugin("GET", "/api/stop/schedule", timeout=1.5)
                    if scode == 200:
                        with self.lock:
                            sleep_ec2 = self.scheduled_sleep_ec2 if sdata.get("scheduled") else False
                            if not sdata.get("scheduled"):
                                self.scheduled_sleep_ec2 = False
                        scheduled = {
                            "scheduled": bool(sdata.get("scheduled")),
                            "remainingSeconds": int(sdata.get("remainingSeconds", 0)),
                            "sleepEc2": sleep_ec2,
                        }
                except Exception:
                    pass

        maint_active, maint_until, maint_left = self.maintenance_state()
        with self.lock:
            sleeping_soon = self.sleeping_soon
            op_err = self.operation_error

        return {
            "ok": True,
            "minecraftActive": mc_active,
            "pluginReady": plugin_ready,
            "sleepingSoon": sleeping_soon,
            "operationError": op_err,
            "maintenanceActive": maint_active,
            "maintenanceUntil": maint_until,
            "maintenanceRemainingSeconds": maint_left,
            "whitelistEnabled": whitelist_enabled,
            "system": self.system_vitals(),
            "world": self.world_info(),
            "chunks": chunks,
            "paper": paper,
            "scheduledStop": scheduled,
        }

    def get_autostop_state(self) -> dict:
        mc_active = self.is_mc_active()
        plugin_ready = False
        online_players = 0
        scheduled_active = False

        if mc_active:
            try:
                code, metrics = self.call_plugin("GET", "/api/metrics", timeout=1.5)
                if code == 200:
                    plugin_ready = True
                    online_players = int(metrics.get("online", 0))
            except Exception:
                pass
            if plugin_ready:
                try:
                    scode, sdata = self.call_plugin("GET", "/api/stop/schedule", timeout=1.5)
                    if scode == 200:
                        scheduled_active = bool(sdata.get("scheduled"))
                except Exception:
                    pass

        maint_active, _, _ = self.maintenance_state()
        uptime_fn = self.cfg.uptime_fn or _default_uptime
        with self.lock:
            since_activity = max(0, int(time.time() - self.last_activity_at))
            sleeping_soon = self.sleeping_soon

        return {
            "ok": True,
            "minecraftActive": mc_active,
            "pluginReady": plugin_ready,
            "onlinePlayers": online_players,
            "maintenanceActive": maint_active,
            "secondsSinceWebActivity": since_activity,
            "scheduledStopActive": scheduled_active or sleeping_soon,
            "uptimeSeconds": round(uptime_fn()),
        }

    def _stop_paper_cleanly(self, wait_seconds: float = 90.0) -> bool:
        if not self.is_mc_active():
            return True
        try:
            code, _ = self.call_plugin("POST", "/api/stop", b"{}", timeout=3.0)
            if code >= 400:
                self.run_service_action("stop")
        except Exception:
            try:
                self.run_service_action("stop")
            except Exception:
                return False

        deadline = time.time() + wait_seconds
        while time.time() < deadline and not self.stop_event.is_set():
            if not self.is_mc_active():
                return True
            time.sleep(0.5)
        return not self.is_mc_active()

    def start_sleep_sequence(self) -> None:
        with self.lock:
            if self.sleeping_soon:
                return
            if self._sleep_cancel_event is not None:
                self._sleep_cancel_event.set()
            self.sleeping_soon = True
            self.operation_error = ""
            cancel_event = threading.Event()
            self._sleep_cancel_event = cancel_event

        def worker() -> None:
            try:
                stopped = self._stop_paper_cleanly(wait_seconds=90.0)
                if cancel_event.is_set() or self.stop_event.is_set():
                    return
                if not stopped:
                    with self.lock:
                        self.operation_error = "Paper не завершился штатно за 90 секунд; питание EC2 не отключено для сохранности мира."
                        self.sleeping_soon = False
                    return
                self.trigger_poweroff()
            except Exception as exc:
                with self.lock:
                    self.operation_error = f"Ошибка усыпления сервера: {exc}"
                    self.sleeping_soon = False

        threading.Thread(target=worker, daemon=True, name="panel-agent-sleep").start()

    def schedule_stop(self, delay_seconds: int, sleep_ec2: bool) -> tuple[int, dict]:
        if delay_seconds not in (30, 60, 300):
            return 400, {"error": "Выбери срок: 30 секунд, 1 или 5 минут"}
        try:
            code, data = self.call_plugin(
                "POST",
                "/api/stop/schedule",
                json.dumps({"delaySeconds": delay_seconds}).encode("utf-8"),
                timeout=5.0,
            )
        except Exception:
            return 503, {"error": "Paper-плагин BlockPanel недоступен"}

        if code >= 400 or data.get("error"):
            return code if code >= 400 else 400, data

        with self.lock:
            if self._sleep_cancel_event is not None:
                self._sleep_cancel_event.set()
            self.scheduled_sleep_ec2 = bool(sleep_ec2)
            self.operation_error = ""
            cancel_event = threading.Event()
            self._sleep_cancel_event = cancel_event if sleep_ec2 else None

        if sleep_ec2:
            def coordinator() -> None:
                deadline = time.time() + delay_seconds + 90.0
                while time.time() < deadline:
                    if cancel_event.wait(timeout=1.0) or self.stop_event.is_set():
                        return
                    if not self.is_mc_active():
                        try:
                            self.trigger_poweroff()
                        except Exception as exc:
                            with self.lock:
                                self.operation_error = f"Не удалось выключить EC2: {exc}"
                        return
                with self.lock:
                    if not cancel_event.is_set():
                        self.operation_error = "Таймер остановки истёк, но Paper не остановился; EC2 не выключен."
                        self.scheduled_sleep_ec2 = False

            threading.Thread(target=coordinator, daemon=True, name="panel-agent-sched-sleep").start()

        return 200, {
            "ok": True,
            "scheduled": True,
            "remainingSeconds": int(data.get("remainingSeconds", delay_seconds)),
            "sleepEc2": bool(sleep_ec2),
        }

    def cancel_stop(self) -> tuple[int, dict]:
        with self.lock:
            if self._sleep_cancel_event is not None:
                self._sleep_cancel_event.set()
                self._sleep_cancel_event = None
            self.scheduled_sleep_ec2 = False
            self.sleeping_soon = False

        try:
            code, data = self.call_plugin("POST", "/api/stop/cancel", b"{}", timeout=5.0)
            if code == 200:
                return 200, {"ok": True, "scheduled": False, "remainingSeconds": 0, "sleepEc2": False}
            return code, data
        except Exception:
            return 200, {"ok": True, "scheduled": False, "remainingSeconds": 0, "sleepEc2": False}

    def set_maintenance(self, enabled: bool, duration_minutes: int = MAX_MAINTENANCE_MINUTES) -> dict:
        if not enabled:
            with self.lock:
                self.maintenance_until = 0.0
            return {"ok": True, "maintenanceActive": False, "maintenanceUntil": 0, "maintenanceRemainingSeconds": 0}
        minutes = max(5, min(MAX_MAINTENANCE_MINUTES, int(duration_minutes)))
        until = time.time() + minutes * 60
        with self.lock:
            self.maintenance_until = until
        return {
            "ok": True,
            "maintenanceActive": True,
            "maintenanceUntil": until,
            "maintenanceRemainingSeconds": int(until - time.time()),
        }

    def apply_plugins(self, restart: bool) -> tuple[int, dict]:
        pending_dir = (self.cfg.mc_root / "pending-plugins").resolve()
        plugins_dir = (self.cfg.mc_root / "plugins").resolve()
        pending_dir.mkdir(parents=True, exist_ok=True)
        plugins_dir.mkdir(parents=True, exist_ok=True)

        jars = [p for p in sorted(pending_dir.iterdir()) if p.is_file() and not p.is_symlink() and p.name.lower().endswith(".jar")]
        if not jars:
            return 200, {"ok": True, "applied": [], "restarted": False}

        was_active = self.is_mc_active()
        if was_active and not restart:
            return 409, {"error": "Paper сейчас работает. Остановите сервер или выберите применение с перезапуском."}

        restarted = False
        if was_active and restart:
            if not self._stop_paper_cleanly(wait_seconds=90.0):
                return 503, {"error": "Не удалось штатно остановить Paper для установки плагинов."}

        applied: list[str] = []
        for jar in jars:
            if not SAFE_JAR_RE.match(jar.name):
                continue
            target = (plugins_dir / jar.name).resolve()
            if target.parent != plugins_dir:
                continue
            shutil.move(str(jar), str(target))
            applied.append(jar.name)

        if was_active and restart:
            try:
                started = self.run_service_action("start")
            except Exception as exc:
                return 500, {"error": f"Плагины перемещены, но запуск Paper не удался: {exc}", "applied": applied, "restarted": False}
            if not started:
                return 500, {"error": "Плагины перемещены, но minecraft.service не запустился.", "applied": applied, "restarted": False}
            restarted = True

        return 200, {"ok": True, "applied": applied, "restarted": restarted}

    def read_logs(self, lines_limit: int = 150, level: str = "all") -> dict:
        logs_dir = (self.cfg.mc_root / "logs").resolve()
        log_path = self.cfg.mc_root / "logs" / "latest.log"
        if log_path.is_symlink() or not log_path.is_file() or log_path.resolve().parent != logs_dir:
            return {"ok": True, "exists": False, "lines": []}
        limit = max(10, min(500, lines_limit))
        size = log_path.stat().st_size
        with log_path.open("rb") as fh:
            if size > MAX_LOG_READ_BYTES:
                fh.seek(size - MAX_LOG_READ_BYTES)
                chunk = fh.read()
                text = chunk.decode("utf-8", errors="replace").split("\n", 1)[-1]
            else:
                text = fh.read().decode("utf-8", errors="replace")
        cleaned = [ANSI_RE.sub("", line) for line in text.splitlines()]
        if level == "warn":
            cleaned = [line for line in cleaned if WARN_LINE_RE.search(line)]
        return {"ok": True, "exists": True, "lines": cleaned[-limit:]}


class _ChunkedStream:
    """Bounded reader for HTTP/1.1 Transfer-Encoding: chunked request bodies."""

    def __init__(self, rfile, max_bytes: int) -> None:
        self._rfile = rfile
        self._max_bytes = max_bytes
        self._total_read = 0
        self._chunk_left = 0
        self._eof = False

    def read(self, size: int = 65536) -> bytes:
        if self._eof or size <= 0:
            return b""
        while self._chunk_left == 0:
            header = self._rfile.readline(4096)
            if not header:
                self._eof = True
                return b""
            size_part = header.split(b";", 1)[0].strip()
            try:
                chunk_len = int(size_part, 16)
            except ValueError:
                raise ValueError("Invalid chunked encoding length")
            if chunk_len < 0:
                raise ValueError("Invalid chunked encoding length")
            if chunk_len == 0:
                for _ in range(32):
                    trailer = self._rfile.readline(4096)
                    if not trailer or trailer in (b"\r\n", b"\n"):
                        break
                self._eof = True
                return b""
            self._chunk_left = chunk_len

        to_read = min(size, self._chunk_left)
        data = self._rfile.read(to_read)
        if not data:
            self._eof = True
            return b""
        self._chunk_left -= len(data)
        self._total_read += len(data)
        if self._total_read > self._max_bytes:
            raise OverflowError("Request exceeds upload limit")
        if self._chunk_left == 0:
            crlf = self._rfile.read(2)
            if crlf not in (b"\r\n", b"\n", b""):
                raise ValueError("Invalid chunk terminator")
        return data


def _extract_upload_filename(headers_text: str) -> Optional[str]:
    for line in CONTENT_DISP_LINE_RE.findall(headers_text):
        if FIELD_NAME_RE.search(line):
            fm = FIELD_FILENAME_RE.search(line)
            if fm:
                return fm.group(1)
    return None


def _parse_and_save_multipart_jar(rfile, content_type: str, content_length: Optional[int], cfg: AgentConfig) -> tuple[int, dict]:
    bm = BOUNDARY_RE.search(content_type or "")
    if not bm:
        return 400, {"error": "Нужна загрузка файла через multipart/form-data"}
    boundary = (bm.group(1) or bm.group(2)).encode("latin-1")
    if len(boundary) > 200:
        return 400, {"error": "Некорректный boundary запроса"}
    if content_length is not None:
        if content_length <= 0:
            return 400, {"error": "Пустой запрос загрузки"}
        if content_length > cfg.max_upload_bytes + 65536:
            return 413, {"error": "Максимальный размер плагина — 100 МБ"}

    pending_dir = (cfg.mc_root / "pending-plugins").resolve()
    pending_dir.mkdir(parents=True, exist_ok=True)
    delimiter = b"--" + boundary
    end_marker = b"\r\n" + delimiter

    buf = bytearray()
    remaining = content_length
    try:
        while b"\r\n\r\n" not in buf and len(buf) < 65536:
            if remaining is not None and remaining <= 0:
                break
            to_read = 8192 if remaining is None else min(8192, remaining)
            chunk = rfile.read(to_read)
            if not chunk:
                break
            buf.extend(chunk)
            if remaining is not None:
                remaining -= len(chunk)
    except OverflowError:
        return 413, {"error": "Максимальный размер плагина — 100 МБ"}
    except ValueError:
        return 400, {"error": "Некорректный поток загрузки"}

    if not buf.startswith(delimiter):
        return 400, {"error": "Некорректный формат multipart-загрузки"}

    header_end = buf.find(b"\r\n\r\n")
    if header_end < 0:
        return 400, {"error": "Не найдены заголовки файла"}

    headers_text = bytes(buf[:header_end]).decode("latin-1", errors="replace")
    raw_filename = _extract_upload_filename(headers_text)
    if raw_filename is None:
        return 400, {"error": "Поле файла не найдено"}

    safe_name = _sanitize_jar_name(raw_filename)
    if not safe_name:
        return 400, {"error": "Разрешены только файлы с расширением .jar"}

    initial_data = bytes(buf[header_end + 4 :])
    tmp_path: Optional[Path] = None
    try:
        fd, raw_tmp = tempfile.mkstemp(prefix=".upload-", suffix=".tmp", dir=pending_dir)
        tmp_path = Path(raw_tmp)
        written = 0
        tail = bytearray(initial_data)
        found_end = False

        with os.fdopen(fd, "wb") as out:
            while True:
                idx = tail.find(end_marker)
                if idx >= 0:
                    payload_piece = bytes(tail[:idx])
                    written += len(payload_piece)
                    if written > cfg.max_upload_bytes:
                        return 413, {"error": "Максимальный размер плагина — 100 МБ"}
                    out.write(payload_piece)
                    found_end = True
                    break

                keep = len(end_marker) + 4
                if len(tail) > keep:
                    flush = bytes(tail[:-keep])
                    del tail[:-keep]
                    written += len(flush)
                    if written > cfg.max_upload_bytes:
                        return 413, {"error": "Максимальный размер плагина — 100 МБ"}
                    out.write(flush)

                if remaining is not None and remaining <= 0:
                    break
                to_read = 65536 if remaining is None else min(65536, remaining)
                try:
                    chunk = rfile.read(to_read)
                except OverflowError:
                    return 413, {"error": "Максимальный размер плагина — 100 МБ"}
                except ValueError:
                    return 400, {"error": "Некорректный поток загрузки"}
                if not chunk:
                    break
                if remaining is not None:
                    remaining -= len(chunk)
                tail.extend(chunk)

        if not found_end or written == 0:
            return 400, {"error": "Файл пустой или передача оборвалась"}

        if not zipfile.is_zipfile(tmp_path):
            return 400, {"error": "Файл повреждён или не является корректным .jar (ZIP-архивом)"}

        target = (pending_dir / safe_name).resolve()
        if target.parent != pending_dir:
            return 400, {"error": "Некорректное имя файла"}

        os.replace(tmp_path, target)
        tmp_path = None
        return 201, {"ok": True, "name": safe_name, "size": written}
    finally:
        if tmp_path is not None and tmp_path.exists():
            try:
                tmp_path.unlink()
            except OSError:
                pass


def create_server(config: AgentConfig) -> tuple[ThreadingHTTPServer, AgentController]:
    controller = AgentController(config)

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args) -> None:
            pass

        def _send_json(self, status: int, payload: dict, close: bool = False) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Content-Length", str(len(raw)))
            if close:
                self.send_header("Connection", "close")
                self.close_connection = True
            self.end_headers()
            self.wfile.write(raw)

        def _is_direct_loopback(self) -> bool:
            ip = self.client_address[0]
            has_proxy_hdr = bool(self.headers.get("X-Forwarded-For") or self.headers.get("Forwarded"))
            return ip in ("127.0.0.1", "::1") and not has_proxy_hdr

        def _authorized(self) -> bool:
            provided = self.headers.get("X-Panel-Secret", "")
            return bool(provided) and hmac.compare_digest(
                provided.encode("utf-8"),
                config.shared_secret.encode("utf-8"),
            )

        def _read_json(self) -> tuple[Optional[dict], Optional[tuple[int, dict]]]:
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                return None, (400, {"error": "Некорректный Content-Length"})
            if length > MAX_JSON_BYTES:
                return None, (413, {"error": "Слишком большой JSON-запрос"})
            if length <= 0:
                return {}, None
            raw = self.rfile.read(length)
            try:
                parsed = json.loads(raw.decode("utf-8"))
                if not isinstance(parsed, dict):
                    return None, (400, {"error": "Ожидался JSON-объект"})
                return parsed, None
            except json.JSONDecodeError:
                return None, (400, {"error": "Некорректный JSON"})

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path

            if path == "/api/autostop-state":
                if not (self._is_direct_loopback() or self._authorized()):
                    return self._send_json(401, {"error": "Unauthorized"})
                return self._send_json(200, controller.get_autostop_state())

            if not self._authorized():
                return self._send_json(401, {"error": "Unauthorized"})

            if path == "/api/status":
                return self._send_json(200, controller.get_status())
            if path == "/api/players":
                try:
                    code, data = controller.call_plugin("GET", "/api/players", timeout=4.0)
                    return self._send_json(code, data)
                except Exception:
                    return self._send_json(503, {"error": "Paper-плагин BlockPanel недоступен"})
            if path == "/api/settings/chunks":
                if controller.is_mc_active():
                    try:
                        code, data = controller.call_plugin("GET", "/api/settings/chunks", timeout=2.5)
                        if code == 200:
                            return self._send_json(200, data)
                    except Exception:
                        pass
                return self._send_json(200, controller.read_chunks_fallback())
            if path == "/api/whitelist":
                if controller.is_mc_active():
                    try:
                        code, data = controller.call_plugin("GET", "/api/whitelist", timeout=2.5)
                        if code == 200:
                            return self._send_json(200, data)
                    except Exception:
                        pass
                return self._send_json(200, controller.read_whitelist_fallback())
            if path == "/api/stop/schedule":
                if controller.is_mc_active():
                    try:
                        code, data = controller.call_plugin("GET", "/api/stop/schedule", timeout=2.5)
                        if code == 200:
                            with controller.lock:
                                sleep_ec2 = controller.scheduled_sleep_ec2 if data.get("scheduled") else False
                            return self._send_json(200, {**data, "sleepEc2": sleep_ec2})
                    except Exception:
                        pass
                return self._send_json(200, {"ok": True, "scheduled": False, "remainingSeconds": 0, "sleepEc2": False})
            if path == "/api/plugins":
                return self._send_json(200, {
                    "ok": True,
                    "pending": _list_jars(config.mc_root / "pending-plugins"),
                    "installed": _list_jars(config.mc_root / "plugins"),
                })
            if path == "/api/logs":
                qs = urllib.parse.parse_qs(parsed.query)
                try:
                    lines = int((qs.get("lines") or ["150"])[0])
                except ValueError:
                    lines = 150
                level = (qs.get("level") or ["all"])[0]
                return self._send_json(200, controller.read_logs(lines_limit=lines, level=level))

            return self._send_json(404, {"error": "Не найдено"})

        def do_POST(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path

            if not self._authorized():
                return self._send_json(401, {"error": "Unauthorized"}, close=True)

            if path == "/api/plugins/upload":
                controller.touch_activity()
                te = (self.headers.get("Transfer-Encoding") or "").lower()
                if "chunked" in te:
                    stream = _ChunkedStream(self.rfile, config.max_upload_bytes + 65536)
                    code, payload = _parse_and_save_multipart_jar(
                        stream,
                        self.headers.get("Content-Type", ""),
                        None,
                        config,
                    )
                    return self._send_json(code, payload, close=True)
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    return self._send_json(400, {"error": "Некорректный Content-Length"}, close=True)
                code, payload = _parse_and_save_multipart_jar(
                    self.rfile,
                    self.headers.get("Content-Type", ""),
                    length,
                    config,
                )
                return self._send_json(code, payload, close=True)

            data, err = self._read_json()
            if err is not None:
                return self._send_json(err[0], err[1], close=err[0] in (400, 413))

            controller.touch_activity()

            if path == "/api/start":
                try:
                    with controller.lock:
                        controller.operation_error = ""
                        controller.sleeping_soon = False
                    ok = controller.run_service_action("start")
                    return self._send_json(200 if ok else 500, {"ok": ok} if ok else {"error": "Не удалось запустить minecraft.service"})
                except Exception as exc:
                    return self._send_json(500, {"error": str(exc)})

            if path == "/api/sleep":
                controller.start_sleep_sequence()
                return self._send_json(202, {"ok": True, "sleeping": True})

            if path == "/api/stop/schedule":
                try:
                    delay = int(data.get("delaySeconds", -1))
                except (TypeError, ValueError):
                    return self._send_json(400, {"error": "Некорректное значение delaySeconds"})
                sleep_ec2 = bool(data.get("sleepEc2", True))
                code, payload = controller.schedule_stop(delay, sleep_ec2)
                return self._send_json(code, payload)

            if path == "/api/stop/cancel":
                code, payload = controller.cancel_stop()
                return self._send_json(code, payload)

            if path == "/api/maintenance":
                enabled = bool(data.get("enabled", False))
                raw_dur = data.get("durationMinutes", MAX_MAINTENANCE_MINUTES)
                try:
                    duration = int(raw_dur)
                except (TypeError, ValueError):
                    return self._send_json(400, {"error": "Некорректное значение durationMinutes"})
                return self._send_json(200, controller.set_maintenance(enabled, duration))

            if path == "/api/settings/chunks":
                try:
                    view = int(data.get("viewDistance", -1))
                    sim = int(data.get("simulationDistance", -1))
                except (TypeError, ValueError):
                    return self._send_json(400, {"error": "Некорректные значения прогрузки"})
                if not (2 <= view <= 32 and 2 <= sim <= 12):
                    return self._send_json(400, {"error": "Дальность видимости: 2–32; симуляции: 2–12"})
                if controller.is_mc_active():
                    try:
                        code, resp = controller.call_plugin(
                            "POST",
                            "/api/settings/chunks",
                            json.dumps({"viewDistance": view, "simulationDistance": sim}).encode("utf-8"),
                            timeout=5.0,
                        )
                        if code == 200:
                            return self._send_json(200, resp)
                    except Exception:
                        pass
                _write_props_atomic(config.mc_root / "server.properties", {"view-distance": str(view), "simulation-distance": str(sim)}, "Minecraft server properties")
                _write_props_atomic(config.mc_root / "panel-settings.properties", {"view-distance": str(view), "simulation-distance": str(sim)}, "BlockPanel settings")
                return self._send_json(200, {
                    "ok": True,
                    "viewDistance": view,
                    "simulationDistance": sim,
                    "pendingRestart": controller.is_mc_active(),
                })

            if path == "/api/whitelist/toggle":
                raw_enabled = data.get("enabled")
                if not isinstance(raw_enabled, bool):
                    return self._send_json(400, {"error": "Укажите boolean-поле enabled"})
                if controller.is_mc_active():
                    try:
                        code, resp = controller.call_plugin(
                            "POST",
                            "/api/whitelist/toggle",
                            json.dumps({"enabled": raw_enabled}).encode("utf-8"),
                            timeout=5.0,
                        )
                        if code == 200:
                            return self._send_json(200, resp)
                    except Exception:
                        pass
                val = "true" if raw_enabled else "false"
                _write_props_atomic(
                    config.mc_root / "server.properties",
                    {"white-list": val, "enforce-whitelist": val},
                    "Minecraft server properties",
                )
                return self._send_json(200, {
                    "ok": True,
                    "enabled": raw_enabled,
                    "kicked": 0,
                    "pendingRestart": controller.is_mc_active(),
                })

            if path == "/api/plugins/apply":
                code, payload = controller.apply_plugins(restart=bool(data.get("restart", False)))
                return self._send_json(code, payload)

            if path in PROXY_POST_PATHS:
                try:
                    code, resp = controller.call_plugin("POST", path, json.dumps(data).encode("utf-8"), timeout=6.0)
                    return self._send_json(code, resp)
                except Exception:
                    return self._send_json(503, {"error": "Paper-плагин BlockPanel недоступен"})

            return self._send_json(404, {"error": "Не найдено"})

        def do_DELETE(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            if not self._authorized():
                return self._send_json(401, {"error": "Unauthorized"})
            controller.touch_activity()

            if path.startswith("/api/plugins/"):
                raw_name = urllib.parse.unquote(path[len("/api/plugins/") :])
                safe_name = _sanitize_jar_name(raw_name)
                if not safe_name or safe_name != raw_name:
                    return self._send_json(400, {"error": "Некорректное имя файла"})
                pending_dir = (config.mc_root / "pending-plugins").resolve()
                candidate = pending_dir / safe_name
                if candidate.is_symlink() or not candidate.is_file() or candidate.resolve().parent != pending_dir:
                    return self._send_json(404, {"error": "Файл в ожидании не найден"})
                candidate.unlink()
                return self._send_json(200, {"ok": True, "deleted": safe_name})

            return self._send_json(404, {"error": "Не найдено"})

    server = ThreadingHTTPServer((config.bind, config.port), Handler)
    server.daemon_threads = True
    return server, controller


def main() -> None:
    cfg = AgentConfig(
        mc_root=Path(os.environ.get("MC_ROOT", "/home/ubuntu/mc")),
        mc_service=os.environ.get("MC_SERVICE", "minecraft.service"),
        bind=os.environ.get("AGENT_BIND", "127.0.0.1"),
        port=int(os.environ.get("AGENT_PORT", "8765")),
        plugin_api_url=os.environ.get("PLUGIN_API_URL", "http://127.0.0.1:8766"),
        shared_secret=os.environ.get("AGENT_SHARED_SECRET", ""),
        plugin_api_token=os.environ.get("PLUGIN_API_TOKEN", ""),
        allow_system_actions=os.environ.get("ALLOW_SYSTEM_ACTIONS", "true").lower() == "true",
    )
    server, controller = create_server(cfg)
    print(f"BlockPanel agent listening on {cfg.bind}:{cfg.port} (mc_root={cfg.mc_root})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        controller.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
