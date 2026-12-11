from __future__ import annotations

import asyncio
import logging
import secrets
import time
from collections import deque
from dataclasses import dataclass, field
from typing import Deque, Dict, Optional, Tuple

logger = logging.getLogger("nexlink.relay")


class _RelayEndpointProtocol(asyncio.DatagramProtocol):
    def __init__(self, pair: "RelayPair", side: str) -> None:
        self.pair = pair
        self.side = side  # "provider" or "receiver"
        self.transport: Optional[asyncio.DatagramTransport] = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: Tuple[str, int]) -> None:
        self.pair.handle_packet(self.side, data, addr)

    def error_received(self, exc: Exception) -> None:
        logger.debug("UDP relay %s error: %s", self.side, exc)


class _UdpProbeProtocol(asyncio.DatagramProtocol):
    def __init__(self, probe: "UdpProbeSession") -> None:
        self.probe = probe
        self.transport: Optional[asyncio.DatagramTransport] = None

    def connection_made(self, transport: asyncio.BaseTransport) -> None:
        self.transport = transport  # type: ignore[assignment]

    def datagram_received(self, data: bytes, addr: Tuple[str, int]) -> None:
        expected = f"NEXLINK_PROBE:{self.probe.nonce}".encode("utf-8")
        if expected in data:
            self.probe.verified = True
            self.probe.observed_endpoint = f"{addr[0]}:{addr[1]}"
            if self.transport:
                reply = f"NEXLINK_PROBE_OK:{self.probe.nonce}".encode("utf-8")
                self.transport.sendto(reply, addr)


@dataclass
class UdpProbeSession:
    nonce: str
    port: int
    created_at: float = field(default_factory=time.time)
    verified: bool = False
    observed_endpoint: Optional[str] = None
    transport: Optional[asyncio.DatagramTransport] = field(default=None, repr=False)

    def close(self) -> None:
        if self.transport is not None:
            self.transport.close()
            self.transport = None


@dataclass
class RelayPair:
    session_code: str
    provider_port: int
    receiver_port: int
    provider_addr: Optional[Tuple[str, int]] = None
    receiver_addr: Optional[Tuple[str, int]] = None
    bytes_from_provider: int = 0
    bytes_from_receiver: int = 0
    _pending_for_provider: Deque[bytes] = field(default_factory=lambda: deque(maxlen=16))
    _pending_for_receiver: Deque[bytes] = field(default_factory=lambda: deque(maxlen=16))
    _provider_proto: Optional[_RelayEndpointProtocol] = field(default=None, repr=False)
    _receiver_proto: Optional[_RelayEndpointProtocol] = field(default=None, repr=False)

    def handle_packet(self, side: str, data: bytes, addr: Tuple[str, int]) -> None:
        if side == "provider":
            self.provider_addr = addr
            if self._pending_for_provider and self._provider_proto and self._provider_proto.transport:
                while self._pending_for_provider:
                    self._provider_proto.transport.sendto(self._pending_for_provider.popleft(), addr)
            self.bytes_from_provider += len(data)
            if len(data) > 0:
                if self.receiver_addr and self._receiver_proto and self._receiver_proto.transport:
                    self._receiver_proto.transport.sendto(data, self.receiver_addr)
                else:
                    self._pending_for_receiver.append(data)
        else:
            self.receiver_addr = addr
            if self._pending_for_receiver and self._receiver_proto and self._receiver_proto.transport:
                while self._pending_for_receiver:
                    self._receiver_proto.transport.sendto(self._pending_for_receiver.popleft(), addr)
            self.bytes_from_receiver += len(data)
            if len(data) > 0:
                if self.provider_addr and self._provider_proto and self._provider_proto.transport:
                    self._provider_proto.transport.sendto(data, self.provider_addr)
                else:
                    self._pending_for_provider.append(data)

    def close(self) -> None:
        if self._provider_proto and self._provider_proto.transport:
            self._provider_proto.transport.close()
        if self._receiver_proto and self._receiver_proto.transport:
            self._receiver_proto.transport.close()


