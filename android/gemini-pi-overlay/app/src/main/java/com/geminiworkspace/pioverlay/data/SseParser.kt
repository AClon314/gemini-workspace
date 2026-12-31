package com.geminiworkspace.pioverlay.data

class SseParser {
    private var currentId: String? = null
    private var currentEvent: String = "message"
    private val dataLines = ArrayList<String>()

    fun feedLine(rawLine: String): SseFrame? {
        val line = rawLine.trimEnd('\r')
        if (line.isEmpty()) {
            return dispatch()
        }
        if (line.startsWith(":")) {
            return null
        }

        val colon = line.indexOf(':')
        val field = if (colon == -1) line else line.substring(0, colon)
        var value = if (colon == -1) "" else line.substring(colon + 1)
        if (value.startsWith(" ")) {
            value = value.substring(1)
        }

        when (field) {
            "event" -> currentEvent = value.ifEmpty { "message" }
            "data" -> dataLines.add(value)
            "id" -> if (!value.contains('\u0000')) currentId = value
        }
        return null
    }

    fun reset() {
        currentId = null
        currentEvent = "message"
        dataLines.clear()
    }

    private fun dispatch(): SseFrame? {
        if (dataLines.isEmpty()) {
            currentEvent = "message"
            currentId = null
            return null
        }
        val frame = SseFrame(
            id = currentId,
            event = currentEvent.ifEmpty { "message" },
            data = dataLines.joinToString("\n"),
        )
        currentEvent = "message"
        currentId = null
        dataLines.clear()
        return frame
    }
}
