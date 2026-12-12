#!/usr/bin/env python3
"""Unit tests for GoldLeaf/scripts/goldleaf-wake.py (two-tier zero-idle Wake-on-Join & Hibernation)."""
from __future__ import annotations

import importlib.util
import json
import pathlib
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
from typing import Any

SCRIPTS_DIR = pathlib.Path(__file__).resolve().parent
MODULE_PATH = SCRIPTS_DIR / "goldleaf-wake.py"
SPEC = importlib.util.spec_from_file_location("goldleaf_wake", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
wake = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = wake
SPEC.loader.exec_module(wake)


def _make_mock_login_backend(
    response_text: str = "Mock Login Welcome",
    *,
    received_capture: list[bytes] | None = None,
) -> tuple[socket.socket, int, threading.Thread]:
    """Mock Minecraft backend that accepts Handshake+LoginStart and replies with Login Disconnect JSON."""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)
    port = srv.getsockname()[1]

    def _serve() -> None:
        srv.settimeout(5.0)
        try:
            while True:
                try:
                    conn, _ = srv.accept()
                except socket.timeout:
                    break
                except OSError:
                    break
                with conn:
                    conn.settimeout(2.0)
                    data = conn.recv(4096)
                    if received_capture is not None:
                        received_capture.append(data)
                    conn.sendall(wake.build_login_disconnect_packet(response_text))
        finally:
            try:
                srv.close()
            except OSError:
                pass

    th = threading.Thread(target=_serve, daemon=True)
    th.start()
    return srv, port, th


def _read_login_disconnect_json(sock: socket.socket) -> dict[str, Any]:
    pkt_len = wake.read_varint(sock)
    body = wake.read_exact(sock, pkt_len)
    pid_res = wake.decode_varint_from_buffer(body, 0)
    assert pid_res is not None
    pkt_id, pos = pid_res
    assert pkt_id == 0x00, f"Expected Disconnect packet 0x00, got 0x{pkt_id:02x}"
    str_len_res = wake.decode_varint_from_buffer(body, pos)
    assert str_len_res is not None
    str_len, pos = str_len_res
    return json.loads(body[pos : pos + str_len].decode("utf-8"))


