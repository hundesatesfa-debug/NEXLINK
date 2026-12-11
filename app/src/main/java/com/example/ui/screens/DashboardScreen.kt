package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.network.ConnectionPhase
import com.example.ui.NexlinkUiState
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryMetricCard
import com.example.ui.components.UplinkSummaryCard
import com.example.ui.components.formatBytes
import com.example.ui.components.formatDuration
import com.example.ui.components.formatRate

@Composable
fun DashboardScreen(
  state: NexlinkUiState,
  onNavigateToShare: () -> Unit,
  onNavigateToFind: () -> Unit,
  onNavigateToActiveConnection: () -> Unit,
  onNavigateToHistory: () -> Unit,
  onNavigateToDiagnostics: () -> Unit,
  onRefreshUplink: () -> Unit,
  onDisconnect: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val isSessionActive =
    state.phase != ConnectionPhase.Idle && state.phase !is ConnectionPhase.Error

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    // Hero branding card
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Box(modifier = Modifier.fillMaxWidth().height(180.dp)) {
          Image(
            painter = painterResource(id = R.drawable.img_nexlink_hero_1796751441101),
            contentDescription = stringResource(R.string.cd_hero_topology),
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
          )
          Box(
            modifier =
              Modifier.fillMaxSize()
                .background(
                  Brush.horizontalGradient(
                    colors = listOf(Color(0xEE07101E), Color(0xBF07101E), Color(0x5507101E)),
                  ),
                ),
          )
          Column(
            modifier = Modifier.fillMaxSize().padding(18.dp),
            verticalArrangement = Arrangement.SpaceBetween,
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Image(
                  painter = painterResource(id = R.drawable.ic_nexlink_logo_1796751441686),
                  contentDescription = stringResource(R.string.cd_nexlink_logo),
                  modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)),
                  contentScale = ContentScale.Crop,
                )
                Column {
                  Text(
                    text = "NEXLINK",
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                  )
                  Text(
                    text = if (state.nativeGatewayAvailable) "WireGuard L3 Bidirectional" else "Encrypted Remote Link",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFB5C7E0),
                  )
                }
              }
              StatusPill(phase = state.phase)
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text(
                text =
                  when (val p = state.phase) {
                    is ConnectionPhase.ReceiverConnected -> "Browsing via ${p.providerName}"
                    is ConnectionPhase.ProviderServing -> "Forwarding ${p.receiverName}"
                    is ConnectionPhase.ProviderAdvertising -> "Code ${p.sessionCode} Ready"
                    else -> "Share or Receive Internet Anywhere"
                  },
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text =
                  if (state.settings.signalingServerUrl.isBlank()) {
                    "Configure backend URL in Settings or scan a provider QR code."
                  } else {
                    "Backend ready • ${state.settings.locationLabel}"
                  },
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFC8D7EB),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    }

    // Unmistakable Primary Role Buttons
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Button(
          onClick = onNavigateToShare,
          modifier =
            Modifier.weight(1f).height(64.dp).minimumInteractiveComponentSize().testTag("share_internet_button"),
          shape = RoundedCornerShape(18.dp),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.secondary,
              contentColor = MaterialTheme.colorScheme.onSecondary,
            ),
        ) {
          Icon(imageVector = Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(20.dp))
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.action_share_internet),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Button(
          onClick = onNavigateToFind,
          modifier =
            Modifier.weight(1f).height(64.dp).minimumInteractiveComponentSize().testTag("find_internet_button"),
          shape = RoundedCornerShape(18.dp),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.primary,
              contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
          Icon(imageVector = Icons.Filled.VpnKey, contentDescription = null, modifier = Modifier.size(20.dp))
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.action_find_internet),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }

    // Active Session Quick-Jump Card
    if (isSessionActive) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(18.dp),
          color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f),
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
        ) {
          Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = "Active Session • ${formatDuration(state.telemetry.durationSeconds)}",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.secondary,
                fontWeight = FontWeight.SemiBold,
              )
              Text(
                text = formatBytes(state.telemetry.sessionRxBytes + state.telemetry.sessionTxBytes),
                style = MaterialTheme.typography.labelLarge,
              )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              Button(
                onClick = onNavigateToActiveConnection,
                modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("open_active_connection_button"),
                shape = RoundedCornerShape(12.dp),
              ) {
                Icon(imageVector = Icons.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Live Monitor")
              }
              OutlinedButton(
                onClick = onDisconnect,
                modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("dashboard_disconnect_button"),
                shape = RoundedCornerShape(12.dp),
              ) {
                Text("Disconnect")
              }
            }
          }
        }
      }
    }

    // Uplink Summary
    item {
      UplinkSummaryCard(uplink = state.uplink, onRefresh = onRefreshUplink)
    }

    // Compact Live Telemetry
    item {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TelemetryMetricCard(
          title = "Live Speed",
          value = formatRate(state.telemetry.downloadBytesPerSec),
          subtitle = "Up ${formatRate(state.telemetry.uploadBytesPerSec)}",
          icon = Icons.Outlined.Speed,
          accentColor = MaterialTheme.colorScheme.primary,
          modifier = Modifier.weight(1f),
        )
        TelemetryMetricCard(
          title = "Data Usage",
          value = formatBytes(state.telemetry.sessionRxBytes + state.telemetry.sessionTxBytes),
          subtitle = "Rx ${formatBytes(state.telemetry.sessionRxBytes)}",
          icon = Icons.Outlined.DataUsage,
          accentColor = MaterialTheme.colorScheme.secondary,
          modifier = Modifier.weight(1f),
        )
      }
    }

    // Quick Access to History & Diagnostics
    item {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(
          onClick = onNavigateToHistory,
          modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("open_history_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Icon(imageVector = Icons.Outlined.History, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("History (${state.history.size})")
        }
        OutlinedButton(
          onClick = onNavigateToDiagnostics,
          modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("open_diagnostics_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Icon(imageVector = Icons.Outlined.MonitorHeart, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          val issueCount = state.diagnosticIssues.size
          Text(if (issueCount > 0) "Health ($issueCount)" else "Diagnostics")
        }
      }
    }
  }
}
