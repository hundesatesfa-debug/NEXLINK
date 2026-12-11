from __future__ import annotations

import asyncio
import logging
import os
import secrets
from typing import Dict, List, Optional

from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from session_manager import SessionManager
from udp_relay import UdpRelayManager

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
logger = logging.getLogger("nexlink.signal")

PUBLIC_HOST = os.getenv("NEXLINK_PUBLIC_HOST", "")
RELAY_PORT_START = int(os.getenv("NEXLINK_RELAY_PORT_START", "41000"))
RELAY_PORT_END = int(os.getenv("NEXLINK_RELAY_PORT_END", "41200"))
DISCONNECT_GRACE_SEC = float(os.getenv("NEXLINK_DISCONNECT_GRACE_SEC", "20.0"))
HEARTBEAT_TIMEOUT_SEC = float(os.getenv("NEXLINK_HEARTBEAT_TIMEOUT_SEC", "45.0"))

app = FastAPI(title="NEXLINK Signaling & Relay Server", version="0.2.0")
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
explicit_disconnects: set[str] = set()
grace_tasks: Dict[str, asyncio.Task] = {}
queued_events: Dict[str, List[dict]] = {}


def _extract_client_ip(headers, client_host: Optional[str]) -> str:
    forwarded = headers.get("x-forwarded-for")
    if forwarded:
        return forwarded.split(",")[0].strip()
    real_ip = headers.get("x-real-ip")
    if real_ip:
        return real_ip.strip()
    return client_host or "127.0.0.1"


def _resolve_relay_host(headers_like) -> str:
    if PUBLIC_HOST:
        return PUBLIC_HOST
    host_header = (headers_like.get("host") or "127.0.0.1").strip()
    if host_header.startswith("["):
        end = host_header.find("]")
        if end != -1:
            return host_header[1:end]
    if host_header.count(":") == 1:
        return host_header.rsplit(":", 1)[0]
    return host_header


def _is_client_online(client_id: str) -> bool:
    return client_id in connections or client_id in grace_tasks


async def _send_safe(client_id: str, payload: dict) -> bool:
    ws = connections.get(client_id)
    if ws is None:
        if client_id in grace_tasks:
            queued_events.setdefault(client_id, []).append(payload)
        return False
    try:
        await ws.send_json(payload)
        return True
    except Exception as exc:
        logger.warning("Failed sending to %s: %s", client_id, exc)
        return False


def _cancel_grace_for(client_id: str) -> None:
    task = grace_tasks.pop(client_id, None)
    if task is not None and not task.done():
        task.cancel()


@app.get("/api/health")
async def health() -> dict:
    sessions.purge_expired()
    return {
        "status": "ok",
        "active_sessions": len(sessions.sessions),
        "active_relays": relay_manager.active_count(),
        "connected_clients": len(connections),
        "relay_port_range": f"{RELAY_PORT_START}-{RELAY_PORT_END}",
        "public_host_configured": bool(PUBLIC_HOST),
    }


@app.get("/api/providers")
async def get_providers() -> dict:
    return {"providers": sessions.list_available_providers(is_provider_online=_is_client_online)}


@app.get("/api/sessions/{session_code}")
async def validate_session(session_code: str):
    lookup = sessions.inspect_session(session_code, is_provider_online=_is_client_online)
    if lookup.status != "ok" or lookup.session is None:
        status_code_map = {
            "unknown_code": 404,
            "expired_code": 410,
            "provider_disconnected": 410,
            "provider_unavailable": 503,
            "provider_busy": 409,
        }
        return JSONResponse(
            status_code=status_code_map.get(lookup.status, 404),
            content={"detail": lookup.reason, "error_code": lookup.status},
        )
    return lookup.session.to_public_dict()


@app.get("/api/ip")
async def get_caller_ip(request: Request) -> dict:
    ip = _extract_client_ip(request.headers, request.client.host if request.client else None)
    return {"ip": ip}


@app.post("/api/relay-probe")
@app.get("/api/relay-probe")
async def create_relay_probe(request: Request) -> dict:
    try:
        probe = await relay_manager.create_probe(ttl_seconds=20.0)
    except RuntimeError as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    return {
        "host": _resolve_relay_host(request.headers),
        "port": probe.port,
        "nonce": probe.nonce,
        "ttl_seconds": 20,
    }


