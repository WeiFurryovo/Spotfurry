#!/usr/bin/env python3
"""Unit and HTTP endpoint tests for Spotfurry Soloist Bridge."""

from __future__ import annotations

import asyncio
import hmac
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Optional
from unittest import mock
from urllib.parse import parse_qs, urlparse

from aiohttp.test_utils import TestClient, TestServer, make_mocked_request

BRIDGE_DIR = Path(__file__).resolve().parent
if str(BRIDGE_DIR) not in sys.path:
    sys.path.insert(0, str(BRIDGE_DIR))

import bridge  # noqa: E402


TEST_TOKEN = "0123456789abcdef0123456789abcdef"


class FakeSoloistWsClient:
    """In-memory mock replacement for SoloistWsClient used by HTTP endpoint tests."""

    def __init__(self) -> None:
        self.state = bridge.SoloistState(
            connected=True,
            logged_in=True,
            is_active=True,
            device_name="Spotfurry Cloud",
            playback_status="playing",
            audio_quality_tier="lossless",
            audio_quality_bit_depth=24,
            track={
                "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
                "entity_type": "track",
                "title": "Test Track",
                "artist": "Test Artist",
                "album": "Test Album",
                "cover_url": "https://i.scdn.co/image/cover",
                "duration_ms": 210000,
            },
            position_ms=15000,
            position_timestamp_ms=0,
            speed=1.0,
            volume=100,
        )
        self.commands: list[tuple[str, Optional[dict[str, Any]], bool]] = []
        self.started = False
        self.stopped = False
        self.fail_commands: dict[str, Exception] = {}
        self.is_busy = False

    async def start(self) -> None:
        self.started = True

    async def stop(self) -> None:
        self.stopped = True

    async def send_command(
        self,
        command: str,
        params: Optional[dict[str, Any]] = None,
        wait_ack: bool = True,
        timeout_sec: float = 5.0,
    ) -> dict[str, Any]:
        del timeout_sec
        self.commands.append((command, params, wait_ack))
        if command in self.fail_commands:
            raise self.fail_commands[command]
        if command == "pause":
            self.state.playback_status = "paused"
            self.state.speed = 0.0
        elif command == "play":
            self.state.playback_status = "playing"
            self.state.speed = 1.0
        elif command == "activate":
            self.state.is_active = True
        elif command == "set_volume" and params and "volume" in params:
            self.state.volume = int(params["volume"])
        elif command == "seek" and params and "position_ms" in params:
            self.state.position_ms = int(params["position_ms"])
        return {"type": "command_result", "command": command}


class TestParseEntity(unittest.TestCase):
    def test_parses_full_soloist_entity(self) -> None:
        entity = {
            "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
            "entity_type": "track",
            "decorations": {
                "identity": {"name": "My Song"},
                "creators": [
                    {"entity": {"decorations": {"identity": {"name": "Artist One"}}}},
                    {"entity": {"decorations": {"identity": {"name": "Artist Two"}}}},
                ],
                "parent": {
                    "entity": {"decorations": {"identity": {"name": "Album Name"}}},
                },
                "visual_identity": {
                    "cover": [
                        {"url": "https://img/small.jpg", "size": "small"},
                        {"url": "https://img/large.jpg", "size": "large"},
                    ]
                },
                "playback": {"duration_ms": 210000},
            },
        }
        parsed = bridge.parse_entity(entity)
        self.assertEqual(
            parsed,
            {
                "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
                "entity_type": "track",
                "title": "My Song",
                "artist": "Artist One, Artist Two",
                "album": "Album Name",
                "cover_url": "https://img/large.jpg",
                "duration_ms": 210000,
            },
        )

    def test_cover_falls_back_to_first_when_no_preferred_size(self) -> None:
        entity = {
            "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
            "decorations": {
                "visual_identity": {
                    "cover": [{"url": "https://img/xlarge.jpg", "size": "xlarge"}]
                }
            },
        }
        parsed = bridge.parse_entity(entity)
        assert parsed is not None
        self.assertEqual(parsed["cover_url"], "https://img/xlarge.jpg")

    def test_returns_none_for_invalid_or_empty_entity(self) -> None:
        self.assertIsNone(bridge.parse_entity(None))
        self.assertIsNone(bridge.parse_entity({}))
        self.assertIsNone(bridge.parse_entity({"uri": "   ", "decorations": {"identity": {"name": ""}}}))

    def test_handles_malformed_nested_fields_and_bool_duration(self) -> None:
        entity = {
            "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
            "decorations": {
                "identity": "not-a-dict",
                "creators": "not-a-list",
                "parent": None,
                "visual_identity": {"cover": ["bad"]},
                "playback": {"duration_ms": True},
            },
        }
        parsed = bridge.parse_entity(entity)
        assert parsed is not None
        self.assertEqual(parsed["title"], "")
        self.assertEqual(parsed["artist"], "")
        self.assertEqual(parsed["album"], "")
        self.assertEqual(parsed["cover_url"], "")
        self.assertEqual(parsed["duration_ms"], 0)


