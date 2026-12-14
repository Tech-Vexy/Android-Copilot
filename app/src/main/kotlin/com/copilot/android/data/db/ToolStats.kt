package com.copilot.android.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Persisted per-tool reliability counters backing [com.copilot.android.agent.device.ToolTelemetry].
 * One row per canonical tool name; counters accumulate across process restarts.
 */
@Entity(tableName = "tool_stats")
data class ToolStatEntity(
    @PrimaryKey @ColumnInfo(name = "tool_name") val toolName: String,
    @ColumnInfo(name = "successes") val successes: Int = 0,
    @ColumnInfo(name = "failures") val failures: Int = 0,
    @ColumnInfo(name = "last_used_at") val lastUsedAt: Long = 0,
    @ColumnInfo(name = "last_duration_ms") val lastDurationMs: Long = 0,
    @ColumnInfo(name = "last_succeeded") val lastSucceeded: Boolean = true,
)

@Dao
interface ToolStatDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(stat: ToolStatEntity)

    @Query("SELECT * FROM tool_stats")
    fun getAll(): Flow<List<ToolStatEntity>>

    @Query("DELETE FROM tool_stats")
    suspend fun deleteAll()
}