@app.get("/api/relay-probe/{nonce}")
async def check_relay_probe(nonce: str) -> dict:
    probe = relay_manager.get_probe(nonce)
    if probe is None:
        raise HTTPException(status_code=404, detail="Relay probe expired or unknown")
    return {
        "nonce": probe.nonce,
        "port": probe.port,
        "verified": probe.verified,
        "observed_endpoint": probe.observed_endpoint,
    }


@app.websocket("/ws/signal/{client_id}")
async def signaling_ws(websocket: WebSocket, client_id: str) -> None:
    await websocket.accept()
    connections[client_id] = websocket
    _cancel_grace_for(client_id)
    remote_ip = _extract_client_ip(
        websocket.headers,
        websocket.client.host if websocket.client else None,
    )
    logger.info("Client connected: %s (%s)", client_id, remote_ip)

    try:
        await websocket.send_json({"type": "welcome", "client_id": client_id, "observed_ip": remote_ip})
        while True:
            if HEARTBEAT_TIMEOUT_SEC > 0:
                msg = await asyncio.wait_for(websocket.receive_json(), timeout=HEARTBEAT_TIMEOUT_SEC)
            else:
                msg = await websocket.receive_json()
            msg_type = msg.get("type")

            if msg_type == "heartbeat":
                await websocket.send_json({"type": "heartbeat_ack"})

            elif msg_type == "list_providers":
                await websocket.send_json({
                    "type": "providers_list",
                    "providers": sessions.list_available_providers(is_provider_online=_is_client_online),
                })

            elif msg_type == "register_provider":
                wg_pubkey = (msg.get("wg_pubkey") or "").strip()
                if not wg_pubkey:
                    await websocket.send_json({"type": "error", "error_code": "invalid_request", "message": "Missing WireGuard public key"})
                    continue

                if client_id in sessions.client_to_session:
                    await _handle_disconnect(client_id)

                can_forward = bool(msg.get("can_forward_packets", True))
                default_mode = "wireguard_l3" if can_forward else "userspace_proxy"
                sess = sessions.register_provider(
                    provider_client_id=client_id,
                    device_name=msg.get("device_name") or "Provider Device",
                    platform=msg.get("platform") or "windows",
                    connection_type=msg.get("connection_type") or "Unknown",
                    location_label=msg.get("location_label") or "",
                    wg_pubkey=wg_pubkey,
                    stun_endpoint=msg.get("stun_endpoint"),
                    can_forward_packets=can_forward,
                    forwarding_mode=msg.get("forwarding_mode") or default_mode,
                    supports_ipv6=bool(msg.get("supports_ipv6", False)),
                    bandwidth_limit_mbps=int(msg.get("bandwidth_limit_mbps", 50)),
                )
                await websocket.send_json({
                    "type": "provider_registered",
                    "session_code": sess.session_code,
                    "reconnect_secret": sess.provider_reconnect_secret,
                    "provider_tunnel_ip": sess.provider_tunnel_ip,
                    "provider_tunnel_ipv6": sess.provider_tunnel_ipv6,
                    "forwarding_mode": sess.forwarding_mode,
                    "supports_ipv6": sess.supports_ipv6,
                    "expires_at": sess.expires_at,
                })
                logger.info(
                    "Registered provider %s (%s, ipv6=%s) with code %s",
                    client_id,
                    sess.forwarding_mode,
                    sess.supports_ipv6,
                    sess.session_code,
                )

            elif msg_type == "resume_session":
                code = (msg.get("session_code") or "").strip().upper()
                role = (msg.get("role") or "").strip().lower()
                secret = (msg.get("reconnect_secret") or "").strip()
                resumed = sessions.resume_client(code, role, client_id, secret)
                if resumed is None:
                    lookup = sessions.inspect_session(code, is_provider_online=_is_client_online)
                    reason = (
                        lookup.reason
                        if lookup.status != "ok"
                        else "Session expired or invalid reconnect credentials"
                    )
                    await websocket.send_json({
                        "type": "peer_disconnected",
                        "session_code": code,
                        "error_code": lookup.status if lookup.status != "ok" else "resume_rejected",
                        "reason": reason,
                    })
                    continue

                sess, old_client_id = resumed
                _cancel_grace_for(old_client_id)
                _cancel_grace_for(client_id)
                await websocket.send_json({
                    "type": "session_resumed",
                    "session_code": sess.session_code,
                    "role": role,
                    "reconnect_secret": secret,
                })
                pending = queued_events.pop(old_client_id, [])
                for ev in pending:
                    await websocket.send_json(ev)
                logger.info("Resumed %s session %s (%s -> %s)", role, sess.session_code, old_client_id, client_id)

            elif msg_type == "request_access":
                code = (msg.get("session_code") or "").strip().upper()
                wg_pubkey = (msg.get("wg_pubkey") or "").strip()
                if not code or not wg_pubkey:
                    await websocket.send_json({"type": "error", "error_code": "invalid_request", "message": "Session code and public key required"})
                    continue

                # Clean up any prior session membership for this receiver socket before requesting access
                if client_id in sessions.client_to_session:
                    await _handle_disconnect(client_id)

                lookup = sessions.inspect_session(code, is_provider_online=_is_client_online)
                if lookup.status != "ok" or lookup.session is None:
                    await websocket.send_json({
                        "type": "access_rejected",
                        "session_code": code,
                        "error_code": lookup.status,
                        "reason": lookup.reason,
                    })
                    continue

                sess = lookup.session
                if sess.provider_client_id == client_id:
                    await websocket.send_json({
                        "type": "access_rejected",
                        "session_code": code,
                        "error_code": "self_connection",
                        "reason": "Cannot connect to your own provider session from the same signaling socket",
                    })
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
                    await websocket.send_json({
                        "type": "access_rejected",
                        "session_code": code,
                        "error_code": "provider_busy",
                        "reason": f"Provider has reached max receivers ({sess.max_receivers}).",
                    })
                    continue

                await websocket.send_json({
                    "type": "request_pending",
                    "session_code": sess.session_code,
                    "request_id": req.request_id,
                    "provider_name": sess.device_name,
                    "reconnect_secret": req.reconnect_secret,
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
                    await websocket.send_json({"type": "error", "error_code": "unauthorized", "message": "Unauthorized session approval"})
                    continue

                req = sessions.pop_pending_request(code, request_id)
                if req is None:
                    await websocket.send_json({"type": "error", "error_code": "request_missing", "message": "Request no longer pending"})
                    continue

                if not _is_client_online(req.receiver_client_id):
                    sessions.client_to_session.pop(req.receiver_client_id, None)
                    await websocket.send_json({"type": "error", "error_code": "receiver_offline", "message": "Receiver disconnected before approval"})
                    continue

                if sessions.activate_receiver(code, req) is None:
                    await websocket.send_json({"type": "error", "error_code": "provider_busy", "message": "No available receiver tunnel IP slots"})
                    continue
                peer = sess.active_receivers[req.receiver_client_id]

                relay_key = f"{sess.session_code}:{peer.tunnel_ip}"
                relay_pair = await relay_manager.allocate_pair(relay_key)
                sess.relay_provider_port = relay_pair.provider_port
                sess.relay_receiver_port = relay_pair.receiver_port

                relay_host = _resolve_relay_host(websocket.headers)
                if not sess.session_token:
                    sess.session_token = secrets.token_urlsafe(16)
                session_token = sess.session_token

                dns_list = ["1.1.1.1", "8.8.8.8"]
                allowed_ips = ["0.0.0.0/0"]
                if sess.supports_ipv6:
                    dns_list.append("2606:4700:4700::1111")
                    allowed_ips.append("::/0")

                await _send_safe(
                    req.receiver_client_id,
                    {
                        "type": "access_approved",
                        "session_code": sess.session_code,
                        "session_token": session_token,
                        "reconnect_secret": req.reconnect_secret,
                        "provider_name": sess.device_name,
                        "provider_platform": sess.platform,
                        "forwarding_mode": sess.forwarding_mode,
                        "supports_ipv6": sess.supports_ipv6,
                        "provider_wg_pubkey": sess.wg_pubkey,
                        "provider_direct_endpoint": sess.stun_endpoint,
                        "relay_endpoint": f"{relay_host}:{relay_pair.receiver_port}",
                        "assigned_tunnel_ip": peer.tunnel_ip,
                        "assigned_tunnel_ipv6": peer.tunnel_ipv6 if sess.supports_ipv6 else None,
                        "provider_tunnel_ip": "10.66.0.1",
                        "provider_tunnel_ipv6": sess.provider_tunnel_ipv6 if sess.supports_ipv6 else None,
                        "allowed_ips": allowed_ips,
                        "dns_servers": dns_list,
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
                        "supports_ipv6": sess.supports_ipv6,
                        "receiver_name": req.receiver_name,
                        "receiver_platform": req.receiver_platform,
                        "receiver_wg_pubkey": req.receiver_wg_pubkey,
                        "receiver_direct_endpoint": req.receiver_endpoint,
                        "relay_endpoint": f"{relay_host}:{relay_pair.provider_port}",
                        "receiver_tunnel_ip": peer.tunnel_ip,
                        "receiver_tunnel_ipv6": peer.tunnel_ipv6 if sess.supports_ipv6 else None,
                        "active_receiver_count": len(sess.active_receivers),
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
                        if sessions.client_to_session.get(req.receiver_client_id) == sess.session_code and req.receiver_client_id not in sess.active_receivers:
                            sessions.client_to_session.pop(req.receiver_client_id, None)
                        await _send_safe(
                            req.receiver_client_id,
                            {
                                "type": "access_rejected",
                                "session_code": sess.session_code,
                                "error_code": "access_rejected",
                                "reason": "Provider declined the connection request",
                            },
                        )

            elif msg_type == "disconnect_session":
                explicit_disconnects.add(client_id)
                await _handle_disconnect(client_id)

    except asyncio.TimeoutError:
        logger.info("Client %s timed out after %.1fs without heartbeat", client_id, HEARTBEAT_TIMEOUT_SEC)
    except WebSocketDisconnect:
        logger.info("Client disconnected: %s", client_id)
    finally:
        connections.pop(client_id, None)
        if client_id in explicit_disconnects:
            explicit_disconnects.discard(client_id)
            _cancel_grace_for(client_id)
            await _handle_disconnect(client_id)
        elif client_id in sessions.client_to_session and DISCONNECT_GRACE_SEC > 0:
            async def delayed_cleanup(cid: str) -> None:
                try:
                    await asyncio.sleep(DISCONNECT_GRACE_SEC)
                    if cid not in connections:
                        await _handle_disconnect(cid)
                except asyncio.CancelledError:
                    return
                finally:
                    grace_tasks.pop(cid, None)
                    queued_events.pop(cid, None)

            _cancel_grace_for(client_id)
            grace_tasks[client_id] = asyncio.create_task(delayed_cleanup(client_id))
        else:
            await _handle_disconnect(client_id)


async def _handle_disconnect(client_id: str) -> None:
    queued_events.pop(client_id, None)
    code = sessions.client_to_session.get(client_id)
    if not code:
        return
    sess = sessions.sessions.get(code)
    if not sess:
        sessions.client_to_session.pop(client_id, None)
        return

    if sess.provider_client_id == client_id:
        receivers = list(sess.active_receivers.values())
        pending_reqs = list(sess.pending_requests.values())
        sessions.remove_session(code, reason_status="provider_disconnected")
        relay_manager.release_session_pairs(code)
        streams = tunnel_streams.pop(code, {})
        for ws in streams.values():
            try:
                await ws.close(1000, "Session terminated")
            except Exception:
                pass
        for recv in receivers:
            await _send_safe(
                recv.client_id,
                {
                    "type": "peer_disconnected",
                    "session_code": code,
                    "error_code": "provider_disconnected",
                    "reason": "Provider ended sharing",
                },
            )
        for req in pending_reqs:
            await _send_safe(
                req.receiver_client_id,
                {
                    "type": "access_rejected",
                    "session_code": code,
                    "error_code": "provider_disconnected",
                    "reason": "Provider ended the session before responding.",
                },
            )
        return

    removed = sessions.pop_receiver_peer(client_id)
    if removed is not None:
        _, peer = removed
        relay_manager.release_pair(f"{code}:{peer.tunnel_ip}")
        streams = tunnel_streams.pop(code, {}) if not sess.active_receivers else {}
        for ws in streams.values():
            try:
                await ws.close(1000, "Receiver disconnected")
            except Exception:
                pass
        await _send_safe(
            sess.provider_client_id,
            {
                "type": "peer_disconnected",
                "session_code": code,
                "receiver_wg_pubkey": peer.wg_pubkey,
                "remaining_peers": len(sess.active_receivers),
                "reason": f"Receiver {peer.device_name} disconnected",
            },
        )
    else:
        sessions.disconnect_client(client_id)



@app.websocket("/ws/tunnel/{session_code}/{role}")
async def userspace_tunnel_relay(websocket: WebSocket, session_code: str, role: str, token: str = "") -> None:
    """
    Authenticated binary frame relay for userspace fallback forwarding
    (Android/Windows Provider <-> Receiver) when UDP WireGuard is blocked.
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
