package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.network.ConnectionPhase
import com.example.network.ConnectionQuality
import com.example.ui.NexlinkUiState
import com.example.ui.components.PublicIpVerificationCard
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryMetricCard
import com.example.ui.components.formatBytes
import com.example.ui.components.formatDuration
import com.example.ui.components.formatRate
import com.example.ui.theme.MonoFontFamily

@Composable
fun ActiveConnectionScreen(
  state: NexlinkUiState,
  onVerifyIp: () -> Unit,
  onDisconnect: () -> Unit,
  onNavigateBack: () -> Unit,
  onNavigateToShare: () -> Unit,
  onNavigateToReceive: () -> Unit,
  modifier: Modifier = Modifier,
) {
  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("active_back_button"),
          ) {
            Icon(imageVector = Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
          }
          Text(text = "Active Connection", style = MaterialTheme.typography.headlineSmall)
        }
        StatusPill(phase = state.phase)
      }
    }

    when (val p = state.phase) {
      is ConnectionPhase.ReceiverConnected -> {
        item {
          SessionSummaryBanner(
            roleTitle = "Receiving Remote Internet",
            peerName = p.providerName,
            sessionCode = p.sessionCode,
            endpoint = p.endpoint,
            engineLabel = if (p.forwardingMode == "wireguard_l3") "WireGuard L3 VPN" else "Userspace SOCKS5 Relay",
            supportsIpv6 = p.supportsIpv6,
            quality = p.quality,
            tunnelIp = p.assignedTunnelIp,
          )
        }
        item {
          TelemetryGrid(state = state, isProviderL3 = false)
        }
        item {
          PublicIpVerificationCard(
            baselineIp = state.baselinePublicIp,
            currentIp = state.currentPublicIp,
            isChecking = state.isCheckingIp,
            ipError = state.ipError,
            isTunnelActive = true,
            onVerify = onVerifyIp,
          )
        }
        item {
          DisconnectActionButton(onDisconnect = onDisconnect)
        }
      }

      is ConnectionPhase.ProviderServing -> {
        item {
          SessionSummaryBanner(
            roleTitle = "Sharing Internet Gateway",
            peerName = "${p.receiverName} (${p.receiverPlatform})",
            sessionCode = p.sessionCode,
            endpoint = p.endpoint,
            engineLabel = if (p.forwardingMode == "wireguard_l3") "Native WireGuard L3 NAT" else "Userspace TCP+DNS Proxy",
            supportsIpv6 = p.supportsIpv6,
            quality = ConnectionQuality.EXCELLENT,
            tunnelIp = "10.66.0.1 -> 10.66.0.2",
          )
        }
        item {
          TelemetryGrid(state = state, isProviderL3 = p.forwardingMode == "wireguard_l3")
        }
        item {
          PublicIpVerificationCard(
            baselineIp = state.baselinePublicIp,
            currentIp = state.currentPublicIp,
            isChecking = state.isCheckingIp,
            ipError = state.ipError,
            isTunnelActive = false,
            onVerify = onVerifyIp,
          )
        }
        item {
          DisconnectActionButton(onDisconnect = onDisconnect)
        }
      }

      is ConnectionPhase.ProviderAdvertising -> {
        item {
          SessionSummaryBanner(
            roleTitle = "Sharing Session Ready",
            peerName = "Waiting for receiver to scan or enter code",
            sessionCode = p.sessionCode,
            endpoint = state.stunEndpoint ?: "Relay Standby",
            engineLabel = if (p.forwardingMode == "wireguard_l3") "WireGuard L3 Ready" else "Userspace Relay Ready",
            supportsIpv6 = p.supportsIpv6,
            quality = ConnectionQuality.GOOD,
            tunnelIp = "10.66.0.1",
          )
        }
        item { DisconnectActionButton(onDisconnect = onDisconnect) }
      }

      is ConnectionPhase.ReceiverWaitingApproval,
      is ConnectionPhase.TunnelEstablishing,
      ConnectionPhase.SignalingConnecting -> {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
          ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Text("Negotiating Encrypted Session...", style = MaterialTheme.typography.titleMedium)
              Text(
                text = "NEXLINK is configuring signaling, STUN NAT mapping, and WireGuard keys.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              DisconnectActionButton(onDisconnect = onDisconnect)
            }
          }
        }
      }

      else -> {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
          ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
              Text("No Active Tunnel or Sharing Session", style = MaterialTheme.typography.titleMedium)
              Text(
                text = "Start sharing your uplink or connect to a remote provider to monitor live speed, data usage, and exit IP here.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                  onClick = onNavigateToShare,
                  modifier = Modifier.weight(1f).minimumInteractiveComponentSize(),
                ) {
                  Icon(imageVector = Icons.Outlined.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Share")
                }
                Button(
                  onClick = onNavigateToReceive,
                  modifier = Modifier.weight(1f).minimumInteractiveComponentSize(),
                ) {
                  Icon(imageVector = Icons.Outlined.Public, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text("Receive")
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SessionSummaryBanner(
  roleTitle: String,
  peerName: String,
  sessionCode: String,
  endpoint: String,
  engineLabel: String,
  supportsIpv6: Boolean,
  quality: ConnectionQuality,
  tunnelIp: String,
) {
  val qualityColor =
    when (quality) {
      ConnectionQuality.EXCELLENT, ConnectionQuality.GOOD -> MaterialTheme.colorScheme.secondary
      ConnectionQuality.FAIR, ConnectionQuality.RECONNECTING -> MaterialTheme.colorScheme.tertiary
      ConnectionQuality.OFFLINE -> MaterialTheme.colorScheme.error
    }

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f)),
  ) {
    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(text = roleTitle, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = qualityColor.copy(alpha = 0.16f),
        ) {
          Text(
            text = "Quality: ${quality.label}",
            style = MaterialTheme.typography.labelMedium,
            color = qualityColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
          )
        }
      }
      Text(text = peerName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
      Text(
        text = "Code $sessionCode • $engineLabel${if (supportsIpv6) " • IPv4+IPv6" else " • IPv4"}",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Text(
        text = "Tunnel $tunnelIp  ->  $endpoint",
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun TelemetryGrid(state: NexlinkUiState, isProviderL3: Boolean) {
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      TelemetryMetricCard(
        title = "Download",
        value = formatRate(state.telemetry.downloadBytesPerSec),
        subtitle = "Rx ${formatBytes(state.telemetry.sessionRxBytes)}",
        icon = Icons.Outlined.Download,
        accentColor = MaterialTheme.colorScheme.primary,
        modifier = Modifier.weight(1f),
      )
      TelemetryMetricCard(
        title = "Upload",
        value = formatRate(state.telemetry.uploadBytesPerSec),
        subtitle = "Tx ${formatBytes(state.telemetry.sessionTxBytes)}",
        icon = Icons.Outlined.Upload,
        accentColor = MaterialTheme.colorScheme.secondary,
        modifier = Modifier.weight(1f),
      )
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      TelemetryMetricCard(
        title = "Total Usage",
        value = formatBytes(state.telemetry.sessionRxBytes + state.telemetry.sessionTxBytes),
        subtitle = "Duration ${formatDuration(state.telemetry.durationSeconds)}",
        icon = Icons.Outlined.DataUsage,
        accentColor = MaterialTheme.colorScheme.tertiary,
        modifier = Modifier.weight(1f),
      )
      val fifthTitle = if (isProviderL3) "Active NAT Flows" else "WireGuard Handshake"
      val fifthValue =
        if (isProviderL3) {
          state.telemetry.activeFlows.toString()
        } else if (state.telemetry.lastHandshakeEpochMillis > 0L) {
          val ageSec = ((System.currentTimeMillis() - state.telemetry.lastHandshakeEpochMillis) / 1000L).coerceAtLeast(0L)
          "${ageSec}s ago"
        } else {
          "Pending"
        }
      TelemetryMetricCard(
        title = fifthTitle,
        value = fifthValue,
        subtitle = "ChaCha20-Poly1305",
        icon = if (isProviderL3) Icons.Outlined.Hub else Icons.Outlined.Lock,
        accentColor = MaterialTheme.colorScheme.primary,
        modifier = Modifier.weight(1f),
      )
    }
  }
}

@Composable
private fun DisconnectActionButton(onDisconnect: () -> Unit) {
  Button(
    onClick = onDisconnect,
    modifier =
      Modifier.fillMaxWidth().height(54.dp).minimumInteractiveComponentSize().testTag("active_disconnect_button"),
    shape = RoundedCornerShape(16.dp),
    colors =
      ButtonDefaults.buttonColors(
        containerColor = MaterialTheme.colorScheme.error,
        contentColor = MaterialTheme.colorScheme.onError,
      ),
  ) {
    Icon(imageVector = Icons.Outlined.Timer, contentDescription = null, modifier = Modifier.size(18.dp))
    Spacer(modifier = Modifier.width(8.dp))
    Text(stringResource(R.string.action_disconnect))
  }
}
