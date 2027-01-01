package com.geminiworkspace.pioverlay.data

import com.geminiworkspace.pioverlay.BuildConfig
import org.json.JSONObject

enum class CallStatus {
    RUNNING, OK, ERROR;

    companion object {
        fun from(raw: String?, isError: Boolean): CallStatus = when (raw) {
            "running" -> RUNNING
            "error" -> ERROR
            "ok" -> OK
            else -> if (isError) ERROR else OK
        }
    }
}

enum class ConnectionState {
    IDLE, CONNECTING, CONNECTED, RECONNECTING, ERROR, UNAUTHORIZED
}

data class ActivityCallRecord(
    val id: Long,
    val createdAt: String,
    val updatedAt: String,
    val mcpSessionId: String,
    val tool: String,
    val argsJson: String,
    val outputPreview: String,
    val durationMs: Long,
    val isError: Boolean,
    val status: CallStatus,
) {
    companion object {
        fun fromJson(obj: JSONObject): ActivityCallRecord {
            val isError = obj.optBoolean("isError", false)
            val createdAt = obj.optString("createdAt", "")
            return ActivityCallRecord(
                id = obj.optLong("id", 0L),
                createdAt = createdAt,
                updatedAt = obj.optString("updatedAt", createdAt),
                mcpSessionId = obj.optString("mcpSessionId", "stateless"),
                tool = obj.optString("tool", "unknown"),
                argsJson = obj.optString("argsJson", "{}"),
                outputPreview = obj.optString("outputPreview", ""),
                durationMs = obj.optLong("durationMs", 0L),
                isError = isError,
                status = CallStatus.from(obj.optString("status", ""), isError),
            )
        }
    }
}

data class ActivitySnapshot(
    val activeSessions: Int,
    val latestEventId: Long,
    val calls: List<ActivityCallRecord>,
) {
    companion object {
        fun fromJson(raw: String): ActivitySnapshot {
            val root = JSONObject(raw)
            val callsArr = root.optJSONArray("calls")
            val calls = buildList {
                if (callsArr != null) {
                    for (i in 0 until callsArr.length()) {
                        val item = callsArr.optJSONObject(i) ?: continue
                        add(ActivityCallRecord.fromJson(item))
                    }
                }
            }
            return ActivitySnapshot(
                activeSessions = root.optInt("activeSessions", 0),
                latestEventId = root.optLong("latestEventId", 0L),
                calls = calls,
            )
        }
    }
}

data class SseFrame(
    val id: String?,
    val event: String,
    val data: String,
)

data class PiOverlayConfig(
    val serverUrl: String = DEFAULT_SERVER_URL,
    val readToken: String = "",
    val onlyOverGemini: Boolean = true,
    val includeGoogleApp: Boolean = false,
) {
    val normalizedServerUrl: String
        get() = serverUrl.trim().trimEnd('/').ifEmpty { DEFAULT_SERVER_URL }

    companion object {
        val DEFAULT_SERVER_URL: String = BuildConfig.DEFAULT_SERVER_URL
    }
}
