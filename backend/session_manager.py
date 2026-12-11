from __future__ import annotations

import secrets
import time
from dataclasses import dataclass, field
from typing import Dict, List, Optional


ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


def generate_session_code(length: int = 6) -> str:
    return "".join(secrets.choice(ALPHABET) for _ in range(length))


@dataclass
class PendingRequest:
    request_id: str
    session_code: str
    receiver_client_id: str
    receiver_name: str
    receiver_platform: str
    receiver_wg_pubkey: str
    receiver_endpoint: Optional[str]
    reconnect_secret: str = field(default_factory=lambda: secrets.token_urlsafe(16))
    created_at: float = field(default_factory=time.time)


@dataclass
class ActivePeer:
    client_id: str
    device_name: str
    platform: str
    wg_pubkey: str
    endpoint: Optional[str]
    tunnel_ip: str
    tunnel_ipv6: str = "fd66::2/128"
    reconnect_secret: str = field(default_factory=lambda: secrets.token_urlsafe(16))
    connected_at: float = field(default_factory=time.time)


@dataclass
class ProviderSession:
    session_code: str
    provider_client_id: str
    device_name: str
    platform: str
    connection_type: str
    location_label: str
    wg_pubkey: str
    stun_endpoint: Optional[str]
    can_forward_packets: bool
    forwarding_mode: str
    bandwidth_limit_mbps: int
    ttl_seconds: int
    supports_ipv6: bool = False
    provider_reconnect_secret: str = field(default_factory=lambda: secrets.token_urlsafe(16))
    created_at: float = field(default_factory=time.time)
    expires_at: float = 0.0
    provider_tunnel_ip: str = "10.66.0.1/24"
    assigned_receiver_ip: str = "10.66.0.2/32"
    provider_tunnel_ipv6: str = "fd66::1"
    assigned_receiver_ipv6: str = "fd66::2/128"
    session_token: Optional[str] = None
    pending_requests: Dict[str, PendingRequest] = field(default_factory=dict)
    active_receivers: Dict[str, ActivePeer] = field(default_factory=dict)
    relay_provider_port: Optional[int] = None
    relay_receiver_port: Optional[int] = None

    def __post_init__(self) -> None:
        if self.expires_at == 0.0:
            self.expires_at = self.created_at + self.ttl_seconds

    @property
    def max_receivers(self) -> int:
        return 5 if self.forwarding_mode == "wireguard_l3" else 1

    @property
    def active_receiver(self) -> Optional[ActivePeer]:
        return next(iter(self.active_receivers.values()), None)

    @active_receiver.setter
    def active_receiver(self, peer: Optional[ActivePeer]) -> None:
        self.active_receivers.clear()
        if peer is not None:
            self.active_receivers[peer.client_id] = peer

    @property
    def is_busy(self) -> bool:
        return len(self.active_receivers) >= self.max_receivers

    def next_tunnel_addresses(self) -> Optional[tuple[str, str]]:
        used_ips = {peer.tunnel_ip for peer in self.active_receivers.values()}
        for octet in range(2, 2 + self.max_receivers):
            ip4 = f"10.66.0.{octet}/32"
            ip6 = f"fd66::{octet:x}/128"
            if ip4 not in used_ips:
                return ip4, ip6
        return None

    def is_expired(self, now: Optional[float] = None) -> bool:
        return (now or time.time()) >= self.expires_at

    def to_public_dict(self) -> dict:
        return {
            "session_code": self.session_code,
            "device_name": self.device_name,
            "platform": self.platform,
            "connection_type": self.connection_type,
            "location_label": self.location_label,
            "can_forward_packets": self.can_forward_packets,
            "forwarding_mode": self.forwarding_mode,
            "supports_ipv6": self.supports_ipv6,
            "bandwidth_limit_mbps": self.bandwidth_limit_mbps,
            "is_busy": self.is_busy,
            "active_receiver_count": len(self.active_receivers),
            "max_receivers": self.max_receivers,
            "expires_at": self.expires_at,
            "created_at": self.created_at,
        }


@dataclass
class SessionLookupResult:
    session: Optional[ProviderSession]
    status: str  # ok, unknown_code, expired_code, provider_disconnected, provider_unavailable, provider_busy
    reason: str


