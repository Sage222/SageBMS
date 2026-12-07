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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "saved_batteries")
data class SavedBatteryEntity(
    @PrimaryKey val macAddress: String,
    val customName: String,
    val bleDeviceName: String,
    val preferredProtocol: String = "AUTO",
    val cachedTdtHead: Int? = null,
    val sortOrder: Int = 0,
    val addedAtMs: Long = System.currentTimeMillis(),
    val lastConnectedAtMs: Long? = null,
    val lastSoc: Double? = null,
    val lastVoltage: Double? = null,
    val lastDesignCapacityAh: Double? = null,
    val lastCellCount: Int? = null
)

@Entity(tableName = "telemetry_samples")
data class TelemetrySampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val macAddress: String,
    val timestampMs: Long,
    val packVoltage: Double?,
    val current: Double?,
    val powerWatts: Double?,
    val socPercent: Double?,
    val sohPercent: Double?,
    val remainingAh: Double?,
    val minCellMv: Int?,
    val maxCellMv: Int?,
    val deltaMv: Int?,
    val avgTempC: Double?,
    val problemCode: Long,
    val cellVoltagesCsv: String
)

@Dao
interface SavedBatteryDao {
    @Query("SELECT * FROM saved_batteries ORDER BY sortOrder ASC, addedAtMs ASC")
    fun observeAll(): Flow<List<SavedBatteryEntity>>

    @Query("SELECT * FROM saved_batteries WHERE macAddress = :mac LIMIT 1")
    suspend fun getByMac(mac: String): SavedBatteryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SavedBatteryEntity)

    @Query("UPDATE saved_batteries SET customName = :customName WHERE macAddress = :mac")
    suspend fun updateCustomName(mac: String, customName: String)

    @Query("UPDATE saved_batteries SET preferredProtocol = :protocol WHERE macAddress = :mac")
    suspend fun updatePreferredProtocol(mac: String, protocol: String)

    @Query("UPDATE saved_batteries SET cachedTdtHead = :head WHERE macAddress = :mac")
    suspend fun updateCachedTdtHead(mac: String, head: Int?)

    @Query(
        """
        UPDATE saved_batteries
        SET lastConnectedAtMs = :connectedAt,
            lastSoc = COALESCE(:soc, lastSoc),
            lastVoltage = COALESCE(:voltage, lastVoltage),
            lastDesignCapacityAh = COALESCE(:designAh, lastDesignCapacityAh),
            lastCellCount = COALESCE(:cellCount, lastCellCount)
        WHERE macAddress = :mac
        """
    )
    suspend fun updateLastTelemetry(
        mac: String,
        connectedAt: Long,
        soc: Double?,
        voltage: Double?,
        designAh: Double?,
        cellCount: Int?
    )

    @Query("DELETE FROM saved_batteries WHERE macAddress = :mac")
    suspend fun deleteByMac(mac: String)
}

@Dao
interface TelemetrySampleDao {
    @Query("SELECT * FROM telemetry_samples WHERE macAddress = :mac ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecentForBattery(mac: String, limit: Int = 180): Flow<List<TelemetrySampleEntity>>

    @Query("SELECT * FROM telemetry_samples WHERE macAddress = :mac ORDER BY timestampMs ASC")
    suspend fun getAllForBattery(mac: String): List<TelemetrySampleEntity>

    @Query("SELECT COUNT(*) FROM telemetry_samples WHERE macAddress = :mac")
    fun observeCountForBattery(mac: String): Flow<Int>

    @Insert
    suspend fun insert(sample: TelemetrySampleEntity)

    @Query(
        """
        DELETE FROM telemetry_samples
        WHERE macAddress = :mac
          AND id NOT IN (
            SELECT id FROM telemetry_samples
            WHERE macAddress = :mac
            ORDER BY timestampMs DESC
            LIMIT :keepCount
          )
        """
    )
    suspend fun pruneOldSamples(mac: String, keepCount: Int = 1500)

    @Query("DELETE FROM telemetry_samples WHERE macAddress = :mac")
    suspend fun deleteForBattery(mac: String)

    @Query("DELETE FROM telemetry_samples")
    suspend fun deleteAll()
}

@Database(
    entities = [SavedBatteryEntity::class, TelemetrySampleEntity::class],
    version = 2,
    exportSchema = false
)
abstract class BmsDatabase : RoomDatabase() {
    abstract fun savedBatteryDao(): SavedBatteryDao
    abstract fun telemetrySampleDao(): TelemetrySampleDao

    companion object {
        @Volatile
        private var INSTANCE: BmsDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Unlock previously saved batteries to AUTO so multi-service probing
                // (JBD 0xFF00, HumsiENK BMC 0x0001, TDT 0xFFF0, Daly) runs automatically.
                db.execSQL("UPDATE saved_batteries SET preferredProtocol = 'AUTO', cachedTdtHead = NULL")
            }
        }

        fun getInstance(context: Context): BmsDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    BmsDatabase::class.java,
                    "cellpulse_bms.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
