package com.attendance.prototype

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

@Entity(tableName = "scans", indices = [Index(value = ["sessionId"], unique = true)])
data class ScanEntity(
    @PrimaryKey(autoGenerate = true) val localId: Long = 0,
    val studentId: String,
    val sessionId: String,
    val courseCode: String = "",
    val timeSlot: Long,
    val nonce: String,
    val qrHmac: String,
    val bleTokenHex: String,
    val bleRssi: Int?,
    val scanTimestampMs: Long,
    val latitude: Double,
    val longitude: Double,
    val signatureBase64: String,
    val isOffline: Boolean,
    val status: String = "QUEUED_OFFLINE",
    val reason: String = "Waiting for internet...",
    val receiptHash: String = ""
)

@Dao
interface ScanDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(scan: ScanEntity): Long

    @Query("SELECT * FROM scans WHERE status = 'QUEUED_OFFLINE'")
    suspend fun getPending(): List<ScanEntity>

    @Query("SELECT * FROM scans WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getBySession(sessionId: String): ScanEntity?

    @Query("DELETE FROM scans WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)

    @Query("SELECT * FROM scans ORDER BY localId DESC LIMIT 40")
    suspend fun getAll(): List<ScanEntity>

    @Query("UPDATE scans SET status = :status, reason = :reason WHERE localId = :localId")
    suspend fun updateResult(localId: Long, status: String, reason: String)
}

@Database(entities = [ScanEntity::class], version = 3, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun scanDao(): ScanDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null
        fun get(context: Context): AppDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "attendlock_offline.db"
            )
                .fallbackToDestructiveMigration()
                .build()
                .also { INSTANCE = it }
        }
    }
}