class TestAuthHelpers(unittest.TestCase):
    def test_extract_bearer_token_header_and_query(self) -> None:
        req_header = make_mocked_request("GET", "/api/status", headers={"Authorization": "Bearer  abc123  "})
        self.assertEqual(bridge.extract_bearer_token(req_header), "abc123")

        req_lower = make_mocked_request("GET", "/api/status", headers={"Authorization": "bearer lowerTok"})
        self.assertEqual(bridge.extract_bearer_token(req_lower), "lowerTok")

        req_query = make_mocked_request("GET", "/stream?token=queryTok")
        self.assertEqual(bridge.extract_bearer_token(req_query), "queryTok")

        req_both = make_mocked_request(
            "GET", "/stream?token=queryTok", headers={"Authorization": "Bearer headerTok"}
        )
        self.assertEqual(bridge.extract_bearer_token(req_both), "headerTok")

        req_none = make_mocked_request("GET", "/api/status")
        self.assertEqual(bridge.extract_bearer_token(req_none), "")

    def test_is_authorized_uses_constant_time_compare(self) -> None:
        with mock.patch("bridge.hmac.compare_digest", wraps=hmac.compare_digest) as spy:
            self.assertTrue(bridge.is_authorized(TEST_TOKEN, TEST_TOKEN))
            self.assertFalse(bridge.is_authorized("wrong-token", TEST_TOKEN))
            self.assertEqual(spy.call_count, 2)

        self.assertFalse(bridge.is_authorized("", TEST_TOKEN))
        self.assertFalse(bridge.is_authorized(TEST_TOKEN, ""))
        self.assertFalse(bridge.is_authorized(TEST_TOKEN[:-1], TEST_TOKEN))


class TestConfigAndFfmpegCommand(unittest.TestCase):
    def test_build_ffmpeg_command_mp3(self) -> None:
        cmd, mime = bridge.build_ffmpeg_command("spotfurry.monitor", "mp3", 192)
        self.assertEqual(mime, "audio/mpeg")
        self.assertEqual(cmd[0], "ffmpeg")
        self.assertIn("pulse", cmd)
        self.assertIn("spotfurry.monitor", cmd)
        self.assertIn("libmp3lame", cmd)
        self.assertIn("192k", cmd)
        self.assertIn("-reservoir", cmd)
        self.assertIn("-flush_packets", cmd)
        self.assertEqual(cmd[-1], "pipe:1")

    def test_build_ffmpeg_command_aac_and_clamping(self) -> None:
        cmd, mime = bridge.build_ffmpeg_command("custom.monitor", "AAC", 128)
        self.assertEqual(mime, "audio/aac")
        self.assertIn("custom.monitor", cmd)
        self.assertIn("aac", cmd)
        self.assertIn("128k", cmd)
        self.assertIn("adts", cmd)
        self.assertEqual(cmd[-1], "pipe:1")

        cmd_low, _ = bridge.build_ffmpeg_command("spotfurry.monitor", "mp3", 16)
        self.assertIn("64k", cmd_low)
        cmd_high, _ = bridge.build_ffmpeg_command("spotfurry.monitor", "aac", 999)
        self.assertIn("320k", cmd_high)

    def test_bridge_config_from_env(self) -> None:
        env = {
            "BRIDGE_TOKEN": TEST_TOKEN,
            "STREAM_FORMAT": "aac",
            "STREAM_BITRATE_KBPS": "",
            "AUTO_PAUSE_DELAY_SEC": "",
            "BRIDGE_PORT": "",
        }
        with mock.patch.dict(os.environ, env, clear=True):
            cfg = bridge.BridgeConfig.from_env()
        self.assertEqual(cfg.stream_format, "aac")
        self.assertEqual(cfg.stream_bitrate_kbps, 192)
        self.assertEqual(cfg.auto_pause_delay_sec, 20.0)
        self.assertEqual(cfg.bridge_port, 8787)

        with mock.patch.dict(os.environ, {"BRIDGE_TOKEN": "too-short"}, clear=True):
            with self.assertRaises(ValueError):
                bridge.BridgeConfig.from_env()


