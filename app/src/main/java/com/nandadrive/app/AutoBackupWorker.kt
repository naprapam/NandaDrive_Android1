package com.nandadrive.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.PowerManager
import android.provider.MediaStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "AutoBackupWorker"
        private const val WORK_NAME = "nanda_drive_auto_backup"
        private const val ONE_TIME_WORK_NAME = "nanda_drive_manual_backup"
        private const val CHANNEL_ID = "nanda_drive_backup_channel"
        private const val NOTIF_ID = 1001
        private const val CHUNK_SIZE = 4 * 1024 * 1024 // 4 MB
        private const val SMALL_FILE_LIMIT = 4 * 1024 * 1024 // 4 MB

        private const val TRIGGER_WORK_NAME = "nanda_drive_new_file_trigger"
        private const val RUN_WORK_NAME = "nanda_drive_backup_run"

        /** Satu proses backup pada satu waktu, apa pun pemicunya (jadwal, file baru, manual). */
        private val RUN_LOCK = Mutex()

        private fun constraints(context: Context): Constraints {
            val networkType = if (BackupPrefs.isWifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED
            return Constraints.Builder().setRequiredNetworkType(networkType).build()
        }

        /** Jadwal berkala (tiap jam) + pemantau file baru. */
        fun schedule(context: Context) {
            if (!BackupPrefs.isBackupEnabled(context) || BackupPrefs.getFolderUris(context).isEmpty()) {
                cancel(context)
                return
            }
            val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(1, TimeUnit.HOURS)
                .setConstraints(constraints(context))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
            )
            armTrigger(context)
        }

        /** Pemicu: dijalankan sistem ketika ada file baru/berubah di penyimpanan, walau aplikasi tertutup. */
        fun armTrigger(context: Context) {
            val c = Constraints.Builder()
                .setRequiredNetworkType(if (BackupPrefs.isWifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .addContentUriTrigger(MediaStore.Files.getContentUri("external"), true)
                .setTriggerContentUpdateDelay(30, TimeUnit.SECONDS) // tunggu file selesai ditulis
                .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
                .build()
            val req = OneTimeWorkRequestBuilder<TriggerWorker>().setConstraints(c).build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                TRIGGER_WORK_NAME, ExistingWorkPolicy.REPLACE, req
            )
        }

        /** Antrekan satu kali jalan; berurutan, tidak pernah bersamaan. */
        fun enqueueRun(context: Context) {
            val req = OneTimeWorkRequestBuilder<AutoBackupWorker>()
                .setConstraints(constraints(context))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                RUN_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, req
            )
        }

        fun runNow(context: Context) = enqueueRun(context)

        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(TRIGGER_WORK_NAME)
        }
    }

    private val remoteFolderCache = mutableMapOf<String, String>()

    /** parentId -> kumpulan "nama(huruf kecil)|ukuran" file yang sudah ada di server. */
    private val remoteFiles = mutableMapOf<String, MutableSet<String>>()

    private fun remoteHas(webUrl: String, token: String, parentId: String, name: String, size: Long): Boolean {
        val set = remoteFiles.getOrPut(parentId) {
            val res = callMasterApi(webUrl, token, "list", JSONArray().apply {
                put("mydrive"); put(parentId); put("")
            })
            val items = res.optJSONArray("result") ?: JSONArray()
            val out = mutableSetOf<String>()
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                if (it.optString("type") == "file") {
                    out.add(it.optString("name").lowercase() + "|" + it.optLong("size"))
                }
            }
            out
        }
        return set.contains(name.lowercase() + "|" + size)
    }

    private fun rememberRemote(parentId: String, name: String, size: Long) {
        remoteFiles[parentId]?.add(name.lowercase() + "|" + size)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Mencadangkan perangkat…")

    private fun foregroundInfo(text: String): ForegroundInfo {
        ensureNotificationChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Nanda Drive")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID + 1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID + 1, n)
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Jalan sebagai foreground service + wake lock agar tidak dihentikan saat layar mati.
        try { setForeground(foregroundInfo("Mencadangkan perangkat…")) } catch (_: Exception) { }
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NandaDrive:backup")
        try {
            wl.acquire(60 * 60 * 1000L)
            RUN_LOCK.withLock { runBackup() }
        } finally {
            if (wl.isHeld) wl.release()
        }
    }

    private suspend fun runBackup(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val token = BackupPrefs.getBackupToken(ctx)
        val webUrl = BackupPrefs.getWebUrl(ctx)
        val folders = BackupPrefs.getFolderUris(ctx)

        ensureNotificationChannel(ctx)

        if (token.isBlank()) {
            val msg = "Gagal: Sesi login belum tersimpan. Silakan login dulu di halaman utama."
            BackupPrefs.saveLastStatus(ctx, msg)
            showNotification(ctx, "Backup Gagal", msg)
            return@withContext Result.failure()
        }

        if (folders.isEmpty()) {
            val msg = "Gagal: Belum ada folder perangkat/WhatsApp yang dipilih."
            BackupPrefs.saveLastStatus(ctx, msg)
            showNotification(ctx, "Backup Gagal", msg)
            return@withContext Result.failure()
        }

        if (webUrl.isBlank() || webUrl.contains("GANTI_DENGAN")) {
            val msg = "Gagal: URL Web App (/exec) belum dikonfigurasi."
            BackupPrefs.saveLastStatus(ctx, msg)
            showNotification(ctx, "Backup Gagal", msg)
            return@withContext Result.failure()
        }

        showNotification(ctx, "Mencadangkan Perangkat…", "Memeriksa folder lokal...")

        var uploadedCount = 0
        var skippedExisting = 0
        var unreadableFolders = 0
        val errors = mutableListOf<String>()

        try {
            val rootBackupId = ensureRemoteFolder(webUrl, token, "root", "Backup Perangkat")
            val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Perangkat Android" }
            val deviceFolderId = ensureRemoteFolder(webUrl, token, rootBackupId, deviceName)

            for (uriStr in folders) {
                val treeUri = Uri.parse(uriStr)
                val rootDoc = DocumentFile.fromTreeUri(ctx, treeUri)
                val folderLabel = rootDoc?.name
                    ?: treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
                    ?: "Folder HP"

                if (rootDoc == null || !rootDoc.exists() || !rootDoc.canRead()) {
                    unreadableFolders++
                    errors.add("Folder '$folderLabel' tidak terbaca (cek izin/lokasi Android/media).")
                    continue
                }

                val remoteSubId = ensureRemoteFolder(webUrl, token, deviceFolderId, folderLabel)
                val stats = syncDirectory(ctx, webUrl, token, rootDoc, remoteSubId, uriStr, "")
                uploadedCount += stats.uploaded
                skippedExisting += stats.skippedExisting
                errors.addAll(stats.errors)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Backup gagal: ${e.message}", e)
            val rawErr = e.message ?: e.javaClass.simpleName
            if (e is MasterApiException && e.isAuth) {
                // Hanya error "AUTH:" dari Master yang berarti sesi/token bermasalah.
                BackupPrefs.clearDeviceToken(ctx)
                BackupPrefs.clearSessionToken(ctx)
                val msg = "Sesi login backup tidak valid/kedaluwarsa ($rawErr). Buka aplikasi, login ulang, lalu jalankan backup lagi."
                BackupPrefs.saveLastStatus(ctx, msg)
                showNotification(ctx, "Backup Gagal (Login Ulang)", msg)
                return@withContext Result.failure()
            }
            // Error lain (mis. SECRET_KEY Worker tidak cocok) ditampilkan apa adanya agar mudah didiagnosis.
            val msg = "Error: $rawErr"
            BackupPrefs.saveLastStatus(ctx, msg)
            showNotification(ctx, "Backup Gagal", msg)
            return@withContext Result.retry()
        }

        val summary = buildString {
            append("Terunggah: $uploadedCount file baru")
            if (skippedExisting > 0) append(", sudah ada: $skippedExisting")
            if (unreadableFolders > 0) append(", folder tak terbaca: $unreadableFolders")
            if (errors.isNotEmpty()) append(" | Catatan: ${errors.first()}")
        }

        BackupPrefs.saveLastStatus(ctx, summary)
        showNotification(
            ctx,
            if (errors.isEmpty()) "Backup Selesai" else "Backup Selesai (Ada Catatan)",
            summary
        )
        return@withContext Result.success()
    }

    private data class SyncStats(
        var uploaded: Int = 0,
        var skippedExisting: Int = 0,
        val errors: MutableList<String> = mutableListOf()
    )

    private fun syncDirectory(
        ctx: Context,
        webUrl: String,
        token: String,
        dir: DocumentFile,
        remoteParentId: String,
        sourceKey: String,
        relPath: String
    ): SyncStats {
        val stats = SyncStats()
        val children = try {
            dir.listFiles()
        } catch (e: Exception) {
            stats.errors.add("Gagal membaca isi '${dir.name ?: "folder"}': ${e.message}")
            return stats
        }

        for (child in children) {
            val childName = child.name?.trim().orEmpty()
            if (childName.isEmpty() || childName == "." || childName == "..") continue

            if (child.isDirectory) {
                if (!child.canRead()) {
                    stats.errors.add("Subfolder '$childName' tidak bisa dibaca.")
                    continue
                }
                try {
                    val subRemoteId = ensureRemoteFolder(webUrl, token, remoteParentId, childName)
                    val subStats = syncDirectory(ctx, webUrl, token, child, subRemoteId, sourceKey, "$relPath/$childName")
                    stats.uploaded += subStats.uploaded
                    stats.skippedExisting += subStats.skippedExisting
                    stats.errors.addAll(subStats.errors)
                } catch (e: MasterApiException) {
                    if (e.isAuth) throw e
                    stats.errors.add("Gagal folder '$childName': ${e.message}")
                } catch (e: Exception) {
                    stats.errors.add("Gagal folder '$childName': ${e.message}")
                }
            } else if (child.isFile) {
                val size = child.length().coerceAtLeast(0L)
                if (size == 0L) continue
                val ledger = BackupLedger.get(ctx)
                val sig = "$sourceKey|$relPath/$childName|$size"

                // 1) Sudah tercatat di perangkat -> lewati.
                if (ledger.has(sig)) {
                    stats.skippedExisting++
                    continue
                }
                // 2) Sudah ada di server (nama + ukuran sama) -> catat & lewati, jangan unggah lagi.
                if (remoteHas(webUrl, token, remoteParentId, childName, size)) {
                    ledger.add(sig)
                    stats.skippedExisting++
                    continue
                }

                showNotification(ctx, "Mencadangkan Perangkat…", "Mengunggah: $childName")
                val mime = child.type?.takeIf { it.isNotBlank() }
                    ?: ctx.contentResolver.getType(child.uri)
                    ?: "application/octet-stream"

                try {
                    val ok = uploadDocumentFile(ctx, webUrl, token, remoteParentId, child, childName, mime, size)
                    if (ok) {
                        ledger.add(sig)
                        rememberRemote(remoteParentId, childName, size)
                        stats.uploaded++
                    } else {
                        stats.errors.add("Gagal upload '$childName'")
                    }
                } catch (e: MasterApiException) {
                    if (e.isAuth) throw e
                    stats.errors.add("Gagal upload '$childName': ${e.message}")
                } catch (e: Exception) {
                    stats.errors.add("Gagal upload '$childName': ${e.message}")
                }
            }
        }
        return stats
    }

    private fun ensureRemoteFolder(
        webUrl: String,
        token: String,
        parentId: String,
        folderName: String
    ): String {
        val cacheKey = "$parentId::$folderName"
        remoteFolderCache[cacheKey]?.let { return it }

        val listRes = callMasterApi(webUrl, token, "list", JSONArray().apply {
            put("mydrive")
            put(parentId)
            put("")
        })
        val items = listRes.optJSONArray("result") ?: JSONArray()
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            if (it.optString("type") == "folder" && it.optString("name").equals(folderName, ignoreCase = true)) {
                val id = it.optString("id")
                if (id.isNotBlank()) {
                    remoteFolderCache[cacheKey] = id
                    return id
                }
            }
        }

        val createRes = callMasterApi(webUrl, token, "createFolder", JSONArray().apply {
            put(parentId)
            put(folderName)
        })
        val created = createRes.optJSONObject("result")
            ?: throw IllegalStateException("Gagal membuat folder remote: $folderName")
        val newId = created.getString("id")
        remoteFolderCache[cacheKey] = newId
        return newId
    }

    private fun uploadDocumentFile(
        ctx: Context,
        webUrl: String,
        token: String,
        parentId: String,
        doc: DocumentFile,
        fileName: String,
        mime: String,
        totalBytes: Long
    ): Boolean {
        if (totalBytes <= SMALL_FILE_LIMIT) {
            val bytes = ctx.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("Tidak bisa membaca file $fileName")
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            callMasterApi(webUrl, token, "upload", JSONArray().apply {
                put(parentId)
                put(fileName)
                put(mime)
                put(b64)
            })
            return true
        }

        val initRes = callMasterApi(webUrl, token, "initResumableUpload", JSONArray().apply {
            put(parentId)
            put(fileName)
            put(mime)
            put(totalBytes)
        })
        val session = initRes.optJSONObject("result")
            ?: throw IllegalStateException("Sesi resumable upload tidak tersedia")
        val uploadUrl = session.optString("uploadUrl")
        val driveFileId = session.optString("driveFileId")
        val workerId = session.optString("workerId")
        val targetParentId = session.optString("parentId", parentId)

        if (uploadUrl.isBlank()) {
            throw IllegalStateException("URL sesi resumable kosong")
        }

        ctx.contentResolver.openInputStream(doc.uri)?.use { input ->
            if (!streamChunksToGoogleDrive(uploadUrl, input, totalBytes)) {
                return false
            }
        } ?: throw IllegalStateException("Gagal membuka stream $fileName")

        val meta = JSONObject().apply {
            put("driveFileId", driveFileId)
            put("parentId", targetParentId)
            put("workerId", workerId)
            put("name", fileName)
            put("mime", mime)
            put("size", totalBytes)
        }
        callMasterApi(webUrl, token, "finishResumableUpload", JSONArray().apply { put(meta) })
        return true
    }

    private fun streamChunksToGoogleDrive(
        uploadUrl: String,
        input: InputStream,
        totalBytes: Long
    ): Boolean {
        if (totalBytes == 0L) return true
        val buffer = ByteArray(CHUNK_SIZE)
        var offset = 0L

        while (offset < totalBytes) {
            val toRead = minOf(CHUNK_SIZE.toLong(), totalBytes - offset).toInt()
            var readTotal = 0
            while (readTotal < toRead) {
                val r = input.read(buffer, readTotal, toRead - readTotal)
                if (r < 0) break
                readTotal += r
            }
            if (readTotal <= 0) break

            val end = offset + readTotal - 1
            val conn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                instanceFollowRedirects = false // 308 "Resume Incomplete" bukan redirect
                connectTimeout = 30_000
                readTimeout = 120_000
                setFixedLengthStreamingMode(readTotal) // Content-Length tidak boleh di-set manual
                setRequestProperty("Content-Range", "bytes $offset-$end/$totalBytes")
            }
            try {
                conn.outputStream.use { out ->
                    out.write(buffer, 0, readTotal)
                    out.flush()
                }
                val code = conn.responseCode
                if (code == 200 || code == 201 || code == 308) {
                    offset += readTotal
                } else {
                    val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    throw IllegalStateException("Chunk HTTP $code: $errBody")
                }
            } finally {
                conn.disconnect()
            }
        }
        return offset >= totalBytes
    }

    private fun callMasterApi(webUrl: String, token: String, method: String, args: JSONArray): JSONObject =
        MasterApi.call(webUrl, token, method, args)

    private fun ensureNotificationChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Backup Otomatis Nanda Drive",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun showNotification(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(false)
            .build()
        nm.notify(NOTIF_ID, notif)
    }
}
