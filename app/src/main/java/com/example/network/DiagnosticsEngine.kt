package com.example.network

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

enum class DiagnosticCode {
  BACKEND_UNAVAILABLE,
  SIGNALING_FAILURE,
  RELAY_UNAVAILABLE,
  PROVIDER_OFFLINE,
  RECEIVER_AUTH_FAILURE,
  VPN_PERMISSION_DENIED,
  NATIVE_GATEWAY_INIT_FAILED,
  TUNNEL_ESTABLISHMENT_FAILED,
  DNS_FAILURE,
  FORWARDING_FAILURE,
  NETWORK_CHANGED,
  CONNECTION_INTERRUPTED,
}

enum class DiagnosticSeverity {
  INFO,
  WARNING,
  ERROR,
}

data class DiagnosticIssue(
  val code: DiagnosticCode,
  val severity: DiagnosticSeverity,
  val title: String,
  val userGuidance: String,
  val technicalDetail: String,
  val timestampMillis: Long = System.currentTimeMillis(),
)

data class DiagnosticLogEntry(
  val timestampText: String,
  val level: DiagnosticSeverity,
  val tag: String,
  val message: String,
)

data class BackendHealthResult(
  val reachable: Boolean,
  val latencyMs: Long = 0L,
  val activeSessions: Int = 0,
  val activeRelays: Int = 0,
  val errorMessage: String? = null,
)

data class RelayProbeResult(
  val reachable: Boolean,
  val host: String = "",
  val port: Int = 0,
  val observedEndpoint: String? = null,
  val latencyMs: Long = 0L,
  val errorMessage: String? = null,
)

/**
 * Automated diagnostics & redacted technical logger detecting backend, signaling, relay,
 * native WireGuard gateway, VPN permission, DNS, forwarding, and network-handover states.
 */
class DiagnosticsEngine {
  private val json = Json { ignoreUnknownKeys = true }
  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .build()

  private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

  private val _issues = MutableStateFlow<List<DiagnosticIssue>>(emptyList())
  val issues: StateFlow<List<DiagnosticIssue>> = _issues.asStateFlow()

  private val _logs = MutableStateFlow<List<DiagnosticLogEntry>>(emptyList())
  val logs: StateFlow<List<DiagnosticLogEntry>> = _logs.asStateFlow()

  fun log(level: DiagnosticSeverity, tag: String, rawMessage: String) {
    val sanitized = redactSecrets(rawMessage)
    val entry =
      DiagnosticLogEntry(
        timestampText = timeFormat.format(Date()),
        level = level,
        tag = tag,
        message = sanitized,
      )
    _logs.value = (listOf(entry) + _logs.value).take(120)
  }

  fun reportIssue(
    code: DiagnosticCode,
    severity: DiagnosticSeverity,
    title: String,
    userGuidance: String,
    technicalDetail: String,
  ) {
    val cleanDetail = redactSecrets(technicalDetail)
    val issue = DiagnosticIssue(code, severity, title, userGuidance, cleanDetail)
    val filtered = _issues.value.filterNot { it.code == code }
    _issues.value = (listOf(issue) + filtered).take(12)
    log(severity, code.name, "$title — $cleanDetail")
  }

  fun clearIssue(code: DiagnosticCode) {
    _issues.value = _issues.value.filterNot { it.code == code }
  }

  fun clearAllIssues() {
    _issues.value = emptyList()
  }

  fun clearLogs() {
    _logs.value = emptyList()
  }

  suspend fun probeBackendHealth(serverBaseUrl: String): BackendHealthResult =
    withContext(Dispatchers.IO) {
      val httpUrl = SignalingClient.toHttpUrl(serverBaseUrl)
      if (httpUrl == null) {
        val msg = "Backend server URL is empty or invalid"
        reportIssue(
          code = DiagnosticCode.BACKEND_UNAVAILABLE,
          severity = DiagnosticSeverity.WARNING,
          title = "Backend Not Configured",
          userGuidance = "Open Settings and enter your public NEXLINK backend server URL, or scan a provider QR code.",
          technicalDetail = msg,
        )
        return@withContext BackendHealthResult(reachable = false, errorMessage = msg)
      }

      val start = System.currentTimeMillis()
      val res =
        runCatching {
          val req = Request.Builder().url("$httpUrl/api/health").get().build()
          httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            val obj = json.parseToJsonElement(body).jsonObject
            val status = obj["status"]?.jsonPrimitive?.content
            if (status != "ok") error("Unexpected health status: $status")
            BackendHealthResult(
              reachable = true,
              latencyMs = (System.currentTimeMillis() - start).coerceAtLeast(1L),
              activeSessions = obj["active_sessions"]?.jsonPrimitive?.intOrNull ?: 0,
              activeRelays = obj["active_relays"]?.jsonPrimitive?.intOrNull ?: 0,
            )
          }
        }

