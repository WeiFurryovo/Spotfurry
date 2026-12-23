#!/usr/bin/env python3
"""
Spotfurry Soloist Bridge
------------------------
Private bridge connecting a local Spotify Soloist daemon (via its official
local WebSocket API and PulseAudio virtual monitor) to Spotfurry on Wear OS.

Endpoints:
  GET  /health       Unauthenticated liveness probe (leaks no secrets)
  GET  /api/status   Authenticated JSON snapshot of Soloist & bridge state
  POST /api/play     Play a Spotify URI (optional queue_uris) or resume
  POST /api/pause    Pause Soloist playback
  POST /api/resume   Resume Soloist playback
  POST /api/next     Skip to next track
  POST /api/prev     Skip to previous track
  POST /api/seek     Seek to position_ms
  POST /api/stop     Pause Soloist and close any active audio stream
  POST /api/activate Activate Soloist as the Spotify Connect device
  GET  /api/zc       Authenticated temporary ZeroConf pairing proxy (auto-locks after login)
  POST /api/zc       Authenticated temporary ZeroConf pairing proxy (auto-locks after login)
  GET  /stream       Low-latency chunked MP3/AAC live stream for Media3
"""

from __future__ import annotations

import asyncio
import contextlib
import hmac
import json
import logging
import os
import re
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Optional

from aiohttp import ClientConnectorError, ClientError, ClientSession, ClientTimeout, WSMsgType, web

