import asyncio
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from session_manager import SessionManager
from udp_relay import UdpRelayManager


class TestSessionAndRelayCore(unittest.TestCase):
    def test_session_lifecycle_approval_and_disconnect(self) -> None:
        mgr = SessionManager(default_ttl_seconds=600)
        sess = mgr.register_provider(
            provider_client_id="win-1",
            device_name="Shashamane-Win11",
            platform="windows",
            connection_type="Wi-Fi",
            location_label="Shashamane",
            wg_pubkey="PUBKEY_PROV",
            stun_endpoint="196.188.1.1:51820",
        )
        self.assertEqual(len(sess.session_code), 6)
        self.assertEqual(len(mgr.list_available_providers()), 1)

        req = mgr.create_access_request(
            session_code=sess.session_code,
            receiver_client_id="and-1",
            receiver_name="Haramaya-Phone",
            receiver_platform="android",
            receiver_wg_pubkey="PUBKEY_RECV",
            receiver_endpoint=None,
        )
        self.assertIsNotNone(req)
        popped = mgr.pop_pending_request(sess.session_code, req.request_id)
        self.assertIsNotNone(popped)
        mgr.activate_receiver(sess.session_code, popped)

        self.assertEqual(len(mgr.list_available_providers()), 0)
        self.assertIsNone(
            mgr.create_access_request(
                session_code=sess.session_code,
                receiver_client_id="and-2",
                receiver_name="Other",
                receiver_platform="android",
                receiver_wg_pubkey="PUB2",
                receiver_endpoint=None,
            )
        )

        mgr.disconnect_client("win-1")
        self.assertIsNone(mgr.get_session(sess.session_code))

    def test_udp_relay_bidirectional_packet_forwarding(self) -> None:
        async def run_test() -> None:
            mgr = UdpRelayManager(bind_host="127.0.0.1", port_start=43000, port_end=43020)
            pair = await mgr.allocate_pair("SH42KM")
            try:
                loop = asyncio.get_running_loop()
                prov_q: asyncio.Queue[bytes] = asyncio.Queue()
                recv_q: asyncio.Queue[bytes] = asyncio.Queue()

                class PeerProto(asyncio.DatagramProtocol):
                    def __init__(self, q: asyncio.Queue[bytes]):
                        self.q = q
                    def datagram_received(self, data, addr):
                        self.q.put_nowait(data)

                p_tr, _ = await loop.create_datagram_endpoint(lambda: PeerProto(prov_q), local_addr=("127.0.0.1", 0))
                r_tr, _ = await loop.create_datagram_endpoint(lambda: PeerProto(recv_q), local_addr=("127.0.0.1", 0))

                # Receiver initiates WireGuard handshake
                r_tr.sendto(b"wg-handshake-init", ("127.0.0.1", pair.receiver_port))
                await asyncio.sleep(0.05)

                # Provider sends response/keepalive -> receives buffered init and sends reply
                p_tr.sendto(b"wg-handshake-resp", ("127.0.0.1", pair.provider_port))

                self.assertEqual(await asyncio.wait_for(prov_q.get(), timeout=2.0), b"wg-handshake-init")
                self.assertEqual(await asyncio.wait_for(recv_q.get(), timeout=2.0), b"wg-handshake-resp")

                p_tr.close()
                r_tr.close()
            finally:
                mgr.release_pair("SH42KM")

        asyncio.run(run_test())

    def test_userspace_proxy_registration_and_session_token(self) -> None:
        mgr = SessionManager(default_ttl_seconds=600)
        sess = mgr.register_provider(
            provider_client_id="and-prov-1",
            device_name="Android-Shashamane",
            platform="android",
            connection_type="Mobile Data",
            location_label="Shashamane",
            wg_pubkey="PUB_ANDROID",
            stun_endpoint="196.188.2.2:51820",
            can_forward_packets=False,
            forwarding_mode="userspace_proxy",
        )
        self.assertEqual(sess.forwarding_mode, "userspace_proxy")
        self.assertFalse(sess.can_forward_packets)
        public_list = mgr.list_available_providers()
        self.assertEqual(len(public_list), 1)
        self.assertEqual(public_list[0]["forwarding_mode"], "userspace_proxy")

        req = mgr.create_access_request(
            session_code=sess.session_code,
            receiver_client_id="win-recv-1",
            receiver_name="Windows-Haramaya",
            receiver_platform="windows",
            receiver_wg_pubkey="PUB_WIN",
            receiver_endpoint=None,
        )
        self.assertIsNotNone(req)
        popped = mgr.pop_pending_request(sess.session_code, req.request_id)
        self.assertIsNotNone(popped)
        sess.session_token = "tok_test_value"
        mgr.activate_receiver(sess.session_code, popped)
        self.assertEqual(sess.session_token, "tok_test_value")
        self.assertIsNotNone(sess.active_receiver)
        self.assertEqual(sess.active_receiver.platform, "windows")


if __name__ == "__main__":
    unittest.main()
