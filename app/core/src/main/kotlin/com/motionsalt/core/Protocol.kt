package com.motionsalt.core

import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import org.json.JSONObject

const val COLAB_NOTEBOOK = "https://colab.research.google.com/github/motionssalt/MotionSalt-Downscaler/blob/main/notebooks/MotionSalt_Downscaler_App.ipynb"

/** [rv] is the optional rendezvous Worker that knows the current address of this session. */
data class Pairing(val url: String, val token: String, val id: String, val rv: String? = null) {
    override fun toString(): String = "Pairing(id=$id)"
}

object Protocol {
    private val code = Regex("MSD1\\.([A-Za-z0-9_-]+)")
    fun parse(text: String): Pairing {
        require(text.length <= 8192)
        val unescaped = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
        val match = sequenceOf(text, unescaped, unescaped.replace(Regex("\\s+"), ""))
            .mapNotNull { code.find(it) }.firstOrNull() ?: throw IllegalArgumentException("No MSD1 code found")
        val json = JSONObject(String(Base64.getUrlDecoder().decode(match.groupValues[1]), Charsets.UTF_8))
        require((json.get("v") as? Number)?.toInt() == 1)
        val url = json.getString("url").trimEnd('/')
        val uri = URI(url)
        require(uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && uri.path.isNullOrEmpty())
        val token = json.getString("token")
        val id = json.getString("id")
        require(token.isNotBlank() && token.none(Char::isWhitespace) && id.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val rv = json.optString("rv").trimEnd('/').takeIf { v ->
            runCatching { URI(v).let { it.scheme in listOf("https", "http") && !it.host.isNullOrBlank() && it.userInfo == null } }.getOrDefault(false)
        }
        return Pairing(url, token, id, rv)
    }
    fun encode(p: Pairing): String {
        val json = JSONObject().put("v", 1).put("url", p.url).put("token", p.token).put("id", p.id)
        p.rv?.let { json.put("rv", it) }
        return "MSD1." + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
    }
    private fun semver(v: String): List<Int> {
        val parts = v.substringBefore('-').split('.')
        return List(3) { parts.getOrNull(it)?.toIntOrNull() ?: 0 }
    }
    fun compatibility(api: String, minimum: String, installed: String): String? {
        if (semver(api)[0] != 1) return "API version mismatch. Rerun the notebook or update the app."
        val min=semver(minimum); val app=semver(installed)
        for (i in 0..2) {
            if (app[i] < min[i]) return "Update the Android app to $minimum or later."
            if (app[i] > min[i]) break
        }
        return null
    }
}
