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
            includeGoogleApp = source.getBoolean(KEY_INCLUDE_GOOGLE_APP, false),
            language = source.getString(KEY_LANGUAGE, "auto") ?: "auto",
        )
    }

    fun save(config: GeminiTraceConfig) {
        prefs.edit {
            putString(KEY_SERVER_URL, config.normalizedServerUrl)
            putBoolean(KEY_ONLY_OVER_GEMINI, config.onlyOverGemini)
            putBoolean(KEY_INCLUDE_GOOGLE_APP, config.includeGoogleApp)
            putString(KEY_LANGUAGE, config.language)
        }
    }

    companion object {
        private const val PREFS_NAME = "gemini_trace_prefs"
        private const val LEGACY_PREFS_NAME = "gw_pi_overlay_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_ONLY_OVER_GEMINI = "only_over_gemini"
        private const val KEY_INCLUDE_GOOGLE_APP = "include_google_app"
        private const val KEY_LANGUAGE = "language"
    }
}
