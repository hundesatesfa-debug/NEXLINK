package com.example

import com.example.data.NexlinkSettings
import com.example.network.AndroidForwarderEngine
import com.example.network.DiagnosticsEngine
import com.example.network.NativeGateway
import com.example.network.QrPayloadHelper
import com.example.network.SignalingClient
import com.example.network.SignalingEvent
import com.example.network.StunClient
import com.wireguard.config.Config
import com.wireguard.config.InetAddresses
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.crypto.KeyPair
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
  fun `wireguard crypto and config builder generates valid dual stack tunnel config`() {
    val receiverKeys = KeyPair()
    val providerKeys = KeyPair()
    assertTrue(receiverKeys.publicKey.toBase64().isNotBlank())

    val iface =
      Interface.Builder()
        .setKeyPair(receiverKeys)
        .addAddress(InetNetwork.parse("10.66.0.2/32"))
        .addAddress(InetNetwork.parse("fd66::2/128"))
        .addDnsServer(InetAddresses.parse("1.1.1.1"))
        .setMtu(1280)
        .build()

    val peer =
      Peer.Builder()
        .parsePublicKey(providerKeys.publicKey.toBase64())
        .parseEndpoint("203.0.113.10:41002")
        .parseAllowedIPs("0.0.0.0/0, ::/0")
        .setPersistentKeepalive(15)
        .build()

    val config = Config.Builder().setInterface(iface).addPeer(peer).build()
    assertEquals(1, config.peers.size)
    assertEquals("203.0.113.10:41002", config.peers[0].endpoint.get().toString())
    assertTrue(config.peers[0].allowedIps.any { it.toString() == "0.0.0.0/0" })
    assertTrue(config.peers[0].allowedIps.any { it.address is Inet6Address && it.mask == 0 })
  }

  @Test
  fun `signaling client parses dual stack access_approved and converts http urls`() {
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
        "supports_ipv6": true,
        "provider_wg_pubkey": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "relay_endpoint": "198.51.100.2:41003",
        "assigned_tunnel_ip": "10.66.0.2/32",
        "assigned_tunnel_ipv6": "fd66::2/128",
        "provider_tunnel_ip": "10.66.0.1",
        "provider_tunnel_ipv6": "fd66::1",
        "allowed_ips": ["0.0.0.0/0", "::/0"],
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
    assertTrue(event?.grant?.supportsIpv6 == true)
    assertEquals("fd66::2/128", event?.grant?.assignedTunnelIpv6)
    assertEquals(listOf("0.0.0.0/0", "::/0"), event?.grant?.allowedIps)
  }

  @Test
  fun `signaling client parses session resume and multi-receiver peer disconnect events`() {
    val client = SignalingClient(CoroutineScope(Dispatchers.Unconfined))

    val regJson =
      """{"type":"provider_registered","session_code":"NEX999","forwarding_mode":"wireguard_l3","supports_ipv6":true,"expires_at":1800000000.0,"reconnect_secret":"sec-prov-1"}"""
    val reg = client.parseMessage(regJson) as? SignalingEvent.ProviderRegistered
    assertNotNull(reg)
    assertEquals("NEX999", reg?.sessionCode)
    assertEquals("sec-prov-1", reg?.reconnectSecret)

    val pendJson =
      """{"type":"request_pending","session_code":"NEX999","request_id":"req-1","provider_name":"Shashamane Laptop","reconnect_secret":"sec-recv-1"}"""
    val pend = client.parseMessage(pendJson) as? SignalingEvent.RequestPending
    assertNotNull(pend)
    assertEquals("sec-recv-1", pend?.reconnectSecret)

    val resumedJson =
      """{"type":"session_resumed","session_code":"NEX999","role":"provider","reconnect_secret":"sec-prov-2"}"""
    val resumed = client.parseMessage(resumedJson) as? SignalingEvent.SessionResumed
    assertNotNull(resumed)
    assertEquals("provider", resumed?.role)
    assertEquals("sec-prov-2", resumed?.reconnectSecret)

    val discJson =
      """{"type":"peer_disconnected","reason":"Receiver left","receiver_wg_pubkey":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=","remaining_peers":2}"""
    val disc = client.parseMessage(discJson) as? SignalingEvent.PeerDisconnected
    assertNotNull(disc)
    assertEquals("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=", disc?.receiverWgPubkey)
    assertEquals(2, disc?.remainingPeers)
  }

  @Test
  fun `android forwarder blocks rfc1918 loopback ipv6 ula and mapped addresses while allowing public ips`() {
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("127.0.0.1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("10.0.0.1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("192.168.1.1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("172.16.5.10")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("fd00::1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("fd66::1")))
    assertTrue(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("::ffff:192.168.1.1")))
    assertFalse(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("1.1.1.1")))
    assertFalse(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("8.8.8.8")))
    assertFalse(AndroidForwarderEngine.isBlockedTarget(InetAddress.getByName("2606:4700:4700::1111")))
  }

  @Test
  fun `native gateway base64 to hex decodes 32 byte curve25519 key`() {
    val kp = KeyPair()
    val hex = NativeGateway.base64KeyToHex(kp.publicKey.toBase64())
    assertNotNull(hex)
    assertEquals(64, hex?.length)
    assertNull(NativeGateway.base64KeyToHex("invalid_short"))
  }

  @Test
  fun `qr payload helper encodes and parses json and bare session codes`() {
    val json = """{"code":"ab12cd","server":"https://relay.example.com"}"""
    val parsedJson = QrPayloadHelper.parseScannedText(json)
    assertNotNull(parsedJson)
    assertEquals("AB12CD", parsedJson?.sessionCode)
    assertEquals("https://relay.example.com", parsedJson?.serverUrl)

    val bare = QrPayloadHelper.parseScannedText("sh42km")
    assertNotNull(bare)
    assertEquals("SH42KM", bare?.sessionCode)

    val uri = QrPayloadHelper.encodeJoinUri("sh42km", "https://relay.example.com")
    assertTrue(uri.startsWith("nexlink://join?code=SH42KM&server="))
    assertNull(QrPayloadHelper.parseScannedText("https://random-unrelated-site.example.com"))
  }

  @Test
  fun `diagnostics redacts sensitive keys and tokens`() {
    val raw = "connect token=supersecret123&private_key=abcXYZ&privHex=deadbeef ok"
    val clean = DiagnosticsEngine.redactSecrets(raw)
    assertFalse(clean.contains("supersecret123"))
    assertFalse(clean.contains("abcXYZ"))
    assertFalse(clean.contains("deadbeef"))
    assertTrue(clean.contains("token=[REDACTED]"))
  }

  @Test
  fun `default production backend url never defaults to localhost or emulator loopback`() {
    val defaults = NexlinkSettings()
    assertFalse(defaults.signalingServerUrl.contains("127.0.0.1"))
    assertFalse(defaults.signalingServerUrl.contains("10.0.2.2"))
  }

  @Test
  fun `signaling client parses distinct rejection error codes and tracks connection url`() {
    val client = SignalingClient(CoroutineScope(Dispatchers.Unconfined))
    assertFalse(client.isConnectedTo("https://relay.example.com"))

    val cases = listOf("unknown_code", "expired_code", "provider_disconnected", "provider_busy", "provider_unavailable", "access_rejected")
    cases.forEach { code ->
      val rej =
        client.parseMessage("""{"type":"access_rejected","error_code":"$code","reason":"reason-$code"}""")
          as? SignalingEvent.AccessRejected
      assertNotNull(rej)
      assertEquals(code, rej?.errorCode)
      assertEquals("reason-$code", rej?.reason)
    }

    val err =
      client.parseMessage("""{"type":"error","error_code":"receiver_offline","message":"Receiver disconnected before approval"}""")
        as? SignalingEvent.ServerError
    assertNotNull(err)
    assertEquals("receiver_offline", err?.errorCode)
    assertEquals("Receiver disconnected before approval", err?.message)
  }
}
