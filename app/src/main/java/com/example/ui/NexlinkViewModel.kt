package com.example.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.NexlinkSettings
import com.example.data.SettingsRepository
import com.example.network.AndroidForwarderEngine
import com.example.network.BackendHealthResult
import com.example.network.ConnectionHistoryItem
import com.example.network.ConnectionPhase
import com.example.network.ConnectionQuality
import com.example.network.DiagnosticCode
import com.example.network.DiagnosticIssue
import com.example.network.DiagnosticLogEntry
import com.example.network.DiagnosticSeverity
import com.example.network.DiagnosticsEngine
import com.example.network.IncomingRequest
import com.example.network.LiveTelemetry
import com.example.network.NativeGateway
import com.example.network.ProviderListing
import com.example.network.PublicIpVerifier
import com.example.network.QrPayloadHelper
import com.example.network.RelayProbeResult
import com.example.network.SignalingClient
import com.example.network.SignalingEvent
import com.example.network.SignalingLinkState
import com.example.network.Socks5RelayBridge
import com.example.network.StunClient
import com.example.network.TunnelGrant
import com.example.network.UplinkInfo
import com.example.network.UplinkMonitor
import com.example.network.WireGuardManager
import com.example.service.NexlinkProviderService
import com.wireguard.android.backend.Tunnel
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class NexlinkUiState(
  val uplink: UplinkInfo = UplinkInfo(),
  val settings: NexlinkSettings = NexlinkSettings(),
  val history: List<ConnectionHistoryItem> = emptyList(),
  val signalingState: SignalingLinkState = SignalingLinkState.DISCONNECTED,
  val phase: ConnectionPhase = ConnectionPhase.Idle,
  val telemetry: LiveTelemetry = LiveTelemetry(),
  val providers: List<ProviderListing> = emptyList(),
  val isLoadingProviders: Boolean = false,
  val pendingIncomingRequest: IncomingRequest? = null,
  val pendingIncomingRequests: List<IncomingRequest> = emptyList(),
  val stunEndpoint: String? = null,
  val isProbingStun: Boolean = false,
  val currentPublicIp: String? = null,
  val baselinePublicIp: String? = null,
  val isCheckingIp: Boolean = false,
  val ipError: String? = null,
  val wgPublicKey: String = "",
  val statusBanner: String? = null,
  val pendingVpnGrant: TunnelGrant? = null,
  val backendHealth: BackendHealthResult? = null,
  val isCheckingBackend: Boolean = false,
  val udpRelayProbe: RelayProbeResult? = null,
  val isProbingRelay: Boolean = false,
  val nativeGatewayAvailable: Boolean = NativeGateway.isAvailable,
  val nativeSelfTestResult: String? = null,
  val isRunningNativeTest: Boolean = false,
  val diagnosticIssues: List<DiagnosticIssue> = emptyList(),
  val diagnosticLogs: List<DiagnosticLogEntry> = emptyList(),
  val lastScannedCode: String? = null,
)

class NexlinkViewModel(application: Application) : AndroidViewModel(application) {
  private val uplinkMonitor = UplinkMonitor(application)
  private val signalingClient = SignalingClient(viewModelScope)
  private val wireGuardManager = WireGuardManager(application)
  private val settingsRepository = SettingsRepository(application)
  private val diagnostics = DiagnosticsEngine()
  private val androidForwarder = AndroidForwarderEngine(viewModelScope) { uplinkMonitor.activeNetwork() }
  private val socks5Bridge = Socks5RelayBridge(viewModelScope)

  private val _phase = MutableStateFlow<ConnectionPhase>(ConnectionPhase.Idle)
  private val _telemetry = MutableStateFlow(LiveTelemetry())
  private val _providers = MutableStateFlow<List<ProviderListing>>(emptyList())
  private val _isLoadingProviders = MutableStateFlow(false)
  private val _pendingIncomingRequests = MutableStateFlow<List<IncomingRequest>>(emptyList())
  private val _stunEndpoint = MutableStateFlow<String?>(null)
  private val _isProbingStun = MutableStateFlow(false)
  private val _currentPublicIp = MutableStateFlow<String?>(null)
  private val _baselinePublicIp = MutableStateFlow<String?>(null)
  private val _isCheckingIp = MutableStateFlow(false)
  private val _ipError = MutableStateFlow<String?>(null)
  private val _wgPublicKey = MutableStateFlow(wireGuardManager.currentPublicKey())
  private val _statusBanner = MutableStateFlow<String?>(null)
  private val _pendingVpnGrant = MutableStateFlow<TunnelGrant?>(null)
  private val _backendHealth = MutableStateFlow<BackendHealthResult?>(null)
  private val _isCheckingBackend = MutableStateFlow(false)
  private val _udpRelayProbe = MutableStateFlow<RelayProbeResult?>(null)
  private val _isProbingRelay = MutableStateFlow(false)
  private val _nativeSelfTestResult = MutableStateFlow<String?>(null)
  private val _isRunningNativeTest = MutableStateFlow(false)
  private val _lastScannedCode = MutableStateFlow<String?>(null)

  private var telemetryJob: Job? = null
  private var reconnectJob: Job? = null
  private var sessionStartMillis: Long = 0L
  private var wgConnectedAtMillis: Long = 0L
  private var handshakeWatchdogTriggered: Boolean = false
  private var baselineTotalRx: Long = 0L
  private var baselineTotalTx: Long = 0L
  private var pendingActionAfterConnect: (() -> Unit)? = null
  private var activeRole: String? = null
  private var activePeerName: String? = null
  private var activeCode: String? = null
  private var reconnectSecret: String? = null
  private val activeAuthorizedPeers = mutableListOf<SignalingEvent.TunnelAuthorized>()
  private var lastUplinkSignature: String = ""

