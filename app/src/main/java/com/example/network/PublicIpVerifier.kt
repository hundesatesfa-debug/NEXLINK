package com.example.network

import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
private data class IpResponse(val ip: String)

/**
 * Verifies the device's real public internet exit IP over HTTPS (api.ipify.org)
 * directly through the active WireGuard VPN or via the local SOCKS5 proxy bridge.
 */
object PublicIpVerifier {
  private val json = Json { ignoreUnknownKeys = true }
  private val directClient =
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .build()

  suspend fun fetchPublicIp(
    backendHttpBaseUrl: String? = null,
    socksProxyPort: Int? = null,
  ): Result<String> =
    withContext(Dispatchers.IO) {
      val client =
        if (socksProxyPort != null) {
          directClient.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksProxyPort)))
            .build()
        } else {
          directClient
        }

      val urls = buildList {
        add("https://api.ipify.org?format=json")
        if (!backendHttpBaseUrl.isNullOrBlank()) {
          val normalized =
            backendHttpBaseUrl
              .trim()
              .removeSuffix("/")
              .replace("wss://", "https://")
              .replace("ws://", "http://")
          add("$normalized/api/ip")
        }
      }

      var lastError: Throwable? = null
      for (url in urls) {
        val attempt =
          runCatching {
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
              if (!resp.isSuccessful) error("HTTP ${resp.code}")
              val body = resp.body?.string() ?: error("Empty response")
              json.decodeFromString<IpResponse>(body).ip
            }
          }
        if (attempt.isSuccess) return@withContext attempt
        lastError = attempt.exceptionOrNull()
      }
      Result.failure(lastError ?: IllegalStateException("Unable to verify public IP"))
    }
}
