#!/usr/bin/env python3
"""GoldLeaf Turnkey Two-Tier Zero-Idle Wake-on-Join & Hibernation Launcher.

Provides 0.0 MiB resting RAM and automatic Wake-on-Join for GoldLeaf (and compatible
Paper/Folia) servers across both Linux VPS/homelabs and cross-platform/restricted hosts:

  - Tier 2 (`criu`, Linux with unprivileged CRIU + rootless `pasta`):
      Sub-second wake (~400-600 ms) from 0.0 MiB RAM with time-namespace monotonic freeze,
      pre-dump memory shrinking (`save-all flush`, optional `/goldleaf hibernate prepare`,
      and G1 periodic GC uncommit without HotSpot `/tmp/.java_pid*` attach sockets),
      repeatable UDP forwarding (`--udp-port` for Voice Chat / Geyser), and automatic
      fallback to Tier 1 AOT if a checkpoint fails to restore.
  - Tier 1 (`aot`, Universal fallback for Windows, macOS, Docker/Pterodactyl panels):
      Zero OS tricks; launches GoldLeaf via `goldleaf-launch.py` + JDK 25 Leyden
      `-XX:AOTCache` (~2.2-2.5 s wake held transparently inside Minecraft's 30 s client
      login timeout) and cleanly `/stop`s to 0.0 MiB RAM when idle.

Protocol-aware Wake-on-Join Proxy:
  - Server List Pings (`next_state == 1`), legacy `0xFE` pings, and non-Minecraft/scanner
    probes are answered from a cached live SLP snapshot (`online: 0`) or dropped at
    0.0 MiB JVM RAM without waking the server.
  - Only Login (`next_state == 2`) and Transfer (`next_state == 3`) connections coalesce
    and wake GoldLeaf, replaying buffered handshake/login bytes and forwarding traffic.
  - Fail-closed (`S-004`): if wake or backend connect fails before backend bytes flow,
    clients receive a valid Minecraft Login Disconnect (`0x00`) packet instead of hanging.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import hmac
import ipaddress
import json
import os
import pathlib
import re
import select
import shlex
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import zipfile
from dataclasses import dataclass, field
from typing import Any, Callable

try:
    import fcntl
except ImportError:  # pragma: no cover - Windows Tier 1 fallback
    fcntl = None  # type: ignore[assignment]

SCRIPTS_DIR = pathlib.Path(__file__).resolve().parent
GOLDLEAF_DIR = SCRIPTS_DIR.parent
DEFAULT_LAUNCHER = SCRIPTS_DIR / "goldleaf-launch.py"
DEFAULT_GOLDLEAF_JAR = GOLDLEAF_DIR / "folia-server" / "build" / "libs" / "folia-bundler-26.3.local-SNAPSHOT.jar"

MAX_HANDSHAKE_BUFFER_BYTES = 8192
MAX_HANDSHAKE_PACKET_LEN = 1024
DEFAULT_PROBE_TIMEOUT_S = 3.0
DEFAULT_CONNECT_TIMEOUT_S = 15.0
DEFAULT_SPLICE_TIMEOUT_S = 300.0
DEFAULT_SLP_PROTOCOL_VERSION = 777
DEFAULT_STORAGE_DAEMON_TIMEOUT_S = 1.5
DEFAULT_STANDBY_BEACON_INTERVAL_MS = 3000
DEFAULT_LSHD_CLOCK_SKEW_MAX_MS = 30_000

# LSHD v1 (0x4C534844) A.1.1 & Elastic/Storage-Daemon constants (goldleaf-ADR-036/042/043)
LSHD_MAGIC = 0x4C534844
LSHD_VERSION = 1
LSHD_AUTH_HMAC_TAG_BYTES = 16
LSHD_ENVELOPE_HEADER_BYTES = 30
LSHD_MAX_UDP_DATAGRAM_BYTES = 65_507

FRAME_SHARD_HEARTBEAT_LOAD = 0x1D
FRAME_HISTORY_QUERY_RPC = 0x27
HISTORY_RPC_WIRE_VERSION = 1
HQ_OP_HEALTH = 0x07
HQ_OP_HEALTH_RESP = 0x87
HISTORY_STATUS_OK = 0x00

NODE_FLAG_DRAINING = 1 << 0
NODE_FLAG_EMPTY_DISK_BOOTSTRAP = 1 << 1
NODE_FLAG_HIBERNATED = 1 << 2
NODE_FLAG_PEER_ONLY_STORAGE = 1 << 3
NODE_FLAG_STORAGE_DAEMON_ONLINE = 1 << 4

STORAGE_STATE_NONE = 0
STORAGE_STATE_ONLINE = 1
STORAGE_STATE_DEGRADED = 2
STORAGE_STATE_OFFLINE = 3

HEARTBEAT_TLV_MAGIC = 0xE1
HEARTBEAT_TLV_VERSION_V1 = 1
HEARTBEAT_TLV_V1_PAYLOAD_LEN = 12

DONE_RE = re.compile(r"Done \(([0-9.]+)s\)!")
TPS_LOWEST_RE = re.compile(r"Lowest Region TPS:\s*([0-9.]+)")
LIST_PLAYERS_RE = re.compile(r"There are (\d+) of a max of \d+ players online")
IP_ADDR_RE = re.compile(r"^\d+:\s+(\S+)\s+inet\s+(\d+\.\d+\.\d+\.\d+)/\d+")
ANSI_AND_MC_FMT_RE = re.compile(r"(?:\x1b\[[0-9;]*[A-Za-z]|§x(?:§[0-9a-fA-F]){6}|§[0-9a-fk-orA-FK-OR])")

TUNNEL_IFACE_PREFIXES = (
    "tailscale",
    "cloudflare",
    "warp",
    "wg",
    "tun",
    "tap",
    "docker",
    "podman",
    "virbr",
    "br-",
    "veth",
    "cni",
)


class ProtocolRejectionError(ValueError):
    """Raised when an incoming TCP stream is not a valid Minecraft handshake."""


@dataclass(frozen=True)
class HandshakeInfo:
    kind: str  # "status", "login", "transfer", "legacy_slp"
    protocol_version: int
    server_address: str
    server_port: int
    next_state: int
    consumed_bytes: int


@dataclass(frozen=True)
class HostCapabilities:
    platform: str
    is_linux: bool
    has_criu: bool
    has_pasta: bool
    has_unshare: bool
    unprivileged_criu_ok: bool
    detail: str


@dataclass
class ProxyStats:
    slp_cache_hits: int = 0
    rejected_probes: int = 0
    login_wakes: int = 0
    wake_failures: int = 0
    forwarded_sessions: int = 0
    last_wake_metrics: dict[str, Any] = field(default_factory=dict)


def strip_formatting(text: str) -> str:
    return ANSI_AND_MC_FMT_RE.sub("", text or "")


# ---------------------------------------------------------------------------
# Minecraft Wire Protocol Helpers (Stdlib-only, Bounded, Fail-Closed)
# ---------------------------------------------------------------------------


def encode_varint(value: int) -> bytes:
    if value < 0:
        value &= 0xFFFFFFFF
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            break
    return bytes(out)


def decode_varint_from_buffer(buf: bytes | bytearray, offset: int = 0) -> tuple[int, int] | None:
    """Decodes an unsigned 32-bit VarInt from `buf[offset:]`, returning `(value, next_offset)` or `None` if incomplete."""
    value = 0
    shift = 0
    pos = offset
    for _ in range(5):
        if pos >= len(buf):
            return None
        b = buf[pos]
        pos += 1
        value |= (b & 0x7F) << shift
        if not (b & 0x80):
            return value, pos
        shift += 7
    raise ProtocolRejectionError("VarInt exceeded 5 bytes")


def read_varint(sock: socket.socket) -> int:
    value = 0
    shift = 0
    for _ in range(5):
        raw = sock.recv(1)
        if not raw:
            raise EOFError("Connection closed while reading VarInt")
        b = raw[0]
        value |= (b & 0x7F) << shift
        if not (b & 0x80):
            return value
        shift += 7
    raise ProtocolRejectionError("VarInt exceeded 5 bytes")


def read_exact(sock: socket.socket, length: int) -> bytes:
    buf = bytearray()
    while len(buf) < length:
        chunk = sock.recv(length - len(buf))
        if not chunk:
            raise EOFError(f"Connection closed after {len(buf)}/{length} bytes")
        buf.extend(chunk)
    return bytes(buf)


def parse_minecraft_handshake(buf: bytes | bytearray) -> HandshakeInfo | None:
    """Parses the initial Minecraft TCP handshake frame without mutating the buffer.

    Returns:
      - `None` when more bytes are needed for a valid handshake packet.
      - `HandshakeInfo` when a complete handshake (or legacy `0xFE` ping) is parsed.

    Raises:
      - `ProtocolRejectionError` on non-Minecraft traffic (HTTP, TLS, SSH, oversized frames,
        invalid packet id, invalid UTF-8 server address, or unsupported `next_state`).
    """
    if not buf:
        return None
    if buf[0] == 0xFE:
        return HandshakeInfo(
            kind="legacy_slp",
            protocol_version=0,
            server_address="",
            server_port=0,
            next_state=1,
            consumed_bytes=len(buf),
        )
    # Reject obvious ASCII/HTTP/TLS probes early before waiting for extra bytes.
    if buf[:4] in (b"GET ", b"POST", b"HEAD", b"PUT ", b"HTTP", b"SSH-") or buf[0] == 0x16:
        raise ProtocolRejectionError(f"Non-Minecraft protocol signature: {buf[:4]!r}")

    pkt_len_res = decode_varint_from_buffer(buf, 0)
    if pkt_len_res is None:
        return None
    pkt_len, body_start = pkt_len_res
    if pkt_len <= 0 or pkt_len > MAX_HANDSHAKE_PACKET_LEN:
        raise ProtocolRejectionError(f"Invalid handshake packet length: {pkt_len}")
    pkt_end = body_start + pkt_len
    if len(buf) < pkt_end:
        return None

    pid_res = decode_varint_from_buffer(buf, body_start)
    if pid_res is None or pid_res[1] > pkt_end:
        raise ProtocolRejectionError("Truncated handshake packet id")
    pkt_id, pos = pid_res
    if pkt_id != 0x00:
        raise ProtocolRejectionError(f"Expected handshake packet id 0x00, got 0x{pkt_id:02x}")

    proto_res = decode_varint_from_buffer(buf, pos)
    if proto_res is None or proto_res[1] > pkt_end:
        raise ProtocolRejectionError("Truncated handshake protocol version")
    proto_ver, pos = proto_res
    if proto_ver > 0x7FFFFFFF:
        raise ProtocolRejectionError(f"Invalid protocol version: {proto_ver}")

    addr_len_res = decode_varint_from_buffer(buf, pos)
    if addr_len_res is None or addr_len_res[1] > pkt_end:
        raise ProtocolRejectionError("Truncated server address length")
    addr_len, pos = addr_len_res
    if addr_len > 255 * 4 or pos + addr_len + 2 > pkt_end:
        raise ProtocolRejectionError(f"Invalid server address length: {addr_len}")
    try:
        server_addr = bytes(buf[pos : pos + addr_len]).decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ProtocolRejectionError(f"Invalid UTF-8 server address: {exc}") from exc
    pos += addr_len

    server_port = struct.unpack(">H", buf[pos : pos + 2])[0]
    pos += 2

    state_res = decode_varint_from_buffer(buf, pos)
    if state_res is None or state_res[1] != pkt_end:
        raise ProtocolRejectionError("Malformed handshake next_state or trailing bytes")
    next_state, _ = state_res

    if next_state == 1:
        kind = "status"
    elif next_state == 2:
        kind = "login"
    elif next_state == 3:
        kind = "transfer"
    else:
        raise ProtocolRejectionError(f"Unsupported handshake next_state: {next_state}")

    return HandshakeInfo(
        kind=kind,
        protocol_version=proto_ver,
        server_address=server_addr,
        server_port=server_port,
        next_state=next_state,
        consumed_bytes=pkt_end,
    )


def frame_mc_packet(packet_id: int, payload: bytes) -> bytes:
    body = encode_varint(packet_id) + payload
    return encode_varint(len(body)) + body


def build_slp_request_bytes(host: str, port: int, protocol_version: int = DEFAULT_SLP_PROTOCOL_VERSION) -> bytes:
    host_bytes = host.encode("utf-8")
    handshake_body = (
        encode_varint(0x00)
        + encode_varint(protocol_version)
        + encode_varint(len(host_bytes))
        + host_bytes
        + struct.pack(">H", port)
        + encode_varint(1)
    )
    status_req = encode_varint(1) + encode_varint(0x00)
    return encode_varint(len(handshake_body)) + handshake_body + status_req


def build_login_start_request_bytes(
    host: str,
    port: int,
    username: str,
    *,
    protocol_version: int = DEFAULT_SLP_PROTOCOL_VERSION,
) -> bytes:
    import uuid

    host_bytes = host.encode("utf-8")
    hs_body = (
        encode_varint(0x00)
        + encode_varint(protocol_version)
        + encode_varint(len(host_bytes))
        + host_bytes
        + struct.pack(">H", port)
        + encode_varint(2)
    )
    name_bytes = username.encode("utf-8")
    login_body = (
        encode_varint(0x00)
        + encode_varint(len(name_bytes))
        + name_bytes
        + uuid.uuid3(uuid.NAMESPACE_DNS, username).bytes
    )
    return (
        encode_varint(len(hs_body))
        + hs_body
        + encode_varint(len(login_body))
        + login_body
    )


def build_slp_response_packet(payload: dict[str, Any]) -> bytes:
    encoded = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    return frame_mc_packet(0x00, encode_varint(len(encoded)) + encoded)


def build_slp_pong_packet(token_bytes: bytes) -> bytes:
    if len(token_bytes) != 8:
        raise ValueError(f"Expected 8-byte ping token, got {len(token_bytes)}")
    return frame_mc_packet(0x01, token_bytes)


def build_login_disconnect_packet(reason_text: str) -> bytes:
    encoded = json.dumps({"text": reason_text}, separators=(",", ":")).encode("utf-8")
    return frame_mc_packet(0x00, encode_varint(len(encoded)) + encoded)


def build_legacy_slp_reply(cached_slp: dict[str, Any]) -> bytes:
    """Builds a Minecraft 1.6 legacy kick-packet (`0xFF`) reply for `0xFE` pings without waking."""
    version_name = str(cached_slp.get("version", {}).get("name", "GoldLeaf"))
    protocol = str(cached_slp.get("version", {}).get("protocol", 127))
    desc = cached_slp.get("description", "A GoldLeaf Server")
    if isinstance(desc, dict):
        motd = str(desc.get("text", "A GoldLeaf Server"))
    else:
        motd = str(desc)
    motd = motd.replace("\x00", " ").replace("\n", " ")
    max_players = str(cached_slp.get("players", {}).get("max", 20))
    body_str = "\x00".join(("§1", protocol, version_name, motd, "0", max_players))
    utf16 = body_str.encode("utf-16-be")
    return b"\xff" + struct.pack(">H", len(body_str)) + utf16


def normalize_cached_slp(slp: dict[str, Any], *, sleep_motd_suffix: str = "") -> dict[str, Any]:
    """Produces a clean sleeping SLP payload (online=0, empty sample, optional MOTD suffix)."""
    out = copy.deepcopy(slp)
    players = out.setdefault("players", {})
    if isinstance(players, dict):
        players["online"] = 0
        players.pop("sample", None)
    if sleep_motd_suffix:
        desc = out.get("description")
        if isinstance(desc, dict):
            base = str(desc.get("text", ""))
            if not base.endswith(sleep_motd_suffix):
                desc["text"] = f"{base}{sleep_motd_suffix}"
        elif isinstance(desc, str):
            if not desc.endswith(sleep_motd_suffix):
                out["description"] = f"{desc}{sleep_motd_suffix}"
        else:
            out["description"] = {"text": f"GoldLeaf Server{sleep_motd_suffix}"}
    return out


def default_fallback_slp(motd: str = "A GoldLeaf Server (Sleeping — join to wake)") -> dict[str, Any]:
    return {
        "version": {"name": "GoldLeaf 26.3", "protocol": DEFAULT_SLP_PROTOCOL_VERSION},
        "players": {"max": 20, "online": 0},
        "description": {"text": motd},
    }


def minecraft_slp_probe(
    host: str,
    port: int,
    *,
    protocol_version: int = DEFAULT_SLP_PROTOCOL_VERSION,
    timeout: float = 5.0,
) -> dict[str, Any]:
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(build_slp_request_bytes(host, port, protocol_version=protocol_version))
        pkt_len = read_varint(sock)
        body = read_exact(sock, pkt_len)
        pid_res = decode_varint_from_buffer(body, 0)
        if pid_res is None:
            raise ValueError("Truncated SLP response packet id")
        pkt_id, pos = pid_res
        if pkt_id != 0x00:
            raise ValueError(f"Unexpected SLP response packet_id={pkt_id}")
        str_len_res = decode_varint_from_buffer(body, pos)
        if str_len_res is None:
            raise ValueError("Truncated SLP JSON length")
        str_len, pos = str_len_res
        return json.loads(body[pos : pos + str_len].decode("utf-8"))


def serve_cached_slp_session(
    client: socket.socket,
    initial_buf: bytes,
    consumed_bytes: int,
    cached_slp: dict[str, Any],
    *,
    timeout_s: float = DEFAULT_PROBE_TIMEOUT_S,
) -> None:
    """Answers a Minecraft Status (`next_state=1`) session directly from cache without waking the JVM."""
    client.settimeout(timeout_s)
    buf = bytearray(initial_buf[consumed_bytes:])
    status_sent = False
    deadline = time.monotonic() + timeout_s

    while time.monotonic() < deadline:
        # Process any complete packets already in `buf`
        while True:
            if not buf:
                break
            pkt_len_res = decode_varint_from_buffer(buf, 0)
            if pkt_len_res is None:
                break
            pkt_len, body_start = pkt_len_res
            if pkt_len <= 0 or pkt_len > 64:
                return
            pkt_end = body_start + pkt_len
            if len(buf) < pkt_end:
                break
            pid_res = decode_varint_from_buffer(buf, body_start)
            if pid_res is None:
                return
            pkt_id, payload_pos = pid_res
            payload = bytes(buf[payload_pos:pkt_end])
            del buf[:pkt_end]
            if pkt_id == 0x00 and not status_sent:
                client.sendall(build_slp_response_packet(cached_slp))
                status_sent = True
            elif pkt_id == 0x01 and len(payload) == 8:
                client.sendall(build_slp_pong_packet(payload))
                return
            else:
                return

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return
        client.settimeout(min(remaining, 1.0))
        try:
            chunk = client.recv(1024)
        except socket.timeout:
            if status_sent:
                return
            continue
        except OSError:
            return
        if not chunk:
            return
        buf.extend(chunk)
        if len(buf) > 1024:
            return


# ---------------------------------------------------------------------------
# Source RCON Client
# ---------------------------------------------------------------------------


class RconClient:
    """Minimal Source RCON client (stdlib only)."""

    def __init__(self, host: str, port: int, password: str, timeout: float = 10.0) -> None:
        self._sock = socket.create_connection((host, port), timeout=timeout)
        self._sock.settimeout(timeout)
        self._req_id = 1
        self._authenticate(password)

    def __enter__(self) -> RconClient:
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def close(self) -> None:
        try:
            self._sock.close()
        except OSError:
            pass

    def _send(self, req_id: int, pkt_type: int, payload: str) -> None:
        data = payload.encode("utf-8") + b"\x00\x00"
        body = struct.pack("<ii", req_id, pkt_type) + data
        self._sock.sendall(struct.pack("<i", len(body)) + body)

    def _recv(self) -> tuple[int, int, str]:
        (length,) = struct.unpack("<i", read_exact(self._sock, 4))
        body = read_exact(self._sock, length)
        req_id, pkt_type = struct.unpack("<ii", body[:8])
        payload = body[8:-2].decode("utf-8", errors="replace")
        return req_id, pkt_type, payload

    def _authenticate(self, password: str) -> None:
        self._send(self._req_id, 3, password)
        rid, _ptype, _ = self._recv()
        if rid == -1:
            raise RuntimeError("RCON authentication failed")

    def cmd(self, command: str) -> str:
        self._req_id += 1
        rid = self._req_id
        self._send(rid, 2, command)
        parts: list[str] = []
        while True:
            r_id, _ptype, payload = self._recv()
            if r_id == rid:
                parts.append(payload)
            if len(payload) < 4000:
                break
        return "".join(parts)


def parse_online_player_count(list_output: str) -> int | None:
    clean = strip_formatting(list_output)
    m = LIST_PLAYERS_RE.search(clean)
    return int(m.group(1)) if m else None


# ---------------------------------------------------------------------------
# Host / Network / Capability Detection
# ---------------------------------------------------------------------------


def list_non_loopback_ipv4s() -> list[tuple[str, str]]:
    if sys.platform != "linux":
        return []
    try:
        out = subprocess.check_output(["ip", "-4", "-o", "addr", "show", "up"], text=True, stderr=subprocess.DEVNULL)
    except (OSError, subprocess.SubprocessError):
        return []
    found: list[tuple[str, str]] = []
    for line in out.splitlines():
        m = IP_ADDR_RE.match(line.strip())
        if m:
            iface, ip_str = m.group(1), m.group(2)
            if not ip_str.startswith("127.") and iface != "lo":
                found.append((iface, ip_str))
    return found


def _is_rfc1918_ipv4(ip_str: str) -> bool:
    try:
        addr = ipaddress.ip_address(ip_str)
    except ValueError:
        return False
    if addr.version != 4:
        return False
    first, second = addr.packed[0], addr.packed[1]
    return first == 10 or (first == 172 and 16 <= second <= 31) or (first == 192 and second == 168)


def _is_tunnel_or_virtual_iface(iface: str) -> bool:
    lower = iface.strip().lower()
    return any(lower.startswith(prefix) for prefix in TUNNEL_IFACE_PREFIXES)


def select_primary_lan_ipv4(
    addrs: list[tuple[str, str]],
    *,
    route_candidate: str | None = None,
) -> str | None:
    ip_to_iface = {ip_str: iface for iface, ip_str in addrs}
    if route_candidate and _is_rfc1918_ipv4(route_candidate):
        iface = ip_to_iface.get(route_candidate, "")
        if not iface or not _is_tunnel_or_virtual_iface(iface):
            return route_candidate
    for iface, ip_str in addrs:
        if _is_rfc1918_ipv4(ip_str) and not _is_tunnel_or_virtual_iface(iface):
            return ip_str
    for iface, ip_str in addrs:
        if _is_rfc1918_ipv4(ip_str):
            return ip_str
    if route_candidate and not route_candidate.startswith("127.") and route_candidate != "0.0.0.0":
        return route_candidate
    return addrs[0][1] if addrs else None


def detect_lan_ipv4() -> str | None:
    route_candidate: str | None = None
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("192.0.2.1", 53))
        candidate = sock.getsockname()[0]
        if candidate and not candidate.startswith("127.") and candidate != "0.0.0.0":
            route_candidate = candidate
    except OSError:
        pass
    finally:
        sock.close()
    return select_primary_lan_ipv4(list_non_loopback_ipv4s(), route_candidate=route_candidate)


def build_pasta_port_spec(host_port: int, ns_port: int, bind_addr: str = "0.0.0.0") -> str:
    if not (1 <= host_port <= 65535) or not (1 <= ns_port <= 65535):
        raise ValueError(f"Ports must be in 1..65535 (got host={host_port}, ns={ns_port})")
    addr = bind_addr.strip()
    if addr in ("", "0.0.0.0", "*"):
        return f"{host_port}:{ns_port}" if host_port != ns_port else str(host_port)
    return f"{addr}/{host_port}:{ns_port}" if host_port != ns_port else f"{addr}/{host_port}"


def parse_udp_port_arg(spec: str) -> tuple[int, int]:
    """Parses `--udp-port` as `PORT` or `HOST_PORT:NS_PORT`."""
    raw = spec.strip()
    if ":" in raw:
        left, right = raw.split(":", 1)
        h_port, n_port = int(left), int(right)
    else:
        h_port = n_port = int(raw)
    if not (1 <= h_port <= 65535) or not (1 <= n_port <= 65535):
        raise ValueError(f"UDP port out of range 1..65535: {spec!r}")
    return h_port, n_port


def build_pasta_namespace_cmd(
    *,
    tcp_port_spec: str,
    udp_port_specs: list[str],
    inner_cmd: list[str],
    pasta_bin: str = "pasta",
    unshare_bin: str = "unshare",
) -> list[str]:
    cmd = [
        pasta_bin,
        "--config-net",
        "-q",
        "-4",
        "-t",
        tcp_port_spec,
    ]
    if udp_port_specs:
        for uspec in udp_port_specs:
            cmd.extend(["-u", uspec])
    else:
        cmd.extend(["-u", "none"])
    cmd.extend(
        [
            "-T",
            "none",
            "-U",
            "none",
            "--",
            unshare_bin,
            "-impf",
            "--mount-proc",
            "--kill-child=SIGTERM",
            "--",
            *inner_cmd,
        ]
    )
    return cmd


def probe_host_capabilities() -> HostCapabilities:
    is_linux = sys.platform == "linux"
    if not is_linux:
        return HostCapabilities(
            platform=sys.platform,
            is_linux=False,
            has_criu=False,
            has_pasta=False,
            has_unshare=False,
            unprivileged_criu_ok=False,
            detail=f"non-Linux host ({sys.platform})",
        )
    has_criu = shutil.which("criu") is not None
    has_pasta = (shutil.which("pasta") is not None) and os.path.exists("/dev/net/tun")
    has_unshare = shutil.which("unshare") is not None
    if not (has_criu and has_unshare):
        missing = [n for n, ok in (("criu", has_criu), ("unshare", has_unshare)) if not ok]
        return HostCapabilities(
            platform=sys.platform,
            is_linux=True,
            has_criu=has_criu,
            has_pasta=has_pasta,
            has_unshare=has_unshare,
            unprivileged_criu_ok=False,
            detail=f"missing {', '.join(missing)}",
        )
    try:
        chk = subprocess.run(
            [
                "unshare",
                "-Urnimpf",
                "--mount-proc",
                "--",
                "sh",
                "-c",
                "ip link set lo up && criu check --unprivileged",
            ],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        ok = chk.returncode == 0
        detail = "unprivileged CRIU ready" if ok else f"criu check failed: {(chk.stderr or chk.stdout).strip()[:160]}"
    except Exception as exc:
        ok = False
        detail = f"unshare/criu probe error: {exc}"
    return HostCapabilities(
        platform=sys.platform,
        is_linux=True,
        has_criu=has_criu,
        has_pasta=has_pasta,
        has_unshare=has_unshare,
        unprivileged_criu_ok=ok,
        detail=detail,
    )


def resolve_backend(requested: str, caps: HostCapabilities, *, require_pasta: bool = True) -> tuple[str, str]:
    """Resolves `auto|criu|aot` against host capabilities (fail-closed if `criu` explicitly requested)."""
    req = requested.strip().lower()
    if req not in ("auto", "criu", "aot"):
        raise ValueError(f"Unsupported backend: {requested!r}")
    if req == "aot":
        return "aot", "Tier 1 Leyden AOT explicitly selected"
    criu_usable = caps.is_linux and caps.unprivileged_criu_ok and (caps.has_pasta or not require_pasta)
    if req == "criu":
        if not criu_usable:
            reason = caps.detail if not caps.unprivileged_criu_ok else "missing pasta for LAN namespace bridge"
            raise RuntimeError(f"--backend criu requested but unavailable on this host ({reason})")
        return "criu", "Tier 2 CRIU + pasta explicitly selected"
    if criu_usable:
        return "criu", f"auto-selected Tier 2 CRIU + pasta ({caps.detail})"
    reason = caps.detail if not caps.unprivileged_criu_ok else "pasta unavailable"
    return "aot", f"auto-degraded to Tier 1 Leyden AOT ({reason})"


# ---------------------------------------------------------------------------
# Process, Server Config, Natives & CRIU Utilities
# ---------------------------------------------------------------------------


def read_rss_mib(pid: int) -> float:
    status_path = pathlib.Path(f"/proc/{pid}/status")
    if not status_path.exists():
        return 0.0
    try:
        for line in status_path.read_text(encoding="utf-8", errors="ignore").splitlines():
            if line.startswith("VmRSS:"):
                kb = int(line.split()[1])
                return round(kb / 1024.0, 1)
    except OSError:
        return 0.0
    return 0.0


def is_process_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    stat_path = pathlib.Path(f"/proc/{pid}/stat")
    if stat_path.exists():
        try:
            fields = stat_path.read_text(encoding="utf-8", errors="ignore").rsplit(")", 1)[-1].split()
            if fields and fields[0] == "Z":
                return False
        except OSError:
            pass
    return True


def dir_size_mib(path: pathlib.Path) -> float:
    total = 0
    if path.exists():
        for root, _dirs, files in os.walk(path):
            for name in files:
                try:
                    total += (pathlib.Path(root) / name).stat().st_size
                except OSError:
                    pass
    return round(total / (1024.0 * 1024.0), 1)


def compute_timens_offset_sec(
    mono_at_dump: float,
    mono_at_restore: float,
    *,
    prior_offset_sec: int = 0,
) -> int:
    elapsed = max(0.0, mono_at_restore - mono_at_dump)
    return prior_offset_sec - int(round(elapsed))


def ensure_server_properties(
    workdir: pathlib.Path,
    *,
    port: int,
    rcon_port: int,
    rcon_password: str,
    criu_safe_transport: bool,
    motd: str | None = None,
    online_mode: bool | None = None,
    whitelist: bool | None = None,
) -> None:
    workdir.mkdir(parents=True, exist_ok=True)
    eula = workdir / "eula.txt"
    if not eula.exists():
        eula.write_text("eula=true\n", encoding="utf-8")
    props_path = workdir / "server.properties"
    existing: dict[str, str] = {}
    if props_path.exists():
        for line in props_path.read_text(encoding="utf-8", errors="replace").splitlines():
            s = line.strip()
            if not s or s.startswith("#") or "=" not in s:
                continue
            k, v = s.split("=", 1)
            existing[k.strip()] = v.strip()
    existing["server-ip"] = "127.0.0.1"
    existing["server-port"] = str(port)
    existing["enable-rcon"] = "true"
    existing["rcon.port"] = str(rcon_port)
    existing["rcon.password"] = rcon_password
    existing["broadcast-rcon-to-ops"] = "false"
    existing["enable-status"] = "true"
    if criu_safe_transport:
        existing["use-native-transport"] = "false"
    if motd is not None:
        existing["motd"] = motd
    else:
        existing.setdefault("motd", "GoldLeaf Zero-Idle Server")
    if online_mode is not None:
        existing["online-mode"] = "true" if online_mode else "false"
    else:
        existing.setdefault("online-mode", "true")
    if whitelist is not None:
        existing["white-list"] = "true" if whitelist else "false"
    existing.setdefault("spawn-protection", "0")
    existing.setdefault("view-distance", "6")
    existing.setdefault("simulation-distance", "4")
    existing.setdefault("pause-when-empty-seconds", "-1")
    lines = [f"{k}={v}" for k, v in existing.items()]
    props_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def parse_print_cmd_output(output: str) -> tuple[dict[str, str], list[str]]:
    tokens = shlex.split(output.strip())
    env_overrides: dict[str, str] = {}
    cmd_start = 0
    for idx, tok in enumerate(tokens):
        if "=" in tok and not tok.startswith("-") and "/" not in tok.split("=", 1)[0]:
            k, v = tok.split("=", 1)
            env_overrides[k] = v
            cmd_start = idx + 1
        else:
            break
    cmd = tokens[cmd_start:]
    if not cmd:
        raise ValueError(f"Empty command parsed from goldleaf-launch.py --print-cmd: {output!r}")
    return env_overrides, cmd


def extract_jna_native(libraries_dir: pathlib.Path, natives_dir: pathlib.Path) -> pathlib.Path | None:
    natives_dir.mkdir(parents=True, exist_ok=True)
    target = natives_dir / "libjnidispatch.so"
    if target.is_file() and target.stat().st_size > 0:
        return target
    jna_jars = sorted(libraries_dir.rglob("jna-*.jar"))
    for jna_jar in jna_jars:
        if "platform" in jna_jar.name:
            continue
        with zipfile.ZipFile(jna_jar, "r") as zf:
            for member in ("com/sun/jna/linux-x86-64/libjnidispatch.so", "com/sun/jna/linux-aarch64/libjnidispatch.so"):
                if member in zf.namelist():
                    target.write_bytes(zf.read(member))
                    target.chmod(0o755)
                    return target
    return None


def build_goldleaf_launch_cmd(
    *,
    launcher: pathlib.Path,
    jar: pathlib.Path,
    workdir: pathlib.Path,
    java_bin: str,
    max_ram: str,
    aot_dir: pathlib.Path | None,
    criu_mode: bool,
    natives_dir: pathlib.Path | None = None,
    train_aot_if_missing: bool = False,
    g1_periodic_gc_ms: int = 15000,
    extra_jvm_args: list[str] | None = None,
) -> tuple[dict[str, str], list[str]]:
    base_args = [
        sys.executable,
        str(launcher),
        "--jar",
        str(jar),
        "--workdir",
        str(workdir),
        "--java",
        java_bin,
        "--gc-profile",
        "g1" if criu_mode else "auto",
        "--max-ram",
        max_ram,
    ]
    if criu_mode:
        if natives_dir is None:
            raise ValueError("natives_dir is required in CRIU mode")
        base_args.extend(
            [
                "--jvm-arg=-XX:-UsePerfData",
                f"--jvm-arg=-Djna.boot.library.path={natives_dir}",
                "--jvm-arg=-Djna.nounpack=true",
                f"--jvm-arg=-Dio.netty.native.workdir={natives_dir}",
                "--jvm-arg=-Dio.netty.native.deleteLibAfterLoading=false",
                "--jvm-arg=-Dio.netty.transport.noNative=true",
                "--jvm-arg=-XX:MinHeapFreeRatio=15",
                "--jvm-arg=-XX:MaxHeapFreeRatio=30",
                f"--jvm-arg=-XX:G1PeriodicGCInterval={max(1000, int(g1_periodic_gc_ms))}",
                "--jvm-arg=-XX:G1PeriodicGCSystemLoadThreshold=0",
            ]
        )
    for flag in extra_jvm_args or []:
        base_args.append(f"--jvm-arg={flag}")

    if aot_dir is None:
        base_args.append("--no-aot")
    else:
        base_args.extend(["--aot-dir", str(aot_dir)])

    if train_aot_if_missing and aot_dir is not None:
        # Train once if no valid archive exists yet; `--train-only` is a no-op if cached.
        train_args = [*base_args, "--train-only", "--", "--nogui", "--nojline"]
        train_proc = subprocess.run(train_args, capture_output=True, text=True, check=False)
        if train_proc.returncode != 0:
            print(
                f"[goldleaf-wake] WARN: AOT training returned {train_proc.returncode}; continuing with direct-CP JIT:\n"
                f"{train_proc.stderr.strip()[-400:]}",
                file=sys.stderr,
                flush=True,
            )

    print_args = [*base_args, "--print-cmd", "--", "--nogui", "--nojline"]
    out = subprocess.check_output(print_args, text=True)
    return parse_print_cmd_output(out)


def wait_for_server_done(
    log_path: pathlib.Path,
    proc: subprocess.Popen[bytes],
    *,
    timeout_s: float = 120.0,
) -> tuple[float, float]:
    t0 = time.perf_counter()
    deadline = t0 + timeout_s
    while time.perf_counter() < deadline:
        if proc.poll() is not None:
            tail = log_path.read_text(encoding="utf-8", errors="replace")[-1200:] if log_path.exists() else ""
            raise RuntimeError(f"GoldLeaf exited early (rc={proc.returncode}):\n{tail}")
        if log_path.exists():
            txt = log_path.read_text(encoding="utf-8", errors="replace")
            m = DONE_RE.search(txt)
            if m:
                return round((time.perf_counter() - t0) * 1000.0, 1), float(m.group(1))
        time.sleep(0.05)
    raise TimeoutError(f"Timed out waiting for GoldLeaf 'Done!' after {timeout_s}s")


def wait_for_tcp_open(host: str, port: int, *, timeout_s: float = 10.0) -> bool:
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        try:
            with socket.create_connection((host, port), timeout=0.2):
                return True
        except OSError:
            time.sleep(0.02)
    return False


def stop_server_via_rcon_or_signal(
    pid: int,
    rcon_port: int,
    rcon_password: str,
    *,
    proc: subprocess.Popen[bytes] | None = None,
    timeout_s: float = 30.0,
) -> bool:
    try:
        with RconClient("127.0.0.1", rcon_port, rcon_password, timeout=5.0) as rc:
            rc.cmd("stop")
    except Exception:
        try:
            os.kill(pid, signal.SIGTERM)
        except OSError:
            pass

    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if proc is not None:
            if proc.poll() is not None:
                return True
        else:
            try:
                os.waitpid(pid, os.WNOHANG)
            except ChildProcessError:
                pass
            if not is_process_alive(pid):
                return True
        time.sleep(0.1)

    try:
        os.kill(pid, signal.SIGKILL)
    except OSError:
        pass
    if proc is not None:
        try:
            proc.wait(timeout=5.0)
        except subprocess.TimeoutExpired:
            pass
    return False


def run_hook_command(cmd_str: str | None, *, label: str, timeout_s: float = 30.0) -> tuple[bool, str]:
    if not cmd_str or not cmd_str.strip():
        return True, ""
    try:
        proc = subprocess.run(
            shlex.split(cmd_str),
            capture_output=True,
            text=True,
            timeout=timeout_s,
            check=False,
        )
        if proc.returncode != 0:
            msg = f"{label} exited {proc.returncode}: {(proc.stderr or proc.stdout).strip()[:200]}"
            print(f"[goldleaf-wake] WARN: {msg}", file=sys.stderr, flush=True)
            return False, msg
        return True, proc.stdout.strip()
    except Exception as exc:
        msg = f"{label} error: {exc}"
        print(f"[goldleaf-wake] WARN: {msg}", file=sys.stderr, flush=True)
        return False, msg


def run_rcon_commands(
    rcon_port: int,
    rcon_password: str,
    commands: list[str],
    *,
    timeout_s: float = 10.0,
) -> list[tuple[str, str]]:
    if not commands:
        return []
    results: list[tuple[str, str]] = []
    with RconClient("127.0.0.1", rcon_port, rcon_password, timeout=timeout_s) as rc:
        for cmd in commands:
            if not cmd.strip():
                continue
            out = strip_formatting(rc.cmd(cmd.strip())).strip()
            results.append((cmd.strip(), out))
    return results


def criu_dump(pid: int, checkpoint_dir: pathlib.Path, *, proc: subprocess.Popen[bytes] | None = None) -> float:
    if checkpoint_dir.exists():
        shutil.rmtree(checkpoint_dir)
    checkpoint_dir.mkdir(parents=True, exist_ok=True)
    log_path = checkpoint_dir / "dump.log"
    t0 = time.perf_counter()
    res = subprocess.run(
        [
            "criu",
            "dump",
            "--unprivileged",
            "-t",
            str(pid),
            "-D",
            str(checkpoint_dir),
            "--file-locks",
            "--tcp-close",
            "-o",
            str(log_path),
            "-v2",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 1)
    if res.returncode != 0:
        log_tail = log_path.read_text(encoding="utf-8", errors="replace")[-1200:] if log_path.exists() else ""
        raise RuntimeError(f"criu dump failed (rc={res.returncode}): {res.stderr.strip()}\n{log_tail}")
    if proc is not None:
        try:
            proc.wait(timeout=5.0)
        except subprocess.TimeoutExpired:
            pass
    else:
        try:
            os.waitpid(pid, 0)
        except ChildProcessError:
            pass
    return elapsed_ms


def criu_restore(checkpoint_dir: pathlib.Path, *, monotonic_offset_sec: int = 0) -> float:
    log_path = checkpoint_dir / "restore.log"
    criu_cmd = [
        "criu",
        "restore",
        "--unprivileged",
        "-D",
        str(checkpoint_dir),
        "--file-locks",
        "--tcp-close",
        "-d",
        "-o",
        str(log_path),
        "-v2",
    ]
    if monotonic_offset_sec != 0:
        full_cmd = [
            "unshare",
            "-T",
            "--monotonic",
            str(monotonic_offset_sec),
            "--boottime",
            str(monotonic_offset_sec),
            "--",
            *criu_cmd,
        ]
    else:
        full_cmd = criu_cmd
    t0 = time.perf_counter()
    res = subprocess.run(full_cmd, capture_output=True, text=True, check=False)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 1)
    if res.returncode != 0:
        log_tail = log_path.read_text(encoding="utf-8", errors="replace")[-1200:] if log_path.exists() else ""
        raise RuntimeError(f"criu restore failed (rc={res.returncode}): {res.stderr.strip()}\n{log_tail}")
    return elapsed_ms


# ---------------------------------------------------------------------------
# Protocol-Aware Wake-on-Join Proxy
# ---------------------------------------------------------------------------


def _forward_bidirectional(
    sock_a: socket.socket,
    sock_b: socket.socket,
    *,
    timeout: float = DEFAULT_SPLICE_TIMEOUT_S,
    stop_event: threading.Event | None = None,
) -> None:
    """Forwards TCP bytes asynchronously in user space between client and backend sockets."""
    sock_a.setblocking(False)
    sock_b.setblocking(False)
    pair = {sock_a: sock_b, sock_b: sock_a}
    last_io = time.monotonic()
    try:
        while True:
            if stop_event is not None and stop_event.is_set():
                return
            if time.monotonic() - last_io > timeout:
                return
            readable, _, exceptional = select.select([sock_a, sock_b], [], [sock_a, sock_b], 0.25)
            if exceptional:
                return
            for s in readable:
                try:
                    data = s.recv(65536)
                except BlockingIOError:
                    continue
                except OSError:
                    return
                if not data:
                    return
                last_io = time.monotonic()
                dst = pair[s]
                view = memoryview(data)
                sent = 0
                while sent < len(view):
                    if stop_event is not None and stop_event.is_set():
                        return
                    try:
                        n = dst.send(view[sent:])
                        if n <= 0:
                            return
                        sent += n
                    except BlockingIOError:
                        _, w, _ = select.select([], [dst], [], 0.25)
                        if not w:
                            if time.monotonic() - last_io > timeout:
                                return
                    except OSError:
                        return
    finally:
        for s in (sock_a, sock_b):
            try:
                s.close()
            except OSError:
                pass


class ProtocolAwareWakeProxy:
    """Protocol-aware Minecraft TCP Wake-on-Join proxy.

    - Serves cached SLP (`next_state=1`) and legacy `0xFE` pings at 0.0 MiB RAM without waking.
    - Drops non-Minecraft / HTTP / scanner probes without waking.
    - Wakes backend only on Login (`next_state=2`) or Transfer (`next_state=3`), replaying
      buffered handshake/login bytes and forwarding traffic asynchronously.
    - Fail-closed (`S-004`): sends a valid Minecraft Login Disconnect (`0x00`) packet if wake
      or backend connect fails before any backend bytes reach the client.
    """

    def __init__(
        self,
        listen_host: str,
        listen_port: int,
        backend_host: str,
        backend_port: int,
        *,
        is_awake_fn: Callable[[], bool],
        wake_fn: Callable[[], dict[str, Any]],
        get_cached_slp_fn: Callable[[], dict[str, Any]],
        probe_timeout_s: float = DEFAULT_PROBE_TIMEOUT_S,
        connect_timeout_s: float = DEFAULT_CONNECT_TIMEOUT_S,
        splice_timeout_s: float = DEFAULT_SPLICE_TIMEOUT_S,
        sleep_motd_suffix: str = "",
    ) -> None:
        self.listen_host = listen_host
        self.listen_port = int(listen_port)
        self.backend_host = backend_host
        self.backend_port = int(backend_port)
        self.is_awake_fn = is_awake_fn
        self.wake_fn = wake_fn
        self.get_cached_slp_fn = get_cached_slp_fn
        self.probe_timeout_s = probe_timeout_s
        self.connect_timeout_s = connect_timeout_s
        self.splice_timeout_s = splice_timeout_s
        self.sleep_motd_suffix = sleep_motd_suffix

        self._srv_sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._workers: list[threading.Thread] = []
        self._stop_event = threading.Event()
        self._wake_lock = threading.Lock()
        self._state_lock = threading.Lock()
        self._active_connections = 0
        self._last_activity_mono = time.monotonic()
        self.stats = ProxyStats()

    @property
    def active_connections(self) -> int:
        with self._state_lock:
            return self._active_connections

    @property
    def last_activity_mono(self) -> float:
        with self._state_lock:
            return self._last_activity_mono

    def start(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.listen_host, self.listen_port))
        srv.listen(64)
        srv.settimeout(0.25)
        self._srv_sock = srv
        self._thread = threading.Thread(target=self._accept_loop, daemon=True, name="goldleaf-wake-accept")
        self._thread.start()

    def _read_initial_handshake(self, client: socket.socket) -> tuple[HandshakeInfo, bytes]:
        buf = bytearray()
        deadline = time.monotonic() + self.probe_timeout_s
        while time.monotonic() < deadline:
            remaining = deadline - time.monotonic()
            client.settimeout(max(0.05, remaining))
            try:
                chunk = client.recv(min(2048, MAX_HANDSHAKE_BUFFER_BYTES - len(buf)))
            except socket.timeout as exc:
                raise ProtocolRejectionError("Timed out reading initial Minecraft handshake") from exc
            if not chunk:
                raise ProtocolRejectionError("Client disconnected before completing handshake")
            buf.extend(chunk)
            info = parse_minecraft_handshake(buf)
            if info is not None:
                return info, bytes(buf)
            if len(buf) >= MAX_HANDSHAKE_BUFFER_BYTES:
                raise ProtocolRejectionError("Initial handshake exceeded 8 KiB cap")
        raise ProtocolRejectionError("Handshake deadline exceeded")

    def _connect_backend_with_retry(self, timeout_s: float) -> socket.socket:
        deadline = time.monotonic() + timeout_s
        last_err: Exception | None = None
        while time.monotonic() < deadline:
            if self._stop_event.is_set():
                raise RuntimeError("Proxy stopping during backend connect")
            try:
                sock = socket.create_connection((self.backend_host, self.backend_port), timeout=1.0)
                try:
                    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                except OSError:
                    pass
                return sock
            except OSError as exc:
                last_err = exc
                time.sleep(0.01)
        raise RuntimeError(f"Backend {self.backend_host}:{self.backend_port} did not accept TCP within {timeout_s:.1f}s: {last_err}")

    def _handle_client(self, client: socket.socket, peer: Any) -> None:
        counted_active = False
        try:
            try:
                client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            try:
                info, initial_buf = self._read_initial_handshake(client)
            except (ProtocolRejectionError, OSError):
                with self._state_lock:
                    self.stats.rejected_probes += 1
                try:
                    client.close()
                except OSError:
                    pass
                return

            # Status / Legacy SLP path: NEVER wake if server is sleeping!
            if info.kind in ("status", "legacy_slp") and not self.is_awake_fn():
                cached = normalize_cached_slp(
                    self.get_cached_slp_fn(),
                    sleep_motd_suffix=self.sleep_motd_suffix,
                )
                with self._state_lock:
                    self.stats.slp_cache_hits += 1
                try:
                    if info.kind == "legacy_slp":
                        client.settimeout(self.probe_timeout_s)
                        client.sendall(build_legacy_slp_reply(cached))
                    else:
                        serve_cached_slp_session(
                            client,
                            initial_buf,
                            info.consumed_bytes,
                            cached,
                            timeout_s=self.probe_timeout_s,
                        )
                finally:
                    try:
                        client.close()
                    except OSError:
                        pass
                return

            # Live passthrough (status while awake) or Login/Transfer wake path
            is_login = info.kind in ("login", "transfer")
            with self._state_lock:
                self._active_connections += 1
                self._last_activity_mono = time.monotonic()
                counted_active = True

            t_accept = time.perf_counter()
            wake_info: dict[str, Any] = {"already_awake": True}
            try:
                if is_login and not self.is_awake_fn():
                    with self._wake_lock:
                        wake_info = self.wake_fn()
                    with self._state_lock:
                        if not wake_info.get("already_awake", False):
                            self.stats.login_wakes += 1
                t_woke = time.perf_counter()
                backend = self._connect_backend_with_retry(self.connect_timeout_s)
                t_connected = time.perf_counter()
                backend.settimeout(self.probe_timeout_s)
                backend.sendall(initial_buf)
            except Exception as exc:
                with self._state_lock:
                    if is_login:
                        self.stats.wake_failures += 1
                print(f"[goldleaf-wake] fail-closed error for {peer} ({info.kind}): {exc}", file=sys.stderr, flush=True)
                if is_login:
                    try:
                        client.settimeout(2.0)
                        client.sendall(build_login_disconnect_packet(f"Server failed to wake: {exc}"))
                    except OSError:
                        pass
                try:
                    client.close()
                except OSError:
                    pass
                return

            with self._state_lock:
                self.stats.forwarded_sessions += 1
                if is_login:
                    self.stats.last_wake_metrics = {
                        "wake_fn_ms": round((t_woke - t_accept) * 1000.0, 1),
                        "backend_connect_ms": round((t_connected - t_accept) * 1000.0, 1),
                        "peer": str(peer[0]) if isinstance(peer, tuple) and peer else str(peer),
                        "kind": info.kind,
                        **wake_info,
                    }

            _forward_bidirectional(
                client,
                backend,
                timeout=self.splice_timeout_s,
                stop_event=self._stop_event,
            )
        finally:
            if counted_active:
                with self._state_lock:
                    self._active_connections = max(0, self._active_connections - 1)
                    self._last_activity_mono = time.monotonic()

    def _accept_loop(self) -> None:
        assert self._srv_sock is not None
        try:
            while not self._stop_event.is_set():
                try:
                    client, peer = self._srv_sock.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                worker = threading.Thread(target=self._handle_client, args=(client, peer), daemon=True)
                worker.start()
                self._workers = [w for w in self._workers if w.is_alive()] + [worker]
        finally:
            try:
                self._srv_sock.close()
            except OSError:
                pass

    def stop(self, timeout: float = 5.0) -> None:
        self._stop_event.set()
        if self._srv_sock is not None:
            try:
                self._srv_sock.close()
            except OSError:
                pass
        if self._thread is not None:
            self._thread.join(timeout=timeout)
        for worker in list(self._workers):
            worker.join(timeout=1.0)


# ---------------------------------------------------------------------------
# Tier 1 (Leyden AOT) & Tier 2 (CRIU) Server Controllers
# ---------------------------------------------------------------------------


class BaseWakeController:
    def __init__(
        self,
        *,
        workdir: pathlib.Path,
        port: int,
        rcon_port: int,
        rcon_password: str,
        slp_cache_path: pathlib.Path,
        pre_hibernate_rcon: list[str],
        post_wake_rcon: list[str],
        pre_hibernate_cmd: str | None,
        post_wake_cmd: str | None,
    ) -> None:
        self.workdir = workdir
        self.port = int(port)
        self.rcon_port = int(rcon_port)
        self.rcon_password = rcon_password
        self.slp_cache_path = slp_cache_path
        self.pre_hibernate_rcon = list(pre_hibernate_rcon)
        self.post_wake_rcon = list(post_wake_rcon)
        self.pre_hibernate_cmd = pre_hibernate_cmd
        self.post_wake_cmd = post_wake_cmd
        self._lock = threading.Lock()
        self._slp_lock = threading.Lock()
        self._cached_slp: dict[str, Any] = self._load_persisted_slp()
        self.state = "stopped"
        self.wake_count = 0
        self.hibernate_count = 0

    def _load_persisted_slp(self) -> dict[str, Any]:
        if self.slp_cache_path.is_file():
            try:
                data = json.loads(self.slp_cache_path.read_text(encoding="utf-8"))
                if isinstance(data, dict) and "version" in data:
                    return data
            except (OSError, ValueError):
                pass
        return default_fallback_slp()

    def get_cached_slp(self) -> dict[str, Any]:
        with self._slp_lock:
            return copy.deepcopy(self._cached_slp)

    def refresh_slp_cache(self) -> dict[str, Any] | None:
        try:
            slp = minecraft_slp_probe("127.0.0.1", self.port, timeout=3.0)
        except Exception:
            return None
        with self._slp_lock:
            self._cached_slp = slp
        try:
            self.slp_cache_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.slp_cache_path.with_suffix(".tmp")
            tmp.write_text(json.dumps(slp, indent=2), encoding="utf-8")
            tmp.replace(self.slp_cache_path)
        except OSError:
            pass
        return slp

    def is_awake(self) -> bool:
        return self.state == "running"

    def _run_pre_hibernate_sequence(self, *, run_gc_command: bool) -> tuple[bool, str, dict[str, Any]]:
        info: dict[str, Any] = {}
        try:
            with RconClient("127.0.0.1", self.rcon_port, self.rcon_password, timeout=5.0) as rc:
                online = parse_online_player_count(rc.cmd("list"))
                if online is None or online > 0:
                    return False, f"players_online={online}", info
                self.refresh_slp_cache()
                rc.cmd("save-all flush")
                if run_gc_command:
                    prep_out = strip_formatting(rc.cmd("goldleaf hibernate prepare")).strip()
                    info["goldleaf_prepare"] = prep_out
                    if "PREPARE ok=false" in prep_out:
                        return False, f"goldleaf_prepare_rejected:{prep_out}", info
                for user_cmd in self.pre_hibernate_rcon:
                    if user_cmd.strip():
                        rc.cmd(user_cmd.strip())
        except Exception as exc:
            return False, f"rcon_error={exc}", info
        ok_hook, hook_msg = run_hook_command(self.pre_hibernate_cmd, label="pre-hibernate-cmd")
        if not ok_hook:
            info["pre_hibernate_cmd_warning"] = hook_msg
        return True, "ok", info

    def _run_post_wake_sequence(self) -> dict[str, Any]:
        info: dict[str, Any] = {}
        ok_hook, hook_msg = run_hook_command(self.post_wake_cmd, label="post-wake-cmd")
        if not ok_hook:
            info["post_wake_cmd_warning"] = hook_msg
        try:
            cmds = ["goldleaf hibernate resume", *self.post_wake_rcon]
            results = run_rcon_commands(self.rcon_port, self.rcon_password, cmds, timeout_s=5.0)
            if results:
                info["goldleaf_resume"] = results[0][1]
        except Exception as exc:
            info["post_wake_rcon_warning"] = str(exc)
        return info


class AotProcessController(BaseWakeController):
    """Tier 1 cross-platform controller: Leyden AOT fast boot (~2.2 s) + clean /stop to 0 MiB."""

    def __init__(
        self,
        *,
        cmd: list[str],
        env: dict[str, str],
        log_path: pathlib.Path,
        boot_timeout_s: float = 120.0,
        **kwargs: Any,
    ) -> None:
        super().__init__(**kwargs)
        self.cmd = cmd
        self.env = env
        self.log_path = log_path
        self.boot_timeout_s = boot_timeout_s
        self.proc: subprocess.Popen[bytes] | None = None
        self._log_file: Any = None

    def start_initial(self) -> dict[str, Any]:
        with self._lock:
            return self._spawn_locked(initial=True)

    def _spawn_locked(self, *, initial: bool) -> dict[str, Any]:
        if self.state == "running" and self.proc is not None and self.proc.poll() is None:
            return {"already_awake": True, "backend": "aot", "boot_ms": 0.0}
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        if self._log_file is not None:
            try:
                self._log_file.close()
            except OSError:
                pass
        self._log_file = self.log_path.open("wb")
        self.proc = subprocess.Popen(
            self.cmd,
            cwd=str(self.workdir),
            env=self.env,
            stdin=subprocess.DEVNULL,
            stdout=self._log_file,
            stderr=self._log_file,
            start_new_session=True,
        )
        wall_ms, done_s = wait_for_server_done(self.log_path, self.proc, timeout_s=self.boot_timeout_s)
        wait_for_tcp_open("127.0.0.1", self.port, timeout_s=10.0)
        self.state = "running"
        self.refresh_slp_cache()
        post_info = self._run_post_wake_sequence() if not initial else {}
        if not initial:
            self.wake_count += 1
        return {
            "already_awake": False,
            "backend": "aot",
            "boot_ms": wall_ms,
            "done_s": done_s,
            "rss_mib": read_rss_mib(self.proc.pid),
            "wake_count": self.wake_count,
            **post_info,
        }

    def ensure_awake(self) -> dict[str, Any]:
        with self._lock:
            return self._spawn_locked(initial=False)

    def hibernate(self, *, verify_zero_players: bool = True) -> dict[str, Any]:
        with self._lock:
            if self.state != "running" or self.proc is None:
                return {"skipped": True, "reason": f"state={self.state}"}
            rss_before = read_rss_mib(self.proc.pid)
            if verify_zero_players:
                ok, reason, prep_info = self._run_pre_hibernate_sequence(run_gc_command=False)
                if not ok:
                    return {"skipped": True, "reason": reason, **prep_info}
            else:
                self.refresh_slp_cache()
                prep_info = {}
            t0 = time.perf_counter()
            stopped = stop_server_via_rcon_or_signal(
                self.proc.pid,
                self.rcon_port,
                self.rcon_password,
                proc=self.proc,
            )
            stop_ms = round((time.perf_counter() - t0) * 1000.0, 1)
            pid = self.proc.pid
            self.proc = None
            self.state = "hibernated"
            self.hibernate_count += 1
            return {
                "skipped": False,
                "backend": "aot",
                "stop_ms": stop_ms,
                "clean_stop": stopped,
                "rss_before_mib": rss_before,
                "resting_rss_mib": read_rss_mib(pid),
                **prep_info,
            }

    def shutdown(self) -> bool:
        with self._lock:
            if self.state in ("stopped", "hibernated") and self.proc is None:
                self.state = "stopped"
                return True
            if self.proc is None:
                self.state = "stopped"
                return True
            stopped = stop_server_via_rcon_or_signal(
                self.proc.pid,
                self.rcon_port,
                self.rcon_password,
                proc=self.proc,
            )
            self.proc = None
            self.state = "stopped"
            if self._log_file is not None:
                try:
                    self._log_file.close()
                except OSError:
                    pass
                self._log_file = None
            return stopped


class CriuHibernationController(BaseWakeController):
    """Tier 2 Linux controller: CRIU checkpoint/restore (<600 ms) with pre-dump shrink & AOT fallback."""

    def __init__(
        self,
        *,
        cmd: list[str],
        env: dict[str, str],
        log_path: pathlib.Path,
        checkpoint_dir: pathlib.Path,
        shrink_settle_s: float = 0.5,
        boot_timeout_s: float = 120.0,
        fallback_to_aot: bool = True,
        **kwargs: Any,
    ) -> None:
        super().__init__(**kwargs)
        self.cmd = cmd
        self.env = env
        self.log_path = log_path
        self.checkpoint_dir = checkpoint_dir
        self.shrink_settle_s = max(0.0, float(shrink_settle_s))
        self.boot_timeout_s = boot_timeout_s
        self.fallback_to_aot = fallback_to_aot
        self.jpid: int = 0
        self.proc: subprocess.Popen[bytes] | None = None
        self._log_file: Any = None
        self.mono_at_dump = 0.0
        self.cumulative_offset_sec = 0

    def start_initial(self) -> dict[str, Any]:
        with self._lock:
            return self._cold_boot_locked()

    def _cold_boot_locked(self) -> dict[str, Any]:
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        if self._log_file is not None:
            try:
                self._log_file.close()
            except OSError:
                pass
        self._log_file = self.log_path.open("wb")
        self.proc = subprocess.Popen(
            self.cmd,
            cwd=str(self.workdir),
            env=self.env,
            stdin=subprocess.DEVNULL,
            stdout=self._log_file,
            stderr=self._log_file,
            start_new_session=True,
        )
        self.jpid = self.proc.pid
        wall_ms, done_s = wait_for_server_done(self.log_path, self.proc, timeout_s=self.boot_timeout_s)
        wait_for_tcp_open("127.0.0.1", self.port, timeout_s=10.0)
        self.state = "running"
        self.cumulative_offset_sec = 0
        self.refresh_slp_cache()
        return {
            "already_awake": False,
            "backend": "criu_cold_boot",
            "boot_ms": wall_ms,
            "done_s": done_s,
            "rss_mib": read_rss_mib(self.jpid),
        }

    def hibernate(self, *, verify_zero_players: bool = True) -> dict[str, Any]:
        with self._lock:
            if self.state != "running" or self.jpid <= 0:
                return {"skipped": True, "reason": f"state={self.state}"}
            rss_before_shrink = read_rss_mib(self.jpid)
            if verify_zero_players:
                ok, reason, prep_info = self._run_pre_hibernate_sequence(run_gc_command=True)
                if not ok:
                    return {"skipped": True, "reason": reason, **prep_info}
            else:
                self.refresh_slp_cache()
                ok, _reason, prep_info = self._run_pre_hibernate_sequence(run_gc_command=True)
                if not ok:
                    prep_info = {}
            if self.shrink_settle_s > 0:
                time.sleep(self.shrink_settle_s)
            rss_after_shrink = read_rss_mib(self.jpid)
            self.mono_at_dump = time.clock_gettime(time.CLOCK_MONOTONIC)
            dump_ms = criu_dump(self.jpid, self.checkpoint_dir, proc=self.proc)
            self.proc = None
            alive = is_process_alive(self.jpid)
            resting_rss = read_rss_mib(self.jpid)
            img_mib = dir_size_mib(self.checkpoint_dir)
            self.state = "hibernated"
            self.hibernate_count += 1
            return {
                "skipped": False,
                "backend": "criu",
                "dump_ms": dump_ms,
                "rss_before_shrink_mib": rss_before_shrink,
                "rss_after_shrink_mib": rss_after_shrink,
                "shrink_delta_mib": round(rss_before_shrink - rss_after_shrink, 1),
                "image_mib": img_mib,
                "alive_after_dump": alive,
                "resting_rss_mib": resting_rss,
                **prep_info,
            }

    def ensure_awake(self) -> dict[str, Any]:
        with self._lock:
            if self.state == "running":
                return {
                    "already_awake": True,
                    "backend": "criu",
                    "criu_restore_ms": 0.0,
                    "timens_monotonic_offset_sec": self.cumulative_offset_sec,
                }
            if self.state != "hibernated":
                raise RuntimeError(f"Cannot wake server in state={self.state!r}")
            offset = compute_timens_offset_sec(
                self.mono_at_dump,
                time.clock_gettime(time.CLOCK_MONOTONIC),
                prior_offset_sec=self.cumulative_offset_sec,
            )
            try:
                criu_ms = criu_restore(self.checkpoint_dir, monotonic_offset_sec=offset)
                self.cumulative_offset_sec = offset
                self.state = "running"
                self.wake_count += 1
                post_info = self._run_post_wake_sequence()
                return {
                    "already_awake": False,
                    "backend": "criu",
                    "criu_restore_ms": criu_ms,
                    "timens_monotonic_offset_sec": offset,
                    "wake_count": self.wake_count,
                    **post_info,
                }
            except Exception as exc:
                if not self.fallback_to_aot:
                    raise
                print(
                    f"[goldleaf-wake] WARN: CRIU restore failed ({exc}); failing closed to fresh Tier 1 AOT cold boot",
                    file=sys.stderr,
                    flush=True,
                )
                if self.checkpoint_dir.exists():
                    shutil.rmtree(self.checkpoint_dir, ignore_errors=True)
                boot_info = self._cold_boot_locked()
                self.wake_count += 1
                post_info = self._run_post_wake_sequence()
                boot_info["fallback_reason"] = str(exc)[:200]
                boot_info["wake_count"] = self.wake_count
                boot_info.update(post_info)
                return boot_info

    def shutdown(self) -> bool:
        with self._lock:
            if self.state == "stopped":
                return True
            if self.state == "hibernated":
                offset = compute_timens_offset_sec(
                    self.mono_at_dump,
                    time.clock_gettime(time.CLOCK_MONOTONIC),
                    prior_offset_sec=self.cumulative_offset_sec,
                )
                try:
                    criu_restore(self.checkpoint_dir, monotonic_offset_sec=offset)
                    self.cumulative_offset_sec = offset
                    self.state = "running"
                except Exception:
                    self.state = "stopped"
                    return True
            self.state = "stopping"
            stopped = stop_server_via_rcon_or_signal(
                self.jpid,
                self.rcon_port,
                self.rcon_password,
                proc=self.proc,
            )
            self.proc = None
            self.state = "stopped"
            if self._log_file is not None:
                try:
                    self._log_file.close()
                except OSError:
                    pass
                self._log_file = None
            return stopped


# ---------------------------------------------------------------------------
# LSHD v1 Loopback Storage-Daemon Probing & 0x1D Standby Beacons (ADR-042/043)
# ---------------------------------------------------------------------------


def _build_crc32c_table() -> tuple[int, ...]:
    table: list[int] = []
    for i in range(256):
        crc = i
        for _ in range(8):
            if crc & 1:
                crc = (crc >> 1) ^ 0x82F63B78
            else:
                crc >>= 1
        table.append(crc & 0xFFFFFFFF)
    return tuple(table)


_CRC32C_TABLE: tuple[int, ...] = _build_crc32c_table()


def crc32c(data: bytes | bytearray | memoryview) -> int:
    """Computes Castagnoli CRC-32C (0x82F63B78), matching java.util.zip.CRC32C."""
    if not data:
        return 0
    crc = 0xFFFFFFFF
    table = _CRC32C_TABLE
    for b in data:
        crc = table[(crc ^ b) & 0xFF] ^ (crc >> 8)
    return (crc ^ 0xFFFFFFFF) & 0xFFFFFFFF


def _encode_java_utf(value: str) -> bytes:
    if "\x00" in value:
        raise ValueError("LSHD UTF string must not contain NUL bytes")
    raw = value.encode("utf-8")
    if len(raw) > 0xFFFF:
        raise ValueError(f"LSHD UTF string exceeds 65535 bytes: {len(raw)}")
    return struct.pack(">H", len(raw)) + raw


def _decode_java_utf(buf: bytes, offset: int) -> tuple[str, int]:
    if offset + 2 > len(buf):
        raise ValueError("Truncated LSHD UTF length prefix")
    length = struct.unpack_from(">H", buf, offset)[0]
    offset += 2
    end = offset + length
    if end > len(buf):
        raise ValueError(f"Truncated LSHD UTF payload: need {length} bytes, have {len(buf) - offset}")
    try:
        return buf[offset:end].decode("utf-8"), end
    except UnicodeDecodeError as exc:
        raise ValueError(f"Invalid UTF-8 in LSHD string: {exc}") from exc


def _compute_lshd_hmac_tag(header: bytes, body_bytes: bytes, cluster_secret: str) -> bytes:
    if not cluster_secret:
        return b"\x00" * LSHD_AUTH_HMAC_TAG_BYTES
    mac = hmac.new(cluster_secret.encode("utf-8"), digestmod=hashlib.sha256)
    mac.update(header)
    mac.update(body_bytes)
    return mac.digest()[:LSHD_AUTH_HMAC_TAG_BYTES]


def wrap_lshd_authenticated_envelope(
    frame_type: int,
    body_bytes: bytes,
    cluster_secret: str,
) -> bytes:
    """Wraps body_bytes in the 30-byte LSHD v1 A.1.1 CRC-32C + HMAC-SHA256 envelope."""
    if not (0 <= frame_type <= 0xFF):
        raise ValueError(f"Invalid LSHD frame_type: {frame_type}")
    max_body = LSHD_MAX_UDP_DATAGRAM_BYTES - LSHD_ENVELOPE_HEADER_BYTES
    if not body_bytes or len(body_bytes) > max_body:
        raise ValueError(f"Invalid LSHD A.1.1 body length: {len(body_bytes)}")
    header = struct.pack(">IBB", LSHD_MAGIC, LSHD_VERSION, frame_type)
    body_crc = crc32c(body_bytes)
    tag = _compute_lshd_hmac_tag(header, body_bytes, cluster_secret)
    return header + struct.pack(">I", body_crc) + tag + struct.pack(">I", len(body_bytes)) + body_bytes


def unwrap_lshd_authenticated_envelope(
    frame_bytes: bytes,
    expected_frame_type: int,
    cluster_secret: str,
) -> bytes:
    """Verifies LSHD v1 A.1.1 header, CRC-32C, and constant-time HMAC-SHA256 fail-closed (S-004)."""
    if len(frame_bytes) < LSHD_ENVELOPE_HEADER_BYTES + 1:
        raise ValueError(f"Truncated LSHD A.1.1 frame: {len(frame_bytes)} bytes")
    magic, version, frame_type = struct.unpack_from(">IBB", frame_bytes, 0)
    if magic != LSHD_MAGIC:
        raise ValueError(f"Invalid LSHD magic: 0x{magic:08x}")
    if version != LSHD_VERSION:
        raise ValueError(f"Unsupported LSHD version: {version}")
    if frame_type != expected_frame_type:
        raise ValueError(
            f"Unexpected LSHD frame type: expected 0x{expected_frame_type:02x}, got 0x{frame_type:02x}"
        )
    expected_crc = struct.unpack_from(">I", frame_bytes, 6)[0]
    received_tag = frame_bytes[10 : 10 + LSHD_AUTH_HMAC_TAG_BYTES]
    body_len = struct.unpack_from(">I", frame_bytes, 26)[0]
    max_body = LSHD_MAX_UDP_DATAGRAM_BYTES - LSHD_ENVELOPE_HEADER_BYTES
    if body_len <= 0 or body_len > max_body:
        raise ValueError(f"Invalid LSHD A.1.1 body length: {body_len}")
    if len(frame_bytes) != LSHD_ENVELOPE_HEADER_BYTES + body_len:
        raise ValueError(
            f"LSHD A.1.1 frame length mismatch: expected {LSHD_ENVELOPE_HEADER_BYTES + body_len}, got {len(frame_bytes)}"
        )
    body_bytes = frame_bytes[LSHD_ENVELOPE_HEADER_BYTES:]
    actual_crc = crc32c(body_bytes)
    if actual_crc != expected_crc:
        raise ValueError(f"LSHD A.1.1 CRC-32C mismatch: expected 0x{expected_crc:08x}, got 0x{actual_crc:08x}")
    expected_tag = _compute_lshd_hmac_tag(frame_bytes[:6], body_bytes, cluster_secret)
    if not hmac.compare_digest(expected_tag, received_tag):
        raise ValueError("LSHD A.1.1 HMAC-SHA256 authentication failed (S-004)")
    return body_bytes


def storage_state_name(state: int) -> str:
    return {
        STORAGE_STATE_NONE: "NONE",
        STORAGE_STATE_ONLINE: "STORAGE_ONLINE",
        STORAGE_STATE_DEGRADED: "STORAGE_DEGRADED",
        STORAGE_STATE_OFFLINE: "STORAGE_OFFLINE",
    }.get(state, f"UNKNOWN({state})")


@dataclass(frozen=True)
class StorageDaemonHealthSnapshot:
    node_id: str
    storage_state: int
    wal_disk_bytes: int
    warm_region_count: int
    ec_fragment_count: int
    storage_port: int
    reachable: bool
    error: str | None = None

    @property
    def is_online(self) -> bool:
        return self.reachable and self.storage_state == STORAGE_STATE_ONLINE

    def to_dict(self) -> dict[str, Any]:
        return {
            "node_id": self.node_id,
            "storage_state": self.storage_state,
            "storage_state_name": storage_state_name(self.storage_state),
            "online": self.is_online,
            "reachable": self.reachable,
            "wal_disk_bytes": self.wal_disk_bytes,
            "warm_region_count": self.warm_region_count,
            "ec_fragment_count": self.ec_fragment_count,
            "storage_port": self.storage_port,
            "error": self.error,
        }


def _validate_node_id(label: str, value: str, max_len: int = 64) -> str:
    if not value or not value.strip() or len(value) > max_len:
        raise ValueError(f"{label} must be 1..{max_len} non-blank chars")
    return value


def encode_history_health_request(
    *,
    origin_node_id: str,
    target_node_id: str,
    frame_seq: int,
    timestamp_ms: int,
    cluster_secret: str,
    request_id: uuid.UUID | None = None,
) -> tuple[uuid.UUID, bytes]:
    """Encodes an authenticated 0x27 HQ_OP_HEALTH request matching DaemonHistoryWireCodec byte-for-byte."""
    _validate_node_id("origin_node_id", origin_node_id)
    _validate_node_id("target_node_id", target_node_id)
    if frame_seq <= 0:
        raise ValueError(f"frame_seq must be > 0, got {frame_seq}")
    req_id = request_id if request_id is not None else uuid.uuid4()
    body = b"".join(
        (
            struct.pack(">BB", HISTORY_RPC_WIRE_VERSION, HQ_OP_HEALTH),
            req_id.bytes,
            _encode_java_utf(origin_node_id),
            _encode_java_utf(target_node_id),
            struct.pack(
                ">qqHHBII",
                frame_seq,
                timestamp_ms,
                0,  # chunkIndex
                1,  # chunkCount
                HISTORY_STATUS_OK,
                0,  # reassembledCrc32c of empty payload
                0,  # payloadLen
            ),
        )
    )
    return req_id, wrap_lshd_authenticated_envelope(FRAME_HISTORY_QUERY_RPC, body, cluster_secret)


def decode_history_health_response(
    frame_bytes: bytes,
    *,
    expected_request_id: uuid.UUID,
    expected_target_node_id: str,
    cluster_secret: str,
    clock_skew_max_ms: int = DEFAULT_LSHD_CLOCK_SKEW_MAX_MS,
    now_ms: int | None = None,
) -> StorageDaemonHealthSnapshot:
    """Decodes and validates a 0x27 HQ_OP_HEALTH_RESP frame fail-closed (S-004)."""
    body = unwrap_lshd_authenticated_envelope(frame_bytes, FRAME_HISTORY_QUERY_RPC, cluster_secret)
    if len(body) < 18:
        raise ValueError("Truncated 0x27 HQ_OP_HEALTH_RESP header")
    wire_version, op = struct.unpack_from(">BB", body, 0)
    if wire_version != HISTORY_RPC_WIRE_VERSION:
        raise ValueError(f"Unsupported History RPC wireVersion: {wire_version}")
    if op != HQ_OP_HEALTH_RESP:
        raise ValueError(f"Unexpected History RPC op: expected 0x{HQ_OP_HEALTH_RESP:02x}, got 0x{op:02x}")
    resp_req_id = uuid.UUID(bytes=body[2:18])
    if resp_req_id != expected_request_id:
        raise ValueError(f"HQ_OP_HEALTH_RESP requestId mismatch: {resp_req_id} != {expected_request_id}")
    offset = 18
    origin_node_id, offset = _decode_java_utf(body, offset)
    target_node_id, offset = _decode_java_utf(body, offset)
    _validate_node_id("origin_node_id", origin_node_id)
    _validate_node_id("target_node_id", target_node_id)
    if target_node_id != expected_target_node_id:
        raise ValueError(f"HQ_OP_HEALTH_RESP targetNodeId mismatch: {target_node_id!r} != {expected_target_node_id!r}")
    if offset + 29 > len(body):
        raise ValueError("Truncated 0x27 HQ_OP_HEALTH_RESP metadata")
    frame_seq, ts_ms, chunk_idx, chunk_cnt, status, reassembled_crc, payload_len = struct.unpack_from(
        ">qqHHBII", body, offset
    )
    offset += 29
    if frame_seq <= 0:
        raise ValueError(f"Invalid HQ_OP_HEALTH_RESP frameSeq: {frame_seq}")
    if clock_skew_max_ms > 0:
        ref_ms = int(time.time() * 1000) if now_ms is None else now_ms
        if abs(ref_ms - ts_ms) > clock_skew_max_ms:
            raise ValueError(f"HQ_OP_HEALTH_RESP clock skew exceeds {clock_skew_max_ms} ms")
    if chunk_idx != 0 or chunk_cnt != 1:
        raise ValueError(f"Unexpected HQ_OP_HEALTH_RESP fragmentation: {chunk_idx}/{chunk_cnt}")
    if offset + payload_len != len(body):
        raise ValueError(
            f"HQ_OP_HEALTH_RESP payload length mismatch: declared {payload_len}, remaining {len(body) - offset}"
        )
    payload = body[offset : offset + payload_len]
    if crc32c(payload) != reassembled_crc:
        raise ValueError("HQ_OP_HEALTH_RESP reassembled CRC-32C mismatch (S-004)")
    if status != HISTORY_STATUS_OK:
        raise ValueError(f"HQ_OP_HEALTH failed with status=0x{status:02x}")

    p_off = 0
    daemon_node_id, p_off = _decode_java_utf(payload, p_off)
    _validate_node_id("daemon_node_id", daemon_node_id)
    if p_off + 21 != len(payload):
        raise ValueError(
            f"Invalid HQ_OP_HEALTH payload size: expected {p_off + 21}, got {len(payload)} (S-004)"
        )
    storage_state, wal_disk_bytes, warm_regions, ec_fragments, storage_port = struct.unpack_from(
        ">Bqiii", payload, p_off
    )
    if storage_state < STORAGE_STATE_ONLINE or storage_state > STORAGE_STATE_OFFLINE:
        raise ValueError(f"Invalid storage_state in HQ_OP_HEALTH_RESP: {storage_state}")
    if wal_disk_bytes < 0 or warm_regions < 0 or ec_fragments < 0:
        raise ValueError("Negative telemetry counters in HQ_OP_HEALTH_RESP (S-004)")
    if not (1024 <= storage_port <= 65535):
        raise ValueError(f"Invalid storage_port in HQ_OP_HEALTH_RESP: {storage_port}")
    return StorageDaemonHealthSnapshot(
        node_id=daemon_node_id,
        storage_state=storage_state,
        wal_disk_bytes=wal_disk_bytes,
        warm_region_count=warm_regions,
        ec_fragment_count=ec_fragments,
        storage_port=storage_port,
        reachable=True,
        error=None,
    )


class StorageDaemonLoopbackProber:
    """Authenticated loopback Unix-domain-socket health prober for :GoldLeaf:storage-daemon (ADR-043 §4.2)."""

    def __init__(
        self,
        *,
        socket_path: pathlib.Path,
        target_node_id: str,
        cluster_secret: str,
        origin_node_id: str | None = None,
        timeout_s: float = DEFAULT_STORAGE_DAEMON_TIMEOUT_S,
        clock_skew_max_ms: int = DEFAULT_LSHD_CLOCK_SKEW_MAX_MS,
    ) -> None:
        self.socket_path = pathlib.Path(socket_path)
        self.target_node_id = _validate_node_id("target_node_id", target_node_id)
        if not cluster_secret:
            raise ValueError("cluster_secret must not be blank for loopback storage-daemon probing (S-004)")
        self.cluster_secret = cluster_secret
        raw_origin = origin_node_id if origin_node_id else f"{self.target_node_id}-wake"
        if len(raw_origin) > 64:
            raw_origin = raw_origin[:64]
        self.origin_node_id = _validate_node_id("origin_node_id", raw_origin)
        if timeout_s <= 0.0:
            raise ValueError(f"timeout_s must be > 0, got {timeout_s}")
        if clock_skew_max_ms <= 0:
            raise ValueError(f"clock_skew_max_ms must be > 0, got {clock_skew_max_ms}")
        self.timeout_s = float(timeout_s)
        self.clock_skew_max_ms = int(clock_skew_max_ms)
        self._lock = threading.Lock()
        self._frame_seq = 0
        self._last_error_logged: str | None = None
        self._last_snapshot: StorageDaemonHealthSnapshot | None = None

    def _next_frame_seq(self, now_ms: int) -> int:
        with self._lock:
            self._frame_seq = max(self._frame_seq + 1, now_ms)
            return self._frame_seq

    @property
    def last_snapshot(self) -> StorageDaemonHealthSnapshot | None:
        with self._lock:
            return self._last_snapshot

    def probe_strict(self, *, now_ms: int | None = None) -> StorageDaemonHealthSnapshot:
        """Executes a single authenticated HQ_OP_HEALTH roundtrip over AF_UNIX, raising on any fault."""
        if not hasattr(socket, "AF_UNIX"):
            raise OSError("AF_UNIX loopback sockets are unavailable on this platform")
        ts_ms = int(time.time() * 1000) if now_ms is None else int(now_ms)
        seq = self._next_frame_seq(ts_ms)
        req_id, req_frame = encode_history_health_request(
            origin_node_id=self.origin_node_id,
            target_node_id=self.target_node_id,
            frame_seq=seq,
            timestamp_ms=ts_ms,
            cluster_secret=self.cluster_secret,
        )
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            sock.settimeout(self.timeout_s)
            sock.connect(str(self.socket_path))
            sock.sendall(struct.pack(">I", len(req_frame)) + req_frame)
            len_prefix = read_exact(sock, 4)
            resp_len = struct.unpack(">I", len_prefix)[0]
            if resp_len <= 0 or resp_len > LSHD_MAX_UDP_DATAGRAM_BYTES:
                raise ValueError(f"Invalid IPC response length: {resp_len} (S-004)")
            resp_frame = read_exact(sock, resp_len)
        finally:
            try:
                sock.close()
            except OSError:
                pass
        snap = decode_history_health_response(
            resp_frame,
            expected_request_id=req_id,
            expected_target_node_id=self.origin_node_id,
            cluster_secret=self.cluster_secret,
            clock_skew_max_ms=self.clock_skew_max_ms,
            now_ms=int(time.time() * 1000) if now_ms is None else int(now_ms),
        )
        with self._lock:
            self._last_error_logged = None
            self._last_snapshot = snap
        return snap

    def probe(self, *, now_ms: int | None = None) -> StorageDaemonHealthSnapshot:
        """Probes the local storage daemon fail-closed, returning STORAGE_OFFLINE on any error (S-004)."""
        try:
            return self.probe_strict(now_ms=now_ms)
        except Exception as exc:
            err_msg = f"{type(exc).__name__}: {exc}"
            with self._lock:
                should_log = err_msg != self._last_error_logged
                self._last_error_logged = err_msg
                snap = StorageDaemonHealthSnapshot(
                    node_id=self.target_node_id,
                    storage_state=STORAGE_STATE_OFFLINE,
                    wal_disk_bytes=0,
                    warm_region_count=0,
                    ec_fragment_count=0,
                    storage_port=0,
                    reachable=False,
                    error=err_msg,
                )
                self._last_snapshot = snap
            if should_log:
                print(
                    f"[goldleaf-wake] WARN (S-004): storage-daemon probe failed on {self.socket_path}: {err_msg}",
                    file=sys.stderr,
                    flush=True,
                )
            return snap


def compute_standby_node_flags(
    *,
    storage_daemon_state: int = STORAGE_STATE_NONE,
    peer_only_storage: bool = False,
    extra_flags: int = 0,
) -> int:
    """Computes 0x1D standby beacon nodeFlags per goldleaf-ADR-042 §3.1 & ADR-043 §4.2."""
    if storage_daemon_state < STORAGE_STATE_NONE or storage_daemon_state > STORAGE_STATE_OFFLINE:
        raise ValueError(f"storage_daemon_state out of range [0, 3]: {storage_daemon_state}")
    flags = (extra_flags & 0xFF) | NODE_FLAG_HIBERNATED
    if peer_only_storage:
        flags |= NODE_FLAG_PEER_ONLY_STORAGE
    if storage_daemon_state == STORAGE_STATE_ONLINE:
        flags |= NODE_FLAG_STORAGE_DAEMON_ONLINE
    else:
        flags &= ~NODE_FLAG_STORAGE_DAEMON_ONLINE
    return flags & 0xFF


def encode_shard_heartbeat_load(
    *,
    node_id: str,
    locale_group: str,
    mc_host: str,
    mc_port: int,
    lshd_host: str,
    lshd_port: int,
    membership_epoch: int,
    frame_seq: int,
    node_flags: int,
    timestamp_ms: int,
    cluster_secret: str,
    mspt_mean_micros: int = 0,
    mspt_p95_micros: int = 0,
    active_players: int = 0,
    local_regions_owned: int = 0,
    nvme_free_mb: int = 0,
    capacity_weight_milli: int = 1000,
    soft_player_cap: int = 100,
    mspt_soft_ceiling_micros: int = 40_000,
    server_group: str = "default",
    include_telemetry_tlv: bool = True,
    max_section_players: int = 0,
    max_section_mspt_micros: int = 0,
    active_section_count: int = 0,
    heap_used_pct: int = 0,
    storage_daemon_state: int = STORAGE_STATE_NONE,
) -> bytes:
    """Encodes an authenticated 0x1D ShardHeartbeatLoad frame matching QuicksilverLshdCodec + ADR-042 §3.2 TLV."""
    _validate_node_id("node_id", node_id, 64)
    _validate_node_id("locale_group", locale_group, 32)
    if not (1 <= mc_port <= 65535) or not (1 <= lshd_port <= 65535):
        raise ValueError("0x1D mc_port and lshd_port must be in [1, 65535]")
    if membership_epoch < 0 or frame_seq <= 0:
        raise ValueError("0x1D membership_epoch must be >= 0 and frame_seq must be > 0")
    if (
        mspt_mean_micros < 0
        or mspt_p95_micros < 0
        or active_players < 0
        or local_regions_owned < 0
        or nvme_free_mb < 0
    ):
        raise ValueError("0x1D load metrics must not be negative")
    if not (250 <= capacity_weight_milli <= 16_000):
        raise ValueError(f"0x1D capacity_weight_milli out of [250, 16000]: {capacity_weight_milli}")
    if soft_player_cap <= 0 or mspt_soft_ceiling_micros <= 0:
        raise ValueError("0x1D soft_player_cap and mspt_soft_ceiling_micros must be > 0")
    if len(server_group) > 32:
        raise ValueError("0x1D server_group exceeds 32 chars")
    if not (0 <= node_flags <= 0xFF):
        raise ValueError(f"0x1D node_flags out of [0, 255]: {node_flags}")

    parts = [
        _encode_java_utf(node_id),
        _encode_java_utf(locale_group.lower()),
        _encode_java_utf(mc_host),
        struct.pack(">H", mc_port),
        _encode_java_utf(lshd_host),
        struct.pack(">H", lshd_port),
        struct.pack(
            ">qqiiiiqiiiBq",
            membership_epoch,
            frame_seq,
            mspt_mean_micros,
            mspt_p95_micros,
            active_players,
            local_regions_owned,
            nvme_free_mb,
            capacity_weight_milli,
            soft_player_cap,
            mspt_soft_ceiling_micros,
            node_flags & 0xFF,
            timestamp_ms,
        ),
    ]
    if include_telemetry_tlv:
        if max_section_players < 0 or max_section_mspt_micros < 0:
            raise ValueError("0x1D TLV section metrics must be >= 0")
        if not (0 <= active_section_count <= 0xFFFF):
            raise ValueError("0x1D TLV active_section_count out of [0, 65535]")
        if not (0 <= heap_used_pct <= 100):
            raise ValueError("0x1D TLV heap_used_pct out of [0, 100]")
        if not (STORAGE_STATE_NONE <= storage_daemon_state <= STORAGE_STATE_OFFLINE):
            raise ValueError(f"0x1D TLV storage_daemon_state out of [0, 3]: {storage_daemon_state}")
        # ADR-042 §3.2: always emit serverGroup before the 0xE1 TLV trailer.
        parts.append(_encode_java_utf(server_group))
        parts.append(
            struct.pack(
                ">BBHiiHBB",
                HEARTBEAT_TLV_MAGIC,
                HEARTBEAT_TLV_VERSION_V1,
                HEARTBEAT_TLV_V1_PAYLOAD_LEN,
                max_section_players,
                max_section_mspt_micros,
                active_section_count,
                heap_used_pct,
                storage_daemon_state,
            )
        )
    elif server_group != "default":
        parts.append(_encode_java_utf(server_group))

    return wrap_lshd_authenticated_envelope(FRAME_SHARD_HEARTBEAT_LOAD, b"".join(parts), cluster_secret)


def decode_shard_heartbeat_load(frame_bytes: bytes, cluster_secret: str) -> dict[str, Any]:
    """Decodes an authenticated 0x1D ShardHeartbeatLoad frame (legacy or ADR-042 §3.2 v1 TLV) fail-closed."""
    body = unwrap_lshd_authenticated_envelope(frame_bytes, FRAME_SHARD_HEARTBEAT_LOAD, cluster_secret)
    off = 0
    node_id, off = _decode_java_utf(body, off)
    locale_group, off = _decode_java_utf(body, off)
    mc_host, off = _decode_java_utf(body, off)
    if off + 2 > len(body):
        raise ValueError("Truncated 0x1D mc_port")
    mc_port = struct.unpack_from(">H", body, off)[0]
    off += 2
    lshd_host, off = _decode_java_utf(body, off)
    if off + 2 + 61 > len(body):
        raise ValueError("Truncated 0x1D heartbeat body")
    lshd_port = struct.unpack_from(">H", body, off)[0]
    off += 2
    (
        membership_epoch,
        frame_seq,
        mspt_mean_micros,
        mspt_p95_micros,
        active_players,
        local_regions_owned,
        nvme_free_mb,
        capacity_weight_milli,
        soft_player_cap,
        mspt_soft_ceiling_micros,
        node_flags,
        timestamp_ms,
    ) = struct.unpack_from(">qqiiiiqiiiBq", body, off)
    off += 61

    _validate_node_id("node_id", node_id, 64)
    _validate_node_id("locale_group", locale_group, 32)
    if not (1 <= mc_port <= 65535) or not (1 <= lshd_port <= 65535):
        raise ValueError("Invalid 0x1D port (S-004)")
    if membership_epoch < 0 or frame_seq <= 0:
        raise ValueError("Invalid 0x1D membership_epoch/frame_seq (S-004)")
    if (
        mspt_mean_micros < 0
        or mspt_p95_micros < 0
        or active_players < 0
        or local_regions_owned < 0
        or nvme_free_mb < 0
    ):
        raise ValueError("Negative 0x1D load metric (S-004)")
    if not (250 <= capacity_weight_milli <= 16_000):
        raise ValueError(f"Invalid 0x1D capacity_weight_milli: {capacity_weight_milli} (S-004)")
    if soft_player_cap <= 0 or mspt_soft_ceiling_micros <= 0:
        raise ValueError("Invalid 0x1D saturation caps (S-004)")

    server_group = "default"
    has_tlv = False
    max_section_players = 0
    max_section_mspt_micros = 0
    active_section_count = 0
    heap_used_pct = 0
    storage_daemon_state = STORAGE_STATE_NONE
    if off < len(body):
        server_group, off = _decode_java_utf(body, off)
        if len(server_group) > 32:
            raise ValueError("Invalid 0x1D server_group > 32 chars (S-004)")
    if off < len(body):
        if off + 4 > len(body):
            raise ValueError("Truncated 0x1D TLV header (S-004)")
        tlv_magic, ext_ver, ext_len = struct.unpack_from(">BBH", body, off)
        off += 4
        if tlv_magic != HEARTBEAT_TLV_MAGIC:
            raise ValueError(f"Unexpected trailing bytes / bad TLV magic 0x{tlv_magic:02x} (S-004)")
        if ext_ver < HEARTBEAT_TLV_VERSION_V1 or ext_len < HEARTBEAT_TLV_V1_PAYLOAD_LEN:
            raise ValueError(f"Invalid 0x1D TLV version/len: v{ext_ver} len={ext_len}")
        if off + ext_len != len(body):
            raise ValueError(
                f"0x1D TLV length mismatch: declared {ext_len}, remaining {len(body) - off} (S-004)"
            )
        (
            max_section_players,
            max_section_mspt_micros,
            active_section_count,
            heap_used_pct,
            storage_daemon_state,
        ) = struct.unpack_from(">iiHBB", body, off)
        if (
            max_section_players < 0
            or max_section_mspt_micros < 0
            or storage_daemon_state > STORAGE_STATE_OFFLINE
            or heap_used_pct > 100
        ):
            raise ValueError("Invalid 0x1D TLV field values (S-004)")
        has_tlv = True

    return {
        "node_id": node_id,
        "locale_group": locale_group,
        "mc_host": mc_host,
        "mc_port": mc_port,
        "lshd_host": lshd_host,
        "lshd_port": lshd_port,
        "membership_epoch": membership_epoch,
        "frame_seq": frame_seq,
        "mspt_mean_micros": mspt_mean_micros,
        "mspt_p95_micros": mspt_p95_micros,
        "active_players": active_players,
        "local_regions_owned": local_regions_owned,
        "nvme_free_mb": nvme_free_mb,
        "capacity_weight_milli": capacity_weight_milli,
        "soft_player_cap": soft_player_cap,
        "mspt_soft_ceiling_micros": mspt_soft_ceiling_micros,
        "node_flags": node_flags,
        "timestamp_ms": timestamp_ms,
        "server_group": server_group,
        "has_tlv": has_tlv,
        "max_section_players": max_section_players,
        "max_section_mspt_micros": max_section_mspt_micros,
        "active_section_count": active_section_count,
        "heap_used_pct": heap_used_pct,
        "storage_daemon_state": storage_daemon_state,
    }


def parse_host_port(raw: str) -> tuple[str, int]:
    """Parses 'host:port' or '[ipv6]:port' fail-closed (S-004)."""
    spec = raw.strip()
    if not spec:
        raise ValueError("Seed endpoint must not be blank")
    if spec.startswith("["):
        close = spec.find("]")
        if close <= 1 or close + 2 > len(spec) or spec[close + 1] != ":":
            raise ValueError(f"Invalid IPv6 host:port endpoint: {raw!r}")
        host = spec[1:close].strip()
        port_s = spec[close + 2 :].strip()
    else:
        if ":" not in spec:
            raise ValueError(f"Expected host:port endpoint, got {raw!r}")
        host, port_s = spec.rsplit(":", 1)
        host = host.strip()
        port_s = port_s.strip()
    if not host:
        raise ValueError(f"Blank host in endpoint: {raw!r}")
    port = int(port_s)
    if not (1 <= port <= 65535):
        raise ValueError(f"Port out of range [1, 65535]: {port}")
    return host, port


def resolve_cluster_secret(cli_secret: str | None) -> str:
    if cli_secret is not None and cli_secret.strip():
        return cli_secret.strip()
    return os.environ.get("GOLDLEAF_CLUSTER_SECRET", "").strip()


class ElasticSeqStore:
    """Lock-serialized monotonic 0x1D frameSeq store (.goldleaf-elastic-seq under .goldleaf-elastic.lock, ELASTIC-07)."""

    def __init__(self, workdir: pathlib.Path) -> None:
        self.workdir = pathlib.Path(workdir)
        self.lock_path = self.workdir / ".goldleaf-elastic.lock"
        self.seq_path = self.workdir / ".goldleaf-elastic-seq"
        self._thread_lock = threading.Lock()
        self._last_seq = 0

    def next_seq(self, *, now_ms: int | None = None) -> int:
        ref_ms = int(time.time() * 1000) if now_ms is None else int(now_ms)
        self.workdir.mkdir(parents=True, exist_ok=True)
        with self._thread_lock:
            lock_fd = os.open(str(self.lock_path), os.O_CREAT | os.O_RDWR, 0o600)
            try:
                if fcntl is not None:
                    fcntl.flock(lock_fd, fcntl.LOCK_EX)
                persisted = 0
                if self.seq_path.is_file():
                    raw = self.seq_path.read_text(encoding="utf-8").strip()
                    if raw:
                        persisted = int(raw)
                next_val = max(persisted + 1, self._last_seq + 1, ref_ms, 1)
                tmp_path = self.workdir / f".goldleaf-elastic-seq.tmp.{os.getpid()}.{threading.get_ident()}"
                tmp_fd = os.open(str(tmp_path), os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600)
                try:
                    os.write(tmp_fd, f"{next_val}\n".encode("ascii"))
                    os.fsync(tmp_fd)
                finally:
                    os.close(tmp_fd)
                os.replace(tmp_path, self.seq_path)
                try:
                    dir_fd = os.open(str(self.workdir), os.O_RDONLY)
                    try:
                        os.fsync(dir_fd)
                    finally:
                        os.close(dir_fd)
                except OSError:
                    pass
                self._last_seq = next_val
                return next_val
            finally:
                try:
                    if fcntl is not None:
                        fcntl.flock(lock_fd, fcntl.LOCK_UN)
                finally:
                    os.close(lock_fd)


@dataclass(frozen=True)
class StandbyBeaconResult:
    frame_seq: int
    node_flags: int
    storage_daemon_state: int
    health: StorageDaemonHealthSnapshot | None
    frame_bytes: bytes
    sent_targets: int


class StandbyBeaconEmitter:
    """Ephemeral-port 0x1D standby beacon sender with live storage-daemon loopback probing (ADR-042 §4.4, ADR-043 §4.2)."""

    def __init__(
        self,
        *,
        workdir: pathlib.Path,
        node_id: str,
        locale_group: str,
        server_group: str,
        mc_host: str,
        mc_port: int,
        lshd_host: str,
        lshd_port: int,
        cluster_secret: str,
        quicksilver_seeds: list[tuple[str, int]],
        is_hibernated_fn: Callable[[], bool],
        prober: StorageDaemonLoopbackProber | None = None,
        interval_ms: int = DEFAULT_STANDBY_BEACON_INTERVAL_MS,
        peer_only_storage: bool = False,
        include_telemetry_tlv: bool = True,
        membership_epoch: int = 1,
    ) -> None:
        if not cluster_secret:
            raise ValueError("cluster_secret must not be blank when standby beacons are enabled (S-004)")
        if interval_ms < 250:
            raise ValueError(f"standby_beacon_interval_ms must be >= 250, got {interval_ms}")
        self.workdir = pathlib.Path(workdir)
        self.node_id = _validate_node_id("node_id", node_id, 64)
        self.locale_group = _validate_node_id("locale_group", locale_group, 32)
        self.server_group = server_group
        self.mc_host = mc_host
        self.mc_port = int(mc_port)
        self.lshd_host = lshd_host
        self.lshd_port = int(lshd_port)
        self.cluster_secret = cluster_secret
        self.quicksilver_seeds = list(quicksilver_seeds)
        self.is_hibernated_fn = is_hibernated_fn
        self.prober = prober
        self.interval_s = float(interval_ms) / 1000.0
        self.peer_only_storage = bool(peer_only_storage)
        self.include_telemetry_tlv = bool(include_telemetry_tlv)
        self.membership_epoch = int(membership_epoch)
        self.seq_store = ElasticSeqStore(self.workdir)

        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._beacons_sent = 0
        self._beacon_errors = 0
        self._last_frame_seq = 0
        self._last_node_flags = NODE_FLAG_HIBERNATED
        self._last_storage_state = STORAGE_STATE_NONE
        self._last_health: StorageDaemonHealthSnapshot | None = None

    def _ensure_ephemeral_socket(self) -> socket.socket:
        with self._lock:
            if self._sock is None:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.bind(("0.0.0.0", 0))
                self._sock = sock
            return self._sock

    @property
    def ephemeral_local_port(self) -> int:
        with self._lock:
            return self._sock.getsockname()[1] if self._sock is not None else 0

    def emit_once(self, *, now_ms: int | None = None) -> StandbyBeaconResult:
        """Probes storage-daemon (if configured) and sends one 0x1D standby beacon via ephemeral UDP."""
        ts_ms = int(time.time() * 1000) if now_ms is None else int(now_ms)
        health: StorageDaemonHealthSnapshot | None = None
        if self.prober is not None:
            health = self.prober.probe(now_ms=ts_ms)
            storage_state = health.storage_state if health.reachable else STORAGE_STATE_OFFLINE
        else:
            storage_state = STORAGE_STATE_NONE
        node_flags = compute_standby_node_flags(
            storage_daemon_state=storage_state,
            peer_only_storage=self.peer_only_storage,
        )
        try:
            nvme_free_mb = int(shutil.disk_usage(self.workdir).free // (1024 * 1024))
        except OSError:
            nvme_free_mb = 0
        frame_seq = self.seq_store.next_seq(now_ms=ts_ms)
        frame = encode_shard_heartbeat_load(
            node_id=self.node_id,
            locale_group=self.locale_group,
            mc_host=self.mc_host,
            mc_port=self.mc_port,
            lshd_host=self.lshd_host,
            lshd_port=self.lshd_port,
            membership_epoch=self.membership_epoch,
            frame_seq=frame_seq,
            node_flags=node_flags,
            timestamp_ms=ts_ms,
            cluster_secret=self.cluster_secret,
            nvme_free_mb=nvme_free_mb,
            server_group=self.server_group,
            include_telemetry_tlv=self.include_telemetry_tlv,
            storage_daemon_state=storage_state,
        )
        sent = 0
        if self.quicksilver_seeds:
            sock = self._ensure_ephemeral_socket()
            for host, port in self.quicksilver_seeds:
                try:
                    sock.sendto(frame, (host, port))
                    sent += 1
                except OSError as exc:
                    with self._lock:
                        self._beacon_errors += 1
                    print(
                        f"[goldleaf-wake] WARN (S-004): failed sending 0x1D standby beacon to {host}:{port}: {exc}",
                        file=sys.stderr,
                        flush=True,
                    )
        with self._lock:
            self._beacons_sent += sent
            self._last_frame_seq = frame_seq
            self._last_node_flags = node_flags
            self._last_storage_state = storage_state
            self._last_health = health
        return StandbyBeaconResult(
            frame_seq=frame_seq,
            node_flags=node_flags,
            storage_daemon_state=storage_state,
            health=health,
            frame_bytes=frame,
            sent_targets=sent,
        )

    def start(self) -> None:
        self._stop.clear()
        self._ensure_ephemeral_socket()
        self._thread = threading.Thread(target=self._loop, name="goldleaf-standby-beacon", daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop.is_set():
            try:
                if self.is_hibernated_fn():
                    self.emit_once()
            except Exception as exc:
                with self._lock:
                    self._beacon_errors += 1
                print(
                    f"[goldleaf-wake] WARN (S-004): standby beacon tick error: {exc}",
                    file=sys.stderr,
                    flush=True,
                )
            self._stop.wait(self.interval_s)

    def stop(self) -> None:
        self._stop.set()
        th = self._thread
        if th is not None:
            th.join(timeout=3.0)
            self._thread = None
        with self._lock:
            sock = self._sock
            self._sock = None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass

    def status_snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "enabled": True,
                "node_id": self.node_id,
                "beacons_sent": self._beacons_sent,
                "beacon_errors": self._beacon_errors,
                "last_frame_seq": self._last_frame_seq,
                "last_node_flags": self._last_node_flags,
                "storage_daemon_state": self._last_storage_state,
                "storage_daemon_state_name": storage_state_name(self._last_storage_state),
                "telemetry_tlv": self.include_telemetry_tlv,
                "ephemeral_udp_port": self._sock.getsockname()[1] if self._sock is not None else 0,
                "health": self._last_health.to_dict() if self._last_health is not None else None,
            }


# ---------------------------------------------------------------------------
# Main Runner Loop (Both Tier 1 Host-Direct & Tier 2 Pasta-Bridged)
# ---------------------------------------------------------------------------


def run_wake_server(args: argparse.Namespace, *, backend: str) -> int:
    if backend == "criu":
        subprocess.run(["ip", "link", "set", "lo", "up"], check=True)
        chk = subprocess.run(["criu", "check", "--unprivileged"], capture_output=True, text=True, check=False)
        if chk.returncode != 0:
            raise RuntimeError(f"criu check --unprivileged failed inside namespace: {chk.stdout} {chk.stderr}")

    jar = pathlib.Path(args.jar).resolve()
    launcher = pathlib.Path(args.launcher).resolve()
    if not jar.is_file():
        raise FileNotFoundError(f"GoldLeaf bundler JAR not found: {jar}")
    if not launcher.is_file():
        raise FileNotFoundError(f"goldleaf-launch.py not found: {launcher}")

    work_root = pathlib.Path(args.workdir).resolve() if args.workdir else pathlib.Path(tempfile.mkdtemp(prefix="goldleaf-wake-"))
    cleanup_root = args.workdir is None and not args.keep_workdir
    server_dir = work_root / "server"
    natives_dir = work_root / "natives"
    aot_dir = pathlib.Path(args.aot_dir).resolve() if args.aot_dir else (work_root / "aot")
    checkpoint_dir = work_root / "checkpoint-live"
    slp_cache_path = work_root / "slp-cache.json"
    coord_dir = pathlib.Path(args.coord_dir) if args.coord_dir else None
    shutdown_flag = (coord_dir / "shutdown.req") if coord_dir is not None else None
    ready_flag = (coord_dir / "ready.json") if coord_dir is not None else None

    internal_port = int(args.internal_port)
    rcon_port = int(args.rcon_port) if args.rcon_port is not None else internal_port + 1
    listen_port = int(args.listen_port) if backend == "aot" else (internal_port - 1)
    public_port = int(args.listen_port)
    lan_ip = args.resolved_lan_ip or detect_lan_ipv4() or "127.0.0.1"
    rcon_password = args.rcon_password

    stop_requested = threading.Event()

    def _on_signal(_signum: int, _frame: Any) -> None:
        stop_requested.set()

    signal.signal(signal.SIGTERM, _on_signal)
    signal.signal(signal.SIGINT, _on_signal)

    proxy: ProtocolAwareWakeProxy | None = None
    controller: BaseWakeController | None = None
    storage_prober: StorageDaemonLoopbackProber | None = None
    beacon_emitter: StandbyBeaconEmitter | None = None
    cluster_secret = resolve_cluster_secret(args.cluster_secret)
    quicksilver_seeds = [parse_host_port(s) for s in args.quicksilver_seed]
    shard_node_id = args.shard_node_id or socket.gethostname() or "shard-local"
    storage_node_id = args.storage_daemon_node_id or shard_node_id
    if args.storage_daemon_socket:
        storage_prober = StorageDaemonLoopbackProber(
            socket_path=pathlib.Path(args.storage_daemon_socket).expanduser().resolve(),
            target_node_id=storage_node_id,
            cluster_secret=cluster_secret,
            timeout_s=args.storage_daemon_timeout_s,
        )
    if quicksilver_seeds:
        if not cluster_secret:
            raise ValueError("cluster-secret / GOLDLEAF_CLUSTER_SECRET is required with --quicksilver-seed (S-004)")
        if int(args.standby_beacon_interval_ms) < 250:
            raise ValueError(f"standby-beacon-interval-ms must be >= 250, got {args.standby_beacon_interval_ms}")
        if not (1 <= int(args.lshd_port) <= 65535):
            raise ValueError(f"lshd-port must be in [1, 65535], got {args.lshd_port}")
        _validate_node_id("shard_node_id", shard_node_id, 64)
        _validate_node_id("locale_group", args.locale_group, 32)
        if len(args.server_group) > 32:
            raise ValueError("server_group exceeds 32 chars (S-004)")
    try:
        ensure_server_properties(
            server_dir,
            port=internal_port,
            rcon_port=rcon_port,
            rcon_password=rcon_password,
            criu_safe_transport=(backend == "criu"),
            motd=args.motd,
            online_mode=(False if args.offline_mode else None),
            whitelist=(False if args.no_whitelist else None),
        )

        # Unpack bundler & resolve launch command via goldleaf-launch.py
        env_ov, cmd = build_goldleaf_launch_cmd(
            launcher=launcher,
            jar=jar,
            workdir=server_dir,
            java_bin=args.java,
            max_ram=args.max_ram,
            aot_dir=None if args.no_aot else aot_dir,
            criu_mode=(backend == "criu"),
            natives_dir=natives_dir if backend == "criu" else None,
            train_aot_if_missing=(not args.no_aot and (backend == "aot" or args.train_aot)),
            g1_periodic_gc_ms=args.g1_periodic_gc_ms,
            extra_jvm_args=list(args.jvm_arg),
        )
        if backend == "criu":
            extract_jna_native(server_dir / "libraries", natives_dir)

        proc_env = {**os.environ, **env_ov}
        log_path = work_root / "server.out"

        if backend == "criu":
            controller = CriuHibernationController(
                cmd=cmd,
                env=proc_env,
                log_path=log_path,
                checkpoint_dir=checkpoint_dir,
                shrink_settle_s=args.shrink_settle_s,
                fallback_to_aot=(not args.no_aot_fallback),
                workdir=server_dir,
                port=internal_port,
                rcon_port=rcon_port,
                rcon_password=rcon_password,
                slp_cache_path=slp_cache_path,
                pre_hibernate_rcon=list(args.pre_hibernate_rcon),
                post_wake_rcon=list(args.post_wake_rcon),
                pre_hibernate_cmd=args.pre_hibernate_cmd,
                post_wake_cmd=args.post_wake_cmd,
            )
        else:
            controller = AotProcessController(
                cmd=cmd,
                env=proc_env,
                log_path=log_path,
                workdir=server_dir,
                port=internal_port,
                rcon_port=rcon_port,
                rcon_password=rcon_password,
                slp_cache_path=slp_cache_path,
                pre_hibernate_rcon=list(args.pre_hibernate_rcon),
                post_wake_rcon=list(args.post_wake_rcon),
                pre_hibernate_cmd=args.pre_hibernate_cmd,
                post_wake_cmd=args.post_wake_cmd,
            )

        print(f"[goldleaf-wake] Starting GoldLeaf (backend={backend}, workdir={work_root})...", flush=True)
        boot_info = controller.start_initial()
        print(
            f"[goldleaf-wake] Initial boot ready: wall={boot_info['boot_ms']} ms "
            f"(Done {boot_info['done_s']}s), rss={boot_info['rss_mib']} MiB",
            flush=True,
        )

        if args.start_hibernated:
            hib = controller.hibernate(verify_zero_players=False)
            if backend == "criu":
                print(
                    f"[goldleaf-wake] Pre-hibernated (CRIU): dump={hib['dump_ms']} ms, "
                    f"rss={hib['rss_before_shrink_mib']}->{hib['rss_after_shrink_mib']} MiB "
                    f"(shrink={hib['shrink_delta_mib']} MiB), img={hib['image_mib']} MiB, "
                    f"resting_ram={hib['resting_rss_mib']} MiB",
                    flush=True,
                )
            else:
                print(
                    f"[goldleaf-wake] Pre-hibernated (AOT): stop={hib['stop_ms']} ms, "
                    f"resting_ram={hib['resting_rss_mib']} MiB",
                    flush=True,
                )

        proxy = ProtocolAwareWakeProxy(
            listen_host=args.bind_addr if backend == "aot" else "0.0.0.0",
            listen_port=listen_port,
            backend_host="127.0.0.1",
            backend_port=internal_port,
            is_awake_fn=controller.is_awake,
            wake_fn=controller.ensure_awake,
            get_cached_slp_fn=controller.get_cached_slp,
            probe_timeout_s=args.probe_timeout_s,
            connect_timeout_s=args.connect_timeout_s,
            sleep_motd_suffix=args.sleep_motd_suffix,
        )
        proxy.start()

        if quicksilver_seeds:
            beacon_emitter = StandbyBeaconEmitter(
                workdir=work_root,
                node_id=shard_node_id,
                locale_group=args.locale_group,
                server_group=args.server_group,
                mc_host=lan_ip,
                mc_port=public_port,
                lshd_host=lan_ip,
                lshd_port=int(args.lshd_port),
                cluster_secret=cluster_secret,
                quicksilver_seeds=quicksilver_seeds,
                is_hibernated_fn=lambda: controller is not None and controller.state == "hibernated",
                prober=storage_prober,
                interval_ms=int(args.standby_beacon_interval_ms),
                peer_only_storage=bool(args.peer_only_storage),
                include_telemetry_tlv=bool(args.telemetry_tlv),
            )
            beacon_emitter.start()

        initial_storage_health = storage_prober.probe() if storage_prober is not None else None

        print("=" * 72, flush=True)
        print(f"GoldLeaf Wake-on-Join Server READY (backend={backend})", flush=True)
        print(f"  Connect address  : {lan_ip}:{public_port} (bind={args.bind_addr}:{public_port})", flush=True)
        if args.udp_port:
            print(f"  UDP ports        : {', '.join(args.udp_port)}", flush=True)
        if initial_storage_health is not None:
            print(
                f"  Storage daemon   : {storage_state_name(initial_storage_health.storage_state)} "
                f"(socket={args.storage_daemon_socket})",
                flush=True,
            )
        if beacon_emitter is not None:
            print(
                f"  Standby beacons  : 0x1D every {args.standby_beacon_interval_ms}ms "
                f"(ephemeral udp:{beacon_emitter.ephemeral_local_port}, seeds={len(quicksilver_seeds)}, "
                f"tlv={args.telemetry_tlv})",
                flush=True,
            )
        print(f"  State            : {controller.state} (resting RAM = 0.0 MiB when hibernated)", flush=True)
        print(f"  SLP cache        : active (status pings & scanners do NOT wake the JVM)", flush=True)
        print(f"  Idle hibernate   : {args.idle_hibernate_s}s after 0 players & 0 connections", flush=True)
        print(f"  Workdir          : {work_root}", flush=True)
        print("  Press Ctrl+C to cleanly shut down.", flush=True)
        print("=" * 72, flush=True)

        if ready_flag is not None:
            ready_flag.write_text(
                json.dumps(
                    {
                        "backend": backend,
                        "lan_ip": lan_ip,
                        "port": public_port,
                        "state": controller.state,
                        "boot_info": boot_info,
                        "storage_daemon": initial_storage_health.to_dict() if initial_storage_health is not None else None,
                        "standby_beacon": beacon_emitter.status_snapshot() if beacon_emitter is not None else None,
                    },
                    indent=2,
                ),
                encoding="utf-8",
            )

        last_stats_path = pathlib.Path(args.stats_file) if args.stats_file else None
        last_slp_refresh = time.monotonic()
        last_storage_probe = time.monotonic()
        storage_probe_interval_s = max(0.25, float(args.standby_beacon_interval_ms) / 1000.0)

        while not stop_requested.is_set():
            if shutdown_flag is not None and shutdown_flag.exists():
                stop_requested.set()
                break
            time.sleep(0.5)

            if (
                storage_prober is not None
                and beacon_emitter is None
                and (time.monotonic() - last_storage_probe) >= storage_probe_interval_s
            ):
                storage_prober.probe()
                last_storage_probe = time.monotonic()

            if last_stats_path is not None:
                try:
                    last_stats_path.write_text(
                        json.dumps(
                            {
                                "backend": backend,
                                "state": controller.state,
                                "wake_count": controller.wake_count,
                                "hibernate_count": controller.hibernate_count,
                                "slp_cache_hits": proxy.stats.slp_cache_hits,
                                "rejected_probes": proxy.stats.rejected_probes,
                                "login_wakes": proxy.stats.login_wakes,
                                "wake_failures": proxy.stats.wake_failures,
                                "forwarded_sessions": proxy.stats.forwarded_sessions,
                                "last_wake_metrics": proxy.stats.last_wake_metrics,
                                "storage_daemon": (
                                    storage_prober.last_snapshot.to_dict()
                                    if storage_prober is not None and storage_prober.last_snapshot is not None
                                    else None
                                ),
                                "standby_beacon": (
                                    beacon_emitter.status_snapshot() if beacon_emitter is not None else None
                                ),
                            },
                            indent=2,
                        ),
                        encoding="utf-8",
                    )
                except OSError:
                    pass

            if controller.is_awake() and (time.monotonic() - last_slp_refresh) >= 15.0:
                controller.refresh_slp_cache()
                last_slp_refresh = time.monotonic()

            if args.idle_hibernate_s > 0 and controller.is_awake():
                idle_s = time.monotonic() - proxy.last_activity_mono
                if proxy.active_connections == 0 and idle_s >= args.idle_hibernate_s:
                    res = controller.hibernate(verify_zero_players=True)
                    if not res.get("skipped"):
                        if backend == "criu":
                            print(
                                f"[goldleaf-wake] Auto-hibernated (CRIU) after {idle_s:.1f}s idle: "
                                f"dump={res['dump_ms']} ms, rss={res['rss_before_shrink_mib']}->{res['rss_after_shrink_mib']} MiB "
                                f"(shrink={res['shrink_delta_mib']} MiB), img={res['image_mib']} MiB, "
                                f"resting_ram={res['resting_rss_mib']} MiB",
                                flush=True,
                            )
                        else:
                            print(
                                f"[goldleaf-wake] Auto-hibernated (AOT) after {idle_s:.1f}s idle: "
                                f"stop={res['stop_ms']} ms, resting_ram={res['resting_rss_mib']} MiB",
                                flush=True,
                            )

        print("[goldleaf-wake] Shutdown requested; stopping GoldLeaf cleanly...", flush=True)
        clean = controller.shutdown()
        print(f"[goldleaf-wake] Shutdown complete (clean_stop={clean}).", flush=True)
        return 0 if clean else 1
    finally:
        if beacon_emitter is not None:
            beacon_emitter.stop()
        if proxy is not None:
            proxy.stop()
        if cleanup_root and work_root.exists():
            shutil.rmtree(work_root, ignore_errors=True)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    p = argparse.ArgumentParser(
        description="GoldLeaf Turnkey Two-Tier Zero-Idle Wake-on-Join & Hibernation Launcher."
    )
    p.add_argument("--jar", default=str(DEFAULT_GOLDLEAF_JAR), help="Path to GoldLeaf/Folia bundler JAR")
    p.add_argument("--launcher", default=str(DEFAULT_LAUNCHER), help="Path to goldleaf-launch.py")
    p.add_argument("--java", default=os.environ.get("JAVA_BIN", "java"), help="Path to JDK 25+ java binary")
    p.add_argument("--workdir", default=None, help="Persistent server & cache working directory")
    p.add_argument("--aot-dir", default=None, help="Directory for Leyden .aot cache (default: <workdir>/aot)")
    p.add_argument("--keep-workdir", action="store_true", help="Keep temporary workdir on exit")
    p.add_argument(
        "--backend",
        choices=("auto", "criu", "aot"),
        default="auto",
        help="Hibernation backend: auto (CRIU when available, else Leyden AOT), criu (Tier 2), or aot (Tier 1)",
    )
    p.add_argument("--listen-port", type=int, default=25565, help="Public Minecraft TCP port (default: 25565)")
    p.add_argument("--bind-addr", default="0.0.0.0", help="Host IPv4 bind address (default: 0.0.0.0)")
    p.add_argument(
        "--udp-port",
        action="append",
        default=[],
        help="Repeatable UDP port to forward in CRIU pasta mode (PORT or HOST:NS, e.g. 24454 or 19132)",
    )
    p.add_argument("--internal-port", type=int, default=25585, help="Internal GoldLeaf loopback port (default: 25585)")
    p.add_argument("--rcon-port", type=int, default=None, help="Internal RCON loopback port (default: internal_port + 1)")
    p.add_argument("--rcon-password", default="goldleafwake", help="Internal loopback RCON password")
    p.add_argument("--max-ram", default="2G", help="Max JVM heap size passed to goldleaf-launch.py (default: 2G)")
    p.add_argument("--jvm-arg", action="append", default=[], help="Extra JVM flag passed through to goldleaf-launch.py")
    p.add_argument("--no-aot", action="store_true", help="Disable Leyden AOT cache")
    p.add_argument("--train-aot", action="store_true", help="Force AOT training even in CRIU mode")
    p.add_argument("--no-aot-fallback", action="store_true", help="Disable CRIU->AOT cold-boot fallback on restore error")
    p.add_argument("--idle-hibernate-s", type=float, default=60.0, help="Idle seconds at 0 players before sleeping (0=disabled)")
    p.add_argument("--start-hibernated", action="store_true", help="Hibernate immediately after initial boot & SLP capture")
    p.add_argument("--shrink-settle-s", type=float, default=0.5, help="Seconds to let G1 uncommit after pre-dump prepare")
    p.add_argument("--g1-periodic-gc-ms", type=int, default=15000, help="G1 periodic GC uncommit interval in CRIU mode")
    p.add_argument("--probe-timeout-s", type=float, default=DEFAULT_PROBE_TIMEOUT_S, help="Handshake read timeout (s)")
    p.add_argument("--connect-timeout-s", type=float, default=DEFAULT_CONNECT_TIMEOUT_S, help="Backend wake+connect timeout (s)")
    p.add_argument("--motd", default=None, help="Override server.properties MOTD")
    p.add_argument("--sleep-motd-suffix", default="", help="Optional suffix appended to cached MOTD while sleeping")
    p.add_argument("--offline-mode", action="store_true", help="Set online-mode=false in server.properties")
    p.add_argument("--no-whitelist", action="store_true", help="Set white-list=false in server.properties")
    p.add_argument("--pre-hibernate-rcon", action="append", default=[], help="Repeatable RCON command before hibernate")
    p.add_argument("--post-wake-rcon", action="append", default=[], help="Repeatable RCON command after wake")
    p.add_argument("--pre-hibernate-cmd", default=None, help="Optional host/ns shell command before hibernate")
    p.add_argument("--post-wake-cmd", default=None, help="Optional host/ns shell command after wake")
    p.add_argument("--stats-file", default=None, help="Optional JSON path periodically updated with live wake/SLP stats")
    p.add_argument("--storage-daemon-socket", default=None, help="Loopback AF_UNIX socket path for :GoldLeaf:storage-daemon (.goldleaf-storage.sock)")
    p.add_argument("--storage-daemon-timeout-s", type=float, default=DEFAULT_STORAGE_DAEMON_TIMEOUT_S, help="Loopback storage-daemon health probe timeout (s)")
    p.add_argument("--storage-daemon-node-id", default=None, help="Target storage-daemon node-id (defaults to --shard-node-id)")
    p.add_argument("--shard-node-id", default=None, help="Shard nodeId advertised in 0x1D standby beacons")
    p.add_argument("--locale-group", default="default", help="Geo-locale group advertised in 0x1D standby beacons")
    p.add_argument("--server-group", default="default", help="Server group advertised in 0x1D standby beacons")
    p.add_argument("--lshd-port", type=int, default=25585, help="Shard LSHD UDP port advertised in 0x1D (never bound by wake supervisor)")
    p.add_argument("--quicksilver-seed", action="append", default=[], help="Repeatable Quicksilver LSHD UDP seed host:port for 0x1D standby beacons")
    p.add_argument("--cluster-secret", default=None, help="Shared LSHD A.1.1 cluster secret (defaults to GOLDLEAF_CLUSTER_SECRET env var)")
    p.add_argument("--standby-beacon-interval-ms", type=int, default=DEFAULT_STANDBY_BEACON_INTERVAL_MS, help="0x1D standby beacon interval in ms (default: 3000)")
    p.add_argument("--peer-only-storage", action="store_true", help="Set NODE_FLAG_PEER_ONLY_STORAGE on 0x1D standby beacons")
    p.add_argument(
        "--telemetry-tlv",
        action=argparse.BooleanOptionalAction,
        default=True,
        help="Include ADR-042 v1 0xE1 TLV trailer (storageDaemonState) on 0x1D standby beacons (default: enabled)",
    )
    p.add_argument("--probe-storage-daemon", action="store_true", help="Probe --storage-daemon-socket once, print JSON status, and exit")
    p.add_argument("--check-caps", action="store_true", help="Print host backend capabilities as JSON and exit")
    # Internal re-exec flags for Tier 2 pasta namespace wrapping
    p.add_argument("--inside-ns", action="store_true", help=argparse.SUPPRESS)
    p.add_argument("--resolved-backend", default=None, help=argparse.SUPPRESS)
    p.add_argument("--resolved-lan-ip", default=None, help=argparse.SUPPRESS)
    p.add_argument("--coord-dir", default=None, help=argparse.SUPPRESS)
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)

    if args.probe_storage_daemon:
        if not args.storage_daemon_socket:
            print(
                json.dumps(
                    {
                        "online": False,
                        "storage_state": STORAGE_STATE_NONE,
                        "storage_state_name": storage_state_name(STORAGE_STATE_NONE),
                        "error": "--storage-daemon-socket is required with --probe-storage-daemon",
                    },
                    indent=2,
                )
            )
            return 2
        secret = resolve_cluster_secret(args.cluster_secret)
        node_id = args.storage_daemon_node_id or args.shard_node_id or socket.gethostname() or "shard-local"
        try:
            prober = StorageDaemonLoopbackProber(
                socket_path=pathlib.Path(args.storage_daemon_socket).expanduser().resolve(),
                target_node_id=node_id,
                cluster_secret=secret,
                timeout_s=args.storage_daemon_timeout_s,
            )
        except ValueError as exc:
            print(
                json.dumps(
                    {
                        "online": False,
                        "storage_state": STORAGE_STATE_OFFLINE,
                        "storage_state_name": storage_state_name(STORAGE_STATE_OFFLINE),
                        "error": str(exc),
                    },
                    indent=2,
                )
            )
            return 2
        snap = prober.probe()
        flags = compute_standby_node_flags(
            storage_daemon_state=snap.storage_state if snap.reachable else STORAGE_STATE_OFFLINE,
            peer_only_storage=bool(args.peer_only_storage),
        )
        out = snap.to_dict()
        out["standby_node_flags"] = flags
        out["node_flag_storage_daemon_online"] = bool(flags & NODE_FLAG_STORAGE_DAEMON_ONLINE)
        print(json.dumps(out, indent=2))
        return 0 if snap.is_online else 2

    if args.check_caps:
        caps = probe_host_capabilities()
        try:
            chosen, reason = resolve_backend(args.backend, caps)
        except Exception as exc:
            chosen, reason = "unavailable", str(exc)
        print(
            json.dumps(
                {
                    "platform": caps.platform,
                    "is_linux": caps.is_linux,
                    "has_criu": caps.has_criu,
                    "has_pasta": caps.has_pasta,
                    "has_unshare": caps.has_unshare,
                    "unprivileged_criu_ok": caps.unprivileged_criu_ok,
                    "detail": caps.detail,
                    "resolved_backend": chosen,
                    "resolution_reason": reason,
                    "lan_ip": detect_lan_ipv4(),
                },
                indent=2,
            )
        )
        return 0 if chosen != "unavailable" else 2

    if args.inside_ns:
        return run_wake_server(args, backend=args.resolved_backend or "criu")

    caps = probe_host_capabilities()
    backend, reason = resolve_backend(args.backend, caps, require_pasta=True)
    print(f"[goldleaf-wake] Backend: {backend} ({reason})", flush=True)

    if backend == "aot":
        return run_wake_server(args, backend="aot")

    # Tier 2 (CRIU): re-exec inside rootless pasta + unshare mount/pid/ipc namespaces
    lan_ip = detect_lan_ipv4() or "127.0.0.1"
    proxy_port = int(args.internal_port) - 1
    tcp_spec = build_pasta_port_spec(int(args.listen_port), proxy_port, args.bind_addr)
    udp_specs: list[str] = []
    for raw_udp in args.udp_port:
        h_p, n_p = parse_udp_port_arg(raw_udp)
        udp_specs.append(build_pasta_port_spec(h_p, n_p, args.bind_addr))

    coord_tmp = tempfile.mkdtemp(prefix="goldleaf-wake-coord-")
    coord_dir = pathlib.Path(coord_tmp)
    try:
        inner_cmd = [
            sys.executable,
            str(pathlib.Path(__file__).resolve()),
            *(argv if argv is not None else sys.argv[1:]),
            "--inside-ns",
            "--resolved-backend",
            "criu",
            "--resolved-lan-ip",
            lan_ip,
            "--coord-dir",
            str(coord_dir),
        ]
        ns_cmd = build_pasta_namespace_cmd(
            tcp_port_spec=tcp_spec,
            udp_port_specs=udp_specs,
            inner_cmd=inner_cmd,
        )
        child = subprocess.Popen(ns_cmd)

        def _relay_shutdown(_signum: int, _frame: Any) -> None:
            try:
                (coord_dir / "shutdown.req").write_text("stop\n", encoding="utf-8")
            except OSError:
                pass

        signal.signal(signal.SIGTERM, _relay_shutdown)
        signal.signal(signal.SIGINT, _relay_shutdown)
        while True:
            rc = child.poll()
            if rc is not None:
                return rc
            time.sleep(0.1)
    finally:
        shutil.rmtree(coord_tmp, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