class UdpRelayManager:
    """
    Allocates isolated UDP port pairs per session so unmodified WireGuard peers
    behind symmetric NAT / CGNAT can exchange encrypted packets through the relay,
    plus short-lived UDP firewall probe ports for live diagnostics.
    """

    def __init__(self, bind_host: str = "0.0.0.0", port_start: int = 41000, port_end: int = 41200) -> None:
        self.bind_host = bind_host
        self.port_start = port_start
        self.port_end = port_end
        self._pairs: Dict[str, RelayPair] = {}
        self._probes: Dict[str, UdpProbeSession] = {}
        self._used_ports: set[int] = set()

    async def allocate_pair(self, session_code: str) -> RelayPair:
        existing = self._pairs.get(session_code)
        if existing is not None:
            return existing

        loop = asyncio.get_running_loop()
        provider_port, p_transport, p_proto = await self._bind_next_port(loop, session_code, "provider")
        try:
            receiver_port, r_transport, r_proto = await self._bind_next_port(loop, session_code, "receiver")
        except Exception:
            p_transport.close()
            self._used_ports.discard(provider_port)
            raise

        pair = RelayPair(
            session_code=session_code,
            provider_port=provider_port,
            receiver_port=receiver_port,
            _provider_proto=p_proto,
            _receiver_proto=r_proto,
        )
        p_proto.pair = pair
        r_proto.pair = pair
        self._pairs[session_code] = pair
        logger.info(
            "Allocated UDP relay for session %s (provider_port=%d, receiver_port=%d)",
            session_code,
            provider_port,
            receiver_port,
        )
        return pair

    async def create_probe(self, ttl_seconds: float = 20.0) -> UdpProbeSession:
        self._cleanup_expired_probes()
        loop = asyncio.get_running_loop()
        nonce = secrets.token_hex(8)
        probe = UdpProbeSession(nonce=nonce, port=0)

        for port in range(self.port_start, self.port_end + 1):
            if port in self._used_ports:
                continue
            try:
                proto = _UdpProbeProtocol(probe)
                transport, _ = await loop.create_datagram_endpoint(
                    lambda p=proto: p,
                    local_addr=(self.bind_host, port),
                )
                probe.port = port
                probe.transport = transport  # type: ignore[assignment]
                self._used_ports.add(port)
                self._probes[nonce] = probe
                loop.call_later(ttl_seconds, self.release_probe, nonce)
                return probe
            except OSError:
                continue
        raise RuntimeError("No free UDP ports available for relay probe")

    def get_probe(self, nonce: str) -> Optional[UdpProbeSession]:
        return self._probes.get(nonce)

    def release_probe(self, nonce: str) -> None:
        probe = self._probes.pop(nonce, None)
        if probe is not None:
            probe.close()
            self._used_ports.discard(probe.port)

    def _cleanup_expired_probes(self) -> None:
        now = time.time()
        expired = [n for n, p in self._probes.items() if now - p.created_at > 25.0]
        for n in expired:
            self.release_probe(n)

    async def _bind_next_port(
        self,
        loop: asyncio.AbstractEventLoop,
        session_code: str,
        side: str,
    ) -> Tuple[int, asyncio.DatagramTransport, _RelayEndpointProtocol]:
        dummy_pair = RelayPair(session_code=session_code, provider_port=0, receiver_port=0)
        for port in range(self.port_start, self.port_end + 1):
            if port in self._used_ports:
                continue
            try:
                proto = _RelayEndpointProtocol(dummy_pair, side)
                transport, _ = await loop.create_datagram_endpoint(
                    lambda p=proto: p,
                    local_addr=(self.bind_host, port),
                )
                self._used_ports.add(port)
                return port, transport, proto  # type: ignore[return-value]
            except OSError:
                continue
        raise RuntimeError("No free UDP relay ports available in configured range")

    def release_pair(self, session_code: str) -> None:
        pair = self._pairs.pop(session_code, None)
        if pair is not None:
            pair.close()
            self._used_ports.discard(pair.provider_port)
            self._used_ports.discard(pair.receiver_port)
            logger.info("Released UDP relay for %s", session_code)

    def release_session_pairs(self, session_code: str) -> None:
        prefix = f"{session_code}:"
        keys = [k for k in self._pairs.keys() if k == session_code or k.startswith(prefix)]
        for k in keys:
            self.release_pair(k)

    def active_count(self) -> int:
        return len(self._pairs)
