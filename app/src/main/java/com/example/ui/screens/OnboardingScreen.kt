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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.NexlinkSettings
import com.example.ui.NexlinkUiState
import com.example.ui.theme.MonoFontFamily

@Composable
fun OnboardingScreen(
  state: NexlinkUiState,
  onTestBackend: (String) -> Unit,
  onCompleteOnboarding: (NexlinkSettings) -> Unit,
  modifier: Modifier = Modifier,
) {
  var serverUrl by rememberSaveable { mutableStateOf(state.settings.signalingServerUrl) }
  var deviceName by rememberSaveable { mutableStateOf(state.settings.deviceName) }
  var locationLabel by rememberSaveable { mutableStateOf(state.settings.locationLabel) }

  LaunchedEffect(state.settings) {
    if (serverUrl.isBlank() && state.settings.signalingServerUrl.isNotBlank()) {
      serverUrl = state.settings.signalingServerUrl
    }
  }

  LazyColumn(
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(18.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
      ) {
        Box(modifier = Modifier.fillMaxWidth().height(210.dp)) {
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
                  Brush.verticalGradient(
                    colors = listOf(Color(0x9907101E), Color(0xEE07101E)),
                  ),
                ),
          )
          Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Image(
                painter = painterResource(id = R.drawable.ic_nexlink_logo_1796751441686),
                contentDescription = stringResource(R.string.cd_nexlink_logo),
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)),
                contentScale = ContentScale.Crop,
              )
              Column {
                Text(
                  text = "Welcome to NEXLINK",
                  style = MaterialTheme.typography.headlineSmall,
                  color = Color.White,
                  fontWeight = FontWeight.Bold,
                )
                Text(
                  text = stringResource(R.string.brand_tagline),
                  style = MaterialTheme.typography.bodyMedium,
                  color = Color(0xFFBBD0EB),
                )
              }
            }
            Text(
              text = "Turn any Android phone or Windows PC into an encrypted remote internet gateway — no root, no terminal commands.",
              style = MaterialTheme.typography.bodyLarge,
              color = Color.White,
            )
          }
        }
      }
    }

    item {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OnboardingFeatureRow(
          icon = Icons.Outlined.WifiTethering,
          title = "Two-Way City-to-City Sharing",
          subtitle = "Share your Wi-Fi or mobile data with a trusted friend, or connect through their internet remotely.",
        )
        OnboardingFeatureRow(
          icon = Icons.Outlined.Lock,
          title = "WireGuard L3 Full-Device Tunnel",
          subtitle = "Routes normal apps, browsers, TCP, UDP, and DNS securely with Curve25519 + ChaCha20 encryption.",
        )
        OnboardingFeatureRow(
          icon = Icons.Outlined.Devices,
          title = "Cross-Platform Android & Windows",
          subtitle = "Works seamlessly across Android↔Android, Android↔Windows, and Windows↔Windows.",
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
          Text(
            text = "Initial Server & Device Setup",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
          )
          OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text("NEXLINK Backend URL (Optional for QR Join)") },
            placeholder = { Text("https://nexlink.yourdomain.com") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
            modifier = Modifier.fillMaxWidth().testTag("onboarding_server_url_input"),
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            OutlinedTextField(
              value = deviceName,
              onValueChange = { deviceName = it },
              label = { Text("Device Name") },
              singleLine = true,
              modifier = Modifier.weight(1f).testTag("onboarding_device_name_input"),
            )
            OutlinedTextField(
              value = locationLabel,
              onValueChange = { locationLabel = it },
              label = { Text("City") },
              singleLine = true,
              modifier = Modifier.weight(1f).testTag("onboarding_city_input"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = { onTestBackend(serverUrl) },
              enabled = serverUrl.isNotBlank() && !state.isCheckingBackend,
              modifier = Modifier.minimumInteractiveComponentSize().testTag("onboarding_test_backend_button"),
            ) {
              if (state.isCheckingBackend) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(6.dp))
              }
              Text("Test Health")
            }

            state.backendHealth?.let { health ->
              Text(
                text = if (health.reachable) "OK • ${health.latencyMs} ms" else "Unreachable",
                style = MaterialTheme.typography.labelMedium,
                color = if (health.reachable) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
              )
            }
          }
        }
      }
    }

    item {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
          onClick = {
            onCompleteOnboarding(
              state.settings.copy(
                signalingServerUrl = serverUrl.trim(),
                deviceName = deviceName.trim().ifBlank { state.settings.deviceName },
                locationLabel = locationLabel.trim().ifBlank { state.settings.locationLabel },
                hasCompletedOnboarding = true,
              ),
            )
          },
          modifier =
            Modifier.fillMaxWidth().height(54.dp).minimumInteractiveComponentSize().testTag("onboarding_get_started_button"),
          shape = RoundedCornerShape(16.dp),
        ) {
          Text(stringResource(R.string.action_get_started))
          Spacer(modifier = Modifier.width(8.dp))
          Icon(imageVector = Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
        }
        TextButton(
          onClick = { onCompleteOnboarding(state.settings.copy(hasCompletedOnboarding = true)) },
          modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("onboarding_skip_button"),
        ) {
          Text("Skip for now (configure later in Settings or via QR)")
        }
      }
    }
  }
}

@Composable
private fun OnboardingFeatureRow(
  icon: ImageVector,
  title: String,
  subtitle: String,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceVariant,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Surface(
        modifier = Modifier.size(40.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(imageVector = icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
      }
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}
