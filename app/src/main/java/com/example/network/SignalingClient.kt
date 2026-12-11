package com.example.network

import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

sealed interface SignalingEvent {
  data class Welcome(val clientId: String, val observedIp: String) : SignalingEvent
  data class ProviderRegistered(
    val sessionCode: String,
    val forwardingMode: String,
    val supportsIpv6: Boolean,
    val expiresAtEpochSec: Double,
    val reconnectSecret: String = "",
  ) : SignalingEvent
  data class ProvidersUpdated(val providers: List<ProviderListing>) : SignalingEvent
  data class RequestPending(
    val sessionCode: String,
    val requestId: String,
    val providerName: String,
    val reconnectSecret: String = "",
  ) : SignalingEvent
  data class SessionResumed(
    val sessionCode: String,
    val role: String,
    val reconnectSecret: String,
  ) : SignalingEvent
  data class IncomingAccessRequest(val request: IncomingRequest) : SignalingEvent
  data class AccessApproved(val grant: TunnelGrant, val reconnectSecret: String = "") : SignalingEvent
  data class AccessRejected(val reason: String, val errorCode: String? = null) : SignalingEvent
  data class TunnelAuthorized(
    val sessionCode: String,
    val sessionToken: String,
    val forwardingMode: String,
    val supportsIpv6: Boolean,
    val receiverName: String,
    val receiverPlatform: String,
    val receiverWgPubkey: String,
    val receiverDirectEndpoint: String?,
    val receiverTunnelIp: String,
    val receiverTunnelIpv6: String?,
    val relayEndpoint: String,
    val activeReceiverCount: Int = 1,
  ) : SignalingEvent
  data class PeerDisconnected(
    val reason: String,
    val receiverWgPubkey: String? = null,
    val remainingPeers: Int? = null,
  ) : SignalingEvent
  data class ServerError(val message: String, val errorCode: String? = null) : SignalingEvent
  data class SocketClosed(val reason: String) : SignalingEvent
}

enum class SignalingLinkState {
  DISCONNECTED,
  CONNECTING,
  CONNECTED,
}

class SignalingClient(private val scope: CoroutineScope) {
  val clientId: String = "android-${UUID.randomUUID().toString().take(8)}"

  private val json = Json { ignoreUnknownKeys = true }
  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .pingInterval(20, TimeUnit.SECONDS)
      .build()

  private var webSocket: WebSocket? = null
  private var activeServerWsUrl: String? = null
  private var heartbeatJob: Job? = null

  private val _linkState = MutableStateFlow(SignalingLinkState.DISCONNECTED)
  val linkState: StateFlow<SignalingLinkState> = _linkState.asStateFlow()

  private val _events = MutableSharedFlow<SignalingEvent>(extraBufferCapacity = 32)
  val events: SharedFlow<SignalingEvent> = _events.asSharedFlow()

  fun isConnectedTo(serverBaseUrl: String): Boolean {
    val targetWs = toWebSocketUrl(serverBaseUrl) ?: return false
    return _linkState.value == SignalingLinkState.CONNECTED &&
      webSocket != null &&
      activeServerWsUrl == targetWs
  }

