from __future__ import annotations

import secrets
import string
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
    created_at: float = field(default_factory=time.time)


@dataclass
class ActivePeer:
    client_id: str
    device_name: str
    platform: str
    wg_pubkey: str
    endpoint: Optional[str]
    tunnel_ip: str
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
    created_at: float = field(default_factory=time.time)
    expires_at: float = 0.0
    provider_tunnel_ip: str = "10.66.0.1/24"
    assigned_receiver_ip: str = "10.66.0.2/32"
    session_token: Optional[str] = None
    pending_requests: Dict[str, PendingRequest] = field(default_factory=dict)
    active_receiver: Optional[ActivePeer] = None
    relay_provider_port: Optional[int] = None
    relay_receiver_port: Optional[int] = None

    def __post_init__(self) -> None:
        if self.expires_at == 0.0:
            self.expires_at = self.created_at + self.ttl_seconds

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
            "bandwidth_limit_mbps": self.bandwidth_limit_mbps,
            "is_busy": self.active_receiver is not None,
            "expires_at": self.expires_at,
            "created_at": self.created_at,
        }


class SessionManager:
    """
    Lightweight in-memory temporary session registry for NEXLINK prototype.
    Stores no persistent database records and never stores private WireGuard keys.
    """

    def __init__(self, default_ttl_seconds: int = 7200) -> None:
        self.default_ttl_seconds = default_ttl_seconds
        self.sessions: Dict[str, ProviderSession] = {}
        self.client_to_session: Dict[str, str] = {}

    def purge_expired(self) -> List[str]:
        now = time.time()
        expired_codes = [code for code, sess in self.sessions.items() if sess.is_expired(now)]
        for code in expired_codes:
            self.remove_session(code)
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
        bandwidth_limit_mbps: int = 50,
        ttl_seconds: Optional[int] = None,
    ) -> ProviderSession:
        self.purge_expired()
        # Replace any previous session held by the same client_id
        old_code = self.client_to_session.get(provider_client_id)
        if old_code and old_code in self.sessions:
            self.remove_session(old_code)

        code = generate_session_code()
        while code in self.sessions:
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
            bandwidth_limit_mbps=max(1, min(bandwidth_limit_mbps, 500)),
            ttl_seconds=ttl_seconds or self.default_ttl_seconds,
        )
        self.sessions[code] = session
        self.client_to_session[provider_client_id] = code
        return session

    def list_available_providers(self) -> List[dict]:
        self.purge_expired()
        return [
            sess.to_public_dict()
            for sess in self.sessions.values()
            if sess.active_receiver is None
        ]

    def get_session(self, session_code: str) -> Optional[ProviderSession]:
        self.purge_expired()
        return self.sessions.get(session_code.strip().upper())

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
        if sess is None or sess.active_receiver is not None:
            return None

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
        sess.active_receiver = ActivePeer(
            client_id=req.receiver_client_id,
            device_name=req.receiver_name,
            platform=req.receiver_platform,
            wg_pubkey=req.receiver_wg_pubkey,
            endpoint=req.receiver_endpoint,
            tunnel_ip=sess.assigned_receiver_ip,
        )
        self.client_to_session[req.receiver_client_id] = sess.session_code
        return sess

    def remove_session(self, session_code: str) -> Optional[ProviderSession]:
        sess = self.sessions.pop(session_code, None)
        if sess:
            self.client_to_session.pop(sess.provider_client_id, None)
            if sess.active_receiver:
                self.client_to_session.pop(sess.active_receiver.client_id, None)
        return sess

    def disconnect_client(self, client_id: str) -> Optional[ProviderSession]:
        code = self.client_to_session.pop(client_id, None)
        if not code:
            return None
        sess = self.sessions.get(code)
        if not sess:
            return None
        if sess.provider_client_id == client_id:
            return self.remove_session(code)
        if sess.active_receiver and sess.active_receiver.client_id == client_id:
            sess.active_receiver = None
            return sess
        return None
