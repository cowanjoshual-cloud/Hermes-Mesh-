package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.ConnectionMode
import com.example.model.TailnetSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.tailnetDataStore: DataStore<Preferences> by preferencesDataStore(name = "tailnet_settings")

class TailnetPreferences(private val context: Context) {

    init {
        // Migrate existing plaintext API keys once, without blocking app startup.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                context.tailnetDataStore.edit { prefs ->
                    val legacy = prefs[Keys.TAILSCALE_API_KEY].orEmpty()
                    if (legacy.isNotBlank() && !TailnetSecretCipher.isEncrypted(legacy)) {
                        prefs[Keys.TAILSCALE_API_KEY] = TailnetSecretCipher.encrypt(legacy)
                    }
                }
            }
        }
    }

    private object Keys {
        val CONNECTION_MODE = stringPreferencesKey("connection_mode")
        val OPERATOR_NAME = stringPreferencesKey("operator_name")
        val HUB_HOST = stringPreferencesKey("hub_host")
        val HTTP_PORT = intPreferencesKey("http_port")
        val WS_PORT = intPreferencesKey("ws_port")
        val PING_INTERVAL_SEC = intPreferencesKey("ping_interval_sec")
        val BACKGROUND_SERVICE = booleanPreferencesKey("background_service_enabled")
        val NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val VOICE_ENABLED = booleanPreferencesKey("voice_enabled")
        val JARVIS_AUTO_BOOT = booleanPreferencesKey("jarvis_auto_boot")
        val SETUP_COMPLETED = booleanPreferencesKey("setup_completed")
        val TAILSCALE_API_KEY = stringPreferencesKey("tailscale_api_key")
        val JARVIS_VOICE_NAME = stringPreferencesKey("jarvis_voice_name")
    }

    val settings: Flow<TailnetSettings> = context.tailnetDataStore.data.map { prefs ->
        val modeName = prefs[Keys.CONNECTION_MODE] ?: ConnectionMode.PHONE_HUB.name
        val mode = runCatching { ConnectionMode.valueOf(modeName) }
            .getOrDefault(ConnectionMode.PHONE_HUB)
        TailnetSettings(
            connectionMode = mode,
            operatorName = prefs[Keys.OPERATOR_NAME]?.ifBlank { "Josh" } ?: "Josh",
            hubHost = prefs[Keys.HUB_HOST] ?: "",
            httpPort = prefs[Keys.HTTP_PORT] ?: 8123,
            wsPort = prefs[Keys.WS_PORT] ?: 8124,
            pingIntervalSec = prefs[Keys.PING_INTERVAL_SEC] ?: 15,
            backgroundServiceEnabled = prefs[Keys.BACKGROUND_SERVICE] ?: true,
            notificationsEnabled = prefs[Keys.NOTIFICATIONS_ENABLED] ?: true,
            voiceEnabled = prefs[Keys.VOICE_ENABLED] ?: true,
            jarvisAutoBoot = prefs[Keys.JARVIS_AUTO_BOOT] ?: true,
            setupCompleted = prefs[Keys.SETUP_COMPLETED] ?: false,
            tailscaleApiKey = TailnetSecretCipher.decrypt(prefs[Keys.TAILSCALE_API_KEY] ?: ""),
            jarvisVoiceName = prefs[Keys.JARVIS_VOICE_NAME]?.ifBlank { "Charon" } ?: "Charon"
        )
    }

    suspend fun updateSettings(transform: (TailnetSettings) -> TailnetSettings) {
        context.tailnetDataStore.edit { prefs ->
            val currentMode = runCatching {
                ConnectionMode.valueOf(prefs[Keys.CONNECTION_MODE] ?: ConnectionMode.PHONE_HUB.name)
            }.getOrDefault(ConnectionMode.PHONE_HUB)

            val current = TailnetSettings(
                connectionMode = currentMode,
                operatorName = prefs[Keys.OPERATOR_NAME] ?: "Josh",
                hubHost = prefs[Keys.HUB_HOST] ?: "",
                httpPort = prefs[Keys.HTTP_PORT] ?: 8123,
                wsPort = prefs[Keys.WS_PORT] ?: 8124,
                pingIntervalSec = prefs[Keys.PING_INTERVAL_SEC] ?: 15,
                backgroundServiceEnabled = prefs[Keys.BACKGROUND_SERVICE] ?: true,
                notificationsEnabled = prefs[Keys.NOTIFICATIONS_ENABLED] ?: true,
                voiceEnabled = prefs[Keys.VOICE_ENABLED] ?: true,
                jarvisAutoBoot = prefs[Keys.JARVIS_AUTO_BOOT] ?: true,
                setupCompleted = prefs[Keys.SETUP_COMPLETED] ?: false,
                tailscaleApiKey = TailnetSecretCipher.decrypt(prefs[Keys.TAILSCALE_API_KEY] ?: ""),
                jarvisVoiceName = prefs[Keys.JARVIS_VOICE_NAME]?.ifBlank { "Charon" } ?: "Charon"
            )
            val updated = transform(current)
            prefs[Keys.CONNECTION_MODE] = updated.connectionMode.name
            prefs[Keys.OPERATOR_NAME] = updated.operatorName.ifBlank { "Josh" }.take(32)
            prefs[Keys.HUB_HOST] = updated.hubHost.trim()
            prefs[Keys.HTTP_PORT] = updated.httpPort.coerceIn(1024, 65535)
            prefs[Keys.WS_PORT] = updated.wsPort.coerceIn(1024, 65535)
            prefs[Keys.PING_INTERVAL_SEC] = updated.pingIntervalSec.coerceIn(5, 120)
            prefs[Keys.BACKGROUND_SERVICE] = updated.backgroundServiceEnabled
            prefs[Keys.NOTIFICATIONS_ENABLED] = updated.notificationsEnabled
            prefs[Keys.VOICE_ENABLED] = updated.voiceEnabled
            prefs[Keys.JARVIS_AUTO_BOOT] = updated.jarvisAutoBoot
            prefs[Keys.SETUP_COMPLETED] = updated.setupCompleted
            prefs[Keys.TAILSCALE_API_KEY] = TailnetSecretCipher.encrypt(updated.tailscaleApiKey.trim().take(256))
            prefs[Keys.JARVIS_VOICE_NAME] = updated.jarvisVoiceName.ifBlank { "Charon" }.take(32)
        }
    }
}
