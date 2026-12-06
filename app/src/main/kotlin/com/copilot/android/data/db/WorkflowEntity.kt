package com.copilot.android.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** Persisted workflow definition — a named sequence of agent tool invocations. */
@Entity(tableName = "workflows")
data class WorkflowEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "trigger_phrase") val triggerPhrase: String,
    @ColumnInfo(name = "steps_json") val stepsJson: String, // JSON array of WorkflowStep
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "last_run_at") val lastRunAt: Long? = null,
    @ColumnInfo(name = "run_count") val runCount: Int = 0,
    @ColumnInfo(name = "is_llm_planned") val isLlmPlanned: Boolean = false,
    /** Daily run time "HH:mm" (24h); null = no schedule. */
    @ColumnInfo(name = "schedule_time") val scheduleTime: String? = null,
)

@Dao
interface WorkflowDao {
    @Query("SELECT * FROM workflows ORDER BY last_run_at DESC, created_at DESC")
    fun getAllWorkflows(): Flow<List<WorkflowEntity>>

    @Query("SELECT * FROM workflows WHERE id = :id")
    suspend fun getById(id: String): WorkflowEntity?

    @Query("SELECT * FROM workflows WHERE lower(name) = lower(:name) LIMIT 1")
    suspend fun findByName(name: String): WorkflowEntity?

    @Query("SELECT * FROM workflows WHERE schedule_time IS NOT NULL")
    suspend fun getScheduled(): List<WorkflowEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(workflow: WorkflowEntity)

    @Update
    suspend fun update(workflow: WorkflowEntity)

    @Delete
    suspend fun delete(workflow: WorkflowEntity)

    @Query("UPDATE workflows SET run_count = run_count + 1, last_run_at = :ts WHERE id = :id")
    suspend fun recordRun(id: String, ts: Long = System.currentTimeMillis())
}
