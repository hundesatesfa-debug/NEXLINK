from __future__ import annotations

import logging
import os
import secrets
from typing import Dict, Optional

from fastapi import FastAPI, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware

from session_manager import SessionManager
from udp_relay import UdpRelayManager

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
logger = logging.getLogger("nexlink.signal")

PUBLIC_HOST = os.getenv("NEXLINK_PUBLIC_HOST", "")
RELAY_PORT_START = int(os.getenv("NEXLINK_RELAY_PORT_START", "41000"))
RELAY_PORT_END = int(os.getenv("NEXLINK_RELAY_PORT_END", "41200"))

app = FastAPI(title="NEXLINK Signaling & Relay Server", version="0.1.0")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
)

sessions = SessionManager()
relay_manager = UdpRelayManager(port_start=RELAY_PORT_START, port_end=RELAY_PORT_END)
connections: Dict[str, WebSocket] = {}
tunnel_streams: Dict[str, Dict[str, WebSocket]] = {}


def _extract_client_ip(headers, client_host: Optional[str]) -> str:
    forwarded = headers.get("x-forwarded-for")
    if forwarded:
        return forwarded.split(",")[0].strip()
    return client_host or "127.0.0.1"


def _resolve_relay_host(ws: WebSocket) -> str:
    if PUBLIC_HOST:
        return PUBLIC_HOST
    host_header = ws.headers.get("host", "127.0.0.1")
    return host_header.split(":")[0]


async def _send_safe(client_id: str, payload: dict) -> bool:
    ws = connections.get(client_id)
    if ws is None:
        return False
    try:
        await ws.send_json(payload)
        return True
    except Exception as exc:
        logger.warning("Failed sending to %s: %s", client_id, exc)
        return False


@app.get("/api/health")
async def health() -> dict:
    sessions.purge_expired()
    return {
        "status": "ok",
        "active_sessions": len(sessions.sessions),
        "active_relays": relay_manager.active_count(),
        "connected_clients": len(connections),
    }


@app.get("/api/providers")
async def get_providers() -> dict:
    return {"providers": sessions.list_available_providers()}


@app.get("/api/ip")
async def get_caller_ip(request: Request) -> dict:
    ip = _extract_client_ip(request.headers, request.client.host if request.client else None)
    return {"ip": ip}


