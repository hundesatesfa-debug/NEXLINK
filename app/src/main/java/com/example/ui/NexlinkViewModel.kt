package com.example.ui

import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.NexlinkSettings
import com.example.data.SettingsRepository
import com.example.network.AndroidForwarderEngine
import com.example.network.ConnectionHistoryItem
import com.example.network.ConnectionPhase
import com.example.network.IncomingRequest
import com.example.network.LiveTelemetry
import com.example.network.ProviderListing
import com.example.network.PublicIpVerifier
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
import kotlinx.coroutines.flow.asStateFlow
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
  val stunEndpoint: String? = null,
  val isProbingStun: Boolean = false,
  val currentPublicIp: String? = null,
  val baselinePublicIp: String? = null,
  val isCheckingIp: Boolean = false,
  val ipError: String? = null,
  val wgPublicKey: String = "",
  val statusBanner: String? = null,
  val pendingVpnGrant: TunnelGrant? = null,
)

class NexlinkViewModel(application: Application) : AndroidViewModel(application) {
  private val uplinkMonitor = UplinkMonitor(application)
  private val signalingClient = SignalingClient(viewModelScope)
  private val wireGuardManager = WireGuardManager(application)
  private val settingsRepository = SettingsRepository(application)
  private val androidForwarder = AndroidForwarderEngine(viewModelScope) { uplinkMonitor.activeNetwork() }
  private val socks5Bridge = Socks5RelayBridge(viewModelScope)

  private val _phase = MutableStateFlow<ConnectionPhase>(ConnectionPhase.Idle)
  private val _telemetry = MutableStateFlow(LiveTelemetry())
  private val _providers = MutableStateFlow<List<ProviderListing>>(emptyList())
  private val _isLoadingProviders = MutableStateFlow(false)
  private val _pendingIncoming = MutableStateFlow<IncomingRequest?>(null)
  private val _stunEndpoint = MutableStateFlow<String?>(null)
  private val _isProbingStun = MutableStateFlow(false)
  private val _currentPublicIp = MutableStateFlow<String?>(null)
  private val _baselinePublicIp = MutableStateFlow<String?>(null)
  private val _isCheckingIp = MutableStateFlow(false)
  private val _ipError = MutableStateFlow<String?>(null)
  private val _wgPublicKey = MutableStateFlow(wireGuardManager.currentPublicKey())
  private val _statusBanner = MutableStateFlow<String?>(null)
  private val _pendingVpnGrant = MutableStateFlow<TunnelGrant?>(null)

