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
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.dp
import com.example.data.NexlinkSettings
import com.example.ui.NexlinkUiState
import com.example.ui.theme.MonoFontFamily

@Composable
fun NetworkScreen(
  state: NexlinkUiState,
  onSaveSettings: (NexlinkSettings) -> Unit,
  onProbeStun: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var serverUrl by rememberSaveable { mutableStateOf(state.settings.signalingServerUrl) }
  var deviceName by rememberSaveable { mutableStateOf(state.settings.deviceName) }
  var locationLabel by rememberSaveable { mutableStateOf(state.settings.locationLabel) }
  var bandwidthMbps by rememberSaveable { mutableFloatStateOf(state.settings.bandwidthLimitMbps.toFloat()) }

  LaunchedEffect(state.settings) {
    serverUrl = state.settings.signalingServerUrl
    deviceName = state.settings.deviceName
    locationLabel = state.settings.locationLabel
    bandwidthMbps = state.settings.bandwidthLimitMbps.toFloat()
  }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = "Signaling & Tunnel Diagnostics",
          style = MaterialTheme.typography.headlineSmall,
        )
        Text(
          text = "Configure your FastAPI signaling server URL, WireGuard identity, and STUN NAT traversal.",
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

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
            label = { Text("FastAPI Signaling & Relay URL") },
            placeholder = { Text("https://your-relay.example.com or http://192.168.1.10:8000") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
            modifier = Modifier.fillMaxWidth().testTag("server_url_input"),
          )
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

          Button(
            onClick = {
              onSaveSettings(
                NexlinkSettings(
                  signalingServerUrl = serverUrl,
                  deviceName = deviceName,
                  locationLabel = locationLabel,
                  bandwidthLimitMbps = bandwidthMbps.toInt(),
                ),
              )
            },
            modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("save_settings_button"),
            shape = RoundedCornerShape(14.dp),
          ) {
            Icon(imageVector = Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Save Network Configuration")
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

    // STUN & WireGuard Key Diagnostics
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(imageVector = Icons.Outlined.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text("Local WireGuard Public Key", style = MaterialTheme.typography.titleMedium)
          }
          Text(
            text = state.wgPublicKey.ifBlank { "Generating Curve25519 key..." },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = "Private key stays strictly in RAM on this device and is never sent to signaling.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("STUN Public Endpoint", style = MaterialTheme.typography.titleMedium)
              Text(
                text = state.stunEndpoint ?: "Not probed yet",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            }
            OutlinedButton(
              onClick = onProbeStun,
              enabled = !state.isProbingStun,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("run_stun_probe_button"),
            ) {
              if (state.isProbingStun) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(6.dp))
              }
              Text("Probe STUN")
            }
          }
        }
      }
    }

    // Phase 1 Shashamane <-> Haramaya Checklist
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(imageVector = Icons.Outlined.Hub, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
            Text("Phase 1 Remote Test Setup", style = MaterialTheme.typography.titleMedium)
          }
          Text(
            text = "1. Deploy /backend/ on a public VPS (open TCP 8000 + UDP 41000-41200).",
            style = MaterialTheme.typography.bodyMedium,
          )
          Text(
            text = "2. Run /windows-provider/ on the Shashamane Windows PC connected to Wi-Fi or Ethernet.",
            style = MaterialTheme.typography.bodyMedium,
          )
          Text(
            text = "3. Set the VPS URL above on this Haramaya Android phone, enter the Windows 6-char code in Find, approve on Windows, and verify the Exit IP matches Shashamane.",
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
    }
  }
}
