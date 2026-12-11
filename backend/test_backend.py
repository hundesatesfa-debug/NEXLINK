import asyncio
import socket
import sys
import unittest
from pathlib import Path

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent))

import main
from main import app
from udp_relay import UdpRelayManager


class TestNexlinkBackend(unittest.TestCase):
    def setUp(self) -> None:
        main.sessions.sessions.clear()
        main.sessions.client_to_session.clear()
        main.sessions.ended_sessions.clear()
        main.connections.clear()
        main.tunnel_streams.clear()
        main.grace_tasks.clear()
        main.queued_events.clear()
        main.explicit_disconnects.clear()

    def test_provider_approval_and_explicit_disconnect_flow(self) -> None:
        client = TestClient(app)
        with client.websocket_connect("/ws/signal/prov-1") as ws_prov:
            welcome = ws_prov.receive_json()
            self.assertEqual(welcome["type"], "welcome")

            ws_prov.send_json({
                "type": "register_provider",
                "device_name": "Shashamane-Win11",
                "platform": "windows",
                "connection_type": "Wi-Fi",
                "location_label": "Shashamane",
                "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                "stun_endpoint": "196.188.1.10:51820",
                "supports_ipv6": True,
            })
            reg = ws_prov.receive_json()
            self.assertEqual(reg["type"], "provider_registered")
            self.assertTrue(reg["supports_ipv6"])
            self.assertIn("reconnect_secret", reg)
            code = reg["session_code"]
            self.assertEqual(len(code), 6)

            sess_resp = client.get(f"/api/sessions/{code}")
            self.assertEqual(sess_resp.status_code, 200)
            self.assertEqual(sess_resp.json()["session_code"], code)

            providers_resp = client.get("/api/providers").json()
            self.assertEqual(len(providers_resp["providers"]), 1)
            self.assertEqual(providers_resp["providers"][0]["session_code"], code)

            with client.websocket_connect("/ws/signal/recv-1") as ws_recv:
                ws_recv.receive_json()
                ws_recv.send_json({
                    "type": "request_access",
                    "session_code": code,
                    "receiver_name": "Haramaya-Pixel",
                    "receiver_platform": "android",
                    "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                })
                pending = ws_recv.receive_json()
                self.assertEqual(pending["type"], "request_pending")
                self.assertIn("reconnect_secret", pending)

                incoming = ws_prov.receive_json()
                self.assertEqual(incoming["type"], "incoming_request")
                req_id = incoming["request_id"]

                ws_prov.send_json({
                    "type": "approve_request",
                    "session_code": code,
                    "request_id": req_id,
                })

                auth = ws_prov.receive_json()
                self.assertEqual(auth["type"], "tunnel_authorized")
                self.assertTrue(auth["supports_ipv6"])
                self.assertIn("relay_endpoint", auth)

                approved = ws_recv.receive_json()
                self.assertEqual(approved["type"], "access_approved")
                self.assertEqual(approved["assigned_tunnel_ip"], "10.66.0.2/32")
                self.assertEqual(approved["assigned_tunnel_ipv6"], "fd66::2/128")
                self.assertEqual(approved["allowed_ips"], ["0.0.0.0/0", "::/0"])

                # Test authenticated userspace binary tunnel relay
                token = approved["session_token"]
                with client.websocket_connect(f"/ws/tunnel/{code}/provider?token={token}") as tp:
                    with client.websocket_connect(f"/ws/tunnel/{code}/receiver?token={token}") as tr:
                        tr.send_bytes(b"\x01PING")
                        self.assertEqual(tp.receive_bytes(), b"\x01PING")

                ws_prov.send_json({"type": "disconnect_session"})
                disconn = ws_recv.receive_json()
                self.assertEqual(disconn["type"], "peer_disconnected")

    def test_transient_disconnect_grace_and_session_resume(self) -> None:
        client = TestClient(app)
        with client.websocket_connect("/ws/signal/prov-old") as ws1:
            ws1.receive_json()
            ws1.send_json({
                "type": "register_provider",
                "device_name": "MobileProvider",
                "platform": "android",
                "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            })
            reg = ws1.receive_json()
            code = reg["session_code"]
            secret = reg["reconnect_secret"]

        # Dropped without explicit disconnect_session -> session stays alive in grace window
        self.assertEqual(client.get(f"/api/sessions/{code}").status_code, 200)

        with client.websocket_connect("/ws/signal/prov-new") as ws2:
            ws2.receive_json()
            ws2.send_json({
                "type": "resume_session",
                "session_code": code,
                "role": "provider",
                "reconnect_secret": secret,
            })
            resumed = ws2.receive_json()
            self.assertEqual(resumed["type"], "session_resumed")
            self.assertEqual(resumed["session_code"], code)

            ws2.send_json({"type": "disconnect_session"})

        disconn_resp = client.get(f"/api/sessions/{code}")
        self.assertEqual(disconn_resp.status_code, 410)
        self.assertEqual(disconn_resp.json()["error_code"], "provider_disconnected")

    def test_relay_probe_udp_echo_and_verification(self) -> None:
        import json
        import threading
        import time
        import urllib.request
        import uvicorn

        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.bind(("127.0.0.1", 0))
            http_port = s.getsockname()[1]

        config = uvicorn.Config(app, host="127.0.0.1", port=http_port, log_level="warning")
        server = uvicorn.Server(config)
        thread = threading.Thread(target=server.run, daemon=True)
        thread.start()
        try:
            deadline = time.time() + 5.0
            while not server.started and time.time() < deadline:
                time.sleep(0.05)
            self.assertTrue(server.started, "Uvicorn test server failed to start")

            with urllib.request.urlopen(f"http://127.0.0.1:{http_port}/api/relay-probe", timeout=3.0) as resp:
                self.assertEqual(resp.status, 200)
                data = json.loads(resp.read().decode("utf-8"))

            port = data["port"]
            nonce = data["nonce"]

            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                sock.settimeout(2.0)
                sock.sendto(f"NEXLINK_PROBE:{nonce}".encode("utf-8"), ("127.0.0.1", port))
                reply, _ = sock.recvfrom(512)
                self.assertEqual(reply.decode("utf-8"), f"NEXLINK_PROBE_OK:{nonce}")

            with urllib.request.urlopen(f"http://127.0.0.1:{http_port}/api/relay-probe/{nonce}", timeout=3.0) as vresp:
                self.assertEqual(vresp.status, 200)
                vdata = json.loads(vresp.read().decode("utf-8"))
                self.assertTrue(vdata["verified"])
        finally:
            server.should_exit = True
            thread.join(timeout=3.0)

    def test_udp_relay_forwards_packets_between_peers(self) -> None:
        async def run_test() -> None:
            mgr = UdpRelayManager(bind_host="127.0.0.1", port_start=42000, port_end=42020)
            pair = await mgr.allocate_pair("TST123")
            try:
                loop = asyncio.get_running_loop()
                prov_received: asyncio.Queue[bytes] = asyncio.Queue()
                recv_received: asyncio.Queue[bytes] = asyncio.Queue()

                class EchoClient(asyncio.DatagramProtocol):
                    def __init__(self, q: asyncio.Queue[bytes]):
                        self.q = q

                    def datagram_received(self, data, addr):
                        self.q.put_nowait(data)

                p_tr, _ = await loop.create_datagram_endpoint(lambda: EchoClient(prov_received), local_addr=("127.0.0.1", 0))
                r_tr, _ = await loop.create_datagram_endpoint(lambda: EchoClient(recv_received), local_addr=("127.0.0.1", 0))

                # Receiver initiates WireGuard handshake before provider sends its first packet
                r_tr.sendto(b"wg-handshake-init", ("127.0.0.1", pair.receiver_port))
                await asyncio.sleep(0.05)

                # Provider sends response; relay flushes buffered handshake-init to provider and forwards response to receiver
                p_tr.sendto(b"wg-handshake-resp", ("127.0.0.1", pair.provider_port))

                got_by_prov = await asyncio.wait_for(prov_received.get(), timeout=2.0)
                self.assertEqual(got_by_prov, b"wg-handshake-init")

                got_by_recv = await asyncio.wait_for(recv_received.get(), timeout=2.0)
                self.assertEqual(got_by_recv, b"wg-handshake-resp")

                # Verify subsequent live datagram in reverse direction
                p_tr.sendto(b"wg-data-2", ("127.0.0.1", pair.provider_port))
                self.assertEqual(await asyncio.wait_for(recv_received.get(), timeout=2.0), b"wg-data-2")

                p_tr.close()
                r_tr.close()
            finally:
                mgr.release_pair("TST123")

        asyncio.run(run_test())

    def test_multi_receiver_wireguard_l3_isolation(self) -> None:
        client = TestClient(app)
        with client.websocket_connect("/ws/signal/multi-prov") as ws_prov:
            ws_prov.receive_json()
            ws_prov.send_json({
                "type": "register_provider",
                "device_name": "DualPeerGateway",
                "platform": "android",
                "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                "forwarding_mode": "wireguard_l3",
                "supports_ipv6": True,
            })
            code = ws_prov.receive_json()["session_code"]

            with client.websocket_connect("/ws/signal/multi-r1") as ws_r1, \
                 client.websocket_connect("/ws/signal/multi-r2") as ws_r2:
                ws_r1.receive_json()
                ws_r2.receive_json()

                ws_r1.send_json({
                    "type": "request_access",
                    "session_code": code,
                    "receiver_name": "Phone1",
                    "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                })
                ws_r1.receive_json()
                inc1 = ws_prov.receive_json()
                ws_prov.send_json({"type": "approve_request", "session_code": code, "request_id": inc1["request_id"]})
                auth1 = ws_prov.receive_json()
                app1 = ws_r1.receive_json()
                self.assertEqual(app1["assigned_tunnel_ip"], "10.66.0.2/32")
                self.assertEqual(auth1["active_receiver_count"], 1)

                ws_r2.send_json({
                    "type": "request_access",
                    "session_code": code,
                    "receiver_name": "Laptop2",
                    "wg_pubkey": "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=",
                })
                ws_r2.receive_json()
                inc2 = ws_prov.receive_json()
                ws_prov.send_json({"type": "approve_request", "session_code": code, "request_id": inc2["request_id"]})
                auth2 = ws_prov.receive_json()
                app2 = ws_r2.receive_json()
                self.assertEqual(app2["assigned_tunnel_ip"], "10.66.0.3/32")
                self.assertEqual(app2["assigned_tunnel_ipv6"], "fd66::3/128")
                self.assertNotEqual(auth1["relay_endpoint"], auth2["relay_endpoint"])
                self.assertEqual(auth2["active_receiver_count"], 2)

                # Receiver 1 leaves -> Receiver 2 stays connected
                ws_r1.send_json({"type": "disconnect_session"})
                p_disc = ws_prov.receive_json()
                self.assertEqual(p_disc["type"], "peer_disconnected")
                self.assertEqual(p_disc["remaining_peers"], 1)
                self.assertEqual(p_disc["receiver_wg_pubkey"], "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=")

                # Verify session is still alive for Receiver 2
                sess_resp = client.get(f"/api/sessions/{code}")
                self.assertEqual(sess_resp.status_code, 200)
                self.assertEqual(sess_resp.json()["active_receiver_count"], 1)

    def test_distinct_session_failure_reasons_ws_and_http(self) -> None:
        import time

        client = TestClient(app)

        # 1. Unknown session code
        r_unknown = client.get("/api/sessions/ZZZZZZ")
        self.assertEqual(r_unknown.status_code, 404)
        self.assertEqual(r_unknown.json()["error_code"], "unknown_code")

        with client.websocket_connect("/ws/signal/recv-u") as ws_recv:
            ws_recv.receive_json()
            ws_recv.send_json({
                "type": "request_access",
                "session_code": "ZZZZZZ",
                "receiver_name": "Phone",
                "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
            })
            rej = ws_recv.receive_json()
            self.assertEqual(rej["type"], "access_rejected")
            self.assertEqual(rej["error_code"], "unknown_code")

        # 2. Expired code
        with client.websocket_connect("/ws/signal/prov-exp") as ws_prov:
            ws_prov.receive_json()
            ws_prov.send_json({
                "type": "register_provider",
                "device_name": "ExpiryHost",
                "platform": "windows",
                "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            })
            exp_code = ws_prov.receive_json()["session_code"]
            main.sessions.sessions[exp_code].expires_at = time.time() - 10.0

            r_exp = client.get(f"/api/sessions/{exp_code}")
            self.assertEqual(r_exp.status_code, 410)
            self.assertEqual(r_exp.json()["error_code"], "expired_code")

            with client.websocket_connect("/ws/signal/recv-exp") as ws_recv:
                ws_recv.receive_json()
                ws_recv.send_json({
                    "type": "request_access",
                    "session_code": exp_code,
                    "receiver_name": "Phone",
                    "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                })
                rej = ws_recv.receive_json()
                self.assertEqual(rej["type"], "access_rejected")
                self.assertEqual(rej["error_code"], "expired_code")

        # 3. Provider busy & explicit reject_request & disconnected provider & provider_unavailable
        with client.websocket_connect("/ws/signal/prov-busy") as ws_prov:
            ws_prov.receive_json()
            ws_prov.send_json({
                "type": "register_provider",
                "device_name": "BusyHost",
                "platform": "android",
                "forwarding_mode": "userspace_proxy",
                "can_forward_packets": False,
                "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            })
            busy_code = ws_prov.receive_json()["session_code"]

            # Explicit reject_request
            with client.websocket_connect("/ws/signal/recv-declined") as ws_dec:
                ws_dec.receive_json()
                ws_dec.send_json({
                    "type": "request_access",
                    "session_code": busy_code,
                    "receiver_name": "DeclinedPhone",
                    "wg_pubkey": "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD=",
                })
                ws_dec.receive_json()  # request_pending
                inc_dec = ws_prov.receive_json()
                ws_prov.send_json({"type": "reject_request", "session_code": busy_code, "request_id": inc_dec["request_id"]})
                rej_dec = ws_dec.receive_json()
                self.assertEqual(rej_dec["type"], "access_rejected")
                self.assertEqual(rej_dec["error_code"], "access_rejected")

            # Provider busy (max_receivers = 1 in userspace_proxy)
            with client.websocket_connect("/ws/signal/recv-b1") as ws_b1:
                ws_b1.receive_json()
                ws_b1.send_json({
                    "type": "request_access",
                    "session_code": busy_code,
                    "receiver_name": "Phone1",
                    "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                })
                ws_b1.receive_json()
                inc_b1 = ws_prov.receive_json()
                ws_prov.send_json({"type": "approve_request", "session_code": busy_code, "request_id": inc_b1["request_id"]})
                ws_prov.receive_json()
                ws_b1.receive_json()

                r_busy = client.get(f"/api/sessions/{busy_code}")
                self.assertEqual(r_busy.status_code, 409)
                self.assertEqual(r_busy.json()["error_code"], "provider_busy")

                with client.websocket_connect("/ws/signal/recv-b2") as ws_b2:
                    ws_b2.receive_json()
                    ws_b2.send_json({
                        "type": "request_access",
                        "session_code": busy_code,
                        "receiver_name": "Phone2",
                        "wg_pubkey": "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=",
                    })
                    rej_busy = ws_b2.receive_json()
                    self.assertEqual(rej_busy["type"], "access_rejected")
                    self.assertEqual(rej_busy["error_code"], "provider_busy")

        # 4. Provider unavailable (session still in registry, socket + grace removed)
        unavail_sess = main.sessions.register_provider(
            provider_client_id="ghost-prov",
            device_name="GhostHost",
            platform="windows",
            connection_type="Ethernet",
            location_label="Lab",
            wg_pubkey="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            stun_endpoint=None,
        )
        r_unavail = client.get(f"/api/sessions/{unavail_sess.session_code}")
        self.assertEqual(r_unavail.status_code, 503)
        self.assertEqual(r_unavail.json()["error_code"], "provider_unavailable")
        with client.websocket_connect("/ws/signal/recv-unavail") as ws_u:
            ws_u.receive_json()
            ws_u.send_json({
                "type": "request_access",
                "session_code": unavail_sess.session_code,
                "receiver_name": "Phone",
                "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
            })
            rej_u = ws_u.receive_json()
            self.assertEqual(rej_u["type"], "access_rejected")
            self.assertEqual(rej_u["error_code"], "provider_unavailable")

    def test_duplicate_provider_reregistration_and_stale_receiver_approval(self) -> None:
        client = TestClient(app)
        with client.websocket_connect("/ws/signal/prov-dup") as ws_prov:
            ws_prov.receive_json()
            ws_prov.send_json({
                "type": "register_provider",
                "device_name": "Host1",
                "platform": "windows",
                "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            })
            code1 = ws_prov.receive_json()["session_code"]

            with client.websocket_connect("/ws/signal/recv-dup") as ws_recv:
                ws_recv.receive_json()
                ws_recv.send_json({
                    "type": "request_access",
                    "session_code": code1,
                    "receiver_name": "Phone",
                    "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                })
                ws_recv.receive_json()
                inc1 = ws_prov.receive_json()
                ws_prov.send_json({"type": "approve_request", "session_code": code1, "request_id": inc1["request_id"]})
                ws_prov.receive_json()
                ws_recv.receive_json()

                # Provider re-registers on same WS -> old receiver gets peer_disconnected and relay cleaned up
                ws_prov.send_json({
                    "type": "register_provider",
                    "device_name": "Host2",
                    "platform": "windows",
                    "wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                })
                reg2 = ws_prov.receive_json()
                code2 = reg2["session_code"]
                self.assertNotEqual(code1, code2)
                disc = ws_recv.receive_json()
                self.assertEqual(disc["type"], "peer_disconnected")
                self.assertEqual(main.relay_manager.active_count(), 0)

            # Receiver requests access on code2, disconnects before approval -> approve_request returns error, no relay leak
            with client.websocket_connect("/ws/signal/recv-gone") as ws_gone:
                ws_gone.receive_json()
                ws_gone.send_json({
                    "type": "request_access",
                    "session_code": code2,
                    "receiver_name": "GonePhone",
                    "wg_pubkey": "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=",
                })
                ws_gone.receive_json()
                inc2 = ws_prov.receive_json()
                ws_gone.send_json({"type": "disconnect_session"})

            ws_prov.send_json({"type": "approve_request", "session_code": code2, "request_id": inc2["request_id"]})
            err = ws_prov.receive_json()
            self.assertEqual(err["type"], "error")
            self.assertEqual(main.relay_manager.active_count(), 0)
            self.assertEqual(len(main.sessions.sessions[code2].active_receivers), 0)

    def test_ipv6_host_header_resolution(self) -> None:
        self.assertEqual(main._resolve_relay_host({"host": "[2001:db8::1]:8000"}), "2001:db8::1")
        self.assertEqual(main._resolve_relay_host({"host": "relay.example.com:8000"}), "relay.example.com")


if __name__ == "__main__":
    unittest.main()
