package com.example.network

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Performs an RFC 5389 STUN Binding Request to discover this device's public
 * NAT-mapped reflexive IP:Port without relying on mock endpoints.
 */
object StunClient {
  private val stunServers =
    listOf(
      "stun.l.google.com" to 19302,
      "stun.cloudflare.com" to 3478,
    )

  suspend fun discoverPublicEndpoint(): String? =
    withContext(Dispatchers.IO) {
      for ((host, port) in stunServers) {
        val discovered = runCatching { queryServer(host, port) }.getOrNull()
        if (discovered != null) return@withContext discovered
      }
      null
    }

  private fun queryServer(host: String, port: Int): String? {
    val address = InetAddress.getByName(host)
    val txId = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val req =
      ByteBuffer.allocate(20).apply {
        putShort(0x0001) // Binding Request
        putShort(0x0000) // Message length
        putInt(0x2112A442) // Magic Cookie
        put(txId)
      }.array()

    DatagramSocket().use { socket ->
      socket.soTimeout = 2500
      socket.send(DatagramPacket(req, req.size, address, port))

      val buf = ByteArray(1024)
      val respPacket = DatagramPacket(buf, buf.size)
      socket.receive(respPacket)
      return parseStunResponse(buf, respPacket.length)
    }
  }

  internal fun parseStunResponse(data: ByteArray, length: Int): String? {
    if (length < 20) return null
    val buf = ByteBuffer.wrap(data, 0, length)
    buf.short // msgType
    buf.short // msgLen
    val magic = buf.int
    val txId = ByteArray(12)
    buf.get(txId)

    while (buf.remaining() >= 4) {
      val attrType = buf.short.toInt() and 0xFFFF
      val attrLen = buf.short.toInt() and 0xFFFF
      if (buf.remaining() < attrLen) break
      val attrBytes = ByteArray(attrLen)
      buf.get(attrBytes)
      // Align to 4-byte boundary
      val padding = (4 - (attrLen % 4)) % 4
      if (buf.remaining() >= padding) {
        buf.position(buf.position() + padding)
      }

      if (attrType == 0x0020 && attrLen >= 8) {
        // XOR-MAPPED-ADDRESS
        val family = attrBytes[1].toInt() and 0xFF
        if (family == 0x01) {
          val xPort =
            (((attrBytes[2].toInt() and 0xFF) shl 8) or (attrBytes[3].toInt() and 0xFF)) xor
              ((magic ushr 16) and 0xFFFF)
          val rawIp = ByteBuffer.wrap(attrBytes, 4, 4).int xor magic
          val ip =
            "${(rawIp ushr 24) and 0xFF}.${(rawIp ushr 16) and 0xFF}.${(rawIp ushr 8) and 0xFF}.${rawIp and 0xFF}"
          return "$ip:$xPort"
        }
      } else if (attrType == 0x0001 && attrLen >= 8) {
        // MAPPED-ADDRESS
        val family = attrBytes[1].toInt() and 0xFF
        if (family == 0x01) {
          val port = ((attrBytes[2].toInt() and 0xFF) shl 8) or (attrBytes[3].toInt() and 0xFF)
          val ip =
            "${attrBytes[4].toInt() and 0xFF}.${attrBytes[5].toInt() and 0xFF}.${attrBytes[6].toInt() and 0xFF}.${attrBytes[7].toInt() and 0xFF}"
          return "$ip:$port"
        }
      }
    }
    return null
  }
}
