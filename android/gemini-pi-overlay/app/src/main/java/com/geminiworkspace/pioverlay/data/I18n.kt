package com.geminiworkspace.pioverlay.data

import android.content.Context
import org.json.JSONObject
import java.util.Locale

object I18n {
    private val dictionaries = HashMap<String, Map<String, String>>()
    @Volatile
    private var loaded = false
    @Volatile
    private var overrideLocale: String = "auto"

    @Synchronized
    fun init(context: Context, languagePref: String = "auto") {
        overrideLocale = languagePref
        if (loaded) return
        val assets = context.applicationContext.assets
        for (code in listOf("en", "zh-CN")) {
            val map = runCatching {
                val raw = assets.open("i18n/$code.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(raw)
                buildMap {
                    val keys = json.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        put(k, json.optString(k, k))
                    }
                }
            }.getOrDefault(emptyMap())
            dictionaries[code] = map
        }
        loaded = true
    }

    fun setLanguage(languagePref: String) {
        overrideLocale = languagePref
    }

    fun resolvedLocale(): String {
        val pref = overrideLocale.trim().lowercase(Locale.ROOT)
        if (pref == "zh-cn" || pref.startsWith("zh")) return "zh-CN"
        if (pref == "en" || pref.startsWith("en")) return "en"
        val sys = Locale.getDefault().language.lowercase(Locale.ROOT)
        return if (sys.startsWith("zh")) "zh-CN" else "en"
    }

    fun t(key: String, vararg args: Pair<String, Any?>): String {
        val loc = resolvedLocale()
        val template = dictionaries[loc]?.get(key)
            ?: dictionaries["en"]?.get(key)
            ?: key
        if (args.isEmpty()) return template
        var result = template
        for ((name, value) in args) {
            result = result.replace("{$name}", value?.toString() ?: "")
        }
        return result
    }
}
