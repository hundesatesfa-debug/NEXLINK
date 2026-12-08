package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CellTower
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SignalWifiOff
import androidx.compose.material.icons.outlined.Wifi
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.network.ConnectionPhase
import com.example.network.UplinkInfo
import com.example.network.UplinkType
import com.example.ui.theme.MonoFontFamily
import java.util.Locale

fun formatBytes(bytes: Long): String {
  if (bytes < 1024L) return "$bytes B"
  val kb = bytes / 1024.0
  if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
  val mb = kb / 1024.0
  if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
  val gb = mb / 1024.0
  return String.format(Locale.US, "%.2f GB", gb)
}

fun formatRate(bytesPerSec: Long): String {
  val bitsPerSec = bytesPerSec * 8.0
  return when {
    bitsPerSec < 1_000.0 -> "${bitsPerSec.toInt()} bps"
    bitsPerSec < 1_000_000.0 -> String.format(Locale.US, "%.1f Kbps", bitsPerSec / 1_000.0)
    else -> String.format(Locale.US, "%.2f Mbps", bitsPerSec / 1_000_000.0)
  }
}

fun formatDuration(seconds: Long): String {
  val hrs = seconds / 3600
  val mins = (seconds % 3600) / 60
  val secs = seconds % 60
  return if (hrs > 0) {
    String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
  } else {
    String.format(Locale.US, "%02d:%02d", mins, secs)
  }
}

@Composable
fun StatusPill(phase: ConnectionPhase, modifier: Modifier = Modifier) {
  val (label, accent) =
    when (phase) {
      ConnectionPhase.Idle -> "Ready" to MaterialTheme.colorScheme.onSurfaceVariant
      ConnectionPhase.SignalingConnecting -> "Connecting Signaling" to MaterialTheme.colorScheme.tertiary
      is ConnectionPhase.ProviderAdvertising -> "Sharing • ${phase.sessionCode}" to MaterialTheme.colorScheme.secondary
      is ConnectionPhase.ProviderServing -> "Serving ${phase.receiverName}" to MaterialTheme.colorScheme.secondary
      is ConnectionPhase.ReceiverWaitingApproval -> "Awaiting Approval" to MaterialTheme.colorScheme.tertiary
      is ConnectionPhase.TunnelEstablishing -> "Starting WireGuard" to MaterialTheme.colorScheme.primary
      is ConnectionPhase.ReceiverConnected -> "Tunnel Connected" to MaterialTheme.colorScheme.secondary
      is ConnectionPhase.Error -> "Action Failed" to MaterialTheme.colorScheme.error
    }

  val animatedAccent by animateColorAsState(targetValue = accent, label = "statusAccent")

  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(999.dp),
    color = animatedAccent.copy(alpha = 0.14f),
    border = BorderStroke(1.dp, animatedAccent.copy(alpha = 0.45f)),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Surface(
        modifier = Modifier.size(8.dp),
        shape = CircleShape,
        color = animatedAccent,
      ) {}
      Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = animatedAccent,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun TelemetryMetricCard(
  title: String,
  value: String,
  subtitle: String,
  icon: ImageVector,
  accentColor: Color,
  modifier: Modifier = Modifier,
) {
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = accentColor,
          modifier = Modifier.size(18.dp),
        )
        Text(
          text = title,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Text(
        text = value,
        style = MaterialTheme.typography.titleLarge.copy(fontFamily = MonoFontFamily),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun UplinkSummaryCard(
  uplink: UplinkInfo,
  onRefresh: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val icon =
    when (uplink.transportType) {
      UplinkType.WIFI -> Icons.Outlined.Wifi
      UplinkType.CELLULAR -> Icons.Outlined.CellTower
      UplinkType.ETHERNET -> Icons.Outlined.Lan
      UplinkType.VPN_OR_OTHER -> Icons.Outlined.Public
      UplinkType.NONE -> Icons.Outlined.SignalWifiOff
    }
  val accent =
    if (uplink.isConnected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error

  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    Row(
      modifier = Modifier.padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Surface(
        modifier = Modifier.size(44.dp),
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.14f),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(22.dp),
          )
        }
      }
      Spacer(modifier = Modifier.width(12.dp))
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text =
            if (uplink.isConnected) "Active Uplink: ${uplink.transportType.label}"
            else "No Active Internet Uplink",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text =
            if (uplink.isConnected) {
              val downMbps = uplink.downstreamKbps / 1000.0
              val metered = if (uplink.isMetered) "Metered" else "Unmetered"
              String.format(
                Locale.US,
                "if=%s • cap %.1f Mbps • %s",
                uplink.interfaceName,
                downMbps,
                metered,
              )
            } else {
              "Connect to Wi-Fi or Mobile Data to use NEXLINK"
            },
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
      IconButton(
        onClick = onRefresh,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("refresh_uplink_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Refresh,
          contentDescription = stringResource(R.string.cd_refresh_network),
          tint = MaterialTheme.colorScheme.primary,
        )
      }
    }
  }
}

@Composable
fun PublicIpVerificationCard(
  baselineIp: String?,
  currentIp: String?,
  isChecking: Boolean,
  ipError: String?,
  isTunnelActive: Boolean,
  onVerify: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val ipChanged =
    isTunnelActive && !baselineIp.isNullOrBlank() && !currentIp.isNullOrBlank() && baselineIp != currentIp

  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border =
      BorderStroke(
        1.dp,
        if (ipChanged) MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
        else MaterialTheme.colorScheme.outline,
      ),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            imageVector = if (ipChanged) Icons.Outlined.CheckCircle else Icons.Outlined.Public,
            contentDescription = null,
            tint = if (ipChanged) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
          )
          Text(
            text = "Exit Public IP Verification",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
        }
        OutlinedButton(
          onClick = onVerify,
          enabled = !isChecking,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("verify_exit_ip_button"),
          contentPadding = ButtonDefaults.ContentPadding,
        ) {
          if (isChecking) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
          }
          Text(stringResource(R.string.action_verify_ip))
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "LOCAL BASELINE IP",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = baselineIp ?: "Not measured",
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = MonoFontFamily),
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "CURRENT EXIT IP",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = currentIp ?: "Tap Verify",
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = MonoFontFamily),
            color = if (ipChanged) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface,
          )
        }
      }

      if (ipChanged) {
        Text(
          text = "Confirmed: Receiver internet requests are exiting through the remote Provider's public IP.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.secondary,
        )
      } else if (!ipError.isNullOrBlank()) {
        Text(
          text = "Verification error: $ipError",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
        )
      } else {
        Text(
          text = "Queries https://api.ipify.org directly through active networking to prove exit routing.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}
