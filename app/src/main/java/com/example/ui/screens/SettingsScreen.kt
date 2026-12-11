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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.NexlinkSettings
import com.example.data.ThemeMode
import com.example.ui.NexlinkUiState
import com.example.ui.theme.MonoFontFamily

@Composable
fun SettingsScreen(
  state: NexlinkUiState,
  onSaveSettings: (NexlinkSettings) -> Unit,
  onTestBackendHealth: (String) -> Unit,
  onReopenOnboarding: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var serverUrl by rememberSaveable { mutableStateOf(state.settings.signalingServerUrl) }
  var deviceName by rememberSaveable { mutableStateOf(state.settings.deviceName) }
  var locationLabel by rememberSaveable { mutableStateOf(state.settings.locationLabel) }
  var bandwidthMbps by rememberSaveable { mutableFloatStateOf(state.settings.bandwidthLimitMbps.toFloat()) }
  var autoReconnect by rememberSaveable { mutableStateOf(state.settings.autoReconnect) }
  var preferIpv6 by rememberSaveable { mutableStateOf(state.settings.preferIpv6) }
  var themeMode by rememberSaveable { mutableStateOf(state.settings.themeMode) }

  LaunchedEffect(state.settings) {
    serverUrl = state.settings.signalingServerUrl
    deviceName = state.settings.deviceName
    locationLabel = state.settings.locationLabel
    bandwidthMbps = state.settings.bandwidthLimitMbps.toFloat()
    autoReconnect = state.settings.autoReconnect
    preferIpv6 = state.settings.preferIpv6
    themeMode = state.settings.themeMode
  }

  val saveCurrent = {
    onSaveSettings(
      state.settings.copy(
        signalingServerUrl = serverUrl.trim(),
        deviceName = deviceName.trim().ifBlank { state.settings.deviceName },
        locationLabel = locationLabel.trim().ifBlank { state.settings.locationLabel },
        bandwidthLimitMbps = bandwidthMbps.toInt(),
        autoReconnect = autoReconnect,
        preferIpv6 = preferIpv6,
        themeMode = themeMode,
      ),
    )
  }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = "Settings & Backend Config", style = MaterialTheme.typography.headlineSmall)
        Text(
          text = "Backend server configuration is encrypted at rest using Android KeyStore AES-256-GCM.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    // Backend & Device Profile Card
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text("NEXLINK Backend Server URL") },
            placeholder = { Text("https://nexlink.yourdomain.com") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
            modifier = Modifier.fillMaxWidth().testTag("server_url_input"),
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = { onTestBackendHealth(serverUrl) },
              enabled = serverUrl.isNotBlank() && !state.isCheckingBackend,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("test_backend_button"),
            ) {
              if (state.isCheckingBackend) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(6.dp))
              }
              Text("Test /api/health")
            }

            state.backendHealth?.let { health ->
              Text(
                text = if (health.reachable) "OK • ${health.latencyMs} ms" else "Unreachable",
                style = MaterialTheme.typography.labelMedium,
                color = if (health.reachable) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
              )
            }
          }

          OutlinedTextField(
            value = deviceName,
            onValueChange = { deviceName = it },
            label = { Text("Device Display Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("device_name_input"),
          )

          OutlinedTextField(
            value = locationLabel,
            onValueChange = { locationLabel = it },
            label = { Text("City / Location Label") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("location_label_input"),
          )

          Column {
            Text(
              text = "Session Bandwidth Limit: ${bandwidthMbps.toInt()} Mbps",
              style = MaterialTheme.typography.labelLarge,
            )
            Slider(
              value = bandwidthMbps,
              onValueChange = { bandwidthMbps = it },
              valueRange = 5f..200f,
            )
          }
        }
      }
    }

    // Tunnel Resilience, IPv6, and Theme Mode
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Automatic Recovery", style = MaterialTheme.typography.titleMedium)
              Text(
                text = "Auto-reconnect signaling on brief Wi-Fi/Cellular drops.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = autoReconnect,
              onCheckedChange = { autoReconnect = it },
              modifier = Modifier.testTag("auto_reconnect_switch"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Dual-Stack IPv6 Tunneling", style = MaterialTheme.typography.titleMedium)
              Text(
                text = "Enable IPv6 routes alongside IPv4 when uplink has global IPv6.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
              checked = preferIpv6,
              onCheckedChange = { preferIpv6 = it },
              modifier = Modifier.testTag("prefer_ipv6_switch"),
            )
          }

          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(imageVector = Icons.Outlined.Palette, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
          }
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { mode ->
              val label =
                when (mode) {
                  ThemeMode.SYSTEM -> "System"
                  ThemeMode.LIGHT -> "Light"
                  ThemeMode.DARK -> "Dark"
                }
              FilterChip(
                selected = themeMode == mode,
                onClick = {
                  themeMode = mode
                  onSaveSettings(state.settings.copy(themeMode = mode))
                },
                label = { Text(label) },
                modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("theme_${mode.name.lowercase()}"),
              )
            }
          }

          Button(
            onClick = saveCurrent,
            modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("save_settings_button"),
            shape = RoundedCornerShape(14.dp),
          ) {
            Icon(imageVector = Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Save Settings")
          }

          if (!state.statusBanner.isNullOrBlank()) {
            Text(
              text = state.statusBanner,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.secondary,
            )
          }
        }
      }
    }

    // Security & Key Identity
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(imageVector = Icons.Outlined.Security, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
            Text("WireGuard Identity & Key Security", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
          }
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(imageVector = Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            Text(
              text = state.wgPublicKey.ifBlank { "Generating Curve25519 key..." },
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Text(
            text = "Private WireGuard keys are generated in memory per session, never logged, and never sent to signaling.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          OutlinedButton(
            onClick = onReopenOnboarding,
            modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("replay_onboarding_button"),
          ) {
            Icon(imageVector = Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Replay Welcome Guide")
          }
        }
      }
    }
  }
}