class GoldLeafWakeTests(unittest.TestCase):
    def test_parse_handshake_status_login_transfer_and_legacy(self) -> None:
        slp = wake.build_slp_request_bytes("play.example.com", 25565, protocol_version=777)
        hs = wake.parse_minecraft_handshake(slp)
        self.assertIsNotNone(hs)
        assert hs is not None
        self.assertEqual(hs.kind, "status")
        self.assertEqual(hs.protocol_version, 777)
        self.assertEqual(hs.server_address, "play.example.com")
        self.assertEqual(hs.server_port, 25565)
        self.assertEqual(hs.next_state, 1)

        login = wake.build_login_start_request_bytes("192.168.2.2", 25565, "LeafTester", protocol_version=777)
        hs_login = wake.parse_minecraft_handshake(login)
        self.assertIsNotNone(hs_login)
        assert hs_login is not None
        self.assertEqual(hs_login.kind, "login")
        self.assertEqual(hs_login.next_state, 2)
        self.assertLess(hs_login.consumed_bytes, len(login))

        # Transfer intent (next_state = 3, MC 1.20.5+)
        host_b = b"mc.local"
        tx_body = (
            wake.encode_varint(0x00)
            + wake.encode_varint(777)
            + wake.encode_varint(len(host_b))
            + host_b
            + struct.pack(">H", 25565)
            + wake.encode_varint(3)
        )
        tx_hs = wake.parse_minecraft_handshake(wake.encode_varint(len(tx_body)) + tx_body)
        self.assertIsNotNone(tx_hs)
        assert tx_hs is not None
        self.assertEqual(tx_hs.kind, "transfer")

        # Legacy 0xFE ping
        legacy = wake.parse_minecraft_handshake(b"\xfe\x01")
        self.assertIsNotNone(legacy)
        assert legacy is not None
        self.assertEqual(legacy.kind, "legacy_slp")

    def test_parse_handshake_rejects_scanners_and_malformed_frames(self) -> None:
        for probe in (
            b"GET / HTTP/1.1\r\nHost: x\r\n\r\n",
            b"POST /api HTTP/1.1\r\n\r\n",
            b"SSH-2.0-OpenSSH_9.6\r\n",
            b"\x16\x03\x01\x00\x20",  # TLS ClientHello
            wake.encode_varint(5000) + b"\x00" * 10,  # Oversized packet
            wake.encode_varint(3) + b"\x05\x00\x00",  # Wrong packet id
        ):
            with self.assertRaises(wake.ProtocolRejectionError, msg=f"Should reject {probe!r}"):
                wake.parse_minecraft_handshake(probe)

    def test_normalize_cached_slp_forces_zero_online_and_preserves_favicon(self) -> None:
        raw = {
            "version": {"name": "GoldLeaf 26.3", "protocol": 777},
            "players": {"max": 40, "online": 7, "sample": [{"name": "Alice", "id": "0000"}]},
            "description": {"text": "Survival SMP"},
            "favicon": "data:image/png;base64,AAAA",
        }
        norm = wake.normalize_cached_slp(raw, sleep_motd_suffix=" [Sleeping]")
        self.assertEqual(norm["players"]["online"], 0)
        self.assertNotIn("sample", norm["players"])
        self.assertEqual(norm["players"]["max"], 40)
        self.assertEqual(norm["favicon"], "data:image/png;base64,AAAA")
        self.assertEqual(norm["description"]["text"], "Survival SMP [Sleeping]")
        # Original input was not mutated
        self.assertEqual(raw["players"]["online"], 7)

    def test_proxy_answers_slp_and_rejects_scanners_with_zero_wakes(self) -> None:
        wake_calls: list[int] = []
        cached_slp = {
            "version": {"name": "GoldLeaf 26.3", "protocol": 777},
            "players": {"max": 25, "online": 3},
            "description": {"text": "Cached Zero-Idle SMP"},
            "favicon": "data:image/png;base64,TESTICON",
        }

        probe_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        probe_sock.bind(("127.0.0.1", 0))
        proxy_port = probe_sock.getsockname()[1]
        probe_sock.close()

        proxy = wake.ProtocolAwareWakeProxy(
            "127.0.0.1",
            proxy_port,
            "127.0.0.1",
            9,  # Unused while sleeping
            is_awake_fn=lambda: False,
            wake_fn=lambda: (wake_calls.append(1) or {"already_awake": False}),
            get_cached_slp_fn=lambda: cached_slp,
            probe_timeout_s=1.0,
            sleep_motd_suffix=" (Sleeping)",
        )
        proxy.start()
        try:
            # 1. Burst of 5 modern SLP + Ping/Pong requests while sleeping -> 0 wakes!
            for i in range(5):
                with socket.create_connection(("127.0.0.1", proxy_port), timeout=2.0) as s:
                    s.settimeout(2.0)
                    s.sendall(wake.build_slp_request_bytes("127.0.0.1", proxy_port, protocol_version=777))
                    pkt_len = wake.read_varint(s)
                    body = wake.read_exact(s, pkt_len)
                    pid, pos = wake.decode_varint_from_buffer(body, 0)  # type: ignore[misc]
                    self.assertEqual(pid, 0x00)
                    slen, pos = wake.decode_varint_from_buffer(body, pos)  # type: ignore[misc]
                    data = json.loads(body[pos : pos + slen].decode("utf-8"))
                    self.assertEqual(data["players"]["online"], 0)
                    self.assertEqual(data["players"]["max"], 25)
                    self.assertEqual(data["favicon"], "data:image/png;base64,TESTICON")
                    self.assertEqual(data["description"]["text"], "Cached Zero-Idle SMP (Sleeping)")

                    # Send Ping (0x01) + 8-byte token and verify exact Pong echo
                    token = struct.pack(">Q", 123456789 + i)
                    s.sendall(wake.frame_mc_packet(0x01, token))
                    pong_len = wake.read_varint(s)
                    pong_body = wake.read_exact(s, pong_len)
                    self.assertEqual(pong_body, b"\x01" + token)

            # 2. Legacy 0xFE ping -> answered without waking
            with socket.create_connection(("127.0.0.1", proxy_port), timeout=2.0) as s:
                s.settimeout(2.0)
                s.sendall(b"\xfe\x01")
                reply = s.recv(512)
                self.assertTrue(reply.startswith(b"\xff"))

            # 3. HTTP / SSH / garbage scanners -> dropped without waking
            for junk in (b"GET / HTTP/1.1\r\n\r\n", b"SSH-2.0-Scanner\r\n", b"\x16\x03\x01\x00\x05hello"):
                with socket.create_connection(("127.0.0.1", proxy_port), timeout=2.0) as s:
                    s.settimeout(1.0)
                    s.sendall(junk)
                    try:
                        self.assertEqual(s.recv(64), b"")
                    except OSError:
                        pass

            time.sleep(0.1)
            self.assertEqual(len(wake_calls), 0, "SLP pings and scanners must NEVER wake the JVM")
            self.assertEqual(proxy.stats.slp_cache_hits, 6)
            self.assertGreaterEqual(proxy.stats.rejected_probes, 3)
        finally:
            proxy.stop()

    def test_proxy_wakes_once_on_concurrent_login_and_replays_buffered_bytes(self) -> None:
        captured: list[bytes] = []
        backend_srv, backend_port, _th = _make_mock_login_backend("Woke Successfully", received_capture=captured)
        awake = {"flag": False}
        wake_calls = {"count": 0}
        wake_lock = threading.Lock()

        def _wake() -> dict[str, Any]:
            with wake_lock:
                if awake["flag"]:
                    return {"already_awake": True}
                time.sleep(0.15)
                wake_calls["count"] += 1
                awake["flag"] = True
                return {"already_awake": False, "backend": "mock"}

        probe_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        probe_sock.bind(("127.0.0.1", 0))
        proxy_port = probe_sock.getsockname()[1]
        probe_sock.close()

        proxy = wake.ProtocolAwareWakeProxy(
            "127.0.0.1",
            proxy_port,
            "127.0.0.1",
            backend_port,
            is_awake_fn=lambda: awake["flag"],
            wake_fn=_wake,
            get_cached_slp_fn=wake.default_fallback_slp,
            probe_timeout_s=2.0,
            connect_timeout_s=3.0,
        )
        proxy.start()
        try:
            results: list[dict[str, Any]] = []
            errors: list[Exception] = []

            def _login_client(name: str) -> None:
                try:
                    with socket.create_connection(("127.0.0.1", proxy_port), timeout=5.0) as s:
                        s.settimeout(5.0)
                        s.sendall(wake.build_login_start_request_bytes("127.0.0.1", proxy_port, name))
                        results.append(_read_login_disconnect_json(s))
                except Exception as exc:
                    errors.append(exc)

            threads = [threading.Thread(target=_login_client, args=(f"Player{i}",)) for i in range(3)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=8.0)

            self.assertEqual(errors, [])
            self.assertEqual(len(results), 3)
            for res in results:
                self.assertEqual(res.get("text"), "Woke Successfully")
            self.assertEqual(wake_calls["count"], 1, "Concurrent logins must coalesce to a single wake")
            self.assertEqual(len(captured), 3)
            self.assertTrue(any(b"Player0" in payload for payload in captured))
        finally:
            proxy.stop()
            backend_srv.close()

    def test_proxy_sends_login_disconnect_fail_closed_when_wake_fails(self) -> None:
        probe_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        probe_sock.bind(("127.0.0.1", 0))
        proxy_port = probe_sock.getsockname()[1]
        probe_sock.close()

        def _failing_wake() -> dict[str, Any]:
            raise RuntimeError("simulated checkpoint corruption")

        proxy = wake.ProtocolAwareWakeProxy(
            "127.0.0.1",
            proxy_port,
            "127.0.0.1",
            9,
            is_awake_fn=lambda: False,
            wake_fn=_failing_wake,
            get_cached_slp_fn=wake.default_fallback_slp,
            probe_timeout_s=2.0,
            connect_timeout_s=1.0,
        )
        proxy.start()
        try:
            with socket.create_connection(("127.0.0.1", proxy_port), timeout=3.0) as s:
                s.settimeout(3.0)
                s.sendall(wake.build_login_start_request_bytes("127.0.0.1", proxy_port, "FailClosedTester"))
                disc = _read_login_disconnect_json(s)
                self.assertIn("simulated checkpoint corruption", disc.get("text", ""))
            self.assertEqual(proxy.stats.wake_failures, 1)
        finally:
            proxy.stop()

    def test_resolve_backend_auto_degrades_to_aot_and_fails_closed_when_criu_forced(self) -> None:
        linux_criu = wake.HostCapabilities("linux", True, True, True, True, True, "unprivileged CRIU ready")
        linux_restricted = wake.HostCapabilities("linux", True, True, True, True, False, "seccomp blocked userns")
        windows_host = wake.HostCapabilities("win32", False, False, False, False, False, "non-Linux host (win32)")

        self.assertEqual(wake.resolve_backend("auto", linux_criu)[0], "criu")
        self.assertEqual(wake.resolve_backend("auto", linux_restricted)[0], "aot")
        self.assertEqual(wake.resolve_backend("auto", windows_host)[0], "aot")
        self.assertEqual(wake.resolve_backend("aot", linux_criu)[0], "aot")
        with self.assertRaises(RuntimeError):
            wake.resolve_backend("criu", linux_restricted)
        with self.assertRaises(RuntimeError):
            wake.resolve_backend("criu", windows_host)

    def test_pasta_cmd_includes_repeatable_udp_ports_and_validates_ranges(self) -> None:
        self.assertEqual(wake.parse_udp_port_arg("24454"), (24454, 24454))
        self.assertEqual(wake.parse_udp_port_arg("19132:19133"), (19132, 19133))
        with self.assertRaises(ValueError):
            wake.parse_udp_port_arg("70000")

        cmd_no_udp = wake.build_pasta_namespace_cmd(
            tcp_port_spec="25565:25584",
            udp_port_specs=[],
            inner_cmd=["python3", "goldleaf-wake.py"],
        )
        self.assertIn("-u", cmd_no_udp)
        self.assertEqual(cmd_no_udp[cmd_no_udp.index("-u") + 1], "none")

        cmd_udp = wake.build_pasta_namespace_cmd(
            tcp_port_spec="25565:25584",
            udp_port_specs=["24454", "19132"],
            inner_cmd=["python3", "goldleaf-wake.py"],
        )
        udp_flags = [cmd_udp[i + 1] for i, tok in enumerate(cmd_udp) if tok == "-u"]
        self.assertEqual(udp_flags, ["24454", "19132"])

    def test_ensure_server_properties_respects_existing_keys_and_criu_flag(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp)
            (wd / "server.properties").write_text("level-seed=42\nmax-players=50\nuse-native-transport=true\n", encoding="utf-8")
            wake.ensure_server_properties(
                wd,
                port=25585,
                rcon_port=25586,
                rcon_password="secret",
                criu_safe_transport=True,
                online_mode=False,
                whitelist=False,
            )
            txt = (wd / "server.properties").read_text(encoding="utf-8")
            self.assertIn("level-seed=42", txt)
            self.assertIn("max-players=50", txt)
            self.assertIn("use-native-transport=false", txt)
            self.assertIn("online-mode=false", txt)
            self.assertIn("white-list=false", txt)
            self.assertIn("server-ip=127.0.0.1", txt)

    def test_is_rfc1918_ipv4_matches_exact_private_ranges(self) -> None:
        for ip_ok in ("10.0.0.1", "10.255.255.254", "172.16.0.1", "172.31.255.254", "192.168.0.1", "192.168.255.254"):
            self.assertTrue(wake._is_rfc1918_ipv4(ip_ok), f"Expected RFC1918 true for {ip_ok}")
        for ip_no in ("172.15.255.255", "172.32.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1", "8.8.8.8", "::1", "not-an-ip"):
            self.assertFalse(wake._is_rfc1918_ipv4(ip_no), f"Expected RFC1918 false for {ip_no}")


if __name__ == "__main__":
    unittest.main()
