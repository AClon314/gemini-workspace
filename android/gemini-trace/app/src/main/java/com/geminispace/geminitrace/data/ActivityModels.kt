package com.geminispace.geminitrace.data

import com.geminispace.geminitrace.BuildConfig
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

data class TraceBinding(
    val callId: Long,
    val threadKey: String,
    val threadTitle: String,
    val turnHash: String,
    val promptPreview: String,
    val source: String = "android",
    val boundAt: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("callId", callId)
        put("threadKey", threadKey)
        put("threadTitle", threadTitle)
        put("turnHash", turnHash)
        put("promptPreview", promptPreview)
        put("source", source)
    }

    companion object {
        fun fromJson(obj: JSONObject?): TraceBinding? {
            if (obj == null) return null
            val threadKey = obj.optString("threadKey", "").trim()
            val turnHash = obj.optString("turnHash", "").trim()
            if (threadKey.isEmpty() || turnHash.isEmpty()) return null
            return TraceBinding(
                callId = obj.optLong("callId", 0L),
                threadKey = threadKey,
                threadTitle = obj.optString("threadTitle", threadKey).ifBlank { threadKey },
                turnHash = turnHash,
                promptPreview = obj.optString("promptPreview", ""),
                source = obj.optString("source", "android"),
                boundAt = obj.optString("boundAt", ""),
            )
        }
    }
}

data class ThreadTraceSummary(
    val threadKey: String,
    val threadTitle: String,
    val turnCount: Int,
    val callCount: Int,
    val lastBoundAt: String,
) {
    companion object {
        fun fromJson(obj: JSONObject): ThreadTraceSummary = ThreadTraceSummary(
            threadKey = obj.optString("threadKey", ""),
            threadTitle = obj.optString("threadTitle", ""),
            turnCount = obj.optInt("turnCount", 0),
            callCount = obj.optInt("callCount", 0),
            lastBoundAt = obj.optString("lastBoundAt", ""),
        )
    }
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
    val argsTokens: Int = 0,
    val genMs: Long? = null,
    val toksPerSec: Double? = null,
    val binding: TraceBinding? = null,
) {
    companion object {
        fun fromJson(obj: JSONObject): ActivityCallRecord {
            val isError = obj.optBoolean("isError", false)
            val createdAt = obj.optString("createdAt", "")
            val id = obj.optLong("id", 0L)
            val rawBinding = TraceBinding.fromJson(obj.optJSONObject("binding"))
                ?.let { if (it.callId == 0L) it.copy(callId = id) else it }
            val rawGenMs = if (obj.isNull("genMs")) null else obj.optLong("genMs", -1L).takeIf { it >= 0L }
            val rawToks = if (obj.isNull("toksPerSec")) null else obj.optDouble("toksPerSec", Double.NaN)
                .takeIf { !it.isNaN() && it > 0.0 }
            return ActivityCallRecord(
                id = id,
                createdAt = createdAt,
                updatedAt = obj.optString("updatedAt", createdAt),
                mcpSessionId = obj.optString("mcpSessionId", "stateless"),
                tool = obj.optString("tool", "unknown"),
                argsJson = obj.optString("argsJson", "{}"),
                outputPreview = obj.optString("outputPreview", ""),
                durationMs = obj.optLong("durationMs", 0L),
                isError = isError,
                status = CallStatus.from(obj.optString("status", ""), isError),
                argsTokens = obj.optInt("argsTokens", 0),
                genMs = rawGenMs,
                toksPerSec = rawToks,
                binding = rawBinding,
            )
        }
    }
}

data class ActivitySnapshot(
    val activeSessions: Int,
    val latestEventId: Long,
    val calls: List<ActivityCallRecord>,
    val threads: List<ThreadTraceSummary> = emptyList(),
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
            val threadsArr = root.optJSONArray("threads")
            val threads = buildList {
                if (threadsArr != null) {
                    for (i in 0 until threadsArr.length()) {
                        val item = threadsArr.optJSONObject(i) ?: continue
                        add(ThreadTraceSummary.fromJson(item))
                    }
                }
            }
            return ActivitySnapshot(
                activeSessions = root.optInt("activeSessions", 0),
                latestEventId = root.optLong("latestEventId", 0L),
                calls = calls,
                threads = threads,
            )
        }
    }
}

data class SseFrame(
    val id: String?,
    val event: String,
    val data: String,
)

data class GeminiTraceConfig(
    val serverUrl: String = DEFAULT_SERVER_URL,
    val onlyOverGemini: Boolean = true,
    val language: String = "auto",
    val liveRefreshIntervalMs: Long = DEFAULT_LIVE_REFRESH_MS,
    val allowInsecureHttp: Boolean = false,
) {
    val normalizedServerUrl: String
        get() = serverUrl.trim().trimEnd('/').ifEmpty { DEFAULT_SERVER_URL }

    val clampedLiveRefreshIntervalMs: Long
        get() = liveRefreshIntervalMs.coerceIn(MIN_LIVE_REFRESH_MS, MAX_LIVE_REFRESH_MS)

    companion object {
        val DEFAULT_SERVER_URL: String = BuildConfig.DEFAULT_SERVER_URL
        const val DEFAULT_LIVE_REFRESH_MS: Long = 500L
        const val MIN_LIVE_REFRESH_MS: Long = 200L
        const val MAX_LIVE_REFRESH_MS: Long = 5000L
    }
}

/**
 * Shared server-side throughput (tok/s) aggregation used by both OverlayController and TraceDrawerActivity.
 */
object TurnMetrics {
    fun computeServerToksPerSec(
        calls: List<ActivityCallRecord>,
        turnHash: String?,
        threadKey: String?,
        isLiveTurn: Boolean,
        baselineCallId: Long,
    ): Double? {
        val turnCalls = calls.filter { call ->
            (turnHash != null && call.binding?.turnHash == turnHash) ||
                (isLiveTurn && call.binding == null && call.id > baselineCallId)
        }
        aggregateServerToksPerSec(turnCalls)?.let { return it }
        if (threadKey != null) {
            val threadCalls = calls.filter { it.binding?.threadKey == threadKey }
            return aggregateServerToksPerSec(threadCalls)
        }
        return null
    }

    fun aggregateServerToksPerSec(calls: List<ActivityCallRecord>): Double? {
        val valid = calls.filter { it.toksPerSec != null && it.toksPerSec > 0.1 }
        if (valid.isEmpty()) return null
        var totalTokens = 0L
        var totalGenMs = 0L
        for (c in valid) {
            val gm = c.genMs
            if (gm != null && gm > 0L && c.argsTokens > 0) {
                totalTokens += c.argsTokens
                totalGenMs += gm
            }
        }
        if (totalTokens > 0L && totalGenMs > 0L) {
            return totalTokens.toDouble() / (totalGenMs.toDouble() / 1000.0)
        }
        return valid.first().toksPerSec
    }
}