  fun connect(serverBaseUrl: String) {
    disconnect()
    val wsUrl = toWebSocketUrl(serverBaseUrl)
    if (wsUrl == null) {
      _events.tryEmit(SignalingEvent.ServerError("Invalid signaling server URL"))
      return
    }
    activeServerWsUrl = wsUrl
    _linkState.value = SignalingLinkState.CONNECTING
    val request = Request.Builder().url("$wsUrl/ws/signal/$clientId").build()

    webSocket =
      httpClient.newWebSocket(
        request,
        object : WebSocketListener() {
          override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== this@SignalingClient.webSocket) return
            _linkState.value = SignalingLinkState.CONNECTED
            startHeartbeat()
          }

          override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== this@SignalingClient.webSocket) return
            parseMessage(text)?.let { _events.tryEmit(it) }
          }

          override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== this@SignalingClient.webSocket) return
            this@SignalingClient.webSocket = null
            activeServerWsUrl = null
            _linkState.value = SignalingLinkState.DISCONNECTED
            stopHeartbeat()
            _events.tryEmit(
              SignalingEvent.SocketClosed(t.message ?: "Unable to reach signaling server"),
            )
          }

          override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@SignalingClient.webSocket) return
            this@SignalingClient.webSocket = null
            activeServerWsUrl = null
            _linkState.value = SignalingLinkState.DISCONNECTED
            stopHeartbeat()
            _events.tryEmit(SignalingEvent.SocketClosed(reason.ifBlank { "Signaling closed" }))
          }
        },
      )
  }

  fun disconnect() {
    stopHeartbeat()
    val oldSocket = webSocket
    webSocket = null
    activeServerWsUrl = null
    _linkState.value = SignalingLinkState.DISCONNECTED
    oldSocket?.close(1000, "Client closed")
  }

  fun sendRegisterProvider(
    deviceName: String,
    connectionType: String,
    locationLabel: String,
    wgPubkey: String,
    stunEndpoint: String?,
    canForwardPackets: Boolean,
    forwardingMode: String,
    supportsIpv6: Boolean,
    bandwidthLimitMbps: Int,
  ): Boolean {
    val payload =
      buildJsonObject {
        put("type", "register_provider")
        put("device_name", deviceName)
        put("platform", "android")
        put("connection_type", connectionType)
        put("location_label", locationLabel)
        put("wg_pubkey", wgPubkey)
        if (!stunEndpoint.isNullOrBlank()) put("stun_endpoint", stunEndpoint)
        put("can_forward_packets", canForwardPackets)
        put("forwarding_mode", forwardingMode)
        put("supports_ipv6", supportsIpv6)
        put("bandwidth_limit_mbps", bandwidthLimitMbps)
      }
    return send(payload)
  }

  fun sendListProviders(): Boolean = send(buildJsonObject { put("type", "list_providers") })

  fun sendRequestAccess(
    sessionCode: String,
    receiverName: String,
    wgPubkey: String,
    stunEndpoint: String?,
  ): Boolean {
    val payload =
      buildJsonObject {
        put("type", "request_access")
        put("session_code", sessionCode.trim().uppercase())
        put("receiver_name", receiverName)
        put("receiver_platform", "android")
        put("wg_pubkey", wgPubkey)
        if (!stunEndpoint.isNullOrBlank()) put("stun_endpoint", stunEndpoint)
      }
    return send(payload)
  }

  fun sendApproveRequest(sessionCode: String, requestId: String): Boolean =
    send(
      buildJsonObject {
        put("type", "approve_request")
        put("session_code", sessionCode)
        put("request_id", requestId)
      },
    )

  fun sendRejectRequest(sessionCode: String, requestId: String): Boolean =
    send(
      buildJsonObject {
        put("type", "reject_request")
        put("session_code", sessionCode)
        put("request_id", requestId)
      },
    )

  fun sendDisconnectSession(): Boolean = send(buildJsonObject { put("type", "disconnect_session") })

  fun sendResumeSession(sessionCode: String, role: String, reconnectSecret: String): Boolean =
    send(
      buildJsonObject {
        put("type", "resume_session")
        put("session_code", sessionCode.trim().uppercase())
        put("role", role.trim().lowercase())
        put("reconnect_secret", reconnectSecret)
      },
    )

  suspend fun fetchProvidersHttp(serverBaseUrl: String): Result<List<ProviderListing>> =
    withContext(Dispatchers.IO) {
      runCatching {
        val httpBase = toHttpUrl(serverBaseUrl) ?: error("Invalid server URL")
        val req = Request.Builder().url("$httpBase/api/providers").get().build()
        httpClient.newCall(req).execute().use { resp ->
          if (!resp.isSuccessful) error("HTTP ${resp.code}")
          val body = resp.body?.string() ?: error("Empty response")
          val root = json.parseToJsonElement(body).jsonObject
          parseProviderArray(root)
        }
      }
    }

  suspend fun validateSessionHttp(serverBaseUrl: String, sessionCode: String): Result<ProviderListing> =
    withContext(Dispatchers.IO) {
      runCatching {
        val httpBase = toHttpUrl(serverBaseUrl) ?: error("Invalid server URL")
        val clean = sessionCode.trim().uppercase()
        val req = Request.Builder().url("$httpBase/api/sessions/$clean").get().build()
        httpClient.newCall(req).execute().use { resp ->
          val body = resp.body?.string().orEmpty()
          if (!resp.isSuccessful) {
            val detail =
              runCatching {
                json.parseToJsonElement(body).jsonObject["detail"]?.jsonPrimitive?.content
              }.getOrNull()
            error(detail?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}")
          }
          if (body.isBlank()) error("Empty response")
          val obj = json.parseToJsonElement(body).jsonObject
          parseProviderObject(obj) ?: error("Malformed session response")
        }
      }
    }

  private fun send(obj: JsonObject): Boolean = webSocket?.send(obj.toString()) == true

  private fun startHeartbeat() {
    heartbeatJob?.cancel()
    heartbeatJob =
      scope.launch(Dispatchers.IO) {
        while (isActive) {
          delay(15_000)
          send(buildJsonObject { put("type", "heartbeat") })
        }
      }
  }

  private fun stopHeartbeat() {
    heartbeatJob?.cancel()
    heartbeatJob = null
  }

  internal fun parseMessage(raw: String): SignalingEvent? =
    runCatching {
      val root = json.parseToJsonElement(raw).jsonObject
      when (root["type"]?.jsonPrimitive?.content) {
        "welcome" ->
          SignalingEvent.Welcome(
            clientId = root["client_id"]?.jsonPrimitive?.content.orEmpty(),
            observedIp = root["observed_ip"]?.jsonPrimitive?.content.orEmpty(),
          )
        "provider_registered" ->
          SignalingEvent.ProviderRegistered(
            sessionCode = root["session_code"]?.jsonPrimitive?.content.orEmpty(),
            forwardingMode = root["forwarding_mode"]?.jsonPrimitive?.content ?: "wireguard_l3",
            supportsIpv6 = root["supports_ipv6"]?.jsonPrimitive?.booleanOrNull ?: false,
            expiresAtEpochSec = root["expires_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
            reconnectSecret = root["reconnect_secret"]?.jsonPrimitive?.content.orEmpty(),
          )
        "providers_list" -> SignalingEvent.ProvidersUpdated(parseProviderArray(root))
        "request_pending" ->
          SignalingEvent.RequestPending(
            sessionCode = root["session_code"]?.jsonPrimitive?.content.orEmpty(),
            requestId = root["request_id"]?.jsonPrimitive?.content.orEmpty(),
            providerName = root["provider_name"]?.jsonPrimitive?.content.orEmpty(),
            reconnectSecret = root["reconnect_secret"]?.jsonPrimitive?.content.orEmpty(),
          )
        "session_resumed" ->
          SignalingEvent.SessionResumed(
            sessionCode = root["session_code"]?.jsonPrimitive?.content.orEmpty(),
            role = root["role"]?.jsonPrimitive?.content.orEmpty(),
            reconnectSecret = root["reconnect_secret"]?.jsonPrimitive?.content.orEmpty(),
          )
        "incoming_request" ->
          SignalingEvent.IncomingAccessRequest(
            IncomingRequest(
              requestId = root["request_id"]?.jsonPrimitive?.content.orEmpty(),
              sessionCode = root["session_code"]?.jsonPrimitive?.content.orEmpty(),
              receiverName = root["receiver_name"]?.jsonPrimitive?.content ?: "Remote Device",
              receiverPlatform = root["receiver_platform"]?.jsonPrimitive?.content ?: "unknown",
              receiverWgPubkey = root["receiver_wg_pubkey"]?.jsonPrimitive?.content.orEmpty(),
              receiverEndpoint = root["receiver_endpoint"]?.jsonPrimitive?.content,
            ),
          )
        "access_approved" -> {
          val dnsList =
            root["dns_servers"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }
              ?: listOf("1.1.1.1", "8.8.8.8")
          val allowedIps =
            root["allowed_ips"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }
              ?: listOf("0.0.0.0/0")
          SignalingEvent.AccessApproved(
            grant =
              TunnelGrant(
                sessionCode = root["session_code"]?.jsonPrimitive?.content.orEmpty(),
                sessionToken = root["session_token"]?.jsonPrimitive?.content.orEmpty(),
                providerName = root["provider_name"]?.jsonPrimitive?.content ?: "Provider",
                providerPlatform = root["provider_platform"]?.jsonPrimitive?.content ?: "windows",
                forwardingMode = root["forwarding_mode"]?.jsonPrimitive?.content ?: "wireguard_l3",
                supportsIpv6 = root["supports_ipv6"]?.jsonPrimitive?.booleanOrNull ?: false,
                providerWgPubkey = root["provider_wg_pubkey"]?.jsonPrimitive?.content.orEmpty(),
                providerDirectEndpoint = root["provider_direct_endpoint"]?.jsonPrimitive?.content,
                relayEndpoint = root["relay_endpoint"]?.jsonPrimitive?.content.orEmpty(),
                assignedTunnelIp = root["assigned_tunnel_ip"]?.jsonPrimitive?.content ?: "10.66.0.2/32",
                assignedTunnelIpv6 = root["assigned_tunnel_ipv6"]?.jsonPrimitive?.content,
                providerTunnelIp = root["provider_tunnel_ip"]?.jsonPrimitive?.content ?: "10.66.0.1",
                providerTunnelIpv6 = root["provider_tunnel_ipv6"]?.jsonPrimitive?.content,
                allowedIps = allowedIps,
                dnsServers = dnsList,
                mtu = root["mtu"]?.jsonPrimitive?.intOrNull ?: 1280,
                expiresAtEpochSec = root["expires_at"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
              ),
            reconnectSecret = root["reconnect_secret"]?.jsonPrimitive?.content.orEmpty(),
          )
        }
        "access_rejected" ->
          SignalingEvent.AccessRejected(
            reason = root["reason"]?.jsonPrimitive?.content ?: "Request declined",
            errorCode = root["error_code"]?.jsonPrimitive?.content,
          )
        "tunnel_authorized" ->
          SignalingEvent.TunnelAuthorized(
            sessionCode = root["session_code"]?.jsonPrimitive?.content.orEmpty(),
            sessionToken = root["session_token"]?.jsonPrimitive?.content.orEmpty(),
            forwardingMode = root["forwarding_mode"]?.jsonPrimitive?.content ?: "wireguard_l3",
            supportsIpv6 = root["supports_ipv6"]?.jsonPrimitive?.booleanOrNull ?: false,
            receiverName = root["receiver_name"]?.jsonPrimitive?.content ?: "Peer",
            receiverPlatform = root["receiver_platform"]?.jsonPrimitive?.content ?: "android",
            receiverWgPubkey = root["receiver_wg_pubkey"]?.jsonPrimitive?.content.orEmpty(),
            receiverDirectEndpoint = root["receiver_direct_endpoint"]?.jsonPrimitive?.content,
            receiverTunnelIp = root["receiver_tunnel_ip"]?.jsonPrimitive?.content ?: "10.66.0.2/32",
            receiverTunnelIpv6 = root["receiver_tunnel_ipv6"]?.jsonPrimitive?.content,
            relayEndpoint = root["relay_endpoint"]?.jsonPrimitive?.content.orEmpty(),
            activeReceiverCount = root["active_receiver_count"]?.jsonPrimitive?.intOrNull ?: 1,
          )
        "peer_disconnected" ->
          SignalingEvent.PeerDisconnected(
            reason = root["reason"]?.jsonPrimitive?.content ?: "Peer disconnected",
            receiverWgPubkey = root["receiver_wg_pubkey"]?.jsonPrimitive?.content,
            remainingPeers = root["remaining_peers"]?.jsonPrimitive?.intOrNull,
          )
        "error" ->
          SignalingEvent.ServerError(
            message = root["message"]?.jsonPrimitive?.content ?: "Signaling error",
            errorCode = root["error_code"]?.jsonPrimitive?.content,
          )
        else -> null
      }
    }.getOrNull()

  private fun parseProviderArray(root: JsonObject): List<ProviderListing> {
    val arr = root["providers"]?.jsonArray ?: return emptyList()
    return arr.mapNotNull { elem -> parseProviderObject(elem.jsonObject) }
  }

  private fun parseProviderObject(obj: JsonObject): ProviderListing? {
    val code = obj["session_code"]?.jsonPrimitive?.content ?: return null
    return ProviderListing(
      sessionCode = code,
      deviceName = obj["device_name"]?.jsonPrimitive?.content ?: "Provider",
      platform = obj["platform"]?.jsonPrimitive?.content ?: "windows",
      connectionType = obj["connection_type"]?.jsonPrimitive?.content ?: "Unknown",
      locationLabel = obj["location_label"]?.jsonPrimitive?.content ?: "Remote",
      canForwardPackets = obj["can_forward_packets"]?.jsonPrimitive?.booleanOrNull ?: true,
      forwardingMode = obj["forwarding_mode"]?.jsonPrimitive?.content ?: "wireguard_l3",
      supportsIpv6 = obj["supports_ipv6"]?.jsonPrimitive?.booleanOrNull ?: false,
      bandwidthLimitMbps = obj["bandwidth_limit_mbps"]?.jsonPrimitive?.intOrNull ?: 50,
      isBusy = obj["is_busy"]?.jsonPrimitive?.booleanOrNull ?: false,
    )
  }

  companion object {
    fun toWebSocketUrl(raw: String): String? {
      val trimmed = raw.trim().removeSuffix("/")
      if (trimmed.isBlank()) return null
      return when {
        trimmed.startsWith("ws://") || trimmed.startsWith("wss://") -> trimmed
        trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
        trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
        else -> "ws://$trimmed"
      }
    }

    fun toHttpUrl(raw: String): String? {
      val trimmed = raw.trim().removeSuffix("/")
      if (trimmed.isBlank()) return null
      return when {
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("ws://") -> "http://" + trimmed.removePrefix("ws://")
        trimmed.startsWith("wss://") -> "https://" + trimmed.removePrefix("wss://")
        else -> "http://$trimmed"
      }
    }
  }
}
