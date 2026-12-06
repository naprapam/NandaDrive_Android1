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
        val json = post(webUrl, payload)
        if (!json.optBoolean("ok", false)) {
            val err = json.optString("error", "").ifBlank { "API $method gagal" }
            throw MasterApiException(err, err.trimStart().startsWith("AUTH:", ignoreCase = true))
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
            if (!text.startsWith("{")) {
                throw MasterApiException(
                    "Master tidak membalas JSON (HTTP $code). Pastikan deployment Web App: " +
                        "Execute as = Me, Who has access = Anyone, dan URL /exec benar.",
                    false
                )
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