class SessionManager:
    """
    Lightweight in-memory temporary session registry for NEXLINK.
    Stores no persistent database records and never stores private WireGuard keys.
    """

    def __init__(self, default_ttl_seconds: int = 7200, tombstone_ttl_seconds: int = 86400) -> None:
        self.default_ttl_seconds = default_ttl_seconds
        self.tombstone_ttl_seconds = tombstone_ttl_seconds
        self.sessions: Dict[str, ProviderSession] = {}
        self.client_to_session: Dict[str, str] = {}
        self.ended_sessions: Dict[str, tuple[str, float]] = {}

    def _prune_tombstones(self, now: float) -> None:
        cutoff = now - self.tombstone_ttl_seconds
        stale = [code for code, (_, ended_at) in self.ended_sessions.items() if ended_at < cutoff]
        for code in stale:
            self.ended_sessions.pop(code, None)

    def purge_expired(self) -> List[str]:
        now = time.time()
        self._prune_tombstones(now)
        expired_codes = [code for code, sess in self.sessions.items() if sess.is_expired(now)]
        for code in expired_codes:
            self.remove_session(code, reason_status="expired_code")
        return expired_codes

    def register_provider(
        self,
        provider_client_id: str,
        device_name: str,
        platform: str,
        connection_type: str,
        location_label: str,
        wg_pubkey: str,
        stun_endpoint: Optional[str],
        can_forward_packets: bool = True,
        forwarding_mode: str = "wireguard_l3",
        supports_ipv6: bool = False,
        bandwidth_limit_mbps: int = 50,
        ttl_seconds: Optional[int] = None,
    ) -> ProviderSession:
        self.purge_expired()
        old_code = self.client_to_session.get(provider_client_id)
        if old_code and old_code in self.sessions:
            self.remove_session(old_code, reason_status="provider_disconnected")

        code = generate_session_code()
        while code in self.sessions or code in self.ended_sessions:
            code = generate_session_code()

        session = ProviderSession(
            session_code=code,
            provider_client_id=provider_client_id,
            device_name=device_name,
            platform=platform,
            connection_type=connection_type,
            location_label=location_label or "Remote Gateway",
            wg_pubkey=wg_pubkey,
            stun_endpoint=stun_endpoint,
            can_forward_packets=can_forward_packets,
            forwarding_mode=forwarding_mode,
            supports_ipv6=supports_ipv6,
            bandwidth_limit_mbps=max(1, min(bandwidth_limit_mbps, 500)),
            ttl_seconds=ttl_seconds or self.default_ttl_seconds,
        )
        self.sessions[code] = session
        self.client_to_session[provider_client_id] = code
        return session

    def resume_client(
        self,
        session_code: str,
        role: str,
        new_client_id: str,
        reconnect_secret: str,
    ) -> Optional[tuple[ProviderSession, str]]:
        """
        Rebinds a previously disconnected provider or receiver WebSocket client_id
        without tearing down active WireGuard relay allocations or pending requests.
        Returns (session, old_client_id) on success, or None if invalid.
        """
        sess = self.get_session(session_code)
        if sess is None or not reconnect_secret:
            return None

        if role == "provider":
            if not secrets.compare_digest(sess.provider_reconnect_secret, reconnect_secret):
                return None
            old_id = sess.provider_client_id
            self.client_to_session.pop(old_id, None)
            sess.provider_client_id = new_client_id
            self.client_to_session[new_client_id] = sess.session_code
            return sess, old_id

        if role == "receiver":
            for old_id, peer in list(sess.active_receivers.items()):
                if secrets.compare_digest(peer.reconnect_secret, reconnect_secret):
                    self.client_to_session.pop(old_id, None)
                    sess.active_receivers.pop(old_id, None)
                    peer.client_id = new_client_id
                    sess.active_receivers[new_client_id] = peer
                    self.client_to_session[new_client_id] = sess.session_code
                    return sess, old_id
            for req in sess.pending_requests.values():
                if secrets.compare_digest(req.reconnect_secret, reconnect_secret):
                    old_id = req.receiver_client_id
                    self.client_to_session.pop(old_id, None)
                    req.receiver_client_id = new_client_id
                    self.client_to_session[new_client_id] = sess.session_code
                    return sess, old_id
        return None

    def list_available_providers(self, is_provider_online=None) -> List[dict]:
        self.purge_expired()
        return [
            sess.to_public_dict()
            for sess in self.sessions.values()
            if not sess.is_busy and (is_provider_online is None or is_provider_online(sess.provider_client_id))
        ]

    def get_session(self, session_code: str) -> Optional[ProviderSession]:
        self.purge_expired()
        return self.sessions.get(session_code.strip().upper())

    def inspect_session(self, session_code: str, is_provider_online=None) -> SessionLookupResult:
        clean = (session_code or "").strip().upper()
        self.purge_expired()
        sess = self.sessions.get(clean)
        if sess is None:
            ended = self.ended_sessions.get(clean)
            if ended is not None:
                status, _ = ended
                if status == "expired_code":
                    return SessionLookupResult(
                        session=None,
                        status="expired_code",
                        reason="Session code has expired. Ask the provider to generate a new code.",
                    )
                return SessionLookupResult(
                    session=None,
                    status="provider_disconnected",
                    reason="Provider ended the session or disconnected.",
                )
            return SessionLookupResult(
                session=None,
                status="unknown_code",
                reason="Session code not found. Double-check the 6-character code or scan the QR again.",
            )

        if is_provider_online is not None and not is_provider_online(sess.provider_client_id):
            return SessionLookupResult(
                session=sess,
                status="provider_unavailable",
                reason="Provider is currently offline or unreachable.",
            )

        if sess.is_busy:
            return SessionLookupResult(
                session=sess,
                status="provider_busy",
                reason=f"Provider has reached max receivers ({sess.max_receivers}).",
            )

        return SessionLookupResult(session=sess, status="ok", reason="Session available")

    def clear_pending_requests_for_client(self, receiver_client_id: str) -> None:
        for sess in self.sessions.values():
            to_remove = [
                rid for rid, r in sess.pending_requests.items()
                if r.receiver_client_id == receiver_client_id
            ]
            for rid in to_remove:
                sess.pending_requests.pop(rid, None)

    def create_access_request(
        self,
        session_code: str,
        receiver_client_id: str,
        receiver_name: str,
        receiver_platform: str,
        receiver_wg_pubkey: str,
        receiver_endpoint: Optional[str],
    ) -> Optional[PendingRequest]:
        sess = self.get_session(session_code)
        if sess is None or sess.is_busy:
            return None

        self.clear_pending_requests_for_client(receiver_client_id)
        request_id = secrets.token_hex(6)
        req = PendingRequest(
            request_id=request_id,
            session_code=sess.session_code,
            receiver_client_id=receiver_client_id,
            receiver_name=receiver_name,
            receiver_platform=receiver_platform,
            receiver_wg_pubkey=receiver_wg_pubkey,
            receiver_endpoint=receiver_endpoint,
        )
        sess.pending_requests[request_id] = req
        self.client_to_session[receiver_client_id] = sess.session_code
        return req

    def pop_pending_request(self, session_code: str, request_id: str) -> Optional[PendingRequest]:
        sess = self.get_session(session_code)
        if sess is None:
            return None
        return sess.pending_requests.pop(request_id, None)

    def activate_receiver(self, session_code: str, req: PendingRequest) -> Optional[ProviderSession]:
        sess = self.get_session(session_code)
        if sess is None:
            return None
        addrs = sess.next_tunnel_addresses()
        if addrs is None:
            return None
        ip4, ip6 = addrs
        peer = ActivePeer(
            client_id=req.receiver_client_id,
            device_name=req.receiver_name,
            platform=req.receiver_platform,
            wg_pubkey=req.receiver_wg_pubkey,
            endpoint=req.receiver_endpoint,
            tunnel_ip=ip4,
            tunnel_ipv6=ip6,
            reconnect_secret=req.reconnect_secret,
        )
        sess.active_receivers[req.receiver_client_id] = peer
        self.client_to_session[req.receiver_client_id] = sess.session_code
        return sess

    def remove_session(
        self,
        session_code: str,
        reason_status: Optional[str] = "provider_disconnected",
    ) -> Optional[ProviderSession]:
        clean = session_code.strip().upper()
        sess = self.sessions.pop(clean, None)
        if sess:
            self.client_to_session.pop(sess.provider_client_id, None)
            for recv_id in sess.active_receivers:
                self.client_to_session.pop(recv_id, None)
            for req in sess.pending_requests.values():
                self.client_to_session.pop(req.receiver_client_id, None)
            if reason_status:
                self.ended_sessions[clean] = (reason_status, time.time())
        return sess

    def pop_receiver_peer(self, client_id: str) -> Optional[tuple[ProviderSession, ActivePeer]]:
        code = self.client_to_session.get(client_id)
        if not code:
            return None
        sess = self.sessions.get(code)
        if not sess:
            return None
        peer = sess.active_receivers.pop(client_id, None)
        if peer is None:
            return None
        self.client_to_session.pop(client_id, None)
        return sess, peer

    def disconnect_client(self, client_id: str) -> Optional[ProviderSession]:
        code = self.client_to_session.pop(client_id, None)
        if not code:
            return None
        sess = self.sessions.get(code)
        if not sess:
            return None
        if sess.provider_client_id == client_id:
            return self.remove_session(code, reason_status="provider_disconnected")
        if client_id in sess.active_receivers:
            sess.active_receivers.pop(client_id, None)
            return sess
        pending_ids = [rid for rid, req in sess.pending_requests.items() if req.receiver_client_id == client_id]
        for rid in pending_ids:
            sess.pending_requests.pop(rid, None)
        return None