class TestSoloistState(unittest.TestCase):
    def test_apply_events_and_interpolated_position(self) -> None:
        st = bridge.SoloistState()
        st.apply_event(
            {
                "type": "auth_state",
                "logged_in": True,
                "is_active": True,
                "device_name": "Spotfurry Cloud",
            }
        )
        self.assertTrue(st.logged_in)
        self.assertTrue(st.is_active)
        self.assertEqual(st.device_name, "Spotfurry Cloud")

        st.apply_event({"type": "error", "message": "temporary error"})
        self.assertEqual(st.last_error, "temporary error")

        st.apply_event(
            {
                "type": "playback_state",
                "status": "playing",
                "is_active": True,
                "volume": 85,
                "audio_quality": {"tier": "lossless", "source_bit_depth": 24},
                "item": {
                    "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
                    "entity_type": "track",
                    "decorations": {
                        "identity": {"name": "Song A"},
                        "playback": {"duration_ms": 60000},
                    },
                },
                "position": {"position_ms": 10000, "timestamp_ms": 1_000_000, "speed": 1.0},
            }
        )
        self.assertEqual(st.playback_status, "playing")
        self.assertEqual(st.volume, 85)
        self.assertEqual(st.audio_quality_tier, "lossless")
        self.assertEqual(st.audio_quality_bit_depth, 24)
        self.assertEqual(st.last_error, "")
        self.assertEqual(st.interpolated_position_ms(now_ms=1_005_000), 15000)
        # Clamped to duration_ms
        self.assertEqual(st.interpolated_position_ms(now_ms=1_200_000), 60000)

        # Position sync updates anchor and speed
        st.apply_event(
            {
                "type": "position_sync",
                "position": {"position_ms": 20000, "timestamp_ms": 2_000_000, "speed": 1.5},
            }
        )
        self.assertEqual(st.interpolated_position_ms(now_ms=2_002_000), 23000)

        # Pausing via playback_changed stops interpolation and zeroes speed
        st.apply_event({"type": "playback_changed", "status": "paused"})
        self.assertEqual(st.playback_status, "paused")
        self.assertEqual(st.speed, 0.0)
        frozen = st.position_ms
        self.assertEqual(st.interpolated_position_ms(now_ms=9_999_999), frozen)

        # Track change to a different URI resets position to 0
        st.apply_event(
            {
                "type": "track_changed",
                "item": {
                    "uri": "spotify:track:6rqhFgbbKwnb9MLmUQDhG6",
                    "entity_type": "track",
                    "decorations": {"identity": {"name": "Song B"}},
                },
            }
        )
        assert st.track is not None
        self.assertEqual(st.track["title"], "Song B")
        self.assertEqual(st.position_ms, 0)

        # Volume and device changes
        st.apply_event({"type": "volume_changed", "volume": 98})
        self.assertEqual(st.volume, 98)
        st.apply_event({"type": "device_changed", "is_active": False, "device_name": "Other"})
        self.assertFalse(st.is_active)
        self.assertEqual(st.device_name, "Other")

        # Logout clears playback state
        st.apply_event({"type": "auth_state", "logged_in": False, "is_active": False})
        self.assertFalse(st.logged_in)
        self.assertEqual(st.playback_status, "idle")
        self.assertIsNone(st.track)
        self.assertEqual(st.speed, 0.0)


