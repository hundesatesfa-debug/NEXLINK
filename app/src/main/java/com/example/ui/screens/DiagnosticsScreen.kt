package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.network.DiagnosticIssue
import com.example.network.DiagnosticLogEntry
import com.example.network.DiagnosticSeverity
import com.example.ui.NexlinkUiState
import com.example.ui.components.PublicIpVerificationCard
import com.example.ui.theme.MonoFontFamily

@Composable
fun DiagnosticsScreen(
  state: NexlinkUiState,
  onCheckBackendHealth: () -> Unit,
  onProbeRelay: () -> Unit,
  onProbeStun: () -> Unit,
  onRunNativeSelfTest: () -> Unit,
  onVerifyIp: () -> Unit,
  onClearLogs: () -> Unit,
  modifier: Modifier = Modifier,
) {
  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = "Network Diagnostics", style = MaterialTheme.typography.headlineSmall)
        Text(
          text = "Verify backend health, native WireGuard gateway pipeline, STUN NAT mapping, and DNS/exit routing.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    // Native Gateway & Backend Health Checks
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          DiagnosticActionRow(
            icon = Icons.Outlined.Hub,
            title = "Backend Server (/api/health)",
            statusText =
              when {
                state.settings.signalingServerUrl.isBlank() -> "No backend URL configured"
                state.backendHealth == null -> "Not tested yet"
                state.backendHealth.reachable ->
                  "Reachable (${state.backendHealth.latencyMs} ms • ${state.backendHealth.activeSessions} sessions)"
                else -> "Unavailable: ${state.backendHealth.errorMessage ?: "error"}"
              },
            isHealthy = state.backendHealth?.reachable == true,
            isLoading = state.isCheckingBackend,
            buttonLabel = "Check",
            testTag = "diag_check_backend_button",
            onAction = onCheckBackendHealth,
          )

          DiagnosticActionRow(
            icon = Icons.Outlined.Memory,
            title = "Native WireGuard L3 Gateway (libnexlink_wg.so)",
            statusText =
              state.nativeSelfTestResult
                ?: if (state.nativeGatewayAvailable) {
                  "Loaded • IPv6=${state.uplink.hasGlobalIpv6} • Tap Run Test"
                } else {
                  "Native library failed to load"
                },
            isHealthy = state.nativeGatewayAvailable && (state.nativeSelfTestResult?.startsWith("ERR:") != true),
            isLoading = state.isRunningNativeTest,
            buttonLabel = "Run Test",
            testTag = "run_native_test_button",
            onAction = onRunNativeSelfTest,
          )

          DiagnosticActionRow(
            icon = Icons.Outlined.Dns,
            title = "STUN Public UDP Mapping",
            statusText = state.stunEndpoint ?: "Not probed yet (UDP relay fallback active)",
            isHealthy = state.stunEndpoint != null,
            isLoading = state.isProbingStun,
            buttonLabel = "Probe STUN",
            testTag = "diag_probe_stun_button",
            onAction = onProbeStun,
          )

          DiagnosticActionRow(
            icon = Icons.Outlined.Router,
            title = "UDP Relay Ports (41000–41200)",
            statusText =
              when {
                state.settings.signalingServerUrl.isBlank() -> "Configure backend URL first"
                state.udpRelayProbe == null -> "Not probed yet • Tap Test UDP"
                state.udpRelayProbe.reachable ->
                  "Verified ${state.udpRelayProbe.host}:${state.udpRelayProbe.port} (${state.udpRelayProbe.latencyMs} ms)"
                else -> "Blocked: ${state.udpRelayProbe.errorMessage ?: "UDP timeout"}"
              },
            isHealthy = state.udpRelayProbe?.reachable == true,
            isLoading = state.isProbingRelay,
            buttonLabel = "Test UDP",
            testTag = "diag_probe_relay_button",
            onAction = onProbeRelay,
          )
        }
      }
    }

    item {
      PublicIpVerificationCard(
        baselineIp = state.baselinePublicIp,
        currentIp = state.currentPublicIp,
        isChecking = state.isCheckingIp,
        ipError = state.ipError,
        isTunnelActive = state.phase is com.example.network.ConnectionPhase.ReceiverConnected,
        onVerify = onVerifyIp,
      )
    }

    // Active / Detected Failure States
    if (state.diagnosticIssues.isNotEmpty()) {
      item {
        Text(text = "Detected Issues & Guidance", style = MaterialTheme.typography.titleLarge)
      }
      items(state.diagnosticIssues, key = { it.code.name }) { issue ->
        DiagnosticIssueCard(issue = issue)
      }
    }

    // Technical Logs (Redacted)
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Icon(imageVector = Icons.Outlined.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
          Text(text = "Technical Logs (Sanitized)", style = MaterialTheme.typography.titleLarge)
        }
        if (state.diagnosticLogs.isNotEmpty()) {
          IconButton(
            onClick = onClearLogs,
            modifier = Modifier.minimumInteractiveComponentSize().testTag("clear_diag_logs_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.DeleteSweep,
              contentDescription = "Clear diagnostic logs",
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }

    if (state.diagnosticLogs.isEmpty()) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp),
          color = MaterialTheme.colorScheme.surfaceVariant,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
          Text(
            text = "No diagnostic log events recorded yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
          )
        }
      }
    } else {
      items(state.diagnosticLogs) { entry ->
        DiagnosticLogRow(entry = entry)
      }
    }
  }
}

