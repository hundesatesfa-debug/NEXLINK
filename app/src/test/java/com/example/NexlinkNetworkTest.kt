package com.example

import com.example.network.AndroidForwarderEngine
import com.example.network.SignalingClient
import com.example.network.SignalingEvent
import com.example.network.StunClient
import com.wireguard.config.Config
import com.wireguard.config.InetAddresses
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.crypto.KeyPair
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NexlinkNetworkTest {

  @Test
  fun `stun parser decodes xor-mapped-address`() {
    val magic = 0x2112A442
    val targetIp = (196 shl 24) or (188 shl 16) or (10 shl 8) or 42
    val targetPort = 51820

    val xPort = targetPort xor ((magic ushr 16) and 0xFFFF)
    val xIp = targetIp xor magic

    val packet =
      ByteBuffer.allocate(32).apply {
        putShort(0x0101) // Binding Success Response
        putShort(12)
        putInt(magic)
        put(ByteArray(12) { 1 })
        // XOR-MAPPED-ADDRESS (0x0020), len 8
        putShort(0x0020)
        putShort(8)
        put(0)
        put(0x01) // IPv4
        putShort(xPort.toShort())
        putInt(xIp)
      }.array()

    val parsed = StunClient.parseStunResponse(packet, packet.size)
    assertEquals("196.188.10.42:51820", parsed)
  }

  @Test
  fun `wireguard crypto and config builder generates valid tunnel config`() {
    val receiverKeys = KeyPair()
    val providerKeys = KeyPair()
    assertTrue(receiverKeys.publicKey.toBase64().isNotBlank())

    val iface =
      Interface.Builder()
        .setKeyPair(receiverKeys)
        .addAddress(InetNetwork.parse("10.66.0.2/32"))
        .addDnsServer(InetAddresses.parse("1.1.1.1"))
        .setMtu(1280)
        .build()

    val peer =
      Peer.Builder()
        .parsePublicKey(providerKeys.publicKey.toBase64())
        .parseEndpoint("203.0.113.10:41002")
        .parseAllowedIPs("0.0.0.0/0")
        .setPersistentKeepalive(15)
        .build()

    val config = Config.Builder().setInterface(iface).addPeer(peer).build()
    assertEquals(1, config.peers.size)
    assertEquals("203.0.113.10:41002", config.peers[0].endpoint.get().toString())
    assertTrue(config.peers[0].allowedIps.any { it.toString() == "0.0.0.0/0" })
  }

  @Test
  fun `signaling client parses access_approved and converts http urls`() {
    assertEquals("wss://relay.nexlink.app", SignalingClient.toWebSocketUrl("https://relay.nexlink.app/"))
    assertEquals("ws://192.168.1.5:8000", SignalingClient.toWebSocketUrl("http://192.168.1.5:8000"))

    val client = SignalingClient(CoroutineScope(Dispatchers.Unconfined))
    val jsonMsg =
      """
      {
        "type": "access_approved",
        "session_code": "SH42KM",
        "session_token": "abc",
        "provider_name": "WinGateway",
        "provider_platform": "windows",
        "provider_wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "relay_endpoint": "198.51.100.2:41003",
        "assigned_tunnel_ip": "10.66.0.2/32",
        "provider_tunnel_ip": "10.66.0.1",
        "dns_servers": ["1.1.1.1", "8.8.8.8"],
        "mtu": 1280,
        "expires_at": 1799999999.0
      }
      """.trimIndent()

    val event = client.parseMessage(jsonMsg) as? SignalingEvent.AccessApproved
    assertNotNull(event)
    assertEquals("WinGateway", event?.grant?.providerName)
    assertEquals("198.51.100.2:41003", event?.grant?.relayEndpoint)
    assertEquals("wireguard_l3", event?.grant?.forwardingMode)
  }

  @Test
  fun `android forwarder blocks rfc1918 and loopback addresses while allowing public ips`() {
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("127.0.0.1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("10.0.0.1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("192.168.1.1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("172.16.5.10")))
    assertFalse(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("1.1.1.1")))
    assertFalse(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("8.8.8.8")))
  }

  @Test
  fun `signaling client parses userspace_proxy access_approved and tunnel_authorized`() {
    val client = SignalingClient(CoroutineScope(Dispatchers.Unconfined))
    val approvedJson =
      """
      {
        "type": "access_approved",
        "session_code": "AN99XY",
        "session_token": "tok_secret_123",
        "provider_name": "AndroidShashamane",
        "provider_platform": "android",
        "forwarding_mode": "userspace_proxy",
        "provider_wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "relay_endpoint": "",
        "assigned_tunnel_ip": "10.66.0.2/32",
        "provider_tunnel_ip": "10.66.0.1",
        "dns_servers": ["1.1.1.1"],
        "mtu": 1280,
        "expires_at": 1799999999.0
      }
      """.trimIndent()
    val approved = client.parseMessage(approvedJson) as? SignalingEvent.AccessApproved
    assertNotNull(approved)
    assertEquals("userspace_proxy", approved?.grant?.forwardingMode)
    assertEquals("tok_secret_123", approved?.grant?.sessionToken)

    val authJson =
      """
      {
        "type": "tunnel_authorized",
        "session_code": "AN99XY",
        "session_token": "tok_secret_123",
        "forwarding_mode": "userspace_proxy",
        "receiver_name": "WindowsLaptop",
        "receiver_platform": "windows",
        "receiver_wg_pubkey": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
        "relay_endpoint": ""
      }
      """.trimIndent()
    val authorized = client.parseMessage(authJson) as? SignalingEvent.TunnelAuthorized
    assertNotNull(authorized)
    assertEquals("userspace_proxy", authorized?.forwardingMode)
    assertEquals("tok_secret_123", authorized?.sessionToken)
    assertEquals("WindowsLaptop", authorized?.receiverName)
  }
}
