package com.geminispace.geminitrace.data

import android.content.Context
import androidx.core.content.edit

class ConfigStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): GeminiTraceConfig {
        val legacyPrefs = if (!prefs.contains(KEY_SERVER_URL)) {
            appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        } else {
            null
        }
        val source = if (legacyPrefs?.contains(KEY_SERVER_URL) == true) legacyPrefs else prefs
        return GeminiTraceConfig(
            serverUrl = source.getString(KEY_SERVER_URL, GeminiTraceConfig.DEFAULT_SERVER_URL)
                ?: GeminiTraceConfig.DEFAULT_SERVER_URL,
            onlyOverGemini = source.getBoolean(KEY_ONLY_OVER_GEMINI, true),
            language = source.getString(KEY_LANGUAGE, "auto") ?: "auto",
            liveRefreshIntervalMs = source.getLong(
                KEY_LIVE_REFRESH_MS,
                GeminiTraceConfig.DEFAULT_LIVE_REFRESH_MS,
            ).coerceIn(
                GeminiTraceConfig.MIN_LIVE_REFRESH_MS,
                GeminiTraceConfig.MAX_LIVE_REFRESH_MS,
            ),
            allowInsecureHttp = source.getBoolean(KEY_ALLOW_INSECURE_HTTP, false),
        )
    }

    fun save(config: GeminiTraceConfig) {
        prefs.edit {
            putString(KEY_SERVER_URL, config.normalizedServerUrl)
            putBoolean(KEY_ONLY_OVER_GEMINI, config.onlyOverGemini)
            putString(KEY_LANGUAGE, config.language)
            putLong(KEY_LIVE_REFRESH_MS, config.clampedLiveRefreshIntervalMs)
            putBoolean(KEY_ALLOW_INSECURE_HTTP, config.allowInsecureHttp)
        }
    }

    companion object {
        private const val PREFS_NAME = "gemini_trace_prefs"
        private const val LEGACY_PREFS_NAME = "gw_pi_overlay_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_ONLY_OVER_GEMINI = "only_over_gemini"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_LIVE_REFRESH_MS = "live_refresh_interval_ms"
        private const val KEY_ALLOW_INSECURE_HTTP = "allow_insecure_http"
    }
}
