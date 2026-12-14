package com.airfiber.dialer

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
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
)

class PhoneException(message: String) : Exception(message)

class PhoneClient(rawHost: String, private val token: String) {
    val host: String = cleanHost(rawHost)
    private val http = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    fun status(): LineStatus = parseStatus(execute(request("/api/status", "GET", null)))

    fun dial(number: String): LineStatus =
        parseStatus(execute(request("/api/dial", "POST", JSONObject().put("number", number).toString())))

    fun answer(callId: String): LineStatus =
        parseStatus(execute(request("/api/answer", "POST", JSONObject().put("callId", callId).toString())))

    fun hangup(callId: String?) {
        val body = JSONObject()
        if (callId != null) body.put("callId", callId)
        execute(request("/api/hangup", "POST", body.toString()))
    }

    fun offer(callId: String, sdp: String): String {
        val body = JSONObject().put("type", "offer").put("callId", callId).put("sdp", sdp).toString()
        val text = execute(request("/api/offer", "POST", body))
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

    private fun request(path: String, method: String, json: String?): Request {
        val builder = Request.Builder()
            .url("http://$host:8088$path")
            .header("X-AirFiber-Tab", token)
        if (method == "GET") {
            builder.get()
        } else {
            builder.post((json ?: "{}").toRequestBody(JSON)).header("Content-Type", "application/json")
        }
        return builder.build()
    }

    private fun execute(request: Request): String {
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw PhoneException(text.ifBlank { "The host returned HTTP ${response.code}" })
            }
            return text
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun cleanHost(raw: String): String {
            var value = raw.trim().removePrefix("https://").removePrefix("http://")
            value = value.substringBefore("/").substringBefore(":")
            if (value.isEmpty() || value.any { it.isWhitespace() }) {
                throw PhoneException("Enter the host")
            }
            return value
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
    }
}
