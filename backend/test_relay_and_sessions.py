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

        # Busy provider should no longer accept new requests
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

        # Provider disconnect removes entire session
        mgr.disconnect_client("win-1")
        self.assertIsNone(mgr.get_session(sess.session_code))

    def test_udp_relay_bidirectional_packet_forwarding(self) -> None:
        async def run_test() -> None:
            mgr = UdpRelayManager(bind_host="127.0.0.1", port_start=43000, port_end=43020)
            pair = await mgr.allocate_pair("SH42KM")
            try:
                loop = asyncio.get_running_loop()
                prov_fut = loop.create_future()
                recv_fut = loop.create_future()

                class PeerProto(asyncio.DatagramProtocol):
                    def __init__(self, fut):
                        self.fut = fut
                    def datagram_received(self, data, addr):
                        if not self.fut.done():
                            self.fut.set_result(data)

                p_tr, _ = await loop.create_datagram_endpoint(lambda: PeerProto(prov_fut), local_addr=("127.0.0.1", 0))
                r_tr, _ = await loop.create_datagram_endpoint(lambda: PeerProto(recv_fut), local_addr=("127.0.0.1", 0))

                p_tr.sendto(b"\x01", ("127.0.0.1", pair.provider_port))
                await asyncio.sleep(0.05)
                r_tr.sendto(b"wg-encrypted-init", ("127.0.0.1", pair.receiver_port))
                self.assertEqual(await asyncio.wait_for(prov_fut, timeout=2.0), b"wg-encrypted-init")

                p_tr.sendto(b"wg-encrypted-reply", ("127.0.0.1", pair.provider_port))
                self.assertEqual(await asyncio.wait_for(recv_fut, timeout=2.0), b"wg-encrypted-reply")

                p_tr.close()
                r_tr.close()
            finally:
                mgr.release_pair("SH42KM")

        asyncio.run(run_test())


if __name__ == "__main__":
    unittest.main()
