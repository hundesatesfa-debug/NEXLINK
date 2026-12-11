package com.example.data

import android.content.Context
import android.os.Build
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.example.network.ConnectionHistoryItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.nexlinkDataStore by preferencesDataStore(name = "nexlink_prefs")

enum class ThemeMode {
  SYSTEM,
  LIGHT,
  DARK,
}

data class NexlinkSettings(
  val signalingServerUrl: String = BuildConfig.DEFAULT_BACKEND_URL,
  val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" },
  val locationLabel: String = "Ethiopia",
  val bandwidthLimitMbps: Int = 50,
  val autoReconnect: Boolean = true,
  val preferIpv6: Boolean = true,
  val themeMode: ThemeMode = ThemeMode.SYSTEM,
  val hasCompletedOnboarding: Boolean = false,
)

class SettingsRepository(private val context: Context) {
  private val json = Json { ignoreUnknownKeys = true }

  private val keyServerUrlEnc = stringPreferencesKey("signaling_server_url_enc")
  private val keyServerUrlLegacy = stringPreferencesKey("signaling_server_url")
  private val keyDeviceName = stringPreferencesKey("device_name")
  private val keyLocationLabel = stringPreferencesKey("location_label")
  private val keyBandwidthLimit = intPreferencesKey("bandwidth_limit_mbps")
  private val keyAutoReconnect = booleanPreferencesKey("auto_reconnect")
  private val keyPreferIpv6 = booleanPreferencesKey("prefer_ipv6")
  private val keyThemeMode = stringPreferencesKey("theme_mode")
  private val keyOnboardingDone = booleanPreferencesKey("onboarding_done")
  private val keyHistoryJson = stringPreferencesKey("connection_history_json")

  val settingsFlow: Flow<NexlinkSettings> =
    context.nexlinkDataStore.data.map { prefs ->
      val defaultName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }
      val encUrl = prefs[keyServerUrlEnc]
      val legacyUrl = prefs[keyServerUrlLegacy]
      val resolvedUrl =
        when {
          !encUrl.isNullOrBlank() -> SecureConfigStore.decrypt(encUrl)
          !legacyUrl.isNullOrBlank() && !legacyUrl.contains("10.0.2.2") -> legacyUrl
          else -> BuildConfig.DEFAULT_BACKEND_URL
        }
      val theme =
        prefs[keyThemeMode]?.let { raw -> runCatching { ThemeMode.valueOf(raw) }.getOrNull() }
          ?: ThemeMode.SYSTEM

      NexlinkSettings(
        signalingServerUrl = resolvedUrl,
        deviceName = prefs[keyDeviceName] ?: defaultName,
        locationLabel = prefs[keyLocationLabel] ?: "Ethiopia",
        bandwidthLimitMbps = prefs[keyBandwidthLimit] ?: 50,
        autoReconnect = prefs[keyAutoReconnect] ?: true,
        preferIpv6 = prefs[keyPreferIpv6] ?: true,
        themeMode = theme,
        hasCompletedOnboarding = prefs[keyOnboardingDone] ?: false,
      )
    }

  val historyFlow: Flow<List<ConnectionHistoryItem>> =
    context.nexlinkDataStore.data.map { prefs ->
      val raw = prefs[keyHistoryJson] ?: return@map emptyList()
      runCatching { json.decodeFromString<List<ConnectionHistoryItem>>(raw) }
        .getOrDefault(emptyList())
    }

  suspend fun saveSettings(settings: NexlinkSettings) {
    context.nexlinkDataStore.edit { prefs ->
      val cleanUrl = settings.signalingServerUrl.trim()
      if (cleanUrl.isNotBlank()) {
        prefs[keyServerUrlEnc] = SecureConfigStore.encrypt(cleanUrl)
      } else {
        prefs.remove(keyServerUrlEnc)
      }
      prefs.remove(keyServerUrlLegacy)
      prefs[keyDeviceName] = settings.deviceName.trim()
      prefs[keyLocationLabel] = settings.locationLabel.trim()
      prefs[keyBandwidthLimit] = settings.bandwidthLimitMbps.coerceIn(5, 500)
      prefs[keyAutoReconnect] = settings.autoReconnect
      prefs[keyPreferIpv6] = settings.preferIpv6
      prefs[keyThemeMode] = settings.themeMode.name
      prefs[keyOnboardingDone] = settings.hasCompletedOnboarding
    }
  }

  suspend fun markOnboardingCompleted(completed: Boolean = true) {
    context.nexlinkDataStore.edit { prefs ->
      prefs[keyOnboardingDone] = completed
    }
  }

  suspend fun appendHistory(item: ConnectionHistoryItem) {
    context.nexlinkDataStore.edit { prefs ->
      val current =
        prefs[keyHistoryJson]
          ?.let { runCatching { json.decodeFromString<List<ConnectionHistoryItem>>(it) }.getOrNull() }
          ?: emptyList()
      val updated = (listOf(item) + current).take(50)
      prefs[keyHistoryJson] = json.encodeToString(updated)
    }
  }

  suspend fun clearHistory() {
    context.nexlinkDataStore.edit { prefs ->
      prefs.remove(keyHistoryJson)
    }
  }
}
