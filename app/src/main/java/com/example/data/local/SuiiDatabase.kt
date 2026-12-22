package com.example.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "transfer_history")
data class TransferHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val direction: String, // "SEND" | "RECEIVE"
    val peerName: String,
    val transport: String,
    val sha256: String,
    val verified: Boolean,
    val savedPath: String?,
    val timestampMs: Long,
)

@Dao
interface TransferHistoryDao {
    @Query("SELECT * FROM transfer_history ORDER BY timestampMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<TransferHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: TransferHistoryEntity)

    @Query("DELETE FROM transfer_history")
    suspend fun clearAll()
}

@Database(entities = [TransferHistoryEntity::class], version = 1, exportSchema = false)
abstract class SuiiDatabase : RoomDatabase() {
    abstract fun transferHistoryDao(): TransferHistoryDao

    companion object {
        @Volatile
        private var instance: SuiiDatabase? = null

        fun getInstance(context: Context): SuiiDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SuiiDatabase::class.java,
                    "suii_share_local.db",
                ).fallbackToDestructiveMigration(true).build().also { instance = it }
            }
        }
    }
}
