package com.nandadrive.app

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * Dijalankan sistem saat ada file baru/berubah di penyimpanan (MediaStore).
 * Tugasnya ringan: antrekan backup, lalu pasang kembali pemicu berikutnya.
 */
class TriggerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (BackupPrefs.isBackupEnabled(ctx) && BackupPrefs.getFolderUris(ctx).isNotEmpty()) {
            AutoBackupWorker.enqueueRun(ctx)
            AutoBackupWorker.armTrigger(ctx)
        }
        return Result.success()
    }
}
