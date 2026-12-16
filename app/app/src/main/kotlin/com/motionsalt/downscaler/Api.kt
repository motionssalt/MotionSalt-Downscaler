package com.motionsalt.downscaler

import com.motionsalt.core.Pairing
import com.motionsalt.core.RvAnswer
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class ApiFailure(
    val http: Int?,
    val code: String,
    message: String,
) : Exception(message) {
    val offline: Boolean get() = http == null
}

object Api {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    fun request(pair: Pairing, path: String): Request.Builder =
        Request.Builder()
            .url("${pair.url}/api/v1$path")
            .header("Authorization", "Bearer ${pair.token}")

    suspend fun call(
        pair: Pairing,
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val reqBody = when {
            body != null -> body.toString().toRequestBody(JSON_TYPE)
            method == "POST" -> "{}".toRequestBody(JSON_TYPE)
            else -> null
        }
        val req = request(pair, path).method(method, reqBody).build()
        try {
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                if (!res.isSuccessful) {
                    val err = obj?.optJSONObject("error")
                    val code = err?.optString("code").orEmpty().ifBlank { "http_${res.code}" }
                    val msg = err?.optString("message").orEmpty().ifBlank { "HTTP ${res.code}" }
                    throw ApiFailure(res.code, code, msg)
                }
                obj ?: JSONObject()
            }
        } catch (e: IOException) {
            throw ApiFailure(null, "network_error", e.message ?: "Network error")
        }
    }

    suspend fun uploadMultipart(
        pair: Pairing,
        path: String,
        fileField: String,
        filename: String,
        bytes: ByteArray,
        mimeType: String = "application/x-bittorrent",
        fields: Map<String, String> = emptyMap(),
    ): JSONObject = withContext(Dispatchers.IO) {
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
        for ((k, v) in fields) mb.addFormDataPart(k, v)
        mb.addFormDataPart(fileField, filename, bytes.toRequestBody(mimeType.toMediaType()))
        val req = request(pair, path).post(mb.build()).build()
        try {
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                if (!res.isSuccessful) {
                    val err = obj?.optJSONObject("error")
                    val code = err?.optString("code").orEmpty().ifBlank { "http_${res.code}" }
                    val msg = err?.optString("message").orEmpty().ifBlank { "HTTP ${res.code}" }
                    throw ApiFailure(res.code, code, msg)
                }
                obj ?: JSONObject()
            }
        } catch (e: IOException) {
            throw ApiFailure(null, "network_error", e.message ?: "Network error")
        }
    }

    suspend fun callRawText(pair: Pairing, path: String): String = withContext(Dispatchers.IO) {
        val req = request(pair, path).get().build()
        try {
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw ApiFailure(res.code, "http_${res.code}", "HTTP ${res.code}")
                raw
            }
        } catch (e: IOException) {
            throw ApiFailure(null, "network_error", e.message ?: "Network error")
        }
    }

    suspend fun rendezvous(pair: Pairing): RvAnswer? = withContext(Dispatchers.IO) {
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
                val u = j.optString("url").trimEnd('/')
                if (u.isBlank()) return@use null
                RvAnswer(u, j.optLong("silent_s", 0L), j.optJSONObject("diag"))
            }
        }.getOrNull()
    }
}
