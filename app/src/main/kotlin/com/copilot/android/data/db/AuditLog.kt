package com.copilot.android.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Persistent record of every device-action tool execution — the user-facing
 * "what did Copilot do" audit trail. Args are stored redacted
 * ([com.copilot.android.core.security.SensitiveAppGuard.redactForDisplay]).
 */
@Entity(tableName = "audit_log", indices = [Index(value = ["timestamp"])])
data class AuditLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "timestamp") val timestamp: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "tool_name") val toolName: String,
    @ColumnInfo(name = "args_summary") val argsSummary: String,
    @ColumnInfo(name = "success") val success: Boolean,
    @ColumnInfo(name = "result_summary") val resultSummary: String,
    @ColumnInfo(name = "risk_tier") val riskTier: String,
)

@Dao
interface AuditLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: AuditLogEntity)

    @Query("SELECT * FROM audit_log ORDER BY timestamp DESC LIMIT :limit")
    fun recent(limit: Int = 100): Flow<List<AuditLogEntity>>

    @Query("DELETE FROM audit_log")
    suspend fun clear()

    @Query("DELETE FROM audit_log WHERE timestamp < :cutoff")
    suspend fun pruneBefore(cutoff: Long)
}
