package com.geminispace.geminitrace.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min
import kotlin.math.pow

data class StreamUiState(
    val connectionState: ConnectionState = ConnectionState.IDLE,
    val lastError: String? = null,
    val activeSessions: Int = 0,
    val latestEventId: Long = 0L,
    val calls: List<ActivityCallRecord> = emptyList(),
    val threads: List<ThreadTraceSummary> = emptyList(),
)

class HttpStatusException(val code: Int, message: String) : Exception(message)

class ActivityStreamClient(
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(StreamUiState())
    val state: StateFlow<StreamUiState> = _state.asStateFlow()

    private var streamJob: Job? = null
    @Volatile
    private var currentConn: HttpURLConnection? = null

    @Volatile
    private var cachedDeviceSession: DeviceSessionToken? = null
    @Volatile
    private var cachedDeviceBaseUrl: String? = null

    private fun clearDeviceSession() {
        cachedDeviceSession = null
        cachedDeviceBaseUrl = null
    }

    private fun resolveBearerTokenSync(config: GeminiTraceConfig, forceRefresh: Boolean = false): String {
        val baseUrl = config.normalizedServerUrl
        val now = System.currentTimeMillis()
        val existing = cachedDeviceSession
        if (!forceRefresh && existing != null && cachedDeviceBaseUrl == baseUrl && existing.expiresAtMs - now > 60_000L) {
            return existing.token
        }
        val session = DeviceKeyAuth.authenticateSync(baseUrl)
        cachedDeviceSession = session
        cachedDeviceBaseUrl = baseUrl
        return session.token
    }

    fun start(config: GeminiTraceConfig) {
        stop()
        val baseUrl = config.normalizedServerUrl
        streamJob = scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (isActive) {
                _state.update {
                    it.copy(
                        connectionState = if (attempt == 0) ConnectionState.CONNECTING else ConnectionState.RECONNECTING,
                        lastError = null,
                    )
                }

                try {
                    val token = resolveBearerTokenSync(config)
                    val snapshot = try {
                        fetchCallsSync(baseUrl, token)
                    } catch (e: HttpStatusException) {
                        if (e.code == 401) {
                            clearDeviceSession()
                            val freshToken = resolveBearerTokenSync(config, forceRefresh = true)
                            fetchCallsSync(baseUrl, freshToken)
                        } else {
                            throw e
                        }
                    }
                    applySnapshot(snapshot)
                    attempt = 0

                    val activeToken = cachedDeviceSession?.token ?: token
                    openSseSync(baseUrl, activeToken, _state.value.latestEventId) { frame ->
                        handleFrame(frame, baseUrl, activeToken)
                    }
                } catch (e: DeviceUnauthorizedException) {
                    clearDeviceSession()
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.UNAUTHORIZED,
                            lastError = e.message ?: I18n.t("common.status.auth_required"),
                        )
                    }
                    return@launch
                } catch (e: HttpStatusException) {
                    if (e.code == 401 || e.code == 403) {
                        clearDeviceSession()
                        _state.update {
                            it.copy(
                                connectionState = ConnectionState.UNAUTHORIZED,
                                lastError = "Auth rejected (HTTP ${e.code})",
                            )
                        }
                        return@launch
                    }
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.ERROR,
                            lastError = e.message ?: "HTTP ${e.code}",
                        )
                    }
                } catch (e: Exception) {
                    if (!isActive) return@launch
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.ERROR,
                            lastError = e.message ?: "Disconnected",
                        )
                    }
                }

                if (!isActive) return@launch
                val backoffMs = min(15_000L, (1_000.0 * 2.0.pow(attempt.coerceAtMost(5))).toLong())
                attempt += 1
                _state.update { it.copy(connectionState = ConnectionState.RECONNECTING) }
                delay(backoffMs)
            }
        }
    }

    fun stop() {
        streamJob?.cancel()
        streamJob = null
        try {
            currentConn?.disconnect()
        } catch (_: Exception) {
        }
        currentConn = null
        _state.update { it.copy(connectionState = ConnectionState.IDLE) }
    }

    suspend fun testConnection(config: GeminiTraceConfig): Result<ActivitySnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val baseUrl = config.normalizedServerUrl
                val token = resolveBearerTokenSync(config, forceRefresh = true)
                try {
                    fetchCallsSync(baseUrl, token)
                } catch (e: HttpStatusException) {
                    if (e.code == 401) {
                        clearDeviceSession()
                        val freshToken = resolveBearerTokenSync(config, forceRefresh = true)
                        fetchCallsSync(baseUrl, freshToken)
                    } else {
                        throw e
                    }
                }
            }
        }

    fun submitBindings(config: GeminiTraceConfig, bindings: List<TraceBinding>) {
        if (bindings.isEmpty()) return
        // Optimistic local state update for instant Turn/Thread scoping
        applyBindingsLocally(bindings)
        val baseUrl = config.normalizedServerUrl
        scope.launch(Dispatchers.IO) {
            runCatching {
                val token = resolveBearerTokenSync(config)
                val payload = JSONObject().apply {
                    val arr = JSONArray()
                    for (b in bindings.take(50)) {
                        arr.put(b.toJson())
                    }
                    put("bindings", arr)
                }.toString()
                val conn = (URL("$baseUrl/web/api/bindings").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                try {
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    fun killAllRunning(
        config: GeminiTraceConfig,
        onResult: ((Result<String>) -> Unit)? = null,
    ) {
        val baseUrl = config.normalizedServerUrl
        scope.launch(Dispatchers.IO) {
            val res = runCatching {
                var token = resolveBearerTokenSync(config)
                fun doPost(bearer: String): Pair<Int, String> {
                    val conn = (URL("$baseUrl/web/api/kill-all").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 8_000
                        readTimeout = 8_000
                        setRequestProperty("Authorization", "Bearer $bearer")
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                    return try {
                        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write("{}") }
                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        code to body
                    } finally {
                        conn.disconnect()
                    }
                }
                var (code, body) = doPost(token)
                if (code == 401) {
                    clearDeviceSession()
                    token = resolveBearerTokenSync(config, forceRefresh = true)
                    val retry = doPost(token)
                    code = retry.first
                    body = retry.second
                }
                if (code !in 200..299) {
                    throw HttpStatusException(code, "HTTP $code")
                }
                val json = JSONObject(body)
                val tasks = json.optInt("killedTasks", 0)
                val execs = json.optInt("killedExecutions", 0)
                "已终止 $tasks 个命令, $execs 个脚本"
            }
            if (onResult != null) {
                withContext(Dispatchers.Main) { onResult(res) }
            }
        }
    }

    private fun applyBindingsLocally(bindings: List<TraceBinding>) {
        val byCallId = bindings.associateBy { it.callId }
        _state.update { current ->
            val updatedCalls = current.calls.map { call ->
                val b = byCallId[call.id]
                if (b != null) call.copy(binding = b) else call
            }
            current.copy(calls = updatedCalls)
        }
    }

    private fun fetchCallsSync(baseUrl: String, token: String): ActivitySnapshot {
        val conn = (URL("$baseUrl/web/api/calls").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 12_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw HttpStatusException(code, "HTTP $code ${conn.responseMessage}")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return ActivitySnapshot.fromJson(body)
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun openSseSync(
        baseUrl: String,
        token: String,
        lastEventId: Long,
        onFrame: (SseFrame) -> Unit,
    ) {
        val conn = (URL("$baseUrl/web/api/events").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 45_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "text/event-stream")
            if (lastEventId > 0L) {
                setRequestProperty("Last-Event-ID", lastEventId.toString())
            }
        }
        currentConn = conn
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw HttpStatusException(code, "HTTP $code ${conn.responseMessage}")
            }
            _state.update { it.copy(connectionState = ConnectionState.CONNECTED, lastError = null) }

            val parser = SseParser()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    val frame = parser.feedLine(line)
                    if (frame != null) {
                        onFrame(frame)
                    }
                }
            }
        } finally {
            if (currentConn === conn) currentConn = null
            conn.disconnect()
        }
    }

    private fun handleFrame(frame: SseFrame, baseUrl: String, token: String) {
        when (frame.event) {
            "ready" -> {
                val obj = runCatching { JSONObject(frame.data) }.getOrNull() ?: return
                val latest = obj.optLong("latestEventId", 0L)
                val active = obj.optInt("activeSessions", 0)
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.CONNECTED,
                        activeSessions = active,
                        latestEventId = maxOf(it.latestEventId, latest),
                        lastError = null,
                    )
                }
            }
            "resync" -> {
                runCatching { fetchCallsSync(baseUrl, token) }.onSuccess { applySnapshot(it) }
            }
            "binding.updated" -> {
                val obj = runCatching { JSONObject(frame.data) }.getOrNull() ?: return
                val eventId = obj.optLong("eventId", 0L)
                val arr = obj.optJSONArray("bindings") ?: return
                val parsed = buildList {
                    for (i in 0 until arr.length()) {
                        TraceBinding.fromJson(arr.optJSONObject(i))?.let { add(it) }
                    }
                }
                if (parsed.isNotEmpty()) {
                    applyBindingsLocally(parsed)
                    _state.update { it.copy(latestEventId = maxOf(it.latestEventId, eventId)) }
                }
            }
            "call.started", "call.finished" -> {
                val obj = runCatching { JSONObject(frame.data) }.getOrNull() ?: return
                val eventId = obj.optLong("eventId", 0L)
                val callObj = obj.optJSONObject("call") ?: return
                val record = ActivityCallRecord.fromJson(callObj)
                _state.update { current ->
                    val merged = LinkedHashMap<Long, ActivityCallRecord>()
                    val existingMatch = current.calls.firstOrNull { it.id == record.id }
                    val mergedRecord = if (record.binding == null && existingMatch?.binding != null) {
                        record.copy(binding = existingMatch.binding)
                    } else {
                        record
                    }
                    merged[mergedRecord.id] = mergedRecord
                    for (existing in current.calls) {
                        if (!merged.containsKey(existing.id)) {
                            merged[existing.id] = existing
                        }
                    }
                    val sorted = merged.values.sortedByDescending { it.id }.take(150)
                    current.copy(
                        latestEventId = maxOf(current.latestEventId, eventId),
                        calls = sorted,
                    )
                }
            }
        }
    }

    private fun applySnapshot(snapshot: ActivitySnapshot) {
        _state.update { current ->
            val existingBindings = current.calls.mapNotNull { c -> c.binding?.let { c.id to it } }.toMap()
            val mergedCalls = snapshot.calls.map { c ->
                if (c.binding == null && existingBindings.containsKey(c.id)) {
                    c.copy(binding = existingBindings[c.id])
                } else {
                    c
                }
            }
            current.copy(
                activeSessions = snapshot.activeSessions,
                latestEventId = maxOf(current.latestEventId, snapshot.latestEventId),
                calls = mergedCalls.sortedByDescending { it.id }.take(150),
                threads = snapshot.threads,
                lastError = null,
            )
        }
    }
}
