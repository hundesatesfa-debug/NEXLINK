# NEXLINK Signaling & UDP Relay Backend

Lightweight Python + FastAPI backend managing temporary in-memory provider sessions, handover-resilient WebSocket signaling (`20s` reconnect grace window), STUN endpoint exchange, authenticated userspace tunnel relay fallback, and an isolated WireGuard UDP relay (`41000-41200/udp`) for symmetric NAT / CGNAT traversal. Zero database or paid APIs required.

## Option 1: Run with Python Virtualenv (Linux / Windows)

```bash
cd backend
python3 -m venv .venv
source .venv/bin/activate  # On Windows PowerShell: .\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
export NEXLINK_PUBLIC_HOST="<YOUR_SERVER_PUBLIC_IP_OR_DOMAIN>"
uvicorn main:app --host 0.0.0.0 --port 8000 --workers 1
```
*(Run with a single worker `--workers 1` because `SessionManager` and `UdpRelayManager` maintain live in-memory session state and bound UDP sockets.)*

## Option 2: Run with Docker Compose (Linux VPS — recommended)

```bash
cd backend
NEXLINK_PUBLIC_HOST="<YOUR_SERVER_PUBLIC_IP_OR_DOMAIN>" docker compose up -d --build
```

Uses `network_mode: host` so ephemeral WireGuard UDP relay ports `41000-41200` bind cleanly without NAT overhead.

## Optional Free HTTPS/WSS Reverse Proxy (Caddy)

```caddyfile
nexlink.example.com {
    reverse_proxy 127.0.0.1:8000
}
```
Leave UDP ports `41000-41200` routed directly to the server's public IP/hostname (`NEXLINK_PUBLIC_HOST=nexlink.example.com`).

## Firewall Ports

- `8000/tcp` (or `443/tcp` via reverse proxy): HTTP & WebSocket signaling (`/ws/signal/{client_id}`, `/api/health`, `/api/providers`, `/api/sessions/{code}`, `/api/relay-probe`, `/api/ip`)
- `41000-41200/udp`: Per-session WireGuard UDP relay & live UDP firewall probe (`GET /api/relay-probe`)
