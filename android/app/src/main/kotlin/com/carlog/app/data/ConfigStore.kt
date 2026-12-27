package com.carlog.app.data

import android.content.Context
import com.carlog.model.BrezzaConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class ConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("carlog_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _config = MutableStateFlow(load())
    val config: StateFlow<BrezzaConfig> = _config.asStateFlow()

    fun current(): BrezzaConfig = _config.value

    fun update(transform: (BrezzaConfig) -> BrezzaConfig) {
        val next = _config.updateAndGet(transform)
        prefs.edit().putString(KEY_CONFIG, json.encodeToString(next)).apply()
    }

    fun recordLastEngineStopMillis(tsMs: Long) {
        prefs.edit().putLong(KEY_LAST_ENGINE_STOP_MS, tsMs).apply()
    }

    fun lastEngineStopMillis(): Long = prefs.getLong(KEY_LAST_ENGINE_STOP_MS, 0L)

    fun saveKnownFuelMerchant(merchant: String) {
        val clean = merchant.trim().uppercase(java.util.Locale.US)
        if (clean.length < 3) return
        val existing = knownFuelMerchants().toMutableSet()
        existing.add(clean)
        prefs.edit().putStringSet(KEY_KNOWN_MERCHANTS, existing).apply()
    }

    fun knownFuelMerchants(): Set<String> =
        prefs.getStringSet(KEY_KNOWN_MERCHANTS, emptySet())?.toSet() ?: emptySet()

    private fun load(): BrezzaConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return BrezzaConfig()
        return runCatching { json.decodeFromString<BrezzaConfig>(raw) }.getOrDefault(BrezzaConfig())
    }

    companion object {
        private const val KEY_CONFIG = "brezza_config_v1"
        private const val KEY_LAST_ENGINE_STOP_MS = "last_engine_stop_ms"
        private const val KEY_KNOWN_MERCHANTS = "known_fuel_merchants"
    }
}
