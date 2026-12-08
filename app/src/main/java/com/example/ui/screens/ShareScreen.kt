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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.network.ConnectionPhase
import com.example.network.IncomingRequest
import com.example.ui.NexlinkUiState
import com.example.ui.components.TelemetryMetricCard
import com.example.ui.components.UplinkSummaryCard
import com.example.ui.components.formatBytes
import com.example.ui.components.formatDuration
import com.example.ui.theme.MonoFontFamily

@Composable
fun ShareScreen(
  state: NexlinkUiState,
  onStartSharing: () -> Unit,
  onStopSharing: () -> Unit,
  onApproveRequest: (IncomingRequest) -> Unit,
  onRejectRequest: (IncomingRequest) -> Unit,
  onRefreshUplink: () -> Unit,
  onClearError: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val clipboard = LocalClipboardManager.current

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = "Provider Gateway",
          style = MaterialTheme.typography.headlineSmall,
        )
        Text(
          text = "Share your active uplink via temporary WireGuard credentials and explicit peer approval.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    item {
      UplinkSummaryCard(uplink = state.uplink, onRefresh = onRefreshUplink)
    }

    // Honest non-root Android provider technical notice
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)),
      ) {
        Row(
          modifier = Modifier.padding(14.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.Top,
        ) {
          Icon(
            imageVector = Icons.Outlined.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.padding(top = 2.dp),
          )
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
              text = "Android Provider Engine (Userspace TCP + DNS)",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text =
                "Non-rooted Android forwards receiver TCP streams and DNS lookups over your active Wi-Fi or Cellular uplink via AndroidForwarderEngine (RFC1918 LAN targets blocked). Receivers use SOCKS5 127.0.0.1:10808. Full-device WireGuard L3 forwarding (UDP/QUIC/ICMP) requires compiling android-wg-gateway with Go + NDK or using the Windows Provider Gateway.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }

    if (state.phase is ConnectionPhase.Error) {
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
              text = state.phase.message,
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

    item {
      when (val p = state.phase) {
        is ConnectionPhase.ProviderAdvertising -> {
          ActiveShareCard(
            sessionCode = p.sessionCode,
            stunEndpoint = state.stunEndpoint,
            onCopyCode = { clipboard.setText(AnnotatedString(p.sessionCode)) },
            onStopSharing = onStopSharing,
          )
        }
        is ConnectionPhase.ProviderServing -> {
          ServingPeerCard(
            sessionCode = p.sessionCode,
            receiverName = p.receiverName,
            receiverPlatform = p.receiverPlatform,
            endpoint = p.endpoint,
            durationSeconds = state.telemetry.durationSeconds,
            totalBytes = state.telemetry.sessionRxBytes + state.telemetry.sessionTxBytes,
            onStopSharing = onStopSharing,
          )
        }
        ConnectionPhase.SignalingConnecting -> {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
          ) {
            Row(
              modifier = Modifier.padding(20.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
              Text("Probing STUN NAT & registering ephemeral Curve25519 key...")
            }
          }
        }
        else -> {
          Button(
            onClick = onStartSharing,
            enabled = state.uplink.isConnected,
            modifier =
              Modifier.fillMaxWidth().height(56.dp).minimumInteractiveComponentSize().testTag("start_sharing_button"),
            shape = RoundedCornerShape(16.dp),
            colors =
              ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.secondary,
                contentColor = MaterialTheme.colorScheme.onSecondary,
              ),
          ) {
            Icon(imageVector = Icons.Filled.CloudUpload, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.action_start_sharing))
          }
        }
      }
    }

    val incoming = state.pendingIncomingRequest
    if (incoming != null) {
      item {
        IncomingRequestCard(
          request = incoming,
          onApprove = { onApproveRequest(incoming) },
          onReject = { onRejectRequest(incoming) },
        )
      }
    }
  }
}

@Composable
private fun ActiveShareCard(
  sessionCode: String,
  stunEndpoint: String?,
  onCopyCode: () -> Unit,
  onStopSharing: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f)),
  ) {
    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "TEMPORARY SESSION CODE",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.secondary,
        )
        Icon(
          imageVector = Icons.Outlined.Lock,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.secondary,
          modifier = Modifier.size(18.dp),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = sessionCode,
          style =
            MaterialTheme.typography.headlineLarge.copy(
              fontFamily = MonoFontFamily,
              letterSpacing = 4.sp,
              fontWeight = FontWeight.Bold,
            ),
          color = MaterialTheme.colorScheme.onSurface,
        )
        IconButton(
          onClick = onCopyCode,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("copy_session_code_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.ContentCopy,
            contentDescription = stringResource(R.string.cd_copy_code),
            tint = MaterialTheme.colorScheme.primary,
          )
        }
      }

      Text(
        text = "STUN Endpoint: ${stunEndpoint ?: "Relay Fallback Only"}",
        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      OutlinedButton(
        onClick = onStopSharing,
        modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("stop_sharing_button"),
        shape = RoundedCornerShape(14.dp),
      ) {
        Text(stringResource(R.string.action_stop_sharing))
      }
    }
  }
}

@Composable
private fun IncomingRequestCard(
  request: IncomingRequest,
  onApprove: () -> Unit,
  onReject: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text(
        text = "Incoming Connection Request",
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.primary,
      )
      Text(
        text = "${request.receiverName} (${request.receiverPlatform})",
        style = MaterialTheme.typography.titleMedium,
      )
      Text(
        text = "WG Key: ${request.receiverWgPubkey.take(18)}…",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        OutlinedButton(
          onClick = onReject,
          modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("reject_request_button"),
          shape = RoundedCornerShape(12.dp),
        ) {
          Icon(imageVector = Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_reject))
        }
        Button(
          onClick = onApprove,
          modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("approve_request_button"),
          shape = RoundedCornerShape(12.dp),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.secondary,
              contentColor = MaterialTheme.colorScheme.onSecondary,
            ),
        ) {
          Icon(imageVector = Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_approve))
        }
      }
    }
  }
}

@Composable
private fun ServingPeerCard(
  sessionCode: String,
  receiverName: String,
  receiverPlatform: String,
  endpoint: String,
  durationSeconds: Long,
  totalBytes: Long,
  onStopSharing: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text(
        text = "Authorized Peer: $receiverName ($receiverPlatform)",
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.colorScheme.secondary,
      )
      Text(
        text = "Session $sessionCode • $endpoint",
        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TelemetryMetricCard(
          title = "Duration",
          value = formatDuration(durationSeconds),
          subtitle = "Active",
          icon = Icons.Outlined.Timer,
          accentColor = MaterialTheme.colorScheme.secondary,
          modifier = Modifier.weight(1f),
        )
        TelemetryMetricCard(
          title = "Forwarded Data",
          value = formatBytes(totalBytes),
          subtitle = "TCP+DNS relay active",
          icon = Icons.Outlined.Lock,
          accentColor = MaterialTheme.colorScheme.primary,
          modifier = Modifier.weight(1f),
        )
      }
      Button(
        onClick = onStopSharing,
        modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("stop_sharing_button"),
        colors =
          ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.onError,
          ),
      ) {
        Text(stringResource(R.string.action_disconnect))
      }
    }
  }
}
