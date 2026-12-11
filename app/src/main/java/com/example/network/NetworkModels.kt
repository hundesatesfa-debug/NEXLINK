package com.example.network

import kotlinx.serialization.Serializable

enum class UplinkType(val label: String) {
  WIFI("Wi-Fi"),
  CELLULAR("Mobile Data"),
  ETHERNET("Ethernet"),
  VPN_OR_OTHER("Network Uplink"),
  NONE("Offline"),
}

enum class ConnectionQuality(val label: String) {
  EXCELLENT("Excellent"),
  GOOD("Good"),
  FAIR("Fair"),
  RECONNECTING("Reconnecting"),
  OFFLINE("Offline"),
}

@Serializable
data class UplinkInfo(
  val isConnected: Boolean = false,
  val isValidatedInternet: Boolean = false,
  val transportType: UplinkType = UplinkType.NONE,
  val interfaceName: String = "—",
  val downstreamKbps: Int = 0,
  val upstreamKbps: Int = 0,
  val isMetered: Boolean = false,
  val hasGlobalIpv6: Boolean = false,
  val networkHandle: Long = 0L,
)

@Serializable
data class ProviderListing(
  val sessionCode: String,
  val deviceName: String,
  val platform: String,
  val connectionType: String,
  val locationLabel: String,
  val canForwardPackets: Boolean,
  val forwardingMode: String = "wireguard_l3",
  val supportsIpv6: Boolean = false,
  val bandwidthLimitMbps: Int,
  val isBusy: Boolean,
)

@Serializable
data class IncomingRequest(
  val requestId: String,
  val sessionCode: String,
  val receiverName: String,
  val receiverPlatform: String,
  val receiverWgPubkey: String,
  val receiverEndpoint: String? = null,
)

@Serializable
data class TunnelGrant(
  val sessionCode: String,
  val sessionToken: String,
  val providerName: String,
  val providerPlatform: String,
  val forwardingMode: String = "wireguard_l3",
  val supportsIpv6: Boolean = false,
  val providerWgPubkey: String,
  val providerDirectEndpoint: String? = null,
  val relayEndpoint: String,
  val assignedTunnelIp: String,
  val assignedTunnelIpv6: String? = null,
  val providerTunnelIp: String,
  val providerTunnelIpv6: String? = null,
  val allowedIps: List<String> = listOf("0.0.0.0/0"),
  val dnsServers: List<String>,
  val mtu: Int,
  val expiresAtEpochSec: Double,
)

@Serializable
data class ConnectionHistoryItem(
  val id: String,
  val role: String,
  val peerName: String,
  val locationLabel: String,
  val sessionCode: String,
  val durationSeconds: Long,
  val totalBytes: Long,
  val exitIpVerified: String? = null,
  val timestampMillis: Long,
)

sealed interface ConnectionPhase {
  data object Idle : ConnectionPhase
  data object SignalingConnecting : ConnectionPhase
  data class ProviderAdvertising(
    val sessionCode: String,
    val expiresAtEpochSec: Double,
    val forwardingMode: String = "wireguard_l3",
    val supportsIpv6: Boolean = false,
  ) : ConnectionPhase
  data class ProviderServing(
    val sessionCode: String,
    val receiverName: String,
    val receiverPlatform: String,
    val endpoint: String,
    val forwardingMode: String = "wireguard_l3",
    val supportsIpv6: Boolean = false,
    val activeReceiverCount: Int = 1,
  ) : ConnectionPhase
  data class ReceiverWaitingApproval(val sessionCode: String, val providerName: String) : ConnectionPhase
  data class TunnelEstablishing(val providerName: String, val endpoint: String) : ConnectionPhase
  data class ReceiverConnected(
    val sessionCode: String,
    val providerName: String,
    val assignedTunnelIp: String,
    val endpoint: String,
    val usingRelay: Boolean,
    val forwardingMode: String = "wireguard_l3",
    val supportsIpv6: Boolean = false,
    val localSocksPort: Int? = null,
    val quality: ConnectionQuality = ConnectionQuality.GOOD,
    val isReconnecting: Boolean = false,
  ) : ConnectionPhase
  data class Error(val message: String, val diagnosticCode: DiagnosticCode? = null) : ConnectionPhase
}

data class LiveTelemetry(
  val downloadBytesPerSec: Long = 0L,
  val uploadBytesPerSec: Long = 0L,
  val sessionRxBytes: Long = 0L,
  val sessionTxBytes: Long = 0L,
  val durationSeconds: Long = 0L,
  val activeFlows: Long = 0L,
  val lastHandshakeEpochMillis: Long = 0L,
)
