package com.example.network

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
 * or the configured backend /api/ip endpoint to confirm tunnel exit routing.
 */
object PublicIpVerifier {
  private val json = Json { ignoreUnknownKeys = true }
  private val client =
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .build()

  suspend fun fetchPublicIp(backendHttpBaseUrl: String? = null): Result<String> =
    withContext(Dispatchers.IO) {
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
