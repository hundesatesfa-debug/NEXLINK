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

        # wireguard_l3 supports up to 5 concurrent receivers; 2nd receiver gets 10.66.0.3/32
        self.assertEqual(len(mgr.list_available_providers()), 1)
        req2 = mgr.create_access_request(
            session_code=sess.session_code,
            receiver_client_id="and-2",
            receiver_name="Other",
            receiver_platform="android",
            receiver_wg_pubkey="PUB2",
            receiver_endpoint=None,
        )
        self.assertIsNotNone(req2)
        mgr.activate_receiver(sess.session_code, mgr.pop_pending_request(sess.session_code, req2.request_id))
        self.assertEqual(sess.active_receivers["and-1"].tunnel_ip, "10.66.0.2/32")
        self.assertEqual(sess.active_receivers["and-2"].tunnel_ip, "10.66.0.3/32")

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
        self.assertTrue(sess.is_busy)
        self.assertIsNone(
            mgr.create_access_request(
                session_code=sess.session_code,
                receiver_client_id="win-recv-2",
                receiver_name="Second",
                receiver_platform="windows",
                receiver_wg_pubkey="PUB_WIN_2",
                receiver_endpoint=None,
            )
        )

    def test_android_wireguard_l3_ipv6_registration(self) -> None:
        mgr = SessionManager(default_ttl_seconds=600)
        sess = mgr.register_provider(
            provider_client_id="and-l3-1",
            device_name="Pixel-Shashamane",
            platform="android",
            connection_type="Mobile Data",
            location_label="Shashamane",
            wg_pubkey="PUB_ANDROID_L3",
            stun_endpoint="196.188.2.9:51820",
            can_forward_packets=True,
            forwarding_mode="wireguard_l3",
            supports_ipv6=True,
        )
        self.assertTrue(sess.can_forward_packets)
        self.assertEqual(sess.forwarding_mode, "wireguard_l3")
        self.assertTrue(sess.supports_ipv6)
        pub = mgr.list_available_providers()
        self.assertEqual(pub[0]["supports_ipv6"], True)
        self.assertEqual(pub[0]["forwarding_mode"], "wireguard_l3")

    def test_inspect_session_distinguishes_all_failure_reasons(self) -> None:
        import time

        mgr = SessionManager(default_ttl_seconds=600)
        online_ids = {"prov-1"}

        # 1. Unknown code
        res_unknown = mgr.inspect_session("NOPE99", is_provider_online=lambda cid: cid in online_ids)
        self.assertEqual(res_unknown.status, "unknown_code")
        self.assertIsNone(res_unknown.session)

        # 2. Ok & provider unavailable
        sess = mgr.register_provider(
            provider_client_id="prov-1",
            device_name="WinHost",
            platform="windows",
            connection_type="Wi-Fi",
            location_label="Shashamane",
            wg_pubkey="PUB_1",
            stun_endpoint=None,
            forwarding_mode="userspace_proxy",
            can_forward_packets=False,
        )
        code = sess.session_code
        self.assertEqual(mgr.inspect_session(code, is_provider_online=lambda cid: cid in online_ids).status, "ok")

        online_ids.clear()
        res_unavail = mgr.inspect_session(code, is_provider_online=lambda cid: cid in online_ids)
        self.assertEqual(res_unavail.status, "provider_unavailable")
        online_ids.add("prov-1")

        # 3. Busy
        req = mgr.create_access_request(code, "r1", "Phone", "android", "RPUB", None)
        self.assertIsNotNone(req)
        mgr.activate_receiver(code, mgr.pop_pending_request(code, req.request_id))
        res_busy = mgr.inspect_session(code, is_provider_online=lambda cid: cid in online_ids)
        self.assertEqual(res_busy.status, "provider_busy")

        # 4. Provider disconnected tombstone
        mgr.remove_session(code, reason_status="provider_disconnected")
        res_disc = mgr.inspect_session(code, is_provider_online=lambda cid: cid in online_ids)
        self.assertEqual(res_disc.status, "provider_disconnected")

        # 5. Expired tombstone
        sess2 = mgr.register_provider(
            provider_client_id="prov-1",
            device_name="WinHost",
            platform="windows",
            connection_type="Wi-Fi",
            location_label="Shashamane",
            wg_pubkey="PUB_2",
            stun_endpoint=None,
        )
        code2 = sess2.session_code
        sess2.expires_at = time.time() - 5.0
        res_exp = mgr.inspect_session(code2, is_provider_online=lambda cid: cid in online_ids)
        self.assertEqual(res_exp.status, "expired_code")


if __name__ == "__main__":
    unittest.main()