logging.basicConfig(
    level=os.environ.get("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
LOG = logging.getLogger("spotfurry.soloist_bridge")

SPOTIFY_URI_RE = re.compile(
    r"^spotify:(track|album|playlist|episode|show):[A-Za-z0-9]{10,64}$"
)
TRACK_URI_RE = re.compile(r"^spotify:track:[A-Za-z0-9]{10,64}$")
MAX_QUEUE_URIS = 15
EXPIRED_MARKER_PATH = Path(os.environ.get("SOLOIST_EXPIRED_MARKER", "/tmp/soloist-expired"))
ZC_ENDPOINT_FILE_PATH = Path(os.environ.get("SOLOIST_ZC_FILE", "/tmp/soloist-zc"))
PROC_NET_TCP_PATH = Path("/proc/net/tcp")
PROC_NET_TCP6_PATH = Path("/proc/net/tcp6")
ZC_MAX_BODY_BYTES = 64 * 1024
ZC_PROBE_TIMEOUT_SEC = 1.5
ZC_PROXY_TIMEOUT_SEC = 10.0
ZC_STATUS_CACHE_TTL_SEC = 2.0
ZC_PATH_RE = re.compile(r"^/[A-Za-z0-9._~/-]*$")
ZC_ACTION_SAFE_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}$")
ZC_LOG_LINE_RE = re.compile(r"Started\s+ZeroConf\s+service\s+on\s+port\s+(\d+)\s+path\s+(/[^\s\x1b]+)")


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    return int(raw.strip())


def _env_float(name: str, default: float) -> float:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    return float(raw.strip())


def _is_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


@dataclass
class BridgeConfig:
    bridge_token: str
    bridge_host: str = "0.0.0.0"
    bridge_port: int = 8787
    soloist_ws_host: str = "127.0.0.1"
    soloist_ws_port: int = 9090
    soloist_data_dir: str = "/data/soloist"
    soloist_bin: str = "/data/bin/soloist"
    pulse_monitor_source: str = "spotfurry.monitor"
    stream_format: str = "mp3"
    stream_bitrate_kbps: int = 192
    auto_pause_delay_sec: float = 20.0

    @classmethod
    def from_env(cls) -> "BridgeConfig":
        token = os.environ.get("BRIDGE_TOKEN", "").strip()
        if len(token) < 16:
            raise ValueError("BRIDGE_TOKEN must be set and at least 16 characters long")
        fmt = (os.environ.get("STREAM_FORMAT") or "mp3").strip().lower()
        if fmt not in ("mp3", "aac"):
            fmt = "mp3"
        bitrate = max(64, min(320, _env_int("STREAM_BITRATE_KBPS", 192)))
        auto_pause = max(0.0, _env_float("AUTO_PAUSE_DELAY_SEC", 20.0))
        return cls(
            bridge_token=token,
            bridge_host=(os.environ.get("BRIDGE_HOST") or "0.0.0.0").strip(),
            bridge_port=_env_int("BRIDGE_PORT", 8787),
            soloist_ws_host=(os.environ.get("SOLOIST_WS_HOST") or "127.0.0.1").strip(),
            soloist_ws_port=_env_int("SOLOIST_WS_PORT", 9090),
            soloist_data_dir=(os.environ.get("SOLOIST_DATA_DIR") or "/data/soloist").strip(),
            soloist_bin=(os.environ.get("SOLOIST_BIN") or "/data/bin/soloist").strip(),
            pulse_monitor_source=(os.environ.get("PULSE_MONITOR_SOURCE") or "spotfurry.monitor").strip(),
            stream_format=fmt,
            stream_bitrate_kbps=bitrate,
            auto_pause_delay_sec=auto_pause,
        )


def parse_entity(entity: Optional[dict[str, Any]]) -> Optional[dict[str, Any]]:
    """Extract compact track metadata from Soloist's entity envelope."""
    if not isinstance(entity, dict):
        return None
    uri = str(entity.get("uri") or "").strip()
    decorations = entity.get("decorations")
    if not isinstance(decorations, dict):
        decorations = {}
    identity = decorations.get("identity")
    if not isinstance(identity, dict):
        identity = {}
    title = str(identity.get("name") or "").strip()
    if not uri and not title:
        return None

    creators = decorations.get("creators")
    artists: list[str] = []
    if isinstance(creators, list):
        for entry in creators:
            if not isinstance(entry, dict):
                continue
            inner = entry.get("entity")
            if not isinstance(inner, dict):
                continue
            inner_dec = inner.get("decorations")
            inner_id = inner_dec.get("identity") if isinstance(inner_dec, dict) else None
            name = inner_id.get("name") if isinstance(inner_id, dict) else None
            if isinstance(name, str) and name.strip():
                artists.append(name.strip())

    parent = decorations.get("parent")
    parent_entity = parent.get("entity") if isinstance(parent, dict) else None
    parent_dec = parent_entity.get("decorations") if isinstance(parent_entity, dict) else None
    parent_id = parent_dec.get("identity") if isinstance(parent_dec, dict) else None
    album = str(parent_id.get("name") or "").strip() if isinstance(parent_id, dict) else ""

    cover_url = ""
    visual = decorations.get("visual_identity")
    covers = visual.get("cover") if isinstance(visual, dict) else None
    if isinstance(covers, list) and covers:
        preferred = next(
            (c for c in covers if isinstance(c, dict) and c.get("size") in ("large", "default")),
            covers[0],
        )
        if isinstance(preferred, dict):
            cover_url = str(preferred.get("url") or "").strip()

    playback = decorations.get("playback")
    raw_duration = playback.get("duration_ms") if isinstance(playback, dict) else None
    duration_ms = int(raw_duration) if _is_number(raw_duration) and raw_duration > 0 else 0

    return {
        "uri": uri,
        "entity_type": str(entity.get("entity_type") or ""),
        "title": title,
        "artist": ", ".join(artists),
        "album": album,
        "cover_url": cover_url,
        "duration_ms": duration_ms,
    }


def extract_bearer_token(request: web.BaseRequest, *, allow_query: bool = True) -> str:
    auth_header = request.headers.get("Authorization", "")
    if auth_header.lower().startswith("bearer "):
        return auth_header[7:].strip()
    if allow_query:
        return request.query.get("token", "").strip()
    return ""


def is_authorized(provided: str, expected: str) -> bool:
    if not provided or not expected:
        return False
    return hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8"))


def parse_zeroconf_marker(text: str) -> Optional[tuple[int, str]]:
    """Parse `/tmp/soloist-zc` marker content into `(port, path)`."""
    raw = (text or "").strip()
    if not raw:
        return None
    line = raw.splitlines()[0].strip()
    log_match = ZC_LOG_LINE_RE.search(line)
    if log_match:
        port_str, path = log_match.group(1), log_match.group(2)
    else:
        parts = line.split()
        if len(parts) >= 2:
            port_str, path = parts[0], parts[1]
        elif ":" in line:
            port_str, path = line.split(":", 1)
        else:
            port_str, path = line, "/zc"
    try:
        port = int(port_str.strip())
    except ValueError:
        return None
    path = path.strip() or "/zc"
    if not (1 <= port <= 65535):
        return None
    if not ZC_PATH_RE.match(path):
        return None
    return port, path


def parse_proc_net_tcp_listening_ports(
    content: str,
    exclude_ports: Optional[set[int]] = None,
    *,
    ipv6: bool = False,
) -> list[int]:
    """Parse Linux `/proc/net/tcp` (or `tcp6`) for local `LISTEN` (`0A`) ports."""
    excluded = exclude_ports or set()
    if ipv6:
        wildcard_addrs = {
            "00000000000000000000000000000000",
            "0000000000000000FFFF000000000000",
        }
        loopback_addrs = {
            "00000000000000000000000001000000",
            "0000000000000000FFFF00000100007F",
        }
    else:
        wildcard_addrs = {"00000000"}
        loopback_addrs = {"0100007F"}

    wildcard_ports: list[int] = []
    loopback_ports: list[int] = []
    seen: set[int] = set()

    for line in (content or "").splitlines():
        parts = line.strip().split()
        if len(parts) < 4:
            continue
        if parts[3].upper() != "0A":
            continue
        local_field = parts[1]
        if ":" not in local_field:
            continue
        addr_hex, port_hex = local_field.rsplit(":", 1)
        addr_upper = addr_hex.upper()
        if addr_upper not in wildcard_addrs and addr_upper not in loopback_addrs:
            continue
        try:
            port = int(port_hex, 16)
        except ValueError:
            continue
        if not (1 <= port <= 65535) or port in excluded or port in seen:
            continue
        seen.add(port)
        if addr_upper in wildcard_addrs:
            wildcard_ports.append(port)
        else:
            loopback_ports.append(port)

    return wildcard_ports + loopback_ports


async def probe_zeroconf_endpoint(
    session: ClientSession,
    port: int,
    path: str = "/zc",
    timeout_sec: float = ZC_PROBE_TIMEOUT_SEC,
) -> bool:
    """Verify `http://127.0.0.1:<port><path>?action=getInfo` responds as Spotify ZeroConf."""
    url = f"http://127.0.0.1:{port}{path}?action=getInfo"
    try:
        async with session.get(url, timeout=ClientTimeout(total=timeout_sec)) as resp:
            if resp.status != 200:
                return False
            raw = await resp.content.read(ZC_MAX_BODY_BYTES + 1)
            if len(raw) > ZC_MAX_BODY_BYTES:
                return False
            payload = json.loads(raw.decode("utf-8", errors="strict"))
            return isinstance(payload, dict) and ("remoteName" in payload or "deviceID" in payload)
    except Exception:
        return False


async def _probe_first_valid_port(
    session: ClientSession,
    ports: list[int],
    path: str = "/zc",
    timeout_sec: float = ZC_PROBE_TIMEOUT_SEC,
) -> Optional[int]:
    if not ports:
        return None
    if len(ports) == 1:
        ok = await probe_zeroconf_endpoint(session, ports[0], path=path, timeout_sec=timeout_sec)
        return ports[0] if ok else None

    async def _check(candidate_port: int) -> Optional[int]:
        if await probe_zeroconf_endpoint(session, candidate_port, path=path, timeout_sec=timeout_sec):
            return candidate_port
        return None

    batch_size = 16
    for idx in range(0, len(ports), batch_size):
        batch = ports[idx : idx + batch_size]
        pending: set[asyncio.Task[Optional[int]]] = {asyncio.create_task(_check(p)) for p in batch}
        try:
            while pending:
                done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
                for task in done:
                    if task.cancelled():
                        continue
                    with contextlib.suppress(Exception):
                        found = task.result()
                        if found is not None:
                            return found
        finally:
            for task in pending:
                task.cancel()
            if pending:
                await asyncio.gather(*pending, return_exceptions=True)
    return None


def build_ffmpeg_command(
    monitor_source: str,
    fmt: str,
    bitrate_kbps: int,
) -> tuple[list[str], str]:
    """Build low-latency ffmpeg command reading from PulseAudio virtual monitor."""
    normalized = fmt.lower().strip()
    bitrate = f"{max(64, min(320, bitrate_kbps))}k"
    base = [
        "ffmpeg",
        "-hide_banner",
        "-loglevel",
        "warning",
        "-fflags",
        "+nobuffer",
        "-flags",
        "+low_delay",
        "-f",
        "pulse",
        "-i",
        monitor_source,
        "-ac",
        "2",
        "-ar",
        "44100",
    ]
    if normalized == "aac":
        cmd = base + [
            "-c:a",
            "aac",
            "-b:a",
            bitrate,
            "-f",
            "adts",
            "-flush_packets",
            "1",
            "pipe:1",
        ]
        return cmd, "audio/aac"
    cmd = base + [
        "-c:a",
        "libmp3lame",
        "-b:a",
        bitrate,
        "-reservoir",
        "0",
        "-f",
        "mp3",
        "-flush_packets",
        "1",
        "pipe:1",
    ]
    return cmd, "audio/mpeg"


def read_soloist_version(soloist_bin: str) -> str:
    try:
        proc = subprocess.run(
            [soloist_bin, "--version"],
            capture_output=True,
            text=True,
            timeout=3,
            check=False,
        )
        line = (proc.stdout or proc.stderr or "").strip().splitlines()
        return line[0].strip() if line else ""
    except Exception:
        return ""


@dataclass
class SoloistState:
    connected: bool = False
    logged_in: bool = False
    is_active: bool = False
    device_name: str = ""
    playback_status: str = "idle"
    audio_quality_tier: str = ""
    audio_quality_bit_depth: Optional[int] = None
    track: Optional[dict[str, Any]] = None
    position_ms: int = 0
    position_timestamp_ms: int = 0
    speed: float = 0.0
    volume: int = 100
    last_error: str = ""
    updated_at_ms: int = field(default_factory=lambda: int(time.time() * 1000))

    def apply_event(self, payload: dict[str, Any]) -> None:
        event_type = payload.get("type")
        self.updated_at_ms = int(time.time() * 1000)

        if event_type == "auth_state":
            self.logged_in = bool(payload.get("logged_in", False))
            self.is_active = bool(payload.get("is_active", False))
            if payload.get("device_name"):
                self.device_name = str(payload["device_name"])
            if not self.logged_in:
                self.playback_status = "idle"
                self.speed = 0.0
                self.track = None
                self.position_ms = 0
                self.position_timestamp_ms = 0

        elif event_type == "device_changed":
            self.is_active = bool(payload.get("is_active", self.is_active))
            if payload.get("device_name"):
                self.device_name = str(payload["device_name"])

        elif event_type == "playback_state":
            self.playback_status = str(payload.get("status") or "idle")
            self.is_active = bool(payload.get("is_active", self.is_active))
            if _is_number(payload.get("volume")):
                self.volume = int(payload["volume"])
            quality = payload.get("audio_quality")
            if isinstance(quality, dict):
                self.audio_quality_tier = str(quality.get("tier") or "")
                bit_depth = quality.get("source_bit_depth")
                self.audio_quality_bit_depth = (
                    int(bit_depth) if isinstance(bit_depth, int) and not isinstance(bit_depth, bool) else None
                )
            parsed_item = parse_entity(payload.get("item"))
            if parsed_item is not None:
                self.track = parsed_item
            elif self.playback_status == "idle":
                self.track = None
            pos = payload.get("position")
            if isinstance(pos, dict):
                self._apply_position(pos)
            if self.playback_status == "playing":
                self.last_error = ""

        elif event_type == "track_changed":
            parsed_item = parse_entity(payload.get("item"))
            if parsed_item is not None:
                prev_uri = (self.track or {}).get("uri") or ""
                self.track = parsed_item
                if parsed_item["uri"] and parsed_item["uri"] != prev_uri:
                    self.position_ms = 0
                    self.position_timestamp_ms = self.updated_at_ms

        elif event_type == "playback_changed":
            new_status = str(payload.get("status") or self.playback_status)
            if self.playback_status == "playing" and new_status != "playing":
                self.position_ms = self.interpolated_position_ms(self.updated_at_ms)
                self.position_timestamp_ms = self.updated_at_ms
            self.playback_status = new_status
            if self.playback_status != "playing":
                self.speed = 0.0

        elif event_type == "position_sync":
            pos = payload.get("position")
            if isinstance(pos, dict):
                self._apply_position(pos)

        elif event_type == "volume_changed":
            if _is_number(payload.get("volume")):
                self.volume = int(payload["volume"])

        elif event_type == "command_result":
            self.last_error = ""

        elif event_type == "error":
            self.last_error = str(payload.get("message") or "Soloist error")

    def _apply_position(self, pos: dict[str, Any]) -> None:
        raw_pos = pos.get("position_ms")
        raw_ts = pos.get("timestamp_ms")
        raw_speed = pos.get("speed")
        if _is_number(raw_pos):
            self.position_ms = max(0, int(raw_pos))
        if _is_number(raw_ts):
            self.position_timestamp_ms = max(0, int(raw_ts))
        else:
            self.position_timestamp_ms = int(time.time() * 1000)
        if _is_number(raw_speed):
            self.speed = float(raw_speed)

    def interpolated_position_ms(self, now_ms: Optional[int] = None) -> int:
        if self.playback_status != "playing" or self.speed <= 0.0 or self.position_timestamp_ms <= 0:
            return self.position_ms
        current_ms = int(time.time() * 1000) if now_ms is None else now_ms
        elapsed = max(0, current_ms - self.position_timestamp_ms)
        computed = self.position_ms + int(elapsed * self.speed)
        duration = (self.track or {}).get("duration_ms") or 0
        if duration > 0:
            return min(computed, duration)
        return computed


class SoloistWsClient:
    """Maintains an auto-reconnecting WebSocket connection to local Spotify Soloist."""

    def __init__(self, config: BridgeConfig) -> None:
        self.config = config
        self.state = SoloistState()
        self._ws: Any = None
        self._session: Optional[ClientSession] = None
        self._runner_task: Optional[asyncio.Task[None]] = None
        self._command_lock = asyncio.Lock()
        self._pending_ack: Optional[asyncio.Future[dict[str, Any]]] = None
        self._pending_command: Optional[str] = None
        self._closed = False

    @property
    def is_busy(self) -> bool:
        return self._command_lock.locked()

    def ws_url(self) -> str:
        host = self.config.soloist_ws_host
        port = self.config.soloist_ws_port
        data_dir = Path(self.config.soloist_data_dir)
        addr_file = data_dir / "ws.addr"
        port_file = data_dir / "ws.port"
        with contextlib.suppress(Exception):
            if addr_file.is_file() and port_file.is_file():
                discovered_addr = addr_file.read_text(encoding="utf-8").strip()
                discovered_port = int(port_file.read_text(encoding="utf-8").strip())
                if discovered_addr and discovered_port > 0:
                    host, port = discovered_addr, discovered_port
        if host in ("0.0.0.0", "::"):
            host = "127.0.0.1"
        if ":" in host and not host.startswith("["):
            host = f"[{host}]"
        return f"ws://{host}:{port}"

    async def start(self) -> None:
        self._closed = False
        self._session = ClientSession()
        self._runner_task = asyncio.create_task(self._connection_loop())

    async def stop(self) -> None:
        self._closed = True
        if self._runner_task is not None:
            self._runner_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._runner_task
        if self._ws is not None:
            with contextlib.suppress(Exception):
                await self._ws.close()
        if self._session is not None:
            await self._session.close()

    async def _connection_loop(self) -> None:
        assert self._session is not None
        while not self._closed:
            url = self.ws_url()
            try:
                async with self._session.ws_connect(url, heartbeat=20) as ws:
                    self._ws = ws
                    self.state.connected = True
                    self.state.last_error = ""
                    LOG.info("Connected to local Soloist WebSocket at %s", url)
                    await ws.send_json({"type": "command", "command": "get_auth_state"})
                    async for msg in ws:
                        if msg.type == WSMsgType.TEXT:
                            self._handle_message(msg.data)
                        elif msg.type in (WSMsgType.CLOSE, WSMsgType.ERROR):
                            break
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                LOG.debug("Soloist WS unavailable (%s): %s", url, exc)
            finally:
                self._ws = None
                self.state.connected = False
                self.state.speed = 0.0
                if self._pending_ack is not None and not self._pending_ack.done():
                    self._pending_ack.set_exception(ConnectionError("Soloist WebSocket disconnected"))
            await asyncio.sleep(1.5)

    def _handle_message(self, raw: str) -> None:
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            return
        if not isinstance(payload, dict):
            return

        event_type = payload.get("type")
        self.state.apply_event(payload)

        if self._pending_ack is not None and not self._pending_ack.done():
            if event_type == "error":
                self._pending_ack.set_result(payload)
            elif event_type == "command_result":
                ack_cmd = payload.get("command")
                if ack_cmd is None or self._pending_command is None or ack_cmd == self._pending_command:
                    self._pending_ack.set_result(payload)

    async def send_command(
        self,
        command: str,
        params: Optional[dict[str, Any]] = None,
        wait_ack: bool = True,
        timeout_sec: float = 5.0,
    ) -> dict[str, Any]:
        async with self._command_lock:
            ws = self._ws
            if ws is None or ws.closed:
                raise ConnectionError("Soloist 后台未连接，请检查服务器容器状态")

            frame: dict[str, Any] = {"type": "command", "command": command}
            if params:
                frame.update(params)

            if not wait_ack:
                await ws.send_json(frame)
                return {"type": "sent", "command": command}

            loop = asyncio.get_running_loop()
            fut: asyncio.Future[dict[str, Any]] = loop.create_future()
            self._pending_ack = fut
            self._pending_command = command
            try:
                await ws.send_json(frame)
                result = await asyncio.wait_for(fut, timeout=timeout_sec)
            except asyncio.TimeoutError:
                # Some Soloist commands update state asynchronously without a prompt ack.
                return {"type": "timeout", "command": command}
            finally:
                if self._pending_ack is fut:
                    self._pending_ack = None
                    self._pending_command = None
                if fut.done() and not fut.cancelled():
                    with contextlib.suppress(Exception):
                        fut.exception()

            if result.get("type") == "error":
                raise RuntimeError(str(result.get("message") or f"Soloist rejected {command}"))
            return result


class StreamManager:
    """Owns the single active on-demand ffmpeg live stream and auto-pause lifecycle."""

    def __init__(self, config: BridgeConfig, soloist: SoloistWsClient) -> None:
        self.config = config
        self.soloist = soloist
        self.stream_gen: int = 1
        self._active_stream_id: int = 0
        self._active_cancel_event: Optional[asyncio.Event] = None
        self._auto_pause_task: Optional[asyncio.Task[None]] = None
        self._suppressed_auto_pause_ids: set[int] = set()

    @property
    def stream_active(self) -> bool:
        return self._active_cancel_event is not None and not self._active_cancel_event.is_set()

    def bump_generation(self) -> int:
        self.stream_gen += 1
        return self.stream_gen

    def cancel_auto_pause(self) -> None:
        if self._auto_pause_task is not None and not self._auto_pause_task.done():
            self._auto_pause_task.cancel()
        self._auto_pause_task = None

    def stop_active_stream(self) -> None:
        self.cancel_auto_pause()
        if self._active_stream_id > 0:
            self._suppressed_auto_pause_ids.add(self._active_stream_id)
        if self._active_cancel_event is not None:
            self._active_cancel_event.set()
            self._active_cancel_event = None

    def register_stream(self) -> tuple[int, asyncio.Event]:
        self.cancel_auto_pause()
        if self._active_cancel_event is not None:
            self._active_cancel_event.set()
        self._active_stream_id += 1
        self._suppressed_auto_pause_ids.discard(self._active_stream_id)
        cancel_event = asyncio.Event()
        self._active_cancel_event = cancel_event
        return self._active_stream_id, cancel_event

    def on_stream_finished(self, stream_id: int, schedule_auto_pause: bool = True) -> None:
        suppressed = stream_id in self._suppressed_auto_pause_ids
        self._suppressed_auto_pause_ids.discard(stream_id)
        if stream_id != self._active_stream_id:
            return
        self._active_cancel_event = None
        if not schedule_auto_pause or suppressed or self.config.auto_pause_delay_sec <= 0:
            return
        self.cancel_auto_pause()
        self._auto_pause_task = asyncio.create_task(self._delayed_auto_pause(stream_id))

    async def _delayed_auto_pause(self, disconnected_stream_id: int) -> None:
        try:
            await asyncio.sleep(self.config.auto_pause_delay_sec)
            if self._active_stream_id != disconnected_stream_id:
                return
            if self.soloist.state.connected and self.soloist.state.playback_status == "playing":
                LOG.info(
                    "No watch stream reconnected within %.0fs; auto-pausing Soloist",
                    self.config.auto_pause_delay_sec,
                )
                with contextlib.suppress(Exception):
                    await self.soloist.send_command("pause", wait_ack=False)
        except asyncio.CancelledError:
            return


async def _drain_stderr(stream: Optional[asyncio.StreamReader], stream_id: int) -> None:
    if stream is None:
        return
    try:
        while True:
            line = await stream.readline()
            if not line:
                break
            text = line.decode("utf-8", errors="replace").strip()
            if text:
                LOG.warning("ffmpeg[#%d]: %s", stream_id, text)
    except asyncio.CancelledError:
        return
    except Exception:
        return


class SoloistBridgeApp:
    """HTTP API + streaming server wrapping SoloistWsClient and StreamManager."""

    def __init__(
        self,
        config: BridgeConfig,
        soloist: Optional[SoloistWsClient] = None,
        streams: Optional[StreamManager] = None,
        expired_marker_path: Optional[Path] = None,
        post_command_settle_sec: float = 0.15,
        zc_endpoint_file: Optional[Path] = None,
        proc_net_tcp_path: Optional[Path] = None,
        proc_net_tcp6_path: Optional[Path] = None,
        zc_status_cache_ttl_sec: float = ZC_STATUS_CACHE_TTL_SEC,
        zc_probe_timeout_sec: float = ZC_PROBE_TIMEOUT_SEC,
        zc_proxy_timeout_sec: float = ZC_PROXY_TIMEOUT_SEC,
        post_zc_auth_refresh_delay_sec: float = 0.5,
    ) -> None:
        self.config = config
        self.soloist = soloist or SoloistWsClient(config)
        self.streams = streams or StreamManager(config, self.soloist)
        self.soloist_version = read_soloist_version(config.soloist_bin)
        self._expired_marker_override = expired_marker_path
        self._zc_file_override = zc_endpoint_file
        self._proc_net_tcp_path = proc_net_tcp_path if proc_net_tcp_path is not None else PROC_NET_TCP_PATH
        if proc_net_tcp6_path is not None:
            self._proc_net_tcp6_path: Optional[Path] = proc_net_tcp6_path
        elif proc_net_tcp_path is None:
            self._proc_net_tcp6_path = PROC_NET_TCP6_PATH
        else:
            self._proc_net_tcp6_path = None
        self.post_command_settle_sec = max(0.0, post_command_settle_sec)
        self.zc_status_cache_ttl_sec = max(0.0, zc_status_cache_ttl_sec)
        self.zc_probe_timeout_sec = max(0.1, zc_probe_timeout_sec)
        self.zc_proxy_timeout_sec = max(0.5, zc_proxy_timeout_sec)
        self.post_zc_auth_refresh_delay_sec = max(0.0, post_zc_auth_refresh_delay_sec)
        self._http_session: Optional[ClientSession] = None
        self._zc_endpoint: Optional[tuple[int, str]] = None
        self._zc_status_cache: Optional[tuple[bool, float]] = None
        self._bg_tasks: set[asyncio.Task[None]] = set()

    def _is_expired(self) -> bool:
        marker = self._expired_marker_override if self._expired_marker_override is not None else EXPIRED_MARKER_PATH
        return marker.exists()

    def _zc_file_path(self) -> Path:
        return self._zc_file_override if self._zc_file_override is not None else ZC_ENDPOINT_FILE_PATH

    def _zc_device_name(self) -> str:
        name = (self.soloist.state.device_name or "").strip()
        if name:
            return name
        env_name = (os.environ.get("SOLOIST_DEVICE_NAME", "Spotfurry Cloud") or "").strip()
        return env_name or "Spotfurry Cloud"

    def _excluded_zc_ports(self) -> set[int]:
        excluded = {self.config.bridge_port, self.config.soloist_ws_port}
        port_file = Path(self.config.soloist_data_dir) / "ws.port"
        with contextlib.suppress(Exception):
            if port_file.is_file():
                discovered_port = int(port_file.read_text(encoding="utf-8").strip())
                if 1 <= discovered_port <= 65535:
                    excluded.add(discovered_port)
        return excluded

    def _read_zc_marker(self) -> Optional[tuple[int, str]]:
        path = self._zc_file_path()
        try:
            if not path.is_file():
                return None
            return parse_zeroconf_marker(path.read_text(encoding="utf-8"))
        except Exception:
            return None

    def invalidate_zeroconf_cache(self) -> None:
        self._zc_endpoint = None
        self._zc_status_cache = None

    async def _get_http_session(self) -> ClientSession:
        if self._http_session is None or self._http_session.closed:
            self._http_session = ClientSession()
        return self._http_session

    async def discover_zeroconf_endpoint(self, *, force_refresh: bool = False) -> Optional[tuple[int, str]]:
        """Discover local Soloist ZeroConf `(port, path)` via marker file or `/proc/net/tcp` fallback."""
        if self.soloist.state.logged_in:
            self.invalidate_zeroconf_cache()
            return None

        excluded = self._excluded_zc_ports()
        marker = self._read_zc_marker()
        if marker is not None and marker[0] in excluded:
            marker = None

        if not force_refresh and self._zc_endpoint is not None:
            if marker is None or marker == self._zc_endpoint:
                return self._zc_endpoint
            # Marker changed (e.g. Soloist restarted on a new port); re-probe.
            self._zc_endpoint = None

        session = await self._get_http_session()
        probed_ports: set[int] = set()

        # Fast path: marker file written by entrypoint.sh
        if marker is not None:
            m_port, m_path = marker
            probed_ports.add(m_port)
            if await probe_zeroconf_endpoint(
                session, m_port, path=m_path, timeout_sec=self.zc_probe_timeout_sec
            ):
                self._zc_endpoint = (m_port, m_path)
                return self._zc_endpoint

        # Fallback: inspect /proc/net/tcp (and /proc/net/tcp6) for LISTEN sockets and probe getInfo
        candidates: list[int] = []
        seen_candidates: set[int] = set(probed_ports)
        for proc_path, is_v6 in (
            (self._proc_net_tcp_path, False),
            (self._proc_net_tcp6_path, True),
        ):
            if proc_path is None:
                continue
            try:
                content = proc_path.read_text(encoding="utf-8")
            except Exception:
                continue
            for port in parse_proc_net_tcp_listening_ports(content, exclude_ports=excluded, ipv6=is_v6):
                if port not in seen_candidates:
                    seen_candidates.add(port)
                    candidates.append(port)

        found_port = await _probe_first_valid_port(
            session, candidates, path="/zc", timeout_sec=self.zc_probe_timeout_sec
        )
        if found_port is not None:
            self._zc_endpoint = (found_port, "/zc")
            return self._zc_endpoint

        self._zc_endpoint = None
        return None

    async def check_zeroconf_available(self) -> bool:
        """Check whether local Soloist ZeroConf pairing is currently reachable (short TTL cache)."""
        if self._is_expired() or not self.soloist.state.connected or self.soloist.state.logged_in:
            if self.soloist.state.logged_in or not self.soloist.state.connected:
                self.invalidate_zeroconf_cache()
            return False

        now = time.monotonic()
        if self._zc_status_cache is not None:
            cached_val, cached_ts = self._zc_status_cache
            if (now - cached_ts) < self.zc_status_cache_ttl_sec:
                return cached_val

        available = False
        if self._zc_endpoint is not None:
            marker = self._read_zc_marker()
            if marker is None or marker == self._zc_endpoint:
                session = await self._get_http_session()
                c_port, c_path = self._zc_endpoint
                if await probe_zeroconf_endpoint(
                    session, c_port, path=c_path, timeout_sec=self.zc_probe_timeout_sec
                ):
                    available = True
                else:
                    self._zc_endpoint = None

        if not available:
            endpoint = await self.discover_zeroconf_endpoint(force_refresh=True)
            available = endpoint is not None

        self._zc_status_cache = (available, time.monotonic())
        return available

    def _schedule_auth_state_refresh(self) -> None:
        async def _refresh() -> None:
            try:
                if self.post_zc_auth_refresh_delay_sec > 0:
                    await asyncio.sleep(self.post_zc_auth_refresh_delay_sec)
                if self.soloist.state.connected and not self.soloist.state.logged_in:
                    with contextlib.suppress(Exception):
                        await self.soloist.send_command("get_auth_state", wait_ack=False)
            except asyncio.CancelledError:
                return

        task = asyncio.create_task(_refresh())
        self._bg_tasks.add(task)
        task.add_done_callback(self._bg_tasks.discard)

    def _require_auth(self, request: web.Request, *, allow_query_token: bool = True) -> None:
        provided = extract_bearer_token(request, allow_query=allow_query_token)
        if not is_authorized(provided, self.config.bridge_token):
            raise web.HTTPUnauthorized(
                text=json.dumps({"ok": False, "error": "Unauthorized: invalid bridge token"}),
                content_type="application/json",
                headers={"WWW-Authenticate": 'Bearer realm="spotfurry-soloist"'},
            )

    def _require_logged_in(self) -> None:
        if self._is_expired():
            raise web.HTTPServiceUnavailable(
                text=json.dumps(
                    {
                        "ok": False,
                        "error": "Soloist 90 天构建已过期，请在服务器执行 ./scripts/update-soloist.sh 更新",
                    },
                    ensure_ascii=False,
                ),
                content_type="application/json",
            )
        if not self.soloist.state.connected:
            raise web.HTTPServiceUnavailable(
                text=json.dumps(
                    {"ok": False, "error": "Soloist 进程尚未就绪，请稍候重试"},
                    ensure_ascii=False,
                ),
                content_type="application/json",
            )
        if not self.soloist.state.logged_in:
            raise web.HTTPServiceUnavailable(
                text=json.dumps(
                    {
                        "ok": False,
                        "error": "服务器 Soloist 尚未完成首次 Spotify Connect 配对，请先在服务器运行配对命令",
                    },
                    ensure_ascii=False,
                ),
                content_type="application/json",
            )

    def build_status_payload(self, *, zc_available: Optional[bool] = None) -> dict[str, Any]:
        st = self.soloist.state
        now_ms = int(time.time() * 1000)
        expired = self._is_expired()
        if zc_available is None:
            if expired or not st.connected or st.logged_in:
                resolved_zc_available = False
            elif self._zc_status_cache is not None:
                cached_val, cached_ts = self._zc_status_cache
                resolved_zc_available = (
                    cached_val if (time.monotonic() - cached_ts) < self.zc_status_cache_ttl_sec else False
                )
            else:
                resolved_zc_available = False
        else:
            resolved_zc_available = bool(zc_available) and st.connected and not st.logged_in and not expired
        return {
            "ok": True,
            "soloist_connected": st.connected,
            "soloist_expired": expired,
            "soloist_version": self.soloist_version,
            "logged_in": st.logged_in,
            "is_active": st.is_active,
            "device_name": st.device_name,
            "zc_available": resolved_zc_available,
            "zc_device_name": self._zc_device_name(),
            "playback_status": st.playback_status,
            "audio_quality": {
                "tier": st.audio_quality_tier,
                "source_bit_depth": st.audio_quality_bit_depth,
            },
            "track": st.track,
            "position_ms": st.interpolated_position_ms(now_ms),
            "position_timestamp_ms": now_ms,
            "speed": st.speed,
            "volume": st.volume,
            "stream_gen": self.streams.stream_gen,
            "stream_active": self.streams.stream_active,
            "stream_format": self.config.stream_format,
            "bitrate_kbps": self.config.stream_bitrate_kbps,
            "last_error": st.last_error,
        }

    async def handle_health(self, _request: web.Request) -> web.Response:
        return web.json_response({"ok": True})

    async def handle_status(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        if self.soloist.state.connected and not getattr(self.soloist, "is_busy", False):
            if self.soloist.state.logged_in:
                with contextlib.suppress(Exception):
                    await self.soloist.send_command("get_state", wait_ack=False)
            elif not self._is_expired():
                with contextlib.suppress(Exception):
                    await self.soloist.send_command("get_auth_state", wait_ack=False)
        zc_available = await self.check_zeroconf_available()
        return web.json_response(self.build_status_payload(zc_available=zc_available))

    async def handle_zc(self, request: web.Request) -> web.Response:
        """Authenticated reverse proxy to local Soloist `/zc` while unpaired."""
        self._require_auth(request, allow_query_token=False)
        no_store = {"Cache-Control": "no-store"}

        if self._is_expired():
            return web.json_response(
                {
                    "ok": False,
                    "error": "Soloist 90 天构建已过期，请在服务器执行 ./scripts/update-soloist.sh 更新",
                },
                status=503,
                headers=no_store,
            )
        if not self.soloist.state.connected:
            return web.json_response(
                {"ok": False, "error": "Soloist 进程尚未就绪，请稍候重试"},
                status=503,
                headers=no_store,
            )
        if self.soloist.state.logged_in:
            self.invalidate_zeroconf_cache()
            return web.json_response(
                {"ok": False, "error": "Soloist 已完成配对，临时配对通道已自动关闭"},
                status=409,
                headers=no_store,
            )

        body_bytes: Optional[bytes] = None
        if request.method == "POST":
            raw_cl = request.headers.get("Content-Length")
            if raw_cl is not None:
                try:
                    if int(raw_cl.strip()) > ZC_MAX_BODY_BYTES:
                        return web.json_response(
                            {"ok": False, "error": "ZeroConf request body exceeds 64 KiB limit"},
                            status=413,
                            headers=no_store,
                        )
                except ValueError:
                    return web.json_response(
                        {"ok": False, "error": "Invalid Content-Length header"},
                        status=400,
                        headers=no_store,
                    )
            chunks: list[bytes] = []
            total = 0
            async for chunk in request.content.iter_chunked(8192):
                total += len(chunk)
                if total > ZC_MAX_BODY_BYTES:
                    return web.json_response(
                        {"ok": False, "error": "ZeroConf request body exceeds 64 KiB limit"},
                        status=413,
                        headers=no_store,
                    )
                chunks.append(chunk)
            body_bytes = b"".join(chunks)

        endpoint = await self.discover_zeroconf_endpoint()
        if endpoint is None:
            return web.json_response(
                {"ok": False, "error": "Soloist 本地 ZeroConf 服务暂不可用，请稍候重试"},
                status=503,
                headers=no_store,
            )

        forward_headers: dict[str, str] = {}
        incoming_ct = request.headers.get("Content-Type")
        if incoming_ct:
            forward_headers["Content-Type"] = incoming_ct

        raw_query = request.query_string
        session = await self._get_http_session()
        upstream_status = 0
        upstream_ct = "application/json"
        upstream_body = b""
        zc_path = endpoint[1]

        for attempt in range(2):
            zc_port, zc_path = endpoint
            target_url = f"http://127.0.0.1:{zc_port}{zc_path}"
            if raw_query:
                target_url = f"{target_url}?{raw_query}"
            try:
                async with session.request(
                    request.method,
                    target_url,
                    headers=forward_headers or None,
                    data=body_bytes,
                    timeout=ClientTimeout(total=self.zc_proxy_timeout_sec),
                ) as resp:
                    upstream_status = resp.status
                    upstream_ct = resp.headers.get("Content-Type") or "application/json"
                    upstream_body = await resp.read()
                break
            except ClientConnectorError:
                self.invalidate_zeroconf_cache()
                if attempt == 0:
                    refreshed = await self.discover_zeroconf_endpoint(force_refresh=True)
                    if refreshed is not None:
                        endpoint = refreshed
                        continue
                return web.json_response(
                    {"ok": False, "error": "无法连接本地 Soloist ZeroConf 服务"},
                    status=503,
                    headers=no_store,
                )
            except (ClientError, asyncio.TimeoutError, OSError):
                self.invalidate_zeroconf_cache()
                return web.json_response(
                    {"ok": False, "error": "转发本地 Soloist ZeroConf 请求失败"},
                    status=502,
                    headers=no_store,
                )

        raw_action = request.query.get("action", "").strip()
        if raw_action and ZC_ACTION_SAFE_RE.match(raw_action):
            LOG.info("Proxied ZeroConf %s action=%s -> %d", request.method, raw_action, upstream_status)
        else:
            LOG.info("Proxied ZeroConf %s %s -> %d", request.method, zc_path, upstream_status)

        if request.method == "POST" and upstream_status == 200:
            self._schedule_auth_state_refresh()

        return web.Response(
            status=upstream_status,
            body=upstream_body,
            headers={
                "Content-Type": upstream_ct,
                "Cache-Control": "no-store",
            },
        )

    async def handle_play(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()

        body: dict[str, Any] = {}
        if request.can_read_body:
            raw = await request.text()
            if raw.strip():
                try:
                    parsed = json.loads(raw)
                except json.JSONDecodeError as exc:
                    return web.json_response({"ok": False, "error": f"Invalid JSON: {exc}"}, status=400)
                if not isinstance(parsed, dict):
                    return web.json_response({"ok": False, "error": "JSON body must be an object"}, status=400)
                body = parsed

        uri = str(body.get("uri") or "").strip()
        if uri and not SPOTIFY_URI_RE.match(uri):
            return web.json_response({"ok": False, "error": "Spotify URI 格式无效"}, status=400)

        queue_uris_raw = body.get("queue_uris") or []
        queue_uris: list[str] = []
        if isinstance(queue_uris_raw, list):
            for candidate in queue_uris_raw[:MAX_QUEUE_URIS]:
                text = str(candidate or "").strip()
                if TRACK_URI_RE.match(text):
                    queue_uris.append(text)

        try:
            if not self.soloist.state.is_active:
                with contextlib.suppress(Exception):
                    await self.soloist.send_command("activate", timeout_sec=3.0)
            if self.soloist.state.volume < 95:
                with contextlib.suppress(Exception):
                    await self.soloist.send_command("set_volume", {"volume": 100}, timeout_sec=2.0)

            if uri:
                await self.soloist.send_command("play", {"uri": uri}, timeout_sec=6.0)
                for q_uri in queue_uris:
                    with contextlib.suppress(Exception):
                        await self.soloist.send_command("add_to_queue", {"uri": q_uri}, timeout_sec=2.0)
                self.streams.bump_generation()
            else:
                await self.soloist.send_command("play", timeout_sec=4.0)

            with contextlib.suppress(Exception):
                await self.soloist.send_command("get_state", wait_ack=False)
            if self.post_command_settle_sec > 0:
                await asyncio.sleep(self.post_command_settle_sec)
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)

        return web.json_response(self.build_status_payload())

    async def handle_pause(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()
        try:
            await self.soloist.send_command("pause", timeout_sec=4.0)
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)
        return web.json_response(self.build_status_payload())

    async def handle_resume(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()
        try:
            if not self.soloist.state.is_active:
                with contextlib.suppress(Exception):
                    await self.soloist.send_command("activate", timeout_sec=3.0)
            await self.soloist.send_command("play", timeout_sec=4.0)
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)
        return web.json_response(self.build_status_payload())

    async def handle_next(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()
        try:
            await self.soloist.send_command("skip_next", timeout_sec=4.0)
            self.streams.bump_generation()
            if self.post_command_settle_sec > 0:
                await asyncio.sleep(self.post_command_settle_sec)
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)
        return web.json_response(self.build_status_payload())

    async def handle_prev(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()
        try:
            await self.soloist.send_command("skip_prev", timeout_sec=4.0)
            self.streams.bump_generation()
            if self.post_command_settle_sec > 0:
                await asyncio.sleep(self.post_command_settle_sec)
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)
        return web.json_response(self.build_status_payload())

    async def handle_seek(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()
        try:
            body = await request.json()
            if not isinstance(body, dict):
                raise ValueError("JSON body must be an object")
            raw_pos = body.get("position_ms", -1)
            if isinstance(raw_pos, bool):
                raise ValueError("position_ms must be an integer")
            pos_ms = int(raw_pos)
            if pos_ms < 0:
                raise ValueError("position_ms must be >= 0")
        except Exception as exc:
            return web.json_response({"ok": False, "error": f"Invalid seek request: {exc}"}, status=400)

        try:
            await self.soloist.send_command("seek", {"position_ms": pos_ms}, timeout_sec=5.0)
            self.streams.bump_generation()
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)
        return web.json_response(self.build_status_payload())

    async def handle_stop(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self.streams.stop_active_stream()
        if self.soloist.state.connected and self.soloist.state.logged_in:
            with contextlib.suppress(Exception):
                await self.soloist.send_command("pause", timeout_sec=3.0)
        return web.json_response(self.build_status_payload())

    async def handle_activate(self, request: web.Request) -> web.Response:
        self._require_auth(request)
        self._require_logged_in()
        try:
            await self.soloist.send_command("activate", timeout_sec=4.0)
        except Exception as exc:
            return web.json_response({"ok": False, "error": str(exc)}, status=502)
        return web.json_response(self.build_status_payload())

    async def handle_stream(self, request: web.Request) -> web.StreamResponse:
        self._require_auth(request)
        self._require_logged_in()

        fmt = request.query.get("format", self.config.stream_format).strip().lower()
        if fmt not in ("mp3", "aac"):
            fmt = self.config.stream_format

        cmd, content_type = build_ffmpeg_command(
            monitor_source=self.config.pulse_monitor_source,
            fmt=fmt,
            bitrate_kbps=self.config.stream_bitrate_kbps,
        )

        stream_id, cancel_event = self.streams.register_stream()
        proc: Optional[asyncio.subprocess.Process] = None
        stderr_task: Optional[asyncio.Task[None]] = None
        LOG.info("Opening audio stream #%d (%s %dkbps)", stream_id, fmt, self.config.stream_bitrate_kbps)

        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
        except Exception as exc:
            self.streams.on_stream_finished(stream_id, schedule_auto_pause=False)
            LOG.error("Failed to launch ffmpeg for stream #%d: %s", stream_id, exc)
            return web.json_response(
                {"ok": False, "error": f"音频编码器启动失败: {exc}"},
                status=503,
            )

        assert proc.stdout is not None
        stderr_task = asyncio.create_task(_drain_stderr(proc.stderr, stream_id))

        response = web.StreamResponse(
            status=200,
            headers={
                "Content-Type": content_type,
                "Accept-Ranges": "none",
                "Cache-Control": "no-store, no-cache, must-revalidate",
                "Pragma": "no-cache",
                "X-Accel-Buffering": "no",
                "X-Stream-Generation": str(self.streams.stream_gen),
            },
        )
        prepared = False
        cancel_task = asyncio.create_task(cancel_event.wait())
        try:
            await response.prepare(request)
            prepared = True
            while not cancel_event.is_set():
                read_task = asyncio.create_task(proc.stdout.read(4096))
                done, _pending = await asyncio.wait(
                    {read_task, cancel_task},
                    return_when=asyncio.FIRST_COMPLETED,
                )
                if cancel_task in done:
                    read_task.cancel()
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await read_task
                    break
                chunk = read_task.result()
                if not chunk:
                    break
                await response.write(chunk)
        except (ConnectionResetError, asyncio.CancelledError, BrokenPipeError):
            LOG.info("Audio stream #%d disconnected by client", stream_id)
        except Exception as exc:
            LOG.warning("Audio stream #%d stopped with error: %s", stream_id, exc)
        finally:
            cancel_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await cancel_task
            if proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), timeout=2.0)
                except asyncio.TimeoutError:
                    with contextlib.suppress(ProcessLookupError):
                        proc.kill()
                    with contextlib.suppress(Exception):
                        await asyncio.wait_for(proc.wait(), timeout=1.0)
            if stderr_task is not None:
                stderr_task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await stderr_task
            if prepared:
                with contextlib.suppress(Exception):
                    await response.write_eof()
            self.streams.on_stream_finished(stream_id)
            LOG.info("Closed audio stream #%d", stream_id)

        return response

    def create_web_app(self) -> web.Application:
        app = web.Application()
        app.router.add_get("/health", self.handle_health)
        app.router.add_get("/api/status", self.handle_status)
        app.router.add_post("/api/play", self.handle_play)
        app.router.add_post("/api/pause", self.handle_pause)
        app.router.add_post("/api/resume", self.handle_resume)
        app.router.add_post("/api/next", self.handle_next)
        app.router.add_post("/api/prev", self.handle_prev)
        app.router.add_post("/api/seek", self.handle_seek)
        app.router.add_post("/api/stop", self.handle_stop)
        app.router.add_post("/api/activate", self.handle_activate)
        app.router.add_get("/api/zc", self.handle_zc)
        app.router.add_post("/api/zc", self.handle_zc)
        app.router.add_get("/stream", self.handle_stream)

        async def on_startup(_app: web.Application) -> None:
            await self._get_http_session()
            await self.soloist.start()

        async def on_cleanup(_app: web.Application) -> None:
            self.streams.stop_active_stream()
            for task in list(self._bg_tasks):
                task.cancel()
            if self._bg_tasks:
                await asyncio.gather(*list(self._bg_tasks), return_exceptions=True)
            self._bg_tasks.clear()
            if self._http_session is not None and not self._http_session.closed:
                await self._http_session.close()
            self._http_session = None
            await self.soloist.stop()

        app.on_startup.append(on_startup)
        app.on_cleanup.append(on_cleanup)
        return app


def main() -> None:
    config = BridgeConfig.from_env()
    bridge = SoloistBridgeApp(config)
    app = bridge.create_web_app()
    LOG.info(
        "Spotfurry Soloist Bridge listening on %s:%d (format=%s %dkbps)",
        config.bridge_host,
        config.bridge_port,
        config.stream_format,
        config.stream_bitrate_kbps,
    )
    web.run_app(app, host=config.bridge_host, port=config.bridge_port, access_log=None)


if __name__ == "__main__":
    main()
