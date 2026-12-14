package com.airfiber.dialer

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class RecentCall(
    val remote: String,
    val direction: String,
    val outcome: String,
    val startedAt: Long,
    val duration: Int?,
)

data class LineStatus(
    val registered: Boolean,
    val registrationStatus: String,
    val callId: String?,
    val state: String,
    val remote: String,
    val direction: String,
    val ownership: String,
    val reason: String,
    val statusCode: Int,
    val history: List<RecentCall>,
    val addresses: List<String> = emptyList(),
)

class PhoneException(message: String) : Exception(message)

class PhoneClient(rawHosts: List<String>, private val token: String) {
    constructor(rawHost: String, token: String) : this(splitHosts(rawHost), token)

    val targets: List<String> = rawHosts.map { cleanHost(it) }.distinct()
    var host: String = targets.first()
        private set

    private val http = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    @Volatile private var lastPreferredAttempt = 0L

    init {
        if (targets.isEmpty()) throw PhoneException("Enter the host")
    }

    fun status(): LineStatus = parseStatus(execute("/api/status", "GET", null))

    fun dial(number: String): LineStatus =
        parseStatus(execute("/api/dial", "POST", JSONObject().put("number", number).toString()))

    fun answer(callId: String): LineStatus =
        parseStatus(execute("/api/answer", "POST", JSONObject().put("callId", callId).toString()))

    fun hangup(callId: String?) {
        val body = JSONObject()
        if (callId != null) body.put("callId", callId)
        execute("/api/hangup", "POST", body.toString())
    }

    fun offer(callId: String, sdp: String): String {
        val body = JSONObject().put("type", "offer").put("callId", callId).put("sdp", sdp).toString()
        val text = execute("/api/offer", "POST", body)
        val answer = try {
            JSONObject(text).optString("sdp")
        } catch (_: Exception) {
            ""
        }
        if (answer.isBlank()) throw PhoneException(text.ifBlank { "The host did not return call audio" })
        return answer
    }

    fun close() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private fun execute(path: String, method: String, json: String?): String {
        val order = hostOrder()
        var lastError: Exception? = null
        for (index in order.indices) {
            val candidate = order[index]
            val remaining = order.size - index - 1
            try {
                val text = executeOn(candidate, path, method, json, connectTimeoutMs(candidate, remaining))
                host = candidate
                return text
            } catch (error: Exception) {
                lastError = error
                if (!isUnreachable(error) || remaining == 0) throw asPhone(error)
            }
        }
        throw asPhone(lastError)
    }

    private fun executeOn(candidate: String, path: String, method: String, json: String?, connectMs: Long): String {
        val client = http.newBuilder().connectTimeout(connectMs, TimeUnit.MILLISECONDS).build()
        client.newCall(request(candidate, path, method, json)).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw PhoneException(text.ifBlank { "The host returned HTTP ${response.code}" })
            }
            return text
        }
    }

    private fun request(candidate: String, path: String, method: String, json: String?): Request {
        val builder = Request.Builder()
            .url("http://$candidate:8088$path")
            .header("X-AirFiber-Tab", token)
        if (method == "GET") {
            builder.get()
        } else {
            builder.post((json ?: "{}").toRequestBody(JSON)).header("Content-Type", "application/json")
        }
        return builder.build()
    }

    private fun hostOrder(): List<String> {
        if (targets.size == 1) return targets
        val preferred = targets.first()
        val now = System.currentTimeMillis()
        val retryPreferred = host != preferred && now - lastPreferredAttempt >= PREFERRED_RETRY_MS
        if (retryPreferred) lastPreferredAttempt = now
        val lead = if (retryPreferred) preferred else host
        return listOf(lead) + targets.filter { it != lead }
    }

    private fun connectTimeoutMs(candidate: String, remaining: Int): Long {
        if (remaining == 0 || candidate == host) return LONG_CONNECT_MS
        return SHORT_CONNECT_MS
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val SHORT_CONNECT_MS = 1500L
        private const val LONG_CONNECT_MS = 5000L
        private const val PREFERRED_RETRY_MS = 30_000L

        fun splitHosts(raw: String): List<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

        fun cleanHost(raw: String): String {
            var value = raw.trim().removePrefix("https://").removePrefix("http://")
            value = value.substringBefore("/").substringBefore(":")
            if (value.isEmpty() || value.any { it.isWhitespace() }) {
                throw PhoneException("Enter the host")
            }
            return value
        }

        fun isLanAddress(host: String): Boolean {
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            if (a == 10) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            return false
        }

        fun parseStatus(body: String): LineStatus {
            val json = JSONObject(body)
            val call = json.optJSONObject("call") ?: JSONObject()
            val id = call.optString("id", "").trim()
            return LineStatus(
                registered = json.optBoolean("registered"),
                registrationStatus = json.optString("registrationStatus"),
                callId = id.ifEmpty { null },
                state = call.optString("state", "idle").ifEmpty { "idle" },
                remote = call.optString("remote"),
                direction = call.optString("direction"),
                ownership = call.optString("ownership"),
                reason = call.optString("reason"),
                statusCode = call.optInt("statusCode"),
                history = parseHistory(json.optJSONArray("history")),
                addresses = parseAddresses(json.optJSONArray("addresses")),
            )
        }

        private fun parseHistory(array: JSONArray?): List<RecentCall> {
            if (array == null) return emptyList()
            return buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    add(
                        RecentCall(
                            remote = item.optString("remote"),
                            direction = item.optString("direction"),
                            outcome = item.optString("outcome"),
                            startedAt = item.optLong("startedAt"),
                            duration = if (item.isNull("duration")) null else item.optInt("duration"),
                        ),
                    )
                }
            }
        }

        private fun parseAddresses(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            return buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index).trim()
                    if (value.isNotEmpty()) add(value)
                }
            }
        }

        fun endedText(reason: String): String {
            val value = reason.trim()
            val generic = value.isEmpty() ||
                value.equals("Normal call clearing", true) ||
                value.equals("OK", true) ||
                value.equals("Request Terminated", true)
            return if (generic) "Call ended" else value
        }

        fun displayRemote(remote: String): String {
            val match = Regex("sips?:([^@;>]+)", RegexOption.IGNORE_CASE).find(remote)
            return match?.groupValues?.getOrNull(1)?.ifBlank { null } ?: remote.ifBlank { "Unknown caller" }
        }

        private fun isUnreachable(error: Exception): Boolean {
            if (error is PhoneException) return false
            var current: Throwable? = error
            while (current != null) {
                if (current is IOException) return true
                current = current.cause
            }
            return false
        }

        private fun asPhone(error: Exception?): PhoneException {
            if (error is PhoneException) return error
            return PhoneException(error?.message?.takeIf { it.isNotBlank() } ?: "Cannot reach the host")
        }
    }
}
