#!/usr/bin/env python3
"""Unit tests for GoldLeaf/scripts/goldleaf-wake.py (two-tier zero-idle Wake-on-Join & Hibernation)."""
from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import pathlib
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
import uuid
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

    def _start_mock_storage_daemon_ipc(
        self,
        sock_path: pathlib.Path,
        *,
        daemon_node_id: str = "shard-bamboo",
        secret: str = "cluster-secret-42",
        state_box: dict[str, Any] | None = None,
    ) -> tuple[socket.socket, threading.Thread, threading.Event]:
        state = state_box if state_box is not None else {
            "storage_state": wake.STORAGE_STATE_ONLINE,
            "wal_disk_bytes": 2_097_152,
            "warm_region_count": 14,
            "ec_fragment_count": 6,
            "storage_port": 25586,
            "status_code": wake.HISTORY_STATUS_OK,
            "resp_secret": secret,
        }
        stop_ev = threading.Event()
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(str(sock_path))
        srv.listen(8)
        srv.settimeout(0.2)
        seq_counter = {"v": 100}

        def _serve() -> None:
            try:
                while not stop_ev.is_set():
                    try:
                        conn, _ = srv.accept()
                    except socket.timeout:
                        continue
                    except OSError:
                        break
                    with conn:
                        conn.settimeout(2.0)
                        try:
                            req_len = struct.unpack(">I", wake.read_exact(conn, 4))[0]
                            req_frame = wake.read_exact(conn, req_len)
                            body = wake.unwrap_lshd_authenticated_envelope(
                                req_frame, wake.FRAME_HISTORY_QUERY_RPC, secret
                            )
                            wire_ver, op = struct.unpack_from(">BB", body, 0)
                            req_id = uuid.UUID(bytes=body[2:18])
                            off = 18
                            origin_id, off = wake._decode_java_utf(body, off)
                            target_id, off = wake._decode_java_utf(body, off)
                            if wire_ver != 1 or op != wake.HQ_OP_HEALTH or target_id != daemon_node_id:
                                continue
                            payload = (
                                wake._encode_java_utf(daemon_node_id)
                                + struct.pack(
                                    ">Bqiii",
                                    int(state["storage_state"]),
                                    int(state["wal_disk_bytes"]),
                                    int(state["warm_region_count"]),
                                    int(state["ec_fragment_count"]),
                                    int(state["storage_port"]),
                                )
                            )
                            seq_counter["v"] += 1
                            resp_body = b"".join(
                                (
                                    struct.pack(">BB", wake.HISTORY_RPC_WIRE_VERSION, wake.HQ_OP_HEALTH_RESP),
                                    req_id.bytes,
                                    wake._encode_java_utf(daemon_node_id),
                                    wake._encode_java_utf(origin_id),
                                    struct.pack(
                                        ">qqHHBII",
                                        seq_counter["v"],
                                        int(time.time() * 1000),
                                        0,
                                        1,
                                        int(state["status_code"]),
                                        wake.crc32c(payload),
                                        len(payload),
                                    ),
                                    payload,
                                )
                            )
                            resp_frame = wake.wrap_lshd_authenticated_envelope(
                                wake.FRAME_HISTORY_QUERY_RPC, resp_body, str(state["resp_secret"])
                            )
                            conn.sendall(struct.pack(">I", len(resp_frame)) + resp_frame)
                        except Exception:
                            pass
            finally:
                try:
                    srv.close()
                except OSError:
                    pass

        th = threading.Thread(target=_serve, daemon=True)
        th.start()
        return srv, th, stop_ev

    def test_crc32c_and_lshd_a11_envelope_roundtrip_and_fail_closed(self) -> None:
        self.assertEqual(wake.crc32c(b""), 0)
        self.assertEqual(wake.crc32c(b"123456789"), 0xE3069283)

        frame = wake.wrap_lshd_authenticated_envelope(wake.FRAME_HISTORY_QUERY_RPC, b"hello-lshd", "secret-1")
        self.assertEqual(
            wake.unwrap_lshd_authenticated_envelope(frame, wake.FRAME_HISTORY_QUERY_RPC, "secret-1"),
            b"hello-lshd",
        )
        with self.assertRaises(ValueError):
            wake.unwrap_lshd_authenticated_envelope(frame, wake.FRAME_HISTORY_QUERY_RPC, "wrong-secret")
        with self.assertRaises(ValueError):
            wake.unwrap_lshd_authenticated_envelope(frame, wake.FRAME_SHARD_HEARTBEAT_LOAD, "secret-1")
        tampered = bytearray(frame)
        tampered[-1] ^= 0x01
        with self.assertRaises(ValueError):
            wake.unwrap_lshd_authenticated_envelope(bytes(tampered), wake.FRAME_HISTORY_QUERY_RPC, "secret-1")
        with self.assertRaises(ValueError):
            wake.unwrap_lshd_authenticated_envelope(frame[:20], wake.FRAME_HISTORY_QUERY_RPC, "secret-1")

    def test_storage_daemon_loopback_probe_online_degraded_offline_and_fail_closed(self) -> None:
        if not hasattr(socket, "AF_UNIX"):
            self.skipTest("AF_UNIX not supported on this platform")
        with tempfile.TemporaryDirectory() as tmp:
            sock_path = pathlib.Path(tmp) / ".goldleaf-storage.sock"
            with self.assertRaises(ValueError):
                wake.StorageDaemonLoopbackProber(
                    socket_path=sock_path, target_node_id="shard-bamboo", cluster_secret=""
                )

            # Missing socket -> fail-closed STORAGE_OFFLINE
            prober = wake.StorageDaemonLoopbackProber(
                socket_path=sock_path,
                target_node_id="shard-bamboo",
                cluster_secret="cluster-secret-42",
                timeout_s=1.0,
            )
            missing = prober.probe()
            self.assertFalse(missing.reachable)
            self.assertFalse(missing.is_online)
            self.assertEqual(missing.storage_state, wake.STORAGE_STATE_OFFLINE)
            self.assertIsNotNone(missing.error)
            self.assertEqual(
                wake.compute_standby_node_flags(storage_daemon_state=missing.storage_state)
                & wake.NODE_FLAG_STORAGE_DAEMON_ONLINE,
                0,
            )

            state_box: dict[str, Any] = {
                "storage_state": wake.STORAGE_STATE_ONLINE,
                "wal_disk_bytes": 4_194_304,
                "warm_region_count": 22,
                "ec_fragment_count": 9,
                "storage_port": 25586,
                "status_code": wake.HISTORY_STATUS_OK,
                "resp_secret": "cluster-secret-42",
            }
            srv, th, stop_ev = self._start_mock_storage_daemon_ipc(
                sock_path, daemon_node_id="shard-bamboo", secret="cluster-secret-42", state_box=state_box
            )
            try:
                online = prober.probe_strict()
                self.assertTrue(online.reachable)
                self.assertTrue(online.is_online)
                self.assertEqual(online.node_id, "shard-bamboo")
                self.assertEqual(online.storage_state, wake.STORAGE_STATE_ONLINE)
                self.assertEqual(online.wal_disk_bytes, 4_194_304)
                self.assertEqual(online.warm_region_count, 22)
                self.assertEqual(online.ec_fragment_count, 9)
                self.assertEqual(online.storage_port, 25586)
                flags_online = wake.compute_standby_node_flags(
                    storage_daemon_state=online.storage_state, peer_only_storage=True
                )
                self.assertEqual(
                    flags_online,
                    wake.NODE_FLAG_HIBERNATED
                    | wake.NODE_FLAG_PEER_ONLY_STORAGE
                    | wake.NODE_FLAG_STORAGE_DAEMON_ONLINE,
                )

                # Degraded daemon must NOT advertise NODE_FLAG_STORAGE_DAEMON_ONLINE
                state_box["storage_state"] = wake.STORAGE_STATE_DEGRADED
                degraded = prober.probe()
                self.assertTrue(degraded.reachable)
                self.assertFalse(degraded.is_online)
                self.assertEqual(degraded.storage_state, wake.STORAGE_STATE_DEGRADED)
                flags_deg = wake.compute_standby_node_flags(storage_daemon_state=degraded.storage_state)
                self.assertEqual(flags_deg, wake.NODE_FLAG_HIBERNATED)

                # Bad response HMAC fails closed to STORAGE_OFFLINE
                state_box["storage_state"] = wake.STORAGE_STATE_ONLINE
                state_box["resp_secret"] = "tampered-secret"
                with self.assertRaises(ValueError):
                    prober.probe_strict()
                tampered_snap = prober.probe()
                self.assertFalse(tampered_snap.reachable)
                self.assertEqual(tampered_snap.storage_state, wake.STORAGE_STATE_OFFLINE)
            finally:
                stop_ev.set()
                srv.close()
                th.join(timeout=2.0)

    def test_standby_beacon_0x1d_tlv_and_legacy_roundtrip_and_fail_closed(self) -> None:
        flags = wake.compute_standby_node_flags(
            storage_daemon_state=wake.STORAGE_STATE_ONLINE, peer_only_storage=True
        )
        frame_tlv = wake.encode_shard_heartbeat_load(
            node_id="shard-bamboo",
            locale_group="US-East",
            mc_host="192.168.4.2",
            mc_port=25565,
            lshd_host="192.168.4.2",
            lshd_port=25585,
            membership_epoch=3,
            frame_seq=99,
            node_flags=flags,
            timestamp_ms=1_750_000_000_000,
            cluster_secret="s3cr3t",
            nvme_free_mb=120_000,
            server_group="default",
            include_telemetry_tlv=True,
            storage_daemon_state=wake.STORAGE_STATE_ONLINE,
        )
        dec_tlv = wake.decode_shard_heartbeat_load(frame_tlv, "s3cr3t")
        self.assertEqual(dec_tlv["node_id"], "shard-bamboo")
        self.assertEqual(dec_tlv["locale_group"], "us-east")
        self.assertEqual(dec_tlv["server_group"], "default")
        self.assertEqual(dec_tlv["node_flags"], flags)
        self.assertTrue(dec_tlv["has_tlv"])
        self.assertEqual(dec_tlv["storage_daemon_state"], wake.STORAGE_STATE_ONLINE)

        frame_legacy = wake.encode_shard_heartbeat_load(
            node_id="shard-bamboo",
            locale_group="us-east",
            mc_host="192.168.4.2",
            mc_port=25565,
            lshd_host="192.168.4.2",
            lshd_port=25585,
            membership_epoch=3,
            frame_seq=100,
            node_flags=flags,
            timestamp_ms=1_750_000_000_000,
            cluster_secret="s3cr3t",
            nvme_free_mb=120_000,
            server_group="default",
            include_telemetry_tlv=False,
        )
        dec_legacy = wake.decode_shard_heartbeat_load(frame_legacy, "s3cr3t")
        self.assertFalse(dec_legacy["has_tlv"])
        self.assertEqual(dec_legacy["storage_daemon_state"], wake.STORAGE_STATE_NONE)
        self.assertEqual(dec_legacy["node_flags"], flags)

        # Forward v2 TLV with 4 extra trailing bytes inside extLen must decode cleanly
        body_v1 = wake.unwrap_lshd_authenticated_envelope(frame_tlv, wake.FRAME_SHARD_HEARTBEAT_LOAD, "s3cr3t")
        tlv_pos = len(body_v1) - (4 + wake.HEARTBEAT_TLV_V1_PAYLOAD_LEN)
        v2_body = (
            body_v1[:tlv_pos]
            + struct.pack(">BBH", wake.HEARTBEAT_TLV_MAGIC, 2, wake.HEARTBEAT_TLV_V1_PAYLOAD_LEN + 4)
            + body_v1[tlv_pos + 4 :]
            + b"\xDE\xAD\xBE\xEF"
        )
        v2_frame = wake.wrap_lshd_authenticated_envelope(wake.FRAME_SHARD_HEARTBEAT_LOAD, v2_body, "s3cr3t")
        dec_v2 = wake.decode_shard_heartbeat_load(v2_frame, "s3cr3t")
        self.assertTrue(dec_v2["has_tlv"])
        self.assertEqual(dec_v2["storage_daemon_state"], wake.STORAGE_STATE_ONLINE)

        # Trailing garbage outside TLV must fail closed (S-004)
        bad_body = body_v1 + b"\x00"
        bad_frame = wake.wrap_lshd_authenticated_envelope(wake.FRAME_SHARD_HEARTBEAT_LOAD, bad_body, "s3cr3t")
        with self.assertRaises(ValueError):
            wake.decode_shard_heartbeat_load(bad_frame, "s3cr3t")

    def test_standby_beacon_emitter_ephemeral_udp_monotonic_seq_and_live_flag_toggle(self) -> None:
        if not hasattr(socket, "AF_UNIX"):
            self.skipTest("AF_UNIX not supported on this platform")
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp)
            sock_path = wd / ".goldleaf-storage.sock"
            state_box: dict[str, Any] = {
                "storage_state": wake.STORAGE_STATE_ONLINE,
                "wal_disk_bytes": 1_048_576,
                "warm_region_count": 7,
                "ec_fragment_count": 3,
                "storage_port": 25586,
                "status_code": wake.HISTORY_STATUS_OK,
                "resp_secret": "beacon-secret",
            }
            srv, th, stop_ev = self._start_mock_storage_daemon_ipc(
                sock_path, daemon_node_id="shard-1", secret="beacon-secret", state_box=state_box
            )
            udp_rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            udp_rx.bind(("127.0.0.1", 0))
            udp_rx.settimeout(2.0)
            rx_port = udp_rx.getsockname()[1]

            hibernated = {"flag": False}
            prober = wake.StorageDaemonLoopbackProber(
                socket_path=sock_path,
                target_node_id="shard-1",
                cluster_secret="beacon-secret",
                timeout_s=1.0,
            )
            emitter = wake.StandbyBeaconEmitter(
                workdir=wd,
                node_id="shard-1",
                locale_group="us-east",
                server_group="survival",
                mc_host="127.0.0.1",
                mc_port=25565,
                lshd_host="127.0.0.1",
                lshd_port=25585,
                cluster_secret="beacon-secret",
                quicksilver_seeds=[("127.0.0.1", rx_port)],
                is_hibernated_fn=lambda: hibernated["flag"],
                prober=prober,
                interval_ms=250,
                peer_only_storage=True,
                include_telemetry_tlv=True,
            )
            try:
                base_ms = int(time.time() * 1000)
                # Emit #1: daemon ONLINE
                res1 = emitter.emit_once(now_ms=base_ms)
                self.assertEqual(res1.sent_targets, 1)
                self.assertNotEqual(emitter.ephemeral_local_port, 25585)
                pkt1, src1 = udp_rx.recvfrom(4096)
                self.assertEqual(src1[1], emitter.ephemeral_local_port)
                dec1 = wake.decode_shard_heartbeat_load(pkt1, "beacon-secret")
                self.assertTrue(bool(dec1["node_flags"] & wake.NODE_FLAG_HIBERNATED))
                self.assertTrue(bool(dec1["node_flags"] & wake.NODE_FLAG_PEER_ONLY_STORAGE))
                self.assertTrue(bool(dec1["node_flags"] & wake.NODE_FLAG_STORAGE_DAEMON_ONLINE))
                self.assertEqual(dec1["storage_daemon_state"], wake.STORAGE_STATE_ONLINE)

                # Emit #2: daemon DEGRADED + simulated 5s clock rewind still advances monotonic frame_seq
                state_box["storage_state"] = wake.STORAGE_STATE_DEGRADED
                res2 = emitter.emit_once(now_ms=base_ms - 5_000)
                self.assertGreater(res2.frame_seq, res1.frame_seq)
                pkt2, _ = udp_rx.recvfrom(4096)
                dec2 = wake.decode_shard_heartbeat_load(pkt2, "beacon-secret")
                self.assertFalse(bool(dec2["node_flags"] & wake.NODE_FLAG_STORAGE_DAEMON_ONLINE))
                self.assertEqual(dec2["storage_daemon_state"], wake.STORAGE_STATE_DEGRADED)

                # Emit #3: daemon stopped -> fail-closed OFFLINE
                stop_ev.set()
                srv.close()
                th.join(timeout=2.0)
                res3 = emitter.emit_once(now_ms=base_ms - 10_000)
                self.assertGreater(res3.frame_seq, res2.frame_seq)
                pkt3, _ = udp_rx.recvfrom(4096)
                dec3 = wake.decode_shard_heartbeat_load(pkt3, "beacon-secret")
                self.assertFalse(bool(dec3["node_flags"] & wake.NODE_FLAG_STORAGE_DAEMON_ONLINE))
                self.assertEqual(dec3["storage_daemon_state"], wake.STORAGE_STATE_OFFLINE)

                # Persisted .goldleaf-elastic-seq survives a fresh ElasticSeqStore instance
                fresh_store = wake.ElasticSeqStore(wd)
                self.assertGreater(fresh_store.next_seq(now_ms=1), res3.frame_seq)
            finally:
                emitter.stop()
                udp_rx.close()
                stop_ev.set()
                try:
                    srv.close()
                except OSError:
                    pass
                th.join(timeout=2.0)

    def test_probe_storage_daemon_cli_action_exit_codes_and_json(self) -> None:
        if not hasattr(socket, "AF_UNIX"):
            self.skipTest("AF_UNIX not supported on this platform")
        with tempfile.TemporaryDirectory() as tmp:
            sock_path = pathlib.Path(tmp) / ".goldleaf-storage.sock"
            srv, th, stop_ev = self._start_mock_storage_daemon_ipc(
                sock_path, daemon_node_id="shard-cli", secret="cli-secret"
            )
            try:
                buf = io.StringIO()
                with contextlib.redirect_stdout(buf):
                    rc = wake.main(
                        [
                            "--probe-storage-daemon",
                            "--storage-daemon-socket",
                            str(sock_path),
                            "--storage-daemon-node-id",
                            "shard-cli",
                            "--cluster-secret",
                            "cli-secret",
                        ]
                    )
                self.assertEqual(rc, 0)
                data = json.loads(buf.getvalue())
                self.assertTrue(data["online"])
                self.assertTrue(data["node_flag_storage_daemon_online"])
                self.assertEqual(data["storage_state"], wake.STORAGE_STATE_ONLINE)

                # Wrong secret -> exit 2 fail-closed
                buf_bad = io.StringIO()
                with contextlib.redirect_stdout(buf_bad):
                    rc_bad = wake.main(
                        [
                            "--probe-storage-daemon",
                            "--storage-daemon-socket",
                            str(sock_path),
                            "--storage-daemon-node-id",
                            "shard-cli",
                            "--cluster-secret",
                            "wrong-secret",
                        ]
                    )
                self.assertEqual(rc_bad, 2)
                bad_data = json.loads(buf_bad.getvalue())
                self.assertFalse(bad_data["online"])
                self.assertFalse(bad_data["node_flag_storage_daemon_online"])
                self.assertEqual(bad_data["storage_state"], wake.STORAGE_STATE_OFFLINE)
            finally:
                stop_ev.set()
                srv.close()
                th.join(timeout=2.0)


if __name__ == "__main__":
    unittest.main()
