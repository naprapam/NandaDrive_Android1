package com.nandadrive.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Error dari Master. [isAuth] = true hanya jika masalahnya benar-benar sesi/token (pesan diawali "AUTH:"). */
class MasterApiException(message: String, val isAuth: Boolean) : Exception(message)

object MasterApi {

    /** Panggil API Master: { token, method, args }. Melempar [MasterApiException] bila ok=false. */
    fun call(webUrl: String, token: String, method: String, args: JSONArray): JSONObject {
        val payload = JSONObject().apply {
            put("token", token.trim())
            put("method", method)
            put("args", args)
        }
        val json = try {
            post(webUrl, payload)
        } catch (e: MasterApiException) {
            throw MasterApiException("[$method] ${e.message}", e.isAuth)
        }
        if (!json.optBoolean("ok", false)) {
            val err = json.optString("error", "").ifBlank { "API $method gagal" }
            val isAuth = err.trimStart().startsWith("AUTH:", ignoreCase = true)
            // Sertakan nama method + respons mentah agar sumber "Unauthorized" bisa dilacak.
            throw MasterApiException("[$method] $err | raw=" + json.toString().take(200), isAuth)
        }
        return json
    }

    private fun post(webUrl: String, payload: JSONObject): JSONObject {
        val conn = (URL(webUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = true // Apps Script membalas 302 -> hasil diambil via GET
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty().trim()
            if (text.isEmpty()) throw MasterApiException("Respons kosong dari Master (HTTP $code)", false)
            val host = conn.url.host
            if (!text.startsWith("{")) {
                throw MasterApiException(
                    "Master tidak membalas JSON (HTTP $code, host $host). Isi: " + text.take(150).replace("\n", " ") +
                        " | Pastikan deployment: Execute as = Me, Who has access = Anyone.",
                    false
                )
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
