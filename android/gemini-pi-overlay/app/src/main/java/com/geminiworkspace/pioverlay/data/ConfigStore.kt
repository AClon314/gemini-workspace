package com.geminiworkspace.pioverlay.data

import android.content.Context
import androidx.core.content.edit

class ConfigStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PiOverlayConfig = PiOverlayConfig(
        serverUrl = prefs.getString(KEY_SERVER_URL, PiOverlayConfig.DEFAULT_SERVER_URL)
            ?: PiOverlayConfig.DEFAULT_SERVER_URL,
        readToken = prefs.getString(KEY_READ_TOKEN, "") ?: "",
        onlyOverGemini = prefs.getBoolean(KEY_ONLY_OVER_GEMINI, true),
        includeGoogleApp = prefs.getBoolean(KEY_INCLUDE_GOOGLE_APP, false),
    )

    fun save(config: PiOverlayConfig) {
        prefs.edit {
            putString(KEY_SERVER_URL, config.normalizedServerUrl)
            putString(KEY_READ_TOKEN, config.readToken.trim())
            putBoolean(KEY_ONLY_OVER_GEMINI, config.onlyOverGemini)
            putBoolean(KEY_INCLUDE_GOOGLE_APP, config.includeGoogleApp)
        }
    }

    companion object {
        private const val PREFS_NAME = "gw_pi_overlay_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_READ_TOKEN = "read_token"
        private const val KEY_ONLY_OVER_GEMINI = "only_over_gemini"
        private const val KEY_INCLUDE_GOOGLE_APP = "include_google_app"
    }
}
