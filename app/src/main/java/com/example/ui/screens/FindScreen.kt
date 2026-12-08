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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.network.ConnectionPhase
import com.example.network.ProviderListing
import com.example.ui.NexlinkUiState
import com.example.ui.components.PublicIpVerificationCard
import com.example.ui.components.TelemetryMetricCard
import com.example.ui.components.formatBytes
import com.example.ui.components.formatDuration
import com.example.ui.components.formatRate
import com.example.ui.theme.MonoFontFamily

@Composable
fun FindScreen(
  state: NexlinkUiState,
  onRequestAccess: (String) -> Unit,
  onRefreshProviders: () -> Unit,
  onDisconnect: () -> Unit,
  onVerifyIp: () -> Unit,
  onClearError: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var sessionCodeInput by rememberSaveable { mutableStateOf("") }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = "Find Remote Internet",
          style = MaterialTheme.typography.headlineSmall,
        )
        Text(
          text = "Connect over WireGuard VPN to a remote Windows or gateway provider.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    // Active Connection / Connecting / Error Status
    when (val p = state.phase) {
      is ConnectionPhase.ReceiverConnected -> {
        item {
          ConnectedTunnelCard(
            phase = p,
            state = state,
            onDisconnect = onDisconnect,
          )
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
      }
      is ConnectionPhase.ReceiverWaitingApproval -> {
        item {
          ProgressBannerCard(
            title = stringResource(R.string.status_waiting_approval),
            subtitle = "Requested access to ${p.providerName} (${p.sessionCode}). Waiting for provider approval...",
            onCancel = onDisconnect,
          )
        }
      }
      is ConnectionPhase.TunnelEstablishing -> {
        item {
          ProgressBannerCard(
            title = stringResource(R.string.status_connecting),
            subtitle = "Negotiating WireGuard handshake with ${p.providerName} via ${p.endpoint}",
            onCancel = onDisconnect,
          )
        }
      }
      ConnectionPhase.SignalingConnecting -> {
        item {
          ProgressBannerCard(
            title = "Contacting Signaling Server",
            subtitle = "Sending Curve25519 public key and STUN endpoint to ${state.settings.signalingServerUrl}",
            onCancel = onDisconnect,
          )
        }
      }
      is ConnectionPhase.Error -> {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
          ) {
            Row(
              modifier = Modifier.padding(14.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = p.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
              )
              OutlinedButton(onClick = onClearError) {
                Text("Dismiss")
              }
            }
          }
        }
      }
      else -> Unit
    }

    // Manual Session Code Entry
    if (state.phase !is ConnectionPhase.ReceiverConnected) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(18.dp),
          color = MaterialTheme.colorScheme.surfaceVariant,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
              text = "Connect by Session Code",
              style = MaterialTheme.typography.titleMedium,
            )
            OutlinedTextField(
              value = sessionCodeInput,
              onValueChange = { sessionCodeInput = it.uppercase().take(8) },
              label = { Text("6-Character Provider Code (e.g. SH42KM)") },
              singleLine = true,
              textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = MonoFontFamily),
              modifier = Modifier.fillMaxWidth().testTag("session_code_input"),
            )
            Button(
              onClick = { onRequestAccess(sessionCodeInput) },
              enabled = sessionCodeInput.trim().length >= 4 && state.uplink.isConnected,
              modifier =
                Modifier.fillMaxWidth().height(52.dp).minimumInteractiveComponentSize().testTag("request_access_button"),
              shape = RoundedCornerShape(14.dp),
            ) {
              Icon(imageVector = Icons.Filled.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(8.dp))
              Text(stringResource(R.string.action_request_access))
            }
          }
        }
      }

      // Discovered Providers Header
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = "Available Remote Providers",
            style = MaterialTheme.typography.titleLarge,
          )
          IconButton(
            onClick = onRefreshProviders,
            enabled = !state.isLoadingProviders,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("refresh_providers_button"),
          ) {
            if (state.isLoadingProviders) {
              CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
              Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = "Discover providers",
                tint = MaterialTheme.colorScheme.primary,
              )
            }
          }
        }
      }

      if (!state.statusBanner.isNullOrBlank()) {
        item {
          Text(
            text = state.statusBanner,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
          )
        }
      }

      if (state.providers.isEmpty()) {
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
          ) {
            Column(
              modifier = Modifier.padding(20.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Text(
                text = "No active providers discovered",
                style = MaterialTheme.typography.titleMedium,
              )
              Text(
                text = "Tap Refresh after starting the FastAPI signaling server and Windows Provider Gateway (e.g., in Shashamane), or enter a code directly above.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      } else {
        items(state.providers, key = { it.sessionCode }) { provider ->
          ProviderListingCard(
            provider = provider,
            enabled = state.uplink.isConnected && !provider.isBusy,
            onRequest = { onRequestAccess(provider.sessionCode) },
          )
        }
      }
    }
  }
}

