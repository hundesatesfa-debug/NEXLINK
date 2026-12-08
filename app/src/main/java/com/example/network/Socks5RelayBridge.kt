package com.example.network

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * Local SOCKS5 bridge (127.0.0.1:10808) used on Android Receiver when connecting to a
 * non-root Android Provider in userspace_proxy mode.
 */
class Socks5RelayBridge(private val scope: CoroutineScope) {
  private val client =
    OkHttpClient.Builder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .pingInterval(20, TimeUnit.SECONDS)
      .build()

  private var webSocket: WebSocket? = null
  private var serverSocket: ServerSocket? = null
  private val nextStreamId = AtomicInteger(1)
  private val localClients = ConcurrentHashMap<Int, Socket>()
  private val openWaiters = ConcurrentHashMap<Int, CompletableDeferred<String?>>()

  val rxBytes = AtomicLong(0L)
  val txBytes = AtomicLong(0L)

  fun start(
    serverBaseUrl: String,
    sessionCode: String,
    sessionToken: String,
    port: Int = DEFAULT_PORT,
    onReady: (Int) -> Unit,
    onError: (String) -> Unit,
  ) {
    stop()
    val wsBase = SignalingClient.toWebSocketUrl(serverBaseUrl) ?: run {
      onError("Invalid server URL")
      return
    }
    val url = "$wsBase/ws/tunnel/$sessionCode/receiver?token=$sessionToken"
    val request = Request.Builder().url(url).build()

    webSocket =
      client.newWebSocket(
        request,
        object : WebSocketListener() {
          override fun onOpen(webSocket: WebSocket, response: Response) {
            scope.launch(Dispatchers.IO) {
              runCatching {
                val ss = ServerSocket(port, 32, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                onReady(ss.localPort)
                while (!ss.isClosed) {
                  val clientSock = ss.accept()
                  launch(Dispatchers.IO) { handleSocksClient(clientSock) }
                }
              }.onFailure { err ->
                onError(err.message ?: "Local SOCKS5 listener failed")
              }
            }
          }

          override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            handleRemoteFrame(bytes.toByteArray())
          }

          override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            onError(t.message ?: "Tunnel stream disconnected")
          }

          override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closeAll()
          }
        },
      )
  }

  fun stop() {
    webSocket?.close(1000, "Receiver disconnected")
    webSocket = null
    closeAll()
    rxBytes.set(0L)
    txBytes.set(0L)
  }

  private fun closeAll() {
    runCatching { serverSocket?.close() }
    serverSocket = null
    localClients.values.forEach { runCatching { it.close() } }
    localClients.clear()
    openWaiters.values.forEach { it.complete("Closed") }
    openWaiters.clear()
  }

  private fun handleRemoteFrame(frame: ByteArray) {
    if (frame.size < 5) return
    val buf = ByteBuffer.wrap(frame)
    val msgType = buf.get().toInt() and 0xFF
    val streamId = buf.int

    when (msgType) {
      AndroidForwarderEngine.TYPE_OPEN_TCP_OK -> openWaiters.remove(streamId)?.complete(null)
      AndroidForwarderEngine.TYPE_OPEN_TCP_ERR -> {
        val msg = ByteArray(buf.remaining()).also { buf.get(it) }.toString(Charsets.UTF_8)
        openWaiters.remove(streamId)?.complete(msg)
      }
      AndroidForwarderEngine.TYPE_DATA_TCP -> {
        val data = ByteArray(buf.remaining()).also { buf.get(it) }
        val sock = localClients[streamId] ?: return
        scope.launch(Dispatchers.IO) {
          runCatching {
            sock.getOutputStream().apply {
              write(data)
              flush()
            }
            rxBytes.addAndGet(data.size.toLong())
          }.onFailure {
            localClients.remove(streamId)?.let { runCatching { it.close() } }
          }
        }
      }
      AndroidForwarderEngine.TYPE_CLOSE_TCP -> {
        localClients.remove(streamId)?.let { runCatching { it.close() } }
      }
    }
  }

  private suspend fun handleSocksClient(clientSock: Socket) {
    clientSock.use { sock ->
      val input: InputStream = sock.getInputStream()
      val dataIn = DataInputStream(input)
      val output: OutputStream = sock.getOutputStream()

      val ver = runCatching { dataIn.readUnsignedByte() }.getOrElse { return }
      val nMethods = runCatching { dataIn.readUnsignedByte() }.getOrElse { return }
      if (ver != 0x05 || nMethods <= 0) return
      val methods = ByteArray(nMethods)
      if (runCatching { dataIn.readFully(methods) }.isFailure) return
      output.write(byteArrayOf(0x05, 0x00)) // NO AUTH
      output.flush()

      val header = ByteArray(4)
      if (runCatching { dataIn.readFully(header) }.isFailure) return
      if (header[1].toInt() != 0x01) { // CONNECT only
        output.write(byteArrayOf(0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        return
      }

      val host: String =
        when (header[3].toInt() and 0xFF) {
          0x01 -> {
            val ipBytes = ByteArray(4)
            if (runCatching { dataIn.readFully(ipBytes) }.isFailure) return
            InetAddress.getByAddress(ipBytes).hostAddress ?: return
          }
          0x03 -> {
            val len = runCatching { dataIn.readUnsignedByte() }.getOrElse { return }
            if (len <= 0) return
            val domainBytes = ByteArray(len)
            if (runCatching { dataIn.readFully(domainBytes) }.isFailure) return
            String(domainBytes, Charsets.UTF_8)
          }
          else -> {
            output.write(byteArrayOf(0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            return
          }
        }
      val port = runCatching { dataIn.readUnsignedShort() }.getOrElse { return }

      val streamId = nextStreamId.getAndIncrement()
      val waiter = CompletableDeferred<String?>()
      openWaiters[streamId] = waiter

      val hostBytes = host.toByteArray(Charsets.UTF_8)
      val openFrame =
        ByteBuffer.allocate(9 + hostBytes.size).apply {
          put(AndroidForwarderEngine.TYPE_OPEN_TCP.toByte())
          putInt(streamId)
          putShort(port.toShort())
          putShort(hostBytes.size.toShort())
          put(hostBytes)
        }.array()
      webSocket?.send(openFrame.toByteString())

      val err = withTimeoutOrNull(10_000) { waiter.await() }
      if (err != null) {
        openWaiters.remove(streamId)
        output.write(byteArrayOf(0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        return
      }

      localClients[streamId] = sock
      output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
      output.flush()

      val buf = ByteArray(16_384)
      while (true) {
        val read = runCatching { input.read(buf) }.getOrDefault(-1)
        if (read <= 0) break
        txBytes.addAndGet(read.toLong())
        val dataFrame =
          ByteBuffer.allocate(5 + read).apply {
            put(AndroidForwarderEngine.TYPE_DATA_TCP.toByte())
            putInt(streamId)
            put(buf, 0, read)
          }.array()
        webSocket?.send(dataFrame.toByteString())
      }

      localClients.remove(streamId)
      val closeFrame =
        ByteBuffer.allocate(5).apply {
          put(AndroidForwarderEngine.TYPE_CLOSE_TCP.toByte())
          putInt(streamId)
        }.array()
      webSocket?.send(closeFrame.toByteString())
    }
  }

  companion object {
    const val DEFAULT_PORT = 10808
  }
}
