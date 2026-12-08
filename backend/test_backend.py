import asyncio
import unittest

from fastapi.testclient import TestClient

from main import app
from session_manager import SessionManager
from udp_relay import UdpRelayManager


class TestNexlinkBackend(unittest.TestCase):
    def test_provider_approval_and_disconnect_flow(self) -> None:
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
            })
            reg = ws_prov.receive_json()
            self.assertEqual(reg["type"], "provider_registered")
            code = reg["session_code"]
            self.assertEqual(len(code), 6)

            providers_resp = client.get("/api/providers").json()
            self.assertEqual(len(providers_resp["providers"]), 1)
            self.assertEqual(providers_resp["providers"][0]["session_code"], code)

            with client.websocket_connect("/ws/signal/recv-1") as ws_recv:
                ws_recv.receive_json()  # welcome
                ws_recv.send_json({
                    "type": "request_access",
                    "session_code": code,
                    "receiver_name": "Haramaya-Pixel",
                    "receiver_platform": "android",
                    "wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                })
                pending = ws_recv.receive_json()
                self.assertEqual(pending["type"], "request_pending")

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
                self.assertIn("relay_endpoint", auth)

                approved = ws_recv.receive_json()
                self.assertEqual(approved["type"], "access_approved")
                self.assertEqual(approved["assigned_tunnel_ip"], "10.66.0.2/32")
                self.assertIn("relay_endpoint", approved)

    def test_udp_relay_forwards_packets_between_peers(self) -> None:
        async def run_test() -> None:
            mgr = UdpRelayManager(bind_host="127.0.0.1", port_start=42000, port_end=42020)
            pair = await mgr.allocate_pair("TST123")
            try:
                loop = asyncio.get_running_loop()
                prov_received = asyncio.Future()
                recv_received = asyncio.Future()

                class EchoClient(asyncio.DatagramProtocol):
                    def __init__(self, fut):
                        self.fut = fut
                        self.transport = None
                    def connection_made(self, transport):
                        self.transport = transport
                    def datagram_received(self, data, addr):
                        if not self.fut.done():
                            self.fut.set_result(data)

                p_tr, _ = await loop.create_datagram_endpoint(lambda: EchoClient(prov_received), local_addr=("127.0.0.1", 0))
                r_tr, _ = await loop.create_datagram_endpoint(lambda: EchoClient(recv_received), local_addr=("127.0.0.1", 0))

                # Provider sends initial empty registration / keepalive
                p_tr.sendto(b"\x01", ("127.0.0.1", pair.provider_port))
                r_tr.sendto(b"wg-handshake-init", ("127.0.0.1", pair.receiver_port))

                got_by_prov = await asyncio.wait_for(prov_received, timeout=2.0)
                self.assertEqual(got_by_prov, b"wg-handshake-init")

                p_tr.sendto(b"wg-handshake-resp", ("127.0.0.1", pair.provider_port))
                got_by_recv = await asyncio.wait_for(recv_received, timeout=2.0)
                self.assertEqual(got_by_recv, b"wg-handshake-resp")

                p_tr.close()
                r_tr.close()
            finally:
                mgr.release_pair("TST123")

        asyncio.run(run_test())


if __name__ == "__main__":
    unittest.main()
