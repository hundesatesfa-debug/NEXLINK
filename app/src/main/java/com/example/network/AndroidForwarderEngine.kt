package com.example.network

import android.net.Network
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Non-root Android Provider forwarding engine.
 * Connects to /ws/tunnel/{sessionCode}/provider and forwards TCP streams from remote
 * Android or Windows receivers out of this phone's active Cellular/Wi-Fi uplink while
 * strictly blocking local LAN / loopback destinations.
 */
class AndroidForwarderEngine(
  private val scope: CoroutineScope,
  private val activeNetworkProvider: () -> Network?,
) {
  private val client =
    OkHttpClient.Builder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .pingInterval(20, TimeUnit.SECONDS)
      .build()

  private var webSocket: WebSocket? = null
  private val streams = ConcurrentHashMap<Int, Socket>()

  val forwardedRxBytes = AtomicLong(0L)
  val forwardedTxBytes = AtomicLong(0L)

  fun start(serverBaseUrl: String, sessionCode: String, sessionToken: String, onError: (String) -> Unit) {
    stop()
    val wsBase = SignalingClient.toWebSocketUrl(serverBaseUrl) ?: return
    val url = "$wsBase/ws/tunnel/$sessionCode/provider?token=$sessionToken"
    val request = Request.Builder().url(url).build()

    webSocket =
      client.newWebSocket(
        request,
        object : WebSocketListener() {
          override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            handleFrame(bytes.toByteArray())
          }

          override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            onError(t.message ?: "Provider tunnel stream failed")
          }

          override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closeAllSockets()
          }
        },
      )
  }

  fun stop() {
    webSocket?.close(1000, "Provider stopped")
    webSocket = null
    closeAllSockets()
    forwardedRxBytes.set(0L)
    forwardedTxBytes.set(0L)
  }

  private fun closeAllSockets() {
    streams.values.forEach { runCatching { it.close() } }
    streams.clear()
  }

  private fun handleFrame(frame: ByteArray) {
    if (frame.size < 5) return
    val buf = ByteBuffer.wrap(frame)
    val msgType = buf.get().toInt() and 0xFF
    val streamId = buf.int

    when (msgType) {
      TYPE_OPEN_TCP -> {
        if (buf.remaining() < 4) return
        val port = buf.short.toInt() and 0xFFFF
        val hostLen = buf.short.toInt() and 0xFFFF
        if (buf.remaining() < hostLen) return
        val hostBytes = ByteArray(hostLen)
        buf.get(hostBytes)
        val host = String(hostBytes, Charsets.UTF_8)
        scope.launch(Dispatchers.IO) { openUpstreamSocket(streamId, host, port) }
      }
      TYPE_DATA_TCP -> {
        val payload = ByteArray(buf.remaining())
        buf.get(payload)
        val sock = streams[streamId] ?: return
        scope.launch(Dispatchers.IO) {
          runCatching {
            val out: OutputStream = sock.getOutputStream()
            out.write(payload)
            out.flush()
            forwardedRxBytes.addAndGet(payload.size.toLong())
          }.onFailure {
            closeStream(streamId, notifyRemote = true)
          }
        }
      }
      TYPE_CLOSE_TCP -> closeStream(streamId, notifyRemote = false)
    }
  }

  private fun openUpstreamSocket(streamId: Int, host: String, port: Int) {
    try {
      val resolved = InetAddress.getAllByName(host).firstOrNull { !isBlockedTarget(it) }
      if (resolved == null) {
        sendOpenError(streamId, "Blocked private/LAN or unresolvable host")
        return
      }
      val net = activeNetworkProvider()
      val socket = net?.socketFactory?.createSocket() ?: Socket()
      socket.connect(InetSocketAddress(resolved, port), 8_000)
      streams[streamId] = socket
      sendFrame(TYPE_OPEN_TCP_OK, streamId, ByteArray(0))

      val input: InputStream = socket.getInputStream()
      val buffer = ByteArray(16_384)
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        forwardedTxBytes.addAndGet(read.toLong())
        sendFrame(TYPE_DATA_TCP, streamId, buffer.copyOf(read))
      }
    } catch (e: Exception) {
      if (!streams.containsKey(streamId)) {
        sendOpenError(streamId, e.message ?: "Connect failed")
      }
    } finally {
      closeStream(streamId, notifyRemote = true)
    }
  }

  private fun closeStream(streamId: Int, notifyRemote: Boolean) {
    streams.remove(streamId)?.let { runCatching { it.close() } }
    if (notifyRemote) {
      sendFrame(TYPE_CLOSE_TCP, streamId, ByteArray(0))
    }
  }

  private fun sendOpenError(streamId: Int, msg: String) {
    sendFrame(TYPE_OPEN_TCP_ERR, streamId, msg.toByteArray(Charsets.UTF_8))
  }

  private fun sendFrame(type: Int, streamId: Int, payload: ByteArray) {
    val frame =
      ByteBuffer.allocate(5 + payload.size).apply {
        put(type.toByte())
        putInt(streamId)
        put(payload)
      }.array()
    webSocket?.send(frame.toByteString())
  }

  companion object {
    const val TYPE_OPEN_TCP = 0x01
    const val TYPE_OPEN_TCP_OK = 0x02
    const val TYPE_OPEN_TCP_ERR = 0x03
    const val TYPE_DATA_TCP = 0x04
    const val TYPE_CLOSE_TCP = 0x05

    internal fun isBlockedTarget(addr: InetAddress): Boolean {
      if (addr.isAnyLocalAddress ||
        addr.isLoopbackAddress ||
        addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress ||
        addr.isMulticastAddress
      ) {
        return true
      }
      val raw = addr.address
      // Block IPv6 Unique Local Addresses (fc00::/7 -> fd00::/8) which Java's isSiteLocalAddress omits
      if (raw.size == 16 && (raw[0].toInt() and 0xfe) == 0xfc) {
        return true
      }
      return false
    }
  }
}