  private var telemetryJob: Job? = null
  private var sessionStartMillis: Long = 0L
  private var baselineTotalRx: Long = 0L
  private var baselineTotalTx: Long = 0L
  private var pendingActionAfterConnect: (() -> Unit)? = null
  private var activeRole: String? = null
  private var activePeerName: String? = null
  private var activeCode: String? = null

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
      _pendingIncoming,
      _stunEndpoint,
    ) { telemetry, providers, loadingProviders, incoming, stun ->
      listOf(telemetry, providers, loadingProviders, incoming, stun)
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

  @Suppress("UNCHECKED_CAST")
  val uiState: StateFlow<NexlinkUiState> =
    combine(
      baseFlows,
      networkFlows,
      diagnosticFlows,
      _wgPublicKey,
      _statusBanner,
      _pendingVpnGrant,
    ) { arr ->
      val base = arr[0] as NexlinkUiState
      val net = arr[1] as List<Any?>
      val diag = arr[2] as List<Any?>
      base.copy(
        telemetry = net[0] as LiveTelemetry,
        providers = net[1] as List<ProviderListing>,
        isLoadingProviders = net[2] as Boolean,
        pendingIncomingRequest = net[3] as IncomingRequest?,
        stunEndpoint = net[4] as String?,
        isProbingStun = diag[0] as Boolean,
        currentPublicIp = diag[1] as String?,
        baselinePublicIp = diag[2] as String?,
        isCheckingIp = diag[3] as Boolean,
        ipError = diag[4] as String?,
        wgPublicKey = arr[3] as String,
        statusBanner = arr[4] as String?,
        pendingVpnGrant = arr[5] as TunnelGrant?,
      )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NexlinkUiState())

  init {
    uplinkMonitor.start()
    observeSignalingEvents()
    observeTunnelState()
    startTelemetryLoop()
  }

  private fun observeTunnelState() {
    viewModelScope.launch {
      wireGuardManager.tunnelState.collect { state ->
        if (state == Tunnel.State.DOWN && _phase.value is ConnectionPhase.ReceiverConnected) {
          recordSessionEnd()
          _phase.value = ConnectionPhase.Idle
        }
      }
    }
  }

  private fun observeSignalingEvents() {
    viewModelScope.launch {
      signalingClient.events.collect { event ->
        when (event) {
          is SignalingEvent.Welcome -> {
            if (_baselinePublicIp.value == null && event.observedIp.isNotBlank()) {
              _baselinePublicIp.value = event.observedIp
            }
            pendingActionAfterConnect?.invoke()
            pendingActionAfterConnect = null
          }

          is SignalingEvent.ProviderRegistered -> {
            activeRole = "Provider"
            activeCode = event.sessionCode
            sessionStartMillis = System.currentTimeMillis()
            _phase.value = ConnectionPhase.ProviderAdvertising(event.sessionCode, event.expiresAtEpochSec)
            startProviderForegroundService(event.sessionCode, "Code ${event.sessionCode} • Waiting for peer")
          }

          is SignalingEvent.ProvidersUpdated -> {
            _providers.value = event.providers
            _isLoadingProviders.value = false
          }

          is SignalingEvent.RequestPending -> {
            _phase.value = ConnectionPhase.ReceiverWaitingApproval(event.sessionCode, event.providerName)
          }

          is SignalingEvent.IncomingAccessRequest -> {
            _pendingIncoming.value = event.request
          }

          is SignalingEvent.AccessApproved -> {
            activeRole = "Receiver"
            activePeerName = event.grant.providerName
            activeCode = event.grant.sessionCode
            _statusBanner.value = null
            if (event.grant.forwardingMode == "userspace_proxy") {
              launchUserspaceProxyReceiver(event.grant)
            } else {
              requestOrStartVpnTunnel(event.grant)
            }
          }

          is SignalingEvent.AccessRejected -> {
            _phase.value = ConnectionPhase.Error(event.reason)
          }

          is SignalingEvent.TunnelAuthorized -> {
            val code = ( _phase.value as? ConnectionPhase.ProviderAdvertising )?.sessionCode ?: event.sessionCode
            activePeerName = event.receiverName
            sessionStartMillis = System.currentTimeMillis()
            androidForwarder.start(
              serverBaseUrl = uiState.value.settings.signalingServerUrl,
              sessionCode = code,
              sessionToken = event.sessionToken,
              onError = { err -> _statusBanner.value = err },
            )
            _phase.value =
              ConnectionPhase.ProviderServing(
                sessionCode = code,
                receiverName = event.receiverName,
                receiverPlatform = event.receiverPlatform,
                endpoint = "Proxy Relay (${event.forwardingMode})",
              )
            startProviderForegroundService(code, "Forwarding TCP/DNS for ${event.receiverName}")
          }

          is SignalingEvent.PeerDisconnected -> {
            _pendingIncoming.value = null
            _statusBanner.value = event.reason
            disconnectAll(notifyServer = false)
          }

          is SignalingEvent.ServerError -> {
            _isLoadingProviders.value = false
            _phase.value = ConnectionPhase.Error(event.message)
          }

          is SignalingEvent.SocketClosed -> {
            _isLoadingProviders.value = false
            val currentPhase = _phase.value
            if (currentPhase is ConnectionPhase.ReceiverConnected) {
              // Network switched onto tun0; reconnect signaling quietly over the tunnel
              launch {
                delay(2_000)
                if (_phase.value is ConnectionPhase.ReceiverConnected &&
                  signalingClient.linkState.value == SignalingLinkState.DISCONNECTED
                ) {
                  signalingClient.connect(uiState.value.settings.signalingServerUrl)
                }
              }
            } else if (currentPhase !is ConnectionPhase.Idle) {
              _phase.value = ConnectionPhase.Error(event.reason)
            }
          }
        }
      }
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
          val (rxNow, txNow) =
            when (val p = phaseNow) {
              is ConnectionPhase.ReceiverConnected ->
                if (p.forwardingMode == "userspace_proxy") {
                  socks5Bridge.rxBytes.get() to socks5Bridge.txBytes.get()
                } else {
                  wireGuardManager.readTunnelTrafficBytes()
                }
              is ConnectionPhase.ProviderServing ->
                androidForwarder.forwardedRxBytes.get() to androidForwarder.forwardedTxBytes.get()
              else -> uplinkMonitor.readDeviceTrafficTotals()
            }

          val dlSpeed = (rxNow - prevRx).coerceAtLeast(0L)
          val ulSpeed = (txNow - prevTx).coerceAtLeast(0L)
          prevRx = rxNow
          prevTx = txNow

          val elapsed =
            if (sessionStartMillis > 0L && phaseNow != ConnectionPhase.Idle) {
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
            )
        }
      }
  }

  fun refreshUplink() {
    uplinkMonitor.refresh()
  }

  fun probeStunEndpoint() {
    viewModelScope.launch {
      _isProbingStun.value = true
      _stunEndpoint.value = StunClient.discoverPublicEndpoint()
      _isProbingStun.value = false
    }
  }

  fun verifyPublicIp() {
    viewModelScope.launch {
      _isCheckingIp.value = true
      _ipError.value = null
      val socksPort = (_phase.value as? ConnectionPhase.ReceiverConnected)?.localSocksPort
      val res = PublicIpVerifier.fetchPublicIp(uiState.value.settings.signalingServerUrl, socksPort)
      res
        .onSuccess { ip ->
          _currentPublicIp.value = ip
          if (_phase.value !is ConnectionPhase.ReceiverConnected && _baselinePublicIp.value == null) {
            _baselinePublicIp.value = ip
          }
        }
        .onFailure { err ->
          _ipError.value = err.message ?: "Public IP check failed"
        }
      _isCheckingIp.value = false
    }
  }

  fun refreshProviders() {
    val serverUrl = uiState.value.settings.signalingServerUrl
    viewModelScope.launch {
      _isLoadingProviders.value = true
      _statusBanner.value = null
      signalingClient.fetchProvidersHttp(serverUrl)
        .onSuccess { list -> _providers.value = list }
        .onFailure { err ->
          _statusBanner.value = "Cannot reach signaling server: ${err.message}"
        }
      _isLoadingProviders.value = false
    }
  }

  fun startSharingSession() {
    val state = uiState.value
    if (!state.uplink.isConnected) {
      _phase.value = ConnectionPhase.Error("No active internet uplink detected on this device.")
      return
    }
    _statusBanner.value = null
    _phase.value = ConnectionPhase.SignalingConnecting
    val pubKey = wireGuardManager.rotateKeyPair()
    _wgPublicKey.value = pubKey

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
          canForwardPackets = false, // Raw L3 kernel NAT requires root or Go NDK .so
          forwardingMode = "userspace_proxy",
          bandwidthLimitMbps = state.settings.bandwidthLimitMbps,
        )
      }
    }
  }

  fun approveIncomingRequest(request: IncomingRequest) {
    _pendingIncoming.value = null
    signalingClient.sendApproveRequest(request.sessionCode, request.requestId)
  }

  fun rejectIncomingRequest(request: IncomingRequest) {
    _pendingIncoming.value = null
    signalingClient.sendRejectRequest(request.sessionCode, request.requestId)
  }

  fun requestAccessToProvider(sessionCode: String) {
    val cleanCode = sessionCode.trim().uppercase()
    if (cleanCode.length < 4) {
      _phase.value = ConnectionPhase.Error("Enter a valid 6-character provider session code.")
      return
    }
    val state = uiState.value
    if (!state.uplink.isConnected) {
      _phase.value = ConnectionPhase.Error("An internet connection is required to reach the signaling server.")
      return
    }
    _statusBanner.value = null
    _phase.value = ConnectionPhase.SignalingConnecting
    val pubKey = wireGuardManager.rotateKeyPair()
    _wgPublicKey.value = pubKey

    viewModelScope.launch {
      // Capture baseline public IP before enabling VPN so user can compare before/after
      if (_baselinePublicIp.value == null) {
        PublicIpVerifier.fetchPublicIp(state.settings.signalingServerUrl)
          .onSuccess { _baselinePublicIp.value = it }
      }
      val stun = StunClient.discoverPublicEndpoint()
      _stunEndpoint.value = stun
      ensureConnectedAndRun(state.settings.signalingServerUrl) {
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
      launchWireGuardTunnel(grant)
    } else {
      _phase.value = ConnectionPhase.Error("Android VPN permission was denied. Tunnel cannot route traffic.")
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
          sessionStartMillis = System.currentTimeMillis()
          _phase.value =
            ConnectionPhase.ReceiverConnected(
              sessionCode = grant.sessionCode,
              providerName = grant.providerName,
              assignedTunnelIp = grant.assignedTunnelIp,
              endpoint = usedEndpoint,
              usingRelay = usedEndpoint == grant.relayEndpoint,
            )
          // Automatically verify public IP through the newly established tunnel
          delay(1200)
          verifyPublicIp()
        }
        .onFailure { err ->
          _phase.value =
            ConnectionPhase.Error("WireGuard tunnel failed: ${err.message ?: "unknown error"}")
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
        viewModelScope.launch {
          delay(800)
          verifyPublicIp()
        }
      },
      onError = { err ->
        _phase.value = ConnectionPhase.Error("Userspace proxy relay failed: $err")
      },
    )
  }

  fun disconnectAll(notifyServer: Boolean = true) {
    viewModelScope.launch {
      recordSessionEnd()
      if (notifyServer) {
        signalingClient.sendDisconnectSession()
      }
      androidForwarder.stop()
      socks5Bridge.stop()
      wireGuardManager.stopTunnel()
      stopProviderForegroundService()
      signalingClient.disconnect()
      _pendingIncoming.value = null
      _pendingVpnGrant.value = null
      _phase.value = ConnectionPhase.Idle
      sessionStartMillis = 0L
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
      _statusBanner.value = "Network settings saved"
    }
  }

  fun clearHistory() {
    viewModelScope.launch { settingsRepository.clearHistory() }
  }

  private fun ensureConnectedAndRun(serverUrl: String, action: () -> Unit) {
    if (signalingClient.linkState.value == SignalingLinkState.CONNECTED) {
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
    uplinkMonitor.stop()
    androidForwarder.stop()
    socks5Bridge.stop()
    signalingClient.disconnect()
    telemetryJob?.cancel()
  }
}