  private val stopBroadcastReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action == NexlinkProviderService.ACTION_STOP_BROADCAST) {
          disconnectAll(notifyServer = true)
        }
      }
    }

  private val baseFlows =
    combine(
      uplinkMonitor.uplinkInfo,
      settingsRepository.settingsFlow,
      settingsRepository.historyFlow,
      signalingClient.linkState,
      _phase,
    ) { uplink, settings, history, sigState, phase ->
      NexlinkUiState(
        uplink = uplink,
        settings = settings,
        history = history,
        signalingState = sigState,
        phase = phase,
      )
    }

  private val networkFlows =
    combine(
      _telemetry,
      _providers,
      _isLoadingProviders,
      _pendingIncomingRequests,
      _stunEndpoint,
    ) { telemetry, providers, loadingProviders, incomingList, stun ->
      listOf(telemetry, providers, loadingProviders, incomingList, stun)
    }

  private val diagnosticFlows =
    combine(
      _isProbingStun,
      _currentPublicIp,
      _baselinePublicIp,
      _isCheckingIp,
      _ipError,
    ) { probing, currentIp, baselineIp, checkingIp, ipErr ->
      listOf(probing, currentIp, baselineIp, checkingIp, ipErr)
    }

  private val extraFlows =
    combine(
      _backendHealth,
      _isCheckingBackend,
      _nativeSelfTestResult,
      _isRunningNativeTest,
      _lastScannedCode,
    ) { health, checkingBackend, selfTest, runningTest, scannedCode ->
      listOf(health, checkingBackend, selfTest, runningTest, scannedCode)
    }

  private val metaFlows =
    combine(
      _wgPublicKey,
      _statusBanner,
      _pendingVpnGrant,
      _udpRelayProbe,
      _isProbingRelay,
      diagnostics.issues,
      diagnostics.logs,
    ) { arr ->
      arr
    }

  @Suppress("UNCHECKED_CAST")
  val uiState: StateFlow<NexlinkUiState> =
    combine(
      baseFlows,
      networkFlows,
      diagnosticFlows,
      extraFlows,
      metaFlows,
    ) { arr ->
      val base = arr[0] as NexlinkUiState
      val net = arr[1] as List<Any?>
      val diag = arr[2] as List<Any?>
      val extra = arr[3] as List<Any?>
      val meta = arr[4] as Array<Any?>
      val incomingList = net[3] as List<IncomingRequest>
      base.copy(
        telemetry = net[0] as LiveTelemetry,
        providers = net[1] as List<ProviderListing>,
        isLoadingProviders = net[2] as Boolean,
        pendingIncomingRequest = incomingList.firstOrNull(),
        pendingIncomingRequests = incomingList,
        stunEndpoint = net[4] as String?,
        isProbingStun = diag[0] as Boolean,
        currentPublicIp = diag[1] as String?,
        baselinePublicIp = diag[2] as String?,
        isCheckingIp = diag[3] as Boolean,
        ipError = diag[4] as String?,
        backendHealth = extra[0] as BackendHealthResult?,
        isCheckingBackend = extra[1] as Boolean,
        nativeSelfTestResult = extra[2] as String?,
        isRunningNativeTest = extra[3] as Boolean,
        lastScannedCode = extra[4] as String?,
        wgPublicKey = meta[0] as String,
        statusBanner = meta[1] as String?,
        pendingVpnGrant = meta[2] as TunnelGrant?,
        udpRelayProbe = meta[3] as RelayProbeResult?,
        isProbingRelay = meta[4] as Boolean,
        diagnosticIssues = meta[5] as List<DiagnosticIssue>,
        diagnosticLogs = meta[6] as List<DiagnosticLogEntry>,
      )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NexlinkUiState())

  init {
    uplinkMonitor.start()
    observeUplinkChanges()
    observeSignalingEvents()
    observeTunnelState()
    startTelemetryLoop()
    registerStopReceiver()
    if (!NativeGateway.isAvailable) {
      diagnostics.reportIssue(
        code = DiagnosticCode.NATIVE_GATEWAY_INIT_FAILED,
        severity = DiagnosticSeverity.WARNING,
        title = "Native WireGuard Gateway Unavailable",
        userGuidance = "L3 Android sharing requires libnexlink_wg.so; falling back to TCP/DNS userspace relay.",
        technicalDetail = NativeGateway.loadError ?: "UnsatisfiedLinkError",
      )
    } else {
      diagnostics.log(DiagnosticSeverity.INFO, "NATIVE", "libnexlink_wg.so loaded cleanly")
    }
  }

  private fun registerStopReceiver() {
    runCatching {
      ContextCompat.registerReceiver(
        getApplication(),
        stopBroadcastReceiver,
        IntentFilter(NexlinkProviderService.ACTION_STOP_BROADCAST),
        ContextCompat.RECEIVER_NOT_EXPORTED,
      )
    }
  }

  private fun observeUplinkChanges() {
    viewModelScope.launch {
      uplinkMonitor.uplinkInfo.collect { info ->
        val sig = "${info.isConnected}:${info.transportType}:${info.interfaceName}:${info.networkHandle}"
        if (lastUplinkSignature.isNotBlank() && sig != lastUplinkSignature) {
          diagnostics.log(
            DiagnosticSeverity.INFO,
            "UPLINK",
            "Network changed -> ${info.transportType.label} (${info.interfaceName}, ipv6=${info.hasGlobalIpv6})",
          )
          if (!info.isConnected && _phase.value != ConnectionPhase.Idle) {
            diagnostics.reportIssue(
              code = DiagnosticCode.CONNECTION_INTERRUPTED,
              severity = DiagnosticSeverity.WARNING,
              title = "Internet Uplink Lost",
              userGuidance = "Waiting for Wi-Fi or Mobile Data to restore so NEXLINK can recover.",
              technicalDetail = "ConnectivityManager reports no active internet transport",
            )
          } else if (info.isConnected) {
            diagnostics.clearIssue(DiagnosticCode.CONNECTION_INTERRUPTED)
            val serving = _phase.value as? ConnectionPhase.ProviderServing
            if (serving != null && serving.forwardingMode == "wireguard_l3" && NativeGateway.isAvailable) {
              NativeGateway.setActiveNetworkHandle(info.networkHandle)
              activeAuthorizedPeers.forEach { peer ->
                val ep = peer.relayEndpoint.ifBlank { peer.receiverDirectEndpoint.orEmpty() }
                val allowed =
                  if (peer.supportsIpv6 && !peer.receiverTunnelIpv6.isNullOrBlank()) {
                    "${peer.receiverTunnelIp}, ${peer.receiverTunnelIpv6}"
                  } else {
                    peer.receiverTunnelIp
                  }
                NativeGateway.updatePeer(peer.receiverWgPubkey, ep, allowed)
              }
              diagnostics.log(DiagnosticSeverity.INFO, "UPLINK", "Rebound WireGuard NAT sockets to ${info.interfaceName}")
            }
          }
        }
        lastUplinkSignature = sig
      }
    }
  }

  private fun observeTunnelState() {
    viewModelScope.launch {
      wireGuardManager.tunnelState.collect { state ->
        val p = _phase.value
        if (state == Tunnel.State.DOWN && p is ConnectionPhase.ReceiverConnected && p.forwardingMode == "wireguard_l3") {
          recordSessionEnd()
          _phase.value = ConnectionPhase.Idle
          diagnostics.log(DiagnosticSeverity.INFO, "VPN", "WireGuard VPN tunnel closed")
        }
      }
    }
  }

  private fun observeSignalingEvents() {
    viewModelScope.launch {
      signalingClient.events.collect { event ->
        when (event) {
          is SignalingEvent.Welcome -> {
            diagnostics.clearIssue(DiagnosticCode.SIGNALING_FAILURE)
            diagnostics.log(DiagnosticSeverity.INFO, "SIGNAL", "Connected to signaling server")
            if (_baselinePublicIp.value == null && event.observedIp.isNotBlank()) {
              _baselinePublicIp.value = event.observedIp
            }
            val pending = pendingActionAfterConnect
            if (pending != null) {
              pendingActionAfterConnect = null
              pending.invoke()
            } else {
              val secret = reconnectSecret
              val code = activeCode
              val role = activeRole?.lowercase()
              if (!secret.isNullOrBlank() && !code.isNullOrBlank() && (role == "provider" || role == "receiver")) {
                signalingClient.sendResumeSession(code, role, secret)
              }
            }
          }

          is SignalingEvent.ProviderRegistered -> {
            activeRole = "Provider"
            activeCode = event.sessionCode
            if (event.reconnectSecret.isNotBlank()) {
              reconnectSecret = event.reconnectSecret
            }
            sessionStartMillis = System.currentTimeMillis()
            diagnostics.clearIssue(DiagnosticCode.PROVIDER_OFFLINE)
            _phase.value =
              ConnectionPhase.ProviderAdvertising(
                sessionCode = event.sessionCode,
                expiresAtEpochSec = event.expiresAtEpochSec,
                forwardingMode = event.forwardingMode,
                supportsIpv6 = event.supportsIpv6,
              )
            startProviderForegroundService(event.sessionCode, "Code ${event.sessionCode} • Waiting for receiver")
            diagnostics.log(DiagnosticSeverity.INFO, "PROVIDER", "Session ${event.sessionCode} active (${event.forwardingMode})")
          }

          is SignalingEvent.ProvidersUpdated -> {
            _providers.value = event.providers
            _isLoadingProviders.value = false
          }

          is SignalingEvent.RequestPending -> {
            activeRole = "Receiver"
            activeCode = event.sessionCode
            if (event.reconnectSecret.isNotBlank()) {
              reconnectSecret = event.reconnectSecret
            }
            _phase.value = ConnectionPhase.ReceiverWaitingApproval(event.sessionCode, event.providerName)
          }

          is SignalingEvent.SessionResumed -> {
            diagnostics.clearIssue(DiagnosticCode.CONNECTION_INTERRUPTED)
            diagnostics.log(DiagnosticSeverity.INFO, "SIGNAL", "Resumed ${event.role} session ${event.sessionCode}")
          }

          is SignalingEvent.IncomingAccessRequest -> {
            _pendingIncomingRequests.value =
              (_pendingIncomingRequests.value.filterNot { it.requestId == event.request.requestId } + event.request)
            diagnostics.log(
              DiagnosticSeverity.INFO,
              "AUTH",
              "Incoming request from ${event.request.receiverName} (${event.request.receiverPlatform})",
            )
          }

          is SignalingEvent.AccessApproved -> {
            activeRole = "Receiver"
            activePeerName = event.grant.providerName
            activeCode = event.grant.sessionCode
            if (event.reconnectSecret.isNotBlank()) {
              reconnectSecret = event.reconnectSecret
            }
            _statusBanner.value = null
            diagnostics.clearIssue(DiagnosticCode.RECEIVER_AUTH_FAILURE)
            if (event.grant.forwardingMode == "userspace_proxy") {
              launchUserspaceProxyReceiver(event.grant)
            } else {
              requestOrStartVpnTunnel(event.grant)
            }
          }

          is SignalingEvent.AccessRejected -> {
            reconnectSecret = null
            activeCode = null
            activeRole = null
            val errCode = event.errorCode
            val diagCode =
              when (errCode) {
                "unknown_code", "expired_code", "provider_disconnected", "provider_unavailable" ->
                  DiagnosticCode.PROVIDER_OFFLINE
                "provider_busy", "access_rejected", "self_connection" ->
                  DiagnosticCode.RECEIVER_AUTH_FAILURE
                else ->
                  if (event.reason.contains("not found", ignoreCase = true) ||
                    event.reason.contains("expired", ignoreCase = true) ||
                    event.reason.contains("ended", ignoreCase = true) ||
                    event.reason.contains("offline", ignoreCase = true)
                  ) {
                    DiagnosticCode.PROVIDER_OFFLINE
                  } else {
                    DiagnosticCode.RECEIVER_AUTH_FAILURE
                  }
              }
            val title =
              when (errCode) {
                "unknown_code" -> "Session Code Not Found"
                "expired_code" -> "Session Code Expired"
                "provider_disconnected" -> "Provider Disconnected"
                "provider_unavailable" -> "Provider Unavailable"
                "provider_busy" -> "Provider Busy"
                else -> "Access Request Declined"
              }
            diagnostics.reportIssue(
              code = diagCode,
              severity = DiagnosticSeverity.ERROR,
              title = title,
              userGuidance = event.reason,
              technicalDetail = "${errCode ?: "rejected"}: ${event.reason}",
            )
            _phase.value = ConnectionPhase.Error(event.reason, diagCode)
          }

          is SignalingEvent.TunnelAuthorized -> startAuthorizedProviderForwarding(event)

          is SignalingEvent.PeerDisconnected -> {
            val curPhase = _phase.value
            val gonePub = event.receiverWgPubkey
            val remaining = event.remainingPeers ?: 0
            if (curPhase is ConnectionPhase.ProviderServing && !gonePub.isNullOrBlank()) {
              NativeGateway.removePeer(gonePub)
              activeAuthorizedPeers.removeAll { it.receiverWgPubkey == gonePub }
              diagnostics.log(DiagnosticSeverity.INFO, "PEER", event.reason)
              if (remaining > 0 && activeAuthorizedPeers.isNotEmpty()) {
                val latest = activeAuthorizedPeers.last()
                _phase.value =
                  curPhase.copy(
                    receiverName = latest.receiverName,
                    receiverPlatform = latest.receiverPlatform,
                    activeReceiverCount = activeAuthorizedPeers.size,
                  )
                startProviderForegroundService(curPhase.sessionCode, "Sharing L3 with ${activeAuthorizedPeers.size} receivers")
              } else {
                _phase.value =
                  ConnectionPhase.ProviderAdvertising(
                    sessionCode = curPhase.sessionCode,
                    expiresAtEpochSec = (System.currentTimeMillis() / 1000.0) + 3600.0,
                    forwardingMode = curPhase.forwardingMode,
                    supportsIpv6 = curPhase.supportsIpv6,
                  )
                startProviderForegroundService(curPhase.sessionCode, "Code ${curPhase.sessionCode} • Waiting for receiver")
              }
            } else {
              _pendingIncomingRequests.value = emptyList()
              _statusBanner.value = event.reason
              diagnostics.reportIssue(
                code = DiagnosticCode.PROVIDER_OFFLINE,
                severity = DiagnosticSeverity.WARNING,
                title = "Session Ended",
                userGuidance = event.reason,
                technicalDetail = event.reason,
              )
              disconnectAll(notifyServer = false)
            }
          }

          is SignalingEvent.ServerError -> {
            pendingActionAfterConnect = null
            _isLoadingProviders.value = false
            diagnostics.reportIssue(
              code = DiagnosticCode.SIGNALING_FAILURE,
              severity = DiagnosticSeverity.ERROR,
              title = "Signaling Error",
              userGuidance = event.message,
              technicalDetail = "${event.errorCode ?: "error"}: ${event.message}",
            )
            _phase.value = ConnectionPhase.Error(event.message, DiagnosticCode.SIGNALING_FAILURE)
          }

          is SignalingEvent.SocketClosed -> handleSocketClosed(event.reason)
        }
      }
    }
  }

  private fun startAuthorizedProviderForwarding(event: SignalingEvent.TunnelAuthorized) {
    val curPhase = _phase.value
    val code =
      when (curPhase) {
        is ConnectionPhase.ProviderAdvertising -> curPhase.sessionCode
        is ConnectionPhase.ProviderServing -> curPhase.sessionCode
        else -> event.sessionCode
      }
    activePeerName = event.receiverName
    if (sessionStartMillis == 0L) {
      sessionStartMillis = System.currentTimeMillis()
    }
    val serverUrl = uiState.value.settings.signalingServerUrl

    if (event.forwardingMode == "wireguard_l3" && NativeGateway.isAvailable) {
      val endpoint = event.relayEndpoint.ifBlank { event.receiverDirectEndpoint.orEmpty() }
      val allowedIps =
        if (event.supportsIpv6 && !event.receiverTunnelIpv6.isNullOrBlank()) {
          "${event.receiverTunnelIp}, ${event.receiverTunnelIpv6}"
        } else {
          event.receiverTunnelIp
        }
      val alreadyRunning = curPhase is ConnectionPhase.ProviderServing && curPhase.forwardingMode == "wireguard_l3"
      val startResult =
        if (alreadyRunning) {
          NativeGateway.updatePeer(
            peerPublicKeyBase64 = event.receiverWgPubkey,
            endpoint = endpoint,
            allowedIps = allowedIps,
          )
        } else {
          NativeGateway.startGateway(
            privateKeyBase64 = wireGuardManager.currentPrivateKeyBase64(),
            peerPublicKeyBase64 = event.receiverWgPubkey,
            endpoint = endpoint,
            listenPort = 51820,
            allowedIps = allowedIps,
          )
        }
      startResult
        .onSuccess {
          activeAuthorizedPeers.removeAll { it.receiverWgPubkey == event.receiverWgPubkey }
          activeAuthorizedPeers.add(event)
          val count = activeAuthorizedPeers.size.coerceAtLeast(event.activeReceiverCount)
          diagnostics.clearIssue(DiagnosticCode.NATIVE_GATEWAY_INIT_FAILED)
          _phase.value =
            ConnectionPhase.ProviderServing(
              sessionCode = code,
              receiverName = if (count > 1) "${event.receiverName} (+${count - 1})" else event.receiverName,
              receiverPlatform = event.receiverPlatform,
              endpoint = endpoint,
              forwardingMode = "wireguard_l3",
              supportsIpv6 = event.supportsIpv6,
              activeReceiverCount = count,
            )
          val svcLine =
            if (count > 1) "Sharing L3 WireGuard with $count receivers" else "Sharing L3 WireGuard with ${event.receiverName}"
          startProviderForegroundService(code, svcLine)
          diagnostics.log(DiagnosticSeverity.INFO, "WG_GW", "Native WireGuard gateway forwarding for ${event.receiverName} (${event.receiverTunnelIp})")
        }
        .onFailure { err ->
          val msg = err.message ?: "Failed initializing native WireGuard gateway"
          diagnostics.reportIssue(
            code = DiagnosticCode.NATIVE_GATEWAY_INIT_FAILED,
            severity = DiagnosticSeverity.ERROR,
            title = "Native Gateway Initialization Failed",
            userGuidance = "Ensure active internet permission and restart the sharing session.",
            technicalDetail = msg,
          )
          _phase.value = ConnectionPhase.Error(msg, DiagnosticCode.NATIVE_GATEWAY_INIT_FAILED)
        }
    } else {
      androidForwarder.start(
        serverBaseUrl = serverUrl,
        sessionCode = code,
        sessionToken = event.sessionToken,
        onError = { err -> _statusBanner.value = err },
      )
      _phase.value =
        ConnectionPhase.ProviderServing(
          sessionCode = code,
          receiverName = event.receiverName,
          receiverPlatform = event.receiverPlatform,
          endpoint = "Userspace Relay",
          forwardingMode = "userspace_proxy",
        )
      startProviderForegroundService(code, "Forwarding TCP/DNS for ${event.receiverName}")
    }
  }

  private fun handleSocketClosed(reason: String) {
    _isLoadingProviders.value = false
    val currentPhase = _phase.value
    val settings = uiState.value.settings
    if (currentPhase is ConnectionPhase.SignalingConnecting && reconnectSecret.isNullOrBlank()) {
      pendingActionAfterConnect = null
      val msg = "Cannot reach signaling server: $reason"
      diagnostics.reportIssue(
        code = DiagnosticCode.BACKEND_UNAVAILABLE,
        severity = DiagnosticSeverity.ERROR,
        title = "Backend Server Unavailable",
        userGuidance = "Verify the NEXLINK backend URL in Settings and ensure the server is running.",
        technicalDetail = reason,
      )
      _phase.value = ConnectionPhase.Error(msg, DiagnosticCode.BACKEND_UNAVAILABLE)
      return
    }
    if (currentPhase is ConnectionPhase.ReceiverConnected) {
      reconnectJob?.cancel()
      reconnectJob =
        viewModelScope.launch {
          delay(2_000)
          if (_phase.value is ConnectionPhase.ReceiverConnected &&
            signalingClient.linkState.value == SignalingLinkState.DISCONNECTED
          ) {
            signalingClient.connect(settings.signalingServerUrl)
          }
        }
    } else if (currentPhase !is ConnectionPhase.Idle && settings.autoReconnect && uiState.value.uplink.isConnected) {
      diagnostics.reportIssue(
        code = DiagnosticCode.CONNECTION_INTERRUPTED,
        severity = DiagnosticSeverity.WARNING,
        title = "Signaling Interrupted — Reconnecting",
        userGuidance = "Temporary interruption detected. Attempting automatic recovery...",
        technicalDetail = reason,
      )
      reconnectJob?.cancel()
      reconnectJob =
        viewModelScope.launch {
          for (attempt in 1..3) {
            delay(attempt * 2_000L)
            if (_phase.value == ConnectionPhase.Idle) return@launch
            if (uiState.value.uplink.isConnected) {
              signalingClient.connect(settings.signalingServerUrl)
              return@launch
            }
          }
          _phase.value = ConnectionPhase.Error(reason, DiagnosticCode.SIGNALING_FAILURE)
        }
    } else if (currentPhase !is ConnectionPhase.Idle) {
      diagnostics.reportIssue(
        code = DiagnosticCode.SIGNALING_FAILURE,
        severity = DiagnosticSeverity.ERROR,
        title = "Signaling Disconnected",
        userGuidance = "Lost connection to NEXLINK signaling server.",
        technicalDetail = reason,
      )
      _phase.value = ConnectionPhase.Error(reason, DiagnosticCode.SIGNALING_FAILURE)
    }
  }

  private fun startTelemetryLoop() {
    telemetryJob?.cancel()
    val (initRx, initTx) = uplinkMonitor.readDeviceTrafficTotals()
    baselineTotalRx = initRx
    baselineTotalTx = initTx

    telemetryJob =
      viewModelScope.launch {
        var prevRx = initRx
        var prevTx = initTx
        while (isActive) {
          delay(1_000)
          val phaseNow = _phase.value
          var activeFlows = 0L
          var handshakeMs = 0L

          val (rxNow, txNow) =
            when (phaseNow) {
              is ConnectionPhase.ReceiverConnected ->
                if (phaseNow.forwardingMode == "userspace_proxy") {
                  socks5Bridge.rxBytes.get() to socks5Bridge.txBytes.get()
                } else {
                  val (rx, tx, hs) = wireGuardManager.readTunnelTelemetry()
                  handshakeMs = hs
                  val ageMs = if (hs > 0L) (System.currentTimeMillis() - hs) else Long.MAX_VALUE
                  val quality =
                    when {
                      !uiState.value.uplink.isConnected -> ConnectionQuality.OFFLINE
                      hs == 0L -> ConnectionQuality.FAIR
                      ageMs < 45_000L -> ConnectionQuality.EXCELLENT
                      ageMs < 150_000L -> ConnectionQuality.GOOD
                      else -> ConnectionQuality.FAIR
                    }
                  if (phaseNow.quality != quality) {
                    _phase.value = phaseNow.copy(quality = quality)
                  }
                  if (hs > 0L || rx > 0L) {
                    if (handshakeWatchdogTriggered) {
                      handshakeWatchdogTriggered = false
                      diagnostics.clearIssue(DiagnosticCode.RELAY_UNAVAILABLE)
                    }
                  } else if (wgConnectedAtMillis > 0L &&
                    !handshakeWatchdogTriggered &&
                    System.currentTimeMillis() - wgConnectedAtMillis > 10_000L
                  ) {
                    handshakeWatchdogTriggered = true
                    diagnostics.reportIssue(
                      code = DiagnosticCode.RELAY_UNAVAILABLE,
                      severity = DiagnosticSeverity.WARNING,
                      title = "WireGuard Handshake Pending",
                      userGuidance = "No encrypted packets returned after 10s. Run UDP Relay Probe in Diagnostics to check ports 41000-41200/udp.",
                      technicalDetail = "Endpoint ${phaseNow.endpoint} has Rx=0, handshake=0 after 10s",
                    )
                  }
                  rx to tx
                }
              is ConnectionPhase.ProviderServing ->
                if (phaseNow.forwardingMode == "wireguard_l3") {
                  val st = NativeGateway.readStats()
                  activeFlows = st.activeFlows
                  st.rxBytes to st.txBytes
                } else {
                  androidForwarder.forwardedRxBytes.get() to androidForwarder.forwardedTxBytes.get()
                }
              else -> uplinkMonitor.readDeviceTrafficTotals()
            }

          val dlSpeed = (rxNow - prevRx).coerceAtLeast(0L)
          val ulSpeed = (txNow - prevTx).coerceAtLeast(0L)
          prevRx = rxNow
          prevTx = txNow

          val elapsed =
            if (sessionStartMillis > 0L && phaseNow != ConnectionPhase.Idle && phaseNow !is ConnectionPhase.Error) {
              ((System.currentTimeMillis() - sessionStartMillis) / 1000L).coerceAtLeast(0L)
            } else {
              0L
            }

          val isDirectSessionCounter =
            phaseNow is ConnectionPhase.ReceiverConnected || phaseNow is ConnectionPhase.ProviderServing
          val sessionRx =
            if (isDirectSessionCounter) rxNow else (rxNow - baselineTotalRx).coerceAtLeast(0L)
          val sessionTx =
            if (isDirectSessionCounter) txNow else (txNow - baselineTotalTx).coerceAtLeast(0L)

          _telemetry.value =
            LiveTelemetry(
              downloadBytesPerSec = dlSpeed,
              uploadBytesPerSec = ulSpeed,
              sessionRxBytes = sessionRx,
              sessionTxBytes = sessionTx,
              durationSeconds = elapsed,
              activeFlows = activeFlows,
              lastHandshakeEpochMillis = handshakeMs,
            )
        }
      }
  }

  fun refreshUplink() {
    uplinkMonitor.refresh()
  }

  fun checkBackendHealth(overrideUrl: String? = null) {
    val url = overrideUrl ?: uiState.value.settings.signalingServerUrl
    viewModelScope.launch {
      _isCheckingBackend.value = true
      _backendHealth.value = diagnostics.probeBackendHealth(url)
      _isCheckingBackend.value = false
    }
  }

  fun runNativeGatewaySelfTest() {
    viewModelScope.launch {
      _isRunningNativeTest.value = true
      val res = NativeGateway.runSelfTest()
      _nativeSelfTestResult.value = res.getOrElse { "ERR: ${it.message}" }
      res
        .onSuccess { diagnostics.log(DiagnosticSeverity.INFO, "SELF_TEST", it) }
        .onFailure {
          diagnostics.reportIssue(
            code = DiagnosticCode.NATIVE_GATEWAY_INIT_FAILED,
            severity = DiagnosticSeverity.ERROR,
            title = "Native Gateway Test Failed",
            userGuidance = "Native packet forwarding check reported an error.",
            technicalDetail = it.message ?: "Unknown native test failure",
          )
        }
      _isRunningNativeTest.value = false
    }
  }

  fun probeStunEndpoint() {
    viewModelScope.launch {
      _isProbingStun.value = true
      val ep = StunClient.discoverPublicEndpoint()
      _stunEndpoint.value = ep
      if (ep == null) {
        diagnostics.reportIssue(
          code = DiagnosticCode.RELAY_UNAVAILABLE,
          severity = DiagnosticSeverity.INFO,
          title = "Symmetric NAT / STUN Unreachable",
          userGuidance = "Direct peer STUN failed; NEXLINK will use the encrypted UDP relay automatically.",
          technicalDetail = "STUN probe to stun.l.google.com:19302 timed out",
        )
      } else {
        diagnostics.clearIssue(DiagnosticCode.RELAY_UNAVAILABLE)
        diagnostics.log(DiagnosticSeverity.INFO, "STUN", "Public UDP endpoint $ep")
      }
      _isProbingStun.value = false
    }
  }

  fun probeUdpRelay() {
    val serverUrl = uiState.value.settings.signalingServerUrl
    viewModelScope.launch {
      _isProbingRelay.value = true
      _udpRelayProbe.value = diagnostics.probeUdpRelay(serverUrl)
      _isProbingRelay.value = false
    }
  }

  fun verifyPublicIp() {
    viewModelScope.launch {
      _isCheckingIp.value = true
      _ipError.value = null
      diagnostics.probeDnsResolution()
      val socksPort = (_phase.value as? ConnectionPhase.ReceiverConnected)?.localSocksPort
      val res = PublicIpVerifier.fetchPublicIp(uiState.value.settings.signalingServerUrl, socksPort)
      res
        .onSuccess { ip ->
          _currentPublicIp.value = ip
          diagnostics.clearIssue(DiagnosticCode.FORWARDING_FAILURE)
          if (_phase.value !is ConnectionPhase.ReceiverConnected && _baselinePublicIp.value == null) {
            _baselinePublicIp.value = ip
          }
          diagnostics.log(DiagnosticSeverity.INFO, "EXIT_IP", "Verified public exit IP: $ip")
        }
        .onFailure { err ->
          val msg = err.message ?: "Public IP check failed"
          _ipError.value = msg
          diagnostics.reportIssue(
            code = DiagnosticCode.FORWARDING_FAILURE,
            severity = DiagnosticSeverity.ERROR,
            title = "Internet Forwarding Check Failed",
            userGuidance = "Traffic did not reach the internet check endpoint. Verify provider uplink.",
            technicalDetail = msg,
          )
        }
      _isCheckingIp.value = false
    }
  }

  fun refreshProviders() {
    val serverUrl = uiState.value.settings.signalingServerUrl
    if (serverUrl.isBlank()) {
      _statusBanner.value = "Configure your NEXLINK backend URL in Settings first."
      return
    }
    viewModelScope.launch {
      _isLoadingProviders.value = true
      _statusBanner.value = null
      signalingClient.fetchProvidersHttp(serverUrl)
        .onSuccess { list ->
          _providers.value = list
          diagnostics.clearIssue(DiagnosticCode.BACKEND_UNAVAILABLE)
        }
        .onFailure { err ->
          val msg = "Cannot reach signaling server: ${err.message}"
          _statusBanner.value = msg
          diagnostics.reportIssue(
            code = DiagnosticCode.BACKEND_UNAVAILABLE,
            severity = DiagnosticSeverity.ERROR,
            title = "Backend Server Unavailable",
            userGuidance = "Ensure the FastAPI backend is reachable at $serverUrl.",
            technicalDetail = err.message ?: "HTTP failure",
          )
        }
      _isLoadingProviders.value = false
    }
  }

  fun startSharingSession() {
    val state = uiState.value
    if (!state.uplink.isConnected) {
      _phase.value = ConnectionPhase.Error("No active internet connection detected.")
      return
    }
    if (state.settings.signalingServerUrl.isBlank()) {
      _phase.value =
        ConnectionPhase.Error(
          "Configure your NEXLINK backend server URL in Settings before sharing.",
          DiagnosticCode.BACKEND_UNAVAILABLE,
        )
      return
    }
    _statusBanner.value = null
    _phase.value = ConnectionPhase.SignalingConnecting
    val pubKey = wireGuardManager.rotateKeyPair()
    _wgPublicKey.value = pubKey

    val useL3 = NativeGateway.isAvailable
    val allowIpv6 = state.settings.preferIpv6 && state.uplink.hasGlobalIpv6

    viewModelScope.launch {
      val stun = StunClient.discoverPublicEndpoint()
      _stunEndpoint.value = stun
      ensureConnectedAndRun(state.settings.signalingServerUrl) {
        signalingClient.sendRegisterProvider(
          deviceName = state.settings.deviceName,
          connectionType = state.uplink.transportType.label,
          locationLabel = state.settings.locationLabel,
          wgPubkey = pubKey,
          stunEndpoint = stun,
          canForwardPackets = useL3,
          forwardingMode = if (useL3) "wireguard_l3" else "userspace_proxy",
          supportsIpv6 = allowIpv6,
          bandwidthLimitMbps = state.settings.bandwidthLimitMbps,
        )
      }
    }
  }

  fun approveIncomingRequest(request: IncomingRequest) {
    _pendingIncomingRequests.value = _pendingIncomingRequests.value.filterNot { it.requestId == request.requestId }
    signalingClient.sendApproveRequest(request.sessionCode, request.requestId)
  }

  fun rejectIncomingRequest(request: IncomingRequest) {
    _pendingIncomingRequests.value = _pendingIncomingRequests.value.filterNot { it.requestId == request.requestId }
    signalingClient.sendRejectRequest(request.sessionCode, request.requestId)
  }

  fun connectFromQrScan(rawText: String): Boolean {
    val parsed = QrPayloadHelper.parseScannedText(rawText) ?: return false
    _lastScannedCode.value = parsed.sessionCode
    viewModelScope.launch {
      val current = uiState.value.settings
      if (!parsed.serverUrl.isNullOrBlank() && parsed.serverUrl != current.signalingServerUrl) {
        settingsRepository.saveSettings(current.copy(signalingServerUrl = parsed.serverUrl))
      }
      requestAccessToProvider(parsed.sessionCode, overrideServerUrl = parsed.serverUrl)
    }
    return true
  }

  fun requestAccessToProvider(sessionCode: String, overrideServerUrl: String? = null) {
    val cleanCode = sessionCode.trim().uppercase()
    if (cleanCode.length < 4) {
      _phase.value = ConnectionPhase.Error("Enter a valid 6-character provider session code.")
      return
    }
    val curPhase = _phase.value
    if (curPhase is ConnectionPhase.SignalingConnecting || curPhase is ConnectionPhase.TunnelEstablishing) {
      return
    }
    val state = uiState.value
    val serverUrl = overrideServerUrl?.takeIf { it.isNotBlank() } ?: state.settings.signalingServerUrl
    if (serverUrl.isBlank()) {
      _phase.value =
        ConnectionPhase.Error(
          "Configure your NEXLINK backend URL in Settings or scan a provider QR code.",
          DiagnosticCode.BACKEND_UNAVAILABLE,
        )
      return
    }
    if (!state.uplink.isConnected) {
      _phase.value = ConnectionPhase.Error("An active internet connection is required to connect.")
      return
    }
    _statusBanner.value = null
    _phase.value = ConnectionPhase.SignalingConnecting
    val pubKey = wireGuardManager.rotateKeyPair()
    _wgPublicKey.value = pubKey

    viewModelScope.launch {
      if (_baselinePublicIp.value == null) {
        launch {
          PublicIpVerifier.fetchPublicIp(serverUrl)
            .onSuccess { _baselinePublicIp.value = it }
        }
      }
      val stun = StunClient.discoverPublicEndpoint()
      _stunEndpoint.value = stun
      ensureConnectedAndRun(serverUrl) {
        signalingClient.sendRequestAccess(
          sessionCode = cleanCode,
          receiverName = state.settings.deviceName,
          wgPubkey = pubKey,
          stunEndpoint = stun,
        )
      }
    }
  }

  fun prepareVpnIntent(): Intent? = wireGuardManager.prepareVpnIntent()

  private fun requestOrStartVpnTunnel(grant: TunnelGrant) {
    val consentIntent = wireGuardManager.prepareVpnIntent()
    if (consentIntent != null) {
      _pendingVpnGrant.value = grant
      _phase.value = ConnectionPhase.TunnelEstablishing(grant.providerName, grant.relayEndpoint)
    } else {
      launchWireGuardTunnel(grant)
    }
  }

  fun onVpnConsentResult(granted: Boolean) {
    val grant = _pendingVpnGrant.value
    _pendingVpnGrant.value = null
    if (granted && grant != null) {
      diagnostics.clearIssue(DiagnosticCode.VPN_PERMISSION_DENIED)
      launchWireGuardTunnel(grant)
    } else {
      val msg = "Android VPN permission was denied. Full-device routing cannot start."
      diagnostics.reportIssue(
        code = DiagnosticCode.VPN_PERMISSION_DENIED,
        severity = DiagnosticSeverity.ERROR,
        title = "VPN Permission Denied",
        userGuidance = "Tap Allow on the Android VPN request dialog so NEXLINK can route traffic.",
        technicalDetail = "VpnService.prepare returned cancelled result",
      )
      _phase.value = ConnectionPhase.Error(msg, DiagnosticCode.VPN_PERMISSION_DENIED)
      signalingClient.sendDisconnectSession()
    }
  }

  private fun launchWireGuardTunnel(grant: TunnelGrant) {
    viewModelScope.launch {
      val endpoint = grant.relayEndpoint.ifBlank { grant.providerDirectEndpoint.orEmpty() }
      _phase.value = ConnectionPhase.TunnelEstablishing(grant.providerName, endpoint)
      val result = wireGuardManager.startReceiverTunnel(grant, preferDirect = false)
      result
        .onSuccess { usedEndpoint ->
          diagnostics.clearIssue(DiagnosticCode.TUNNEL_ESTABLISHMENT_FAILED)
          sessionStartMillis = System.currentTimeMillis()
          wgConnectedAtMillis = sessionStartMillis
          handshakeWatchdogTriggered = false
          _phase.value =
            ConnectionPhase.ReceiverConnected(
              sessionCode = grant.sessionCode,
              providerName = grant.providerName,
              assignedTunnelIp = grant.assignedTunnelIp,
              endpoint = usedEndpoint,
              usingRelay = usedEndpoint == grant.relayEndpoint,
              forwardingMode = "wireguard_l3",
              supportsIpv6 = grant.supportsIpv6,
            )
          diagnostics.log(DiagnosticSeverity.INFO, "VPN", "WireGuard L3 tunnel active via $usedEndpoint")
          delay(1200)
          verifyPublicIp()
        }
        .onFailure { err ->
          val msg = "WireGuard tunnel failed: ${err.message ?: "unknown error"}"
          diagnostics.reportIssue(
            code = DiagnosticCode.TUNNEL_ESTABLISHMENT_FAILED,
            severity = DiagnosticSeverity.ERROR,
            title = "Tunnel Establishment Failed",
            userGuidance = "Check your internet connection and verify the relay ports are reachable.",
            technicalDetail = msg,
          )
          _phase.value = ConnectionPhase.Error(msg, DiagnosticCode.TUNNEL_ESTABLISHMENT_FAILED)
          signalingClient.sendDisconnectSession()
        }
    }
  }

  private fun launchUserspaceProxyReceiver(grant: TunnelGrant) {
    _phase.value = ConnectionPhase.TunnelEstablishing(grant.providerName, "Userspace Proxy Relay")
    socks5Bridge.start(
      serverBaseUrl = uiState.value.settings.signalingServerUrl,
      sessionCode = grant.sessionCode,
      sessionToken = grant.sessionToken,
      onReady = { localPort ->
        sessionStartMillis = System.currentTimeMillis()
        _phase.value =
          ConnectionPhase.ReceiverConnected(
            sessionCode = grant.sessionCode,
            providerName = grant.providerName,
            assignedTunnelIp = "127.0.0.1:$localPort",
            endpoint = "SOCKS5 Relay",
            usingRelay = true,
            forwardingMode = "userspace_proxy",
            localSocksPort = localPort,
          )
        startProviderForegroundService(grant.sessionCode, "Connected via SOCKS5 127.0.0.1:$localPort")
        viewModelScope.launch {
          delay(800)
          verifyPublicIp()
        }
      },
      onError = { err ->
        _phase.value = ConnectionPhase.Error("Userspace proxy relay failed: $err", DiagnosticCode.TUNNEL_ESTABLISHMENT_FAILED)
      },
    )
  }

  fun disconnectAll(notifyServer: Boolean = true) {
    reconnectJob?.cancel()
    viewModelScope.launch {
      recordSessionEnd()
      if (notifyServer) {
        signalingClient.sendDisconnectSession()
      }
      reconnectSecret = null
      activeAuthorizedPeers.clear()
      wgConnectedAtMillis = 0L
      handshakeWatchdogTriggered = false
      NativeGateway.stopGateway()
      androidForwarder.stop()
      socks5Bridge.stop()
      wireGuardManager.stopTunnel()
      stopProviderForegroundService()
      signalingClient.disconnect()
      _pendingIncomingRequests.value = emptyList()
      _pendingVpnGrant.value = null
      _phase.value = ConnectionPhase.Idle
      sessionStartMillis = 0L
      diagnostics.log(DiagnosticSeverity.INFO, "SESSION", "Disconnected and released resources")
    }
  }

  fun clearError() {
    if (_phase.value is ConnectionPhase.Error) {
      _phase.value = ConnectionPhase.Idle
    }
    _statusBanner.value = null
  }

  fun saveSettings(settings: NexlinkSettings) {
    viewModelScope.launch {
      settingsRepository.saveSettings(settings)
      _statusBanner.value = "Configuration saved"
      checkBackendHealth(settings.signalingServerUrl)
    }
  }

  fun completeOnboarding(settings: NexlinkSettings) {
    viewModelScope.launch {
      settingsRepository.saveSettings(settings.copy(hasCompletedOnboarding = true))
    }
  }

  fun reopenOnboarding() {
    viewModelScope.launch {
      settingsRepository.markOnboardingCompleted(false)
    }
  }

  fun clearHistory() {
    viewModelScope.launch { settingsRepository.clearHistory() }
  }

  fun clearDiagnosticLogs() {
    diagnostics.clearLogs()
  }

  private fun ensureConnectedAndRun(serverUrl: String, action: () -> Unit) {
    if (signalingClient.isConnectedTo(serverUrl)) {
      action()
    } else {
      pendingActionAfterConnect = action
      signalingClient.connect(serverUrl)
    }
  }

  private fun startProviderForegroundService(code: String, statusText: String) {
    val ctx = getApplication<Application>()
    val intent =
      Intent(ctx, NexlinkProviderService::class.java).apply {
        action = NexlinkProviderService.ACTION_START
        putExtra(NexlinkProviderService.EXTRA_SESSION_CODE, code)
        putExtra(NexlinkProviderService.EXTRA_STATUS_TEXT, statusText)
      }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      ctx.startForegroundService(intent)
    } else {
      ctx.startService(intent)
    }
  }

  private fun stopProviderForegroundService() {
    val ctx = getApplication<Application>()
    ctx.stopService(Intent(ctx, NexlinkProviderService::class.java))
  }

  private suspend fun recordSessionEnd() {
    val role = activeRole ?: return
    val code = activeCode ?: return
    val duration =
      if (sessionStartMillis > 0L) ((System.currentTimeMillis() - sessionStartMillis) / 1000L) else 0L
    if (duration > 0L) {
      val t = _telemetry.value
      settingsRepository.appendHistory(
        ConnectionHistoryItem(
          id = UUID.randomUUID().toString(),
          role = role,
          peerName = activePeerName ?: "Remote Session",
          locationLabel = uiState.value.settings.locationLabel,
          sessionCode = code,
          durationSeconds = duration,
          totalBytes = t.sessionRxBytes + t.sessionTxBytes,
          exitIpVerified = _currentPublicIp.value,
          timestampMillis = System.currentTimeMillis(),
        ),
      )
    }
    activeRole = null
    activePeerName = null
    activeCode = null
  }

  override fun onCleared() {
    super.onCleared()
    runCatching { getApplication<Application>().unregisterReceiver(stopBroadcastReceiver) }
    reconnectJob?.cancel()
    uplinkMonitor.stop()
    NativeGateway.stopGateway()
    androidForwarder.stop()
    socks5Bridge.stop()
    signalingClient.disconnect()
    telemetryJob?.cancel()
  }
}