@Composable
private fun DiagnosticActionRow(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  title: String,
  statusText: String,
  isHealthy: Boolean,
  isLoading: Boolean,
  buttonLabel: String,
  testTag: String,
  onAction: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Row(
      modifier = Modifier.weight(1f).padding(end = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = if (isHealthy) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 2.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
          text = statusText,
          style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    OutlinedButton(
      onClick = onAction,
      enabled = !isLoading,
      modifier = Modifier.minimumInteractiveComponentSize().testTag(testTag),
    ) {
      if (isLoading) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(modifier = Modifier.width(6.dp))
      }
      Text(buttonLabel)
    }
  }
}

@Composable
private fun DiagnosticIssueCard(issue: DiagnosticIssue) {
  val accent =
    when (issue.severity) {
      DiagnosticSeverity.ERROR -> MaterialTheme.colorScheme.error
      DiagnosticSeverity.WARNING -> MaterialTheme.colorScheme.tertiary
      DiagnosticSeverity.INFO -> MaterialTheme.colorScheme.primary
    }
  val icon =
    when (issue.severity) {
      DiagnosticSeverity.ERROR -> Icons.Outlined.ErrorOutline
      DiagnosticSeverity.WARNING -> Icons.Outlined.WarningAmber
      DiagnosticSeverity.INFO -> Icons.Outlined.CheckCircle
    }

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    color = accent.copy(alpha = 0.1f),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(imageVector = icon, contentDescription = null, tint = accent, modifier = Modifier.padding(top = 2.dp))
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = issue.title, style = MaterialTheme.typography.titleMedium, color = accent)
        Text(text = issue.userGuidance, style = MaterialTheme.typography.bodyMedium)
        Text(
          text = "${issue.code.name}: ${issue.technicalDetail}",
          style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun DiagnosticLogRow(entry: DiagnosticLogEntry) {
  val color =
    when (entry.level) {
      DiagnosticSeverity.ERROR -> MaterialTheme.colorScheme.error
      DiagnosticSeverity.WARNING -> MaterialTheme.colorScheme.tertiary
      DiagnosticSeverity.INFO -> MaterialTheme.colorScheme.secondary
    }
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(10.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        text = "${entry.timestampText} [${entry.tag}]",
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
        color = color,
      )
      Text(
        text = entry.message,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
        color = MaterialTheme.colorScheme.onSurface,
      )
    }
  }
}
