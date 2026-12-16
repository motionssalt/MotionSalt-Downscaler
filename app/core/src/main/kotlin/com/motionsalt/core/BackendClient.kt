package com.motionsalt.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class ApiException(val httpCode: Int?, val code: String, message: String) : Exception(message) {
    val isOffline: Boolean get() = httpCode == null
}

class BackendClient(
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build(),
) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    suspend fun callJson(pair: Pairing, path: String, method: String = "GET", body: JSONObject? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val reqBody = if (method in listOf("POST", "PUT", "PATCH", "DELETE") && body != null) {
                body.toString().toRequestBody(jsonType)
            } else if (method == "POST") {
                "{}".toRequestBody(jsonType)
            } else null

            val req = Request.Builder()
                .url("${pair.url}/api/v1$path")
                .header("Authorization", "Bearer ${pair.token}")
                .method(method, reqBody)
                .build()

            try {
                http.newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val parsed = runCatching { JSONObject(raw) }.getOrNull()
                    if (!res.isSuccessful) {
                        val errObj = parsed?.optJSONObject("error")
                        val code = errObj?.optString("code").orEmpty().ifBlank { "http_${res.code}" }
                        val msg = errObj?.optString("message").orEmpty().ifBlank { "HTTP ${res.code}" }
                        throw ApiException(res.code, code, msg)
                    }
                    parsed ?: JSONObject()
                }
            } catch (e: IOException) {
                throw ApiException(null, "network_error", e.message ?: "Network unreachable")
            }
        }

    suspend fun lookupRendezvous(pair: Pairing): RvAnswer? = withContext(Dispatchers.IO) {
        val rv = pair.rv ?: return@withContext null
        val req = Request.Builder()
            .url("$rv/lookup/${pair.id}")
            .header("Authorization", "Bearer ${pair.token}")
            .get()
            .build()
        runCatching {
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val j = JSONObject(res.body?.string().orEmpty())
                val url = j.optString("url").trimEnd('/')
                if (url.isBlank()) return@use null
                RvAnswer(url = url, silentS = j.optLong("silent_s", 0L), diag = j.optJSONObject("diag"))
            }
        }.getOrNull()
    }

    /** Reconnects using current pairing URL or switches to updated tunnel URL from rendezvous if needed. */
    suspend fun reconnect(pair: Pairing): Pairing {
        try {
            callJson(pair, "/health")
            return pair
        } catch (firstErr: ApiException) {
            val rv = lookupRendezvous(pair)
            if (rv != null && rv.url != pair.url) {
                val switched = pair.copy(url = rv.url)
                callJson(switched, "/health")
                return switched
            }
            throw firstErr
        }
    }
}
