# NEXLINK Signaling & UDP Relay Backend

Lightweight Python + FastAPI backend managing temporary in-memory provider sessions, WebSocket signaling, STUN endpoint exchange, and a WireGuard-compatible UDP relay fallback for symmetric NAT / CGNAT traversal.

## Run Locally

```bash
cd backend
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
export NEXLINK_PUBLIC_HOST="<YOUR_SERVER_PUBLIC_IP_OR_DOMAIN>"
uvicorn main:app --host 0.0.0.0 --port 8000
```

## Firewall / Ports

- `8000/tcp`: FastAPI HTTP & WebSocket signaling (`/ws/signal/{client_id}`, `/api/providers`, `/api/ip`, `/api/health`)
- `41000-41200/udp`: Isolated per-session WireGuard UDP relay ports (used when direct STUN P2P UDP traversal is blocked by carrier CGNAT)