      res
        .onSuccess {
          clearIssue(DiagnosticCode.BACKEND_UNAVAILABLE)
          log(DiagnosticSeverity.INFO, "HEALTH", "Backend OK (${it.latencyMs} ms, sessions=${it.activeSessions})")
        }
        .onFailure { err ->
          val detail = err.message ?: "Connection failed"
          reportIssue(
            code = DiagnosticCode.BACKEND_UNAVAILABLE,
            severity = DiagnosticSeverity.ERROR,
            title = "Backend Server Unavailable",
            userGuidance = "Check internet connectivity and ensure your NEXLINK backend is running on port 8000.",
            technicalDetail = detail,
          )
        }
        .getOrElse { BackendHealthResult(reachable = false, errorMessage = it.message) }
    }

  suspend fun probeDnsResolution(hostname: String = "one.one.one.one"): Result<String> =
    withContext(Dispatchers.IO) {
      val result =
        runCatching {
          val addrs = InetAddress.getAllByName(hostname)
          addrs.firstOrNull()?.hostAddress ?: error("No DNS records returned")
        }
      result
        .onSuccess { ip ->
          clearIssue(DiagnosticCode.DNS_FAILURE)
          log(DiagnosticSeverity.INFO, "DNS", "Resolved $hostname -> $ip")
        }
        .onFailure { err ->
          reportIssue(
            code = DiagnosticCode.DNS_FAILURE,
            severity = DiagnosticSeverity.ERROR,
            title = "DNS Resolution Failed",
            userGuidance = "DNS queries did not resolve. Check provider internet connectivity or reconnect the tunnel.",
            technicalDetail = err.message ?: "DNS lookup failed for $hostname",
          )
        }
      result
    }

  suspend fun probeUdpRelay(serverBaseUrl: String): RelayProbeResult =
    withContext(Dispatchers.IO) {
      val httpUrl = SignalingClient.toHttpUrl(serverBaseUrl)
      if (httpUrl == null) {
        return@withContext RelayProbeResult(reachable = false, errorMessage = "Backend URL not configured")
      }

      val start = System.currentTimeMillis()
      val outcome =
        runCatching {
          val ticketReq = Request.Builder().url("$httpUrl/api/relay-probe").get().build()
          val ticketObj =
            httpClient.newCall(ticketReq).execute().use { resp ->
              if (!resp.isSuccessful) error("Relay probe ticket HTTP ${resp.code}")
              json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            }

          val host = ticketObj["host"]?.jsonPrimitive?.content.orEmpty().ifBlank { error("Missing relay host") }
          val port = ticketObj["port"]?.jsonPrimitive?.intOrNull ?: error("Missing relay port")
          val nonce = ticketObj["nonce"]?.jsonPrimitive?.content.orEmpty().ifBlank { error("Missing probe nonce") }

          DatagramSocket().use { sock ->
            sock.soTimeout = 3000
            val payload = "NEXLINK_PROBE:$nonce".toByteArray(Charsets.UTF_8)
            val target = InetSocketAddress(InetAddress.getByName(host), port)
            sock.send(DatagramPacket(payload, payload.size, target))

            val recvBuf = ByteArray(512)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            sock.receive(recvPkt)
            val reply = String(recvPkt.data, 0, recvPkt.length, Charsets.UTF_8)
            if (!reply.startsWith("NEXLINK_PROBE_OK:$nonce")) {
              error("Unexpected UDP echo reply")
            }
          }

          val verifyReq = Request.Builder().url("$httpUrl/api/relay-probe/$nonce").get().build()
          val verifyObj =
            httpClient.newCall(verifyReq).execute().use { resp ->
              if (!resp.isSuccessful) error("Relay verification HTTP ${resp.code}")
              json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            }
          val verified = verifyObj["verified"]?.jsonPrimitive?.booleanOrNull == true
          if (!verified) error("Server did not record UDP probe packet")

          RelayProbeResult(
            reachable = true,
            host = host,
            port = port,
            observedEndpoint = verifyObj["observed_endpoint"]?.jsonPrimitive?.content,
            latencyMs = (System.currentTimeMillis() - start).coerceAtLeast(1L),
          )
        }

      outcome
        .onSuccess { res ->
          clearIssue(DiagnosticCode.RELAY_UNAVAILABLE)
          log(DiagnosticSeverity.INFO, "RELAY_PROBE", "UDP relay ${res.host}:${res.port} verified (${res.latencyMs} ms)")
        }
        .onFailure { err ->
          val detail = err.message ?: "UDP relay probe timed out"
          reportIssue(
            code = DiagnosticCode.RELAY_UNAVAILABLE,
            severity = DiagnosticSeverity.ERROR,
            title = "UDP Relay Ports Unreachable",
            userGuidance = "Open UDP ports 41000-41200 on the backend firewall and check NEXLINK_PUBLIC_HOST.",
            technicalDetail = detail,
          )
        }
        .getOrElse { err ->
          RelayProbeResult(reachable = false, errorMessage = err.message ?: "UDP probe failed")
        }
    }

  companion object {
    private val secretTokenRegex = Regex("(token|private_key|privHex)=([^&\\s]+)", RegexOption.IGNORE_CASE)

    fun redactSecrets(input: String): String =
      secretTokenRegex.replace(input) { m -> "${m.groupValues[1]}=[REDACTED]" }
  }
}