@Composable
private fun ProviderListingCard(
  provider: ProviderListing,
  enabled: Boolean,
  onRequest: () -> Unit,
) {
  val isWin = provider.platform.equals("windows", ignoreCase = true)
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Icon(
          imageVector = if (isWin) Icons.Outlined.Computer else Icons.Outlined.PhoneAndroid,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(28.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = provider.deviceName,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${provider.locationLabel} • ${provider.connectionType} • Up to ${provider.bandwidthLimitMbps} Mbps",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
        ) {
          Text(
            text = provider.sessionCode,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text =
            if (provider.forwardingMode == "wireguard_l3" || provider.canForwardPackets)
              "Full WireGuard L3 Gateway"
            else "Userspace TCP+DNS Proxy (127.0.0.1:10808)",
          style = MaterialTheme.typography.labelMedium,
          color =
            if (provider.forwardingMode == "wireguard_l3" || provider.canForwardPackets)
              MaterialTheme.colorScheme.secondary
            else MaterialTheme.colorScheme.tertiary,
        )
        Button(
          onClick = onRequest,
          enabled = enabled,
          modifier = Modifier.minimumInteractiveComponentSize(),
          shape = RoundedCornerShape(12.dp),
        ) {
          Text(if (provider.isBusy) "Busy" else stringResource(R.string.action_request_access))
        }
      }
    }
  }
}

@Composable
private fun ProgressBannerCard(
  title: String,
  subtitle: String,
  onCancel: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
        Text(text = title, style = MaterialTheme.typography.titleMedium)
      }
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      OutlinedButton(
        onClick = onCancel,
        modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize(),
      ) {
        Text("Cancel")
      }
    }
  }
}

@Composable
private fun ConnectedTunnelCard(
  phase: ConnectionPhase.ReceiverConnected,
  state: NexlinkUiState,
  onDisconnect: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
  ) {
    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.VerifiedUser,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.secondary,
          )
          Text(
            text = "Connected to ${phase.providerName}",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.secondary,
          )
        }
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f),
        ) {
          Text(
            text =
              when {
                phase.forwardingMode == "userspace_proxy" -> "SOCKS5 RELAY"
                phase.usingRelay -> "UDP RELAY"
                else -> "DIRECT STUN"
              },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
          )
        }
      }

      Text(
        text = "Tunnel IP ${phase.assignedTunnelIp} -> ${phase.endpoint}",
        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      if (phase.forwardingMode == "userspace_proxy") {
        val socksPort = phase.localSocksPort ?: 10808
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f),
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)),
        ) {
          Text(
            text =
              "Local SOCKS5 Proxy active on 127.0.0.1:$socksPort (TCP + remote DNS). Exit IP Check verifies via this proxy; external apps must target SOCKS5 until tun2socks/L3 is added.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(10.dp),
          )
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TelemetryMetricCard(
          title = "Tunnel Speed",
          value = formatRate(state.telemetry.downloadBytesPerSec),
          subtitle = "Up ${formatRate(state.telemetry.uploadBytesPerSec)}",
          icon = Icons.Outlined.Speed,
          accentColor = MaterialTheme.colorScheme.primary,
          modifier = Modifier.weight(1f),
        )
        TelemetryMetricCard(
          title = "Tunnel Data",
          value = formatBytes(state.telemetry.sessionRxBytes + state.telemetry.sessionTxBytes),
          subtitle = "Duration ${formatDuration(state.telemetry.durationSeconds)}",
          icon = Icons.Outlined.DataUsage,
          accentColor = MaterialTheme.colorScheme.secondary,
          modifier = Modifier.weight(1f),
        )
      }

      Button(
        onClick = onDisconnect,
        modifier =
          Modifier.fillMaxWidth().height(50.dp).minimumInteractiveComponentSize().testTag("disconnect_tunnel_button"),
        shape = RoundedCornerShape(14.dp),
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
  }
}