class TestSoloistWsClientUnit(unittest.IsolatedAsyncioTestCase):
    def test_ws_url_discovery_and_normalization(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            cfg = bridge.BridgeConfig(bridge_token=TEST_TOKEN, soloist_data_dir=tmp)
            client = bridge.SoloistWsClient(cfg)
            self.assertEqual(client.ws_url(), "ws://127.0.0.1:9090")

            (Path(tmp) / "ws.addr").write_text("0.0.0.0\n", encoding="utf-8")
            (Path(tmp) / "ws.port").write_text("41234\n", encoding="utf-8")
            self.assertEqual(client.ws_url(), "ws://127.0.0.1:41234")

            (Path(tmp) / "ws.addr").write_text("::1\n", encoding="utf-8")
            self.assertEqual(client.ws_url(), "ws://[::1]:41234")

    async def test_handle_message_matches_pending_command_name(self) -> None:
        cfg = bridge.BridgeConfig(bridge_token=TEST_TOKEN)
        client = bridge.SoloistWsClient(cfg)
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[dict[str, Any]] = loop.create_future()
        client._pending_ack = fut
        client._pending_command = "play"

        # Unrelated command_result from an earlier fire-and-forget pause must not resolve play
        client._handle_message('{"type": "command_result", "command": "pause"}')
        self.assertFalse(fut.done())

        client._handle_message('{"type": "command_result", "command": "play"}')
        self.assertTrue(fut.done())
        self.assertEqual(fut.result()["command"], "play")


class TestStreamManager(unittest.IsolatedAsyncioTestCase):
    async def test_generation_bump_and_single_listener_cancellation(self) -> None:
        cfg = bridge.BridgeConfig(bridge_token=TEST_TOKEN, auto_pause_delay_sec=0.05)
        fake = FakeSoloistWsClient()
        mgr = bridge.StreamManager(cfg, fake)  # type: ignore[arg-type]

        self.assertEqual(mgr.stream_gen, 1)
        self.assertEqual(mgr.bump_generation(), 2)
        self.assertEqual(mgr.bump_generation(), 3)
        self.assertFalse(mgr.stream_active)

        sid1, ev1 = mgr.register_stream()
        self.assertTrue(mgr.stream_active)
        self.assertFalse(ev1.is_set())

        # Registering a second listener cancels the first immediately
        sid2, ev2 = mgr.register_stream()
        self.assertGreater(sid2, sid1)
        self.assertTrue(ev1.is_set())
        self.assertFalse(ev2.is_set())
        self.assertTrue(mgr.stream_active)

        # Stale finish of stream #1 must not deactivate stream #2 or trigger auto-pause
        mgr.on_stream_finished(sid1)
        self.assertTrue(mgr.stream_active)
        await asyncio.sleep(0.08)
        self.assertEqual(fake.commands, [])

        # Finishing stream #2 triggers auto-pause after delay
        mgr.on_stream_finished(sid2)
        self.assertFalse(mgr.stream_active)
        await asyncio.sleep(0.09)
        self.assertEqual(fake.commands, [("pause", None, False)])

    async def test_reconnect_cancels_auto_pause_and_stop_suppresses_auto_pause(self) -> None:
        cfg = bridge.BridgeConfig(bridge_token=TEST_TOKEN, auto_pause_delay_sec=0.06)
        fake = FakeSoloistWsClient()
        mgr = bridge.StreamManager(cfg, fake)  # type: ignore[arg-type]

        sid1, _ev1 = mgr.register_stream()
        mgr.on_stream_finished(sid1)
        await asyncio.sleep(0.02)
        sid2, ev2 = mgr.register_stream()
        await asyncio.sleep(0.08)
        self.assertEqual(fake.commands, [])
        self.assertFalse(ev2.is_set())

        # Explicit stop_active_stream cancels stream and suppresses delayed auto-pause
        mgr.stop_active_stream()
        self.assertTrue(ev2.is_set())
        self.assertFalse(mgr.stream_active)
        mgr.on_stream_finished(sid2)
        await asyncio.sleep(0.09)
        self.assertEqual(fake.commands, [])


class TestBridgeHttpEndpoints(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.expired_marker = Path(self.tmpdir.name) / "soloist-expired"
        self.config = bridge.BridgeConfig(
            bridge_token=TEST_TOKEN,
            soloist_bin="/nonexistent/soloist",
            auto_pause_delay_sec=0.05,
        )
        self.fake = FakeSoloistWsClient()
        self.bridge_app = bridge.SoloistBridgeApp(
            self.config,
            soloist=self.fake,  # type: ignore[arg-type]
            expired_marker_path=self.expired_marker,
            post_command_settle_sec=0.0,
        )
        self.server = TestServer(self.bridge_app.create_web_app())
        self.client = TestClient(self.server)
        await self.client.start_server()

    async def asyncTearDown(self) -> None:
        await self.client.close()
        self.tmpdir.cleanup()

    def _auth_headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {TEST_TOKEN}"}

    async def test_health_is_unauthenticated_and_minimal(self) -> None:
        resp = await self.client.get("/health")
        self.assertEqual(resp.status, 200)
        self.assertEqual(await resp.json(), {"ok": True})

    async def test_unauthorized_requests_return_401(self) -> None:
        for method, path in (
            ("GET", "/api/status"),
            ("POST", "/api/play"),
            ("POST", "/api/pause"),
            ("POST", "/api/stop"),
            ("GET", "/stream"),
        ):
            resp = await self.client.request(method, path)
            self.assertEqual(resp.status, 401)
            self.assertIn("WWW-Authenticate", resp.headers)
            data = await resp.json()
            self.assertFalse(data["ok"])

        resp_wrong = await self.client.get("/api/status", headers={"Authorization": "Bearer wrong"})
        self.assertEqual(resp_wrong.status, 401)

    async def test_status_returns_full_snapshot_and_supports_query_token(self) -> None:
        resp = await self.client.get(f"/api/status?token={TEST_TOKEN}")
        self.assertEqual(resp.status, 200)
        data = await resp.json()
        self.assertTrue(data["ok"])
        self.assertTrue(data["soloist_connected"])
        self.assertFalse(data["soloist_expired"])
        self.assertTrue(data["logged_in"])
        self.assertEqual(data["device_name"], "Spotfurry Cloud")
        self.assertEqual(data["audio_quality"], {"tier": "lossless", "source_bit_depth": 24})
        self.assertEqual(data["track"]["title"], "Test Track")
        self.assertEqual(data["stream_gen"], 1)
        self.assertEqual(data["stream_format"], "mp3")
        self.assertEqual(data["bitrate_kbps"], 192)
        self.assertEqual(self.fake.commands[-1], ("get_state", None, False))

    async def test_service_unavailable_states(self) -> None:
        # Expired marker
        self.expired_marker.write_text("expired\n", encoding="utf-8")
        resp = await self.client.post("/api/pause", headers=self._auth_headers())
        self.assertEqual(resp.status, 503)
        self.assertIn("90", (await resp.json())["error"])
        status_resp = await self.client.get("/api/status", headers=self._auth_headers())
        self.assertTrue((await status_resp.json())["soloist_expired"])
        self.expired_marker.unlink()

        # Disconnected
        self.fake.state.connected = False
        resp = await self.client.post("/api/pause", headers=self._auth_headers())
        self.assertEqual(resp.status, 503)

        # Connected but unpaired
        self.fake.state.connected = True
        self.fake.state.logged_in = False
        resp = await self.client.post("/api/pause", headers=self._auth_headers())
        self.assertEqual(resp.status, 503)

    async def test_play_validation_queue_and_stream_gen_bump(self) -> None:
        # Malformed JSON
        resp = await self.client.post("/api/play", data="{bad", headers=self._auth_headers())
        self.assertEqual(resp.status, 400)

        # Non-object JSON
        resp = await self.client.post("/api/play", data="[1, 2]", headers=self._auth_headers())
        self.assertEqual(resp.status, 400)

        # Invalid Spotify URI
        resp = await self.client.post(
            "/api/play",
            json={"uri": "https://open.spotify.com/track/123"},
            headers=self._auth_headers(),
        )
        self.assertEqual(resp.status, 400)

        # Valid play with inactive device, low volume, and mixed queue URIs
        self.fake.state.is_active = False
        self.fake.state.volume = 40
        queue_uris = [f"spotify:track:{'A' * 20}{i:02d}" for i in range(20)] + [
            "spotify:album:4aawyAB9vmqN3uQ7FjRGTy",  # filtered out (not track)
            "invalid",
        ]
        resp = await self.client.post(
            "/api/play",
            json={
                "uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo",
                "queue_uris": queue_uris,
            },
            headers=self._auth_headers(),
        )
        self.assertEqual(resp.status, 200)
        data = await resp.json()
        self.assertEqual(data["stream_gen"], 2)

        cmd_names = [c[0] for c in self.fake.commands]
        self.assertEqual(cmd_names[0], "activate")
        self.assertEqual(cmd_names[1], "set_volume")
        self.assertEqual(cmd_names[2], "play")
        self.assertEqual(self.fake.commands[2][1], {"uri": "spotify:track:2JRo0gjbX4GrCqBYdRohoo"})
        queued = [c for c in self.fake.commands if c[0] == "add_to_queue"]
        self.assertEqual(len(queued), bridge.MAX_QUEUE_URIS)
        self.assertEqual(self.fake.commands[-1][0], "get_state")

        # Empty body resumes without bumping stream_gen
        self.fake.commands.clear()
        resp = await self.client.post("/api/play", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        self.assertEqual((await resp.json())["stream_gen"], 2)
        self.assertEqual(self.fake.commands[0], ("play", None, True))

    async def test_pause_resume_next_prev_activate(self) -> None:
        resp = await self.client.post("/api/pause", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        self.assertEqual((await resp.json())["playback_status"], "paused")

        self.fake.state.is_active = False
        resp = await self.client.post("/api/resume", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        self.assertEqual([c[0] for c in self.fake.commands[-2:]], ["activate", "play"])

        resp = await self.client.post("/api/next", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        self.assertEqual((await resp.json())["stream_gen"], 2)
        self.assertEqual(self.fake.commands[-1][0], "skip_next")

        resp = await self.client.post("/api/prev", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        self.assertEqual((await resp.json())["stream_gen"], 3)
        self.assertEqual(self.fake.commands[-1][0], "skip_prev")

        resp = await self.client.post("/api/activate", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        self.assertEqual(self.fake.commands[-1][0], "activate")

        # Upstream command failure maps to 502
        self.fake.fail_commands["pause"] = RuntimeError("Soloist rejected pause")
        resp = await self.client.post("/api/pause", headers=self._auth_headers())
        self.assertEqual(resp.status, 502)
        self.assertIn("Soloist rejected pause", (await resp.json())["error"])

    async def test_seek_validation_and_success(self) -> None:
        for bad_payload in ({"position_ms": -5}, {"position_ms": True}, {}, "not-json"):
            if isinstance(bad_payload, str):
                resp = await self.client.post("/api/seek", data=bad_payload, headers=self._auth_headers())
            else:
                resp = await self.client.post("/api/seek", json=bad_payload, headers=self._auth_headers())
            self.assertEqual(resp.status, 400)

        resp = await self.client.post(
            "/api/seek", json={"position_ms": 42000}, headers=self._auth_headers()
        )
        self.assertEqual(resp.status, 200)
        data = await resp.json()
        self.assertEqual(data["position_ms"], 42000)
        self.assertEqual(data["stream_gen"], 2)
        self.assertEqual(self.fake.commands[-1], ("seek", {"position_ms": 42000}, True))

    async def test_stop_cancels_active_stream_and_pauses(self) -> None:
        sid, cancel_ev = self.bridge_app.streams.register_stream()
        self.assertTrue(self.bridge_app.streams.stream_active)

        resp = await self.client.post("/api/stop", headers=self._auth_headers())
        self.assertEqual(resp.status, 200)
        data = await resp.json()
        self.assertFalse(data["stream_active"])
        self.assertTrue(cancel_ev.is_set())
        self.assertEqual(self.fake.commands[-1][0], "pause")

        # Finishing the explicitly stopped stream must not schedule another pause
        self.fake.commands.clear()
        self.bridge_app.streams.on_stream_finished(sid)
        await asyncio.sleep(0.08)
        self.assertEqual(self.fake.commands, [])

    async def test_stream_endpoint_chunks_headers_and_spawn_failure(self) -> None:
        class FakeProcess:
            def __init__(self) -> None:
                self.returncode: Optional[int] = None
                self.stdout = asyncio.StreamReader()
                self.stderr = asyncio.StreamReader()
                self.stdout.feed_data(b"ID3-fake-mp3-frame-1")
                self.stdout.feed_data(b"ID3-fake-mp3-frame-2")
                self.stdout.feed_eof()
                self.stderr.feed_data(b"ffmpeg warning line\n")
                self.stderr.feed_eof()
                self.terminated = False

            def terminate(self) -> None:
                self.terminated = True
                self.returncode = 0

            def kill(self) -> None:
                self.returncode = -9

            async def wait(self) -> int:
                self.returncode = 0 if self.returncode is None else self.returncode
                return self.returncode

        with mock.patch("bridge.asyncio.create_subprocess_exec", return_value=FakeProcess()):
            resp = await self.client.get("/stream?gen=1", headers=self._auth_headers())
            self.assertEqual(resp.status, 200)
            self.assertEqual(resp.headers["Content-Type"], "audio/mpeg")
            self.assertEqual(resp.headers["Accept-Ranges"], "none")
            self.assertEqual(resp.headers["X-Accel-Buffering"], "no")
            self.assertEqual(resp.headers["X-Stream-Generation"], "1")
            body = await resp.read()
            self.assertEqual(body, b"ID3-fake-mp3-frame-1ID3-fake-mp3-frame-2")

        # Failure to spawn ffmpeg must return 503 JSON instead of empty 200
        with mock.patch("bridge.asyncio.create_subprocess_exec", side_effect=FileNotFoundError("no ffmpeg")):
            resp_err = await self.client.get("/stream?format=aac", headers=self._auth_headers())
            self.assertEqual(resp_err.status, 503)
            err_data = await resp_err.json()
            self.assertFalse(err_data["ok"])


class TestPrintWatchConfigScript(unittest.TestCase):
    def test_prints_valid_pairing_snippet(self) -> None:
        script = BRIDGE_DIR / "scripts" / "print-watch-config.sh"
        with tempfile.NamedTemporaryFile("w", suffix=".env", delete=False, encoding="utf-8") as tmp:
            tmp.write(
                "# Comment\n"
                "BRIDGE_DOMAIN=music.racknerd.example\n"
                f"BRIDGE_TOKEN=\"{TEST_TOKEN}\"\n"
            )
            env_path = Path(tmp.name)
        try:
            proc = subprocess.run(
                [str(script), str(env_path)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertIn("https://music.racknerd.example", proc.stdout)
            self.assertIn(TEST_TOKEN, proc.stdout)
            pair_lines = [
                line.strip()
                for line in proc.stdout.splitlines()
                if line.strip().startswith("spotfurry-soloist://pair?")
            ]
            self.assertEqual(len(pair_lines), 1)
            parsed = urlparse(pair_lines[0])
            qs = parse_qs(parsed.query)
            self.assertEqual(qs.get("url"), ["https://music.racknerd.example"])
            self.assertEqual(qs.get("token"), [TEST_TOKEN])
        finally:
            env_path.unlink(missing_ok=True)

    def test_rejects_placeholder_env(self) -> None:
        script = BRIDGE_DIR / "scripts" / "print-watch-config.sh"
        proc = subprocess.run(
            [str(script), str(BRIDGE_DIR / ".env.example")],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(proc.returncode, 0)


if __name__ == "__main__":
    unittest.main()
