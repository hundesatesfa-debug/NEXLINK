package com.example.data

import android.content.Context
import android.os.Build
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.network.ConnectionHistoryItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.nexlinkDataStore by preferencesDataStore(name = "nexlink_prefs")

data class NexlinkSettings(
  val signalingServerUrl: String = "http://10.0.2.2:8000",
  val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
  val locationLabel: String = "Haramaya, ET",
  val bandwidthLimitMbps: Int = 50,
)

class SettingsRepository(private val context: Context) {
  private val json = Json { ignoreUnknownKeys = true }

  private val keyServerUrl = stringPreferencesKey("signaling_server_url")
  private val keyDeviceName = stringPreferencesKey("device_name")
  private val keyLocationLabel = stringPreferencesKey("location_label")
  private val keyBandwidthLimit = intPreferencesKey("bandwidth_limit_mbps")
  private val keyHistoryJson = stringPreferencesKey("connection_history_json")

  val settingsFlow: Flow<NexlinkSettings> =
    context.nexlinkDataStore.data.map { prefs ->
      val defaultName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android Device" }
      NexlinkSettings(
        signalingServerUrl = prefs[keyServerUrl] ?: "http://10.0.2.2:8000",
        deviceName = prefs[keyDeviceName] ?: defaultName,
        locationLabel = prefs[keyLocationLabel] ?: "Haramaya, ET",
        bandwidthLimitMbps = prefs[keyBandwidthLimit] ?: 50,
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
      prefs[keyServerUrl] = settings.signalingServerUrl.trim()
      prefs[keyDeviceName] = settings.deviceName.trim()
      prefs[keyLocationLabel] = settings.locationLabel.trim()
      prefs[keyBandwidthLimit] = settings.bandwidthLimitMbps.coerceIn(5, 500)
    }
  }

  suspend fun appendHistory(item: ConnectionHistoryItem) {
    context.nexlinkDataStore.edit { prefs ->
      val current =
        prefs[keyHistoryJson]
          ?.let { runCatching { json.decodeFromString<List<ConnectionHistoryItem>>(it) }.getOrNull() }
          ?: emptyList()
      val updated = (listOf(item) + current).take(25)
      prefs[keyHistoryJson] = json.encodeToString(updated)
    }
  }

  suspend fun clearHistory() {
    context.nexlinkDataStore.edit { prefs ->
      prefs.remove(keyHistoryJson)
    }
  }
}
