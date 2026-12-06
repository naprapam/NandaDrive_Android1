package com.nandadrive.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject

object BackupPrefs {
    private const val PREF_NAME = "nanda_drive_backup_prefs"
    private const val KEY_FOLDERS = "backup_folder_uris"
    private const val KEY_UPLOADED_SIGS = "uploaded_file_signatures"
    private const val KEY_ENABLED = "auto_backup_enabled"
    private const val KEY_WIFI_ONLY = "auto_backup_wifi_only"
    private const val KEY_WEB_URL = "custom_web_app_url"
    private const val KEY_SESSION_TOKEN = "cp_session_token"
    private const val KEY_DEVICE_TOKEN = "cp_device_token"
    private const val KEY_DEVICE_FROM = "cp_device_token_from_session"
    private const val KEY_LAST_STATUS = "last_backup_status"
    private const val KEY_LAST_TIME = "last_backup_time"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getWebUrl(ctx: Context): String {
        val saved = prefs(ctx).getString(KEY_WEB_URL, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else BuildConfig.WEB_APP_URL
    }

    fun setWebUrl(ctx: Context, url: String) {
        prefs(ctx).edit().putString(KEY_WEB_URL, url.trim()).apply()
    }

    fun saveSessionToken(ctx: Context, token: String?) {
        val clean = token?.trim().orEmpty()
        if (clean.isNotEmpty()) {
            prefs(ctx).edit().putString(KEY_SESSION_TOKEN, clean).apply()
        }
    }

    fun clearSessionToken(ctx: Context) {
        prefs(ctx).edit().remove(KEY_SESSION_TOKEN).apply()
    }

    fun getSessionToken(ctx: Context): String {
        return prefs(ctx).getString(KEY_SESSION_TOKEN, "").orEmpty().trim()
    }

    /** Token perangkat berumur panjang (khusus backup), ditukar dari token sesi web. */
    fun getDeviceToken(ctx: Context): String =
        prefs(ctx).getString(KEY_DEVICE_TOKEN, "").orEmpty().trim()

    fun saveDeviceToken(ctx: Context, token: String, fromSession: String) {
        prefs(ctx).edit().putString(KEY_DEVICE_TOKEN, token.trim()).putString(KEY_DEVICE_FROM, fromSession).apply()
    }

    fun clearDeviceToken(ctx: Context) {
        prefs(ctx).edit().remove(KEY_DEVICE_TOKEN).remove(KEY_DEVICE_FROM).apply()
    }

    fun getDeviceTokenSource(ctx: Context): String =
        prefs(ctx).getString(KEY_DEVICE_FROM, "").orEmpty()

    /** Token yang dipakai backup: token perangkat jika ada, jika tidak token sesi. */
    fun getBackupToken(ctx: Context): String =
        getDeviceToken(ctx).ifBlank { getSessionToken(ctx) }

    fun isBackupEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setBackupEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isWifiOnly(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(ctx: Context, wifiOnly: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply()
    }

    fun saveLastStatus(ctx: Context, status: String) {
        prefs(ctx).edit()
            .putString(KEY_LAST_STATUS, status)
            .putLong(KEY_LAST_TIME, System.currentTimeMillis())
            .apply()
    }

    fun getLastStatus(ctx: Context): String =
        prefs(ctx).getString(KEY_LAST_STATUS, "Belum pernah dijalankan.").orEmpty()

    fun getLastTime(ctx: Context): Long =
        prefs(ctx).getLong(KEY_LAST_TIME, 0L)

    fun getFolderUris(ctx: Context): List<String> {
        val raw = prefs(ctx).getString(KEY_FOLDERS, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val u = arr.optString(i)
                if (u.isNotEmpty()) list.add(u)
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addFolderUri(ctx: Context, uri: Uri) {
        val current = getFolderUris(ctx).toMutableSet()
        current.add(uri.toString())
        val arr = JSONArray()
        current.forEach { arr.put(it) }
        prefs(ctx).edit().putString(KEY_FOLDERS, arr.toString()).apply()
    }

    fun removeFolderUri(ctx: Context, uriStr: String) {
        val current = getFolderUris(ctx).filter { it != uriStr }
        val arr = JSONArray()
        current.forEach { arr.put(it) }
        prefs(ctx).edit().putString(KEY_FOLDERS, arr.toString()).apply()
    }

    fun clearAllFolders(ctx: Context) {
        prefs(ctx).edit().putString(KEY_FOLDERS, "[]").apply()
    }

    fun getFolderSummaryJson(ctx: Context): String {
        val out = JSONArray()
        for (uriStr in getFolderUris(ctx)) {
            val uri = Uri.parse(uriStr)
            val doc = DocumentFile.fromTreeUri(ctx, uri)
            val obj = JSONObject()
            obj.put("uri", uriStr)
            obj.put("name", doc?.name ?: uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/') ?: "Folder")
            obj.put("accessible", doc != null && doc.canRead())
            out.put(obj)
        }
        return out.toString()
    }

    fun isAlreadyBackedUp(ctx: Context, signature: String): Boolean {
        val set = prefs(ctx).getStringSet(KEY_UPLOADED_SIGS, emptySet()) ?: emptySet()
        return set.contains(signature)
    }

    fun markBackedUp(ctx: Context, signature: String) {
        val set = (prefs(ctx).getStringSet(KEY_UPLOADED_SIGS, emptySet()) ?: emptySet()).toMutableSet()
        set.add(signature)
        prefs(ctx).edit().putStringSet(KEY_UPLOADED_SIGS, set).apply()
    }
}
