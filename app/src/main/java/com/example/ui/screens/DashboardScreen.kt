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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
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
import com.example.network.ConnectionHistoryItem
import com.example.network.ConnectionPhase
import com.example.ui.NexlinkUiState
import com.example.ui.components.PublicIpVerificationCard
import com.example.ui.components.StatusPill
import com.example.ui.components.TelemetryMetricCard
import com.example.ui.components.UplinkSummaryCard
import com.example.ui.components.formatBytes
import com.example.ui.components.formatDuration
import com.example.ui.components.formatRate
import com.example.ui.theme.MonoFontFamily

@Composable
fun DashboardScreen(
  state: NexlinkUiState,
  onNavigateToShare: () -> Unit,
  onNavigateToFind: () -> Unit,
  onRefreshUplink: () -> Unit,
  onVerifyIp: () -> Unit,
  onDisconnect: () -> Unit,
  onClearHistory: () -> Unit,
  modifier: Modifier = Modifier,
) {
  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    // Hero branding card with generated artwork
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Box(modifier = Modifier.fillMaxWidth().height(188.dp)) {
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
                    colors =
                      listOf(
                        Color(0xEE07101E),
                        Color(0xBF07101E),
                        Color(0x5507101E),
                      ),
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
                    text = "WireGuard Remote Gateway",
                    style = MaterialTheme.typography.bodyMedium,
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
                    is ConnectionPhase.ProviderAdvertising -> "Code ${p.sessionCode} ready"
                    else -> "Long-Distance Encrypted Internet Bridge"
                  },
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = "Route traffic across cities with Curve25519 + ChaCha20-Poly1305 tunneling.",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFC8D7EB),
              )
            }
          }
        }
      }
    }

    // Primary Actions: Share Internet & Find Internet
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Button(
          onClick = onNavigateToShare,
          modifier =
            Modifier.weight(1f).height(56.dp).minimumInteractiveComponentSize().testTag("share_internet_button"),
          shape = RoundedCornerShape(16.dp),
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
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        Button(
          onClick = onNavigateToFind,
          modifier =
            Modifier.weight(1f).height(56.dp).minimumInteractiveComponentSize().testTag("find_internet_button"),
          shape = RoundedCornerShape(16.dp),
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
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }

    if (state.phase != ConnectionPhase.Idle && state.phase !is ConnectionPhase.Error) {
      item {
        OutlinedButton(
          onClick = onDisconnect,
          modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("dashboard_disconnect_button"),
          shape = RoundedCornerShape(14.dp),
        ) {
          Text("Terminate Active Session / Tunnel")
        }
      }
    }

    // Uplink summary
    item {
      UplinkSummaryCard(uplink = state.uplink, onRefresh = onRefreshUplink)
    }

    // Live Telemetry Grid
    item {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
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
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          TelemetryMetricCard(
            title = "Session Time",
            value = formatDuration(state.telemetry.durationSeconds),
            subtitle = "Signaling: ${state.signalingState.name.lowercase()}",
            icon = Icons.Outlined.Timer,
            accentColor = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.weight(1f),
          )
          val peerTitle =
            when (val p = state.phase) {
              is ConnectionPhase.ReceiverConnected -> p.providerName
              is ConnectionPhase.ProviderServing -> p.receiverName
              is ConnectionPhase.ProviderAdvertising -> "Code ${p.sessionCode}"
              else -> "No Peer"
            }
          val peerSub =
            when (val p = state.phase) {
              is ConnectionPhase.ReceiverConnected -> p.assignedTunnelIp
              is ConnectionPhase.ProviderServing -> p.receiverPlatform
              else -> "Awaiting link"
            }
          TelemetryMetricCard(
            title = "Peer Device",
            value = peerTitle,
            subtitle = peerSub,
            icon = Icons.Outlined.Devices,
            accentColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
          )
        }
      }
    }

    // Exit IP Verification Card
    item {
      PublicIpVerificationCard(
        baselineIp = state.baselinePublicIp,
        currentIp = state.currentPublicIp,
        isChecking = state.isCheckingIp,
        ipError = state.ipError,
        isTunnelActive = state.phase is ConnectionPhase.ReceiverConnected,
        onVerify = onVerifyIp,
      )
    }

    // Connection History
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.History,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = "Connection History",
            style = MaterialTheme.typography.titleLarge,
          )
        }
        if (state.history.isNotEmpty()) {
          IconButton(
            onClick = onClearHistory,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("clear_history_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.DeleteOutline,
              contentDescription = "Clear history",
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }

    if (state.history.isEmpty()) {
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
            Icon(
              imageVector = Icons.Outlined.History,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(28.dp),
            )
            Text(
              text = "No completed sessions yet",
              style = MaterialTheme.typography.titleMedium,
            )
            Text(
              text = "Completed Share or Find WireGuard tunnels will log duration, bytes transferred, and verified exit IP here.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    } else {
      items(state.history, key = { it.id }) { item ->
        HistoryItemRow(item = item)
      }
    }
  }
}

@Composable
private fun HistoryItemRow(item: ConnectionHistoryItem) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(14.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = "${item.role} • ${item.peerName}",
          style = MaterialTheme.typography.titleMedium,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "Code ${item.sessionCode} • ${formatDuration(item.durationSeconds)} • ${formatBytes(item.totalBytes)}",
          style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      if (!item.exitIpVerified.isNullOrBlank()) {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f),
        ) {
          Text(
            text = item.exitIpVerified,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
          )
        }
      }
    }
  }
}
