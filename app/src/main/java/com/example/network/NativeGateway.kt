package com.example.network

import android.util.Base64

data class NativeGatewayStats(
  val rxBytes: Long = 0L,
  val txBytes: Long = 0L,
  val activeFlows: Long = 0L,
  val isRunning: Boolean = false,
)

/**
 * JNI interface to `libnexlink_wg.so` (Go wireguard-go + dual-stack IPv4/IPv6 gVisor NAT gateway).
 * Compiled with Android NDK for arm64-v8a, armeabi-v7a, x86_64, and x86.
 */
object NativeGateway {
  var isAvailable: Boolean = false
    private set

  var loadError: String? = null
    private set

  init {
    try {
      System.loadLibrary("nexlink_wg")
      isAvailable = true
      loadError = null
    } catch (t: Throwable) {
      isAvailable = false
      loadError = t.message ?: "Failed to load libnexlink_wg.so"
    }
  }

  private external fun nativeSetNetworkHandle(handle: Long)

  private external fun nativeStartGateway(
    privHex: String,
    peerPubHex: String,
    endpoint: String,
    listenPort: Int,
    allowedIps: String,
    localIpv4: String,
    localIpv6: String,
  ): String?

  private external fun nativeUpdatePeer(
    peerPubHex: String,
    endpoint: String,
    allowedIps: String,
  ): String?

  private external fun nativeRemovePeer(peerPubHex: String): String?

  private external fun nativeStopGateway()

  private external fun nativeGetStats(): LongArray

  private external fun nativeRunSelfTest(): String

  fun setActiveNetworkHandle(handle: Long) {
    if (!isAvailable) return
    runCatching { nativeSetNetworkHandle(handle) }
  }

  fun startGateway(
    privateKeyBase64: String,
    peerPublicKeyBase64: String,
    endpoint: String,
    listenPort: Int = 51820,
    allowedIps: String = "10.66.0.2/32",
    localIpv4: String = "10.66.0.1",
    localIpv6: String = "fd66::1",
  ): Result<Unit> {
    if (!isAvailable) {
      return Result.failure(IllegalStateException(loadError ?: "Native gateway library unavailable"))
    }
    val privHex = base64KeyToHex(privateKeyBase64)
      ?: return Result.failure(IllegalArgumentException("Invalid local private key"))
    val peerHex = base64KeyToHex(peerPublicKeyBase64).orEmpty()

    val err =
      runCatching {
        nativeStartGateway(privHex, peerHex, endpoint, listenPort, allowedIps, localIpv4, localIpv6)
      }.getOrElse { it.message ?: "JNI error starting native gateway" }

    return if (err == null) Result.success(Unit) else Result.failure(IllegalStateException(err))
  }

  fun updatePeer(
    peerPublicKeyBase64: String,
    endpoint: String,
    allowedIps: String = "10.66.0.2/32",
  ): Result<Unit> {
    if (!isAvailable) {
      return Result.failure(IllegalStateException(loadError ?: "Native gateway library unavailable"))
    }
    val peerHex = base64KeyToHex(peerPublicKeyBase64).orEmpty()
    val err =
      runCatching { nativeUpdatePeer(peerHex, endpoint, allowedIps) }
        .getOrElse { it.message ?: "JNI error updating peer" }
    return if (err == null) Result.success(Unit) else Result.failure(IllegalStateException(err))
  }

  fun removePeer(peerPublicKeyBase64: String): Result<Unit> {
    if (!isAvailable) {
      return Result.failure(IllegalStateException(loadError ?: "Native gateway library unavailable"))
    }
    val peerHex = base64KeyToHex(peerPublicKeyBase64).orEmpty()
    val err = runCatching { nativeRemovePeer(peerHex) }.getOrElse { it.message ?: "JNI error removing peer" }
    return if (err == null) Result.success(Unit) else Result.failure(IllegalStateException(err))
  }

  fun stopGateway() {
    if (!isAvailable) return
    runCatching { nativeStopGateway() }
  }

  fun readStats(): NativeGatewayStats {
    if (!isAvailable) return NativeGatewayStats()
    return runCatching {
      val arr = nativeGetStats()
      if (arr.size >= 4) {
        NativeGatewayStats(
          rxBytes = arr[0].coerceAtLeast(0L),
          txBytes = arr[1].coerceAtLeast(0L),
          activeFlows = arr[2].coerceAtLeast(0L),
          isRunning = arr[3] == 1L,
        )
      } else {
        NativeGatewayStats()
      }
    }.getOrDefault(NativeGatewayStats())
  }

  fun runSelfTest(): Result<String> {
    if (!isAvailable) {
      return Result.failure(IllegalStateException(loadError ?: "libnexlink_wg.so not loaded"))
    }
    return runCatching {
      val res = nativeRunSelfTest()
      if (res.startsWith("OK:")) res else error(res)
    }
  }

  internal fun base64KeyToHex(b64: String): String? {
    val trimmed = b64.trim()
    if (trimmed.isBlank()) return null
    val bytes =
      runCatching { java.util.Base64.getDecoder().decode(trimmed) }
        .recoverCatching { Base64.decode(trimmed, Base64.DEFAULT) }
        .getOrNull() ?: return null
    if (bytes.size != 32) return null
    return bytes.joinToString("") { "%02x".format(it) }
  }
}