@app.websocket("/ws/signal/{client_id}")
async def signaling_ws(websocket: WebSocket, client_id: str) -> None:
    await websocket.accept()
    connections[client_id] = websocket
    remote_ip = _extract_client_ip(
        websocket.headers,
        websocket.client.host if websocket.client else None,
    )
    logger.info("Client connected: %s (%s)", client_id, remote_ip)

    try:
        await websocket.send_json({"type": "welcome", "client_id": client_id, "observed_ip": remote_ip})
        while True:
            msg = await websocket.receive_json()
            msg_type = msg.get("type")

            if msg_type == "heartbeat":
                await websocket.send_json({"type": "heartbeat_ack"})

            elif msg_type == "list_providers":
                await websocket.send_json({
                    "type": "providers_list",
                    "providers": sessions.list_available_providers(),
                })

            elif msg_type == "register_provider":
                wg_pubkey = (msg.get("wg_pubkey") or "").strip()
                if not wg_pubkey:
                    await websocket.send_json({"type": "error", "message": "Missing WireGuard public key"})
                    continue

                sess = sessions.register_provider(
                    provider_client_id=client_id,
                    device_name=msg.get("device_name") or "Provider Device",
                    platform=msg.get("platform") or "windows",
                    connection_type=msg.get("connection_type") or "Unknown",
                    location_label=msg.get("location_label") or "",
                    wg_pubkey=wg_pubkey,
                    stun_endpoint=msg.get("stun_endpoint"),
                    can_forward_packets=bool(msg.get("can_forward_packets", True)),
                    forwarding_mode=msg.get("forwarding_mode") or (
                        "wireguard_l3" if msg.get("platform") == "windows" else "userspace_proxy"
                    ),
                    bandwidth_limit_mbps=int(msg.get("bandwidth_limit_mbps", 50)),
                )
                await websocket.send_json({
                    "type": "provider_registered",
                    "session_code": sess.session_code,
                    "provider_tunnel_ip": sess.provider_tunnel_ip,
                    "forwarding_mode": sess.forwarding_mode,
                    "expires_at": sess.expires_at,
                })
                logger.info("Registered provider %s (%s) with code %s", client_id, sess.forwarding_mode, sess.session_code)

            elif msg_type == "request_access":
                code = (msg.get("session_code") or "").strip().upper()
                wg_pubkey = (msg.get("wg_pubkey") or "").strip()
                if not code or not wg_pubkey:
                    await websocket.send_json({"type": "error", "message": "Session code and public key required"})
                    continue

                sess = sessions.get_session(code)
                if sess is None:
                    await websocket.send_json({"type": "access_rejected", "reason": "Session code not found or expired"})
                    continue
                if sess.active_receiver is not None:
                    await websocket.send_json({"type": "access_rejected", "reason": "Provider already serving an active peer"})
                    continue

                req = sessions.create_access_request(
                    session_code=code,
                    receiver_client_id=client_id,
                    receiver_name=msg.get("receiver_name") or "Receiver Device",
                    receiver_platform=msg.get("receiver_platform") or "android",
                    receiver_wg_pubkey=wg_pubkey,
                    receiver_endpoint=msg.get("stun_endpoint"),
                )
                if req is None:
                    await websocket.send_json({"type": "access_rejected", "reason": "Could not create request"})
                    continue

                await websocket.send_json({
                    "type": "request_pending",
                    "session_code": sess.session_code,
                    "request_id": req.request_id,
                    "provider_name": sess.device_name,
                })
                await _send_safe(
                    sess.provider_client_id,
                    {
                        "type": "incoming_request",
                        "request_id": req.request_id,
                        "session_code": sess.session_code,
                        "receiver_name": req.receiver_name,
                        "receiver_platform": req.receiver_platform,
                        "receiver_wg_pubkey": req.receiver_wg_pubkey,
                        "receiver_endpoint": req.receiver_endpoint,
                    },
                )

            elif msg_type == "approve_request":
                code = (msg.get("session_code") or "").strip().upper()
                request_id = (msg.get("request_id") or "").strip()
                sess = sessions.get_session(code)
                if sess is None or sess.provider_client_id != client_id:
                    await websocket.send_json({"type": "error", "message": "Unauthorized session approval"})
                    continue

                req = sessions.pop_pending_request(code, request_id)
                if req is None:
                    await websocket.send_json({"type": "error", "message": "Request no longer pending"})
                    continue

                relay_pair = await relay_manager.allocate_pair(sess.session_code)
                sess.relay_provider_port = relay_pair.provider_port
                sess.relay_receiver_port = relay_pair.receiver_port
                sessions.activate_receiver(code, req)

                relay_host = _resolve_relay_host(websocket)
                session_token = secrets.token_urlsafe(16)
                sess.session_token = session_token

                await _send_safe(
                    req.receiver_client_id,
                    {
                        "type": "access_approved",
                        "session_code": sess.session_code,
                        "session_token": session_token,
                        "provider_name": sess.device_name,
                        "provider_platform": sess.platform,
                        "forwarding_mode": sess.forwarding_mode,
                        "provider_wg_pubkey": sess.wg_pubkey,
                        "provider_direct_endpoint": sess.stun_endpoint,
                        "relay_endpoint": f"{relay_host}:{relay_pair.receiver_port}",
                        "assigned_tunnel_ip": sess.assigned_receiver_ip,
                        "provider_tunnel_ip": "10.66.0.1",
                        "dns_servers": ["1.1.1.1", "8.8.8.8"],
                        "mtu": 1280,
                        "expires_at": sess.expires_at,
                    },
                )
                await _send_safe(
                    sess.provider_client_id,
                    {
                        "type": "tunnel_authorized",
                        "session_code": sess.session_code,
                        "session_token": session_token,
                        "forwarding_mode": sess.forwarding_mode,
                        "receiver_name": req.receiver_name,
                        "receiver_platform": req.receiver_platform,
                        "receiver_wg_pubkey": req.receiver_wg_pubkey,
                        "receiver_direct_endpoint": req.receiver_endpoint,
                        "relay_endpoint": f"{relay_host}:{relay_pair.provider_port}",
                        "receiver_tunnel_ip": sess.assigned_receiver_ip,
                        "bandwidth_limit_mbps": sess.bandwidth_limit_mbps,
                    },
                )

            elif msg_type == "reject_request":
                code = (msg.get("session_code") or "").strip().upper()
                request_id = (msg.get("request_id") or "").strip()
                sess = sessions.get_session(code)
                if sess and sess.provider_client_id == client_id:
                    req = sessions.pop_pending_request(code, request_id)
                    if req:
                        await _send_safe(
                            req.receiver_client_id,
                            {"type": "access_rejected", "reason": "Provider declined the connection request"},
                        )

            elif msg_type == "disconnect_session":
                await _handle_disconnect(client_id)

    except WebSocketDisconnect:
        logger.info("Client disconnected: %s", client_id)
    finally:
        connections.pop(client_id, None)
        await _handle_disconnect(client_id)


async def _handle_disconnect(client_id: str) -> None:
    sess = sessions.disconnect_client(client_id)
    if sess is None:
        return
    relay_manager.release_pair(sess.session_code)
    streams = tunnel_streams.pop(sess.session_code, {})
    for ws in streams.values():
        try:
            await ws.close(1000, "Session terminated")
        except Exception:
            pass
    if sess.provider_client_id == client_id and sess.active_receiver:
        await _send_safe(
            sess.active_receiver.client_id,
            {"type": "peer_disconnected", "session_code": sess.session_code, "reason": "Provider ended sharing"},
        )
    elif sess.provider_client_id != client_id:
        await _send_safe(
            sess.provider_client_id,
            {"type": "peer_disconnected", "session_code": sess.session_code, "reason": "Receiver disconnected"},
        )


@app.websocket("/ws/tunnel/{session_code}/{role}")
async def userspace_tunnel_relay(websocket: WebSocket, session_code: str, role: str, token: str = "") -> None:
    """
    Authenticated binary frame relay for non-root Android userspace proxy forwarding
    (Android Provider <-> Android/Windows Receiver). Rejects unauthorized tokens.
    """
    code = session_code.strip().upper()
    sess = sessions.get_session(code)
    if sess is None or role not in ("provider", "receiver") or not sess.session_token or token != sess.session_token:
        await websocket.close(code=4403, reason="Unauthorized tunnel stream")
        return

    await websocket.accept()
    peers = tunnel_streams.setdefault(code, {})
    peers[role] = websocket
    other_role = "receiver" if role == "provider" else "provider"
    logger.info("Userspace tunnel stream joined: session=%s role=%s", code, role)

    try:
        while True:
            payload = await websocket.receive_bytes()
            other_ws = peers.get(other_role)
            if other_ws is not None:
                await other_ws.send_bytes(payload)
    except WebSocketDisconnect:
        pass
    finally:
        peers.pop(role, None)
        if not peers:
            tunnel_streams.pop(code, None)
