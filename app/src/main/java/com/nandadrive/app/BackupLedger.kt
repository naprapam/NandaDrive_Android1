package com.nandadrive.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Catatan file yang sudah di-backup (SQLite, tahan ribuan file).
 * Kunci = folder sumber + path relatif + ukuran. Tidak memakai waktu modifikasi,
 * sehingga file yang hanya "tersentuh" (mis. dipindai media scanner) tidak diunggah ulang.
 */
class BackupLedger private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "backup_ledger.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE done (k TEXT PRIMARY KEY, ts INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized
    fun has(key: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM done WHERE k = ? LIMIT 1", arrayOf(key)).use { it.moveToFirst() }

    @Synchronized
    fun add(key: String) {
        val v = ContentValues().apply {
            put("k", key)
            put("ts", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("done", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized
    fun count(): Long =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM done", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    companion object {
        @Volatile private var inst: BackupLedger? = null
        fun get(ctx: Context): BackupLedger =
            inst ?: synchronized(this) { inst ?: BackupLedger(ctx).also { inst = it } }
    }
}
