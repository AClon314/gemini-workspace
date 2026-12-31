package com.geminiworkspace.pioverlay.data

import org.json.JSONObject

data class SubagentLane(
    val mcpSessionId: String,
    val shortId: String,
    val status: CallStatus,
    val runningCount: Int,
    val errorCount: Int,
    val callCount: Int,
    val latestToolSummary: String,
    val calls: List<ActivityCallRecord>,
)

data class ClusterView(
    val lanes: List<SubagentLane>,
    val runningCallCount: Int,
    val runningSessionCount: Int,
    val focusedSessionId: String?,
    val isPinned: Boolean,
)

object SessionClusterer {
    fun cluster(calls: List<ActivityCallRecord>, pinnedSessionId: String?): ClusterView {
        val grouped = LinkedHashMap<String, MutableList<ActivityCallRecord>>()
        for (call in calls) {
            val sid = call.mcpSessionId.ifBlank { "stateless" }
            grouped.getOrPut(sid) { ArrayList() }.add(call)
        }

        val lanes = grouped.entries.map { (sid, list) ->
            val sorted = list.sortedByDescending { it.id }
            val runningCount = sorted.count { it.status == CallStatus.RUNNING }
            val errorCount = sorted.count { it.status == CallStatus.ERROR || it.isError }
            val newest = sorted.firstOrNull()
            val status = when {
                runningCount > 0 -> CallStatus.RUNNING
                newest?.status == CallStatus.ERROR || errorCount > 0 -> CallStatus.ERROR
                else -> CallStatus.OK
            }
            SubagentLane(
                mcpSessionId = sid,
                shortId = if (sid == "stateless") "stateless" else sid.take(8),
                status = status,
                runningCount = runningCount,
                errorCount = errorCount,
                callCount = sorted.size,
                latestToolSummary = newest?.let { summarizeTool(it.tool, it.argsJson) } ?: "session",
                calls = sorted,
            )
        }.sortedWith(
            compareByDescending<SubagentLane> { it.runningCount > 0 }
                .thenByDescending { it.calls.firstOrNull()?.id ?: 0L },
        )

        val pinnedExists = pinnedSessionId != null && lanes.any { it.mcpSessionId == pinnedSessionId }
        val focused = if (pinnedExists) pinnedSessionId else lanes.firstOrNull()?.mcpSessionId

        return ClusterView(
            lanes = lanes,
            runningCallCount = lanes.sumOf { it.runningCount },
            runningSessionCount = lanes.count { it.runningCount > 0 },
            focusedSessionId = focused,
            isPinned = pinnedExists,
        )
    }

    fun summarizeTool(tool: String, argsJson: String): String {
        val hint = extractArgHint(argsJson)
        return if (hint.isEmpty()) tool else "$tool · $hint"
    }

    fun extractArgHint(argsJson: String): String {
        if (argsJson.isBlank() || argsJson == "{}") return ""
        return try {
            val obj = JSONObject(argsJson)
            val keys = listOf("Path", "path", "TargetFile", "CommandLine", "command", "toolSummary", "pattern", "query", "cwd")
            for (k in keys) {
                val v = obj.optString(k, "").trim()
                if (v.isNotEmpty()) {
                    val cleaned = if (k.contains("path", ignoreCase = true) || k == "TargetFile" || k == "cwd") {
                        shortenPath(v)
                    } else {
                        v.replace(Regex("\\s+"), " ")
                    }
                    return truncate(cleaned, 48)
                }
            }
            val queries = obj.optJSONArray("queries")
            if (queries != null && queries.length() > 0) {
                return "${queries.length()} queries"
            }
            val edits = obj.optJSONArray("edits")
            if (edits != null && edits.length() > 0) {
                return "${edits.length()} edits"
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    fun formatDuration(ms: Long): String = when {
        ms < 1_000L -> "${ms.coerceAtLeast(0L)} ms"
        ms < 60_000L -> String.format("%.1f s", ms / 1_000.0)
        else -> "${ms / 60_000L}m ${(ms % 60_000L) / 1_000L}s"
    }

    private fun shortenPath(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return if (parts.size <= 2) path else "…/${parts.takeLast(2).joinToString("/")}"
    }

    private fun truncate(text: String, max: Int): String =
        if (text.length <= max) text else "${text.take(max - 1)}…"
}
